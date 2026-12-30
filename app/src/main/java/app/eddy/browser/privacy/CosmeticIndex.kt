package app.eddy.browser.privacy

/**
 * Element-hiding selectors indexed by the domain they were written for.
 *
 * Lookups walk the host's parent domains the same way the domain blocker does, so a rule for `golem.de`
 * also applies to `www.golem.de`. Exceptions (`#@#`) are subtracted along the same chain, which is how
 * the lists un-hide a slot a broader rule covers.
 */
internal class CosmeticIndex(
    private val byDomain: Map<String, List<String>>,
    private val exceptions: Map<String, Set<String>>,
) {
    /** Number of indexed selectors, for diagnostics only. */
    val size: Int = byDomain.values.sumOf { it.size }

    /** Selectors for [host] as one CSS text, or null when nothing applies. */
    fun css(host: String): String? = build(host, has = false)

    /**
     * The same for `:has()` selectors only. They get their own style node: a WebView that does not know
     * `:has()` throws away the whole selector list it appears in, which would take the plain rules with it.
     */
    fun cssHas(host: String): String? = build(host, has = true)

    private fun build(host: String, has: Boolean): String? {
        if (host.isEmpty() || byDomain.isEmpty()) return null
        val excepted = HashSet<String>()
        forEachDomain(host) { domain -> exceptions[domain]?.let { excepted.addAll(it) } }
        val selected = LinkedHashSet<String>()
        forEachDomain(host) { domain ->
            byDomain[domain]?.forEach { selector ->
                if (selector !in excepted && selector.contains(HAS) == has) selected.add(selector)
            }
        }
        return selected.takeIf { it.isNotEmpty() }?.joinToString("\n") { it + HIDE }
    }

    /** Visits [host] and every parent domain down to the last two labels. */
    private inline fun forEachDomain(host: String, action: (String) -> Unit) {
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

    companion object {
        private const val HAS = ":has("
        private const val HIDE = "{display:none!important}"

        val Empty = CosmeticIndex(emptyMap(), emptyMap())

        /**
         * Generic rules (no domain) stay out on purpose: a few thousand selectors per page would blow the
         * payload budget, and EasyList's `@@||reddit.com^$generichide` assumes they are not applied.
         */
        fun build(rules: Iterable<CosmeticRule>): CosmeticIndex {
            val selectors = HashMap<String, MutableList<String>>()
            val seen = HashMap<String, MutableSet<String>>()
            val excepted = HashMap<String, MutableSet<String>>()
            for (rule in rules) {
                if (rule.domains.isEmpty()) continue
                for (domain in rule.domains) {
                    if (rule.exception) {
                        excepted.getOrPut(domain) { HashSet() }.add(rule.selector)
                    } else if (seen.getOrPut(domain) { HashSet() }.add(rule.selector)) {
                        selectors.getOrPut(domain) { ArrayList() }.add(rule.selector)
                    }
                }
            }
            return CosmeticIndex(selectors, excepted)
        }
    }
}
