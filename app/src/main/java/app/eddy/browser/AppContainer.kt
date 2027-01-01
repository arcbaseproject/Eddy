package app.eddy.browser

import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewStartUpConfig
import app.eddy.browser.bookmarks.BookmarkManager
import app.eddy.browser.browser.FaviconCache
import app.eddy.browser.browser.WebViewFactory
import app.eddy.browser.data.database.EddyDatabase
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.preferences.SettingsStore
import app.eddy.browser.downloads.DownloadEngine
import app.eddy.browser.browser.MediaService
import app.eddy.browser.downloads.DownloadService
import app.eddy.browser.history.HistoryManager
import app.eddy.browser.network.SecureDns
import app.eddy.browser.passwords.PasswordManager
import app.eddy.browser.privacy.ContentBlocker
import app.eddy.browser.privacy.FilterUpdateService
import app.eddy.browser.privacy.SitePermissions
import app.eddy.browser.tabs.TabThumbnailManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

/** Manual dependency graph; everything heavy is lazy so cold start only pays for what the first frame needs. */
class AppContainer(private val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsStore = SettingsStore(app)

    /**
     * The first frame needs the theme, so exactly one small DataStore read is awaited at startup;
     * everything after that is observed asynchronously.
     */
    val settings: StateFlow<Settings> by lazy {
        val initial = runBlocking {
            settingsStore.migrateOnboardingFlag(isUpdatedInstall())
            settingsStore.settings.first()
        }
        // Before anyone can read the settings and start a request.
        SecureDns.use(initial.dnsServer)
        settingsStore.settings.stateIn(scope, SharingStarted.Eagerly, initial)
    }

    val database by lazy { EddyDatabase.create(app) }
    val history by lazy { HistoryManager(database.history(), scope) }
    val bookmarks by lazy { BookmarkManager(database, scope) }
    val sites by lazy { SitePermissions(database.sites(), scope) }
    val passwords by lazy { PasswordManager(database.logins(), scope) }
    val favicons by lazy { FaviconCache(app, scope) }
    val thumbnails by lazy { TabThumbnailManager(app, scope) }
    val blocker by lazy { ContentBlocker(app, scope) }
    val downloads by lazy { DownloadEngine(app, scope, database.downloads(), { settings.value }) { url, second ->
        // Downloads run off the main thread, but WebView only hands out profiles on it.
        val jar = if (second) runBlocking(Dispatchers.Main) { WebViewFactory.secondProfile()?.cookieManager } else android.webkit.CookieManager.getInstance()
        jar?.getCookie(url).orEmpty()
    } }

    /** True when the app was installed earlier and has since been updated (first install time and last update differ). */
    private fun isUpdatedInstall(): Boolean = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        info.lastUpdateTime - info.firstInstallTime > 60_000
    }.getOrDefault(false)

    fun start() {
        startWebViewEarly()
        DownloadService.createChannels(app)
        MediaService.createChannel(app)
        FilterUpdateService.schedule(app)
        scope.launch {
            val initial = settings.value
            blocker.reload(initial.filterLists)
            // Refresh stale lists in the background at most once every three days.
            if (System.currentTimeMillis() - initial.filterListsUpdatedAt > STALE_MS) {
                blocker.update(initial.filterLists)
                settingsStore.update { it.copy(filterListsUpdatedAt = System.currentTimeMillis()) }
            }
            history.prune()
        }
        scope.launch {
            downloads.events.collect { event ->
                val open = PendingIntent.getActivity(
                    app, 0, Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_DOWNLOADS),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                // Opening straight from the tray; the grant flag lets the chosen app read our MediaStore file.
                val openFile = if (event.success && event.contentUri.isNotEmpty()) {
                    PendingIntent.getActivity(
                        app, event.id.toInt(),
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndTypeAndNormalize(Uri.parse(event.contentUri), event.mimeType.ifBlank { "*/*" })
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                } else null
                val n = NotificationCompat.Builder(app, DownloadService.CHANNEL_DONE)
                    .setSmallIcon(if (event.success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                    .setContentTitle(event.fileName)
                    .setContentText(app.getString(if (event.success) R.string.download_complete else R.string.download_failed))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .apply { if (openFile != null) addAction(android.R.drawable.ic_menu_view, app.getString(R.string.open), openFile) }
                    .build()
                runCatching { app.getSystemService(NotificationManager::class.java).notify(event.id.toInt() + 10_000, n) }
            }
        }
    }

    /**
     * Loads the WebView implementation in the background instead of on the first navigation, and keeps a
     * renderer process ready. Without this the first page load pays for Chromium start-up on the UI thread.
     */
    @androidx.annotation.OptIn(markerClass = [WebViewCompat.ExperimentalAsyncStartUp::class, Profile.ExperimentalWarmUpRendererProcess::class])
    private fun startWebViewEarly() {
        if (!WebViewFeature.isStartupFeatureSupported(app, WebViewFeature.STARTUP_FEATURE_SET_UI_THREAD_STARTUP_MODE_V2)) return
        val executor = Executors.newSingleThreadExecutor()
        val config = WebViewStartUpConfig.Builder(executor).setShouldRunUiThreadStartUpTasks(false).build()
        runCatching {
            WebViewCompat.startUpWebView(app, config, WebViewCompat.WebViewStartUpCallback {
                // Profile calls must run on the main thread.
                Handler(Looper.getMainLooper()).post {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                        WebViewFeature.isFeatureSupported(WebViewFeature.WARM_UP_RENDERER_PROCESS)) {
                        runCatching { ProfileStore.getInstance().getOrCreateProfile(Profile.DEFAULT_PROFILE_NAME).warmUpRendererProcess() }
                    }
                }
                executor.shutdown()
            })
        }.onFailure { executor.shutdown() }
    }

    private companion object {
        const val STALE_MS = 3L * 24 * 60 * 60 * 1000
    }
}
