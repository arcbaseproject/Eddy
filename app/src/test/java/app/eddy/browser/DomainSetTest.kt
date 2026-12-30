package app.eddy.browser

import app.eddy.browser.privacy.DomainSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainSetTest {
    private fun set(vararg domains: String) = DomainSet.build(domains.toList())

    @Test fun findsEveryEntry() {
        val domains = set("ads.example.com", "doubleclick.net", "tracker.example.org")
        assertEquals(3, domains.size)
        for (domain in listOf("ads.example.com", "doubleclick.net", "tracker.example.org")) {
            assertTrue(domain, domains.contains(domain))
        }
    }

    @Test fun sortsAndDeduplicates() {
        // Sorting is what makes the binary search possible; duplicates would break the offset walk.
        val domains = set("b.example.com", "a.example.com", "b.example.com")
        assertEquals(listOf("a.example.com", "b.example.com"), domains.toList())
        assertEquals(2, domains.size)
    }

    @Test fun doesNotMatchLongerOrShorterHosts() {
        val domains = set("example.com")
        assertFalse(domains.contains("notexample.com"))
        assertFalse(domains.contains("example.com.evil.net"))
        assertFalse(domains.contains("example.co"))
        assertFalse(domains.contains("ample.com"))
    }

    @Test fun matchesASuffixOfARequestHost() {
        // What isBlocked needs: google-analytics.com must block www.google-analytics.com and
        // x.y.google-analytics.com, without building a substring per level.
        val domains = set("google-analytics.com")
        assertTrue(domains.contains("www.google-analytics.com", 4))
        assertTrue(domains.contains("x.y.google-analytics.com", 4))
        assertFalse(domains.contains("www.google-analytics.com", 0))
        // Hinter dem Host: kein Absturz, kein Treffer.
        assertFalse(domains.contains("www.google-analytics.com", 25))
    }

    @Test fun anEmptySetMatchesNothing() {
        assertFalse(DomainSet.Empty.contains("example.com"))
        assertEquals(0, DomainSet.Empty.size)
        assertEquals(emptyList<String>(), DomainSet.Empty.toList())
    }

    @Test fun prefixesDoNotConfuseTheSearch() {
        // Byte order vs. "shorter is smaller": "ad.example.com" and "ads.example.com" share a prefix.
        val domains = set("ad.example.com", "ads.example.com", "ads.example.co")
        assertTrue(domains.contains("ad.example.com"))
        assertTrue(domains.contains("ads.example.com"))
        assertTrue(domains.contains("ads.example.co"))
        assertFalse(domains.contains("ads.example.comm"))
    }
}
