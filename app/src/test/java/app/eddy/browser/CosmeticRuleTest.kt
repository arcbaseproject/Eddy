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

    @Test fun rejectsWhatCouldSwallowLaterRules() {
        // An unterminated comment would eat every rule after it in the style node.
        assertNull(CosmeticRule.parse("golem.de##.bad/*"))
        // A trailing escape would escape the '{' that opens the declaration block instead.
        assertNull(CosmeticRule.parse("golem.de##.bad" + "\\"))
        // A complete escape is fine: it encodes a literal backslash.
        assertEquals(".a" + "\\\\", CosmeticRule.parse("golem.de##.a" + "\\\\")!!.selector)
        // An unclosed '[' or '(' takes the rules after it down the same way, and a count would let
        // '])' pass as closed.
        assertNull(CosmeticRule.parse("golem.de##.bad["))
        assertNull(CosmeticRule.parse("golem.de##.bad:not("))
        assertNull(CosmeticRule.parse("golem.de##.bad[)"))
        assertNull(CosmeticRule.parse("golem.de##.bad]["))
        assertEquals("div:not(.a)[data-x]", CosmeticRule.parse("golem.de##div:not(.a)[data-x]")!!.selector)
        // Brackets inside a quoted value are data; 12 rules of the standard lists carry one.
        assertEquals("""[onclick="recordClick("]""", CosmeticRule.parse("""golem.de##[onclick="recordClick("]""")!!.selector)
        assertEquals("""div[class*="px\]"]""", CosmeticRule.parse("""golem.de##div[class*="px\]"]""")!!.selector)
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
