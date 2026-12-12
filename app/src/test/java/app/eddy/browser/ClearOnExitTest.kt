package app.eddy.browser

import app.eddy.browser.data.database.HistoryDao
import app.eddy.browser.data.database.HistoryEntry
import app.eddy.browser.data.database.LoginBlock
import app.eddy.browser.data.database.LoginDao
import app.eddy.browser.data.database.LoginEntity
import app.eddy.browser.data.database.SiteSettings
import app.eddy.browser.data.database.SiteSettingsDao
import app.eddy.browser.data.database.SiteVisit
import app.eddy.browser.data.models.DataType
import app.eddy.browser.data.models.DefaultClearOnExitTypes
import app.eddy.browser.data.models.DefaultManualClearTypes
import app.eddy.browser.data.models.ProtectionLevel
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.preferences.SettingsStore
import app.eddy.browser.history.HistoryManager
import app.eddy.browser.passwords.PasswordManager
import app.eddy.browser.privacy.ExitCleanup
import app.eddy.browser.privacy.SiteFeature
import app.eddy.browser.privacy.SitePermissions
import app.eddy.browser.privacy.clearSavedSessionFiles
import app.eddy.browser.privacy.clearSelectedData
import app.eddy.browser.settings.SettingsPage
import app.eddy.browser.settings.searchSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ClearOnExitTest {
    init { TestStrings.install() }

    @Test fun defaultSettingsClearHistoryCookiesAndCacheWhenEnabled() {
        val defaults = Settings()
        assertFalse(defaults.clearOnExit)
        assertEquals(DefaultClearOnExitTypes, defaults.clearOnExitTypes)
        assertEquals(setOf(DataType.HISTORY, DataType.COOKIES, DataType.CACHE), DefaultClearOnExitTypes)
        assertFalse(DataType.PASSWORDS in defaults.clearOnExitTypes)
    }

    @Test fun defaultManualClearTypesPreserveOriginalHistoryAndCacheOnly() {
        assertEquals(setOf(DataType.HISTORY, DataType.CACHE), DefaultManualClearTypes)
        assertFalse(DataType.COOKIES in DefaultManualClearTypes)
        assertFalse(DataType.PASSWORDS in DefaultManualClearTypes)
        assertFalse(DefaultManualClearTypes == DefaultClearOnExitTypes)
    }

    @Test fun defaultManualClearLeavesCookiesDownloadsSiteSettingsAndPasswordsUntouched() = runBlocking {
        val cleared = mutableSetOf<DataType>()
        clearSelectedData(
            types = DefaultManualClearTypes,
            clearHistory = { cleared += DataType.HISTORY },
            clearCookies = { cleared += DataType.COOKIES },
            clearCache = { cleared += DataType.CACHE },
            clearDownloads = { cleared += DataType.DOWNLOADS },
            clearSiteSettings = { cleared += DataType.SITE_SETTINGS },
            clearPasswords = { cleared += DataType.PASSWORDS },
        )
        assertEquals(setOf(DataType.HISTORY, DataType.CACHE), cleared)
    }

    @Test fun dataTypesEncodeAndDecodeRoundTripAndExcludePasswords() {
        val subset = setOf(DataType.COOKIES, DataType.SITE_SETTINGS, DataType.DOWNLOADS)
        assertEquals(subset, SettingsStore.decodeDataTypes(SettingsStore.encodeDataTypes(subset)))
        assertEquals(
            DataType.entries.toSet() - DataType.PASSWORDS,
            SettingsStore.decodeDataTypes(SettingsStore.encodeDataTypes(DataType.entries.toSet())),
        )
        assertEquals(emptySet<DataType>(), SettingsStore.decodeDataTypes(SettingsStore.encodeDataTypes(emptySet())))
        assertEquals(setOf(DataType.CACHE), SettingsStore.decodeDataTypes("UNKNOWN,PASSWORDS,CACHE,BAD_ENTRY"))
    }

    @Test fun exitCleanupRunsOnlyWhenEnabledWithExitEligibleTypes() {
        assertFalse(ExitCleanup.shouldRun(Settings(clearOnExit = false, clearOnExitTypes = setOf(DataType.COOKIES))))
        assertFalse(ExitCleanup.shouldRun(Settings(clearOnExit = true, clearOnExitTypes = emptySet())))
        assertFalse(ExitCleanup.shouldRun(Settings(clearOnExit = true, clearOnExitTypes = setOf(DataType.PASSWORDS))))
        assertTrue(ExitCleanup.shouldRun(Settings(clearOnExit = true, clearOnExitTypes = setOf(DataType.COOKIES))))
    }

    @Test fun selectiveExitCleanupDeletesSelectedDataAndPreservesUnselectedData() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val historyDao = FakeHistoryDao()
        val sitesDao = FakeSiteSettingsDao()
        val loginDao = FakeLoginDao()
        val history = HistoryManager(historyDao, scope)
        val sites = SitePermissions(sitesDao, scope)
        val passwords = PasswordManager(loginDao, scope)
        val filesDir = Files.createTempDirectory("eddy-exit-preserve").toFile()

        try {
            historyDao.insert(HistoryEntry(url = "https://example.com/", title = "Example", host = "example.com", visitTime = 1_000L))
            sites.set("https://example.com/", SiteFeature.CAMERA, SiteSettings.ALLOW)
            loginDao.upsert(LoginEntity(origin = "https://example.com", username = "alice", password = "enc", createdAt = 1L, updatedAt = 1L))
            val tabsFile = File(filesDir, "tabs.json").apply { writeText("{}") }
            val tabStateDir = File(filesDir, "tabstate").apply { mkdirs() }
            val tabState = File(tabStateDir, "tab1.bin").apply { writeText("state") }
            val thumb = File(filesDir, "thumbs/tab1.jpg").apply { parentFile!!.mkdirs(); writeText("img") }

            // Exit cleanup with only SITE_SETTINGS + PASSWORDS (PASSWORDS must be ignored on exit).
            clearSelectedData(
                types = ExitCleanup.effectiveTypes(setOf(DataType.SITE_SETTINGS, DataType.PASSWORDS)),
                clearHistory = { history.clearNow(); clearSavedSessionFiles(filesDir) },
                clearCookies = {},
                clearCache = {},
                clearDownloads = {},
                clearSiteSettings = { sites.resetAllNow() },
                clearPasswords = { passwords.deleteAllNow() },
            )

            assertTrue(sitesDao.rows.isEmpty())
            assertNull(sites.peek("https://example.com/"))
            assertEquals(1, historyDao.entries.size)
            assertTrue(tabsFile.exists())
            assertTrue(tabState.exists())
            assertTrue(thumb.exists())
            assertEquals(1, loginDao.rows.size)

            // Exit cleanup with HISTORY removes history, saved tab session files and page previews while keeping passwords.
            clearSelectedData(
                types = ExitCleanup.effectiveTypes(setOf(DataType.HISTORY)),
                clearHistory = { history.clearNow(); clearSavedSessionFiles(filesDir) },
                clearCookies = {},
                clearCache = {},
                clearDownloads = {},
                clearSiteSettings = { sites.resetAllNow() },
                clearPasswords = { passwords.deleteAllNow() },
            )

            assertTrue(historyDao.entries.isEmpty())
            assertFalse(tabsFile.exists())
            assertFalse(tabState.exists())
            assertTrue(tabStateDir.isDirectory)
            assertFalse(thumb.exists())
            assertEquals(1, loginDao.rows.size)

            // Manual clear with PASSWORDS does delete saved logins.
            clearSelectedData(
                types = setOf(DataType.PASSWORDS),
                clearHistory = { history.clearNow() },
                clearCookies = {},
                clearCache = {},
                clearDownloads = {},
                clearSiteSettings = { sites.resetAllNow() },
                clearPasswords = { passwords.deleteAllNow() },
            )

            assertTrue(loginDao.rows.isEmpty())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun manualHistoryRangeDeletesOnlyRecentEntries() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val historyDao = FakeHistoryDao()
        val history = HistoryManager(historyDao, scope)
        val now = System.currentTimeMillis()
        historyDao.insert(HistoryEntry(url = "https://old.example/", title = "Old", host = "old.example", visitTime = now - 10_000_000L))
        historyDao.insert(HistoryEntry(url = "https://new.example/", title = "New", host = "new.example", visitTime = now - 1_000L))

        history.deleteSinceNow(60_000L)

        assertEquals(listOf("https://old.example/"), historyDao.entries.map { it.url })
    }

    @Test fun protectionLevelStrictRequiresDefaultExitTypesAndRestoresThem() {
        val partial = Settings(clearOnExit = true, clearOnExitTypes = setOf(DataType.CACHE))
        val empty = Settings(clearOnExit = true, clearOnExitTypes = emptySet())
        assertEquals(ProtectionLevel.CUSTOM, ProtectionLevel.of(partial))
        assertEquals(ProtectionLevel.CUSTOM, ProtectionLevel.of(empty))

        val strictFromEmpty = ProtectionLevel.STRICT.applyTo(empty)
        assertTrue(strictFromEmpty.clearOnExit)
        assertEquals(DefaultClearOnExitTypes, strictFromEmpty.clearOnExitTypes)
        assertEquals(ProtectionLevel.STRICT, ProtectionLevel.of(strictFromEmpty))

        val customTypes = setOf(DataType.COOKIES)
        val balanced = ProtectionLevel.BALANCED.applyTo(Settings(clearOnExit = true, clearOnExitTypes = customTypes))
        assertFalse(balanced.clearOnExit)
        assertEquals(customTypes, balanced.clearOnExitTypes)
        assertEquals(ProtectionLevel.BALANCED, ProtectionLevel.of(balanced))
    }

    @Test fun settingsSearchRoutesClearWhenILeaveToClearBrowsingDataScreen() {
        val entry = searchSettings("clear when i leave").single()
        assertEquals(listOf(SettingsPage.PRIVACY, SettingsPage.CLEAR_BROWSING_DATA), entry.path)
    }

    @Test fun sitePermissionsResetAllClearsInMemorySynchronouslyBeforeCoroutineRuns() {
        val queued = ArrayDeque<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queued.addLast(block) }
        }
        val dao = FakeSiteSettingsDao()
        val sites = SitePermissions(dao, CoroutineScope(dispatcher))
        // Drain initial load.
        while (queued.isNotEmpty()) queued.removeFirst().run()

        sites.set("example.com", SiteFeature.CAMERA, SiteSettings.ALLOW)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(SiteSettings.ALLOW, sites.peek("example.com")?.camera)

        sites.resetAll()
        // In-memory state must already be cleared before the launched coroutine executes.
        assertNull(sites.peek("example.com"))

        // A new write immediately after resetAll() must survive when the queued reset coroutine runs.
        sites.set("example.com", SiteFeature.CAMERA, SiteSettings.BLOCK)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals(SiteSettings.BLOCK, sites.peek("example.com")?.camera)
        assertEquals(SiteSettings.BLOCK, dao.rows["example.com"]?.camera)
    }

    private class FakeHistoryDao : HistoryDao {
        private var nextId = 1L
        val entries = mutableListOf<HistoryEntry>()
        override suspend fun insert(entry: HistoryEntry): Long = nextId++.also { entries += entry.copy(id = it) }
        override suspend fun updateTitle(id: Long, title: String) {}
        override fun recent(limit: Int): Flow<List<HistoryEntry>> = flowOf(entries.take(limit))
        override fun search(q: String, limit: Int): Flow<List<HistoryEntry>> = flowOf(emptyList())
        override suspend fun suggest(q: String, limit: Int): List<HistoryEntry> = emptyList()
        override fun frequentSites(limit: Int): Flow<List<SiteVisit>> = flowOf(emptyList())
        override fun recentSites(limit: Int): Flow<List<SiteVisit>> = flowOf(emptyList())
        override suspend fun delete(id: Long) { entries.removeAll { it.id == id } }
        override suspend fun deleteSince(since: Long) { entries.removeAll { it.visitTime >= since } }
        override suspend fun deleteBefore(before: Long) { entries.removeAll { it.visitTime < before } }
        override suspend fun clear() { entries.clear() }
    }

    private class FakeSiteSettingsDao : SiteSettingsDao {
        val rows = LinkedHashMap<String, SiteSettings>()
        private val flow = MutableStateFlow<List<SiteSettings>>(emptyList())
        override suspend fun upsert(s: SiteSettings) { rows[s.host] = s; flow.value = rows.values.toList() }
        override suspend fun get(host: String): SiteSettings? = rows[host]
        override fun all(): Flow<List<SiteSettings>> = flow
        override suspend fun delete(host: String) { rows.remove(host); flow.value = rows.values.toList() }
        override suspend fun clear() { rows.clear(); flow.value = emptyList() }
    }

    private class FakeLoginDao : LoginDao {
        private var nextId = 1L
        val rows = LinkedHashMap<Long, LoginEntity>()
        override fun all(): Flow<List<LoginEntity>> = flowOf(rows.values.toList())
        override suspend fun snapshot(): List<LoginEntity> = rows.values.toList()
        override suspend fun forOrigin(origin: String): List<LoginEntity> = rows.values.filter { it.origin == origin }
        override suspend fun find(origin: String, username: String): LoginEntity? =
            rows.values.firstOrNull { it.origin == origin && it.username == username }
        override suspend fun upsert(login: LoginEntity): Long {
            val id = if (login.id > 0) login.id else nextId++
            rows[id] = login.copy(id = id)
            return id
        }
        override suspend fun touch(id: Long, time: Long) {}
        override suspend fun get(id: Long): LoginEntity? = rows[id]
        override suspend fun delete(id: Long) { rows.remove(id) }
        override suspend fun clear() { rows.clear() }
        override suspend fun isBlocked(origin: String): Boolean = false
        override suspend fun block(entry: LoginBlock) {}
        override suspend fun clearBlocklist() {}
    }
}
