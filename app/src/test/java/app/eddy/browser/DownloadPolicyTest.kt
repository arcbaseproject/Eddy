package app.eddy.browser

import app.eddy.browser.downloads.DownloadPolicy
import app.eddy.browser.util.readTextCapped
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.SocketException

class DownloadPolicyTest {
    @Test fun referrerFollowsStrictOriginWhenCrossOrigin() {
        val page = "https://source.example/account?token=test#frag"
        assertEquals("https://source.example/account?token=test", DownloadPolicy.referrerFor(page, "https://source.example/file.zip"))
        assertEquals("https://source.example/", DownloadPolicy.referrerFor(page, "https://cdn.other.example/file.zip"))
        assertNull(DownloadPolicy.referrerFor(page, "http://source.example/file.zip"))
        assertNull(DownloadPolicy.referrerFor("about:blank", "https://a.example/"))
        assertEquals("https://source.example/", DownloadPolicy.referrerFor(page, "https://source.example:8443/f"))
    }

    @Test fun percentDecodingKeepsBinaryBytes() {
        assertArrayEquals(byteArrayOf(0x00, 0xFF.toByte(), 0x80.toByte()), DownloadPolicy.percentDecode("%00%FF%80"))
        assertArrayEquals("a b€".toByteArray(), DownloadPolicy.percentDecode("a%20b€"))
        assertArrayEquals("100%".toByteArray(), DownloadPolicy.percentDecode("100%"))
    }

    @Test fun droppedConnectionsAreRetriedThreeTimesAndOtherErrorsAreNot() {
        var calls = 0
        val result = runBlocking {
            DownloadPolicy.retryDropped(0) { if (++calls < 3) throw SocketException("Connection reset") else "done" }
        }
        assertEquals("done", result)

        calls = 0
        assertThrows(SocketException::class.java) {
            runBlocking { DownloadPolicy.retryDropped(0) { calls++; throw SocketException("Connection reset") } }
        }
        assertEquals(3, calls)

        calls = 0
        assertThrows(IOException::class.java) {
            runBlocking { DownloadPolicy.retryDropped(0) { calls++; throw IOException("HTTP 404") } }
        }
        assertEquals(1, calls)
    }

    @Test fun cappedReadRefusesOversizedInput() {
        assertEquals("hello", "hello".byteInputStream().readTextCapped(5))
        assertNull("hello!".byteInputStream().readTextCapped(5))
    }
}
