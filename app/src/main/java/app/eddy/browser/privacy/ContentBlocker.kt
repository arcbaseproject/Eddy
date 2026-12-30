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
 * Request blocker with domain hash sets and domain-indexed URL rules. Subscriptions retain scoped
 * rules and exceptions on disk; legacy domain caches remain usable until the next update.
 *
 * Three parsers share every line: [CosmeticRule] for element hiding (`domain##selector`), [parseLine]
 * for domains and [NetworkRule] for URL rules.
 */
class ContentBlocker(private val context: Context, private val scope: CoroutineScope) {

    private data class Rules(val ads: DomainSet, val trackers: DomainSet,
        val adUrls: NetworkRules = NetworkRules(emptyList()),
        val trackerUrls: NetworkRules = NetworkRules(emptyList()),
        val cosmetic: CosmeticIndex = CosmeticIndex.Empty)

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
     * Page requests wait here, so only until the small bundled lists are in. Parsing the large downloaded
     * lists takes seconds; requests made before that ends are filtered by the bundled lists alone.
     */
    private fun awaitFirstLoad() {
        if (firstLoad.count > 0L) firstLoad.await(FIRST_LOAD_TIMEOUT_S, TimeUnit.SECONDS)
    }

    fun reload(lists: List<FilterList>) {
        scope.launch(Dispatchers.IO) { loadFromCache(lists) }
    }

    private suspend fun loadFromCache(lists: List<FilterList>) = mutex.withLock {
        try {
            // The compiled set from the last full parse: one file read, no parsing, no waiting for pages.
            if (loadCompiled(lists)) {
                firstLoad.countDown()
                return@withLock
            }
            if (firstLoad.count > 0L) {
                parseLists(lists.filter { it.url.startsWith(ASSET_PREFIX) })
                firstLoad.countDown()
            }
            loadCosmeticCache()
            parseLists(lists, full = true)
        } finally { firstLoad.countDown() }
    }

    private fun install(next: Rules) {
        rules = next
        generation++
        Log.d("ContentBlocker", "rule set #$generation: ${next.ads.size + next.trackers.size} domains, ${next.cosmetic.size} element-hiding rules")
        _generations.value = generation
        _ruleCount.value = next.ads.size + next.trackers.size
    }

    private fun parseLists(lists: List<FilterList>, full: Boolean = false) {
        val ads = HashSet<String>()
        val trackers = HashSet<String>()
        val adUrls = ArrayList<String>()
        val trackerUrls = ArrayList<String>()
        val cosmetic = ArrayList<CosmeticRule>()
        val cosmeticLines = ArrayList<String>()
        for (list in lists) {
            if (!list.enabled) continue
            val target = if (list.tracker) trackers else ads
            val urls = if (list.tracker) trackerUrls else adUrls
            fun read(lines: Sequence<String>) {
                lines.forEach { line ->
                    val rule = CosmeticRule.parse(line)
                    if (rule != null) {
                        cosmetic.add(rule)
                        if (full) cosmeticLines.add(line)
                    }
                    else {
                        val domain = parseLine(line)
                        if (domain != null) target.add(domain)
                        else if (NetworkRule.parse(line) != null) urls.add(line)
                    }
                }
            }
            runCatching {
                if (list.url.startsWith(ASSET_PREFIX)) {
                    context.assets.open(list.url.removePrefix(ASSET_PREFIX)).bufferedReader().useLines { read(it) }
                } else {
                    // v2 cache first, then the caches written before element hiding existed, so the
                    // request blocker keeps working until the next list refresh replaces them.
                    val f = cacheFile(list).takeIf { it.exists() }
                        ?: legacyCacheFile(list).takeIf { it.exists() }
                        ?: domCacheFile(list)
                    if (f.exists()) f.bufferedReader().useLines { read(it) }
                }
            }
        }
        val adSet = DomainSet.build(ads)
        val trackerSet = DomainSet.build(trackers)
        install(Rules(adSet, trackerSet, NetworkRules(adUrls), NetworkRules(trackerUrls), CosmeticIndex.build(cosmetic)))
        if (!full) return
        if (cosmeticLines.isNotEmpty()) runCatching {
            val tmp = File(cacheDir, "cosmetic.v1.txt.tmp")
            tmp.bufferedWriter().use { w -> cosmeticLines.forEach { w.write(it); w.write("\n") } }
            tmp.renameTo(cosmeticCacheFile())
        }
        // Written after the rule set is live, so the page never waits for the file. A list update
        // rewrites the text caches first, which makes this file stale and recompiles it here.
        runCatching { CompiledRules.write(compiledCacheFile(), compiledStamp(lists), adSet, trackerSet, adUrls, trackerUrls, cosmetic) }
            .onFailure { Log.w("ContentBlocker", "rule set not compiled: $it", it) }
    }

    /** Downloads remote lists, stores supported rules, then reloads. Returns the number of failures. */
    suspend fun update(lists: List<FilterList>): Int = withContext(Dispatchers.IO) {
        _updating.value = true
        var failures = 0
        try {
            for (list in lists) {
                if (!list.enabled || list.url.startsWith(ASSET_PREFIX)) continue
                runCatching { download(list) }.onFailure { failures++ }
            }
            loadFromCache(lists)
        } finally {
            _updating.value = false
        }
        failures
    }

    fun cachedRuleCount(list: FilterList): Int =
        if (list.url.startsWith(ASSET_PREFIX)) -1 else cacheFile(list).takeIf { it.exists() }?.let { f ->
            f.bufferedReader().useLines { it.count() }
        } ?: 0

    fun deleteCache(list: FilterList) {
        cacheFile(list).delete()
        legacyCacheFile(list).delete()
        domCacheFile(list).delete()
    }

    /**
     * Element-hiding CSS for [host], or null when no rule applies. Injected before the page renders, so it
     * never waits for the network-blocking decision of a single request.
     *
     * Deliberately does not wait for the first load: this is read on the main thread while a navigation
     * starts, where the multi-second parse of the downloaded lists would freeze the UI. [cosmeticGeneration]
     * tells the caller when an earlier answer has gone stale.
     */
    fun cosmeticCss(host: String): String? = rules.cosmetic.css(host)

    /** The `:has()` part of the same rules, for its own style node. */
    fun cosmeticCssHas(host: String): String? = rules.cosmetic.cssHas(host)

    /** Changes with every new rule set, so a tab can re-register its site CSS after a list update. */
    fun cosmeticGeneration(): Int = generation

    private fun fileId(list: FilterList) = list.id.filter { it.isLetterOrDigit() || it == '-' }

    /**
     * Element hiding from the last full parse, one rule line each. The lists themselves are 9 MB of network
     * rules; without this the first page after a cold start would wait for the whole parse before it gets any
     * CSS, which is exactly the empty slot the filters are meant to remove.
     */
    private fun cosmeticCacheFile() = File(cacheDir, "cosmetic.v1.txt")

    /** Publishes the cached element hiding so the first page has it before the lists are parsed. */
    private fun loadCosmeticCache() {
        val file = cosmeticCacheFile()
        if (!file.exists()) return
        val cosmetic = ArrayList<CosmeticRule>()
        val cosmeticLines = ArrayList<String>()
        runCatching {
            file.bufferedReader().useLines { lines -> lines.forEach { line -> CosmeticRule.parse(line)?.let(cosmetic::add) } }
        }
        if (cosmetic.isEmpty()) return
        rules = rules.copy(cosmetic = CosmeticIndex.build(cosmetic))
        generation++
        _generations.value = generation
    }

    /**
     * The whole rule set as written by the last full parse: sets of domains, network rules as their line
     * text and the element-hiding rules. Nothing in it depends on the page, so a restart reads it back
     * instead of turning 431 000 list lines into rules again.
     */
    private fun compiledCacheFile() = File(cacheDir, "compiled.v1.bin")

    /**
     * Ties the file to the installed build (the bundled lists live in the APK, so a new version may ship
     * different ones) and to the set of enabled lists (a disabled list must not stay in the rule set).
     */
    private fun compiledStamp(lists: List<FilterList>): Long {
        // Sorted: the same set of lists reaches us in different orders (a new built-in list is appended in
        // the settings, a fresh install has it in the middle), and that must not look like a different set.
        val ids = lists.filter { it.enabled }.map { it.id }.sorted().joinToString(",")
        return buildStamp() * 1_000_003L + ids.hashCode()
    }

    /** Changes on install and on update: the bundled lists live in the APK. */
    private fun buildStamp(): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    /**
     * Installs the compiled rule set when it exists and matches this build, these lists and the text caches.
     * Returns false otherwise, so the caller parses the lists the normal way and writes a new file.
     */
    private fun loadCompiled(lists: List<FilterList>): Boolean {
        val file = compiledCacheFile()
        if (!file.isFile) return false
        // A refreshed or deleted list changes its cache file; the compiled file is then the older one.
        if (file.lastModified() < newerCacheTime(lists)) {
            Log.d("ContentBlocker", "compiled set older than the lists")
            return false
        }
        val stamp = compiledStamp(lists)
        val snapshot = CompiledRules.read(file, stamp)
        if (snapshot == null) {
            Log.d("ContentBlocker", "compiled set unreadable")
            return false
        }
        install(
            Rules(
                snapshot.ads, snapshot.trackers, NetworkRules(snapshot.adUrls), NetworkRules(snapshot.trackerUrls),
                CosmeticIndex.build(snapshot.cosmetic),
            ),
        )
        return true
    }

    private fun newerCacheTime(lists: List<FilterList>): Long {
        var newest = 0L
        for (list in lists) {
            if (!list.enabled || list.url.startsWith(ASSET_PREFIX)) continue
            for (file in listOf(cacheFile(list), legacyCacheFile(list), domCacheFile(list))) {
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

    private fun download(list: FilterList) {
        val conn = URL(list.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Accept-Encoding", "gzip")
        try {
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            val raw = if (conn.contentEncoding == "gzip") GZIPInputStream(conn.inputStream) else conn.inputStream
            val domains = LinkedHashSet<String>()
            raw.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val trimmed = line.trim()
                    val domain = parseLine(trimmed)
                    if (domain != null) domains.add(domain)
                    else if (NetworkRule.parse(trimmed) != null) domains.add(trimmed)
                    else if (CosmeticRule.parse(trimmed) != null) domains.add(trimmed)
                }
            }
            check(domains.isNotEmpty()) { "empty list" }
            val tmp = File(cacheDir, cacheFile(list).name + ".tmp")
            tmp.bufferedWriter().use { w -> domains.forEach { w.write(it); w.newLine() } }
            check(tmp.renameTo(cacheFile(list)) || cacheFile(list).delete() && tmp.renameTo(cacheFile(list)))
            // The older files carry no cosmetic lines; keeping them would only waste space now.
            legacyCacheFile(list).delete()
            domCacheFile(list).delete()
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
