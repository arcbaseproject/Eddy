package app.eddy.browser.browser

import app.eddy.browser.R
import app.eddy.browser.browser.sites.YouTubeAds
import app.eddy.browser.util.str
import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.PrerenderOperationCallback
import androidx.webkit.ProfileStore
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.eddy.browser.data.database.SiteSettings
import app.eddy.browser.downloads.BlobDownloader
import app.eddy.browser.data.models.CookieMode
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.models.UserAgentMode
import app.eddy.browser.util.UrlUtils
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a rule set that arrived late may re-register the site's hiding script for [host]. A history move
 * prepares the host it lands on before the move happens, and that preparation has to survive: only a key of
 * another host means a prepared target is waiting. An empty key is no registration at all.
 */
internal fun mayRegisterCosmeticFor(key: String?, host: String): Boolean {
    val registered = key?.substringBefore('@') ?: return true
    return registered.isEmpty() || registered == host
}

/** Builds and configures WebViews. All per-tab and per-site policy is applied here in one place. */
@androidx.annotation.OptIn(markerClass = [WebSettingsCompat.ExperimentalSpeculativeLoading::class,
    Profile.ExperimentalPreconnect::class, Profile.ExperimentalWarmUpRendererProcess::class])
class WebViewFactory(private val appContext: Context, private val host: BrowserHost) {

    private val defaultUa: String by lazy { WebSettings.getDefaultUserAgent(appContext) }
    private val mobileUa by lazy { UserAgents.mobile(defaultUa) }
    private val desktopUa by lazy { UserAgents.desktop(defaultUa) }
    /** Client hints (Sec-CH-UA-*, navigator.userAgentData) the system WebView reports; captured from the first view. */
    private var mobileMeta: UserAgentMetadata? = null
    private val desktopMeta by lazy {
        mobileMeta?.let {
            UserAgentMetadata.Builder(it).setMobile(false).setPlatform("Linux").setModel("").apply {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) setFormFactors(listOf("Desktop"))
            }.build()
        }
    }
    private val mainExecutor by lazy { java.util.concurrent.Executor { Handler(Looper.getMainLooper()).post(it) } }
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val certificateExceptions = mutableSetOf<String>()
    private val sslClearedProfiles = mutableSetOf<String>()

    fun rememberCertificateException(url: String) { certificateExceptions.add(UrlUtils.host(url)) }
    fun hasCertificateException(url: String): Boolean = UrlUtils.host(url) in certificateExceptions

    /** Each incognito session gets its own storage profile, so a new session can never see an old one. */
    @Volatile var incognitoProfile: String = newProfileName()
        private set

    /**
     * The live Activity, if any. A password manager's "verify it's you" step reports back to the Activity's
     * autofill session; a WebView built on the app context starts its session elsewhere, so the login is dropped.
     */
    var activity: Context? = null

    fun startIncognitoSession() { incognitoProfile = newProfileName() }

    /** Password capture, autofill and blob downloads need message channels and start-up scripts (newer WebView only). */
    val pageBridgeSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    val incognitoIsolated: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun isOnline(): Boolean {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    fun create(tab: BrowserTab): EddyWebView {
        val view = EddyWebView(MutableContextWrapper(activity ?: appContext))
        view.incognito = tab.incognito
        if (incognitoIsolated && (tab.incognito || tab.second)) WebViewCompat.setProfile(view, profileName(tab))
        if (sslClearedProfiles.add(profileName(tab))) {
            // Chromium may outlive the previous ViewModel. Do not inherit untracked SSL decisions.
            view.clearSslPreferences()
        }

        // Pages that set no background of their own must render like they do in any browser: dark text on white.
        // Tinting this with the app theme would make plain pages unreadable in dark mode.
        view.setBackgroundColor(Color.WHITE)
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.isVerticalScrollBarEnabled = false
        if (tab.incognito) view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            useWideViewPort = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION") allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = if (tab.incognito) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        }
        // WebView hides PublicKeyCredential by default. Sites like GitHub then drop passkey and
        // "Continue with Google/Apple" sign-in, since they load those behind a WebAuthn check.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            WebSettingsCompat.setWebAuthenticationSupport(view.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
        }
        // Instant back/forward (the page keeps running instead of reloading).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
            WebSettingsCompat.setBackForwardCacheEnabled(view.settings, true)
        }
        // Page speculation rules stay off: on mobile they prerender links as they scroll into view, all in the one
        // WebView renderer, and long listings (WooCommerce search) run it out of memory until it is killed.

        val client = EddyWebViewClient(tab, host, this)
        view.webViewClient = client
        view.webChromeClient = EddyChromeClient(tab, host)
        view.setDownloadListener { url, ua, disposition, mime, length ->
            host.startDownload(tab, url, ua, disposition, mime, length)
        }
        view.setFindListener { active, total, _ -> host.onFindResult(tab, active, total) }
        view.setOnLongClickListener { longPress(tab, view) }
        view.onScrolled = { dy, y -> host.onScrolled(tab, dy, y) }
        view.onPull = { tab.pullDistance = it }
        view.onPullRelease = { if (it) { tab.refreshing = true; view.reload() } }

        registerAutofill(tab, view)
        applyGlobal(view, host.settings)
        prepare(tab, view, tab.url)
        return view
    }

    /**
     * Gives every page a message channel to the password manager. The origin passed to the host is the one
     * the WebView reports for the sending frame, so a page cannot claim to be another site.
     */
    private fun registerAutofill(tab: BrowserTab, view: EddyWebView) {
        if (!pageBridgeSupported) return
        WebViewCompat.addWebMessageListener(view, AutofillScript.NAME, setOf("*")) { _, message, sourceOrigin, isMainFrame, reply ->
            // Subframes are ignored: a third-party iframe must not be able to raise a save prompt or an autofill offer.
            if (isMainFrame) message.data?.let { host.onAutofillMessage(tab, sourceOrigin.toString(), it, reply) }
        }
        WebViewCompat.addDocumentStartJavaScript(view, AutofillScript.SOURCE, setOf("*"))
        WebViewCompat.addWebMessageListener(view, BlobDownloader.NAME, setOf("*")) { _, message, sourceOrigin, isMainFrame, reply ->
            if (isMainFrame) message.data?.let { host.onBlobMessage(tab, sourceOrigin.toString(), it, reply) }
        }
        WebViewCompat.addWebMessageListener(view, ClipboardBridge.NAME, setOf("*")) { _, _, sourceOrigin, isMainFrame, reply ->
            if (isMainFrame) host.onClipboardRead(tab, sourceOrigin.toString(), reply)
        }
        WebViewCompat.addDocumentStartJavaScript(view, ClipboardBridge.SOURCE, setOf("*"))
        // Playback speed and seeking reach players inside iframes, which the main frame's script cannot touch across origins.
        WebViewCompat.addDocumentStartJavaScript(view, MEDIA_SCRIPT, setOf("*"))
    }

    /** Settings that do not depend on the current site; also re-run when the user changes a preference. */
    fun applyGlobal(view: EddyWebView, s: Settings) {
        WebView.setWebContentsDebuggingEnabled(s.webDebugging)
        // ponytail: WebView only darkens while its theme is dark, i.e. the system is in dark mode; the in-app Dark theme does not count.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, s.darkenPages)
        }
        val cookies = if (incognitoIsolated) WebViewCompat.getProfile(view).cookieManager else CookieManager.getInstance()
        cookies.setAcceptCookie(s.cookieMode != CookieMode.BLOCK_ALL)
        cookies.setAcceptThirdPartyCookies(view, s.cookieMode == CookieMode.ALLOW_ALL)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            if (s.doNotTrack && view.dntScript == null) {
                view.dntScript = WebViewCompat.addDocumentStartJavaScript(view, DNT_SCRIPT, setOf("*"))
            } else if (!s.doNotTrack) {
                view.dntScript?.remove()
                view.dntScript = null
            }
        }
    }

    /** Resolves site overrides for [url] and pushes them into the WebView. Cheap; safe to call per navigation. */
    fun prepare(tab: BrowserTab, view: EddyWebView, url: String) {
        val s = host.settings
        val site = host.sites.peek(UrlUtils.displayHost(url), tab.incognito)
        view.settings.textZoom = site?.textZoom ?: s.textZoom
        view.settings.javaScriptEnabled = site?.javascript?.let { it == SiteSettings.ALLOW } ?: s.javascript
        val desktop = tab.desktopOverride
            ?: site?.desktop?.let { it == SiteSettings.ALLOW }
            ?: (s.userAgentMode == UserAgentMode.DESKTOP)
        val ua = when {
            desktop -> desktopUa
            s.userAgentMode == UserAgentMode.CUSTOM && s.customUserAgent.isNotBlank() -> s.customUserAgent
            else -> mobileUa
        }
        if (view.settings.userAgentString != ua) view.settings.userAgentString = ua
        view.settings.loadWithOverviewMode = desktop
        applyDesktopExtras(view, desktop)
        tab.desktopActive = desktop
        val thirdParty = site?.thirdPartyCookies?.let { it == SiteSettings.ALLOW } ?: (s.cookieMode == CookieMode.ALLOW_ALL)
        cookieManager(tab).setAcceptThirdPartyCookies(view, thirdParty && s.cookieMode != CookieMode.BLOCK_ALL)
        val blockingAllowed = site?.contentBlocking != SiteSettings.BLOCK
        tab.blockingActive = s.adBlock && blockingAllowed
        tab.trackerBlockingActive = s.trackerProtection && blockingAllowed
        tab.shieldShown = s.adBlock || s.trackerProtection
        tab.siteBlockingOff = !blockingAllowed
        applyCosmetic(view, tab.blockingActive, UrlUtils.host(url))
        // Offline: prefer whatever the HTTP cache has instead of failing outright.
        view.settings.cacheMode = when {
            tab.incognito -> WebSettings.LOAD_NO_CACHE
            !isOnline() -> WebSettings.LOAD_CACHE_ELSE_NETWORK
            else -> WebSettings.LOAD_DEFAULT
        }
    }

    /**
     * Registers the target page's element-hiding script before a history move. Everything else in [prepare]
     * changes settings of the page that is still on screen, and a move the user cancels would leave those
     * applied to the wrong host; the rest arrives with the page start of the committed document.
     */
    fun prepareCosmetic(tab: BrowserTab, view: EddyWebView, url: String) {
        applyCosmetic(view, cosmeticActive(tab, url), UrlUtils.host(url))
    }

    /**
     * Request blocking removes the ad but leaves its empty slot behind; this hides the slot too. The generic
     * stylesheet is host-independent and stays registered while blocking is on; the site's own rules from the
     * filter lists are swapped whenever the host or the loaded rule set changes.
     *
     * [siteHost] is the host of the URL being loaded, not the host of the current document: this runs before
     * the navigation commits.
     */
    @SuppressLint("RequiresFeature")
    private fun applyCosmetic(view: EddyWebView, active: Boolean, siteHost: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (active && view.cosmeticScript == null) {
            view.cosmeticScript = WebViewCompat.addDocumentStartJavaScript(view, BUILT_IN_SCRIPT, setOf("*"))
            view.youtubeScript = WebViewCompat.addDocumentStartJavaScript(view, YouTubeAds.SCRIPT, YouTubeAds.ORIGINS)
        } else if (!active && view.cosmeticScript != null) {
            view.cosmeticScript?.remove()
            view.cosmeticScript = null
            view.youtubeScript?.remove()
            view.youtubeScript = null
        }
        // prepare() also runs on every settings change; re-registering hundreds of selectors for nothing would
        // churn script handlers. The generation is part of the key, so a list refresh reaches the next navigation.
        val blocker = host.blocker
        val key = if (active) siteHost + "@" + blocker.cosmeticGeneration() else ""
        if (key == view.cosmeticKey) return
        view.cosmeticSiteScript?.remove()
        view.cosmeticSiteScript = null
        view.cosmeticHasScript?.remove()
        view.cosmeticHasScript = null
        view.cosmeticKey = key
        if (!active || siteHost.isEmpty()) return
        val scripts = siteScripts(siteHost)
        view.cosmeticSiteScript = scripts.css?.let { WebViewCompat.addDocumentStartJavaScript(view, it, setOf("*")) }
        view.cosmeticHasScript = scripts.has?.let { WebViewCompat.addDocumentStartJavaScript(view, it, setOf("*")) }
    }

    /**
     * Element hiding for the page that is already showing.
     *
     * The lists are parsed in the background, so the first page after a cold start is prepared before its
     * rules exist. A document-start script registered at that point reaches only the next document, so a new
     * rule set has to be painted into the live page as well.
     *
     * [WebView.getUrl] is the document on screen, unlike `tab.url`, which already carries the target while a
     * navigation is running: the script of the wrong host would be refused by its own host guard.
     */
    fun paintCosmetic(tab: BrowserTab, view: EddyWebView) {
        val url = view.url ?: return
        val siteHost = UrlUtils.host(url)
        if (siteHost.isEmpty()) return
        val active = cosmeticActive(tab, url)
        // The registration has to keep up too: reload() does not prepare, and a script registered at page start
        // reaches only the next document, so a reload would show the empty slots again. A history move, though,
        // has already prepared its target; a rule set arriving in between must not undo that.
        if (mayRegisterCosmeticFor(view.cosmeticKey, siteHost)) applyCosmetic(view, active, siteHost)
        val css = if (active) host.blocker.cosmeticCss(siteHost) else null
        val cssHas = if (active) host.blocker.cosmeticCssHas(siteHost) else null
        // The built-in sheet is registered at page start only, so a page that replaces document.adoptedStyleSheets
        // would not get it back at all; the script finds its sheet by the marker or adopts a new one.
        if (active) view.evaluateJavascript(BUILT_IN_SCRIPT, null)
        CosmeticScript.paint(css, siteHost)?.let { view.evaluateJavascript(it, null) }
        CosmeticScript.paintHas(cssHas, siteHost)?.let { view.evaluateJavascript(it, null) }
    }

    /** Whether element hiding applies to [url]: blocking on in the settings, and not off for the site. */
    private fun cosmeticActive(tab: BrowserTab, url: String): Boolean {
        val s = host.settings
        val site = host.sites.peek(UrlUtils.displayHost(url), tab.incognito)
        return s.adBlock && site?.contentBlocking != SiteSettings.BLOCK
    }

    /** The site's element-hiding scripts for [siteHost]; null when the lists hold nothing for it. */
    private fun siteScripts(siteHost: String) = SiteScripts(
        CosmeticScript.wrap(host.blocker.cosmeticCss(siteHost), siteHost),
        CosmeticScript.wrapHas(host.blocker.cosmeticCssHas(siteHost), siteHost),
    )

    private class SiteScripts(val css: String?, val has: String?)

    /**
     * The UA string alone is not enough: sites also read client hints, and responsive pages lay out at
     * device width through their viewport meta tag. Desktop mode overrides both, like Chrome's does.
     */
    @SuppressLint("RequiresFeature")
    private fun applyDesktopExtras(view: EddyWebView, desktop: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            if (mobileMeta == null) mobileMeta = UserAgents.asChrome(WebSettingsCompat.getUserAgentMetadata(view.settings))
            (if (desktop) desktopMeta else mobileMeta)?.let { WebSettingsCompat.setUserAgentMetadata(view.settings, it) }
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        if (desktop && view.desktopScript == null) {
            view.desktopScript = WebViewCompat.addDocumentStartJavaScript(view, DESKTOP_VIEWPORT_SCRIPT, setOf("*"))
        } else if (!desktop) {
            view.desktopScript?.remove()
            view.desktopScript = null
        }
    }

    /**
     * Hosts the user chose to reach over plain http after an upgrade failed. Session-scoped on purpose:
     * an exception to HTTPS-only should not outlive the app.
     */
    private val insecureHosts = ConcurrentHashMap.newKeySet<String>()

    fun allowInsecure(host: String) { if (host.isNotEmpty()) insecureHosts.add(host) }

    /** Also covers the site's other hosts: neverssl.com hands http traffic to a random subdomain. */
    fun insecureAllowed(host: String): Boolean =
        host in insecureHosts || insecureHosts.any { host.endsWith(".$it") }

    /** The URL to actually load: https:// when HTTPS-only is on and this host has no exception. */
    fun upgrade(url: String): String =
        if (host.settings.httpsOnly && UrlUtils.isHttp(url) && !UrlUtils.isLocalHost(url) && !insecureAllowed(UrlUtils.host(url))) {
            UrlUtils.toHttps(url)
        } else {
            url
        }

    fun load(tab: BrowserTab, view: EddyWebView, requested: String) {
        val url = upgrade(requested)
        tab.httpsUpgradedFrom = if (url != requested) requested else null
        // The page's first requests can arrive before onPageStarted; with no page host yet nothing counts as
        // third party, so a tab opened from the start page would load its ads unblocked.
        tab.pageHost = UrlUtils.host(url)
        prepare(tab, view, url)
        val clean = stripTracking(tab, url)
        view.settings.allowFileAccess = clean.startsWith("file:", ignoreCase = true)
        val headers = if (host.settings.doNotTrack && UrlUtils.isWebUrl(clean)) mapOf("DNT" to "1", "Sec-GPC" to "1") else emptyMap()
        view.loadUrl(clean, headers)
    }

    /** Tracking parameters come off main-frame URLs wherever tracker protection is on for the site; call after [prepare]. */
    fun stripTracking(tab: BrowserTab, url: String): String {
        if (!tab.trackerBlockingActive) return url
        return UrlUtils.stripTracking(url).also { if (it != url) host.blocker.strippedTotal.incrementAndGet() }
    }

    @SuppressLint("RequiresFeature")
    fun cookieManager(tab: BrowserTab): CookieManager =
        if (incognitoIsolated) profile(tab).cookieManager else CookieManager.getInstance()

    /** Opens DNS/TCP/TLS to [url] before the user commits, so the navigation starts on a live connection. */
    fun preconnect(url: String, tab: BrowserTab?) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PRECONNECT) || !UrlUtils.isWebUrl(url)) return
        runCatching { profile(tab).preconnect(url) }
    }

    /**
     * Starts loading and rendering [url] in the background; if the user then navigates there, the page is
     * already painted. Never used in incognito tabs, where a speculative fetch would leak intent.
     */
    fun prerender(view: EddyWebView, url: String) {
        cancelPrerender(view)
        if (view.incognito || !WebViewFeature.isFeatureSupported(WebViewFeature.PRERENDER_WITH_URL) || !UrlUtils.isWebUrl(url)) return
        val signal = android.os.CancellationSignal()
        view.prerender = signal
        runCatching {
            WebViewCompat.prerenderUrlAsync(view, url, signal, mainExecutor, object : PrerenderOperationCallback {
                override fun onPrerenderActivated() {}
                override fun onError(e: androidx.webkit.PrerenderException) {}
            })
        }.onFailure { view.prerender = null }
    }

    fun cancelPrerender(view: EddyWebView) {
        view.prerender?.cancel()
        view.prerender = null
    }

    /** Keeps a renderer process ready so the next page does not pay for process start-up. */
    fun warmUp() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WARM_UP_RENDERER_PROCESS)) return
        runCatching { profile(null).warmUpRendererProcess() }
    }

    /** Web storage for the tab's profile; null for incognito sharing the normal profile, which must not be touched. */
    @SuppressLint("RequiresFeature")
    fun webStorage(tab: BrowserTab): android.webkit.WebStorage? = when {
        incognitoIsolated -> profile(tab).webStorage
        !tab.incognito -> android.webkit.WebStorage.getInstance()
        else -> null
    }

    private fun profile(tab: BrowserTab?): Profile = ProfileStore.getInstance().getOrCreateProfile(profileName(tab))

    private fun profileName(tab: BrowserTab?): String = when {
        !incognitoIsolated -> Profile.DEFAULT_PROFILE_NAME
        tab?.incognito == true -> incognitoProfile
        tab?.second == true -> SECOND_PROFILE
        else -> Profile.DEFAULT_PROFILE_NAME
    }

    private fun longPress(tab: BrowserTab, view: EddyWebView): Boolean {
        val hit = view.hitTestResult
        val extra = hit.extra ?: return false
        return when (hit.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE -> { host.onLongPress(tab, HitTarget(extra, null)); true }
            WebView.HitTestResult.IMAGE_TYPE -> { host.onLongPress(tab, HitTarget(null, extra)); true }
            WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                val msg = Handler(Looper.getMainLooper()) { m ->
                    host.onLongPress(tab, HitTarget(m.data.getString("url"), m.data.getString("src") ?: extra))
                    true
                }.obtainMessage()
                view.requestFocusNodeHref(msg)
                true
            }
            else -> false
        }
    }

    companion object {
        const val PROFILE_PREFIX = "eddy_incognito"
        private const val SECOND_PROFILE = "eddy_second"

        /** The storage behind second account tabs, or null if none was ever opened. Main thread only. */
        @SuppressLint("RequiresFeature")
        fun secondProfile(): Profile? =
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) ProfileStore.getInstance().getProfile(SECOND_PROFILE) else null

        private fun newProfileName() = PROFILE_PREFIX + "_" + java.util.UUID.randomUUID().toString().take(8)
        /** Rewrites viewport meta tags while the document parses, then stops watching. */
        private const val DESKTOP_VIEWPORT_SCRIPT =
            "(function(){if(window!==top)return;var W='width=1024';function f(){document.querySelectorAll('meta[name=viewport]')" +
                ".forEach(function(m){if(m.content!==W)m.content=W})}var o=new MutationObserver(f);" +
                "o.observe(document,{childList:true,subtree:true});document.addEventListener('DOMContentLoaded',function(){f();o.disconnect()})})()"
        /**
         * Generic ad-slot selectors, kept deliberately narrow: every one names advertising outright,
         * so a false positive hides only a slot the request blocker has already emptied.
         */
        internal const val COSMETIC_CSS =
            ".adsbygoogle,ins.adsbygoogle,[id^=\"google_ads_iframe\"],[id^=\"div-gpt-ad\"],[id^=\"google_ads_\"]," +
                "iframe[src*=\"doubleclick.net\"],iframe[src*=\"googlesyndication.com\"],iframe[src*=\"adnxs.com\"]," +
                "iframe[src*=\"amazon-adsystem.com\"],.ad-slot,.ad-banner,.ad-container,.ad-wrapper,.ad-placeholder," +
                ".adsbox,.advertisement,.advert-container,.sponsored-ad,.banner-ads,[data-ad-slot],[data-ad-client]," +
                "[aria-label=\"advertisement\" i]{display:none!important}"
        /**
         * Injected before the document parses so slots never flash into view. It is a constant far below the
         * injection cap, so it cannot be missing.
         */
        private val BUILT_IN_SCRIPT: String = requireNotNull(CosmeticScript.builtIn(COSMETIC_CSS)) {
            "the built-in stylesheet has to fit the injection cap"
        }
        /**
         * Sets this frame's media to the posted speed, or seeks its started videos by the posted seconds,
         * and passes the message on to its own child frames.
         */
        private const val MEDIA_SCRIPT =
            "addEventListener('message',function(e){var d=e.data||{},r=d.eddySpeed,k=d.eddySeek;" +
                "if(typeof r=='number')document.querySelectorAll('video,audio').forEach(function(m){m.playbackRate=r});" +
                "else if(typeof k=='number')document.querySelectorAll('video').forEach(function(m){if(m.currentTime>0)m.currentTime+=k});" +
                "else return;var o=typeof r=='number'?{eddySpeed:r}:{eddySeek:k};" +
                "for(var i=0;i<frames.length;i++)frames[i].postMessage(o,'*')})"
        private const val DNT_SCRIPT =
            "try{Object.defineProperty(navigator,'doNotTrack',{get:function(){return '1'}});" +
                "Object.defineProperty(navigator,'globalPrivacyControl',{get:function(){return true}})}catch(e){}"
    }
}
