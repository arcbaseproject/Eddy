package app.eddy.browser.privacy

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.eddy.browser.AppContainer
import app.eddy.browser.EddyApp
import app.eddy.browser.browser.WebViewFactory
import app.eddy.browser.data.models.DataType
import app.eddy.browser.data.models.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Deletes the selected browsing data when the task is swiped out of recents, for the "clear when I leave" setting.
 * A service is the only place Android still calls code after the task is gone; the activity's own
 * lifecycle callbacks are not guaranteed to run.
 */
class ExitCleanupService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    // Not sticky: a restart after a low-memory kill would only spin the app up in the background for nothing.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        val container = (application as EddyApp).container
        val settings = container.settings.value
        if (ExitCleanup.shouldRun(settings)) {
            // The process is about to go away, so this runs inline rather than on a scope that may never resume.
            runCatching { runBlocking { ExitCleanup.run(this@ExitCleanupService, container, settings.clearOnExitTypes, await = false) } }
        } else {
            ExitCleanup.clearPending(this@ExitCleanupService)
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        /** Cheap to call repeatedly; the service does nothing until the task is removed. */
        fun arm(context: Context) {
            ExitCleanup.markOpen(context)
            runCatching { context.startService(Intent(context, ExitCleanupService::class.java)) }
        }
    }
}

/**
 * Android stops idle background services about a minute after the app leaves the screen, so [ExitCleanupService]
 * often never hears about the swipe. A marker file records a session that has not been cleaned up yet; the next
 * cold start finishes the job before any tab is restored. The swipe cleanup leaves the marker in place, because Android
 * may kill the process before WebView has deleted everything.
 */
object ExitCleanup {
    private fun marker(context: Context) = File(context.filesDir, "session_open")

    fun markOpen(context: Context) { runCatching { marker(context).createNewFile() } }

    fun clearPending(context: Context) { runCatching { marker(context).delete() } }

    fun pending(context: Context) = marker(context).exists()

    /** Saved passwords are manual-only and never deleted automatically on exit. */
    fun effectiveTypes(types: Set<DataType>): Set<DataType> = types - DataType.PASSWORDS

    fun shouldRun(settings: Settings): Boolean = settings.clearOnExit && effectiveTypes(settings.clearOnExitTypes).isNotEmpty()

    /** Call on the main thread: the WebView storage APIs need it. */
    suspend fun run(
        context: Context,
        container: AppContainer,
        types: Set<DataType> = container.settings.value.clearOnExitTypes,
        await: Boolean = true,
    ) {
        clearBrowsingData(context, container, effectiveTypes(types), clearSessionFiles = true, await = await)
    }
}

/**
 * Clears the requested browsing data types. Must be called on the main thread when [DataType.COOKIES] or
 * [DataType.CACHE] is included because WebView storage APIs require it. Pass [await] = false when the caller blocks the
 * main thread: WebView reports completion there, so waiting would only time out.
 */
suspend fun clearBrowsingData(
    context: Context,
    container: AppContainer,
    types: Set<DataType>,
    historyRangeMillis: Long? = null,
    webView: WebView? = null,
    clearSessionFiles: Boolean = false,
    await: Boolean = true,
) {
    clearSelectedData(
        types = types,
        clearHistory = {
            withContext(Dispatchers.IO) {
                if (historyRangeMillis == null) container.history.clearNow()
                else container.history.deleteSinceNow(historyRangeMillis)
                if (clearSessionFiles) clearSavedSessionFiles(context.filesDir)
            }
        },
        clearCookies = {
            clearSiteStorage(CookieManager.getInstance(), WebStorage.getInstance(), await)
            WebViewFactory.secondProfile()?.let { clearSiteStorage(it.cookieManager, it.webStorage, await) }
        },
        clearCache = {
            if (webView != null) webView.clearCache(true) else WebView(context).apply { clearCache(true); destroy() }
            WebViewFactory.secondProfile()?.let { WebView(context).apply { WebViewCompat.setProfile(this, it.name); clearCache(true); destroy() } }
            withContext(Dispatchers.IO) { container.favicons.clear() }
            container.thumbnails.clear()
        },
        clearDownloads = { withContext(Dispatchers.IO) { container.downloads.clearFinishedNow() } },
        clearSiteSettings = { withContext(Dispatchers.IO) { container.sites.resetAllNow() } },
        clearPasswords = { withContext(Dispatchers.IO) { container.passwords.deleteAllNow() } },
    )
}

private suspend fun clearSiteStorage(cookies: CookieManager, storage: WebStorage, await: Boolean) {
    cookies.removeAllCookies(null)
    cookies.flush()
    storage.deleteAllData()
    // deleteAllData leaves service workers and their caches behind.
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
        val done = CompletableDeferred<Unit>()
        WebStorageCompat.deleteBrowsingData(storage) { done.complete(Unit) }
        if (await) withTimeoutOrNull(5_000) { done.await() }
    }
}

internal suspend fun clearSelectedData(
    types: Set<DataType>,
    clearHistory: suspend () -> Unit,
    clearCookies: suspend () -> Unit,
    clearCache: suspend () -> Unit,
    clearDownloads: suspend () -> Unit,
    clearSiteSettings: suspend () -> Unit,
    clearPasswords: suspend () -> Unit,
) {
    if (types.isEmpty()) return
    if (DataType.HISTORY in types) clearHistory()
    if (DataType.COOKIES in types) clearCookies()
    if (DataType.CACHE in types) clearCache()
    if (DataType.DOWNLOADS in types) clearDownloads()
    if (DataType.SITE_SETTINGS in types) clearSiteSettings()
    if (DataType.PASSWORDS in types) clearPasswords()
}

internal fun clearSavedSessionFiles(filesDir: File) {
    // Restored tabs carry their whole back/forward history, so they go too. The folders stay: their owners hold them open.
    listOf("tabs.json", "tabs.json.bak", "tabs.json.new").forEach { File(filesDir, it).delete() }
    listOf("tabstate", "thumbs").forEach { dir -> File(filesDir, dir).listFiles()?.forEach { it.deleteRecursively() } }
}
