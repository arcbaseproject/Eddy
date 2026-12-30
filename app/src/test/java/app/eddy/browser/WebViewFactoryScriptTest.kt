package app.eddy.browser

import app.eddy.browser.browser.WebViewFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cheap guard on the injected script. It cannot run JavaScript, so it only checks that the expected markers are
 * still there; the real proof is the instrumented [YouTubeShortsAdTest].
 */
class WebViewFactoryScriptTest {
    private val script = WebViewFactory.YOUTUBE_SCRIPT

    @Test fun pruneCoversTheReelSequenceAndThePreRollFields() {
        assertTrue("the reel feed prune is missing", script.contains("reelWatchEndpoint"))
        assertTrue("the ad marker is missing", script.contains("adClientParams"))
        assertTrue("the promoted entry is not dropped from the feed", script.contains("splice"))
        assertFalse(
            "deleting only isAd leaves an empty adClientParams, which mobile YouTube still draws as an ad",
            script.contains("isAd"),
        )
        assertTrue("the nested reel sequence shape is missing", script.contains("reelWatchSequenceResponse"))
        assertTrue("pre-roll placements are missing", script.contains("adPlacements"))
        assertTrue("ad slots are missing", script.contains("adSlots"))
        assertTrue("player ads are missing", script.contains("playerAds"))
    }

    @Test fun scriptKeepsTheRecoveryPartsAndNoObserver() {
        assertTrue("the initial player response is not patched any more", script.contains("ytInitialPlayerResponse"))
        assertTrue("fetch responses are not pruned any more", script.contains("Response.prototype.json"))
        assertFalse("an observer belongs to the timer plan, not here", script.contains("MutationObserver"))
    }

}
