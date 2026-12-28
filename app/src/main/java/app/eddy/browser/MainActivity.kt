package app.eddy.browser

import app.eddy.browser.util.str
import android.Manifest
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Rational
import android.webkit.MimeTypeMap
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import android.print.PrintAttributes
import android.print.PrintManager
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import app.eddy.browser.browser.BrowserRoot
import app.eddy.browser.data.models.DataType
import app.eddy.browser.privacy.ExitCleanup
import app.eddy.browser.privacy.ExitCleanupService
import app.eddy.browser.settings.AppIcon
import app.eddy.browser.browser.BrowserViewModel
import app.eddy.browser.browser.MediaService
import app.eddy.browser.browser.UiEffect
import app.eddy.browser.data.models.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_OPEN_DOWNLOADS = BrowserViewModel.MAIN_OPEN_DOWNLOADS
    }

    private val vm: BrowserViewModel by viewModels()

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var cameraUri: Uri? = null
    private var permissionWaiter: CompletableDeferred<Map<String, Boolean>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        var uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        // Camera apps often return no data at all and just fill the file we gave them.
        if (uris == null && result.resultCode == RESULT_OK) {
            cameraUri?.takeIf { uri -> uri.path?.let { File(cacheDir, "capture/" + File(it).name).length() > 0 } == true }?.let { uris = arrayOf(it) }
        }
        // The picker is another app: pass only content it shares, never one of Eddy's own files, except the capture we handed out.
        val capture = cameraUri
        uris = uris?.filter { it == capture || isForeignContent(it) }?.toTypedArray()?.takeIf { it.isNotEmpty() }
        cameraUri = null
        callback.onReceiveValue(uris)
    }

    private fun isForeignContent(uri: Uri): Boolean {
        if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) return false
        val authority = uri.authority ?: return false
        if (authority.startsWith(packageName)) return false
        return packageManager.resolveContentProvider(authority, 0)?.packageName != packageName
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionWaiter?.complete(result)
        permissionWaiter = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.tabs.onActivityCreated(this)
        setContent {
            val settings by vm.settingsState.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val incognito = vm.tabs.selected?.incognito == true
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            } || incognito
            DisposableEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                window.isNavigationBarContrastEnforced = false
                onDispose {}
            }
            LaunchedEffect(vm.fullscreen) { if (customView == null) applySystemBars() }
            BrowserRoot(vm)
        }
        lifecycleScope.launch {
            // A permission dialog/file picker can stop this Activity. Do not cancel the
            // in-flight effect after removing it from the channel.
            vm.effectFlow.collect { effect ->
                try {
                    lifecycle.withStarted { }
                    handleEffect(effect)
                } finally {
                    if (effect is UiEffect.RequestPermissions) effect.result.complete(emptyMap())
                }
            }
        }
        lifecycleScope.launch {
            // The service only matters once the task is swiped away, so it is started, not bound.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.settingsState.collect {
                    if (ExitCleanup.shouldRun(it)) ExitCleanupService.arm(this@MainActivity)
                    else ExitCleanup.clearPending(this@MainActivity)
                }
            }
        }
        if (savedInstanceState == null) vm.handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        vm.handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.tabs.selected?.webView?.onResume()
    }

    override fun onStop() {
        super.onStop()
        // Exit can run the cleanup before this point, and saving the tabs now would bring them back.
        val s = vm.settings
        vm.onStop(saveTabs = !(isFinishing && s.clearOnExit && DataType.HISTORY in s.clearOnExitTypes))
        // pauseTimers is process-wide: reopening on a home or dormant tab cannot resume it.
        // Pause only this view, and keep background playback running.
        if (!MediaService.isPlaying(this)) vm.tabs.selected?.webView?.onPause()
        if (!isChangingConfigurations) AppIcon.applyPending(this)
    }

    override fun onResume() {
        super.onResume()
        MediaService.stop(this)
    }

    // Started while still in the foreground: Android refuses a foreground-service start once the app is backgrounded.
    override fun onPause() {
        super.onPause()
        if (!isFinishing && MediaService.isPlaying(this)) { vm.updateMediaTitle(); MediaService.start(this) }
    }

    override fun onDestroy() {
        hideCustomView()
        vm.tabs.onActivityDestroyed()
        permissionWaiter?.complete(emptyMap())
        permissionWaiter = null
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        vm.tabs.onTrimMemory(level)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (customView != null) {
            runCatching {
                enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
            }
        }
    }

    private suspend fun handleEffect(effect: UiEffect) {
        when (effect) {
            is UiEffect.ChooseFile -> launchFileChooser(effect)
            is UiEffect.RequestPermissions -> {
                val waiter = CompletableDeferred<Map<String, Boolean>>()
                permissionWaiter = waiter
                permissionLauncher.launch(effect.permissions.toTypedArray())
                effect.result.complete(waiter.await())
            }
            is UiEffect.ShowCustomView -> showCustomView(effect.view, effect.callback)
            UiEffect.HideCustomView -> hideCustomView()
            UiEffect.Exit -> finishAndRemoveTask()
            is UiEffect.Launch -> try {
                startActivity(effect.intent)
                effect.onSuccess?.invoke()
            } catch (_: ActivityNotFoundException) {
                effect.onFailure?.invoke() ?: vm.snackbar(str(R.string.no_app_can_open_this))
            } catch (_: SecurityException) {
                effect.onFailure?.invoke() ?: vm.snackbar(str(R.string.could_not_open_this))
            }
            is UiEffect.Print -> try {
                getSystemService(PrintManager::class.java)
                    .print(effect.jobName, effect.adapter, PrintAttributes.Builder().build())
            } catch (_: Exception) {
                vm.snackbar(str(R.string.could_not_print_this_page))
            }
            is UiEffect.OpenFile -> try {
                startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndTypeAndNormalize(Uri.parse(effect.uri), effect.mime.ifBlank { "*/*" })
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
            } catch (_: Exception) {
                vm.snackbar(str(R.string.no_app_can_open_this_file_or_it_was_move))
            }
        }
    }

    private suspend fun launchFileChooser(effect: UiEffect.ChooseFile) {
        fileCallback?.onReceiveValue(null)
        fileCallback = effect.callback
        val params = effect.params
        val accepts = params.acceptTypes.joinToString(",")
        val wantsPhoto = accepts.isBlank() || "image" in accepts || "*/*" in accepts
        val wantsVideo = "video" in accepts
        var cameraAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        // A site that explicitly asks for camera capture justifies the permission prompt; a plain upload does not.
        if (!cameraAllowed && params.isCaptureEnabled && (wantsPhoto || wantsVideo)) {
            val waiter = CompletableDeferred<Map<String, Boolean>>()
            permissionWaiter = waiter
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            cameraAllowed = waiter.await()[Manifest.permission.CAMERA] == true
        }
        val extra = mutableListOf<Intent>()
        if (cameraAllowed && wantsPhoto && !wantsVideo) {
            val dir = File(cacheDir, "capture").apply { mkdirs() }
            // Photos already handed to a page are not needed once a day has passed; incognito captures included.
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
            val file = File(dir, "IMG_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            cameraUri = uri
            extra += Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (cameraAllowed && wantsVideo) extra += Intent(MediaStore.ACTION_VIDEO_CAPTURE)
        val intent = if (params.isCaptureEnabled && extra.isNotEmpty()) extra.first()
        else Intent.createChooser(documentPickerIntent(params), params.title ?: str(R.string.choose_file))
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, extra.toTypedArray())
        try {
            fileLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            fileCallback?.onReceiveValue(null)
            fileCallback = null
        }
    }

    /**
     * The document picker (the same intent Chrome uses). WebChromeClient's own createIntent() sends GET_CONTENT,
     * which on recent Android offers only the photo picker for "any file" inputs, so PDFs and archives cannot be chosen.
     */
    private fun documentPickerIntent(params: WebChromeClient.FileChooserParams): Intent {
        val types = params.acceptTypes.flatMap { it.split(',') }.map { it.trim().lowercase() }.mapNotNull { t ->
            when {
                t.isEmpty() -> null
                t.contains('/') -> t
                t.startsWith('.') -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.removePrefix("."))
                else -> null
            }
        }.distinct()
        return Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).apply {
            type = types.singleOrNull() ?: "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
        }
    }

    private fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) { callback.onCustomViewHidden(); return }
        val layout = VideoGestureLayout(this, window, vm::seekVideo)
        layout.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        customView = layout
        customViewCallback = callback
        // Turning the phone rotates the video even when the system's auto-rotate is off.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        (window.decorView as FrameLayout).addView(layout, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun hideCustomView() {
        val view = customView ?: return
        (window.decorView as FrameLayout).removeView(view)
        (view as ViewGroup).removeAllViews()
        // Brightness set by swiping only lasts for the video.
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Leaving a full-screen video keeps the bars hidden if Eddy itself is in full screen.
        applySystemBars()
        vm.onCustomViewClosed()
    }

    private fun applySystemBars() = WindowCompat.getInsetsController(window, window.decorView).run {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (vm.fullscreen) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
    }
}
