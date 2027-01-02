package app.eddy.browser

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Loopback-only pages; tests never depend on a public website. A test that needs its own pages passes them in
 * through [routes], so this class carries no site-specific knowledge.
 */
class HttpFixture(tls: Boolean = false, private val routes: Map<String, Page> = emptyMap()) : AutoCloseable {
    /** An extra loopback page: the exact body, the content type and any headers it is served with. */
    class Page(val body: String, val contentType: String = "text/html", val headers: Map<String, String> = emptyMap()) {
        companion object {
            /** A page the site would serve as JSON. */
            fun json(body: String) = Page(body, "application/json")
        }
    }
    val downloadRedirects = java.util.concurrent.atomic.AtomicInteger()
    private val socket = if (tls) {
        val store = java.security.KeyStore.getInstance("PKCS12")
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets.open("audit-test-only.p12").use {
            store.load(it, "password".toCharArray())
        }
        val keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, "password".toCharArray())
        val context = javax.net.ssl.SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, null, null)
        context.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    } else ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newCachedThreadPool()
    val origin = "${if (tls) "https" else "http"}://127.0.0.1:${socket.localPort}"
    init {
        workers.execute {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                // close() shuts the pool down while a WebView that outlives the fixture still opens connections.
                // A rejection escaping this worker thread would abort the whole instrumentation run, so the
                // connection is dropped instead.
                runCatching { workers.execute {
                    runCatching { client.use {
                        val reader = it.getInputStream().bufferedReader()
                        val request = reader.readLine().orEmpty().split(' ')
                        val path = request.getOrNull(1).orEmpty()
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        routes[path.substringBefore('?')]?.let { page ->
                            val bytes = page.body.toByteArray()
                            val extra = page.headers.entries.joinToString("") { (name, value) -> "$name: $value\r\n" }
                            it.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: ${page.contentType}\r\n$extra" +
                                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            it.getOutputStream().write(bytes)
                            return@use
                        }
                        if (path == "/temporary-download") {
                            val ticket = downloadRedirects.incrementAndGet()
                            it.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: /slow-ticket-$ticket\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            return@use
                        }
                        if (path.startsWith("/slow") || path == "/bad-range") {
                            val out = it.getOutputStream()
                            if (path.startsWith("/slow-ticket-") && headers.containsKey("range")) {
                                out.write("HTTP/1.1 410 Gone\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                return@use
                            }
                            if (path == "/slow-auth" && headers["cookie"] != "auth=yes") {
                                out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                return@use
                            }
                            val total = if (path == "/bad-range") 3 else 2 * 1024 * 1024
                            val requested = headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            val start = if (path == "/bad-range") 0 else requested
                            val partial = requested > 0
                            val range = if (partial) "Content-Range: bytes $start-${total - 1}/$total\r\n" else ""
                            out.write(("HTTP/1.1 ${if (partial) "206 Partial Content" else "200 OK"}\r\n" +
                                "Content-Type: application/octet-stream\r\nContent-Length: ${total - start}\r\n" +
                                "Accept-Ranges: bytes\r\nETag: \"audit\"\r\n${range}Connection: close\r\n\r\n").toByteArray())
                            var sent = start
                            while (sent < total) {
                                val count = minOf(65536, total - sent)
                                out.write(ByteArray(count) { 65 }); out.flush(); sent += count
                                if (path != "/bad-range") Thread.sleep(100)
                            }
                            return@use
                        }
                        if (path == "/auth-redirect" || path == "/auth-target") {
                            val response = if (path == "/auth-redirect") {
                                "HTTP/1.1 302 Found\r\nLocation: ${origin.replace("127.0.0.1", "localhost")}/auth-target\r\nContent-Length: 0\r\n"
                            } else if (headers["cookie"].orEmpty().contains("redirectAuth=yes")) {
                                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 2\r\n"
                            } else {
                                "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n"
                            }
                            it.getOutputStream().write((response + "Connection: close\r\n\r\n").toByteArray())
                            if (path == "/auth-target" && headers["cookie"].orEmpty().contains("redirectAuth=yes")) it.getOutputStream().write("ok".toByteArray())
                            return@use
                        }
                        if (path == "/report.pdf" || path == "/attached.pdf") {
                            val signedIn = headers["cookie"].orEmpty().contains("pdfAuth=yes")
                            val pdf = if (signedIn) onePagePdf() else ByteArray(0)
                            val disposition = if (path == "/attached.pdf") "Content-Disposition: attachment; filename=attached.pdf\r\n" else ""
                            it.getOutputStream().write(("HTTP/1.1 ${if (signedIn) "200 OK" else "401 Unauthorized"}\r\nContent-Type: application/pdf\r\n" +
                                "${disposition}Content-Length: ${pdf.size}\r\nConnection: close\r\n\r\n").toByteArray() + pdf)
                            return@use
                        }
                        val body = when (path.substringBefore('?')) {
                            "/a" -> "<title>A</title><a id='next' href='/b'>Next</a><input id='text'><input id='upload' type='file'><button id='popup' onclick=\"window.open('/b')\">Popup</button>"
                            "/b" -> "<title>B</title><a href='/a'>First</a>"
                            "/post" -> "<title>${request.first()}</title>"
                            "/form" -> "<title>Form</title><form method='post' action='/post'><input name='q' value='hello'><button>Send</button></form>"
                            "/download" -> "audit-download"
                            else -> "<title>Fixture</title>ok"
                        }.toByteArray()
                        val response = when (path) {
                            "/download.php" -> "HTTP/1.1 302 Found\r\nLocation: /report.txt\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            "/report.txt" -> "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            "/redirect" -> "HTTP/1.1 302 Found\r\nLocation: /b\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            "/download" -> "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=audit.txt\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            else -> "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        }
                        runCatching {
                            it.getOutputStream().write(response.toByteArray())
                            if (path != "/redirect" && path != "/download.php") it.getOutputStream().write(body)
                        }
                    } }
                } }.onFailure { runCatching { client.close() } }
            }
        }
    }
    private fun onePagePdf(): ByteArray {
        val document = android.graphics.pdf.PdfDocument()
        document.finishPage(document.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(100, 100, 1).create()))
        return java.io.ByteArrayOutputStream().also { document.writeTo(it); document.close() }.toByteArray()
    }

    override fun close() { socket.close(); workers.shutdownNow() }
}
