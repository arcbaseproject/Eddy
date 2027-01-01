package app.eddy.browser

import app.eddy.browser.privacy.CosmeticRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CosmeticRuleTest {
    @Test fun parsesASingleDomainRule() {
        val rule = CosmeticRule.parse("golem.de##.go-ad-slot")!!
        assertEquals(listOf("golem.de"), rule.domains)
        assertEquals(".go-ad-slot", rule.selector)
        assertFalse(rule.exception)
    }

    @Test fun parsesSeveralDomainsAndLowercasesThem() {
        val rule = CosmeticRule.parse("A.com, b.com##.x")!!
        assertEquals(listOf("a.com", "b.com"), rule.domains)
    }

    @Test fun parsesGenericRules() {
        val rule = CosmeticRule.parse("##.generic")!!
        assertTrue(rule.domains.isEmpty())
        assertEquals(".generic", rule.selector)
    }

    @Test fun parsesExceptions() {
        val plain = CosmeticRule.parse("reddit.com#@#shreddit-ad-post")!!
        assertTrue(plain.exception)
        assertEquals("shreddit-ad-post", plain.selector)
        // The selector itself starts with '#', so the exception marker has to be looked for first.
        val hash = CosmeticRule.parse("golem.de#@##taboola-below-article-thumbnails")!!
        assertTrue(hash.exception)
        assertEquals("#taboola-below-article-thumbnails", hash.selector)
    }

    @Test fun rejectsScriptletsAndProceduralRules() {
        assertNull(CosmeticRule.parse("youtube.com##+js(json-prune, x)"))
        assertNull(CosmeticRule.parse("example.com#?#div:has-text(ad)"))
        assertNull(CosmeticRule.parse("example.com#$#body { overflow: auto }"))
        assertNull(CosmeticRule.parse("example.com#%#window.x=1"))
    }

    @Test fun rejectsNegatedDomainLists() {
        assertNull(CosmeticRule.parse("~foo.com##.x"))
        assertNull(CosmeticRule.parse("foo.com,~bar.com##.x"))
    }

    @Test fun dropsOnlyTheUnparsableDomains() {
        val rule = CosmeticRule.parse("a.com,tripadvisor.*,b.com##.x")!!
        assertEquals(listOf("a.com", "b.com"), rule.domains)
        assertNull(CosmeticRule.parse("tripadvisor.*##.x"))
    }

    @Test fun keepsHasSelectors() {
        val rule = CosmeticRule.parse("golem.de##.sdgSlotContainer:has(.x)")!!
        assertEquals(".sdgSlotContainer:has(.x)", rule.selector)
    }

    @Test fun keepsCombinators() {
        // 552 EasyList and 124 EasyList Germany rules use '>' as the child combinator.
        assertEquals(".banner-img > .pbl", CosmeticRule.parse("##.banner-img > .pbl")!!.selector)
        assertEquals("div.a~div.b", CosmeticRule.parse("example.com##div.a~div.b")!!.selector)
    }

    @Test fun rejectsBrokenSelectors() {
        assertNull(CosmeticRule.parse("golem.de##a{b:c}"))
        assertNull(CosmeticRule.parse("golem.de##x;y"))
        assertNull(CosmeticRule.parse("golem.de##url(x.png)"))
        assertNull(CosmeticRule.parse("golem.de##"))
        assertNull(CosmeticRule.parse("golem.de##" + "a".repeat(513)))
        assertNull(CosmeticRule.parse("golem.de##.a##.b"))
    }

    @Test fun keepsQuotedAttributeSelectors() {
        val rule = CosmeticRule.parse("""reddit.com##[data-faceplate-tracking-context*="\"promoted\":true"]""")!!
        assertEquals("""[data-faceplate-tracking-context*="\"promoted\":true"]""", rule.selector)
    }

    @Test fun keepsSemicolonsInsideAttributeValues() {
        // 275 EasyList and 109 EasyList Germany rules carry one there.
        val rule = CosmeticRule.parse("example.com##.inset[style=\"min-height:250px;\"]")!!
        assertEquals(".inset[style=\"min-height:250px;\"]", rule.selector)
    }

    @Test fun rejectsUnbalancedQuotes() {
        assertNull(CosmeticRule.parse("example.com##div[style=\"a;]"))
        assertNull(CosmeticRule.parse("example.com##div[title='abc]"))
    }

    @Test fun ignoresCommentsAndOtherLines() {
        assertNull(CosmeticRule.parse("! Title: EasyList"))
        assertNull(CosmeticRule.parse("[Adblock Plus 2.0]"))
        assertNull(CosmeticRule.parse("||ads.example.com^"))
        assertNull(CosmeticRule.parse(""))
    }
}
