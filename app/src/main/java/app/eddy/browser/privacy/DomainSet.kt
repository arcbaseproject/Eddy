package app.eddy.browser.privacy

/**
 * The blocked hosts of one list family (ads or trackers), stored as one sorted byte blob.
 *
 * A cold start used to build two `HashSet<String>` with 281 000 entries: every host became a String object
 * (~60 bytes of header and hash bookkeeping each) and every insert hashed and resized. Nothing about that
 * is needed at runtime — only the yes/no answer for a host.
 *
 * The hosts are sorted and then **front coded**: an entry stores how many bytes it shares with the entry
 * before it and only the rest. Sorted host names share a lot (`www.`, `ads.`, `tracker.`, and the `.com`
 * of everything that sorts next to it): 5,6 MB become 3,9 MB. The offset per entry is gone with it; instead
 * every sixteenth entry starts a block, and the block offsets ([blocks]) are the only random access left.
 * A lookup binary-searches the blocks and then reads at most sixteen entries in a row.
 *
 * Lookups compare bytes, not hashes: a 64-bit hash of 281 000 hosts has a collision probability around
 * 1e-9, and a single collision would block a legitimate site silently. Exact comparison costs a few byte
 * compares per search step and cannot be wrong.
 *
 * Instances are immutable and shared across threads like the sets they replace. The one piece of mutable
 * state is a per-thread decode buffer, sized to the longest host a list can name.
 */
internal class DomainSet private constructor(
    /** Front-coded entries: one byte shared prefix length, one byte rest length, then the rest. */
    internal val data: ByteArray,
    /** Offset of the first entry of block `b` in [data]. One block holds [BLOCK_SIZE] entries. */
    internal val blocks: IntArray,
    /** Number of hosts. */
    val size: Int,
) {

    /** True when the host in `host[from until host.length]` is in the set. Never allocates a String. */
    fun contains(host: String, from: Int = 0): Boolean = indexOf(host, from) >= 0

    /**
     * Position of the host in `host[from until host.length]`, or -1. The element-hiding store needs the
     * position, the request blocker only the yes/no answer.
     */
    fun indexOf(host: String, from: Int = 0): Int {
        if (size == 0 || from < 0 || from >= host.length) return -1
        // The last block whose first entry is not greater than the host. Everything before it is smaller.
        var low = 0
        var high = blocks.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val at = blocks[mid]
            // The first entry of a block shares nothing, so it can be compared where it lies.
            val order = compare(data, at + 2, data[at + 1].toInt() and 0xFF, host, from)
            if (order <= 0) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (found < 0) return -1
        val buffer = buffer()
        var at = blocks[found]
        var index = found * BLOCK_SIZE
        val last = minOf(size, index + BLOCK_SIZE)
        while (index < last) {
            val shared = data[at].toInt() and 0xFF
            val rest = data[at + 1].toInt() and 0xFF
            at += 2
            // The prefix of the previous entry is still in the buffer; only the rest is written.
            System.arraycopy(data, at, buffer, shared, rest)
            at += rest
            val order = compare(buffer, 0, shared + rest, host, from)
            if (order == 0) return index
            if (order > 0) return -1
            index++
        }
        return -1
    }

    /** Compares `len` bytes at `offset` with the host suffix; byte order, shorter first, like [String.compareTo]. */
    private fun compare(stored: ByteArray, offset: Int, len: Int, host: String, from: Int): Int {
        val asked = host.length - from
        val shared = minOf(len, asked)
        var i = 0
        while (i < shared) {
            val a = stored[offset + i].toInt() and 0xFF
            val b = host[from + i].code
            if (a != b) return a - b
            i++
        }
        return len - asked
    }

    private fun buffer(): ByteArray = decodeBuffer.get()!!

    /** Walks the entries in sorted order without building Strings: the merge of two sets needs exactly that. */
    internal fun reader(): Reader = Reader(this)

    /** The entries as text, for tests and diagnostics only: never on the request path. */
    fun toList(): List<String> {
        val reader = reader()
        val out = ArrayList<String>(size)
        val buffer = ByteArray(MAX_ENTRY)
        while (true) {
            val length = reader.next(buffer)
            if (length < 0) return out
            out.add(String(buffer, 0, length, Charsets.US_ASCII))
        }
    }

    /**
     * Sequential reader over the front-coded entries. A set is read in sorted order, so this never looks
     * back further than the entry before.
     */
    internal class Reader(private val set: DomainSet) {
        private var index = 0
        private var at = -1

        /** Length of the next entry written into [into], or -1 at the end of the set. */
        fun next(into: ByteArray): Int {
            if (index >= set.size) return -1
            if (index % BLOCK_SIZE == 0) at = set.blocks[index / BLOCK_SIZE]
            val shared = set.data[at].toInt() and 0xFF
            val rest = set.data[at + 1].toInt() and 0xFF
            at += 2
            System.arraycopy(set.data, at, into, shared, rest)
            at += rest
            index++
            return shared + rest
        }
    }

    companion object {
        /** Entries between two block starts: small enough to read in a row, large enough to keep the index thin. */
        private const val BLOCK_SIZE = 16

        /** No host in a list is longer than a DNS name; the bound keeps a corrupt byte from writing past the buffer. */
        private const val MAX_ENTRY = 255

        private val decodeBuffer = ThreadLocal.withInitial { ByteArray(MAX_ENTRY) }

        val Empty = DomainSet(ByteArray(0), IntArray(0), 0)

        /**
         * Sorts and flattens [domains]. Everything in here comes from [ContentBlocker.parseLine], so the
         * entries are lowercase ASCII; sorting Strings and sorting bytes agree for ASCII.
         */
        fun build(domains: Collection<String>): DomainSet {
            if (domains.isEmpty()) return Empty
            val sorted = domains.toTypedArray()
            sorted.sort()
            val builder = Builder(sorted.size)
            for (domain in sorted) builder.add(domain)
            return builder.build()
        }

        /**
         * Rebuilds a set from its stored form without touching a single String. The count comes from the
         * file: recomputing it would walk every entry, and a start has better things to do with 281 000
         * entries than counting them.
         */
        fun of(data: ByteArray, blocks: IntArray, count: Int): DomainSet {
            if (count <= 0 || data.isEmpty() || blocks.isEmpty()) return Empty
            require(blocks.size == (count + BLOCK_SIZE - 1) / BLOCK_SIZE) { "damaged" }
            require(blocks[0] == 0 && blocks[blocks.size - 1] < data.size) { "damaged" }
            return DomainSet(data, blocks, count)
        }

        /** Merges sorted sets into one, dropping duplicates. Used when a list update recompiles the rule set. */
        fun merge(sets: List<DomainSet>): DomainSet {
            val filled = sets.filter { it.size > 0 }
            if (filled.isEmpty()) return Empty
            if (filled.size == 1) return filled[0]
            val readers = filled.map { it.reader() }
            val buffers = Array(readers.size) { ByteArray(MAX_ENTRY) }
            val lengths = IntArray(readers.size)
            val builder = Builder(filled.sumOf { it.size })
            for (i in readers.indices) lengths[i] = readers[i].next(buffers[i])
            while (true) {
                var best = -1
                for (i in readers.indices) {
                    if (lengths[i] < 0) continue
                    if (best < 0 || compareEntries(buffers[i], lengths[i], buffers[best], lengths[best]) < 0) best = i
                }
                if (best < 0) break
                builder.add(buffers[best], lengths[best])
                lengths[best] = readers[best].next(buffers[best])
            }
            return builder.build()
        }

        private fun compareEntries(a: ByteArray, aLength: Int, b: ByteArray, bLength: Int): Int {
            val shared = minOf(aLength, bLength)
            var i = 0
            while (i < shared) {
                val x = a[i].toInt() and 0xFF
                val y = b[i].toInt() and 0xFF
                if (x != y) return x - y
                i++
            }
            return aLength - bLength
        }

    }

    /**
     * Collects entries in sorted order and front codes them. Duplicates are dropped, so a merge of
     * overlapping lists lands here as well.
     */
    internal class Builder(expected: Int = 0) {
        private var data = ByteArray(if (expected > 0) expected * 12 else 1 shl 12)
        private var at = 0
        private var blocks = IntArray(if (expected > 0) expected / BLOCK_SIZE + 2 else 64)
        private var blockCount = 0
        private var count = 0

        private val previous = ByteArray(MAX_ENTRY)
        private var previousLength = 0
        private val staging = ByteArray(MAX_ENTRY)

        fun add(text: String) {
            val length = text.length
            if (length > MAX_ENTRY) return
            for (i in 0 until length) staging[i] = text[i].code.toByte()
            write(length)
        }

        fun add(entry: ByteArray, length: Int) {
            if (length > MAX_ENTRY) return
            System.arraycopy(entry, 0, staging, 0, length)
            write(length)
        }

        private fun write(length: Int) {
            var shared = 0
            val max = minOf(previousLength, length)
            while (shared < max && previous[shared] == staging[shared]) shared++
            val rest = length - shared
            if (rest == 0 && count > 0) {
                // Same host as the entry before: a duplicate, nothing to store.
                System.arraycopy(staging, 0, previous, 0, length)
                previousLength = length
                return
            }
            if (count % BLOCK_SIZE == 0) {
                // A block starts a new decode chain: the entry has to carry every byte itself.
                shared = 0
                if (blockCount == blocks.size) blocks = blocks.copyOf(blocks.size * 2)
                blocks[blockCount++] = at
            }
            val wanted = at + 2 + (length - shared)
            if (wanted > data.size) data = data.copyOf(maxOf(wanted, data.size + data.size / 2))
            data[at++] = shared.toByte()
            data[at++] = (length - shared).toByte()
            System.arraycopy(staging, shared, data, at, length - shared)
            at += length - shared
            System.arraycopy(staging, 0, previous, 0, length)
            previousLength = length
            count++
        }

        fun build(): DomainSet {
            if (count == 0) return Empty
            return DomainSet(data.copyOf(at), blocks.copyOf(blockCount), count)
        }
    }
}
