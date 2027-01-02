package app.eddy.browser

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.eddy.browser.browser.BrowserViewModel
import app.eddy.browser.browser.Screen
import app.eddy.browser.data.database.DownloadStatus
import app.eddy.browser.data.models.CloseTabBehavior
import app.eddy.browser.downloads.DownloadEngine
import app.eddy.browser.downloads.DownloadRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs against real WebViews, Room, and activity lifecycle on a disposable emulator. */
class BrowserAuditTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var vm: BrowserViewModel

    @Before fun start() {
        val app = instrumentation.targetContext.applicationContext as EddyApp
        runBlocking { app.container.settingsStore.update { it.copy(restoreTabs = false, onboardingCompleted = true, httpsOnly = false) } }
        scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, MainActivity::class.java))
        scenario.onActivity { vm = ViewModelProvider(it)[BrowserViewModel::class.java] }
        await { vm.tabs.selected != null }
        main { vm.onboardingSuppressedForTest(); vm.tabs.closeAll(true); vm.tabs.closeAll(false) }
    }

    @After fun finish() { scenario.close() }

    private fun BrowserViewModel.onboardingSuppressedForTest() {
        launchSettings { it.copy(onboardingCompleted = true, httpsOnly = false) }
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < until) {
            var ready = false
            main { ready = condition() }
            if (ready) return
            Thread.sleep(50)
        }
        var detail = ""
        main { detail = vm.tabs.selected?.let { "url=${it.url}, title=${it.title}, loading=${it.isLoading}, back=${it.canGoBack}, error=${it.error?.detail}" }.orEmpty() }
        fail("Condition did not become true within 15 seconds: $detail")
    }

    @Test fun privateCameraBlockDoesNotPrompt() {
        main {
            val host = "https://private-permission.example"
            vm.sites.set(host, app.eddy.browser.privacy.SiteFeature.CAMERA, app.eddy.browser.data.database.SiteSettings.BLOCK, true)
            var denied = false
            val coordinator = app.eddy.browser.browser.WebPermissionCoordinator(
                instrumentation.targetContext,
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate),
                vm.sites,
                { fail("Blocked private permission must not prompt") },
                { fail("Blocked private permission must not request runtime access"); emptyMap() },
            )
            coordinator.onWebRequest(object : android.webkit.PermissionRequest() {
                override fun getOrigin() = Uri.parse(host)
                override fun getResources() = arrayOf(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                override fun grant(resources: Array<String>) { fail("Blocked camera was granted") }
                override fun deny() { denied = true }
            }, true)
            assertTrue(denied)
            vm.sites.clearPrivate()
        }
    }

    @Test fun lastIncognitoTabStaysPrivateWhenAlwaysIncognitoIsOn() {
        val store = (instrumentation.targetContext.applicationContext as EddyApp).container.settingsStore
        val original = vm.settingsState.value.alwaysIncognito
        try {
            runBlocking { store.update { it.copy(alwaysIncognito = true) } }
            await { vm.settingsState.value.alwaysIncognito }
            main {
                val regular = vm.tabs.selected!!
                val privateTab = vm.tabs.newTab(incognito = true, opener = regular)
                vm.closeTab(privateTab)
                assertTrue(vm.tabs.selected?.incognito == true)
                assertNotEquals(privateTab.id, vm.tabs.selectedId)
            }
        } finally {
            runBlocking { store.update { it.copy(alwaysIncognito = original) } }
        }
    }

    @Test fun adjacentCloseSkipsPrivateTabs() {
        val store = (instrumentation.targetContext.applicationContext as EddyApp).container.settingsStore
        val original = vm.settingsState.value.closeTabBehavior
        try {
            runBlocking { store.update { it.copy(closeTabBehavior = CloseTabBehavior.ADJACENT) } }
            await { vm.settingsState.value.closeTabBehavior == CloseTabBehavior.ADJACENT }
            main {
                val first = vm.tabs.selected!!
                vm.tabs.newTab(incognito = true, select = false)
                val next = vm.tabs.newTab(select = false)
                vm.tabs.newTab(select = false)
                vm.closeTab(first)
                assertEquals(next.id, vm.tabs.selectedId)
            }
        } finally {
            runBlocking { store.update { it.copy(closeTabBehavior = original) } }
        }
    }

    @Test fun clearSiteDataRemovesCookiesOutsideCurrentPath() {
        org.junit.Assume.assumeTrue(androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DELETE_BROWSING_DATA))
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" }
            val cookies = android.webkit.CookieManager.getInstance()
            val set = CountDownLatch(1)
            main { cookies.setCookie(server.origin + "/account", "hidden=yes; Path=/account") { set.countDown() } }
            assertTrue(set.await(5, TimeUnit.SECONDS))
            main {
                assertTrue(cookies.getCookie(server.origin + "/account").orEmpty().contains("hidden=yes"))
                vm.clearSiteData(vm.tabs.selected!!)
            }
            await { !cookies.getCookie(server.origin + "/account").orEmpty().contains("hidden=yes") }
        }
    }

    @Test fun firstLoadFromStartPageKnowsItsPageHost() {
        HttpFixture().use { server ->
            main {
                vm.newTab()
                assertEquals("", vm.tabs.selected!!.pageHost)
                // Requests can start before onPageStarted; third-party blocking needs the host from the load itself.
                vm.navigate(server.origin + "/a")
                assertEquals("127.0.0.1", vm.tabs.selected!!.pageHost)
            }
            await { vm.tabs.selected!!.title == "A" }
        }
    }

    @Test fun backgroundTabsRespectLiveBudget() {
        main { repeat(8) { vm.tabs.newTab("about:blank", select = false) } }
        main { assertTrue("Background tabs bypass the four-WebView budget", vm.tabs.tabs.count { it.webView != null } <= 4) }
    }

    @Test fun closingDuringRestoreDoesNotRecreateWebView() {
        lateinit var tab: app.eddy.browser.browser.BrowserTab
        main {
            tab = vm.tabs.newTab()
            tab.url = "about:blank"
            tab.hasPersistedState = true
            vm.tabs.select(tab) // Starts a disk read and suspends before building.
            vm.tabs.close(tab, remember = false)
        }
        instrumentation.waitForIdleSync()
        Thread.sleep(300)
        main { assertNull("Closed tab owns an orphan WebView", tab.webView) }
    }

    @Test fun navigationDuringRestoreKeepsNewView() {
        lateinit var tab: app.eddy.browser.browser.BrowserTab
        lateinit var expected: android.webkit.WebView
        main {
            tab = vm.tabs.newTab()
            tab.url = "about:blank"
            tab.hasPersistedState = true
            vm.tabs.select(tab)
            vm.tabs.load(tab, "data:text/html,new")
            expected = tab.webView!!
        }
        Thread.sleep(300)
        main { assertSame("Restore replaced the new navigation's WebView", expected, tab.webView) }
    }

    @Test fun staleOpenerDoesNotConsumeSystemBack() {
        main {
            val parent = vm.tabs.selected!!
            val child = vm.tabs.newTab(opener = parent)
            vm.tabs.close(parent, remember = false)
            assertSame(child, vm.tabs.selected)
            assertFalse("Back handler enabled even though onBack cannot handle it", vm.canHandleBack)
        }
    }

    @Test fun backgroundExternalFallbackDoesNotNavigateSelectedTab() {
        lateinit var selected: app.eddy.browser.browser.BrowserTab
        main {
            selected = vm.tabs.selected!!
            val background = vm.tabs.newTab("about:blank", select = false)
            vm.handleExternalIntent(background, Intent(Intent.ACTION_VIEW, Uri.parse("missing://test")), false, "https://example.com/")
            assertEquals("Background frame replaced foreground page", "", selected.url)
        }
    }

    @Test fun privateDataDownloadRetainsPrivateFlag() = runBlocking {
        val id = vm.downloads.enqueue(DownloadRequest("data:text/plain,private", "", "", "attachment; filename=private.txt", "text/plain", 7, true))
        val app = instrumentation.targetContext.applicationContext as EddyApp
        try {
            assertTrue("Private data download is stored as a normal download", app.container.database.downloads().get(id)!!.incognito)
        } finally { vm.downloads.delete(id, true) }
    }

    @Test fun recreationKeepsSelectedTabAndView() {
        lateinit var before: android.webkit.WebView
        var id = ""
        main {
            vm.navigate("data:text/html,<title>Recreation</title>ok")
            before = vm.tabs.selected!!.webView!!
            id = vm.tabs.selectedId!!
        }
        await { !vm.tabs.selected!!.isLoading }
        scenario.recreate()
        scenario.onActivity {
            val after = ViewModelProvider(it)[BrowserViewModel::class.java]
            assertEquals(id, after.tabs.selectedId)
            assertSame(before, after.tabs.selected!!.webView)
        }
    }

    @Test fun javascriptDialogsWork() {
        main { vm.navigate("data:text/html,<title>Dialogs</title><button onclick=\"alert('audit');document.title='accepted'\">alert</button>") }
        await { vm.tabs.selected!!.title == "Dialogs" }
        main { vm.tabs.selected!!.webView!!.evaluateJavascript("document.querySelector('button').click()", null) }
        Thread.sleep(300)
        await { android.view.inspector.WindowInspector.getGlobalWindowViews().any { it.findViewById<android.view.View>(android.R.id.button1) != null } }
        main { android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOf { it.findViewById<android.view.View>(android.R.id.button1) }.performClick() }
        await { vm.tabs.selected!!.title == "accepted" }
    }
    private fun javascript(script: String): String {
        val done = CountDownLatch(1)
        var result = ""
        main { vm.tabs.selected!!.webView!!.evaluateJavascript(script) { result = it; done.countDown() } }
        assertTrue("JavaScript callback timed out", done.await(10, TimeUnit.SECONDS))
        return result
    }

    @Test fun secondAccountTabsKeepTheirOwnSignIn() {
        org.junit.Assume.assumeTrue("This WebView lacks profiles", vm.incognitoIsolated)
        val container = (instrumentation.targetContext.applicationContext as EddyApp).container
        HttpFixture().use { server ->
            val page = server.origin + "/a"
            fun loaded() = await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            main { vm.navigate(page) }
            loaded()
            javascript("document.cookie='who=first;path=/'")
            main { vm.newTab(incognito = false, second = true); vm.navigate(page) }
            loaded()
            assertEquals("\"\"", javascript("document.cookie"))
            javascript("document.cookie='who=second;path=/';localStorage.setItem('who','second')")

            // Links keep the account, incognito does not, and closing and reopening returns to it.
            main { vm.openInNewTab(page) }
            loaded()
            assertEquals("\"who=second\"", javascript("document.cookie"))
            main {
                val tab = vm.tabs.selected!!
                assertFalse(vm.tabs.newTab(incognito = true, select = false, opener = tab).second)
                vm.closeTab(tab)
                assertTrue(vm.tabs.restoreClosed()!!.second)
            }

            // The tab list on disk has to remember the account, or a restart would load the page with the wrong one.
            main { vm.tabs.persistNow() }
            val index = File(instrumentation.targetContext.filesDir, "tabs.json")
            await { runCatching { "\"second\":true" in index.readText() }.getOrDefault(false) }

            // A download that lost its in-memory cookie reads the jar it was started from.
            // Other tests sign in to the PDF page with the first account.
            val cleared = CountDownLatch(1)
            main { android.webkit.CookieManager.getInstance().removeAllCookies { cleared.countDown() } }
            assertTrue(cleared.await(5, TimeUnit.SECONDS))
            val target = File(instrumentation.targetContext.cacheDir, "second.pdf")
            javascript("document.cookie='pdfAuth=yes;path=/'")
            fun request(second: Boolean) = DownloadRequest(server.origin + "/report.pdf", "", "", "", "application/pdf", -1, second = second)
            runBlocking {
                container.downloads.fetch(request(second = true), target)
                assertTrue(target.length() > 0)
                assertTrue(runCatching { container.downloads.fetch(request(second = false), target) }.isFailure)
            }

            main { vm.clearBrowsingData(setOf(app.eddy.browser.data.models.DataType.COOKIES), null) }
            await { app.eddy.browser.browser.WebViewFactory.secondProfile()!!.cookieManager.getCookie(page).isNullOrEmpty() }
        }
    }

    @Test fun historySurvivesEvictionAndRestore() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            main { vm.navigate(server.origin + "/b") }
            await { vm.tabs.selected!!.title == "B" && vm.tabs.selected!!.canGoBack }
            lateinit var original: app.eddy.browser.browser.BrowserTab
            main {
                original = vm.tabs.selected!!
                vm.tabs.newTab()
                vm.tabs.evictInactive(1)
                assertNull(original.webView)
                vm.tabs.select(original)
            }
            await { original.webView != null && original.canGoBack }
            main { vm.goBack() }
            await { original.title == "A" && !original.isLoading }
            main { vm.goForward() }
            await { original.title == "B" && !original.isLoading }
        }
    }

    @Test fun redirectsAndPostKeepMethod() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/redirect") }
            await { vm.tabs.selected!!.title == "B" && !vm.tabs.selected!!.isLoading }
            main { vm.navigate(server.origin + "/form") }
            await { vm.tabs.selected!!.title == "Form" && !vm.tabs.selected!!.isLoading }
            javascript("document.forms[0].submit()")
            await { vm.tabs.selected!!.title == "POST" && !vm.tabs.selected!!.isLoading }
        }
    }

    @Test fun rendererCrashCanReload() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            main { vm.tabs.selected!!.webView!!.loadUrl("chrome://crash") }
            await { vm.tabs.selected!!.error != null && vm.tabs.selected!!.webView == null }
            main { vm.retry() }
            await { vm.tabs.selected!!.webView != null && vm.tabs.selected!!.error == null && !vm.tabs.selected!!.isLoading }
            assertEquals("\"A\"", javascript("document.title"))
        }
    }

    @Test fun stoppedPermissionEffectStillCompletes() {
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        val result = kotlinx.coroutines.CompletableDeferred<Map<String, Boolean>>()
        main { vm.effects.trySend(app.eddy.browser.browser.UiEffect.RequestPermissions(listOf(android.Manifest.permission.CAMERA), result)) }
        Thread.sleep(400)
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(400)
        shell("am start -n ${instrumentation.targetContext.packageName}/app.eddy.browser.MainActivity")
        Thread.sleep(400)
        shell("input keyevent KEYCODE_BACK")
        await { result.isCompleted }
    }

    @Test fun canceledWebPermissionRemovesPrompt() {
        val request = object : android.webkit.PermissionRequest() {
            var granted = false
            override fun getOrigin() = Uri.parse("https://audit-permission.example")
            override fun getResources() = arrayOf(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)
            override fun grant(resources: Array<out String>) { granted = true }
            override fun deny() {}
        }
        main {
            vm.requestWebPermission(vm.tabs.selected!!, request)
            assertTrue(vm.prompts.any { it is app.eddy.browser.browser.Prompt.Permission })
            vm.cancelWebPermission(request)
        }
        await { vm.prompts.none { it is app.eddy.browser.browser.Prompt.Permission } }
        assertFalse(request.granted)
    }

    @Test fun isolatedPrivateCookiesAndStorage() {
        org.junit.Assume.assumeTrue("This WebView lacks profiles", vm.incognitoIsolated)
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            javascript("document.cookie='normal=yes;path=/';localStorage.setItem('normal','yes')")
            main { vm.openInNewTab(server.origin + "/a", incognito = true) }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            assertEquals("\"|null\"", javascript("document.cookie+'|'+localStorage.getItem('normal')"))
            javascript("document.cookie='private=yes;path=/';localStorage.setItem('private','yes')")
            main { vm.tabs.closeAll(true); vm.openInNewTab(server.origin + "/a", incognito = true) }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            assertEquals("\"|null\"", javascript("document.cookie+'|'+localStorage.getItem('private')"))
        }
    }

    @Test fun failedBlobPublishDoesNotReturnSuccess() = runBlocking {
        val context = object : android.content.ContextWrapper(instrumentation.targetContext) {
            override fun getContentResolver(): android.content.ContentResolver = throw java.io.IOException("publish refused")
        }
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        val engine = app.eddy.browser.downloads.DownloadEngine(context, this, dao, { vm.settingsState.value })
        val source = File(context.cacheDir, "failed-blob.txt").apply { writeText("test") }
        try {
            val result = runCatching { engine.importFile(source, "failed-blob.txt", "text/plain") }
            assertEquals("publish refused", result.exceptionOrNull()?.message)
            val row = dao.all().first().first { it.fileName == "failed-blob.txt" }
            assertEquals(app.eddy.browser.data.database.DownloadStatus.FAILED, row.status)
            engine.delete(row.id, false)
        } finally { source.delete() }
    }

    @Test fun failedDataDownloadPropagatesPublishError() = runBlocking {
        val context = object : android.content.ContextWrapper(instrumentation.targetContext) {
            override fun getContentResolver(): android.content.ContentResolver = throw java.io.IOException("publish refused")
        }
        val dao = (context.applicationContext as EddyApp).container.database.downloads()
        val engine = DownloadEngine(context, this, dao, { vm.settingsState.value })
        val name = "failed-data-${System.nanoTime()}.txt"
        val result = runCatching {
            engine.enqueue(DownloadRequest("data:text/plain,test", "", "", "attachment; filename=$name", "text/plain", 4))
        }
        val row = dao.all().first().single { it.fileName == name }
        try {
            assertEquals("publish refused", result.exceptionOrNull()?.message)
            assertEquals(DownloadStatus.FAILED, row.status)
        } finally {
            engine.delete(row.id, false)
        }
    }

    @Test fun endedPrivateSessionCannotEnqueueDownload() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        val before = dao.incognitoIds()
        val result = runCatching {
            vm.downloads.enqueue(DownloadRequest("data:text/plain,test", "", "", "", "text/plain", 4, incognito = true)) { false }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(before, dao.incognitoIds())
    }

    @Test fun settingsExportImportRoundTripsAndRejectsBadValues() = runBlocking {
        val store = (instrumentation.targetContext.applicationContext as EddyApp).container.settingsStore
        val original = store.settings.first()
        try {
            val shortcut = app.eddy.browser.data.models.Shortcut("s1", "Example", "https://example.com", 0, 0, "auto")
            store.update { it.copy(amoled = true, homeColumns = 4, shortcuts = listOf(shortcut)) }
            val file = store.exportJson()
            assertFalse("Install state leaked into the export", file.contains("onboarding_done"))
            store.update { it.copy(amoled = false, homeColumns = 0, shortcuts = emptyList()) }
            assertTrue(store.importJson(file))
            store.settings.first().let {
                assertTrue(it.amoled)
                assertEquals(4, it.homeColumns)
                assertEquals(listOf(shortcut), it.shortcuts)
            }

            val onboarded = store.settings.first().onboardingCompleted
            val hostile = """{"eddySettingsFormat":1,"amoled":"yes","home_columns":99,"text_zoom":5,"theme":"NEON","onboarding_done":${!onboarded},"shortcuts":"not json"}"""
            assertTrue(store.importJson(hostile))
            store.settings.first().let {
                assertTrue("Wrong type replaced a boolean", it.amoled)
                assertEquals(6, it.homeColumns)
                assertEquals(75, it.textZoom)
                assertEquals(app.eddy.browser.data.models.ThemeMode.SYSTEM, it.themeMode)
                assertEquals(onboarded, it.onboardingCompleted)
                assertTrue(it.shortcuts.isEmpty())
            }
            assertFalse(store.importJson("not json"))
            assertFalse("A file without the format marker was accepted", store.importJson("""{"amoled":false}"""))
        } finally {
            store.update { original }
        }
    }

    @Test fun privateBlobDownloadRetainsPrivateFlag() = runBlocking {
        val source = File(instrumentation.targetContext.cacheDir, "audit-blob.txt").apply { writeText("private") }
        val id = vm.downloads.importFile(source, "audit-blob.txt", "text/plain", incognito = true)
        val app = instrumentation.targetContext.applicationContext as EddyApp
        try { assertTrue(app.container.database.downloads().get(id)!!.incognito) }
        finally { vm.downloads.delete(id, true) }
    }

    @Test fun acceptedBadCertificateNeverShowsSecure() {
        HttpFixture(tls = true).use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.error?.kind == app.eddy.browser.browser.ErrorKind.SSL }
            main { vm.proceedDespiteSslError() }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            main { assertEquals(app.eddy.browser.browser.Security.ERROR, vm.tabs.selected!!.security) }
        }
    }

    @Test fun homeDuringRestoreStaysHome() {
        lateinit var tab: app.eddy.browser.browser.BrowserTab
        main {
            tab = vm.tabs.newTab()
            tab.url = "about:blank"
            tab.hasPersistedState = true
            vm.tabs.select(tab)
            vm.tabs.showHome(tab)
        }
        Thread.sleep(300)
        main { assertTrue(tab.isHome); assertNull(tab.webView) }
    }

    @Test fun popupKeepsOpenerAndCanClose() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a"); vm.setSiteSetting(vm.tabs.selected!!, app.eddy.browser.privacy.SiteFeature.POPUPS, app.eddy.browser.data.database.SiteSettings.ALLOW) }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            var parent = ""
            main { parent = vm.tabs.selectedId!! }
            javascript("window.open('/b')")
            await { vm.tabs.selected!!.title == "B" && !vm.tabs.selected!!.isLoading }
            main { assertEquals(parent, vm.tabs.selected!!.openerId) }
            javascript("window.close()")
            await { vm.tabs.selectedId == parent }
        }
    }

    @Test fun backFromPopupReturnsToOpener() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a"); vm.setSiteSetting(vm.tabs.selected!!, app.eddy.browser.privacy.SiteFeature.POPUPS, app.eddy.browser.data.database.SiteSettings.ALLOW) }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            var parent = ""
            main { parent = vm.tabs.selectedId!! }
            javascript("window.open('/b')")
            await { vm.tabs.selected!!.title == "B" && !vm.tabs.selected!!.isLoading }
            main { assertTrue(vm.onBack()) }
            await { vm.tabs.selectedId == parent }
            main { assertEquals("Popup tab was sent to the start page instead of closed", 1, vm.tabs.tabs.size) }
        }
    }

    @Test fun popupOpensInBackgroundWhenSwitchingIsOff() {
        HttpFixture().use { server ->
            main { vm.launchSettings { it.copy(switchToNewTabs = false) } }
            await { !vm.settings.switchToNewTabs }
            try {
                main { vm.navigate(server.origin + "/a"); vm.setSiteSetting(vm.tabs.selected!!, app.eddy.browser.privacy.SiteFeature.POPUPS, app.eddy.browser.data.database.SiteSettings.ALLOW) }
                await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
                var parent = ""
                main { parent = vm.tabs.selectedId!! }
                javascript("window.open('/b')")
                await { vm.tabs.tabs.any { it.openerId == parent && it.title == "B" } }
                main { assertEquals("Popup took focus with switching off", parent, vm.tabs.selectedId) }
            } finally {
                main { vm.launchSettings { it.copy(switchToNewTabs = true) } }
                await { vm.settings.switchToNewTabs }
            }
        }
    }

    @Test fun moveReordersTabs() {
        main {
            val a = vm.tabs.selected!!
            val b = vm.tabs.newTab("about:blank", select = false)
            val c = vm.tabs.newTab("about:blank", select = false)
            vm.tabs.move(a, c)
            assertEquals(listOf(b, c, a), vm.tabs.tabs.toList())
            vm.tabs.move(a, b)
            assertEquals(listOf(a, b, c), vm.tabs.tabs.toList())
        }
    }

    @Test fun signedInPdfOpensInReaderAndBackReturnsToPage() = HttpFixture().use { server ->
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        main {
            android.webkit.CookieManager.getInstance().setCookie(server.origin, "pdfAuth=yes")
            vm.navigate(server.origin + "/a")
        }
        await { vm.tabs.selected?.title == "A" }
        val before = runBlocking { dao.all().first().size }
        main { vm.tabs.selected!!.webView!!.evaluateJavascript("location.href='/report.pdf'", null) }
        await { vm.openPdf?.file != null }
        val file = vm.openPdf!!.file!!
        main { assertEquals(Screen.PDF, vm.screen) }
        assertEquals("report.pdf", file.name)
        assertEquals("%PDF", file.readText(Charsets.ISO_8859_1).take(4))
        assertEquals(before, runBlocking { dao.all().first().size })

        main { vm.savePdf() }
        val saved = runBlocking {
            kotlinx.coroutines.withTimeout(15000) { dao.all().first { rows -> rows.size > before && rows.any { it.fileName == "report.pdf" && it.status == DownloadStatus.COMPLETED } } }
        }.first { it.fileName == "report.pdf" }
        vm.downloads.delete(saved.id, true)

        main { assertTrue(vm.onBack()) }
        main {
            assertEquals(Screen.BROWSER, vm.screen)
            assertEquals(server.origin + "/a", vm.tabs.selected!!.url)
        }
        assertFalse(file.exists())
    }

    @Test fun attachedPdfIsDownloaded() = HttpFixture().use { server ->
        // A download started by a page first asks for notifications; the dialog would hold it up.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        main {
            android.webkit.CookieManager.getInstance().setCookie(server.origin, "pdfAuth=yes")
            vm.navigate(server.origin + "/attached.pdf")
        }
        val saved = runBlocking {
            kotlinx.coroutines.withTimeout(15000) { dao.all().first { rows -> rows.any { it.url == server.origin + "/attached.pdf" && it.status == DownloadStatus.COMPLETED } } }
        }.first { it.url == server.origin + "/attached.pdf" }
        main { assertNull(vm.openPdf) }
        vm.downloads.delete(saved.id, true)
    }

    @Test fun localPdfIntentOpensReaderButNotPrivateFiles() {
        val context = instrumentation.targetContext
        fun view(file: File) = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(file), "application/pdf")
        val shared = File(context.externalCacheDir, "local.pdf").apply { writeText("%PDF-1.4") }
        val private = File(context.filesDir, "private.pdf").apply { writeText("%PDF-1.4") }
        try {
            main { vm.handleIntent(view(shared)) }
            await { vm.openPdf?.file?.name == "local.pdf" }
            main { vm.closePdf(); vm.handleIntent(view(private)) }
            Thread.sleep(1000)
            main { assertNull(vm.openPdf); assertEquals(Screen.BROWSER, vm.screen) }
        } finally {
            shared.delete()
            private.delete()
        }
    }

    @Test fun authenticatedDownloadCanPauseAndResume() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val id = vm.downloads.enqueue(DownloadRequest(server.origin + "/slow-auth", "", "", "attachment; filename=resume.bin", "application/octet-stream", -1, cookie = "auth=yes"))
            try {
                kotlinx.coroutines.withTimeout(15000) { while ((vm.downloads.live.value[id]?.downloaded ?: 0) == 0L) kotlinx.coroutines.delay(50) }
                vm.downloads.pause(id)
                kotlinx.coroutines.withTimeout(15000) { dao.all().first { rows -> rows.any { it.id == id && it.status == DownloadStatus.PAUSED } } }
                vm.downloads.resume(id)
                val result = kotlinx.coroutines.withTimeout(15000) {
                    dao.all().first { rows -> rows.any { it.id == id && it.status in setOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED) } }
                        .single { it.id == id }
                }
                assertEquals(result.error, app.eddy.browser.data.database.DownloadStatus.COMPLETED, result.status)
                assertEquals(2L * 1024 * 1024, result.downloadedBytes)
            } finally { vm.downloads.delete(id, true) }
        }
    }

    @Test fun phpDownloadUsesRedirectedFileName() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val id = vm.downloads.enqueue(DownloadRequest(server.origin + "/download.php", "", "", "", "application/octet-stream", -1))
            try {
                val result = kotlinx.coroutines.withTimeout(15000) {
                    dao.all().first { rows -> rows.any { it.id == id && it.status in setOf(
                        app.eddy.browser.data.database.DownloadStatus.COMPLETED, app.eddy.browser.data.database.DownloadStatus.FAILED,
                    ) } }.first { it.id == id }
                }
                assertEquals(result.error, app.eddy.browser.data.database.DownloadStatus.COMPLETED, result.status)
                assertEquals("report.txt", result.fileName)
                assertEquals(server.origin + "/download.php", result.url)
            } finally { vm.downloads.delete(id, true) }
        }
    }

    @Test fun resumeRefreshesTemporaryRedirect() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val url = server.origin + "/temporary-download"
            val id = vm.downloads.enqueue(DownloadRequest(url, "", "", "attachment; filename=ticket.bin", "application/octet-stream", -1))
            try {
                kotlinx.coroutines.withTimeout(15000) {
                    vm.downloads.live.first { (it[id]?.downloaded ?: 0) > 0 }
                }
                vm.downloads.pause(id)
                kotlinx.coroutines.withTimeout(15000) { dao.all().first { rows -> rows.any { it.id == id && it.status == DownloadStatus.PAUSED } } }
                vm.downloads.resume(id)
                val result = kotlinx.coroutines.withTimeout(15000) {
                    dao.all().first { rows -> rows.any { it.id == id && it.status in setOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED) } }
                        .single { it.id == id }
                }
                assertEquals(result.error, DownloadStatus.COMPLETED, result.status)
                assertEquals(url, result.url)
                assertEquals(2, server.downloadRedirects.get())
            } finally {
                vm.downloads.delete(id, true)
            }
        }
    }

    @Test fun redirectedDownloadUsesDestinationCookies() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val target = server.origin.replace("127.0.0.1", "localhost")
            val cookies = android.webkit.CookieManager.getInstance()
            val set = CountDownLatch(1)
            main { cookies.setCookie(target, "redirectAuth=yes; Path=/") { set.countDown() } }
            assertTrue(set.await(5, TimeUnit.SECONDS))
            val id = vm.downloads.enqueue(DownloadRequest(server.origin + "/auth-redirect", "", "", "attachment; filename=redirect.bin", "application/octet-stream", -1, cookie = "sourceOnly=yes"))
            try {
                kotlinx.coroutines.withTimeout(15000) { while (vm.downloads.active.value != 0) kotlinx.coroutines.delay(50) }
                val result = dao.get(id)!!
                assertEquals(result.error, app.eddy.browser.data.database.DownloadStatus.COMPLETED, result.status)
                assertEquals(2L, result.downloadedBytes)
            } finally {
                vm.downloads.delete(id, true)
                main { cookies.setCookie(target, "redirectAuth=; Max-Age=0; Path=/") }
            }
        }
    }

    @Test fun blobFloodIsRejectedBeforeAcknowledgement() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" }
            main {
                var failures = 0
                val downloader = app.eddy.browser.downloads.BlobDownloader(
                    instrumentation.targetContext,
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate),
                    vm.downloads,
                ) { _, id -> if (id == null) failures++ }
                val tab = vm.tabs.selected!!
                downloader.start(tab, "blob:${server.origin}/missing", "", "text/plain")
                val chunk = """{"id":1,"t":"chunk","d":"YQ=="}"""
                downloader.onMessage(tab, server.origin, chunk) { fail("Flooded job must not acknowledge") }
                downloader.onMessage(tab, server.origin, chunk) { fail("Flooded job must not acknowledge") }
                assertEquals(1, failures)
            }
        }
    }

    @Test fun queuedDownloadCancellationUpdatesDatabase() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val ids = (1..4).map { vm.downloads.enqueue(DownloadRequest(server.origin + "/slow", "", "", "", "application/octet-stream", -1)) }
            try {
                vm.downloads.cancel(ids.last())
                kotlinx.coroutines.withTimeout(15000) {
                    while (dao.get(ids.last())!!.status != app.eddy.browser.data.database.DownloadStatus.CANCELED) kotlinx.coroutines.delay(50)
                }
            } finally { ids.forEach { vm.downloads.delete(it, true) } }
        }
    }

    @Test fun invalidResumeRangeIsNotPublished() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.downloads()
        HttpFixture().use { server ->
            val id = dao.insert(app.eddy.browser.data.database.DownloadEntity(url = server.origin + "/bad-range", fileName = "range.bin", mimeType = "application/octet-stream", resumable = true, etag = "\"v1\""))
            File(instrumentation.targetContext.filesDir, "downloads/$id.part").writeText("abc")
            try {
                vm.downloads.resume(id)
                kotlinx.coroutines.withTimeout(15000) { while (vm.downloads.active.value != 0) kotlinx.coroutines.delay(50) }
                assertEquals(app.eddy.browser.data.database.DownloadStatus.FAILED, dao.get(id)!!.status)
                assertEquals("", dao.get(id)!!.contentUri)
            } finally { vm.downloads.delete(id, true) }
        }
    }

    @Test fun unavailableExternalAppUsesFallback() {
        HttpFixture().use { server ->
            main { vm.launchSettings { it.copy(externalLinks = app.eddy.browser.data.models.ExternalLinks.ALWAYS) } }
            await { vm.settings.externalLinks == app.eddy.browser.data.models.ExternalLinks.ALWAYS }
            main { vm.handleExternalIntent(vm.tabs.selected!!, Intent(Intent.ACTION_VIEW, Uri.parse("eddy-audit-missing://test")), true, server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
        }
    }

    @Test fun rememberedPermissionDoesNotCrossOrigins() {
        val request = object : android.webkit.PermissionRequest() {
            var granted = false
            override fun getOrigin() = Uri.parse("https://www.audit-permission.example:8443")
            override fun getResources() = arrayOf(android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE)
            override fun grant(resources: Array<out String>) { granted = true }
            override fun deny() {}
        }
        main {
            vm.sites.set("audit-permission.example", app.eddy.browser.privacy.SiteFeature.CAMERA, app.eddy.browser.data.database.SiteSettings.ALLOW)
            vm.sites.set("https://www.audit-permission.example", app.eddy.browser.privacy.SiteFeature.CAMERA, app.eddy.browser.data.database.SiteSettings.ALLOW)
            vm.requestWebPermission(vm.tabs.selected!!, request)
            assertTrue(vm.prompts.any { it is app.eddy.browser.browser.Prompt.Permission && it.host == "https://www.audit-permission.example:8443" })
            vm.cancelWebPermission(request)
            assertFalse(request.granted)
        }
    }

    @Test fun recreationDetachesBackgroundActivityAndExitsFullscreen() {
        lateinit var background: app.eddy.browser.browser.BrowserTab
        var hidden = false
        main {
            background = vm.tabs.newTab("about:blank")
            vm.tabs.newTab("about:blank")
            vm.showCustomView(android.widget.FrameLayout(instrumentation.targetContext), object : android.webkit.WebChromeClient.CustomViewCallback {
                override fun onCustomViewHidden() { hidden = true }
            })
        }
        await { vm.customViewActive }
        scenario.recreate()
        main {
            assertTrue(hidden)
            assertFalse(vm.customViewActive)
            assertFalse((background.webView!!.context as android.content.MutableContextWrapper).baseContext is android.app.Activity)
        }
    }

    @Test fun rotationKeepsPageAndTypedInput() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            javascript("document.querySelector('#text').value='retained'")
            var id = ""
            main { id = vm.tabs.selectedId!! }
            scenario.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            Thread.sleep(400)
            main { assertEquals(id, vm.tabs.selectedId) }
            assertEquals("\"retained\"", javascript("document.querySelector('#text').value"))
            scenario.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    @Test fun filePickerCancellationCompletesCallback() {
        var answered = false
        var result: Array<Uri>? = arrayOf(Uri.EMPTY)
        val params = object : android.webkit.WebChromeClient.FileChooserParams() {
            override fun getMode() = MODE_OPEN_MULTIPLE
            override fun getAcceptTypes() = arrayOf(".pdf,image/*")
            override fun isCaptureEnabled() = false
            override fun getTitle(): CharSequence = "Audit upload"
            override fun getFilenameHint(): String? = null
            override fun createIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT)
        }
        main { vm.requestFileChooser(android.webkit.ValueCallback { result = it; answered = true }, params) }
        Thread.sleep(500)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
        await { answered }
        assertNull(result)
    }

    @Test fun malformedTabIndexDoesNotCrashRestore() = runBlocking {
        val file = File(instrumentation.targetContext.filesDir, "tabs.json")
        file.writeText("{\"tabs\":[null,7,{\"id\":\"../bad\"}]}")
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            vm.tabs.restore()
            assertTrue(vm.tabs.tabs.none { it.id == "../bad" })
        }
    }

    // ---- regression tests for the audit fixes ------------------------------------------------

    @Test fun bookmarkEditOntoExistingUrlDoesNotCrash() = runBlocking {
        val dao = (instrumentation.targetContext.applicationContext as EddyApp).container.database.bookmarks()
        val a = "https://audit.test/a-" + System.nanoTime()
        val b = "https://audit.test/b-" + System.nanoTime()
        dao.insert(app.eddy.browser.data.database.Bookmark(title = "A", url = a))
        val idB = dao.insert(app.eddy.browser.data.database.Bookmark(title = "B", url = b))
        try {
            dao.update(app.eddy.browser.data.database.Bookmark(id = idB, title = "B", url = a))
            assertEquals(1, dao.all().first().count { it.url == a })
        } finally { dao.deleteByUrl(a); dao.deleteByUrl(b) }
    }

    @Test fun httpsUpgradeRedirectLoopShowsInsecureError() {
        val eddy = instrumentation.targetContext.applicationContext as EddyApp
        runBlocking { eddy.container.settingsStore.update { it.copy(httpsOnly = true) } }
        await { vm.settingsState.value.httpsOnly }
        lateinit var tab: app.eddy.browser.browser.BrowserTab
        var handled = false
        main {
            tab = vm.tabs.newTab("about:blank")
            tab.httpsUpgradedFrom = "http://loop.example/"
            val view = tab.webView!!
            val request = object : android.webkit.WebResourceRequest {
                override fun getUrl() = Uri.parse("http://loop.example/")
                override fun isForMainFrame() = true
                override fun isRedirect() = true
                override fun hasGesture() = false
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = emptyMap<String, String>()
            }
            handled = view.webViewClient.shouldOverrideUrlLoading(view, request)
        }
        runBlocking { eddy.container.settingsStore.update { it.copy(httpsOnly = false) } }
        main {
            assertTrue("Redirect back to http was upgraded again", handled)
            assertEquals(app.eddy.browser.browser.ErrorKind.INSECURE, tab.error?.kind)
            assertEquals("http://loop.example/", tab.error?.url)
        }
    }

    @Test fun namedDataInstallerDownloadAsksFirst() {
        HttpFixture().use { server ->
            main { vm.navigate(server.origin + "/a") }
            await { vm.tabs.selected!!.title == "A" && !vm.tabs.selected!!.isLoading }
            javascript("window.__eddyDownloadName='payload.apk'")
            main { vm.startDownload(vm.tabs.selected!!, "data:text/plain,hi", "", "", "text/plain", 2) }
            await { vm.prompts.any { it is app.eddy.browser.browser.Prompt.RiskyDownload } }
            main {
                val prompt = vm.prompts.filterIsInstance<app.eddy.browser.browser.Prompt.RiskyDownload>().first()
                assertEquals("payload.apk", prompt.fileName)
                vm.answerRiskyDownload(prompt, false)
            }
        }
    }

    @Test fun closingPasswordsKeepsIncognitoSecure() {
        fun secure(): Boolean {
            var flags = 0
            scenario.onActivity { flags = it.window.attributes.flags }
            return flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        main { vm.newTab(incognito = true) }
        await { secure() }
        main { vm.screen = app.eddy.browser.browser.Screen.PASSWORDS }
        Thread.sleep(1500)
        main { vm.screen = app.eddy.browser.browser.Screen.BROWSER }
        Thread.sleep(1500) // past the passwords exit animation, when it disposes
        assertTrue("Incognito tab lost FLAG_SECURE after closing passwords", secure())
    }

    @Test fun incognitoScreenshotsSettingClearsSecureFlag() {
        fun secure(): Boolean {
            var flags = 0
            scenario.onActivity { flags = it.window.attributes.flags }
            return flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        main { vm.newTab(incognito = true) }
        await { secure() }
        try {
            main { vm.launchSettings { it.copy(incognitoScreenshots = true) } }
            await { !secure() }
            main { vm.screen = app.eddy.browser.browser.Screen.PASSWORDS }
            await { secure() } // passwords stay secure regardless of the setting
            main { vm.screen = app.eddy.browser.browser.Screen.BROWSER }
            Thread.sleep(1500) // past the passwords exit animation, when it disposes
            assertFalse("Incognito tab stayed secure with screenshots allowed", secure())
        } finally {
            main { vm.launchSettings { it.copy(incognitoScreenshots = false) } }
            await { !vm.settings.incognitoScreenshots }
        }
    }

    @Test fun sharedTextOpensItsLink() {
        HttpFixture().use { server ->
            main { vm.handleIntent(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Look at this ${server.origin}/b please")) }
            await { vm.tabs.selected!!.title == "B" && !vm.tabs.selected!!.isLoading }
        }
    }

    @Test fun intentWithoutDataUsesFallback() {
        HttpFixture().use { server ->
            main {
                val intent = Intent.parseUri("intent:#Intent;package=com.audit.missing;end", Intent.URI_INTENT_SCHEME)
                vm.handleExternalIntent(vm.tabs.selected!!, intent, true, server.origin + "/b")
            }
            await { vm.tabs.selected!!.title == "B" && !vm.tabs.selected!!.isLoading }
        }
    }

    @Test fun unfinishedClearOnExitSessionIsCleanedUp() {
        val context = instrumentation.targetContext
        val eddy = context.applicationContext as EddyApp
        runBlocking { eddy.container.database.history().insert(app.eddy.browser.data.database.HistoryEntry(url = "https://audit.test/", title = "T", host = "audit.test", visitTime = 1)) }
        File(context.filesDir, "tabs.json").writeText("{}")
        val state = File(context.filesDir, "tabstate/audit.bin").apply { writeText("x") }
        app.eddy.browser.privacy.ExitCleanup.markOpen(context)
        assertTrue(app.eddy.browser.privacy.ExitCleanup.pending(context))
        main { runBlocking { app.eddy.browser.privacy.ExitCleanup.run(context, eddy.container, await = false) } }
        assertTrue("The marker must survive so the next start can finish the job", app.eddy.browser.privacy.ExitCleanup.pending(context))
        app.eddy.browser.privacy.ExitCleanup.clearPending(context)
        assertFalse(File(context.filesDir, "tabs.json").exists())
        assertFalse(state.exists())
        assertTrue("Tab state folder must survive for TabManager", state.parentFile!!.isDirectory)
        assertTrue(runBlocking { eddy.container.database.history().recent(10).first() }.isEmpty())
    }

    @Test fun copiedSecretIsClearedButLaterCopiesAreNot() {
        val context = instrumentation.targetContext
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        fun text(): String? { var t: String? = null; main { t = clipboard.primaryClip?.getItemAt(0)?.text?.toString() }; return t }
        main { vm.copySecret("Password", "hunter2") }
        assertEquals("hunter2", text())
        main { app.eddy.browser.passwords.ClipboardClearReceiver().onReceive(context, Intent()) }
        assertNotEquals("hunter2", text())
        main {
            vm.copySecret("Password", "hunter2")
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("note", "mine"))
            app.eddy.browser.passwords.ClipboardClearReceiver().onReceive(context, Intent())
        }
        assertEquals("Later copy was wiped", "mine", text())
    }
}
