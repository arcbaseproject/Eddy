package app.eddy.browser

import app.eddy.browser.privacy.CompiledRules
import app.eddy.browser.privacy.CosmeticRule
import app.eddy.browser.privacy.DomainSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CompiledRulesTest {
    private fun tempFile() = File.createTempFile("compiled", ".bin").apply { deleteOnExit() }

    private fun write(file: File, stamp: Long = 7L) = CompiledRules.write(
        file, stamp,
        ads = DomainSet.build(listOf("ads.example.com", "doubleclick.net")),
        trackers = DomainSet.build(listOf("tracker.example.org")),
        adUrls = listOf("||ads.example.com/x.js"),
        trackerUrls = listOf("||track.example.org^"),
        cosmetic = listOf(
            CosmeticRule(listOf("example.com", "www.example.com"), ".ad-slot", false),
            CosmeticRule(emptyList(), "#banner", false),
            CosmeticRule(listOf("example.com"), ".kept", true),
        ),
    )

    @Test fun readsBackWhatWasWritten() {
        val file = tempFile()
        write(file)
        val snapshot = CompiledRules.read(file, 7L)
        assertNotNull(snapshot)
        snapshot!!
        assertEquals(listOf("ads.example.com", "doubleclick.net"), snapshot.ads.toList())
        assertEquals(listOf("tracker.example.org"), snapshot.trackers.toList())
        assertEquals(listOf("||ads.example.com/x.js"), snapshot.adUrls)
        assertEquals(listOf("||track.example.org^"), snapshot.trackerUrls)
        assertEquals(3, snapshot.cosmetic.size)
        assertEquals(listOf("example.com", "www.example.com"), snapshot.cosmetic[0].domains)
        assertEquals(".ad-slot", snapshot.cosmetic[0].selector)
        assertFalse(snapshot.cosmetic[0].exception)
        assertTrue(snapshot.cosmetic[1].domains.isEmpty())
        assertEquals("#banner", snapshot.cosmetic[1].selector)
        assertEquals(".kept", snapshot.cosmetic[2].selector)
        // Only the un-hiding form flips, so a lost flag would hide what the list un-hides.
        assertTrue(snapshot.cosmetic[2].exception)
    }

    @Test fun anotherBuildIsIgnored() {
        val file = tempFile()
        write(file, stamp = 7L)
        assertNull(CompiledRules.read(file, 8L))
    }

    @Test fun aTruncatedFileIsIgnored() {
        val file = tempFile()
        write(file)
        val cut = (file.length() / 2).toInt()
        file.writeBytes(file.readBytes().copyOf(cut))
        assertNull(CompiledRules.read(file, 7L))
    }

    @Test fun aMissingFileIsIgnored() {
        assertNull(CompiledRules.read(File(tempFile().parentFile, "does-not-exist.bin"), 7L))
    }

    @Test fun anotherVersionIsIgnored() {
        val file = tempFile()
        write(file)
        val bytes = file.readBytes()
        bytes[3] = (bytes[3].toInt() + 1).toByte()
        file.writeBytes(bytes)
        assertNull(CompiledRules.read(file, 7L))
    }
}
