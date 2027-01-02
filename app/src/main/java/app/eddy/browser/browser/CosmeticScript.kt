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
 * The rules go into a constructed stylesheet rather than a `style` element. A page whose CSP names
 * `style-src` without `'unsafe-inline'` drops any style element, ours included, and would keep its empty ad
 * slots; adopted stylesheets are not checked by that directive. It also places them after the page's own
 * sheets, so `display:none!important` wins even where the page sets it too.
 *
 * The sheets belong to the document, not to us: a page that assigns `document.adoptedStyleSheets` without
 * keeping the entries already there drops them, and no script of ours can prevent that. The next rule set,
 * or the next navigation, adopts them again; wrapping the setter would buy the start-up case only, at the
 * price of a patched spec API on every page, and would still miss in-place changes such as `splice`.
 *
 * There is no style-element fallback: a WebView that runs a document-start script at all is 88 or newer,
 * and this API has been in Chromium since 73.
 *
 * `java.util.Base64` rather than `android.util.Base64` keeps this class testable on the JVM (minSdk 29).
 */
internal object CosmeticScript {
    private const val MAX_BYTES = 64 * 1024

    /** Leaves the page alone on an engine without constructable stylesheets; there is no fallback. */
    private const val NEEDS_SHEETS = "if(!window.CSSStyleSheet||!document.adoptedStyleSheets)return;"

    /**
     * One sheet per rule set, each with the marker it is found by. The `:has()` rules get a sheet of their
     * own, so a selector this WebView cannot parse drops only its own rules; the built-in selectors stay
     * apart from the lists.
     */
    private enum class Sheet(val marker: String) {
        PLAIN("cosmetic"),
        HAS("cosmetic-has"),
        BUILT_IN("builtin"),
    }

    /** Plain hostnames only: the host ends up inside a JavaScript string literal. */
    private val plainHost = Regex("^[a-z0-9.-]+$")

    /**
     * The script for [css], or null when there is nothing to inject, the CSS is too large, or [host] is not
     * something we can quote safely. The size cap exists because a broken list would otherwise slow down
     * every page in the app.
     */
    fun wrap(css: String?, host: String): String? = forDocumentStart(css, host, Sheet.PLAIN)

    /** The same for the `:has()` rules, which live in a sheet of their own. */
    fun wrapHas(css: String?, host: String): String? = forDocumentStart(css, host, Sheet.HAS)

    /** The built-in selectors, which are ours rather than a site's: they apply to every host. */
    fun builtIn(css: String): String? = forDocumentStart(css, null, Sheet.BUILT_IN)

    /**
     * The script for a document that is already on screen. With no CSS left for the host it drops the sheet
     * instead of doing nothing: a rule that a list the user just disabled used to carry would otherwise keep
     * hiding elements until the next navigation.
     */
    fun paint(css: String?, host: String): String? = intoLivePage(css, host, Sheet.PLAIN)

    /** The same for the `:has()` rules, independently of the ordinary ones. */
    fun paintHas(css: String?, host: String): String? = intoLivePage(css, host, Sheet.HAS)

    /** Before a document parses there is nothing to take back: a rule set that is empty is not registered. */
    private fun forDocumentStart(css: String?, host: String?, sheet: Sheet): String? {
        if (host != null && !plainHost.matches(host)) return null
        if (css.isNullOrEmpty()) return null
        return adopt(css, host, sheet)
    }

    private fun intoLivePage(css: String?, host: String, sheet: Sheet): String? {
        if (!plainHost.matches(host)) return null
        return if (css.isNullOrEmpty()) drop(host, sheet) else adopt(css, host, sheet)
    }

    /**
     * One script for both paths. The sheet carries a marker, so running it twice - a cold start installs
     * several rule sets in a row - replaces the rules of that sheet instead of adopting another.
     */
    private fun adopt(css: String, host: String?, sheet: Sheet): String? {
        val bytes = css.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return null
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "(function(){" + guard(host) + NEEDS_SHEETS + "var b=atob('" + encoded +
            "'),a=new Uint8Array(b.length),i=0;" +
            "for(;i<b.length;i++)a[i]=b.charCodeAt(i);" +
            "var t=window.TextDecoder?new TextDecoder().decode(a):b," +
            "sheets=document.adoptedStyleSheets,s=null,j=0;" +
            "for(;j<sheets.length;j++)if(sheets[j].eddy==='" + sheet.marker + "')s=sheets[j];" +
            "if(!s){s=new CSSStyleSheet();s.eddy='" + sheet.marker + "';document.adoptedStyleSheets=sheets.concat([s])}" +
            "s.replaceSync(t)})()"
    }

    /** Takes [sheet] out of the document, and nothing else. */
    private fun drop(host: String, sheet: Sheet): String =
        "(function(){" + guard(host) + NEEDS_SHEETS +
            "var sheets=document.adoptedStyleSheets,kept=[],dropped=false,j=0;" +
            "for(;j<sheets.length;j++){if(sheets[j].eddy==='" + sheet.marker + "')dropped=true;else kept.push(sheets[j])}" +
            "if(dropped)document.adoptedStyleSheets=kept})()"

    /**
     * Rules are keyed by registrable-looking domain, so `golem.de` also covers `www.golem.de`. The guard is a
     * safety net for the case where a handler is still registered for the previous site.
     */
    private fun guard(host: String?): String =
        if (host == null) "" else "if(!(location.hostname==='$host'||location.hostname.endsWith('.$host')))return;"
}
