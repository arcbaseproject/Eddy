package app.eddy.browser.privacy

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The compiled rule set: what a full parse of the downloaded lists produces, written once and read back on
 * the next start instead of parsing 431 000 lines again.
 *
 * A cold start used to spend its time turning text into rules: extracting 281 000 domains, validating them,
 * parsing 14 000 network rules and 28 000 element-hiding rules. None of that changes between two starts with
 * the same lists, so the result is stored here: sets of strings and element-hiding rules, length-prefixed,
 * read with one file read and no parser.
 *
 * The file is only a cache. Anything unexpected - wrong version, different app build, truncated file - makes
 * [read] return null and the caller parses the lists the normal way and writes a new file.
 */
internal object CompiledRules {

    private const val VERSION = 2

    /** Larger than any real list: a corrupt counter must not make us allocate gigabytes. */
    private const val MAX_COUNT = 2_000_000

    class Snapshot(
        val ads: DomainSet,
        val trackers: DomainSet,
        val adUrls: List<String>,
        val trackerUrls: List<String>,
        val cosmetic: List<CosmeticRule>,
    )

    /**
     * Writes [file] atomically. [appStamp] ties the file to the installed build: the bundled lists live in
     * the APK, so a new version may ship different ones without touching the downloaded caches.
     */
    fun write(
        file: File,
        appStamp: Long,
        ads: DomainSet,
        trackers: DomainSet,
        adUrls: List<String>,
        trackerUrls: List<String>,
        cosmetic: List<CosmeticRule>,
    ) {
        // Its own temp file and an atomic replace: two rule sets can be compiled at the same time (a
        // reload and a list update), and neither may delete the other's finished file.
        val tmp = File.createTempFile(file.name, ".tmp", file.parentFile)
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { out ->
            out.writeInt(VERSION)
            out.writeLong(appStamp)
            writeDomainSet(out, ads)
            writeDomainSet(out, trackers)
            writeStrings(out, adUrls)
            writeStrings(out, trackerUrls)
            out.writeInt(cosmetic.size)
            for (rule in cosmetic) {
                out.writeBoolean(rule.exception)
                out.str(rule.selector)
                out.writeInt(rule.domains.size)
                for (domain in rule.domains) out.str(domain)
            }
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** The stored rule set, or null when the file is missing, from another build, or damaged. */
    fun read(file: File, appStamp: Long): Snapshot? {
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 12) return null
        return runCatching {
            val cursor = Cursor(bytes)
            if (cursor.int() != VERSION || cursor.long() != appStamp) return null
            val ads = cursor.domainSet()
            val trackers = cursor.domainSet()
            val adUrls = cursor.strings()
            val trackerUrls = cursor.strings()
            val count = cursor.count()
            val cosmetic = ArrayList<CosmeticRule>(count)
            repeat(count) {
                val exception = cursor.bool()
                val selector = cursor.str()
                val domainCount = cursor.count()
                val domains = ArrayList<String>(domainCount)
                repeat(domainCount) { domains.add(cursor.str()) }
                cosmetic.add(CosmeticRule(domains, selector, exception))
            }
            Snapshot(ads, trackers, adUrls, trackerUrls, cosmetic)
        }.getOrNull()
    }

    /** Count, blob, offsets: one copy out and one copy back in, no per-host work on either side. */
    private fun writeDomainSet(out: DataOutputStream, set: DomainSet) {
        out.writeInt(set.size)
        out.writeInt(set.bytes.size)
        out.write(set.bytes)
        for (start in set.starts) out.writeInt(start)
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
     * Reads straight out of the one byte array: a substring per value, no stream, no reader, no parser.
     * A damaged file makes the index go out of bounds, which [read] turns into null.
     */
    private class Cursor(private val bytes: ByteArray) {
        private var at = 0

        fun bool(): Boolean = bytes[at++] != 0.toByte()

        fun int(): Int {
            val value = (bytes[at].toInt() and 0xFF shl 24) or (bytes[at + 1].toInt() and 0xFF shl 16) or
                (bytes[at + 2].toInt() and 0xFF shl 8) or (bytes[at + 3].toInt() and 0xFF)
            at += 4
            return value
        }

        fun long(): Long = (int().toLong() shl 32) or (int().toLong() and 0xFFFFFFFFL)

        fun str(): String {
            val length = int()
            require(length >= 0 && at + length <= bytes.size) { "damaged" }
            val value = String(bytes, at, length, Charsets.UTF_8)
            at += length
            return value
        }

        /** A count of following entries, bounded so a corrupt file cannot ask for a huge allocation. */
        fun count(): Int {
            val value = int()
            require(value in 0..MAX_COUNT && at <= bytes.size) { "damaged" }
            return value
        }

        fun domainSet(): DomainSet {
            val count = count()
            if (count == 0) return DomainSet.Empty
            val length = int()
            require(length >= 0 && at + length <= bytes.size) { "damaged" }
            val blob = ByteArray(length)
            System.arraycopy(bytes, at, blob, 0, length)
            at += length
            val starts = IntArray(count)
            for (i in 0 until count) {
                starts[i] = int()
                require(starts[i] in 0..length) { "damaged" }
            }
            return DomainSet.of(blob, starts)
        }

        fun strings(): List<String> {
            val count = count()
            if (count == 0) return emptyList()
            val list = ArrayList<String>(count)
            repeat(count) { list.add(str()) }
            return list
        }
    }
}
