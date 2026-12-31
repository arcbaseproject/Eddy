package app.eddy.browser.privacy

/**
 * Element-hiding selectors, grouped by the domain they were written for.
 *
 * Two forms implement this: [CosmeticIndex] builds maps while the lists are parsed, [CosmeticStore] reads
 * the same grouping back from the compiled file and decodes a domain only when a page from it is opened.
 *
 * Lookups walk the host's parent domains the same way the domain blocker does, so a rule for `golem.de`
 * also applies to `www.golem.de`. Exceptions (`#@#`) are subtracted along the same chain, which is how
 * the lists un-hide a slot a broader rule covers.
 */
internal abstract class CosmeticRules {

    /** One stored line: the selector and whether it hides or un-hides. */
    class Entry(val selector: String, val exception: Boolean) {
        override fun equals(other: Any?) = other is Entry && other.selector == selector && other.exception == exception
        override fun hashCode() = selector.hashCode() * 2 + if (exception) 1 else 0
    }

    /** Number of stored entries, for diagnostics only. */
    abstract val size: Int

    /** Calls [action] for every domain that has entries, in sorted order: the merge of two sets needs that. */
    abstract fun forEachDomain(action: (String) -> Unit)

    /** Entries written for exactly [domain], or null when it has none. */
    abstract fun entries(domain: String): List<Entry>?

    /** Selectors for [host] as one CSS text, or null when nothing applies. */
    fun css(host: String): String? = build(host, has = false)

    /**
     * The same for `:has()` selectors only. They get their own style node: a WebView that does not know
     * `:has()` throws away the whole selector list it appears in, which would take the plain rules with it.
     */
    fun cssHas(host: String): String? = build(host, has = true)

    private fun build(host: String, has: Boolean): String? {
        if (host.isEmpty() || size == 0) return null
        val excepted = HashSet<String>()
        forEachParentDomain(host) { domain -> entries(domain)?.forEach { if (it.exception) excepted.add(it.selector) } }
        val selected = LinkedHashSet<String>()
        forEachParentDomain(host) { domain ->
            entries(domain)?.forEach { entry ->
                if (!entry.exception && entry.selector !in excepted && entry.selector.contains(HAS) == has) {
                    selected.add(entry.selector)
                }
            }
        }
        return selected.takeIf { it.isNotEmpty() }?.joinToString("\n") { it + HIDE }
    }

    companion object {
        private const val HAS = ":has("
        private const val HIDE = "{display:none!important}"
    }
}

/**
 * Visits [host] and every parent domain down to the last two labels: a rule for `golem.de` also covers
 * `www.golem.de`, the same way the domain blocker reads the lists.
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
