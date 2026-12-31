package app.eddy.browser.privacy

import android.content.Context
import android.util.Log
import app.eddy.browser.data.models.FilterList
import app.eddy.browser.util.UrlUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * Request blocker with domain sets and domain-indexed URL rules.
 *
 * Three parsers share every line: [CosmeticRule] for element hiding (`domain##selector`), [parseLine]
 * for domains and [NetworkRule] for URL rules.
 *
 * Everything a full parse produces is stored twice: once per list (`<id>.v3.seg`) and once merged
 * (`rules.v3.bin`). A start reads the merged file, so it never touches list text. A list update parses only
 * the lists that were downloaded and merges the segments, so the 9 MB of text are no longer parsed on every
 * update either.
 */
class ContentBlocker(private val context: Context, private val scope: CoroutineScope) {

    private data class Rules(val ads: DomainSet, val trackers: DomainSet,
        val adUrls: NetworkRules = NetworkRules(emptyList()),
        val trackerUrls: NetworkRules = NetworkRules(emptyList()),
        val cosmetic: CosmeticRules = CosmeticIndex.Empty)

    @Volatile private var rules = Rules(DomainSet.Empty, DomainSet.Empty)
    /** Bumped whenever [rules] is replaced; see [cosmeticGeneration]. */
    @Volatile private var generation = 0
    private val _generations = MutableStateFlow(0)
    /** Every new rule set, so a page that was prepared too early can still get its element hiding. */
    val generations: StateFlow<Int> = _generations
    private val firstLoad = CountDownLatch(1)
    private val mutex = Mutex()
    private val cacheDir = File(context.filesDir, "filters").apply { mkdirs() }

    private val _ruleCount = MutableStateFlow(0)
    val ruleCount: StateFlow<Int> = _ruleCount
    private val _updating = MutableStateFlow(false)
    val updating: StateFlow<Boolean> = _updating

    /** Lifetime totals for the privacy report: counts only, never hosts or URLs. */
    private val stats = context.getSharedPreferences("privacy_stats", Context.MODE_PRIVATE)
    val blockedTotal = AtomicLong(stats.getLong(BLOCKED, 0))
    val strippedTotal = AtomicLong(stats.getLong(STRIPPED, 0))
    val statsSince: Long = stats.getLong(SINCE, 0).takeIf { it > 0 }
        ?: System.currentTimeMillis().also { stats.edit().putLong(SINCE, it).apply() }

    fun saveStats() = stats.edit().putLong(BLOCKED, blockedTotal.get()).putLong(STRIPPED, strippedTotal.get()).apply()

    fun isBlocked(host: String, ads: Boolean, trackers: Boolean): Boolean {
        if (!ads && !trackers) return false
        awaitFirstLoad()
        val r = rules
        // Every suffix from the whole host down to the top-level domain, compared in place: no substring
        // per host, no allocation per request.
        var at = 0
        while (at < host.length) {
            if (ads && r.ads.contains(host, at)) return true
            if (trackers && r.trackers.contains(host, at)) return true
            val dot = host.indexOf('.', at)
            if (dot < 0) return false
            at = dot + 1
        }
        return false
    }

    /** URL rules can block same-site resources; domain-only lists retain their third-party safeguard. */
    fun isRequestBlocked(url: String, host: String, pageHost: String, ads: Boolean, trackers: Boolean, type: Int = 0): Boolean {
        if (!ads && !trackers) return false
        awaitFirstLoad()
        val current = rules
        val thirdParty = isThirdParty(host, pageHost)
        val adDecision = if (ads) current.adUrls.decision(url, host, pageHost, thirdParty, type) else null
        val trackerDecision = if (trackers) current.trackerUrls.decision(url, host, pageHost, thirdParty, type) else null
        if (adDecision == false || trackerDecision == false) return false
        return adDecision == true || trackerDecision == true ||
            (thirdParty && isBlocked(host, ads, trackers))
    }

    /**
     * Page requests wait here, so only until the small bundled lists are in. Loading the compiled set or
     * merging the segments takes a fraction of a second; requests made before that ends are filtered by
     * the bundled lists alone.
     */
    private fun awaitFirstLoad() {
        if (firstLoad.count > 0L) firstLoad.await(FIRST_LOAD_TIMEOUT_S, TimeUnit.SECONDS)
    }

    fun reload(lists: List<FilterList>) {
        scope.launch(Dispatchers.IO) { loadFromCache(lists) }
    }

    private suspend fun loadFromCache(lists: List<FilterList>) = mutex.withLock {
        try {
            // The merged set from the last rebuild: one read, no parsing, no waiting for pages.
            if (loadCompiled(lists)) {
                firstLoad.countDown()
                return@withLock
            }
            if (firstLoad.count > 0L) {
                val bundled = lists.filter { it.enabled && it.url.startsWith(ASSET_PREFIX) }.mapNotNull(::parseAsset)
                install(merge(bundled).toRules())
                firstLoad.countDown()
            }
            rebuild(lists)
        } finally { firstLoad.countDown() }
    }

    /**
     * Builds the merged set from the per-list segments and stores it. Runs after a list update, after an
     * app update and on the first start that finds no merged file.
     */
    private fun rebuild(lists: List<FilterList>) {
        val enabled = lists.filter { it.enabled }
        val snapshots = ArrayList<CompiledRules.Snapshot>(enabled.size)
        for (list in enabled) {
            if (list.url.startsWith(ASSET_PREFIX)) {
                parseAsset(list)?.let(snapshots::add)
                continue
            }
            val segment = segmentFile(list)
            val stored = CompiledRules.readSegment(segment)
            if (stored != null) {
                snapshots.add(stored)
                continue
            }
            // No segment yet: the text cache of the older version is the only copy of this list we have.
            val text = textCacheFile(list)
            if (text != null) {
                runCatching {
                    val parsed = parseText(text, list.tracker)
                    writeSegment(list, parsed)
                    text.delete()
                    snapshots.add(parsed)
                }.onFailure { Log.w("ContentBlocker", "list ${list.id} not readable: $it") }
            } else {
                Log.d("ContentBlocker", "no segment for ${list.id}, waiting for the next download")
            }
        }
        val merged = merge(snapshots)
        val ids = enabled.map { it.id }.sorted()
        runCatching { CompiledRules.write(mergedFile(), buildStamp(), ids, merged.ads, merged.trackers,
            merged.adUrls, merged.trackerUrls, merged.cosmetic) }
            .onFailure { Log.w("ContentBlocker", "rule set not compiled: $it", it) }
        // Load the file back and use what a cold start would use: same memory, and the write is proven.
        if (!loadCompiled(lists)) {
            Log.w("ContentBlocker", "merged set not readable right after writing it")
            install(merged.toRules())
        }
        // Everything the old version kept as text is in the segments now.
        cosmeticCacheFile().delete()
        File(cacheDir, "compiled.v1.bin").delete()
    }

    /** The parsed lists merged into one: what a rule set is made of, before it becomes [Rules]. */
    private class Merged(
        val ads: DomainSet,
        val trackers: DomainSet,
        val adUrls: List<String>,
        val trackerUrls: List<String>,
        val cosmetic: CosmeticRules,
    ) {
        fun toRules() = Rules(ads, trackers, NetworkRules(adUrls), NetworkRules(trackerUrls), cosmetic)
    }

    /** Bundles the parsed lists into one editable set; the same merge a list update runs. */
    private fun merge(snapshots: List<CompiledRules.Snapshot>): Merged = Merged(
        ads = DomainSet.merge(snapshots.map { it.ads }),
        trackers = DomainSet.merge(snapshots.map { it.trackers }),
        adUrls = distinct(snapshots.flatMap { it.adUrls }),
        trackerUrls = distinct(snapshots.flatMap { it.trackerUrls }),
        cosmetic = CosmeticIndex.merge(snapshots.map { it.cosmetic }),
    )

    private fun distinct(values: List<String>): List<String> =
        if (values.size < 2) values else LinkedHashSet(values).toList()

    private fun install(next: Rules) {
        rules = next
        generation++
        Log.d("ContentBlocker", "rule set #$generation: ${next.ads.size + next.trackers.size} domains, ${next.cosmetic.size} element-hiding rules")
        _generations.value = generation
        _ruleCount.value = next.ads.size + next.trackers.size
    }

    /** Downloads remote lists, stores what they contain, merges and reloads. Returns the number of failures. */
    suspend fun update(lists: List<FilterList>): Int = withContext(Dispatchers.IO) {
        _updating.value = true
        var failures = 0
        var changed = false
        try {
            for (list in lists) {
                if (!list.enabled || list.url.startsWith(ASSET_PREFIX)) continue
                runCatching { if (download(list)) changed = true }.onFailure { failures++ }
            }
            // Nothing new on the server: the merged file from the last run is still the newest thing we have.
            if (changed || !mergedFile().isFile) loadFromCache(lists)
        } finally {
            _updating.value = false
        }
        failures
    }

    fun cachedRuleCount(list: FilterList): Int =
        if (list.url.startsWith(ASSET_PREFIX)) -1 else lineCountFile(list).takeIf { it.exists() }?.let { f ->
            runCatching { f.readText().trim().toInt() }.getOrDefault(0)
        } ?: 0

    fun deleteCache(list: FilterList) {
        segmentFile(list).delete()
        lineCountFile(list).delete()
        etagFile(list).delete()
        for (file in listOf(cacheFile(list), legacyCacheFile(list), domCacheFile(list))) file.delete()
    }

    /**
     * Element-hiding CSS for [host], or null when no rule applies. Injected before the page renders, so it
     * never waits for the network-blocking decision of a single request.
     *
     * Deliberately does not wait for the first load: this is read on the main thread while a navigation
     * starts, where the multi-second merge of the downloaded lists would freeze the UI. [cosmeticGeneration]
     * tells the caller when an earlier answer has gone stale.
     */
    fun cosmeticCss(host: String): String? = rules.cosmetic.css(host)

    /** The `:has()` part of the same rules, for its own style node. */
    fun cosmeticCssHas(host: String): String? = rules.cosmetic.cssHas(host)

    /** Changes with every new rule set, so a tab can re-register its site CSS after a list update. */
    fun cosmeticGeneration(): Int = generation

    private fun fileId(list: FilterList) = list.id.filter { it.isLetterOrDigit() || it == '-' }

    /** The parsed form of one list. A start reads the merged file; a merge reads the segments. */
    private fun segmentFile(list: FilterList) = File(cacheDir, "${fileId(list)}.v3.seg")

    /** Source lines of the list, for the "n rules" line in the settings. */
    private fun lineCountFile(list: FilterList) = File(cacheDir, "${fileId(list)}.lines")

    /** What the server said about the version we hold, so the next check can be a conditional GET. */
    private fun etagFile(list: FilterList) = File(cacheDir, "${fileId(list)}.etag")

    private fun writeSegment(list: FilterList, snapshot: CompiledRules.Snapshot) {
        CompiledRules.write(segmentFile(list), buildStamp(), listOf(list.id), snapshot.ads, snapshot.trackers,
            snapshot.adUrls, snapshot.trackerUrls, snapshot.cosmetic)
    }

    /** The whole rule set as written by the last rebuild: nothing in it depends on the page. */
    private fun mergedFile() = File(cacheDir, "rules.v3.bin")

    /** Element hiding from the version before this one, kept only to be migrated into a segment. */
    private fun cosmeticCacheFile() = File(cacheDir, "cosmetic.v1.txt")

    /** Changes on install and on update: the bundled lists live in the APK. */
    private fun buildStamp(): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    /**
     * Installs the merged rule set when it exists and matches this build and these lists. Returns false
     * otherwise, so the caller merges the segments and writes a new file.
     */
    private fun loadCompiled(lists: List<FilterList>): Boolean {
        val started = System.nanoTime()
        val file = mergedFile()
        if (!file.isFile) return false
        // A refreshed or deleted list changes its segment; the merged file is then the older one.
        if (file.lastModified() < newerSegmentTime(lists)) {
            Log.d("ContentBlocker", "merged set older than the lists")
            return false
        }
        val snapshot = CompiledRules.read(file, buildStamp())
        if (snapshot == null) {
            Log.d("ContentBlocker", "merged set unreadable")
            return false
        }
        val readMs = (System.nanoTime() - started) / 1_000_000
        // Domains and element hiding are what a page waits for; the 14 600 URL rules cost another 300 ms
        // and block nothing that the domain sets do not already cover in the first moments.
        install(Rules(snapshot.ads, snapshot.trackers, cosmetic = snapshot.cosmetic))
        Log.d("ContentBlocker", "merged set ${file.length() / 1024} kB read in $readMs ms")
        fillNetworkRules(snapshot, generation)
        return true
    }

    /**
     * Parses the URL rules after the rule set is already live. 14 600 lines of Adblock syntax cost about
     * 300 ms; nothing on screen depends on them, so they arrive a moment after the first page.
     */
    private fun fillNetworkRules(snapshot: CompiledRules.Snapshot, atGeneration: Int) {
        if (snapshot.adUrls.isEmpty() && snapshot.trackerUrls.isEmpty()) return
        scope.launch(Dispatchers.Default) {
            val started = System.nanoTime()
            val adRules = NetworkRules(snapshot.adUrls)
            val trackerRules = NetworkRules(snapshot.trackerUrls)
            // A reload in the meantime owns the rule set; patching it would mix two list versions.
            if (generation != atGeneration) return@launch
            rules = rules.copy(adUrls = adRules, trackerUrls = trackerRules)
            Log.d("ContentBlocker", "url rules ready in ${(System.nanoTime() - started) / 1_000_000} ms")
        }
    }

    private fun newerSegmentTime(lists: List<FilterList>): Long {
        var newest = 0L
        for (list in lists) {
            if (!list.enabled || list.url.startsWith(ASSET_PREFIX)) continue
            for (file in listOf(segmentFile(list), cacheFile(list), legacyCacheFile(list), domCacheFile(list))) {
                val time = file.lastModified()
                if (time > newest) newest = time
            }
        }
        return newest
    }

    /** Versioned: caches written before element hiding existed carry no cosmetic lines. */
    private fun cacheFile(list: FilterList) = File(cacheDir, "${fileId(list)}.v2.rules")
    private fun legacyCacheFile(list: FilterList) = File(cacheDir, "${fileId(list)}.rules")
    private fun domCacheFile(list: FilterList) = File(cacheDir, "${fileId(list)}.dom")

    /** A text cache of the previous version, still holding the whole list. Deleted once migrated. */
    private fun textCacheFile(list: FilterList): File? =
        listOf(cacheFile(list), legacyCacheFile(list), domCacheFile(list)).firstOrNull { it.isFile }

    private fun parseAsset(list: FilterList): CompiledRules.Snapshot? = runCatching {
        var snapshot: CompiledRules.Snapshot? = null
        context.assets.open(list.url.removePrefix(ASSET_PREFIX)).bufferedReader().useLines { lines ->
            snapshot = parse(lines, list.tracker)
        }
        snapshot
    }.onFailure { Log.w("ContentBlocker", "list ${list.id} not readable: $it") }.getOrNull()

    private fun parseText(file: File, tracker: Boolean): CompiledRules.Snapshot {
        var snapshot: CompiledRules.Snapshot? = null
        file.bufferedReader().useLines { lines -> snapshot = parse(lines, tracker) }
        return snapshot!!
    }

    /**
     * One pass over one list. Cosmetic rules, domains and URL rules are tried in that order: a line belongs
     * to exactly one of them, and every parser is strict about what it accepts.
     */
    private fun parse(lines: Sequence<String>, tracker: Boolean): CompiledRules.Snapshot {
        val ads = HashSet<String>()
        val trackers = HashSet<String>()
        val adUrls = ArrayList<String>()
        val trackerUrls = ArrayList<String>()
        val cosmetic = ArrayList<CosmeticRule>()
        val target = if (tracker) trackers else ads
        val urls = if (tracker) trackerUrls else adUrls
        lines.forEach { line ->
            val rule = CosmeticRule.parse(line)
            if (rule != null) {
                cosmetic.add(rule)
            } else {
                val domain = parseLine(line)
                if (domain != null) target.add(domain)
                else if (NetworkRule.parse(line) != null) urls.add(line)
            }
        }
        return CompiledRules.Snapshot(
            emptyList(), DomainSet.build(ads), DomainSet.build(trackers), adUrls, trackerUrls,
            CosmeticIndex.build(cosmetic),
        )
    }

    /**
     * Downloads one list, parses it straight into its segment and drops the text. Returns false when the
     * server says the list has not changed since the last download, so nothing is parsed and nothing is
     * merged: a daily check costs five conditional GETs instead of 9 MB of list text.
     */
    private fun download(list: FilterList): Boolean {
        val etag = etagFile(list)
        val conn = URL(list.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Accept-Encoding", "gzip")
        try {
            // Only ask conditionally when we still hold the parse of that list.
            val stored = etag.takeIf { it.isFile && segmentFile(list).isFile }?.readText()?.trim().orEmpty()
            if (stored.isNotEmpty()) conn.setRequestProperty("If-None-Match", stored)
            if (conn.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) return false
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            val raw = if (conn.contentEncoding == "gzip") GZIPInputStream(conn.inputStream) else conn.inputStream
            var lines = 0
            var snapshot: CompiledRules.Snapshot? = null
            raw.bufferedReader().useLines { text ->
                val counted = text.onEach { lines++ }
                snapshot = parse(counted, list.tracker)
            }
            val parsed = snapshot ?: throw IllegalStateException("empty list")
            check(parsed.ads.size + parsed.trackers.size > 0) { "empty list" }
            writeSegment(list, parsed)
            lineCountFile(list).writeText(lines.toString())
            conn.getHeaderField("ETag")?.takeIf { it.isNotBlank() }?.let { etag.writeText(it) }
            // The text caches of the older version are superseded by the segment.
            cacheFile(list).delete()
            legacyCacheFile(list).delete()
            domCacheFile(list).delete()
            return true
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val ASSET_PREFIX = "asset://"
        private const val FIRST_LOAD_TIMEOUT_S = 20L
        private const val BLOCKED = "blocked"
        private const val STRIPPED = "stripped"
        private const val SINCE = "since"
        /**
         * Understands hosts files, plain domain lists and the simple `||domain^` Adblock form.
         *
         * Runs on every line of every list (431 000 lines on a cold start), so it works on index ranges
         * instead of building substrings: `trim`, `split` and `contains` per line cost more than the parse
         * itself on a phone. The only allocation left is the domain that is actually kept.
         */
        fun parseLine(raw: String): String? {
            var start = 0
            var end = raw.length
            while (start < end && raw[start].isWhitespace()) start++
            while (end > start && raw[end - 1].isWhitespace()) end--
            if (start >= end) return null
            when (raw[start]) {
                '#', '!', '[' -> return null
                '@' -> if (start + 1 < end && raw[start + 1] == '@') return null
            }
            // Cosmetic rules are not hosts: "foo##.ad" and "foo#@#.ad" never block a request.
            if (raw.indexOf("##", start) in start until end) return null
            val hash = raw.indexOf('#', start)
            if (hash in start until end) {
                // A hosts comment follows a space; "site.com#@#.ad" is a cosmetic rule, not a site to block.
                if (!raw[hash - 1].isWhitespace()) return null
                end = hash
                while (end > start && raw[end - 1].isWhitespace()) end--
                if (start >= end) return null
            }
            if (raw[start] == '|' && start + 1 < end && raw[start + 1] == '|') {
                val domainStart = start + 2
                var stop = domainStart
                while (stop < end) {
                    when (raw[stop]) {
                        '^', '/', '$', '*', ':' -> break
                    }
                    stop++
                }
                // Never flatten paths or scoped options into an unconditional domain block.
                if (stop < end && !isDomainRest(raw, stop, end)) return null
                return domain(raw, domainStart, stop)
            }
            // Hosts file ("0.0.0.0 domain") or a bare domain.
            var firstEnd = start
            while (firstEnd < end && !raw[firstEnd].isWhitespace()) firstEnd++
            if (firstEnd >= end) return domain(raw, start, end)
            var secondStart = firstEnd
            while (secondStart < end && raw[secondStart].isWhitespace()) secondStart++
            if (secondStart >= end || !isHostsSink(raw, start, firstEnd)) return null
            var secondEnd = secondStart
            while (secondEnd < end && !raw[secondEnd].isWhitespace()) secondEnd++
            return domain(raw, secondStart, secondEnd)
        }

        /** The only forms allowed after `||domain`: nothing, `^`, `^$third-party` and `$third-party`. */
        private fun isDomainRest(raw: String, at: Int, end: Int): Boolean {
            if (raw[at] == '^') {
                if (at + 1 == end) return true
                if (at + 1 < end && raw[at + 1] == '$') return isThirdPartyOption(raw, at + 2, end)
                return false
            }
            return raw[at] == '$' && isThirdPartyOption(raw, at + 1, end)
        }

        private fun isThirdPartyOption(raw: String, at: Int, end: Int): Boolean {
            val option = "third-party"
            if (end - at != option.length) return false
            for (i in option.indices) if (raw[at + i] != option[i]) return false
            return true
        }

        /** Hosts sinks without a set lookup, so the common hosts line does not allocate its parts. */
        private fun isHostsSink(raw: String, from: Int, to: Int): Boolean = when (to - from) {
            2 -> raw[from] == ':' && raw[from + 1] == ':'
            3 -> raw[from] == ':' && raw[from + 1] == ':' && raw[from + 2] == '1'
            7 -> raw.regionMatches(from, "0.0.0.0", 0, 7)
            9 -> raw.regionMatches(from, "127.0.0.1", 0, 9)
            else -> false
        }

        /** The domain in [from, to) lowercased, or null when it is not one. */
        private fun domain(raw: String, from: Int, to: Int): String? {
            if (!isDomainRegion(raw, from, to)) return null
            val lower = raw.substring(from, to)
            return if (lower.any { it in 'A'..'Z' }) lower.lowercase() else lower
        }

        // Runs on every line of every list; a regex here costs seconds at startup on Android.
        internal fun isDomain(s: String): Boolean =
            isDomainRegion(s, 0, s.length) && s.none { it in 'A'..'Z' }

        /**
         * A domain: at least one dot, no empty label, no label starting or ending with `-`, only `a-z0-9-`,
         * at least one character that is neither a digit nor a dot. Checked in one pass, no `split('.')`.
         */
        private fun isDomainRegion(s: String, from: Int, to: Int): Boolean {
            if (to <= from) return false
            var labels = 0
            var labelStart = from
            var hasLetter = false
            for (i in from until to) {
                when (s[i]) {
                    '.' -> {
                        if (i == labelStart || s[i - 1] == '-') return false
                        labels++
                        labelStart = i + 1
                    }
                    '-' -> {
                        if (i == labelStart) return false
                        hasLetter = true
                    }
                    in '0'..'9' -> {}
                    // Uppercase wie das fruehere lowercase() davor: nur fuer domain(), nicht fuer isDomain().
                    in 'a'..'z', in 'A'..'Z' -> hasLetter = true
                    else -> return false
                }
            }
            if (labels == 0 || labelStart == to || s[to - 1] == '-') return false
            return hasLetter
        }

        /** Same-site requests are never blocked so a blocked vendor's own website keeps working. */
        fun isThirdParty(requestHost: String, pageHost: String) =
            pageHost.isNotEmpty() && !UrlUtils.sameSite(requestHost, pageHost)
    }
}
