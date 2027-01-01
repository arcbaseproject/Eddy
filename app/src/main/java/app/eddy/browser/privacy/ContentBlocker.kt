package app.eddy.browser.privacy

import android.content.Context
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
import java.io.FilterInputStream
import java.io.InputStream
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

    private class Rules(val ads: Set<String>, val trackers: Set<String>,
        val adUrls: NetworkRules = NetworkRules(emptyList()),
        val trackerUrls: NetworkRules = NetworkRules(emptyList()),
        val cosmetic: CosmeticIndex = CosmeticIndex.Empty)

    @Volatile private var rules = Rules(emptySet(), emptySet())
    /** Bumped whenever [rules] is replaced. */
    @Volatile private var generation = 0
    private val _generations = MutableStateFlow(0)
    /** Every new rule set, so a page prepared before its rules existed can still get its element hiding. */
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
        forEachParentDomain(host) { h ->
            if ((ads && h in r.ads) || (trackers && h in r.trackers)) return true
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
            if (firstLoad.count > 0L) {
                parseLists(lists.filter { it.url.startsWith(ASSET_PREFIX) })
                firstLoad.countDown()
            }
            parseLists(lists)
        } finally { firstLoad.countDown() }
    }

    private fun parseLists(lists: List<FilterList>) {
        val ads = HashSet<String>()
        val trackers = HashSet<String>()
        val adUrls = ArrayList<String>()
        val trackerUrls = ArrayList<String>()
        val cosmetic = ArrayList<CosmeticRule>()
        for (list in lists) {
            if (!list.enabled) continue
            val target = if (list.tracker) trackers else ads
            val urls = if (list.tracker) trackerUrls else adUrls
            fun read(lines: Sequence<String>) {
                lines.forEach { line ->
                    val rule = CosmeticRule.parse(line)
                    if (rule != null) cosmetic.add(rule)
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
        rules = Rules(ads, trackers, NetworkRules(adUrls), NetworkRules(trackerUrls), CosmeticIndex.build(cosmetic))
        generation++
        _generations.value = generation
        _ruleCount.value = ads.size + trackers.size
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
     * starts, where the multi-second parse of the downloaded lists would freeze the UI.
     */
    fun cosmeticCss(host: String): String? = rules.cosmetic.css(host)

    /** The `:has()` part of the same rules, for its own style node. */
    fun cosmeticCssHas(host: String): String? = rules.cosmetic.cssHas(host)

    /** Changes with every new rule set, so a tab can re-register its site CSS after a list update. */
    fun cosmeticGeneration(): Int = generation

    private fun fileId(list: FilterList) = list.id.filter { it.isLetterOrDigit() || it == '-' }

    /** `.v2`: caches written before element hiding existed carry no cosmetic lines, so they get replaced once. */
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
            // A declared length is the compressed body when the server gzips it and -1 when it says nothing;
            // the read below counts the bytes the decompressor hands out.
            check(conn.contentLengthLong <= MAX_LIST_BYTES) { "declared size ${conn.contentLengthLong}" }
            val body = if (conn.contentEncoding == "gzip") GZIPInputStream(conn.inputStream) else conn.inputStream
            val kept = readDomains(body)
            check(kept.isNotEmpty()) { "empty list" }
            val tmp = File(cacheDir, cacheFile(list).name + ".tmp")
            tmp.bufferedWriter().use { w -> kept.forEach { w.write(it); w.newLine() } }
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

        /**
         * Bytes one list may unpack to. A source that is broken or no longer the one the user subscribed to can
         * hand out data without end, and every domain Eddy keeps is held for the whole session.
         */
        internal const val MAX_LIST_BYTES = 32L * 1024 * 1024

        private const val FIRST_LOAD_TIMEOUT_S = 20L
        private const val BLOCKED = "blocked"
        private const val STRIPPED = "stripped"
        private const val SINCE = "since"
        private val whitespace = Regex("\\s+")
        private val hostsSinks = setOf("0.0.0.0", "127.0.0.1", "::1", "::")

        /** Understands hosts files, plain domain lists and the simple `||domain^` Adblock form. */
        fun parseLine(raw: String): String? {
            var l = raw.trim()
            if (l.isEmpty() || l[0] == '#' || l[0] == '!' || l[0] == '[' || l.startsWith("@@") || l.contains("##")) return null
            val hash = l.indexOf('#')
            // A hosts comment follows a space; "site.com#@#.ad" is a cosmetic rule, not a site to block.
            if (hash > 0 && !l[hash - 1].isWhitespace()) return null
            if (hash > 0) l = l.substring(0, hash).trim()
            val candidate = when {
                l.startsWith("||") -> {
                    val end = l.indexOfAny(charArrayOf('^', '/', '$', '*', ':'), 2)
                    val rest = if (end < 0) "" else l.substring(end)
                    // Never flatten paths or scoped options into an unconditional domain block.
                    if (rest != "" && rest != "^" && rest != "^\$third-party" && rest != "\$third-party") return null
                    l.substring(2, if (end < 0) l.length else end)
                }
                else -> {
                    val parts = l.split(whitespace)
                    when {
                        parts.size >= 2 && parts[0] in hostsSinks -> parts[1]
                        parts.size == 1 -> parts[0]
                        else -> return null
                    }
                }
            }.lowercase()
            return candidate.takeIf { isDomain(it) && it != "localhost.localdomain" }
        }

        /**
         * Calls [action] for [host] and every parent domain down to the last two labels: a rule for `golem.de`
         * also decides for `www.golem.de`. Inline, because this runs per request and per lookup.
         */
        internal inline fun forEachParentDomain(host: String, action: (String) -> Unit) {
            var h = host.lowercase()
            while (true) {
                action(h)
                val dot = h.indexOf('.')
                if (dot < 0) return
                val rest = h.substring(dot + 1)
                if (!rest.contains('.')) {
                    action(rest)
                    return
                }
                h = rest
            }
        }

        // Runs on every line of every list; a regex here costs seconds at startup on Android.
        internal fun isDomain(s: String): Boolean = '.' in s && s.any { it !in '0'..'9' && it != '.' } &&
            s.split('.').all { label ->
                label.isNotEmpty() && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }

        /**
         * Keeps the domains, URL rules and element-hiding rules a downloaded list offers and drops what Eddy cannot use.
         * Reading stops with an [IllegalStateException] past [maxBytes] bytes as they leave [source], before a line
         * is assembled, so a body that never sends a line break cannot be buffered first.
         */
        internal fun readDomains(source: InputStream, maxBytes: Long = MAX_LIST_BYTES): LinkedHashSet<String> {
            val domains = LinkedHashSet<String>()
            CappedInputStream(source, maxBytes).bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val trimmed = line.trim()
                    val domain = parseLine(trimmed)
                    if (domain != null) domains.add(domain)
                    else if (NetworkRule.parse(trimmed) != null) domains.add(trimmed)
                    else if (CosmeticRule.parse(trimmed) != null) domains.add(trimmed)
                }
            }
            return domains
        }

        /** Counts the bytes that come out of the stream and fails once [maxBytes] are passed. */
        private class CappedInputStream(source: InputStream, private val maxBytes: Long) : FilterInputStream(source) {
            private var read = 0L

            private fun count(bytes: Long) {
                read += bytes
                check(read <= maxBytes) { "list exceeds $maxBytes bytes" }
            }

            override fun read(): Int = super.read().also { if (it >= 0) count(1L) }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) count(it.toLong()) }

            override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) count(it) }
        }

        /** Same-site requests are never blocked so a blocked vendor's own website keeps working. */
        fun isThirdParty(requestHost: String, pageHost: String) =
            pageHost.isNotEmpty() && !UrlUtils.sameSite(requestHost, pageHost)
    }
}
