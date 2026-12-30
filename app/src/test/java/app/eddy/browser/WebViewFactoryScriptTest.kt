package app.eddy.browser

import app.eddy.browser.browser.WebViewFactory
import app.eddy.browser.browser.sites.YouTubeAds
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cheap guard on the injected script. It cannot run JavaScript, so it only checks that the expected markers are
 * still there; the real proof is the instrumented [YouTubeShortsAdTest].
 */
class WebViewFactoryScriptTest {
    private val script = YouTubeAds.SCRIPT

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

    @Test fun hasSelectorLivesOutsideTheBaseStylesheet() {
        val hasCss = YouTubeAds.CSS
        assertTrue("the Shorts ad slot rule is missing", hasCss.contains(":has("))
        assertTrue("the rule no longer targets the Shorts ad slot", hasCss.startsWith("#shorts-inner-container"))
        assertFalse(
            "a :has() selector in the base sheet would switch off all ad hiding on WebViews without :has()",
            WebViewFactory.COSMETIC_CSS.contains(":has("),
        )
    }

    @Test fun theRegisteredSourceRunsBothStatements() {
        val registered = WebViewFactory.YOUTUBE_SCRIPT
        assertTrue(
            "the site sheet is not part of the registered source",
            registered.contains("add('" + YouTubeAds.CSS + "')"),
        )
        assertTrue(
            "two IIFEs without a separator are parsed as one call chain, so the filter would never run",
            registered.contains("})();(function"),
        )
        assertTrue("the response filter is not part of the registered source", registered.endsWith(YouTubeAds.SCRIPT))
    }

    @Test fun everyInjectedSheetGetsItsOwnMarkedNode() {
        val composed = WebViewFactory.styleScript(WebViewFactory.COSMETIC_CSS, YouTubeAds.CSS)
        assertTrue("the generic sheet is not injected", composed.contains("add('" + WebViewFactory.COSMETIC_CSS + "')"))
        assertTrue("the site sheet is not injected", composed.contains("add('" + YouTubeAds.CSS + "')"))
        assertTrue("the injected nodes are not marked", composed.contains(WebViewFactory.AD_STYLE_ATTRIBUTE))
    }

    @Test fun theStyleMarkerStripsTheInjectedNodeOnly() {
        val site = "<style>body{color:red}</style>"
        val ours = "<style ${WebViewFactory.AD_STYLE_ATTRIBUTE}=\"ad\">.ad{display:none}</style>"
        val stripped = (site + ours).replace(WebViewFactory.AD_STYLE_NODE, "")
        assertFalse("the injected styles survived the strip", stripped.contains("display:none"))
        assertTrue("the site's own styles were removed too", stripped.contains("body{color:red}"))
    }
}
