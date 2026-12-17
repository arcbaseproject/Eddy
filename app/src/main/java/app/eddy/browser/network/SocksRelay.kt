package app.eddy.browser.network

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import kotlin.concurrent.thread

/** A SOCKS5 proxy on loopback that only forwards bytes; it exists so [resolve] decides which address a host name gets. */
class SocksRelay(private val resolve: (String) -> List<InetAddress>) {
    private val server = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "dns-relay") {
            while (true) {
                try {
                    val client = server.accept()
                    thread(isDaemon = true, name = "dns-relay-conn") { runCatching { client.use(::serve) } }
                } catch (_: IOException) {
                    Thread.sleep(100) // Out of file descriptors: wait for some to close instead of spinning.
                }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = TIMEOUT_MS
        client.tcpNoDelay = true
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        fun bytes(n: Int) = ByteArray(n).also(input::readFully)
        fun reply(code: Int) = output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))

        if (input.readUnsignedByte() != 5) return
        bytes(input.readUnsignedByte())
        output.write(byteArrayOf(5, 0))

        val (_, command, _, type) = bytes(4)
        val target = when (type.toInt()) {
            1 -> bytes(4)
            3 -> bytes(input.readUnsignedByte())
            4 -> bytes(16)
            else -> return reply(8)
        }
        val port = input.readUnsignedShort()
        if (command.toInt() != 1) return reply(7)

        val addresses = try {
            if (type.toInt() == 3) resolve(String(target, Charsets.US_ASCII)) else listOf(InetAddress.getByAddress(target))
        } catch (_: UnknownHostException) {
            return reply(HOST_UNREACHABLE)
        } catch (_: IOException) {
            return reply(1)
        }
        val upstream = addresses.firstNotNullOfOrNull { connect(it, port) } ?: return reply(5)
        upstream.use {
            upstream.tcpNoDelay = true
            reply(0)
            client.soTimeout = 0
            val upload = thread(isDaemon = true, name = "dns-relay-up") { pipe(client, upstream) }
            pipe(upstream, client)
            upload.join()
        }
    }

    private fun connect(address: InetAddress, port: Int): Socket? {
        // NO_PROXY: a plain Socket() would follow socksProxyHost straight back into this relay.
        val socket = Socket(Proxy.NO_PROXY)
        return try {
            socket.apply { connect(InetSocketAddress(address, port), TIMEOUT_MS) }
        } catch (_: IOException) {
            socket.close()
            null
        }
    }

    /** Copies until [from] ends, then passes the end of stream on; an error tears down both directions. */
    private fun pipe(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream(), 32 * 1024)
            to.shutdownOutput()
        } catch (_: IOException) {
            runCatching { from.close() }
            runCatching { to.close() }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000
        const val HOST_UNREACHABLE = 4
    }
}
