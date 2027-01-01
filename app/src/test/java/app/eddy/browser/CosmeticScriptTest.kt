package app.eddy.browser

import app.eddy.browser.browser.CosmeticScript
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

    @Test fun appendsToHeadOrRoot() {
        val script = CosmeticScript.wrap(".x{display:none!important}", "golem.de")!!
        assertTrue(script.contains("document.head||document.documentElement"))
        assertTrue(script.contains("createElement('style')"))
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
        // Document start has nothing to register when the lists hold nothing; a repaint has to take the node out,
        // otherwise a rule from a list the user just disabled keeps hiding elements.
        assertNull(CosmeticScript.wrap(null, "golem.de"))
        val removal = CosmeticScript.paint(null, "golem.de")!!
        assertTrue(removal.contains("querySelector('style[data-eddy=cosmetic]')"))
        assertTrue(removal.contains("s.remove()"))
        assertTrue(removal.contains("location.hostname==='golem.de'"))
        // The two rule sets clear independently of each other.
        assertTrue(CosmeticScript.paintHas(null, "golem.de")!!.contains("style[data-eddy=cosmetic-has]"))
    }

    @Test fun capsThePayload() {
        val largest = ".x".repeat(32 * 1024 - 50) + "{display:none!important}"
        assertTrue(largest.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
        assertTrue(CosmeticScript.wrap(largest, "golem.de") != null)
        assertNull(CosmeticScript.wrap(largest + " ".repeat(64 * 1024), "golem.de"))
    }
}
