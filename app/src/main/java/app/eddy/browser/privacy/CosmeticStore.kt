package app.eddy.browser.privacy

/**
 * Element hiding as it sits in the compiled file: the domain names, one offset per domain into one payload
 * blob, and the selectors still as bytes.
 *
 * The rule set a cold start loads used to build 28 000 [CosmeticRule] objects and a hash map over them,
 * of which a session touches a handful of domains. Here the bytes stay bytes: a lookup walks the parent
 * domains of the host, finds each one in the domain set and decodes only that domain's selectors. Nothing
 * is allocated until a page is actually opened, and nothing is kept for the domains never visited.
 */
internal class CosmeticStore(
    private val domains: DomainSet,
    private val offsets: IntArray,
    private val payload: ByteArray,
    override val size: Int,
) : CosmeticRules() {

    override fun forEachDomain(action: (String) -> Unit) {
        val reader = domains.reader()
        val buffer = ByteArray(MAX_DOMAIN)
        while (true) {
            val length = reader.next(buffer)
            if (length < 0) return
            action(String(buffer, 0, length, Charsets.US_ASCII))
        }
    }

    override fun entries(domain: String): List<CosmeticRules.Entry>? {
        val index = domains.indexOf(domain)
        if (index < 0) return null
        var at = offsets[index]
        val end = offsets[index + 1]
        val entries = ArrayList<CosmeticRules.Entry>(2)
        while (at < end) {
            val exception = payload[at].toInt() != 0
            at += 1
            if (at + 4 > end) return null
            val length = readInt(at)
            at += 4
            // A damaged length must cost one rule, not a page: the offsets were checked, the entries are not.
            if (length < 0 || at + length > end) return null
            entries.add(CosmeticRules.Entry(String(payload, at, length, Charsets.UTF_8), exception))
            at += length
        }
        return entries
    }

    private fun readInt(at: Int): Int =
        (payload[at].toInt() and 0xFF shl 24) or (payload[at + 1].toInt() and 0xFF shl 16) or
            (payload[at + 2].toInt() and 0xFF shl 8) or (payload[at + 3].toInt() and 0xFF)

    companion object {
        private const val MAX_DOMAIN = 255

        /**
         * Checks the offsets, not the entries: walking 28 000 selectors at every start would cost more than
         * it protects, and a damaged entry is caught where it is decoded ([entries] returns null then).
         */
        fun isValid(domains: DomainSet, offsets: IntArray, payload: ByteArray): Boolean {
            if (domains.size == 0) return offsets.isEmpty() || (offsets.size == 1 && offsets[0] == 0)
            if (offsets.size != domains.size + 1) return false
            if (offsets[0] != 0 || offsets[domains.size] != payload.size) return false
            var previous = 0
            for (i in 0..domains.size) {
                if (offsets[i] < previous || offsets[i] > payload.size) return false
                previous = offsets[i]
            }
            return true
        }
    }
}
