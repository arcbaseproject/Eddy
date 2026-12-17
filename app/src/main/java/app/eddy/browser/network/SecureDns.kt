package app.eddy.browser.network

import android.os.SystemClock
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import app.eddy.browser.data.models.DnsServer
import app.eddy.browser.util.UrlUtils
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * DNS over HTTPS for Eddy alone. WebView has no DNS setting, but a SOCKS5 proxy is handed host names unresolved,
 * so Eddy's traffic goes through an in-process [SocksRelay] that looks names up with the chosen server.
 */
object SecureDns {
    private class Cached(val addresses: List<InetAddress>, val expires: Long)

    @Volatile private var server = DnsServer.SYSTEM
    private val relay by lazy { SocksRelay(::resolve) }
    private val cache = ConcurrentHashMap<String, Cached>()

    val active: Boolean get() = server != DnsServer.SYSTEM
    val supported: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    /** Covers Eddy's own requests (suggestions, icons, lists, downloads), which follow the JVM's proxy properties. */
    fun use(choice: DnsServer) {
        server = choice
        cache.clear()
        if (active) {
            System.setProperty("socksProxyPort", relay.port.toString())
            System.setProperty("socksProxyHost", "127.0.0.1")
        } else {
            System.clearProperty("socksProxyHost")
            System.clearProperty("socksProxyPort")
        }
    }

    /** [use], plus web pages. Returns once WebView has switched, so no page loads over the previous DNS. */
    suspend fun apply(choice: DnsServer) {
        val wasActive = active
        use(choice)
        if (!active && !wasActive || !supported) return
        suspendCancellableCoroutine { done ->
            val resume = Runnable { if (done.isActive) done.resume(Unit) }
            if (active) {
                val config = ProxyConfig.Builder().addProxyRule("socks://127.0.0.1:${relay.port}").build()
                ProxyController.getInstance().setProxyOverride(config, Runnable::run, resume)
            } else {
                ProxyController.getInstance().clearProxyOverride(Runnable::run, resume)
            }
        }
    }

    /** True when the chosen server's last answer for [host] was that it has no address. */
    fun isUnknown(host: String): Boolean = cache[host]?.addresses?.isEmpty() == true

    private fun resolve(host: String): List<InetAddress> {
        // IP literals need no lookup, and only the local network knows its own names.
        val local = ':' in host || host.last().isDigit() || UrlUtils.isLocalHost("http://$host")
        if (!active || local) return InetAddress.getAllByName(host).toList()
        cache[host]?.takeIf { it.expires > SystemClock.elapsedRealtime() }?.let { return it.addresses.ifEmpty { throw UnknownHostException(host) } }
        // shortcut: IPv6 only when a site has no IPv4; race both if IPv6-only networks without NAT64 matter.
        val found = query(host, "A", 1) ?: query(host, "AAAA", 28) ?: Cached(emptyList(), SystemClock.elapsedRealtime() + 5_000)
        if (cache.size > 1000) cache.clear()
        cache[host] = found
        return found.addresses.ifEmpty { throw UnknownHostException(host) }
    }

    private fun query(host: String, type: String, code: Int): Cached? {
        val url = URL("${server.url ?: return null}?name=${URLEncoder.encode(host, "UTF-8")}&type=$type")
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Accept", "application/dns-json")
        val json = try {
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: JSONException) {
            throw IOException(e)
        }
        val answers = json.optJSONArray("Answer") ?: return null
        val records = (0 until answers.length()).map(answers::getJSONObject).filter { it.optInt("type") == code }
        // Filtering servers answer 0.0.0.0 for blocked names, which would connect to this device.
        val addresses = records.map { InetAddress.getByName(it.getString("data")) }.filterNot { it.isAnyLocalAddress }
        if (addresses.isEmpty()) return null
        return Cached(addresses, SystemClock.elapsedRealtime() + records.minOf { it.optLong("TTL") } * 1000)
    }
}
