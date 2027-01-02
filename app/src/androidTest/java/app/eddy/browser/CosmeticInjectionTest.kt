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
import app.eddy.browser.browser.WebViewFactory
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
        "<div id='builtin-slot' class='ad-slot'>Ad</div>" + // matched by the built-in selectors, not by a list
        "<div id='wrap'><span id='child'>text</span></div>" +
        "<div id='quoted' data-note=\"it's\">quoted</div>" +
        "<div id='content'>Content</div>"

    @Before fun setUp() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        fixture = HttpFixture(routes = mapOf(
            "/ads" to HttpFixture.Page(page),
            "/other" to HttpFixture.Page(page),
            // A page that forbids inline styles: any style element we add there is dropped by the CSP.
            "/strict" to HttpFixture.Page(page, headers = mapOf("Content-Security-Policy" to "style-src 'self'")),
        ))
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

    @Test fun hasRulesHideTheParentFromTheirOwnSheet() {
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

    @Test fun paintsIntoThePageThatIsAlreadyLoaded() {
        // The cold start without any timing: the page is loaded before its rules exist, then they arrive.
        // A document-start script reaches only the next document, so the browser paints the live page instead.
        open(null, null, "127.0.0.1")
        assertNotEquals("none", display("ad-slot"))
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("ad-slot"))
    }

    @Test fun paintingTwiceKeepsOneSheetAndTheNewestRules() {
        // A cold start installs several rule sets in a row, and each one paints again.
        open(null, null, "127.0.0.1")
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        paint("#wrap{display:none!important}", null, "127.0.0.1")
        assertEquals("1", ownedSheets("cosmetic"))
        assertEquals("none", display("wrap"))
        // The sheet is replaced, not added to: the first rule no longer applies.
        assertNotEquals("none", display("ad-slot"))
    }

    @Test fun paintingNothingRemovesTheSheet() {
        // A list the user turns off, or the site's blocking switch: the rules are gone, so the sheet has to go.
        open(null, null, "127.0.0.1")
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("ad-slot"))
        paint(null, null, "127.0.0.1")
        assertEquals("0", ownedSheets("cosmetic"))
        assertNotEquals("none", display("ad-slot"))
    }

    @Test fun paintingStaysInertOnAnotherHost() {
        open(null, null, "127.0.0.1")
        paint("#ad-slot{display:none!important}", null, "other.example")
        assertNotEquals("none", display("ad-slot"))
    }

    @Test fun hasRulesPaintIntoTheirOwnSheet() {
        open(null, null, "127.0.0.1")
        paint("#ad-slot{display:none!important}", "#wrap:has(#child){display:none!important}", "127.0.0.1")
        assertEquals("1", ownedSheets("cosmetic"))
        assertEquals("1", ownedSheets("cosmetic-has"))
        assertEquals("none", display("wrap"))
        assertEquals("none", display("ad-slot"))
    }

    @Test fun hidesOnAPageThatForbidsInlineStyles() {
        // style-src without 'unsafe-inline' drops every style element added to the page, ours included.
        // A constructed stylesheet is not checked by that directive, so the slot disappears here too.
        open("#ad-slot{display:none!important}", null, "127.0.0.1", "/strict")
        assertEquals("none", display("ad-slot"))
        assertEquals("0", js("document.querySelectorAll('style').length"))
        // The page is really under that policy: a style element added here has to stay without effect,
        // otherwise this test would keep passing if the fixture ever stopped sending the header.
        js("(function(){var s=document.createElement('style');s.textContent='#content{color:red}';" +
            "document.head.appendChild(s);return 'ok'})()")
        assertNotEquals("rgb(255, 0, 0)", js("getComputedStyle(document.getElementById('content')).color"))
    }

    @Test fun paintsIntoAPageThatForbidsInlineStyles() {
        // The same for a rule set that arrives after the document started: that path goes through
        // evaluateJavascript instead of a document-start script, and has to survive the CSP as well.
        open(null, null, "127.0.0.1", "/strict")
        assertNotEquals("none", display("ad-slot"))
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("ad-slot"))
    }

    @Test fun keepsThePagesOwnSheets() {
        // Replacing our sheet means rewriting the array; a sheet the page adopted itself has to stay,
        // or the page would lose its own styles every time a rule set arrives.
        open(null, null, "127.0.0.1")
        js("(function(){var s=new CSSStyleSheet();s.replaceSync('#content{color:red}');" +
            "document.adoptedStyleSheets=[s];return 'ok'})()")
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        paint("#wrap{display:none!important}", null, "127.0.0.1")
        assertEquals("1", ownedSheets("cosmetic"))
        assertTrue(js("String(document.adoptedStyleSheets.length)").toInt() >= 2)
        assertEquals("rgb(255, 0, 0)", js("getComputedStyle(document.getElementById('content')).color"))
    }

    @Test fun givesTheSheetBackWhenThePageThrowsItAway() {
        // A page that replaces the array instead of appending to it takes our sheets out. The next rule set
        // adopts new ones, so the loss lasts only until then - not until the page is reloaded.
        open(null, null, "127.0.0.1")
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("none", display("ad-slot"))
        assertEquals("none", display("builtin-slot"))
        js("(function(){document.adoptedStyleSheets=[];return 'ok'})()")
        assertNotEquals("none", display("ad-slot"))
        assertNotEquals("none", display("builtin-slot"))
        paint("#ad-slot{display:none!important}", null, "127.0.0.1")
        assertEquals("1", ownedSheets("cosmetic"))
        // The built-in sheet is registered at page start only, so this repaint is the one path back for it.
        assertEquals("1", ownedSheets("builtin"))
        assertEquals("none", display("ad-slot"))
        assertEquals("none", display("builtin-slot"))
    }

    @Test fun appliesToTheNextNavigationAsWell() {
        // Back and forward never pass the code that prepares a load, so the browser re-registers on every page
        // start instead. That only works because a handler added before a navigation reaches that document too.
        openView()
        load("/ads")
        assertNotEquals("none", display("ad-slot"))
        register("#ad-slot{display:none!important}", null, "127.0.0.1")
        load("/ads")
        assertEquals("none", display("ad-slot"))
    }

    @Test fun appliesToBackNavigationOnAnotherHostAfterRegisteringBeforehand() {
        // A history move never passes load(), and a script added at page start reaches only the next document.
        // So the browser reads the target from the history list and registers before it leaves the page;
        // the target here is another host, which the guard of the first host's script would not cover.
        openView()
        load("/other", aliasOrigin())
        load("/ads")
        assertNotEquals("none", display("ad-slot"))
        register("#ad-slot{display:none!important}", null, "localhost")
        back()
        assertEquals("none", display("ad-slot"))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openView() {
        instrumentation.runOnMainSync {
            val w = WebView(instrumentation.targetContext)
            w.settings.javaScriptEnabled = true
            w.setBackgroundColor(Color.WHITE)
            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, url: String) { finished.countDown() }
            }
            view = w
        }
    }

    private fun register(css: String?, cssHas: String?, host: String) {
        instrumentation.runOnMainSync {
            val w = view!!
            // The three rule sets live in stylesheets of their own, exactly as the browser registers them.
            CosmeticScript.builtIn(WebViewFactory.COSMETIC_CSS)
                ?.let { scripts += WebViewCompat.addDocumentStartJavaScript(w, it, setOf("*")) }
            CosmeticScript.wrap(css, host)?.let { scripts += WebViewCompat.addDocumentStartJavaScript(w, it, setOf("*")) }
            CosmeticScript.wrapHas(cssHas, host)?.let { scripts += WebViewCompat.addDocumentStartJavaScript(w, it, setOf("*")) }
        }
    }

    /** The same fixture under a second host name, so a history move can cross hosts. */
    private fun aliasOrigin() = fixture!!.origin.replace("127.0.0.1", "localhost")

    private fun load(path: String, origin: String = fixture!!.origin) {
        finished = CountDownLatch(1)
        instrumentation.runOnMainSync { view!!.loadUrl(origin + path) }
        assertTrue("page did not finish", finished.await(20, TimeUnit.SECONDS))
    }

    private fun back() {
        finished = CountDownLatch(1)
        instrumentation.runOnMainSync { view!!.goBack() }
        assertTrue("page did not finish", finished.await(20, TimeUnit.SECONDS))
    }

    private fun open(css: String?, cssHas: String?, host: String, path: String = "/ads") {
        openView()
        register(css, cssHas, host)
        load(path)
    }

    /**
     * A rule set arriving after the document started: what the browser does on a cold start, when the lists
     * were still being parsed while the page loaded. The scripts are the ones the document-start path registers.
     */
    private fun paint(css: String?, cssHas: String?, host: String) {
        listOfNotNull(
            CosmeticScript.builtIn(WebViewFactory.COSMETIC_CSS),
            CosmeticScript.paint(css, host),
            CosmeticScript.paintHas(cssHas, host),
        ).forEach { js(it) }
    }

    private fun display(id: String): String = js("getComputedStyle(document.getElementById('$id')).display")

    /** The sheets we own for [node]: adopted sheets identify themselves, the page's own sheets do not. */
    private fun ownedSheets(node: String): String =
        js("document.adoptedStyleSheets.filter(function(s){return s.eddy==='$node'}).length")

    /** Runs [script] in the page and waits for its value, so no test has to sleep for anything. */
    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        instrumentation.runOnMainSync {
            view!!.evaluateJavascript(script) { value ->
                result = value.trim('"')
                latch.countDown()
            }
        }
        assertTrue("no answer to $script", latch.await(10, TimeUnit.SECONDS))
        return result
    }
}
