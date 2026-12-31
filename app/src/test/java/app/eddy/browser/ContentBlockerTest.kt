package app.eddy.browser

import app.eddy.browser.privacy.ContentBlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class ContentBlockerTest {
    @Test fun parsesHostsPlainAndAdblockLines() {
        assertEquals("ads.example.com", ContentBlocker.parseLine("0.0.0.0 ads.example.com"))
        assertEquals("ads.example.com", ContentBlocker.parseLine("127.0.0.1\tAds.Example.com # comment"))
        assertEquals("tracker.net", ContentBlocker.parseLine("tracker.net"))
        assertEquals("ads.example.org", ContentBlocker.parseLine("||ads.example.org^"))
        assertEquals("ads.example.org", ContentBlocker.parseLine("||ads.example.org^\$third-party"))
    }

    @Test fun ignoresNonDomainRules() {
        assertNull(ContentBlocker.parseLine("# comment"))
        assertNull(ContentBlocker.parseLine("! adblock comment"))
        assertNull(ContentBlocker.parseLine("@@||allowed.com^"))
        assertNull(ContentBlocker.parseLine("||example.com/banner/*"))
        for (cosmetic in listOf("example.com##.ad", "example.com#@#.ad", "example.com#?#.ad", "example.com#$#.ad")) {
            assertNull(cosmetic, ContentBlocker.parseLine(cosmetic))
        }
        assertNull(ContentBlocker.parseLine("0.0.0.0 0.0.0.0"))
        assertNull(ContentBlocker.parseLine("localhost"))
        assertNull(ContentBlocker.parseLine("10.0.0.1"))
        for (bad in listOf("-ads.com", "ads-.com", "ads..com", ".ads.com", "ads.com.", "a_d.com")) {
            assertNull(bad, ContentBlocker.parseLine("||$bad^"))
        }
        assertEquals("a-d.1x.com", ContentBlocker.parseLine("||a-d.1x.com^"))
    }

    @Test fun readsDownloadedListsAndStopsPastTheSizeLimit() {
        val list = "! comment\n0.0.0.0 ads.example.com\n\ntracker.net\n" +
            "||ads.example.org^\$third-party\n||ads.example.net/banner/*\nexample.com##.ad\n"
        assertEquals(
            // Hosts and domain rules become domains; scope-carrying rules stay verbatim; cosmetics are dropped.
            setOf("ads.example.com", "tracker.net", "ads.example.org", "||ads.example.net/banner/*"),
            ContentBlocker.readDomains(BufferedReader(StringReader(list))),
        )
        // Past the cap a runaway list fails instead of growing without bound.
        assertThrows(IllegalStateException::class.java) {
            ContentBlocker.readDomains(BufferedReader(StringReader(list)), maxBytes = 40)
        }
    }

    @Test fun firstPartyRequestsAreNeverThirdParty() {
        assertFalse(ContentBlocker.isThirdParty("cdn.example.com", "www.example.com"))
        assertTrue(ContentBlocker.isThirdParty("ads.tracker.net", "www.example.com"))
        assertFalse(ContentBlocker.isThirdParty("ads.tracker.net", ""))
    }
}
