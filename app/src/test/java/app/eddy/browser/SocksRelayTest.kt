package app.eddy.browser

import app.eddy.browser.network.SocksRelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.concurrent.thread

class SocksRelayTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val asked = mutableListOf<String>()
    private val relay = SocksRelay { host ->
        asked += host
        if (host == "site.test") listOf(loopback) else throw UnknownHostException(host)
    }

    private fun connect(host: String, port: Int) =
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, relay.port))).apply {
            soTimeout = 5_000
            connect(InetSocketAddress.createUnresolved(host, port), 5_000)
        }

    @Test fun resolvesTheNameItselfAndForwardsBothWays() {
        ServerSocket(0, 1, loopback).use { site ->
            // Answers only after the client's end of stream, so this also covers half-closed connections.
            thread(isDaemon = true) { site.accept().use { s -> s.getOutputStream().write(s.getInputStream().readBytes().reversedArray()) } }
            connect("site.test", site.localPort).use { s ->
                s.getOutputStream().write("abc".toByteArray())
                s.shutdownOutput()
                assertEquals("cba", String(s.getInputStream().readBytes()))
            }
        }
        assertEquals(listOf("site.test"), asked)
    }

    @Test fun unknownNameFailsTheConnection() {
        assertThrows(SocketException::class.java) { connect("missing.test", 80) }
    }
}
