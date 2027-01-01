package app.eddy.browser.browser

import app.eddy.browser.util.str
import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentResolver
import android.os.PersistableBundle
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Message
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.provider.OpenableColumns
import android.webkit.URLUtil
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.eddy.browser.EddyApp
import app.eddy.browser.data.database.LoginEntity
import app.eddy.browser.data.database.Bookmark
import app.eddy.browser.data.database.path
import app.eddy.browser.bookmarks.BookmarkManager.ToggleResult
import app.eddy.browser.data.database.SiteSettings
import androidx.webkit.JavaScriptReplyProxy
import org.json.JSONArray
import org.json.JSONObject
import app.eddy.browser.data.models.DataType
import app.eddy.browser.data.models.ExternalLinks
import app.eddy.browser.data.models.HomepageMode
import app.eddy.browser.data.models.SearchEngine
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.models.Shortcut
import app.eddy.browser.downloads.BlobDownloader
import app.eddy.browser.downloads.DownloadNames
import app.eddy.browser.downloads.DownloadRequest
import app.eddy.browser.privacy.ExitCleanup
import app.eddy.browser.privacy.clearBrowsingData as clearStoredBrowsingData
import app.eddy.browser.passwords.ClipboardClearReceiver
import app.eddy.browser.privacy.SiteFeature
import app.eddy.browser.settings.SettingsPage
import app.eddy.browser.util.UrlUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.eddy.browser.MainActivity
import app.eddy.browser.R
import app.eddy.browser.home.Wallpaper
import app.eddy.browser.network.SecureDns
import app.eddy.browser.widget.SearchWidget
import java.io.File
import java.io.IOException
import java.util.UUID

enum class Screen { BROWSER, TABS, BOOKMARKS, HISTORY, DOWNLOADS, PASSWORDS, SETTINGS, PDF, SOURCE }

/**
 * A PDF in the built-in reader; [uri] is null while it is being fetched. Back returns to [from].
 * [file] is the temporary copy of a PDF that was not downloaded, deleted on close unless another app was [handedOut] it.
 */
class OpenPdf(
    val uri: String?, val name: String, val from: Screen,
    val downloaded: Boolean = false, val file: File? = null, val incognito: Boolean = false,
) {
    var handedOut = false
}

/** Text shown in the source viewer: a page's markup, a downloaded text file or the app's log. Back returns to [from]. */
class OpenSource(val name: String, val text: String, val from: Screen, val isLog: Boolean = false)

private val TEXT_MIME = Regex("text/.*|application/(json|xml|javascript|xhtml\\+xml|[\\w.-]+\\+(json|xml))")
private val TEXT_EXTENSIONS = setOf("txt", "html", "htm", "xhtml", "css", "js", "mjs", "json", "xml", "svg", "md", "csv", "log", "ini", "yml", "yaml")
// ponytail: longer files are cut off; page through the stream if people need whole multi-megabyte logs.
private const val MAX_SOURCE_CHARS = 2_000_000

/** A submitted login waiting to see whether the sign-in worked before the user is asked to save it. */
private class PendingLogin(val tabId: String, val origin: String, val username: String, val password: String, val at: Long)

/** "Save password?" / "Update password?" card. [existingId] is set when the login already exists with another password. */
class SaveLoginPrompt(val tabId: String, val origin: String, val username: String, val password: String, val existingId: Long?)

/** Saved logins for the focused field's site. Filling needs a tap, then goes through [reply] to that frame only. */
class AutofillOffer(val tabId: String, val origin: String, val logins: List<LoginEntity>, val reply: JavaScriptReplyProxy)

class FindState(val tabId: String?) {
    var query by mutableStateOf("")
    var active by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
}

/**
 * Single source of truth for browser UI state. Web callbacks arrive through [BrowserHost]; everything
 * that needs an Activity (file pickers, runtime permissions, external apps) leaves through [effects].
 */
class BrowserViewModel(private val app: Application) : AndroidViewModel(app), BrowserHost {
    private val container = (app as EddyApp).container

    val settingsState: StateFlow<Settings> = container.settings
    override val settings: Settings get() = settingsState.value
    override val blocker = container.blocker
    override val sites = container.sites
    override val favicons = container.favicons
    override var pageBackground: Int = 0xFF000000.toInt()
        private set

    val history = container.history
    val passwords = container.passwords
    val downloadItems = container.database.downloads().all()
    val bookmarks = container.bookmarks
    val downloads = container.downloads
    val thumbnails = container.thumbnails
    val store = container.settingsStore
    val blockerRules = container.blocker.ruleCount
    val blockerUpdating = container.blocker.updating

    private val factory = WebViewFactory(app, this)
    @Volatile private var privateSessionEpoch = 0L
    val tabs = TabManager(app, viewModelScope, thumbnails, { factory }, { settings }, onPrivateSessionEnd = ::endPrivateSession, onClosed = { blobDownloader.cancelTab(it.id) })
    val incognitoIsolated: Boolean get() = factory.incognitoIsolated
    val pageBridgeSupported: Boolean get() = factory.pageBridgeSupported

    /** Temporary PDFs. Anything left from the last run is no longer needed. */
    private val pdfDir = File(app.cacheDir, "pdf").apply { deleteRecursively() }
    private var pdfJob: Job? = null

    private fun endPrivateSession() {
        privateSessionEpoch++
        sites.clearPrivate()
        File(pdfDir, "private").deleteRecursively()
        container.scope.launch(start = CoroutineStart.UNDISPATCHED) { downloads.clearIncognito() }
    }

    // ---- UI state -------------------------------------------------------------------------
    var screen by mutableStateOf(Screen.BROWSER)
    var switcherIncognito by mutableStateOf(false)
    /** Folder the tab switcher is filtered to; null shows every tab. */
    var switcherGroup by mutableStateOf<String?>(null)
    var menuVisible by mutableStateOf(false)
    var siteInfoVisible by mutableStateOf(false)
    var translateVisible by mutableStateOf(false)
    var editing by mutableStateOf(false)
        private set
    var omniboxText by mutableStateOf("")
        private set
    /** The home-screen widget's mic opened the omnibox: start dictating as soon as it shows. */
    var dictateOnOpen by mutableStateOf(false)
        private set
    var chromeVisible by mutableStateOf(true)
        private set
    /** Hides the system bars and the toolbar. Scrolling up still brings the toolbar back; Back leaves full screen. */
    var fullscreen by mutableStateOf(false)
        private set
    var find by mutableStateOf<FindState?>(null)
        private set
    var linkTarget by mutableStateOf<HitTarget?>(null)
    var customViewActive by mutableStateOf(false)
        private set
    val prompts = mutableStateListOf<Prompt>()
    var savePrompt by mutableStateOf<SaveLoginPrompt?>(null)
        private set
    var autofillOffer by mutableStateOf<AutofillOffer?>(null)
        private set
    /** True while incognito content is on screen: an incognito tab, or the incognito side of the tab switcher. */
    val incognitoShown: Boolean get() = if (screen == Screen.TABS) switcherIncognito else tabs.selected?.incognito == true

    /** True after the user passed the screen lock for this visit to the password manager. */
    var passwordsUnlocked by mutableStateOf(false)
    private var pendingLogin: PendingLogin? = null
    /** Set when the app was opened from a link, so the welcome tour never sits in front of the page the user asked for. */
    var onboardingSuppressed by mutableStateOf(false)
        private set
    val settingsStack = mutableStateListOf<SettingsPage>()

    val suggestions = MutableStateFlow<List<Suggestion>>(emptyList())
    val effects = Channel<UiEffect>(Channel.UNLIMITED)
    val effectFlow = effects.receiveAsFlow()
    private val snackbarChannel = Channel<SnackbarMessage>(Channel.BUFFERED)
    val snackbars = snackbarChannel.receiveAsFlow()

    val isBookmarked: StateFlow<Boolean> = snapshotFlow { tabs.selected?.url.orEmpty() }
        .distinctUntilChanged()
        .flatMapLatest { if (UrlUtils.isWebUrl(it)) bookmarks.isBookmarked(it) else MutableStateFlow(false) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val suggestionSource = SuggestionSource(history, bookmarks) { settings }
    private val permissions = WebPermissionCoordinator(
        app, viewModelScope, sites,
        showPrompt = { prompts.add(it) },
        requestRuntime = ::requestRuntimePermissions,
        dismissPrompt = { prompts.remove(it) },
    )
    private val ready = CompletableDeferred<Unit>()
    private var suggestJob: Job? = null
    private var scrollAccum = 0
    private var ignoreScrollUntil = 0L

    init {
        // Find belongs to the page it searched; switching tabs closes it instead of showing that page's count here.
        viewModelScope.launch { snapshotFlow { tabs.selectedId }.collect { id -> if (find != null && find?.tabId != id) closeFind() } }
        // ponytail: top-level documents only; media inside cross-origin iframes (embedded players) keeps playing.
        MediaService.pauseAll = { tabs.tabs.forEach { it.webView?.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m => m.pause())", null) } }
        viewModelScope.launch {
            // The last session ended without the swipe cleanup running (the system had stopped its service).
            if (ExitCleanup.pending(app)) {
                if (ExitCleanup.shouldRun(settings)) {
                    runCatching { ExitCleanup.run(app, container, settings.clearOnExitTypes) }
                } else {
                    ExitCleanup.clearPending(app)
                }
            }
            downloads.clearIncognito()
            SecureDns.apply(settings.dnsServer)
            val restored = settings.restoreTabs && tabs.restore()
            if (!restored || settings.alwaysIncognito) openHomeTab(settings.alwaysIncognito)
            // Leftovers from a session that could not be deleted while the app was running.
            tabs.sweepIncognitoProfiles()
            ready.complete(Unit)
        }
        viewModelScope.launch {
            settingsState.collect { s ->
                tabs.tabs.forEach { t -> t.webView?.let { factory.applyGlobal(it, s); factory.prepare(t, it, t.url) } }
            }
        }
        viewModelScope.launch {
            // AppContainer.start already loads the current lists; only later changes need a reload.
            settingsState.map { it.filterLists }.distinctUntilChanged().drop(1).collect { blocker.reload(it) }
        }
        viewModelScope.launch {
            // A page prepared before the lists were parsed (cold start) has no element hiding, and a script
            // registered at page start reaches only the next document. Paint the rules into the live page.
            // No drop(1): on a cold start the first rule set can arrive before this collector subscribes.
            blocker.generations.collect {
                tabs.tabs.forEach { t -> t.webView?.let { w -> factory.paintCosmetic(t, w) } }
            }
        }
        viewModelScope.launch {
            settingsState.map { it.dnsServer }.distinctUntilChanged().drop(1).collect { SecureDns.apply(it) }
        }
        viewModelScope.launch {
            snapshotFlow { tabs.selected?.url }.distinctUntilChanged().collect { chromeVisible = true; autofillOffer = null }
        }
        viewModelScope.launch {
            downloads.events.collect { e ->
                if (e.success && e.contentUri.isNotEmpty()) snackbar(str(R.string.file_downloaded, e.fileName), str(R.string.open)) { openFile(e.contentUri, e.mimeType, e.fileName) }
                else if (!e.success) snackbar(str(R.string.file_failed_to_download, e.fileName), str(R.string.view)) { screen = Screen.DOWNLOADS }
            }
        }
    }

    /** Shows the welcome tour again, even in a session that started from a link. */
    fun replayOnboarding() {
        onboardingSuppressed = false
        screen = Screen.BROWSER
        launchSettings { it.copy(onboardingCompleted = false) }
    }

    fun launchSettings(block: (Settings) -> Settings) { viewModelScope.launch { store.update(block) } }

    /** Changes whenever the start-page wallpaper is set or removed; 0 means none. */
    var wallpaperVersion by mutableLongStateOf(Wallpaper.file(app).lastModified())
        private set

    fun setWallpaper(uri: Uri) {
        viewModelScope.launch {
            if (withContext(Dispatchers.IO) { Wallpaper.save(app, uri) }) wallpaperVersion = System.currentTimeMillis()
            else snackbar(str(R.string.could_not_use_that_image))
        }
    }

    fun removeWallpaper() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Wallpaper.file(app).delete() }
            wallpaperVersion = 0
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            viewModelScope.launch {
                // Only pages that failed because we were offline are retried automatically.
                tabs.tabs.filter { it.error?.kind == ErrorKind.OFFLINE && it.id == tabs.selectedId }.forEach { retry() }
            }
        }
    }

    init {
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }

    fun setPageBackground(color: Int) { pageBackground = color }

    // ---- navigation -----------------------------------------------------------------------

    private fun openHomeTab(incognito: Boolean = false, group: String? = null, second: Boolean = false): BrowserTab {
        val s = settings
        val custom = s.homepageMode == HomepageMode.CUSTOM && s.homepageUrl.isNotBlank()
        return tabs.newTab(url = if (custom) UrlUtils.resolve(s.homepageUrl, s.searchEngine) else "", incognito = incognito, group = group, second = second)
    }

    fun newTab(incognito: Boolean = settings.alwaysIncognito, group: String? = null, second: Boolean = false) {
        openHomeTab(incognito, group, second)
        screen = Screen.BROWSER
        stopEditing()
        menuVisible = false
    }

    fun navigate(url: String) {
        val tab = tabs.selected ?: openHomeTab()
        tabs.load(tab, url)
        screen = Screen.BROWSER
        stopEditing(navigating = true)
        chromeVisible = true
    }

    fun openInNewTab(url: String, incognito: Boolean = false, select: Boolean = true) {
        val opener = tabs.selected
        tabs.newTab(url, incognito || opener?.incognito == true, select, opener)
        if (select) screen = Screen.BROWSER else snackbar(str(R.string.opened_in_a_new_tab), str(R.string.switch_label)) {
            tabs.tabs.lastOrNull { it.url == url }?.let(tabs::select)
        }
    }

    fun submit(text: String) {
        val q = text.trim()
        if (q.isEmpty()) return stopEditing()
        navigate(UrlUtils.resolve(q, settings.searchEngine))
    }

    fun handleIntent(intent: Intent) {
        if (intent.action in setOf(
                Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_WEB_SEARCH, Intent.ACTION_PROCESS_TEXT,
                SearchWidget.ACTION_SEARCH, SearchWidget.ACTION_VOICE, SearchWidget.ACTION_INCOGNITO,
            )) onboardingSuppressed = true
        viewModelScope.launch {
            ready.await()
            if (intent.action == Intent.ACTION_VIEW && openLocalPdf(intent)) return@launch
            val text = when (intent.action) {
                Intent.ACTION_VIEW -> intent.dataString
                Intent.ACTION_WEB_SEARCH -> intent.getStringExtra("query")
                // Apps often share "Some title https://link"; open the link rather than searching the whole text.
                Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { t -> t.split(Regex("\\s+")).firstOrNull(UrlUtils::isWebUrl) ?: t }
                Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                MAIN_OPEN_DOWNLOADS -> { screen = Screen.DOWNLOADS; null }
                SearchWidget.ACTION_SEARCH, SearchWidget.ACTION_VOICE, SearchWidget.ACTION_INCOGNITO -> {
                    val incognito = intent.action == SearchWidget.ACTION_INCOGNITO || settings.alwaysIncognito
                    // Reuse an empty start page of the same kind rather than piling up blank tabs.
                    val current = tabs.selected
                    if (current == null || !current.isHome || current.incognito != incognito) newTab(incognito) else screen = Screen.BROWSER
                    startEditing()
                    dictateOnOpen = intent.action == SearchWidget.ACTION_VOICE
                    null
                }
                else -> null
            }?.trim().orEmpty()
            if (text.isEmpty()) return@launch
            val url = UrlUtils.resolve(text, settings.searchEngine)
            val incognito = settings.alwaysIncognito
            val current = tabs.selected
            if (current != null && current.isHome && current.incognito == incognito) navigate(url) else openInNewTab(url, incognito)
        }
    }

    fun goBack() {
        val tab = tabs.selected ?: return
        val view = tab.webView
        when {
            // The blocked link never loaded, so the page underneath is still the one to go back to.
            tab.error?.kind == ErrorKind.BLOCKED -> tab.error = null
            view != null && view.canGoBack() -> {
                tab.error?.sslHandler?.cancel()
                tab.error = null
                prepareHistory(tab, view, -1)
                view.goBack()
            }
            // A tab opened from another one goes back to it, like closing a popup, instead of to the start page.
            tab.openerId != null && tabs.tabs.any { it.id == tab.openerId } -> tabs.close(tab, remember = false)
            !tab.isHome -> tabs.showHome(tab)
        }
    }

    fun goForward() {
        val tab = tabs.selected ?: return
        val view = tab.webView?.takeIf { it.canGoForward() } ?: return
        prepareHistory(tab, view, 1)
        view.goForward()
    }

    /**
     * Element hiding is registered per host, and a document-start script added at page start reaches only the
     * next document. So the host of the entry the history move lands on is prepared while the WebView still
     * shows the old page; only the script, because the move can still be cancelled. A redirect stays one page
     * without its own rules, its target is unknown that early.
     */
    private fun prepareHistory(tab: BrowserTab, view: EddyWebView, delta: Int) {
        val list = view.copyBackForwardList()
        val url = list.getItemAtIndex(list.currentIndex + delta)?.url ?: return
        factory.prepareCosmetic(tab, view, url)
    }

    fun reloadOrStop() {
        val tab = tabs.selected ?: return
        if (tab.isLoading && tab.error == null) tab.webView?.stopLoading() else reload()
    }

    fun reload() {
        val tab = tabs.selected ?: return
        if (tab.error != null) retry() else tab.webView?.reload()
    }

    fun retry() {
        val tab = tabs.selected ?: return
        val url = tab.error?.url ?: tab.url
        tab.error?.sslHandler?.cancel()
        tabs.load(tab, url)
    }

    /** Explicit user consent for a bad certificate: the WebView keeps the handler while the error page is shown. */
    fun proceedDespiteSslError() {
        val tab = tabs.selected ?: return
        val handler = tab.error?.sslHandler ?: return
        factory.rememberCertificateException(tab.error!!.url)
        tab.error = null
        handler.proceed()
    }

    /** The user accepted plain http for this host; the exception lasts until the app is closed. */
    fun continueWithoutHttps() {
        val tab = tabs.selected ?: return
        val url = tab.error?.url ?: tab.httpsUpgradedFrom ?: return
        factory.allowInsecure(UrlUtils.host(url))
        tab.httpsUpgradedFrom = null
        tab.error = null
        tabs.load(tab, UrlUtils.toHttp(url))
    }

    /** Per-site page text size; null follows the global setting. */
    fun setSiteTextZoom(tab: BrowserTab, percent: Int?) {
        setSiteSetting(tab, SiteFeature.TEXT_ZOOM, percent)
    }

    fun cancelSslError() {
        val tab = tabs.selected ?: return
        tab.error?.sslHandler?.cancel()
        if (tab.canGoBack) goBack() else tabs.showHome(tab)
    }

    fun goHome() { tabs.selected?.let(tabs::showHome) }

    /** Back-gesture priority chain; returns false when nothing is left to undo (the app may then exit). */
    fun onBack(): Boolean {
        val tab = tabs.selected
        return when {
            customViewActive -> { effects.trySend(UiEffect.HideCustomView); true }
            linkTarget != null -> { linkTarget = null; true }
            siteInfoVisible -> { siteInfoVisible = false; true }
            menuVisible -> { menuVisible = false; true }
            find != null -> { closeFind(); true }
            editing -> { stopEditing(); true }
            screen == Screen.SETTINGS && settingsStack.isNotEmpty() -> { settingsStack.removeAt(settingsStack.lastIndex); true }
            screen == Screen.PDF -> { closePdf(); true }
            screen == Screen.SOURCE -> { closeSource(); true }
            screen != Screen.BROWSER -> { screen = Screen.BROWSER; true }
            fullscreen -> { toggleFullscreen(); true }
            tab == null -> false
            tab.canGoBack || !tab.isHome -> { goBack(); true }
            tab.openerId != null && tabs.tabs.any { it.id == tab.openerId } -> { tabs.close(tab, remember = false); true }
            else -> false
        }
    }

    val canHandleBack: Boolean
        get() {
            val tab = tabs.selected
            return customViewActive || fullscreen || linkTarget != null || siteInfoVisible || menuVisible || find != null || editing ||
                screen != Screen.BROWSER || tab != null && (tab.canGoBack || !tab.isHome ||
                tab.openerId?.let { opener -> tabs.tabs.any { it.id == opener } } == true)
        }

    // ---- omnibox --------------------------------------------------------------------------

    fun startEditing() {
        val tab = tabs.selected
        omniboxText = tab?.url?.takeIf { UrlUtils.isWebUrl(it) }.orEmpty()
        editing = true
        chromeVisible = true
        suggestions.value = emptyList()
        loadClipboardSuggestion()
    }

    fun dictateStarted() { dictateOnOpen = false }

    /** [navigating]: a load just started, which takes over a matching prerender, so leave it alone. */
    fun stopEditing(navigating: Boolean = false) {
        editing = false
        dictateOnOpen = false
        suggestJob?.cancel()
        suggestions.value = emptyList()
        // Whatever was typed is no longer where the user is going, so stop loading it in the background.
        if (!navigating) tabs.selected?.webView?.let(factory::cancelPrerender)
    }

    fun onOmniboxText(text: String) {
        omniboxText = text
        suggestJob?.cancel()
        suggestJob = viewModelScope.launch {
            if (text.isBlank()) {
                suggestions.value = suggestions.value.filter { it.kind == SuggestionKind.CLIPBOARD }
                return@launch
            }
            // Wait for a typing pause and swap the list once. The old list stays until the new one is ready, because
            // redrawing it on every keystroke made the field jump under the user's fingers.
            delay(SUGGEST_DEBOUNCE_MS)
            if (UrlUtils.isUrl(text)) {
                val target = UrlUtils.resolve(text, settings.searchEngine)
                val tab = tabs.selected
                factory.preconnect(target, tab)
                tab?.webView?.let { factory.prerender(it, target) }
            }
            val local = suggestionSource.local(text)
            val private = tabs.selected?.incognito == true
            val remote = if (settings.searchSuggestions && !private && !UrlUtils.isUrl(text)) suggestionSource.remote(text) else emptyList()
            suggestions.value = local + remote
        }
    }

    private fun loadClipboardSuggestion() {
        if (!settings.clipboardSuggestions) return
        val cm = app.getSystemService(ClipboardManager::class.java)
        val desc = cm.primaryClipDescription ?: return
        if (!desc.hasMimeType("text/plain") && !desc.hasMimeType("text/uri-list")) return
        val text = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString() }.getOrNull()?.trim().orEmpty()
        if (text.isEmpty() || text.length > 2048 || text == tabs.selected?.url) return
        suggestions.value = listOf(Suggestion(SuggestionKind.CLIPBOARD, text, text, if (UrlUtils.isUrl(text)) str(R.string.link_from_clipboard) else str(R.string.text_from_clipboard)))
    }

    // ---- chrome & scrolling ---------------------------------------------------------------

    override fun onScrolled(tab: BrowserTab, dy: Int, scrollY: Int) {
        if (tab.id != tabs.selectedId || editing || find != null) return
        if (System.currentTimeMillis() < ignoreScrollUntil) return
        // Full screen still hides the toolbar on scroll; the setting only covers normal browsing.
        if (settings.keepToolbar && !fullscreen) { setChrome(true); return }
        if (scrollY <= 8) { setChrome(true); scrollAccum = 0; return }
        if (dy == 0) return
        // Restart the accumulator when the direction flips so small jitters never toggle the chrome.
        if (dy > 0 != scrollAccum > 0) scrollAccum = 0
        scrollAccum += dy
        // Hiding the toolbar completely makes the page area taller. Wait until the page has scrolled further than the toolbar
        // is tall, or a short page would fit the screen and leave nothing to scroll to bring the toolbar back.
        if (settings.hideToolbar && !fullscreen && dy > 0 && scrollY < 96 * app.resources.displayMetrics.density) return
        if (scrollAccum > SCROLL_THRESHOLD) setChrome(false) else if (scrollAccum < -SCROLL_THRESHOLD) setChrome(true)
    }

    private fun setChrome(visible: Boolean) {
        if (chromeVisible == visible) return
        chromeVisible = visible
        scrollAccum = 0
        ignoreScrollUntil = System.currentTimeMillis() + 450
    }

    fun showChrome() = setChrome(true)

    fun toggleFullscreen() {
        fullscreen = !fullscreen
        setChrome(!fullscreen)
        if (fullscreen) snackbar(str(R.string.full_screen_hint))
    }

    // ---- find in page ---------------------------------------------------------------------

    fun openFind() { find = FindState(tabs.selectedId); menuVisible = false; chromeVisible = true }

    fun findQuery(q: String) {
        val state = find ?: return
        state.query = q
        val view = tabs.selected?.webView ?: return
        if (q.isEmpty()) { view.clearMatches(); state.active = 0; state.total = 0 } else view.findAllAsync(q)
    }

    fun findNext(forward: Boolean) { tabs.selected?.webView?.findNext(forward) }

    fun closeFind() {
        val id = find?.tabId
        tabs.tabs.firstOrNull { it.id == id }?.webView?.clearMatches()
        find = null
    }

    override fun onFindResult(tab: BrowserTab, active: Int, total: Int) {
        // A late result from a tab the user has left must not overwrite the count.
        find?.takeIf { it.tabId == tab.id }?.let { it.active = if (total == 0) 0 else active + 1; it.total = total }
    }

    // ---- tabs -----------------------------------------------------------------------------

    fun openTabSwitcher() {
        tabs.selected?.let { thumbnails.capture(it) }
        switcherIncognito = tabs.selected?.incognito == true
        stopEditing()
        menuVisible = false
        screen = Screen.TABS
    }

    fun selectTab(tab: BrowserTab) { tabs.select(tab); screen = Screen.BROWSER }

    /** The neighbouring tab of the same kind (normal or incognito), or null at either end. */
    fun adjacentTab(step: Int): BrowserTab? {
        val current = tabs.selected ?: return null
        val group = tabs.tabs.filter { it.incognito == current.incognito }
        return group.getOrNull(group.indexOf(current) + step)
    }

    fun closeTab(tab: BrowserTab) {
        val title = tab.displayTitle(str(R.string.tab))
        val remembered = !tab.incognito && !tab.isHome
        val wasLast = tabs.tabs.count { it.incognito == tab.incognito } == 1
        tabs.close(tab)
        // Closing the last tab lands on the new-tab page instead of leaving an empty switcher.
        if (wasLast) screen = Screen.BROWSER
        if (remembered) snackbar(str(R.string.closed, title), str(R.string.undo)) { restoreClosedTab() }
    }

    fun restoreClosedTab() {
        if (tabs.restoreClosed() != null) screen = Screen.BROWSER
    }

    fun closeAllTabs(incognito: Boolean, group: String? = null) {
        tabs.closeAll(incognito, group)
        if (tabs.tabs.none { it.incognito == switcherIncognito }) switcherIncognito = false
        // Leaving an empty switcher would be a dead end, so land on a fresh page.
        screen = Screen.BROWSER
    }

    // ---- page actions ---------------------------------------------------------------------

    fun toggleBookmark() {
        val tab = tabs.selected ?: return
        val url = tab.url
        val title = tab.title
        if (!UrlUtils.isWebUrl(url)) return
        viewModelScope.launch {
            when (val result = bookmarks.toggle(url, title)) {
                ToggleResult.Added -> snackbar(str(R.string.bookmark_saved), str(R.string.view)) { screen = Screen.BOOKMARKS }
                ToggleResult.Removed -> snackbar(str(R.string.bookmark_removed))
                is ToggleResult.Choose -> {
                    val folders = bookmarks.folders.first()
                    prompts.add(Prompt.RemoveBookmark(result.copies.map { copy ->
                        copy to if (copy.folderId == Bookmark.ROOT_FOLDER) str(R.string.bookmarks) else folders.path(copy.folderId)
                    }))
                }
            }
        }
    }

    fun removeBookmark(prompt: Prompt.RemoveBookmark, bookmark: Bookmark) {
        if (!prompts.remove(prompt)) return
        bookmarks.delete(bookmark)
        snackbar(str(R.string.bookmark_removed))
    }

    fun share(url: String? = null) {
        val target = url ?: tabs.selected?.url?.takeIf { UrlUtils.isWebUrl(it) } ?: return
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, target)
        effects.trySend(UiEffect.Launch(Intent.createChooser(send, null)))
    }

    fun toggleDesktop() {
        val tab = tabs.selected ?: return
        val view = tab.webView ?: return
        tab.desktopOverride = !tab.desktopActive
        // A fresh load, not reload(): reload restores the old page scale, so desktop layout would not zoom out to fit.
        factory.load(tab, view, tab.url)
    }

    /** Sets the main frame's media directly; the posted message reaches iframes through WebViewFactory's speed script. */
    fun setPlaybackSpeed(rate: Double) {
        tabs.selected?.webView?.evaluateJavascript(
            "document.querySelectorAll('video,audio').forEach(function(m){m.playbackRate=$rate});" +
                "for(var i=0;i<frames.length;i++)frames[i].postMessage({eddySpeed:$rate},'*')",
            null,
        )
    }

    /** Seeks started videos by [seconds]; the posted message reaches iframes through WebViewFactory's media script. */
    fun seekVideo(seconds: Int) {
        tabs.selected?.webView?.evaluateJavascript(
            "document.querySelectorAll('video').forEach(function(m){if(m.currentTime>0)m.currentTime+=$seconds});" +
                "for(var i=0;i<frames.length;i++)frames[i].postMessage({eddySeek:$seconds},'*')",
            null,
        )
    }

    fun toggleDevTools() {
        val tab = tabs.selected ?: return
        val view = tab.webView ?: return
        tab.devToolsActive = !tab.devToolsActive
        if (tab.devToolsActive) DevTools.show(app, view) else DevTools.hide(view)
    }

    fun translate(lang: String) {
        val tab = tabs.selected?.takeIf { UrlUtils.isWebUrl(it.url) } ?: return
        navigate(Translate.url(tab.url, lang))
    }

    fun toggleReader() {
        val tab = tabs.selected ?: return
        val view = tab.webView ?: return
        if (tab.readerActive) {
            tab.readerActive = false
            stopReading()
            ReaderMode.hide(view)
        } else {
            ReaderMode.show(app, view) { ok ->
                tab.readerActive = ok
                if (!ok) snackbar(str(R.string.no_article_found_on_this_page))
            }
        }
    }

    /** Speaks the text of the page as it is shown, so reader mode reads the article and nothing else. */
    fun toggleReadAloud() {
        if (readingAloud) return stopReading()
        val view = tabs.selected?.webView ?: return
        view.evaluateJavascript("(document.body&&document.body.innerText||'')") { raw ->
            val text = runCatching { JSONObject("{\"t\":$raw}").getString("t") }.getOrNull().orEmpty()
            if (text.isBlank()) snackbar(str(R.string.nothing_to_read_on_this_page)) else readAloud.speak(text)
        }
    }

    fun stopReading() = readAloud.stop()

    /** Hands the page to the system print dialog, which also offers "Save as PDF". */
    fun printPage() {
        val tab = tabs.selected ?: return
        val view = tab.webView ?: return
        val name = tab.displayTitle(tab.host).ifBlank { str(R.string.page_2) }.take(80)
        effects.trySend(UiEffect.Print(view.createPrintDocumentAdapter(name), name))
    }

    fun toggleDesktopForSite() {
        val tab = tabs.selected ?: return
        val host = UrlUtils.displayHost(tab.url)
        val on = sites.peek(host, tab.incognito)?.desktop == SiteSettings.ALLOW
        sites.set(host, SiteFeature.DESKTOP, if (on) null else SiteSettings.ALLOW, tab.incognito)
        tab.desktopOverride = null
        tab.webView?.let { factory.load(tab, it, tab.url) }
    }

    fun addShortcut(tab: BrowserTab) {
        if (!UrlUtils.isWebUrl(tab.url)) return
        viewModelScope.launch {
            store.update { s ->
                val n = s.shortcuts.size
                s.copy(shortcuts = s.shortcuts + Shortcut(UUID.randomUUID().toString(), tab.displayTitle(tab.host), tab.url, n, n))
            }
            snackbar(str(R.string.added_to_home_shortcuts))
        }
    }

    /** Pins a launcher icon that opens the page in Eddy. The launcher shows its own confirmation. */
    fun addToLauncher(tab: BrowserTab) {
        if (!UrlUtils.isWebUrl(tab.url)) return
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(app)) { snackbar(str(R.string.your_launcher_does_not_support_shortcuts)); return }
        viewModelScope.launch {
            val icon = (tab.favicon ?: favicons.load(UrlUtils.displayHost(tab.url)))
                ?.let { IconCompat.createWithBitmap(it) } ?: IconCompat.createWithResource(app, R.mipmap.ic_launcher)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(tab.url), app, MainActivity::class.java)
            val info = ShortcutInfoCompat.Builder(app, UUID.randomUUID().toString())
                .setShortLabel(tab.displayTitle(tab.host).ifBlank { tab.host }).setIcon(icon).setIntent(intent).build()
            ShortcutManagerCompat.requestPinShortcut(app, info, null)
        }
    }

    fun setSiteSetting(tab: BrowserTab, feature: SiteFeature, value: Int?) {
        val host = if (feature in setOf(SiteFeature.CAMERA, SiteFeature.MICROPHONE, SiteFeature.LOCATION)) {
            UrlUtils.origin(tab.url) ?: return
        } else UrlUtils.displayHost(tab.url)
        sites.set(host, feature, value, tab.incognito)
        // A reload keeps the URL, so onPageStarted would carry the old count over to the new blocking state.
        if (feature == SiteFeature.CONTENT_BLOCKING) { tab.blockedRaw = 0; tab.blockedCount = 0 }
        tab.webView?.let { factory.prepare(tab, it, tab.url) }
        if (feature == SiteFeature.JAVASCRIPT || feature == SiteFeature.CONTENT_BLOCKING || feature == SiteFeature.THIRD_PARTY_COOKIES) {
            tab.webView?.reload()
        }
    }

    fun cookieCount(tab: BrowserTab): Int =
        factory.cookieManager(tab).getCookie(tab.url)?.split(';')?.count { it.isNotBlank() } ?: 0

    @android.annotation.SuppressLint("RequiresFeature")
    fun clearSiteData(tab: BrowserTab) {
        val storage = factory.webStorage(tab)
        if (storage != null && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DELETE_BROWSING_DATA)) {
            androidx.webkit.WebStorageCompat.deleteBrowsingDataForSite(storage, tab.url) {
                factory.cookieManager(tab).flush()
                tab.webView?.reload()
                snackbar(str(R.string.site_data_cleared))
            }
            return
        }
        val cm = factory.cookieManager(tab)
        val url = tab.url
        // WebView only reveals names, and a cookie is deleted only by an exact Domain and Path match,
        // so expire each name for the host, every parent domain and every path prefix of this page.
        val host = UrlUtils.host(url)
        val labels = host.split('.')
        val domains = listOf("") + (0 until (labels.size - 1).coerceAtLeast(0)).map { "; Domain=" + labels.drop(it).joinToString(".") }
        val segments = runCatching { java.net.URI(url).path }.getOrNull().orEmpty().split('/').filter { it.isNotEmpty() }
        val paths = listOf("/") + segments.indices.map { "/" + segments.take(it + 1).joinToString("/") }
        val secure = if (UrlUtils.isHttps(url)) "; Secure" else ""
        val writes = cm.getCookie(url)?.split(';')?.map { it.substringBefore('=').trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
            .flatMap { name -> domains.flatMap { d -> paths.map { p -> "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$p$d$secure" } } }
        var pending = writes.size
        fun done() {
            cm.flush()
            UrlUtils.origin(url)?.let { factory.webStorage(tab)?.deleteOrigin(it) }
            tab.webView?.reload()
            snackbar(str(R.string.site_data_partially_cleared))
        }
        if (pending == 0) return done()
        // Reload only after every expiry has landed, or the page could send the old cookies once more.
        writes.forEach { cm.setCookie(url, it) { if (--pending == 0) done() } }
    }

    fun clearBrowsingData(types: Set<DataType>, historyRangeMillis: Long?) {
        viewModelScope.launch {
            clearStoredBrowsingData(
                app, container, types, historyRangeMillis,
                webView = tabs.selected?.takeIf { !it.incognito && !it.second }?.webView,
            )
            snackbar(str(R.string.browsing_data_cleared))
        }
    }

    /** The PDF the built-in reader is showing, if any. */
    var openPdf by mutableStateOf<OpenPdf?>(null)
        private set

    fun openFile(uri: String, mime: String, name: String = "") {
        // PDFs stay in the app; the reader offers "open in another app" for anyone who wants one.
        if (mime.substringBefore(';').trim().equals("application/pdf", true) || name.endsWith(".pdf", true)) {
            showPdf(OpenPdf(uri, name, if (screen == Screen.PDF) openPdf?.from ?: Screen.BROWSER else screen, downloaded = true))
            return
        }
        if (TEXT_MIME.matches(mime.substringBefore(';').trim().lowercase()) || name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS) {
            viewModelScope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        app.contentResolver.openInputStream(Uri.parse(uri))?.bufferedReader()?.use { r ->
                            val buf = CharArray(8192)
                            buildString {
                                while (length < MAX_SOURCE_CHARS) {
                                    val n = r.read(buf)
                                    if (n < 0) break
                                    append(buf, 0, n)
                                }
                            }
                        }
                    }.getOrNull()
                }
                if (text == null) return@launch snackbar(str(R.string.could_not_open_this_file_or_it_was_moved))
                openSource = OpenSource(name, text, screen)
                screen = Screen.SOURCE
            }
            return
        }
        effects.trySend(UiEffect.OpenFile(uri, mime))
    }

    /** The text the source viewer is showing, if any. */
    var openSource by mutableStateOf<OpenSource?>(null)
        private set

    fun viewPageSource() {
        val tab = tabs.selected ?: return
        val view = tab.webView ?: return
        // ponytail: the live DOM, not the raw response, so script changes show; fetch the URL if exact bytes matter.
        val js = "(document.doctype?new XMLSerializer().serializeToString(document.doctype)+'\\n':'')+document.documentElement.outerHTML"
        view.evaluateJavascript(js) { raw ->
            // The ad-hiding style is ours, not the site's.
            val text = runCatching { JSONObject("{\"t\":$raw}").getString("t") }.getOrNull()
                ?.replace("<style>${WebViewFactory.COSMETIC_CSS}</style>", "")
            if (text.isNullOrEmpty()) return@evaluateJavascript snackbar(str(R.string.could_not_read_page_source))
            openSource = OpenSource(tab.url, text, Screen.BROWSER)
            screen = Screen.SOURCE
        }
    }

    fun viewAppLogs() {
        viewModelScope.launch {
            // An app may read its own process's logcat without any permission.
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    ProcessBuilder("logcat", "-d", "-v", "time", "--pid=${android.os.Process.myPid()}")
                        .redirectErrorStream(true).start().inputStream.bufferedReader().use { it.readText() }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) return@launch snackbar(str(R.string.no_logs_to_show))
            openSource = OpenSource(str(R.string.app_logs), text, screen, isLog = true)
            screen = Screen.SOURCE
        }
    }

    fun closeSource() {
        screen = openSource?.from ?: Screen.BROWSER
        openSource = null
    }

    fun copySource() {
        val source = openSource ?: return
        // The clipboard goes through Binder, which refuses anything past roughly 1 MB.
        runCatching { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(source.name, source.text)) }
            .onSuccess { snackbar(str(R.string.source_copied)) }.onFailure { snackbar(str(R.string.too_large_to_copy)) }
    }

    private fun showPdf(pdf: OpenPdf) {
        closePdf()
        openPdf = pdf
        screen = Screen.PDF
    }

    /** Opens the reader at once and fills it when [fetch] has written the file and returned its name. */
    private fun openTempPdf(name: String, incognito: Boolean, fetch: suspend (File) -> String) {
        val loading = OpenPdf(null, name, Screen.BROWSER)
        showPdf(loading)
        val dir = File(pdfDir, (if (incognito) "private/" else "normal/") + UUID.randomUUID())
        pdfJob = viewModelScope.launch {
            var opened = false
            try {
                val file = withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    val part = File(dir, "part")
                    File(dir, DownloadNames.forPdf(fetch(part))).also { if (!part.renameTo(it)) throw IOException("Cannot rename") }
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
                openPdf = OpenPdf(uri.toString(), file.name, Screen.BROWSER, file = file, incognito = incognito)
                opened = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (openPdf === loading) closePdf()
                snackbar(str(R.string.could_not_open_this))
            } finally {
                if (!opened) dir.deleteRecursively()
            }
        }
    }

    /** A PDF another app asked Eddy to open. Returns false when [intent] is something else. */
    private suspend fun openLocalPdf(intent: Intent): Boolean {
        val uri = intent.data ?: return false
        val content = uri.scheme == ContentResolver.SCHEME_CONTENT
        if (!content && uri.scheme != ContentResolver.SCHEME_FILE) return false
        val type = intent.type ?: if (content) withContext(Dispatchers.IO) { runCatching { app.contentResolver.getType(uri) }.getOrNull() } else null
        if (!type.equals("application/pdf", true) && !(type == null && uri.path.orEmpty().endsWith(".pdf", true))) return false
        if (!content) {
            // Copied, because Android refuses to pass a file:// address on when the PDF is shared.
            openTempPdf(uri.lastPathSegment.orEmpty(), incognito = false) { target ->
                val source = File(uri.path.orEmpty()).canonicalFile
                // Any app can send this intent; it must not reach Eddy's own files.
                if (source.startsWith(app.dataDir.canonicalFile)) throw IOException("Private file")
                source.copyTo(target)
                source.name
            }
            return true
        }
        if (uri.authority.orEmpty().substringAfterLast('@').startsWith(app.packageName)) return true
        val name = withContext(Dispatchers.IO) {
            runCatching {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()
        }
        showPdf(OpenPdf(uri.toString(), name.orEmpty(), Screen.BROWSER))
        return true
    }

    fun closePdf() {
        pdfJob?.cancel()
        val pdf = openPdf ?: return
        if (!pdf.handedOut) pdf.file?.parentFile?.deleteRecursively()
        openPdf = null
        if (screen == Screen.PDF) screen = pdf.from
    }

    /** Saves the open PDF from the copy on screen, so it needs no second request. */
    fun savePdf() {
        val pdf = openPdf ?: return
        val uri = pdf.uri ?: return
        val epoch = privateSessionEpoch
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val copy = File.createTempFile("save", null, app.cacheDir)
                    try {
                        (app.contentResolver.openInputStream(Uri.parse(uri)) ?: throw IOException("Cannot open")).use { input ->
                            copy.outputStream().use { input.copyTo(it) }
                        }
                        downloads.importFile(copy, DownloadNames.forPdf(pdf.name), "application/pdf", pdf.incognito) { epoch == privateSessionEpoch }
                    } finally {
                        copy.delete()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snackbar(str(R.string.download_failed))
            }
        }
    }

    fun openPdfExternally() {
        val pdf = openPdf ?: return
        pdf.handedOut = true
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(pdf.uri ?: return), "application/pdf")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Eddy opens PDFs too, so leave it out of the list.
        val chooser = Intent.createChooser(view, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(app, MainActivity::class.java)))
        effects.trySend(UiEffect.Launch(chooser))
    }

    fun sharePdf() {
        val pdf = openPdf ?: return
        if (pdf.uri == null) return
        pdf.handedOut = true
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(pdf.uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        effects.trySend(UiEffect.Launch(Intent.createChooser(send, null)))
    }

    fun snackbar(text: String, action: String? = null, block: (() -> Unit)? = null) {
        snackbarChannel.trySend(SnackbarMessage(text, action, block))
    }

    // ---- passwords ------------------------------------------------------------------------

    override fun onAutofillMessage(tab: BrowserTab, origin: String, data: String, reply: JavaScriptReplyProxy) {
        if (!origin.startsWith("http://") && !origin.startsWith("https://")) return
        val json = runCatching { JSONObject(data) }.getOrNull() ?: return
        when (json.optString("t")) {
            "submit" -> {
                val password = json.optString("p")
                if (!settings.savePasswords || tab.incognito || password.isEmpty() || password.length > MAX_PASSWORD_LENGTH) return
                pendingLogin = PendingLogin(tab.id, origin, json.optString("u").take(MAX_USERNAME_LENGTH), password, System.currentTimeMillis())
                viewModelScope.launch {
                    // Single-page apps never reload, so check once the request has had time to finish.
                    delay(PENDING_CHECK_MS)
                    resolvePendingLogin(tab, fromTimer = true)
                }
            }
            "focus" -> if (settings.autofillPasswords) viewModelScope.launch {
                val logins = passwords.forOrigin(origin)
                autofillOffer = if (logins.isEmpty()) null else AutofillOffer(tab.id, origin, logins, reply)
            }
        }
    }

    /**
     * A sign-in worked when the page that follows it no longer shows a password field. Only then is the user asked,
     * so a mistyped password is never offered for saving.
     */
    private fun resolvePendingLogin(tab: BrowserTab, fromTimer: Boolean) {
        val pending = pendingLogin ?: return
        if (pending.tabId != tab.id) return
        if (System.currentTimeMillis() - pending.at > PENDING_EXPIRY_MS) { pendingLogin = null; return }
        // A navigation is in flight; onPageFinished resolves it.
        if (fromTimer && tab.isLoading) return
        val view = tab.webView ?: return
        pendingLogin = null
        view.evaluateJavascript(AutofillScript.PASSWORD_FIELD_VISIBLE) { result ->
            if (result == "false") viewModelScope.launch { offerToSave(pending) }
        }
    }

    private suspend fun offerToSave(p: PendingLogin) {
        if (passwords.isBlocked(p.origin)) return
        val existing = passwords.find(p.origin, p.username)
        if (existing != null && passwords.decrypt(existing) == p.password) {
            passwords.touch(existing.id)
            return
        }
        savePrompt = SaveLoginPrompt(p.tabId, p.origin, p.username, p.password, existing?.id)
    }

    fun confirmSaveLogin() {
        val p = savePrompt ?: return
        savePrompt = null
        viewModelScope.launch {
            passwords.save(p.origin, p.username, p.password)
            snackbar(if (p.existingId != null) str(R.string.password_updated) else str(R.string.password_saved), str(R.string.view)) { screen = Screen.PASSWORDS }
        }
    }

    fun neverSaveLogin() {
        val p = savePrompt ?: return
        savePrompt = null
        passwords.neverSave(p.origin)
        snackbar(str(R.string.eddy_will_not_offer_to_save_passwords_fo, UrlUtils.displayHost(p.origin)))
    }

    fun dismissSaveLogin() { savePrompt = null }

    fun fillLogin(offer: AutofillOffer, login: LoginEntity) {
        autofillOffer = null
        viewModelScope.launch {
            val password = passwords.decrypt(login) ?: return@launch snackbar(str(R.string.eddy_could_not_decrypt_this_password))
            offer.reply.postMessage(JSONObject().put("u", login.username).put("p", password).toString())
            passwords.touch(login.id)
        }
    }

    /** Copies a secret and clears it from the clipboard after a minute if nothing else replaced it. */
    fun copySecret(label: String, secret: String) {
        val clip = ClipData.newPlainText(label, secret).apply {
            description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
                putBoolean(ClipboardClearReceiver.MARK, true)
            }
        }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        ClipboardClearReceiver.schedule(app, CLIPBOARD_CLEAR_MS)
        snackbar(str(R.string.label_copied, label))
    }

    // ---- prompts --------------------------------------------------------------------------

    fun dismissPrompt(prompt: Prompt) { prompts.remove(prompt) }

    fun answerPermission(prompt: Prompt.Permission, allow: Boolean, remember: Boolean) {
        prompt.answer.complete(PermissionAnswer(allow, remember))
        prompts.remove(prompt)
    }

    fun answerAuth(prompt: Prompt.HttpAuth, user: String?, password: String?) {
        if (user == null) prompt.handler.cancel() else prompt.handler.proceed(user, password.orEmpty())
        prompts.remove(prompt)
    }

    fun answerExternal(prompt: Prompt.ExternalApp, open: Boolean) {
        prompts.remove(prompt)
        val tab = tabs.tabs.firstOrNull { it.id == prompt.tabId } ?: return
        if (tab.id != tabs.selectedId) return
        if (open) launchExternal(tab, prompt.intent, prompt.fallbackUrl) else externalFallback(tab, prompt.fallbackUrl)
    }

    private fun externalFallback(tab: BrowserTab, url: String?) {
        if (tab.id == tabs.selectedId && tab in tabs.tabs && url != null && UrlUtils.isWebUrl(url)) tabs.load(tab, url)
    }

    private fun launchExternal(tab: BrowserTab, intent: Intent, fallback: String?) {
        // An empty new tab opened only to reach the app is useless once the app has it.
        val closeEmptyPopup = { if (tab.popup && !UrlUtils.isWebUrl(tab.url)) tabs.close(tab, remember = false) }
        effects.trySend(UiEffect.Launch(intent, onSuccess = closeEmptyPopup) {
            if (fallback != null && UrlUtils.isWebUrl(fallback)) externalFallback(tab, fallback)
            else snackbar(str(R.string.no_app_can_open_this))
        })
    }

    private suspend fun requestRuntimePermissions(perms: List<String>): Map<String, Boolean> {
        val result = CompletableDeferred<Map<String, Boolean>>()
        effects.send(UiEffect.RequestPermissions(perms, result))
        return result.await()
    }

    // ---- BrowserHost ----------------------------------------------------------------------

    override fun onPageFinished(tab: BrowserTab) {
        val url = tab.url
        val now = System.currentTimeMillis()
        if (!tab.incognito && UrlUtils.isWebUrl(url) && !(tab.lastHistoryUrl == url && now - tab.lastHistoryAt < 5000)) {
            tab.lastHistoryUrl = url
            tab.lastHistoryAt = now
            // Until the insert returns, a title change must not land on the previous page's row.
            tab.lastHistoryId = 0
            viewModelScope.launch { tab.lastHistoryId = history.record(url, tab.title) }
        }
        resolvePendingLogin(tab, fromTimer = false)
        viewModelScope.launch {
            delay(700) // let the page paint before taking the preview
            if (tab.id == tabs.selectedId && screen == Screen.BROWSER) thumbnails.capture(tab)
        }
        tabs.requestPersist()
    }

    /** Names the playing page in the media notification. Incognito titles stay out of it. */
    fun updateMediaTitle() = MediaService.setTitle(app, tabs.selected?.takeIf { !it.incognito }?.title?.takeIf { it.isNotBlank() })

    override fun onTitleChanged(tab: BrowserTab) {
        if (tab.id == tabs.selectedId) updateMediaTitle()
        if (!tab.incognito && tab.lastHistoryUrl == tab.url) history.updateTitle(tab.lastHistoryId, tab.title)
    }

    override fun handleExternalIntent(tab: BrowserTab, intent: Intent, userGesture: Boolean, fallbackUrl: String?) {
        if (tab.id != tabs.selectedId || tab !in tabs.tabs) return
        // intent:#Intent;package=…;end has no data to hand over; the page's fallback is all that is left.
        val data = intent.data ?: return externalFallback(tab, fallbackUrl)
        if (data.scheme?.lowercase() in setOf("file", "content", "javascript", "data")) return
        // A page supplies a URL and optional package, never arbitrary Android actions,
        // components, selectors, flags, or extras.
        val safe = Intent(Intent.ACTION_VIEW, data).addCategory(Intent.CATEGORY_BROWSABLE)
        intent.`package`?.takeUnless { it == app.packageName }?.let(safe::setPackage)
        if (!userGesture || settings.externalLinks == ExternalLinks.NEVER) {
            // Redirects that no one asked for never leave the browser.
            if (fallbackUrl != null && UrlUtils.isWebUrl(fallbackUrl)) externalFallback(tab, fallbackUrl)
            else if (userGesture) snackbar(str(R.string.opening_other_apps_is_turned_off))
            return
        }
        if (settings.externalLinks == ExternalLinks.ALWAYS) launchExternal(tab, safe, fallbackUrl)
        else prompts.add(Prompt.ExternalApp(null, safe, fallbackUrl, tab.id))
    }

    override fun requestFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean =
        effects.trySend(UiEffect.ChooseFile(callback, params)).isSuccess

    override fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        customViewActive = true
        effects.trySend(UiEffect.ShowCustomView(view, callback))
    }

    override fun hideCustomView() {
        customViewActive = false
        effects.trySend(UiEffect.HideCustomView)
    }

    fun onCustomViewClosed() { customViewActive = false }

    override fun requestWebPermission(tab: BrowserTab, request: PermissionRequest) = permissions.onWebRequest(request, tab.incognito)
    override fun cancelWebPermission(request: PermissionRequest) = permissions.cancel(request)
    override fun cancelGeolocation(origin: String) = permissions.cancelGeolocation(origin)

    override fun requestGeolocation(tab: BrowserTab, origin: String, callback: GeolocationPermissions.Callback) =
        permissions.onGeolocation(origin, callback, tab.incognito)

    override fun requestHttpAuth(tab: BrowserTab, handler: HttpAuthHandler, host: String, realm: String) {
        prompts.add(Prompt.HttpAuth(host, realm, handler))
    }

    override fun createPopup(parent: BrowserTab, resultMsg: Message, userGesture: Boolean): Boolean {
        val host = UrlUtils.displayHost(parent.url)
        val policy = sites.peek(host, parent.incognito)?.popups
        val allow = policy == SiteSettings.ALLOW || (policy != SiteSettings.BLOCK && userGesture)
        if (!allow) {
            snackbar(str(R.string.popup_blocked), str(R.string.allow)) { sites.set(host, SiteFeature.POPUPS, SiteSettings.ALLOW, parent.incognito) }
            return false
        }
        val switch = settings.switchToNewTabs
        if (switch) screen = Screen.BROWSER
        return tabs.createPopup(parent, resultMsg).also { created ->
            if (created && !switch) snackbar(str(R.string.opened_in_a_new_tab), str(R.string.switch_label)) { tabs.tabs.lastOrNull { it.openerId == parent.id }?.let(::selectTab) }
        }
    }

    override fun closeWindow(view: EddyWebView) {
        tabs.tabFor(view)?.let { tabs.close(it, remember = false) }
    }

    var readingAloud by mutableStateOf(false)
        private set
    private val readAloud = ReadAloud(app) { readingAloud = it }

    private val blobDownloader = BlobDownloader(app, viewModelScope, downloads) { message, id ->
        snackbar(message, if (id != null) str(R.string.view) else null) { screen = Screen.DOWNLOADS }
    }

    override fun onBlobMessage(tab: BrowserTab, origin: String, data: String, reply: JavaScriptReplyProxy) =
        blobDownloader.onMessage(tab, origin, data) { reply.postMessage(it) }

    override fun startDownload(tab: BrowserTab, url: String, userAgent: String, contentDisposition: String, mime: String, length: Long) {
        val named = contentDisposition.contains("filename", ignoreCase = true)
        val readable = DownloadNames.opensInReader(url, contentDisposition, mime)
        if ((!named || readable) && tab.webView != null) {
            // Ask the page which name the link requested (a[download]); WebView never passes it on. Read once, so it
            // cannot name a later download.
            tab.webView?.evaluateJavascript("(function(){var n=window.__eddyDownloadName||'';window.__eddyDownloadName='';return n})()") { raw ->
                val name = runCatching { JSONArray("[$raw]").getString(0) }.getOrNull().orEmpty().replace("\"", "")
                // A link marked as a download stays one. So does a PDF in a background tab, which must not cover the page on screen.
                if (readable && name.isEmpty() && tab.id == tabs.selectedId && screen == Screen.BROWSER) {
                    return@evaluateJavascript openWebPdf(tab, url, userAgent, contentDisposition, mime)
                }
                confirmDownload(tab, url, userAgent, if (name.isNotEmpty() && !named) "attachment; filename=\"$name\"" else contentDisposition.ifBlank { "attachment" }, mime, length)
            }
            return
        }
        confirmDownload(tab, url, userAgent, contentDisposition, mime, length)
    }

    private fun openWebPdf(tab: BrowserTab, url: String, userAgent: String, contentDisposition: String, mime: String) {
        // Leaves the tab on the page the link was on, which is where Back returns.
        releaseDownloadTab(tab, url)
        val cookie = runCatching { factory.cookieManager(tab).getCookie(url) }.getOrNull().orEmpty()
        val request = DownloadRequest(url, userAgent, tab.url, contentDisposition, mime, -1, tab.incognito, cookie, tab.second)
        openTempPdf(UrlUtils.displayHost(url), tab.incognito) { downloads.fetch(request, it) }
    }

    private fun confirmDownload(tab: BrowserTab, url: String, userAgent: String, contentDisposition: String, mime: String, length: Long) {
        // guessFileName swaps the extension to match the MIME type, but data: and blob: saves keep the page's name as written.
        val name = listOf(URLUtil.guessFileName(url, contentDisposition, mime.ifBlank { null }), DownloadNames.forDownload(url, contentDisposition, mime))
            .firstOrNull(DownloadNames::isExecutable)
        // A page can start a download without the user picking anything, so an installer gets a question first.
        if (name != null) {
            val source = if (UrlUtils.isWebUrl(url)) url else tab.url
            prompts.add(
                Prompt.RiskyDownload(name, UrlUtils.displayHost(source), insecure = !UrlUtils.isHttps(source)) {
                    startDownloadNow(tab, url, userAgent, contentDisposition, mime, length)
                },
            )
            return
        }
        startDownloadNow(tab, url, userAgent, contentDisposition, mime, length)
    }

    override fun onClipboardRead(tab: BrowserTab, origin: String, reply: JavaScriptReplyProxy) {
        // Only the page on screen may ask; a background tab would get a dialog the user cannot place.
        // The page script checks for a tap too, but a page can call the bridge directly, so check here as well
        // (5 seconds, as Chrome's activation window), and keep at most one paste prompt open.
        val tapped = tab.webView?.let { android.os.SystemClock.uptimeMillis() - it.lastInteraction < 5_000 } == true
        if (tab.id != tabs.selectedId || !tapped || prompts.any { it is Prompt.Paste } ||
            (!origin.startsWith("http://") && !origin.startsWith("https://"))
        ) {
            return reply.postMessage("{\"ok\":false}")
        }
        prompts.add(Prompt.Paste(UrlUtils.displayHost(origin), reply))
    }

    fun answerPaste(prompt: Prompt.Paste, allow: Boolean) {
        prompts.remove(prompt)
        val cm = app.getSystemService(ClipboardManager::class.java)
        val text = if (allow) runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString() }.getOrNull().orEmpty() else null
        val json = if (text != null) JSONObject().put("ok", true).put("text", text) else JSONObject().put("ok", false)
        runCatching { prompt.reply.postMessage(json.toString()) }
    }

    fun answerRiskyDownload(prompt: Prompt.RiskyDownload, download: Boolean) {
        prompts.remove(prompt)
        if (download) prompt.start()
    }

    private fun startDownloadNow(tab: BrowserTab, url: String, userAgent: String, contentDisposition: String, mime: String, length: Long) {
        if (tab.incognito && tab !in tabs.tabs) return
        val epoch = privateSessionEpoch
        val sessionOpen = { epoch == privateSessionEpoch }
        if (url.startsWith("blob:")) {
            if (!pageBridgeSupported) return snackbar(str(R.string.this_webview_is_too_old_to_save_this_dow))
            return blobDownloader.start(tab, url, contentDisposition, mime, sessionOpen)
        }
        releaseDownloadTab(tab, url)
        // The other app gets only the URL (no cookies), and incognito downloads must not leave the private session.
        if (settings.externalDownloads && !tab.incognito && UrlUtils.isWebUrl(url)) {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime.ifBlank { null })
            val chooser = Intent.createChooser(view, null)
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(app, MainActivity::class.java)))
            effects.trySend(UiEffect.Launch(chooser))
            return
        }
        enqueueDownload(tab, url, userAgent, contentDisposition, mime, length, sessionOpen)
    }

    /**
     * A typed or opened address that turns out to be a file never becomes a page, so the tab still holds the file's
     * address and would fetch it again when restored. Put the tab back on the page it shows, or drop it if it shows none.
     */
    private fun releaseDownloadTab(tab: BrowserTab, url: String) {
        if (tab.url != url) return
        val shown = tab.webView?.copyBackForwardList()?.currentItem
        // Closing the last incognito tab ends the session, which would cancel this download.
        val lastPrivate = tab.incognito && tabs.tabs.count { it.incognito } == 1
        when {
            shown != null -> { tab.url = shown.url; tab.title = shown.title.orEmpty(); tab.isLoading = false; tabs.requestPersist() }
            tabs.tabs.size > 1 && !lastPrivate -> tabs.close(tab, remember = false)
            else -> tabs.showHome(tab)
        }
    }

    private fun enqueueDownload(tab: BrowserTab, url: String, userAgent: String, contentDisposition: String, mime: String, length: Long, sessionOpen: () -> Boolean) {
        viewModelScope.launch {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) requestRuntimePermissions(listOf(Manifest.permission.POST_NOTIFICATIONS))
            if (tab.incognito && !sessionOpen()) return@launch
            val cookie = runCatching { factory.cookieManager(tab).getCookie(url) }.getOrNull().orEmpty()
            runCatching {
                downloads.enqueue(DownloadRequest(url, userAgent, tab.url, contentDisposition, mime, length, tab.incognito, cookie, tab.second), sessionOpen)
            }
                .onSuccess {
                    snackbar(str(R.string.download_started), str(R.string.view)) { screen = Screen.DOWNLOADS }
                }
                .onFailure { if (it is CancellationException) throw it else snackbar(str(R.string.could_not_start_download)) }
        }
    }

    override fun onLongPress(tab: BrowserTab, target: HitTarget) { linkTarget = target }

    override fun onRenderGone(tab: BrowserTab) = tabs.discardView(tab)

    // ---- lifecycle ------------------------------------------------------------------------

    fun onStop(saveTabs: Boolean) {
        passwordsUnlocked = false
        if (saveTabs) tabs.persistNow()
    }

    override fun onCleared() {
        MediaService.pauseAll = null
        readAloud.release()
        runCatching { app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        if (tabs.tabs.any { it.incognito }) endPrivateSession()
        tabs.destroyAll()
        super.onCleared()
    }

    val engine: SearchEngine get() = settings.searchEngine

    companion object {
        private const val SUGGEST_DEBOUNCE_MS = 200L
        const val MAIN_OPEN_DOWNLOADS = "app.eddy.browser.OPEN_DOWNLOADS"
        private const val SCROLL_THRESHOLD = 36
        private const val PENDING_CHECK_MS = 2500L
        private const val PENDING_EXPIRY_MS = 30_000L
        private const val CLIPBOARD_CLEAR_MS = 60_000L
        private const val MAX_PASSWORD_LENGTH = 256
        private const val MAX_USERNAME_LENGTH = 256
    }
}
