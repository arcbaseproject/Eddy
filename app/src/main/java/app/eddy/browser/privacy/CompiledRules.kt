package app.eddy.browser.privacy

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The compiled rule set: what a full parse of the downloaded lists produces, written once and read back on
 * the next start instead of parsing 431 000 lines again.
 *
 * A cold start used to spend its time turning text into rules: extracting 281 000 domains, validating them,
 * parsing 14 000 network rules and 28 000 element-hiding rules. None of that changes between two starts with
 * the same lists, so the result is stored here: front-coded domain sets, the network rules as their line
 * text and the element hiding grouped by domain.
 *
 * The same layout is written once per list as well (`<id>.v3.seg`). A list update then parses only the list
 * that changed and merges the segments, instead of turning all 9 MB of list text into rules again.
 *
 * The file is only a cache. Anything unexpected - wrong version, different app build, truncated file - makes
 * [read] return null and the caller builds the rule set again.
 */
internal object CompiledRules {

    private const val VERSION = 3

    /** Larger than any real list: a corrupt counter must not make us allocate gigabytes. */
    private const val MAX_COUNT = 2_000_000

    class Snapshot(
        val listIds: List<String>,
        val ads: DomainSet,
        val trackers: DomainSet,
        val adUrls: List<String>,
        val trackerUrls: List<String>,
        val cosmetic: CosmeticRules,
    )

    /**
     * Writes [file] atomically. [appStamp] ties the file to the installed build: the bundled lists live in
     * the APK, so a new version may ship different ones without touching the downloaded lists.
     */
    fun write(
        file: File,
        appStamp: Long,
        listIds: List<String>,
        ads: DomainSet,
        trackers: DomainSet,
        adUrls: List<String>,
        trackerUrls: List<String>,
        cosmetic: CosmeticRules,
    ) {
        // Its own temp file and an atomic replace: two rule sets can be compiled at the same time (a
        // reload and a list update), and neither may delete the other's finished file.
        val tmp = File.createTempFile(file.name, ".tmp", file.parentFile)
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { out ->
            out.writeInt(VERSION)
            out.writeLong(appStamp)
            out.writeInt(listIds.size)
            for (id in listIds) out.str(id)
            writeDomainSet(out, ads)
            writeDomainSet(out, trackers)
            writeStrings(out, adUrls)
            writeStrings(out, trackerUrls)
            writeCosmetic(out, cosmetic)
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** The stored rule set, or null when the file is missing, from another build, or damaged. */
    fun read(file: File, appStamp: Long): Snapshot? = readInternal(file, appStamp)

    /**
     * Reads a per-list segment. The build stamp is stored but not required: a new APK must not throw away
     * the parsed lists, or the user loses blocking until the next download.
     */
    fun readSegment(file: File): Snapshot? = readInternal(file, null)

    private fun readInternal(file: File, appStamp: Long?): Snapshot? {
        if (!file.isFile) return null
        return runCatching {
            RandomAccessFile(file, "r").use { handle ->
                val source = Source(handle.channel)
                require(source.int() == VERSION) { "version" }
                val stored = source.long()
                require(appStamp == null || stored == appStamp) { "stamp" }
                val ids = ArrayList<String>()
                repeat(source.count()) { ids.add(source.str()) }
                val ads = source.domainSet()
                val trackers = source.domainSet()
                val adUrls = source.strings()
                val trackerUrls = source.strings()
                val cosmetic = source.cosmetic()
                Snapshot(ids, ads, trackers, adUrls, trackerUrls, cosmetic)
            }
        }.getOrNull()
    }

    /** Count, blob, blocks: one copy out and one copy back in, no per-host work on either side. */
    private fun writeDomainSet(out: DataOutputStream, set: DomainSet) {
        out.writeInt(set.size)
        out.writeInt(set.data.size)
        out.write(set.data)
        out.writeInt(set.blocks.size)
        for (block in set.blocks) out.writeInt(block)
    }

    private fun writeStrings(out: DataOutputStream, values: Collection<String>) {
        out.writeInt(values.size)
        for (value in values) out.str(value)
    }

    private fun DataOutputStream.str(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    /**
     * Domains sorted, one offset range into one payload blob each, the selectors still as bytes. The same
     * grouping the parsed index has, only without an object per rule.
     */
    private fun writeCosmetic(out: DataOutputStream, rules: CosmeticRules) {
        val domains = DomainSet.Builder()
        val payload = SizedBuffer()
        val offsets = IntArrayList()
        out.writeInt(rules.size)
        rules.forEachDomain { domain ->
            // Domains arrive sorted, so the domain set can be built while the payload is appended.
            domains.add(domain)
            offsets.add(payload.size)
            for (entry in rules.entries(domain)!!) {
                payload.write(if (entry.exception) 1 else 0)
                entry.selector.toByteArray(Charsets.UTF_8).let {
                    payload.writeInt(it.size)
                    payload.write(it)
                }
            }
        }
        offsets.add(payload.size)
        writeDomainSet(out, domains.build())
        out.writeInt(offsets.size)
        for (index in 0 until offsets.size) out.writeInt(offsets[index])
        out.writeInt(payload.size)
        out.write(payload.toByteArray())
    }

    /** A growing byte buffer without the per-write calls of [java.io.ByteArrayOutputStream]. */
    private class SizedBuffer {
        private var data = ByteArray(1 shl 16)
        var size = 0
            private set

        fun write(value: Int) {
            ensure(1)
            data[size++] = value.toByte()
        }

        fun writeInt(value: Int) {
            ensure(4)
            data[size++] = (value ushr 24).toByte()
            data[size++] = (value ushr 16).toByte()
            data[size++] = (value ushr 8).toByte()
            data[size++] = value.toByte()
        }

        fun write(bytes: ByteArray) {
            ensure(bytes.size)
            System.arraycopy(bytes, 0, data, size, bytes.size)
            size += bytes.size
        }

        fun toByteArray(): ByteArray = data.copyOf(size)

        private fun ensure(extra: Int) {
            if (size + extra <= data.size) return
            data = data.copyOf(maxOf(size + extra, data.size + data.size / 2))
        }
    }

    private class IntArrayList {
        private var data = IntArray(64)
        var size = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
    }

    /**
     * Reads straight out of the file: each section becomes exactly the array it needs, so nothing is copied
     * twice and no stream buffers the 5 MB in between. A damaged file makes the index go out of bounds,
     * which [readInternal] turns into null.
     */
    private class Source(private val channel: FileChannel) {
        private val scalar = ByteBuffer.allocate(8)

        fun int(): Int {
            scalar.clear()
            scalar.limit(4)
            readFully(scalar)
            scalar.flip()
            return scalar.int
        }

        fun long(): Long {
            scalar.clear()
            scalar.limit(8)
            readFully(scalar)
            scalar.flip()
            return scalar.long
        }

        /** A count of following entries, bounded so a corrupt file cannot ask for a huge allocation. */
        fun count(): Int {
            val value = int()
            require(value in 0..MAX_COUNT) { "damaged" }
            return value
        }

        /** A byte length: much larger bound than a count, still bounded. */
        fun length(): Int {
            val value = int()
            require(value in 0..MAX_BYTES) { "damaged" }
            return value
        }

        fun str(): String {
            val length = length()
            if (length == 0) return ""
            val bytes = bytes(length)
            return String(bytes, Charsets.UTF_8)
        }

        fun strings(): List<String> {
            val count = count()
            if (count == 0) return emptyList()
            val list = ArrayList<String>(count)
            repeat(count) { list.add(str()) }
            return list
        }

        fun domainSet(): DomainSet {
            val count = count()
            val data = bytes(length())
            val blocks = ints(count())
            if (count == 0) return DomainSet.Empty
            return DomainSet.of(data, blocks, count)
        }

        fun cosmetic(): CosmeticRules {
            val selectors = count()
            if (selectors == 0) return CosmeticIndex.Empty
            val domains = domainSet()
            val offsets = ints(count())
            val payload = bytes(length())
            require(CosmeticStore.isValid(domains, offsets, payload)) { "damaged" }
            return CosmeticStore(domains, offsets, payload, selectors)
        }

        fun ints(count: Int): IntArray {
            val bytes = bytes(count * 4)
            val view = ByteBuffer.wrap(bytes)
            return IntArray(count) { view.int }
        }

        fun bytes(length: Int): ByteArray {
            require(length in 0..MAX_BYTES) { "damaged" }
            if (length == 0) return ByteArray(0)
            val array = ByteArray(length)
            readFully(ByteBuffer.wrap(array))
            return array
        }

        private fun readFully(target: ByteBuffer) {
            while (target.hasRemaining()) {
                if (channel.read(target) < 0) throw IllegalStateException("damaged")
            }
        }

        private companion object {
            const val MAX_BYTES = 64 shl 20
        }
    }
}
