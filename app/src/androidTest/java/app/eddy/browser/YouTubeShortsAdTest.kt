package app.eddy.browser

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.eddy.browser.browser.WebViewFactory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A promoted Short is only recognisable inside the reel sequence response, under
 * `entries[].command.reelWatchEndpoint.adClientParams`. Mobile YouTube keeps showing the "Sponsored" chrome
 * while that object exists at all, so the script drops the whole entry instead of the `isAd` flag; hiding the
 * slot with CSS would only leave an empty reel item behind. Everything runs against the loopback fixture.
 */
class YouTubeShortsAdTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var fixture: HttpFixture
    private var view: WebView? = null

    private val shortsPath = "/shorts.html"
    private val sequencePath = "/youtubei/v1/reel/reel_watch_sequence"
    private val rootPath = "/reel/root-entries"
    private val playerPath = "/player"

    /** The reel sequence as the site sends it: one promoted entry, then a real one. */
    private val entries = """{"command":{"reelWatchEndpoint":{"videoId":"v1","adClientParams":{"isAd":true}}}},""" +
        """{"command":{"reelWatchEndpoint":{"videoId":"v2"}}}"""
    private val reelSequence = """{"reelWatchSequenceResponse":{"entries":[$entries]}}"""
    /** The same marker at the document root, the shape uBlock Origin's json-prune rule names. */
    private val rootEntries = """{"entries":[$entries]}"""
    /** A player response keeps every foreign key; only the ad fields may disappear. */
    private val playerResponse = """
        {"playbackTracking":{"videostatsPlaybackUrl":"p"},
         "streamingData":{"formats":[{"itag":18}]},
         "videoDetails":{"videoId":"abc"},
         "adPlacements":[{"adVideoId":"a"}]}
    """.trimIndent()
    /** Two responses come through `fetch`, one through `JSON.parse`, so one page covers both patched transports. */
    private val shortsPage = """
        <!doctype html><title>Shorts</title><script>
        window.__done = false;
        (async function() {
          var out = {};
          var sequence = await fetch('$sequencePath'); out.sequence = await sequence.json();
          var root = await fetch('$rootPath'); out.rootEntries = await root.json();
          var player = await fetch('$playerPath'); out.player = await player.json();
          out.parsed = JSON.parse('{"entries":[$entries]}');
          window.__result = JSON.stringify(out);
          window.__done = true;
        })().catch(function(e) { window.__error = 'failed: ' + e; window.__done = true; });
        </script>
    """.trimIndent()
    private val pages = mapOf(
        shortsPath to HttpFixture.Page(shortsPage),
        sequencePath to HttpFixture.Page.json(reelSequence),
        rootPath to HttpFixture.Page.json(rootEntries),
        playerPath to HttpFixture.Page.json(playerResponse),
    )

    @Before fun start() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        fixture = HttpFixture(routes = pages)
    }

    @After fun stop() {
        view?.let { web -> instrumentation.runOnMainSync { web.destroy() } }
        fixture.close()
    }

    @Test fun reelSequenceResponseDropsTheAdEntry() = withScriptPage { page ->
        val sequence = page.getJSONObject("sequence")
        val entries = sequence.getJSONObject("reelWatchSequenceResponse").getJSONArray("entries")
        assertEquals("only the real short is left", 1, entries.length())
        assertEquals("v2", endpoint(entries, 0).getString("videoId"))
        assertFalse("the promoted entry left a marker behind", sequence.toString().contains("adClientParams"))
    }

    @Test fun rootEntriesDropTheAdEntry() = withScriptPage { page ->
        val root = page.getJSONObject("rootEntries")
        val entries = root.getJSONArray("entries")
        assertEquals("only the real short is left", 1, entries.length())
        assertEquals("v2", endpoint(entries, 0).getString("videoId"))
        assertFalse("the promoted entry left a marker behind", root.toString().contains("adClientParams"))
    }

    @Test fun jsonParsePathDropsTheEntryLikeTheFetchPath() = withScriptPage { page ->
        val parsed = page.getJSONObject("parsed")
        val entries = parsed.getJSONArray("entries")
        assertEquals("only the real short is left", 1, entries.length())
        assertEquals("v2", endpoint(entries, 0).getString("videoId"))
        assertFalse("the promoted entry left a marker behind", parsed.toString().contains("adClientParams"))
    }

    @Test fun playerResponseKeepsItsForeignKeys() = withScriptPage { page ->
        val player = page.getJSONObject("player")
        assertFalse("the pre-roll fields are pruned", player.has("adPlacements"))
        assertTrue("playback tracking survived", player.has("playbackTracking"))
        assertTrue("streaming data survived", player.has("streamingData"))
        assertEquals("abc", player.getJSONObject("videoDetails").getString("videoId"))
    }

    private fun endpoint(entries: JSONArray, index: Int): JSONObject =
        entries.getJSONObject(index).getJSONObject("command").getJSONObject("reelWatchEndpoint")

    private fun withScriptPage(check: (JSONObject) -> Unit) {
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            web = WebView(instrumentation.targetContext)
            web.settings.javaScriptEnabled = true
            // The registered source, not the bare filter: a broken composition has to fail here too.
            // A loopback origin carries a port, which is not an accepted match pattern; "*" keeps the fixture simple.
            WebViewCompat.addDocumentStartJavaScript(web, WebViewFactory.YOUTUBE_SCRIPT, setOf("*"))
            web.loadUrl(fixture.origin + "/shorts.html")
        }
        view = web
        check(JSONObject(awaitResult(web)))
    }

    private fun awaitResult(web: WebView): String {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < until) {
            val probe = eval(web, "window.__done ? (window.__error || window.__result) : ''")
            if (probe.length > 2) {
                // evaluateJavascript hands back a JSON literal, so unwrap it before failing or returning.
                val text = JSONObject("{\"t\":$probe}").getString("t")
                if (text.startsWith("failed:")) fail("the fixture page could not load: $text")
                return text
            }
            Thread.sleep(50)
        }
        throw AssertionError("the fixture page never finished: " + eval(web, "document.documentElement.outerHTML.slice(0, 200)"))
    }

    private fun eval(web: WebView, js: String): String {
        var out = ""
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync { web.evaluateJavascript(js) { value -> out = value ?: ""; latch.countDown() } }
        latch.await(20, TimeUnit.SECONDS)
        return out
    }
}
