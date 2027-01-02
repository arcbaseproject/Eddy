package app.eddy.browser

import app.eddy.browser.browser.CosmeticScript
import app.eddy.browser.browser.WebViewFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The script text is the one place where list content reaches JavaScript, so the round trip matters more than
 * the exact shape of the wrapper.
 */
class CosmeticScriptTest {

    private fun payload(script: String): String {
        val match = Regex("""atob\('([A-Za-z0-9+/=]*)'\)""").find(script)
        assertTrue("no base64 payload in $script", match != null)
        return String(Base64.getDecoder().decode(match!!.groupValues[1]), Charsets.UTF_8)
    }

    @Test fun keepsQuotesAndBackslashes() {
        // EasyList and reddit both carry selectors with ' and " inside attribute values.
        val css = """[data-faceplate-tracking-context*="\"promoted\":true"],div[title='a b']{display:none!important}"""
        val script = CosmeticScript.wrap(css, "reddit.com")!!
        assertEquals(css, payload(script))
        assertFalse("the raw selector must not sit in the script text", "'a b'" in script)
    }

    @Test fun keepsNonAscii() {
        val css = "[data-wort=\"größer\"]{display:none!important}"
        assertEquals(css, payload(CosmeticScript.wrap(css, "example.de")!!))
    }

    @Test fun guardsOnTheHostAndItsSubdomains() {
        val script = CosmeticScript.wrap(".x{display:none!important}", "golem.de")!!
        assertTrue(script.contains("location.hostname==='golem.de'"))
        assertTrue(script.contains("location.hostname.endsWith('.golem.de')"))
    }

    @Test fun adoptsASheetInsteadOfAStyleNode() {
        // A style element is dropped by any page whose CSP names style-src without 'unsafe-inline';
        // a constructed stylesheet is not.
        val script = CosmeticScript.wrap(".x{display:none!important}", "golem.de")!!
        assertTrue(script.contains("document.adoptedStyleSheets"))
        assertTrue(script.contains("replaceSync"))
        assertFalse("a style node would not survive a strict CSP", "createElement('style')" in script)
    }

    @Test fun findsItsOwnSheetAgainAndReplacesTheRules() {
        // A cold start installs several rule sets in a row, so the second run must reuse its sheet.
        val script = CosmeticScript.wrap(".x{display:none!important}", "golem.de")!!
        assertTrue(script.contains("eddy==='cosmetic'"))
        assertFalse("nothing is appended to the document any more", "appendChild" in script)
    }

    @Test fun rejectsWhatCannotBeInjected() {
        assertNull(CosmeticScript.wrap(null, "golem.de"))
        assertNull(CosmeticScript.wrap("", "golem.de"))
        // The host lands inside a string literal, so anything but a plain hostname has to be refused.
        assertNull(CosmeticScript.wrap(".x{display:none!important}", "a'b.de"))
        assertNull(CosmeticScript.wrap(".x{display:none!important}", "a b.de"))
        assertNull(CosmeticScript.wrap(".x{display:none!important}", ""))
    }

    @Test fun paintsNothingAsARemovalButRegistersNothing() {
        // Document start has nothing to register when the lists hold nothing; a repaint has to drop the sheet,
        // otherwise a rule from a list the user just disabled keeps hiding elements.
        assertNull(CosmeticScript.wrap(null, "golem.de"))
        val removal = CosmeticScript.paint(null, "golem.de")!!
        assertTrue(removal.contains("document.adoptedStyleSheets"))
        assertTrue(removal.contains("eddy==='cosmetic'"))
        assertTrue(removal.contains("location.hostname==='golem.de'"))
        // The two rule sets clear independently of each other.
        assertTrue(CosmeticScript.paintHas(null, "golem.de")!!.contains("eddy==='cosmetic-has'"))
    }

    @Test fun builtInRulesNeedNoHostGuard() {
        // The built-in selectors are ours, not a site's: they apply everywhere, and they need a sheet of
        // their own so a rule set from the lists can replace itself without touching them.
        val script = CosmeticScript.builtIn(WebViewFactory.COSMETIC_CSS)!!
        assertEquals(WebViewFactory.COSMETIC_CSS, payload(script))
        assertFalse("the built-in sheet applies to every host", "location.hostname" in script)
        assertTrue(script.contains("eddy==='builtin'"))
    }

    @Test fun capsThePayload() {
        val largest = ".x".repeat(32 * 1024 - 50) + "{display:none!important}"
        assertTrue(largest.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
        assertTrue(CosmeticScript.wrap(largest, "golem.de") != null)
        assertNull(CosmeticScript.wrap(largest + " ".repeat(64 * 1024), "golem.de"))
    }
}
