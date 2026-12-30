package app.eddy.browser.privacy

/**
 * The blocked hosts of one list family (ads or trackers), stored as one sorted byte blob.
 *
 * A cold start used to build two `HashSet<String>` with 281 000 entries: every host became a String object
 * (~60 bytes of header and hash bookkeeping each) and every insert hashed and resized. Nothing about that
 * is needed at runtime — only the yes/no answer for a host. So the hosts live as ASCII bytes in one array,
 * sorted, with an offset per entry: 6 MB instead of ~17 MB, and reading it back is one array copy.
 *
 * Lookups compare bytes, not hashes: a 64-bit hash of 281 000 hosts has a collision probability around
 * 1e-9, and a single collision would block a legitimate site silently. Exact comparison costs a few byte
 * compares per binary-search step and cannot be wrong.
 *
 * Instances are immutable and shared across threads like the sets they replace.
 */
internal class DomainSet private constructor(
    /** All hosts, back to back, sorted lexicographically, ASCII. */
    internal val bytes: ByteArray,
    /** Start of entry `i`; its end is the start of the next entry, or the end of [bytes]. */
    internal val starts: IntArray,
    /** Number of hosts. */
    val size: Int,
) {

    /** True when the host in `host[from until host.length]` is in the set. Never allocates. */
    fun contains(host: String, from: Int = 0): Boolean {
        if (size == 0 || from < 0 || from >= host.length) return false
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val order = compare(mid, host, from)
            when {
                order < 0 -> low = mid + 1
                order > 0 -> high = mid - 1
                else -> return true
            }
        }
        return false
    }

    /** Compares entry [index] with the host suffix; byte order, shorter first, like [String.compareTo]. */
    private fun compare(index: Int, host: String, from: Int): Int {
        val start = starts[index]
        val end = if (index + 1 < size) starts[index + 1] else bytes.size
        val length = end - start
        val shared = minOf(length, host.length - from)
        var i = 0
        while (i < shared) {
            val stored = bytes[start + i].toInt() and 0xFF
            val asked = host[from + i].code
            if (stored != asked) return stored - asked
            i++
        }
        return length - (host.length - from)
    }

    companion object {
        val Empty = DomainSet(ByteArray(0), IntArray(0), 0)

        /**
         * Sorts and flattens [domains]. Everything in here comes from [ContentBlocker.parseLine], so the
         * entries are lowercase ASCII; sorting Strings and sorting bytes agree for ASCII.
         */
        fun build(domains: Collection<String>): DomainSet {
            if (domains.isEmpty()) return Empty
            val sorted = domains.toTypedArray()
            sorted.sort()
            var total = 0
            var unique = 0
            var previous = ""
            for (domain in sorted) {
                if (unique > 0 && domain == previous) continue
                previous = domain
                unique++
                total += domain.length
            }
            val bytes = ByteArray(total)
            val starts = IntArray(unique)
            var at = 0
            var index = 0
            previous = ""
            for (domain in sorted) {
                if (index > 0 && domain == previous) continue
                previous = domain
                starts[index++] = at
                for (c in domain) bytes[at++] = c.code.toByte()
            }
            return DomainSet(bytes, starts, unique)
        }

        /** Rebuilds a set from its stored form without touching a single String. */
        fun of(bytes: ByteArray, starts: IntArray): DomainSet =
            if (bytes.isEmpty() || starts.isEmpty()) Empty else DomainSet(bytes, starts, starts.size)
    }

    /** The entries as text, for tests and diagnostics only: never on the request path. */
    fun toList(): List<String> = (0 until size).map { index ->
        val start = starts[index]
        val end = if (index + 1 < size) starts[index + 1] else bytes.size
        String(bytes, start, end - start, Charsets.US_ASCII)
    }
}
