package app.eddy.browser

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.eddy.browser.browser.sites.YouTubeAds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The ad handler mutes and fast-forwards whatever video sits under `.ad-showing`, and it has to put the
 * remembered element back. Two ads in a row replace that element while the class stays set; without a restore
 * before the new element is recorded, the second ad stays muted and fast-forwarded once it ends. Everything
 * runs against the loopback fixture, and no media is loaded — `muted` and `playbackRate` are settable without
 * a source, and the 300 ms check finds the ad without a `play` event.
 *
 * Not covered here: the case where the ad and the content video sit in the DOM at the same time. The check
 * takes the first match in document order, so only the replaced-element shape is exercised; the real page is
 * checked by hand.
 */
class YouTubeAdTimerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var fixture: HttpFixture
    private var view: WebView? = null

    private val adPath = "/ad.html"

    private val adPage = """
        <!doctype html><title>Ad</title>
        <div id="movie_player" class="html5-video-player ad-showing">
          <video id="ad1"></video>
          <button id="skip" class="ytp-skip-ad-button" onclick="window.skipped=(window.skipped||0)+1"></button>
        </div>
    """.trimIndent()

    @Before fun start() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        fixture = HttpFixture(routes = mapOf(adPath to HttpFixture.Page(adPage)))
    }

    @After fun stop() {
        view?.let { web -> instrumentation.runOnMainSync { web.destroy() } }
        // An unsupported DOCUMENT_START_SCRIPT skips the test in @Before, which leaves the fixture unset.
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun restoresTheNewAdVideoAfterTwoAdsInARow() = withScriptPage { web ->
        awaitTrue(web, "document.getElementById('ad1').muted === true")

        // A second ad reuses the player slot: fresh video element, the `ad-showing` class never goes away.
        eval(
            web,
            "var p=document.getElementById('movie_player'),o=document.getElementById('ad1')," +
                "n=document.createElement('video');n.id='ad2';p.replaceChild(n,o);",
        )
        awaitTrue(web, "!!document.getElementById('ad2') && document.getElementById('ad2').muted === true")

        // The end of the second ad restores the video that is in the player, not the detached one from before.
        eval(web, "document.getElementById('movie_player').classList.remove('ad-showing')")
        awaitTrue(web, "document.getElementById('ad2').muted === false")
        assertEquals(1.0, number(web, "document.getElementById('ad2').playbackRate"), 0.001)
    }

    private fun withScriptPage(check: (WebView) -> Unit) {
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            web = WebView(instrumentation.targetContext)
            web.settings.javaScriptEnabled = true
            // A loopback origin carries a port, which is not an accepted match pattern; "*" keeps the fixture simple.
            WebViewCompat.addDocumentStartJavaScript(web, YouTubeAds.SCRIPT, setOf("*"))
            web.loadUrl(fixture.origin + adPath)
        }
        view = web
        check(web)
    }

    private fun awaitTrue(web: WebView, condition: String) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < until) {
            if (eval(web, "!!($condition)") == "true") return
            Thread.sleep(50)
        }
        throw AssertionError(
            "never became true: $condition (page: " + eval(web, "document.documentElement.outerHTML.slice(0, 200)") + ")",
        )
    }

    private fun number(web: WebView, js: String) = eval(web, js).toDoubleOrNull() ?: Double.NaN

    /** `evaluateJavascript` hands values back as JSON, so numbers arrive as numbers and booleans as `true`/`false`. */
    private fun eval(web: WebView, js: String): String {
        var out = ""
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync { web.evaluateJavascript(js) { value -> out = value ?: ""; latch.countDown() } }
        latch.await(20, TimeUnit.SECONDS)
        assertTrue("no answer for: $js", out.isNotEmpty())
        return out
    }
}
