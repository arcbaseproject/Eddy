package app.eddy.browser.browser

import java.util.Base64

/**
 * Turns element-hiding CSS from the filter lists into a document-start script.
 *
 * The CSS never enters the script text directly. Selectors carry both quote characters
 * (`[data-faceplate-tracking-context*="\"promoted\":true"]`, `[title='…']`), so any escaping scheme would
 * have to be perfect for every rule of a 24k-line list. Base64 moves the bytes through `atob` untouched;
 * the cost is a third more transient size, well below the [MAX_BYTES] cap.
 *
 * `java.util.Base64` rather than `android.util.Base64` keeps this class testable on the JVM (minSdk 29).
 */
internal object CosmeticScript {
    private const val MAX_BYTES = 64 * 1024

    /** Plain hostnames only: the host ends up inside a JavaScript string literal. */
    private val plainHost = Regex("^[a-z0-9.-]+$")

    /**
     * The script for [css], or null when there is nothing to inject, the CSS is too large, or [host] is not
     * something we can quote safely. The size cap exists because a broken list would otherwise slow down
     * every page in the app.
     */
    fun wrap(css: String?, host: String): String? {
        if (css.isNullOrEmpty() || !plainHost.matches(host)) return null
        val bytes = css.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return null
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "(function(){if(!(" + guard(host) + "))return;" +
            "var b=atob('" + encoded + "'),a=new Uint8Array(b.length),i=0;" +
            "for(;i<b.length;i++)a[i]=b.charCodeAt(i);" +
            "var s=document.createElement('style');" +
            "s.textContent=window.TextDecoder?new TextDecoder().decode(a):b;" +
            "(document.head||document.documentElement).appendChild(s)})()"
    }

    /**
     * Rules are keyed by registrable-looking domain, so `golem.de` also covers `www.golem.de`. The guard is a
     * safety net for the case where a handler is still registered for the previous site.
     */
    private fun guard(host: String) = "location.hostname==='" + host + "'||location.hostname.endsWith('." + host + "')"
}
