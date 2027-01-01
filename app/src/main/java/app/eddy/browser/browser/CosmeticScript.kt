package app.eddy.browser.browser

import java.util.Base64

/**
 * Turns element-hiding CSS from the filter lists into a script: it runs at document start, and again into a
 * document that is already on screen when a new rule set arrives.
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

    /** Marks the nodes these scripts own, so a second run replaces their content instead of adding more. */
    private const val NODE = "cosmetic"
    private const val HAS_NODE = "cosmetic-has"

    /** Plain hostnames only: the host ends up inside a JavaScript string literal. */
    private val plainHost = Regex("^[a-z0-9.-]+$")

    /**
     * The script for [css], or null when there is nothing to inject, the CSS is too large, or [host] is not
     * something we can quote safely. The size cap exists because a broken list would otherwise slow down
     * every page in the app.
     */
    fun wrap(css: String?, host: String): String? = script(css, host, NODE, clearWhenEmpty = false)

    /** The same for the `:has()` rules, which live in a node of their own. */
    fun wrapHas(css: String?, host: String): String? = script(css, host, HAS_NODE, clearWhenEmpty = false)

    /**
     * The script for a document that is already on screen. With no CSS left for the host it removes the node
     * instead of doing nothing: a rule that a list the user just disabled used to carry would otherwise keep
     * hiding elements until the next navigation.
     */
    fun paint(css: String?, host: String): String? = script(css, host, NODE, clearWhenEmpty = true)

    /** The same for the `:has()` rules, independently of the ordinary ones. */
    fun paintHas(css: String?, host: String): String? = script(css, host, HAS_NODE, clearWhenEmpty = true)

    /**
     * One script for both paths. Its node carries a `data-eddy` marker, so running it twice - a cold start
     * installs several rule sets in a row - replaces the CSS of that node instead of stacking another.
     */
    private fun script(css: String?, host: String, node: String, clearWhenEmpty: Boolean): String? {
        if (!plainHost.matches(host)) return null
        if (css.isNullOrEmpty()) {
            if (!clearWhenEmpty) return null
            return "(function(){if(!(" + guard(host) + "))return;" +
                "var s=document.querySelector('style[data-eddy=" + node + "]');" +
                "if(s)s.remove()})()"
        }
        val bytes = css.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return null
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "(function(){if(!(" + guard(host) + "))return;" +
            "var b=atob('" + encoded + "'),a=new Uint8Array(b.length),i=0;" +
            "for(;i<b.length;i++)a[i]=b.charCodeAt(i);" +
            "var t=window.TextDecoder?new TextDecoder().decode(a):b," +
            "s=document.querySelector('style[data-eddy=" + node + "]');" +
            "if(!s){s=document.createElement('style');s.setAttribute('data-eddy','" + node + "');" +
            "(document.head||document.documentElement).appendChild(s)}" +
            "s.textContent=t})()"
    }

    /**
     * Rules are keyed by registrable-looking domain, so `golem.de` also covers `www.golem.de`. The guard is a
     * safety net for the case where a handler is still registered for the previous site.
     */
    private fun guard(host: String) = "location.hostname==='" + host + "'||location.hostname.endsWith('." + host + "')"
}
