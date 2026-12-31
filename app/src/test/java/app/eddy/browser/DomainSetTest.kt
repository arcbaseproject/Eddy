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

    @Test fun crossesBlockBoundaries() {
        // The offsets are gone: every sixteenth entry starts a block and carries its own bytes.
        val hosts = (1..100).map { "host$it.example.com" } + listOf("zzz.example.com", "aaa.example.com")
        val domains = DomainSet.build(hosts)
        assertEquals(hosts.size, domains.size)
        for (host in hosts) assertTrue(host, domains.contains(host))
        assertFalse(domains.contains("host0.example.com"))
        assertFalse(domains.contains("host101.example.com"))
        assertEquals(hosts.sorted().first(), domains.toList().first())
    }

    @Test fun mergesTwoSetsWithoutDuplicates() {
        // What a list update does: the segments of all enabled lists become one set.
        val a = set("ads.example.com", "doubleclick.net", "shared.example.org")
        val b = set("shared.example.org", "tracker.example.net")
        val merged = DomainSet.merge(listOf(a, b))
        assertEquals(4, merged.size)
        assertEquals(listOf("ads.example.com", "doubleclick.net", "shared.example.org", "tracker.example.net"), merged.toList())
        for (host in listOf("ads.example.com", "doubleclick.net", "shared.example.org", "tracker.example.net")) {
            assertTrue(host, merged.contains(host))
        }
        assertEquals(a.toList(), DomainSet.merge(listOf(a)).toList())
        assertEquals(0, DomainSet.merge(listOf(DomainSet.Empty)).size)
    }

    @Test fun reportsThePositionOfAHost() {
        // The element-hiding store needs the position, the request blocker only the yes/no answer.
        val domains = set("a.example.com", "b.example.com", "c.example.com")
        assertEquals(0, domains.indexOf("a.example.com"))
        assertEquals(2, domains.indexOf("c.example.com"))
        assertEquals(-1, domains.indexOf("d.example.com"))
    }
}
