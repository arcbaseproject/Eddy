package app.eddy.browser

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.eddy.browser.browser.CosmeticScript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Element hiding has to run before the first paint and must not follow the user to another site. Neither is
 * visible in a unit test, so this drives a real WebView against the loopback fixture.
 */
class CosmeticInjectionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var fixture: HttpFixture? = null
    private var view: WebView? = null
    private val scripts = ArrayList<ScriptHandler>()
    private var finished = CountDownLatch(1)

    private val page = "<!doctype html><title>Ads</title>" +
        "<div id='ad-slot' class='go-ad-slot'>Ad</div>" +
        "<div id='wrap'><span id='child'>text</span></div>" +
        "<div id='quoted' data-note=\"it's\">quoted</div>" +
        "<div id='content'>Content</div>"

    @Before fun setUp() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        fixture = HttpFixture(routes = mapOf("/ads" to HttpFixture.Page(page)))
    }

    @After fun tearDown() {
        instrumentation.runOnMainSync {
            scripts.forEach { it.remove() }
            scripts.clear()
            view?.destroy()
            view = null
        }
        fixture?.close()
        fixture = null
    }

    @Test fun hidesTheSlotAndKeepsTheContent() {
        open("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("ad-slot"))
        assertNotEquals("none", display("content"))
    }

    @Test fun keepsQuotesInSelectors() {
        // A naive quoting of the CSS into the script would end the literal here.
        open("[data-note=\"it's\"]{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("quoted"))
    }

    @Test fun doesNotHideOnAnotherHost() {
        // Safety net: the handler is registered for a different site and must stay inert.
        open("#ad-slot{display:none!important}", null, "other.example")
        assertNotEquals("none", display("ad-slot"))
        assertNotEquals("none", display("content"))
    }

    @Test fun hasRulesHideTheParentFromTheirOwnNode() {
        // The index emits one rule per selector, so a selector this WebView cannot parse only drops its own rule.
        open(
            "#ad-slot{display:none!important}",
            "#nope:has(:-eddy-unknown){display:none!important}\n#wrap:has(#child){display:none!important}",
            "127.0.0.1",
        )
        assertEquals("none", display("ad-slot"))
        assertEquals("none", display("wrap"))
        assertEquals("inline", display("child"))
    }

    @Test fun oneBadSelectorDropsItsWholeRule() {
        // Why the index never joins selectors with commas: one unparsable selector would take the others with it.
        open(
            "#ad-slot{display:none!important}",
            "#nope:has(:-eddy-unknown),#wrap:has(#child){display:none!important}",
            "127.0.0.1",
        )
        assertEquals("none", display("ad-slot"))
        assertEquals("block", display("wrap"))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(css: String?, cssHas: String?, host: String) {
        val origin = fixture!!.origin
        finished = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val w = WebView(instrumentation.targetContext)
            w.settings.javaScriptEnabled = true
            w.setBackgroundColor(Color.WHITE)
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, url: String) { finished.countDown() }
            }
            view = w
            CosmeticScript.wrap(css, host)?.let { scripts += WebViewCompat.addDocumentStartJavaScript(w, it, setOf("*")) }
            CosmeticScript.wrap(cssHas, host)?.let { scripts += WebViewCompat.addDocumentStartJavaScript(w, it, setOf("*")) }
            w.loadUrl("$origin/ads")
        }
        assertTrue("page did not finish", finished.await(20, TimeUnit.SECONDS))
    }

    private fun display(id: String, inFrame: Boolean = false): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync {
            val doc = if (inFrame) "document.getElementById('frame').contentDocument" else "document"
            view!!.evaluateJavascript("getComputedStyle($doc.getElementById('$id')).display") { value ->
                result = value.trim('"')
                latch.countDown()
            }
        }
        assertTrue("no answer for #$id", latch.await(10, TimeUnit.SECONDS))
        return result
    }
}
