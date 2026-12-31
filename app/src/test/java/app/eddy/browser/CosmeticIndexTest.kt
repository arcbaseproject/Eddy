package app.eddy.browser

import app.eddy.browser.privacy.CosmeticIndex
import app.eddy.browser.privacy.CosmeticRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CosmeticIndexTest {
    private fun index(vararg lines: String) = CosmeticIndex.build(lines.map { CosmeticRule.parse(it)!! })

    @Test fun appliesRulesToSubdomains() {
        val css = index("golem.de##.go-ad-slot").css("www.golem.de")!!
        assertEquals(".go-ad-slot{display:none!important}", css)
    }

    @Test fun doesNotLeakBetweenDomains() {
        val index = index("golem.de##.go-ad-slot", "other.de##.other-slot")
        assertFalse(index.css("golem.de")!!.contains(".other-slot"))
        assertNull(index.css("example.com"))
    }

    @Test fun subtractsExceptions() {
        val index = index("golem.de##.keep", "golem.de##.drop", "golem.de#@#.drop")
        val css = index.css("golem.de")!!
        assertTrue(css.contains(".keep"))
        assertFalse(css.contains(".drop"))
    }

    @Test fun keepsHasSelectorsApart() {
        val index = index("golem.de##.plain", "golem.de##.box:has(.label)")
        val plain = index.css("golem.de")!!
        val has = index.cssHas("golem.de")!!
        assertTrue(plain.contains(".plain"))
        assertFalse(plain.contains(":has("))
        assertTrue(has.contains(".box:has(.label)"))
        assertFalse(has.contains(".plain"))
    }

    @Test fun deduplicatesSelectorsFromDomainAndParent() {
        val index = index("golem.de##.slot", "www.golem.de##.slot")
        val css = index.css("www.golem.de")!!
        assertEquals(".slot{display:none!important}", css)
    }

    @Test fun returnsNullWithoutRules() {
        assertNull(CosmeticIndex.Empty.css("golem.de"))
        assertNull(CosmeticIndex.Empty.cssHas("golem.de"))
        assertNull(index("golem.de##.slot").css(""))
    }

    @Test fun skipsGenericRules() {
        val index = index("##.generic")
        assertEquals(0, index.size)
        assertNull(index.css("golem.de"))
    }

    @Test fun countsStoredEntries() {
        // One entry per domain and selector, un-hiding entries included: that is what the file stores.
        assertEquals(4, index("golem.de##.a", "golem.de#@#.b", "a.com,b.com##.c").size)
    }

    @Test fun keepsEverySelectorInOneStyleText() {        val css = index("golem.de##.a", "golem.de##.b").css("golem.de")!!
        assertNotNull(css)
        assertEquals(".a{display:none!important}\n.b{display:none!important}", css)
    }
}

class CosmeticMergeTest {
    private fun index(vararg lines: String) = CosmeticIndex.build(lines.map { CosmeticRule.parse(it)!! })

    @Test fun mergesTwoListsIntoOneSet() {
        // A list update merges the segments of the enabled lists; the same domain may gain a selector.
        val first = index("golem.de##.a", "other.de##.x")
        val second = index("golem.de##.b", "golem.de#@#.x")
        val merged = CosmeticIndex.merge(listOf(first, second))
        assertEquals(".a{display:none!important}\n.b{display:none!important}", merged.css("golem.de"))
        assertEquals(".x{display:none!important}", merged.css("other.de"))
        assertEquals(0, CosmeticIndex.merge(emptyList()).size)
    }
}
