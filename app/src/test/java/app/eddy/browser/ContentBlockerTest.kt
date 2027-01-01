package app.eddy.browser

import app.eddy.browser.privacy.ContentBlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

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
            "||ads.example.org^\$third-party\n||ads.example.net/banner/*\nexample.com##.ad\nexample.com##+js(x)\n"
        assertEquals(
            // Hosts and domain rules become domains; scope-carrying and element-hiding rules stay verbatim; scriptlets are dropped.
            setOf("ads.example.com", "tracker.net", "ads.example.org", "||ads.example.net/banner/*", "example.com##.ad"),
            ContentBlocker.readDomains(ByteArrayInputStream(list.toByteArray())),
        )
    }

    @Test fun stopsAtTheCapWithoutWaitingForALineBreak() {
        val body = SingleLine(8 * 1024 * 1024)
        assertThrows(IllegalStateException::class.java) {
            ContentBlocker.readDomains(body, maxBytes = 64 * 1024)
        }
        // The cap is enforced while reading, so only a buffer worth of bytes was ever held.
        assertTrue("served ${body.served}", body.served < 1024 * 1024)
    }

    @Test fun theCapCountsDecompressedBytes() {
        // A small gzip body that unpacks to 4 MB: its declared length says nothing about the real size.
        val gz = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { out ->
                repeat(256) { out.write(ByteArray(16 * 1024) { 'a'.code.toByte() }) }
            }
        }.toByteArray()
        assertThrows(IllegalStateException::class.java) {
            ContentBlocker.readDomains(GZIPInputStream(ByteArrayInputStream(gz)), maxBytes = 256L * 1024)
        }
    }

    @Test fun firstPartyRequestsAreNeverThirdParty() {
        assertFalse(ContentBlocker.isThirdParty("cdn.example.com", "www.example.com"))
        assertTrue(ContentBlocker.isThirdParty("ads.tracker.net", "www.example.com"))
        assertFalse(ContentBlocker.isThirdParty("ads.tracker.net", ""))
    }

    /** Ends only when its budget runs out and never sends a line break, so the whole body is one line. */
    private class SingleLine(private val total: Int) : InputStream() {
        var served = 0

        override fun read(): Int = if (served < total) { served++; 'a'.code } else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = minOf(len, total - served)
            if (n <= 0) return -1
            b.fill('a'.code.toByte(), off, off + n)
            served += n
            return n
        }
    }
}
