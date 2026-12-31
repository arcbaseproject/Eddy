package app.eddy.browser.privacy

/**
 * Element hiding while the lists are being parsed: a map from domain to the entries written for it.
 *
 * This is the form the merge of several lists needs, because a merge has to see every domain. The rule set
 * that a cold start loads does not use it: [CosmeticStore] reads the same grouping from the compiled file
 * without turning 28 000 rules into objects nobody asked for.
 */
internal class CosmeticIndex(private val byDomain: Map<String, List<CosmeticRules.Entry>>) : CosmeticRules() {

    override val size: Int = byDomain.values.sumOf { it.size }

    override fun forEachDomain(action: (String) -> Unit) = byDomain.keys.sorted().forEach(action)

    override fun entries(domain: String): List<CosmeticRules.Entry>? = byDomain[domain]

    companion object {
        val Empty = CosmeticIndex(emptyMap())

        /**
         * Rules without a domain stay out: a few thousand selectors on every page would blow the payload
         * budget and hide site chrome the lists never meant to touch (measured 2026-12-30 on twelve pages
         * the lists do not know: 0 of 65 empty slots closed, one added).
         */
        fun build(rules: Iterable<CosmeticRule>): CosmeticIndex {
            val selectors: HashMap<String, LinkedHashSet<CosmeticRules.Entry>> = HashMap()
            for (rule in rules) {
                if (rule.domains.isEmpty()) continue
                for (domain in rule.domains) {
                    selectors.getOrPut(domain) { LinkedHashSet() }.add(CosmeticRules.Entry(rule.selector, rule.exception))
                }
            }
            return index(selectors)
        }

        /** Union of several parsed sets: the same list may reach us twice, and a domain may gain entries. */
        fun merge(sets: Iterable<CosmeticRules>): CosmeticIndex {
            val selectors = HashMap<String, LinkedHashSet<CosmeticRules.Entry>>()
            for (set in sets) {
                set.forEachDomain { domain ->
                    val target = selectors.getOrPut(domain) { LinkedHashSet() }
                    set.entries(domain)?.let { target.addAll(it) }
                }
            }
            return index(selectors)
        }

        /** Both builders end the same way: the sets become read-only lists, an empty map is [Empty]. */
        private fun index(selectors: Map<String, LinkedHashSet<CosmeticRules.Entry>>): CosmeticIndex =
            if (selectors.isEmpty()) Empty else CosmeticIndex(selectors.mapValues { it.value.toList() })
    }
}
