package app.eddy.browser.privacy

/**
 * One element-hiding rule from an Adblock list: `domain##selector` or `domain#@#selector`.
 *
 * Scriptlets, procedural filters and style rules are rejected instead of approximated: running foreign
 * JavaScript or half-understanding a procedural filter would be worse than leaving the slot alone.
 * Generic rules (`##selector` with no domain) parse fine but are not injected; see [CosmeticIndex.build].
 */
internal class CosmeticRule(
    /** Empty for a generic rule. One rule can name many domains: `a.com,b.com##.ad`. */
    val domains: List<String>,
    val selector: String,
    /** `#@#`: the domains un-hide [selector] again. */
    val exception: Boolean,
) {
    companion object {
        private const val HIDE = "##"
        private const val UNHIDE = "#@#"
        private const val MAX_SELECTOR = 512
        private val foreignMarkers = listOf("#?#", "#$#", "#%#", "#@$#", "#@?#")
        private val rejected = listOf("{", "}", "<", "\n", "/*", "@import", "expression(", "url(")

        /** Returns null for anything this feature does not support; callers keep the line for the next parser. */
        fun parse(raw: String): CosmeticRule? {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("[")) return null
            val hide = line.indexOf(HIDE)
            val unhide = line.indexOf(UNHIDE)
            // "#@#" first: golem.de#@##taboola-below-article-thumbnails has a selector that starts with '#'.
            val marker = if (unhide >= 0 && (hide < 0 || unhide < hide)) UNHIDE else HIDE
            val at = line.indexOf(marker)
            if (at < 0) return null
            val selector = line.substring(at + marker.length).trim()
            if (!validSelector(selector)) return null
            val domainText = line.substring(0, at).trim()
            val domains = when {
                domainText.isEmpty() -> emptyList()
                else -> domainList(domainText) ?: return null
            }
            return CosmeticRule(domains, selector, marker == UNHIDE)
        }

        private fun validSelector(selector: String): Boolean {
            if (selector.isEmpty() || selector.length > MAX_SELECTOR) return false
            if (selector.startsWith("+js(")) return false
            if (rejected.any { it in selector }) return false
            // A second marker means this line is something else than one selector.
            if (HIDE in selector || UNHIDE in selector) return false
            if (foreignMarkers.any { it in selector }) return false
            if (breaksOutOfItsRule(selector)) return false
            // An unclosed escape would take the '{' that opens the declaration block with it.
            if (selector.takeLastWhile { it == '\\' }.length % 2 == 1) return false
            return true
        }

        /**
         * `;` belongs to a declaration block, and a declaration block would escape the rule we wrap every
         * selector in. Inside a quoted attribute value it is just data: `[style="min-height:250px;"]`
         * carries one in 384 rules of the standard lists. An unclosed quote, and an unclosed or wrongly
         * nested `[` or `(`, end the rule the same way and take every later one with them.
         */
        private fun breaksOutOfItsRule(selector: String): Boolean {
            var quote: Char? = null
            val open = ArrayDeque<Char>()
            var i = 0
            while (i < selector.length) {
                val c = selector[i]
                when {
                    // CSS escapes: \" inside a quoted value does not end the value.
                    c == '\\' -> i++
                    quote != null -> if (c == quote) quote = null
                    c == '"' || c == '\'' -> quote = c
                    c == ';' -> return true
                    // Matching is by type and order: unlike a plain count, '])' does not close a '['.
                    c == '[' -> open.addLast(']')
                    c == '(' -> open.addLast(')')
                    c == ']' || c == ')' -> if (open.removeLastOrNull() != c) return true
                }
                i++
            }
            return quote != null || open.isNotEmpty()
        }

        /**
         * Unparsable entries are dropped one by one: lists mix wildcards (`tripadvisor.*`) into long
         * domain lists, and one bad entry must not take the usable domains down with it.
         * Null means the rule as a whole is unusable; an empty list means it is a generic rule.
         */
        private fun domainList(text: String): List<String>? {
            val kept = LinkedHashSet<String>()
            for (entry in text.split(',')) {
                val domain = entry.trim().lowercase()
                // Negated domains ("~a.com") invert the rule for that site; v1 does not model that.
                if (domain.startsWith("~")) return null
                if (ContentBlocker.isDomain(domain)) kept.add(domain)
            }
            return kept.toList().takeIf { it.isNotEmpty() }
        }
    }
}
