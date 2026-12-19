package app.eddy.browser.browser

import app.eddy.browser.R
import app.eddy.browser.BuildConfig
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import app.eddy.browser.util.str
import android.view.View
import android.view.ViewGroup
import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.eddy.browser.bookmarks.BookmarksScreen
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.models.ToolbarPosition
import app.eddy.browser.downloads.DownloadsScreen
import app.eddy.browser.downloads.PdfScreen
import app.eddy.browser.history.HistoryScreen
import app.eddy.browser.onboarding.OnboardingScreen
import app.eddy.browser.passwords.PasswordsScreen
import app.eddy.browser.home.HomeScreen
import app.eddy.browser.settings.SettingsScreen
import app.eddy.browser.tabs.TabSwitcher
import app.eddy.browser.ui.animation.effectSpring
import app.eddy.browser.ui.animation.rememberHaptics
import app.eddy.browser.ui.animation.spatialSpring
import app.eddy.browser.ui.components.ChoiceDialog
import app.eddy.browser.ui.components.LocalFavicons
import app.eddy.browser.ui.theme.Dimens
import app.eddy.browser.ui.theme.EddyTheme
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf

/** Root composable: theme, the browsing page, full-screen overlays, sheets and prompts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserRoot(vm: BrowserViewModel) {
    val settings by vm.settingsState.collectAsStateWithLifecycle()
    val selected = vm.tabs.selected
    val incognito = vm.incognitoShown

    // Incognito content stays out of screenshots and the recents thumbnail while an incognito tab is on screen,
    // unless the user allows screenshots in settings.
    val context = LocalContext.current
    val secure = incognito && !settings.incognitoScreenshots
    // Keyed on the screen too: the passwords screen clears the same flag when it closes, so re-apply it there.
    DisposableEffect(secure, vm.screen) {
        val window = (context as? Activity)?.window
        if (secure) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (secure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    EddyTheme(settings, incognito) {
        val scheme = MaterialTheme.colorScheme
        LaunchedEffect(scheme.background) { vm.setPageBackground(scheme.background.toArgb()) }
        var backProgress by remember { mutableFloatStateOf(0f) }

        PredictiveBackHandler(enabled = vm.canHandleBack) { events ->
            try {
                events.collect { backProgress = it.progress }
                vm.onBack()
            } catch (_: CancellationException) {
                // Gesture cancelled: fall through and reset the preview.
            } finally {
                backProgress = 0f
            }
        }

        CompositionLocalProvider(LocalFavicons provides vm.favicons) {
            Box(Modifier.fillMaxSize().background(scheme.background)) {
                // The page stays composed (so its WebView survives) but is hidden while an overlay covers it. On
                // Android 10 with three-button navigation the bar otherwise showed through the overlay's bottom edge.
                val covered = vm.screen != Screen.BROWSER || (!settings.onboardingCompleted && !vm.onboardingSuppressed)
                // alpha() only while hidden: an always-on alpha layer makes the compositor treat the WebView
                // as a layer on every frame.
                Box(if (covered) Modifier.fillMaxSize().alpha(0f) else Modifier.fillMaxSize()) { BrowserPage(vm, settings, selected) }

                val overlayModifier = Modifier.graphicsLayer {
                    val s = 1f - 0.08f * backProgress
                    scaleX = s
                    scaleY = s
                    alpha = 1f - 0.25f * backProgress
                }
                Overlay(vm.screen == Screen.TABS, overlayModifier) { TabSwitcher(vm, settings) }
                Overlay(vm.screen == Screen.BOOKMARKS, overlayModifier) { BookmarksScreen(vm) }
                Overlay(vm.screen == Screen.HISTORY, overlayModifier) { HistoryScreen(vm) }
                Overlay(vm.screen == Screen.DOWNLOADS, overlayModifier) { DownloadsScreen(vm) }
                Overlay(vm.screen == Screen.PASSWORDS, overlayModifier) { PasswordsScreen(vm) }
                Overlay(vm.screen == Screen.PDF, overlayModifier) { PdfScreen(vm) }
                Overlay(vm.screen == Screen.SOURCE, overlayModifier) { SourceScreen(vm) }
                Overlay(vm.screen == Screen.SETTINGS, overlayModifier) { SettingsScreen(vm, settings) }

                val snackbar = remember { SnackbarHostState() }
                LaunchedEffect(Unit) {
                    vm.snackbars.collect { m ->
                        snackbar.currentSnackbarData?.dismiss()
                        val r = snackbar.showSnackbar(m.text, m.actionLabel, duration = SnackbarDuration.Short)
                        if (r == SnackbarResult.ActionPerformed) m.action?.invoke()
                    }
                }
                val lift by animateFloatAsState(
                    when {
                        // Above the switcher's Done / New tab / menu row (16dp padding + 56dp button, less the snackbar's own 12dp margin and the host's 16dp, plus 8dp).
                        vm.screen == Screen.TABS -> 52f
                        vm.screen == Screen.BROWSER && settings.toolbarPosition == ToolbarPosition.BOTTOM && !vm.editing -> 38f
                        else -> 0f
                    },
                    spatialSpring(), label = "snackLift",
                )
                // Over the bottom bar, the message sits just above it (chromeGap + omniboxHeight, less the snackbar's own 12dp margin, plus 8dp).
                SnackbarHost(
                    snackbar,
                    Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 16.dp + lift.dp),
                ) { data ->
                    // Swiping either way dismisses; without this the message has to time out on its own.
                    val dismiss = key(data) {
                        rememberSwipeToDismissBoxState(confirmValueChange = { it == SwipeToDismissBoxValue.Settled || run { data.dismiss(); true } })
                    }
                    SwipeToDismissBox(dismiss, backgroundContent = {}) { Snackbar(data) }
                }

                AnimatedVisibility(
                    visible = !settings.onboardingCompleted && !vm.onboardingSuppressed,
                    enter = fadeIn(effectSpring()),
                    exit = fadeOut(effectSpring()) + scaleOut(spatialSpring(), targetScale = 1.06f),
                ) {
                    OnboardingScreen(vm, settings)
                }

                // One-time announcement, held back until the welcome tour is out of the way.
                if (settings.onboardingCompleted && !settings.discordAnnounced) {
                    val dismiss = { vm.launchSettings { it.copy(discordAnnounced = true) } }
                    AlertDialog(
                        onDismissRequest = dismiss,
                        title = { Text(str(R.string.discord_title)) },
                        text = { Text(str(R.string.discord_message)) },
                        confirmButton = {
                            TextButton(onClick = { dismiss(); vm.openInNewTab(DiscordInvite) }) { Text(str(R.string.discord_join)) }
                        },
                        dismissButton = { TextButton(onClick = dismiss) { Text(str(R.string.not_now)) } },
                    )
                }

                // Once per update, after the tour and the Discord announcement. Fresh installs are marked seen when the tour ends.
                if (settings.onboardingCompleted && settings.discordAnnounced && settings.changelogSeen < BuildConfig.VERSION_CODE) {
                    // Stays null offline or when GitHub has no changelog for this build; the next launch tries again.
                    val notes by produceState<String?>(null) { value = fetchChangelog() }
                    notes?.let { text ->
                        val dismiss = { vm.launchSettings { it.copy(changelogSeen = BuildConfig.VERSION_CODE) } }
                        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                        val scope = rememberCoroutineScope()
                        ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheet) {
                            Column(
                                Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = Dimens.gutterLarge).padding(bottom = 16.dp),
                            ) {
                                Text(str(R.string.changelog_title), style = MaterialTheme.typography.headlineSmall)
                                Text(
                                    str(R.string.version, BuildConfig.VERSION_NAME),
                                    Modifier.padding(top = 4.dp, bottom = 20.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                // The fastlane files are "* " bullet lists; draw real bullets instead of the asterisks.
                                text.lines().filter { it.isNotBlank() }.forEach { line ->
                                    val bullet = line.startsWith("* ") || line.startsWith("- ")
                                    Row(Modifier.padding(bottom = 12.dp)) {
                                        if (bullet) Box(Modifier.padding(top = 9.dp, end = 14.dp).size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                                        Text(if (bullet) line.drop(2) else line, style = MaterialTheme.typography.bodyLarge)
                                    }
                                }
                                // Slide the sheet away before marking it seen, which removes it.
                                Button(
                                    onClick = { scope.launch { sheet.hide() }.invokeOnCompletion { dismiss() } },
                                    Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = Dimens.touchTarget),
                                ) { Text(str(R.string.done)) }
                            }
                        }
                    }
                }

                PromptHost(vm)
                if (vm.menuVisible) MenuSheet(vm, selected, vm.isBookmarked.collectAsStateWithLifecycle().value, settings.hiddenMenuItems, settings.menuOrder, settings.menuHalfHeight) { vm.menuVisible = false }
                if (vm.siteInfoVisible && selected != null) SiteInfoSheet(vm, selected) { vm.siteInfoVisible = false }
                if (vm.translateVisible) {
                    val langs = remember { Translate.languages() }
                    ChoiceDialog(str(R.string.translate_to), langs, langs.first(), Translate::label, { vm.translateVisible = false }, vm::translate)
                }
                vm.linkTarget?.let { LinkSheet(vm, it) { vm.linkTarget = null } }
            }
        }
    }
}

internal const val DiscordInvite = "https://discord.gg/Q5NXwwwDph"

/**
 * The same per-versionCode notes F-Droid shows, read from the repo so they need no extra release step. Tries the
 * fastlane folder for the app's language first, then falls back to English when that translation is missing.
 */
private suspend fun fetchChangelog(): String? = withContext(Dispatchers.IO) {
    listOf(str(R.string.changelog_locale), "en-US").distinct().firstNotNullOfOrNull { locale ->
        runCatching {
            val url = "https://raw.githubusercontent.com/arcbaseproject/Eddy/main/fastlane/metadata/android/$locale/changelogs/${BuildConfig.VERSION_CODE}.txt"
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.inputStream.bufferedReader().use { it.readText() }.trim().ifEmpty { null }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}

@Composable
private fun Overlay(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(effectSpring()) + scaleIn(spatialSpring(), initialScale = 0.92f) + slideInVertically(spatialSpring()) { it / 12 },
        exit = fadeOut(effectSpring()) + scaleOut(spatialSpring(), targetScale = 0.94f),
    ) {
        Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun BrowserPage(vm: BrowserViewModel, settings: Settings, tab: BrowserTab?) {
    val atTop = settings.toolbarPosition == ToolbarPosition.TOP
    val suggestions by vm.suggestions.collectAsStateWithLifecycle()
    val browsing = vm.screen == Screen.BROWSER

    // The keyboard's final height, not its animated one: hiding the toolbar and making room for the keyboard then
    // happen in the same frame, so the page only ever shrinks. If the page grows while a field has focus, Google's AI
    // Overview box reads that as the keyboard closing and drops focus.
    val imeTarget = WindowInsets.imeAnimationTarget
    val imeVisible = imeTarget.getBottom(LocalDensity.current) > 0
    // Firefox-style tab swipe: dragging the bar slides the page and bar sideways and pulls the neighbouring tab in.
    val swipe = remember { Animatable(0f) }
    var pageWidth by remember { mutableIntStateOf(0) }
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val settle = spatialSpring<Float>()
    val slide = spatialSpring<Float>(bouncy = false)
    val tabSwipe = Modifier.pointerInput(Unit) {
        val tracker = VelocityTracker()
        detectHorizontalDragGestures(
            onDragStart = { tracker.resetTracking() },
            onDragCancel = { scope.launch { swipe.animateTo(0f, settle) } },
            onDragEnd = {
                val offset = swipe.value
                val velocity = tracker.calculateVelocity().x
                val step = if (offset < 0) 1 else -1
                val next = vm.adjacentTab(step)
                val commit = next != null && (abs(offset) > pageWidth / 3f || (abs(velocity) > 800f && sign(velocity) == sign(offset)))
                scope.launch {
                    if (commit && next != null) {
                        // Switch on release and re-base the offset so the new tab carries on from where its preview was.
                        // The settle is then just motion, so the next swipe can grab it straight away.
                        haptics.tick()
                        vm.selectTab(next)
                        swipe.snapTo(offset + step * pageWidth)
                        swipe.animateTo(0f, slide)
                    } else swipe.animateTo(0f, settle)
                }
            },
        ) { change, dx ->
            tracker.addPosition(change.uptimeMillis, change.position)
            scope.launch {
                // Rubber-band when there is no tab that way.
                val free = vm.adjacentTab(if (swipe.value + dx < 0) 1 else -1) != null
                swipe.snapTo(swipe.value + if (free) dx else dx / 4)
            }
        }
    }.pointerInput(atTop) {
        // Swiping the bar away from the screen edge opens the tab switcher.
        var dy = 0f
        detectVerticalDragGestures(
            onDragStart = { dy = 0f },
            onDragEnd = { if ((if (atTop) dy else -dy) > 48.dp.toPx()) { haptics.tick(); vm.openTabSwitcher() } },
        ) { _, d -> dy += d }
    }.graphicsLayer { translationX = swipe.value }
    val swipeDir by remember { derivedStateOf { sign(swipe.value).toInt() } }

    Box(Modifier.fillMaxSize().onSizeChanged { pageWidth = it.width }) {
        // While typing into a page the keyboard, not the toolbar, gets the space. The editor manages its own insets.
        Column(Modifier.fillMaxSize().then(if (vm.editing) Modifier else Modifier.windowInsetsPadding(imeTarget))) {
            if (atTop) Chrome(vm, tab, settings, atTop = true, hidden = imeVisible && !vm.editing, swipe = tabSwipe)
            Box(Modifier.weight(1f).fillMaxWidth().then(if (atTop) Modifier.navigationBarsPadding() else Modifier)) {
                // Sits in the page area so the screenshot lines up with the page it replaces.
                if (swipeDir != 0) vm.adjacentTab(-swipeDir)?.let {
                    TabPeek(vm, it, if (atTop) Modifier else Modifier.statusBarsPadding()) { swipe.value - swipeDir * pageWidth }
                }
                if (tab != null) Box(Modifier.fillMaxSize().graphicsLayer { translationX = swipe.value }.background(MaterialTheme.colorScheme.background)) {
                    if (!tab.isHome) WebContent(tab, visible = browsing, modifier = if (atTop) Modifier else Modifier.statusBarsPadding())
                    // A link from the start page keeps the start page up until the page draws, like Chrome, so no blank
                    // frame shows between them. Same slot as before the load, so the start page does not re-animate.
                    if (tab.isHome || (!tab.painted && tab.leftHome)) {
                        HomeScreen(vm, settings, tab.incognito, contentPaddingFor(atTop))
                    } else if (!tab.painted) {
                        // Covers the new WebView's empty white until the page draws; the toolbar shows the progress.
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    }
                    PullIndicator(tab)
                    tab.error?.let { err ->
                        ErrorPage(
                            err, onRetry = vm::retry, onBack = vm::cancelSslError.takeIf { err.kind == ErrorKind.SSL } ?: vm::goBack,
                            onProceedUnsafe = vm::proceedDespiteSslError,
                            onContinueInsecure = vm::continueWithoutHttps,
                            modifier = if (atTop) Modifier else Modifier.statusBarsPadding(),
                        )
                    }
                }
                FindLayer(vm, atTop, Modifier.align(if (atTop) Alignment.TopCenter else Alignment.BottomCenter))
                AutofillLayer(vm, tab, imeVisible, Modifier.align(Alignment.BottomCenter))
                SaveLoginLayer(vm, tab, atTop, Modifier.align(if (atTop) Alignment.TopCenter else Alignment.BottomCenter))
            }
            if (!atTop) Chrome(vm, tab, settings, atTop = false, hidden = imeVisible && !vm.editing, swipe = tabSwipe)
        }

        AnimatedVisibility(vm.editing, enter = fadeIn(effectSpring()), exit = fadeOut(effectSpring())) {
            Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = str(R.string.close_address_bar), role = androidx.compose.ui.semantics.Role.Button, onClick = vm::stopEditing)
                    .semantics { contentDescription = str(R.string.close_address_bar) },
            )
        }
        AnimatedVisibility(
            visible = vm.editing,
            modifier = Modifier.align(if (atTop) Alignment.TopCenter else Alignment.BottomCenter)
                .then(if (atTop) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            enter = fadeIn(effectSpring()) + scaleIn(spatialSpring(), initialScale = 0.9f, transformOrigin = TransformOrigin(0.5f, if (atTop) 0f else 1f)) +
                slideInVertically(spatialSpring()) { if (atTop) -it / 4 else it / 4 },
            exit = fadeOut(effectSpring()) + scaleOut(spatialSpring(), targetScale = 0.94f, transformOrigin = TransformOrigin(0.5f, if (atTop) 0f else 1f)),
        ) {
            OmniboxEditor(
                initialText = vm.omniboxText,
                suggestions = suggestions,
                incognito = tab?.incognito == true,
                atTop = atTop,
                engineName = settings.searchEngine.name,
                onTextChange = vm::onOmniboxText,
                onSubmit = vm::submit,
                onPick = { vm.submit(it.text) },
                onFill = { vm.onOmniboxText(it.text) },
                dictate = vm.dictateOnOpen,
                onDictateStarted = vm::dictateStarted,
            )
        }
    }
}

@Composable
private fun contentPaddingFor(atTop: Boolean): PaddingValues =
    if (atTop) PaddingValues() else WindowInsets.statusBars.asPaddingValues()

/** Address pill plus toolbar. While scrolling down only a slim pill remains, so the page gets the room. */
@Composable
private fun Chrome(vm: BrowserViewModel, tab: BrowserTab?, settings: Settings, atTop: Boolean, hidden: Boolean, swipe: Modifier) {
    val home = tab?.isHome != false
    val expanded = vm.chromeVisible || home
    // Full screen leaves only the page; scrolling up brings the whole toolbar back.
    if (hidden || vm.fullscreen && !expanded) return
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .then(if (atTop) Modifier.statusBarsPadding() else Modifier.navigationBarsPadding())
            .padding(horizontal = 10.dp, vertical = Dimens.chromeGap),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Dimens.chromeGap),
    ) {
        BrowserBar(
            settings = settings,
            tab = tab,
            tabCount = vm.tabs.tabs.count { it.incognito == (tab?.incognito == true) },
            compact = !expanded,
            onBack = vm::goBack,
            onEdit = vm::startEditing,
            onExpand = vm::showChrome,
            onSiteInfo = { vm.siteInfoVisible = true },
            onStop = vm::reloadOrStop,
            onNewTab = { vm.newTab(incognito = tab?.incognito == true) },
            onTabs = vm::openTabSwitcher,
            onMenu = { vm.menuVisible = true },
            modifier = swipe,
        )
    }
}

@Composable
private fun WebContent(tab: BrowserTab, visible: Boolean, modifier: Modifier = Modifier) {
    val web = tab.webView
    if (web == null) {
        Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        return
    }
    val activity = LocalContext.current
    androidx.compose.runtime.key(tab.id, web) {
        AndroidView(
            factory = {
                (web.parent as? ViewGroup)?.removeView(web)
                web.attachTo(activity)
                // AndroidView defaults to WRAP_CONTENT, which puts WebView in wrap-content mode where 100vh/dvh resolve to 0.
                web.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                web
            },
            update = { it.visibility = if (visible) View.VISIBLE else View.INVISIBLE },
            modifier = modifier.fillMaxSize(),
        )
    }
}

/** Like Firefox: the spinner follows the finger, then parks and spins until the reload finishes. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.PullIndicator(tab: BrowserTab) {
    LaunchedEffect(tab.isLoading) { if (!tab.isLoading) tab.refreshing = false }
    val pull = tab.pullDistance
    val threshold = with(LocalDensity.current) { 72.dp.toPx() }
    val target = when {
        pull > 0 -> pull.coerceAtMost((threshold * 1.4f).toInt()).toFloat()
        tab.refreshing -> threshold
        else -> 0f
    }
    // The drag tracks the finger exactly; only the settle and the snap back animate.
    val y by animateFloatAsState(target, if (pull > 0) snap() else spatialSpring(), label = "pull")
    if (y < 1f) return
    val progress = (y / threshold).coerceIn(0f, 1f)
    Surface(
        Modifier.align(Alignment.TopCenter).statusBarsPadding()
            .offset { IntOffset(0, y.toInt() - 48.dp.roundToPx()) }
            .size(40.dp).alpha(progress),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 4.dp,
    ) {
        val spinner = Modifier.padding(9.dp).semantics { contentDescription = if (tab.refreshing) str(R.string.refreshing) else str(R.string.pull_to_refresh) }
        if (tab.refreshing && pull == 0) {
            CircularProgressIndicator(spinner, strokeWidth = 2.5.dp)
        } else {
            CircularProgressIndicator({ progress * 0.8f }, spinner.rotate(progress * 180f), strokeWidth = 2.5.dp)
        }
    }
}

@Composable
private fun FindLayer(vm: BrowserViewModel, atTop: Boolean, modifier: Modifier) {
    val state = vm.find
    AnimatedVisibility(
        visible = state != null,
        modifier = modifier.padding(10.dp),
        enter = slideInVertically(spatialSpring()) { if (atTop) -it else it } + fadeIn(effectSpring()),
        exit = slideOutVertically(spatialSpring()) { if (atTop) -it else it } + fadeOut(effectSpring()),
    ) {
        if (state != null) FindBar(state, vm::findQuery, vm::findNext, vm::closeFind)
    }
}

/** The neighbouring tab's last screenshot, shown sliding in beside the page during a tab swipe. */
@Composable
private fun TabPeek(vm: BrowserViewModel, tab: BrowserTab, modifier: Modifier, offset: () -> Float) {
    val thumb by produceState(vm.thumbnails.peek(tab.id), tab.id) { value = vm.thumbnails.load(tab.id) }
    Box(Modifier.fillMaxSize().graphicsLayer { translationX = offset() }.background(MaterialTheme.colorScheme.background).then(modifier)) {
        // FillWidth, not Crop: the screenshot shows at page scale instead of being blown up to fill the box.
        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillWidth, alignment = Alignment.TopCenter) }
    }
}
