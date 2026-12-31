package app.eddy.browser.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.eddy.browser.data.models.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

private val Context.dataStore by preferencesDataStore("eddy_settings")

/** Typed view over DataStore. All writes go through [update] so callers never touch raw keys. */
class SettingsStore(private val context: Context) {

    val settings: Flow<Settings> = context.dataStore.data.map { it.toSettings() }.distinctUntilChanged()

    /**
     * The welcome tour is for people who just installed Eddy. Someone who updates from a version that predates
     * the tour already knows the app, so they are marked as done instead of being shown it once.
     */
    suspend fun migrateOnboardingFlag(updatedInstall: Boolean) {
        if (!updatedInstall) return
        context.dataStore.edit { prefs -> if (prefs[K.onboardingDone] == null) prefs[K.onboardingDone] = true }
    }

    suspend fun update(block: (Settings) -> Settings) {
        context.dataStore.edit { prefs -> prefs.write(block(prefs.toSettings())) }
    }

    /** The user's settings, shortcuts and custom engines as JSON, without state that only describes this install. */
    suspend fun exportJson(): String {
        val json = JSONObject().put(FORMAT_KEY, FORMAT)
        context.dataStore.data.first().asMap().forEach { (key, value) -> if (key.name !in InstallState) json.put(key.name, value) }
        return json.toString(2)
    }

    /**
     * Applies a file from [exportJson]. The file comes from outside the app, so only known keys with the type Eddy
     * stores for them are taken (a wrong type would make every later read throw), and the result is passed through
     * the normal decoder so unknown choices fall back to their defaults. Keys the file lacks keep their value.
     */
    suspend fun importJson(text: String): Boolean {
        val json = runCatching { JSONObject(text) }.getOrNull()?.takeIf { it.optInt(FORMAT_KEY) == FORMAT } ?: return false
        val expected = mutablePreferencesOf().apply { write(Settings()) }.asMap()
        context.dataStore.edit { prefs ->
            expected.forEach { (key, default) ->
                if (key.name in InstallState || !json.has(key.name)) return@forEach
                @Suppress("UNCHECKED_CAST")
                when (val v = json.get(key.name)) {
                    is Boolean -> if (default is Boolean) prefs[key as Preferences.Key<Boolean>] = v
                    is Int -> if (default is Int) prefs[key as Preferences.Key<Int>] = v
                    is String -> if (default is String) prefs[key as Preferences.Key<String>] = v
                }
            }
            val s = prefs.toSettings()
            // Values the settings sliders cannot produce would break the start page grid or page text size.
            prefs.write(s.copy(homeColumns = s.homeColumns.coerceIn(0, 6).let { if (it in 1..2) 3 else it }, textZoom = s.textZoom.coerceIn(75, 200)))
        }
        return true
    }

    private object K {
        val theme = stringPreferencesKey("theme")
        val amoled = booleanPreferencesKey("amoled")
        val dynamic = booleanPreferencesKey("dynamic")
        val palette = intPreferencesKey("palette")
        val hiddenMenuItems = stringPreferencesKey("hidden_menu_items")
        val menuOrder = stringPreferencesKey("menu_order")
        val keepToolbar = booleanPreferencesKey("keep_toolbar")
        val hideToolbar = booleanPreferencesKey("hide_toolbar")
        val showBackButton = booleanPreferencesKey("show_back_button")
        val showNewTabButton = booleanPreferencesKey("show_new_tab_button")
        val showBlockingBadge = booleanPreferencesKey("show_blocking_badge")
        val menuHalfHeight = booleanPreferencesKey("menu_half_height")
        val toolbar = stringPreferencesKey("toolbar")
        val density = stringPreferencesKey("density")
        val motion = stringPreferencesKey("motion")
        val shortcutStyle = stringPreferencesKey("shortcut_style")
        val homeShowTitle = booleanPreferencesKey("home_show_title")
        val homeShowSearch = booleanPreferencesKey("home_show_search")
        val homeShowShortcuts = booleanPreferencesKey("home_show_shortcuts")
        val homeShowFrequent = booleanPreferencesKey("home_show_frequent")
        val homeShowRecent = booleanPreferencesKey("home_show_recent")
        val homeShowBackground = booleanPreferencesKey("home_show_background")
        val homeColumns = intPreferencesKey("home_columns")
        val haptics = booleanPreferencesKey("haptics")
        val engine = stringPreferencesKey("engine")
        val customEngines = stringPreferencesKey("custom_engines")
        val searxng = stringPreferencesKey("searxng")
        val suggestions = booleanPreferencesKey("suggestions")
        val clipboardSuggestions = booleanPreferencesKey("clipboard_suggestions")
        val homepageMode = stringPreferencesKey("homepage_mode")
        val homepageUrl = stringPreferencesKey("homepage_url")
        val external = stringPreferencesKey("external_links")
        val downloadLocation = stringPreferencesKey("download_location")
        val externalDownloads = booleanPreferencesKey("external_downloads")
        val adBlock = booleanPreferencesKey("ad_block")
        val trackers = booleanPreferencesKey("trackers")
        val filterLists = stringPreferencesKey("filter_lists")
        /** Ids of the shipped lists the saved list already accounts for, so a removed one stays removed. */
        val filterDefaultsSeen = stringSetPreferencesKey("filter_defaults_seen")
        val filterUpdated = longPreferencesKey("filter_updated")
        val cookies = stringPreferencesKey("cookies")
        val js = booleanPreferencesKey("javascript")
        val dnt = booleanPreferencesKey("dnt")
        val httpsOnly = booleanPreferencesKey("https_only")
        val dnsServer = stringPreferencesKey("dns_server")
        val clearOnExit = booleanPreferencesKey("clear_on_exit")
        val clearOnExitTypes = stringPreferencesKey("clear_on_exit_types")
        val onboardingDone = booleanPreferencesKey("onboarding_done")
        val changelogSeen = intPreferencesKey("changelog_seen")
        val savePasswords = booleanPreferencesKey("save_passwords")
        val autofillPasswords = booleanPreferencesKey("autofill_passwords")
        val restore = booleanPreferencesKey("restore_tabs")
        // Renamed from "always_incognito": 0.6.19 saved it on by default, so this resets everyone to off.
        val alwaysIncognito = booleanPreferencesKey("always_incognito_v2")
        val incognitoScreenshots = booleanPreferencesKey("incognito_screenshots")
        val switchToNew = booleanPreferencesKey("switch_to_new_tabs")
        val tabLayout = stringPreferencesKey("tab_layout")
        val closeBehavior = stringPreferencesKey("close_behavior")
        val uaMode = stringPreferencesKey("ua_mode")
        val ua = stringPreferencesKey("ua")
        val zoom = intPreferencesKey("text_zoom")
        val darken = booleanPreferencesKey("darken_pages")
        val debug = booleanPreferencesKey("web_debug")
        val shortcuts = stringPreferencesKey("shortcuts")
    }

    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        enumValues<E>().firstOrNull { it.name == this } ?: default

    private fun Preferences.toSettings(): Settings {
        val d = Settings()
        return Settings(
            themeMode = this[K.theme].toEnum(d.themeMode),
            amoled = this[K.amoled] ?: d.amoled,
            dynamicColor = this[K.dynamic] ?: d.dynamicColor,
            palette = this[K.palette] ?: d.palette,
            hiddenMenuItems = this[K.hiddenMenuItems].orEmpty().split(',').filter { it.isNotEmpty() }.toSet(),
            menuOrder = this[K.menuOrder].orEmpty().split(',').filter { it.isNotEmpty() },
            keepToolbar = this[K.keepToolbar] ?: d.keepToolbar,
            hideToolbar = this[K.hideToolbar] ?: d.hideToolbar,
            showBackButton = this[K.showBackButton] ?: d.showBackButton,
            showNewTabButton = this[K.showNewTabButton] ?: d.showNewTabButton,
            showBlockingBadge = this[K.showBlockingBadge] ?: d.showBlockingBadge,
            menuHalfHeight = this[K.menuHalfHeight] ?: d.menuHalfHeight,
            toolbarPosition = this[K.toolbar].toEnum(d.toolbarPosition),
            homeDensity = this[K.density].toEnum(d.homeDensity),
            motion = this[K.motion].toEnum(d.motion),
            shortcutStyle = this[K.shortcutStyle].toEnum(d.shortcutStyle),
            homeShowTitle = this[K.homeShowTitle] ?: d.homeShowTitle,
            homeShowSearch = this[K.homeShowSearch] ?: d.homeShowSearch,
            homeShowShortcuts = this[K.homeShowShortcuts] ?: d.homeShowShortcuts,
            homeShowFrequent = this[K.homeShowFrequent] ?: d.homeShowFrequent,
            homeShowRecent = this[K.homeShowRecent] ?: d.homeShowRecent,
            homeShowBackground = this[K.homeShowBackground] ?: d.homeShowBackground,
            homeColumns = this[K.homeColumns] ?: d.homeColumns,
            hapticsEnabled = this[K.haptics] ?: d.hapticsEnabled,
            searchEngineId = this[K.engine] ?: d.searchEngineId,
            customEngines = this[K.customEngines]?.let(::decodeEngines) ?: emptyList(),
            searxngInstance = this[K.searxng] ?: d.searxngInstance,
            searchSuggestions = this[K.suggestions] ?: d.searchSuggestions,
            clipboardSuggestions = this[K.clipboardSuggestions] ?: d.clipboardSuggestions,
            homepageMode = this[K.homepageMode].toEnum(d.homepageMode),
            homepageUrl = this[K.homepageUrl] ?: "",
            externalLinks = this[K.external].toEnum(d.externalLinks),
            downloadLocation = this[K.downloadLocation].toEnum(d.downloadLocation),
            externalDownloads = this[K.externalDownloads] ?: d.externalDownloads,
            adBlock = this[K.adBlock] ?: d.adBlock,
            trackerProtection = this[K.trackers] ?: d.trackerProtection,
            filterLists = this[K.filterLists]?.let { decodeFilterLists(it, this[K.filterDefaultsSeen]) } ?: DefaultFilterLists,
            filterListsUpdatedAt = this[K.filterUpdated] ?: 0L,
            cookieMode = this[K.cookies].toEnum(d.cookieMode),
            javascript = this[K.js] ?: d.javascript,
            doNotTrack = this[K.dnt] ?: d.doNotTrack,
            httpsOnly = this[K.httpsOnly] ?: d.httpsOnly,
            dnsServer = this[K.dnsServer].toEnum(d.dnsServer),
            clearOnExit = this[K.clearOnExit] ?: d.clearOnExit,
            clearOnExitTypes = this[K.clearOnExitTypes]?.let(::decodeDataTypes) ?: d.clearOnExitTypes,
            onboardingCompleted = this[K.onboardingDone] ?: d.onboardingCompleted,
            changelogSeen = this[K.changelogSeen] ?: d.changelogSeen,
            savePasswords = this[K.savePasswords] ?: d.savePasswords,
            autofillPasswords = this[K.autofillPasswords] ?: d.autofillPasswords,
            restoreTabs = this[K.restore] ?: d.restoreTabs,
            alwaysIncognito = this[K.alwaysIncognito] ?: d.alwaysIncognito,
            incognitoScreenshots = this[K.incognitoScreenshots] ?: d.incognitoScreenshots,
            switchToNewTabs = this[K.switchToNew] ?: d.switchToNewTabs,
            tabLayout = this[K.tabLayout].toEnum(d.tabLayout),
            closeTabBehavior = this[K.closeBehavior].toEnum(d.closeTabBehavior),
            userAgentMode = this[K.uaMode].toEnum(d.userAgentMode),
            customUserAgent = this[K.ua] ?: "",
            textZoom = this[K.zoom] ?: d.textZoom,
            darkenPages = this[K.darken] ?: d.darkenPages,
            webDebugging = this[K.debug] ?: d.webDebugging,
            shortcuts = this[K.shortcuts]?.let(::decodeShortcuts) ?: DefaultShortcuts,
        )
    }

    private fun MutablePreferences.write(s: Settings) {
        this[K.theme] = s.themeMode.name
        this[K.amoled] = s.amoled
        this[K.dynamic] = s.dynamicColor
        this[K.palette] = s.palette
        this[K.hiddenMenuItems] = s.hiddenMenuItems.joinToString(",")
        this[K.menuOrder] = s.menuOrder.joinToString(",")
        this[K.keepToolbar] = s.keepToolbar
        this[K.hideToolbar] = s.hideToolbar
        this[K.showBackButton] = s.showBackButton
        this[K.showNewTabButton] = s.showNewTabButton
        this[K.showBlockingBadge] = s.showBlockingBadge
        this[K.menuHalfHeight] = s.menuHalfHeight
        this[K.toolbar] = s.toolbarPosition.name
        this[K.density] = s.homeDensity.name
        this[K.motion] = s.motion.name
        this[K.shortcutStyle] = s.shortcutStyle.name
        this[K.homeShowTitle] = s.homeShowTitle
        this[K.homeShowSearch] = s.homeShowSearch
        this[K.homeShowShortcuts] = s.homeShowShortcuts
        this[K.homeShowFrequent] = s.homeShowFrequent
        this[K.homeShowRecent] = s.homeShowRecent
        this[K.homeShowBackground] = s.homeShowBackground
        this[K.homeColumns] = s.homeColumns
        this[K.haptics] = s.hapticsEnabled
        this[K.engine] = s.searchEngineId
        this[K.customEngines] = encodeEngines(s.customEngines)
        this[K.searxng] = s.searxngInstance
        this[K.suggestions] = s.searchSuggestions
        this[K.clipboardSuggestions] = s.clipboardSuggestions
        this[K.homepageMode] = s.homepageMode.name
        this[K.homepageUrl] = s.homepageUrl
        this[K.external] = s.externalLinks.name
        this[K.downloadLocation] = s.downloadLocation.name
        this[K.externalDownloads] = s.externalDownloads
        this[K.adBlock] = s.adBlock
        this[K.trackers] = s.trackerProtection
        this[K.filterLists] = encodeFilterLists(s.filterLists)
        this[K.filterDefaultsSeen] = seenDefaults(this[K.filterDefaultsSeen])
        this[K.filterUpdated] = s.filterListsUpdatedAt
        this[K.cookies] = s.cookieMode.name
        this[K.js] = s.javascript
        this[K.dnt] = s.doNotTrack
        this[K.httpsOnly] = s.httpsOnly
        this[K.dnsServer] = s.dnsServer.name
        this[K.clearOnExit] = s.clearOnExit
        this[K.clearOnExitTypes] = encodeDataTypes(s.clearOnExitTypes)
        this[K.onboardingDone] = s.onboardingCompleted
        this[K.changelogSeen] = s.changelogSeen
        this[K.savePasswords] = s.savePasswords
        this[K.autofillPasswords] = s.autofillPasswords
        this[K.restore] = s.restoreTabs
        this[K.alwaysIncognito] = s.alwaysIncognito
        this[K.incognitoScreenshots] = s.incognitoScreenshots
        this[K.switchToNew] = s.switchToNewTabs
        this[K.tabLayout] = s.tabLayout.name
        this[K.closeBehavior] = s.closeTabBehavior.name
        this[K.uaMode] = s.userAgentMode.name
        this[K.ua] = s.customUserAgent
        this[K.zoom] = s.textZoom
        this[K.darken] = s.darkenPages
        this[K.debug] = s.webDebugging
        this[K.shortcuts] = encodeShortcuts(s.shortcuts)
    }

    companion object {
        private const val FORMAT_KEY = "eddySettingsFormat"
        private const val FORMAT = 1
        /** Describes this install rather than the user's choices, so it is neither exported nor imported. */
        // discord_announced is no longer read, but older installs still store it.
        private val InstallState = setOf("onboarding_done", "discord_announced", "changelog_seen", "filter_updated", "filter_defaults_seen")

        val DefaultShortcuts = emptyList<Shortcut>()

        /** One EasyList supplement and the languages it covers; it starts on where those languages are spoken. */
        private data class RegionalFilterList(
            val id: String, val name: String, val url: String, val languages: Set<String>,
        )

        /**
         * EasyList publishes one supplement per language or region. Eddy ships the one that matches the install's
         * language and nothing else. Legacy ISO codes are listed next to the current ones because older Android
         * versions still report those.
         * https://easylist.to/pages/other-supplementary-filter-lists-and-easylist-variants.html
         */
        private val RegionalFilterLists = listOf(
            RegionalFilterList(
                "easylist-ar", "Liste AR",
                "https://easylist-downloads.adblockplus.org/Liste_AR.txt", setOf("ar"),
            ),
            RegionalFilterList(
                "easylist-bg", "Bulgarian list",
                "https://stanev.org/abp/adblock_bg.txt", setOf("bg"),
            ),
            RegionalFilterList(
                "easylist-cn", "EasyList China",
                "https://easylist-downloads.adblockplus.org/easylistchina.txt", setOf("zh"),
            ),
            RegionalFilterList(
                "easylist-cz", "EasyList Czech and Slovak",
                "https://raw.githubusercontent.com/tomasko126/easylistczechandslovak/master/filters.txt",
                setOf("cs", "sk"),
            ),
            RegionalFilterList(
                "easylist-de", "EasyList Germany",
                "https://easylist.to/easylistgermany/easylistgermany.txt", setOf("de"),
            ),
            RegionalFilterList(
                "easylist-es", "EasyList Spanish",
                "https://easylist-downloads.adblockplus.org/easylistspanish.txt", setOf("es"),
            ),
            RegionalFilterList(
                "easylist-fr", "Liste FR",
                "https://easylist-downloads.adblockplus.org/liste_fr.txt", setOf("fr"),
            ),
            RegionalFilterList(
                "easylist-id", "ABPindo",
                "https://raw.githubusercontent.com/heradhis/indonesianadblockrules/master/subscriptions/abpindo.txt",
                setOf("id", "in"),
            ),
            RegionalFilterList(
                "easylist-il", "EasyList Hebrew",
                "https://raw.githubusercontent.com/easylist/EasyListHebrew/master/EasyListHebrew.txt",
                setOf("he", "iw"),
            ),
            RegionalFilterList(
                "easylist-in", "IndianList",
                "https://easylist-downloads.adblockplus.org/indianlist.txt",
                setOf("as", "bn", "gu", "hi", "kn", "ml", "mr", "ne", "or", "pa", "si", "ta", "te"),
            ),
            RegionalFilterList(
                "easylist-it", "EasyList Italy",
                "https://easylist-downloads.adblockplus.org/easylistitaly.txt", setOf("it"),
            ),
            RegionalFilterList(
                "easylist-kr", "KoreanList",
                "https://easylist-downloads.adblockplus.org/koreanlist.txt", setOf("ko"),
            ),
            RegionalFilterList(
                "easylist-lt", "EasyList Lithuania",
                "https://raw.githubusercontent.com/EasyList-Lithuania/easylist_lithuania/master/easylistlithuania.txt",
                setOf("lt"),
            ),
            RegionalFilterList(
                "easylist-lv", "Latvian List",
                "https://raw.githubusercontent.com/Latvian-List/adblock-latvian/master/lists/latvian-list.txt",
                setOf("lv"),
            ),
            RegionalFilterList(
                "easylist-nl", "EasyList Dutch",
                "https://easylist-downloads.adblockplus.org/easylistdutch.txt", setOf("nl"),
            ),
            RegionalFilterList(
                "easylist-no", "Dandelion Sprout's Nordic Filters",
                "https://raw.githubusercontent.com/DandelionSprout/adfilt/master/NorwegianExperimentalList%20alternate%20versions/NordicFiltersABP-Inclusion.txt",
                setOf("da", "fi", "fo", "is", "kl", "nb", "nn", "no"),
            ),
            RegionalFilterList(
                "easylist-pl", "EasyList Polish",
                "https://easylist-downloads.adblockplus.org/easylistpolish.txt", setOf("pl"),
            ),
            RegionalFilterList(
                "easylist-pt", "EasyList Portuguese",
                "https://easylist-downloads.adblockplus.org/easylistportuguese.txt", setOf("pt"),
            ),
            RegionalFilterList(
                "easylist-ro", "ROList",
                "https://www.zoso.ro/pages/rolist.txt", setOf("ro"),
            ),
            RegionalFilterList(
                "easylist-ru", "RU AdList",
                "https://easylist-downloads.adblockplus.org/advblock.txt", setOf("ru", "uk"),
            ),
            RegionalFilterList(
                "easylist-vn", "ABPVN List",
                "https://abpvn.com/filter/abpvn-IPl6HE.txt", setOf("vi"),
            ),
        )

        /**
         * The base lists, then the EasyList supplement for this install's language if there is one, then the host
         * lists that stay off. The parameter keeps this testable without touching the process-wide locale.
         */
        internal fun defaultFilterLists(locale: Locale): List<FilterList> {
            val base = listOf(
                FilterList(
                    "builtin-ads", "Eddy ad list", "asset://filters/eddy-ads.txt", enabled = true, builtIn = true,
                ),
                FilterList(
                    "builtin-trackers", "Eddy tracker list", "asset://filters/eddy-trackers.txt",
                    enabled = true, builtIn = true, tracker = true,
                ),
                FilterList("easylist", "EasyList", "https://easylist.to/easylist/easylist.txt"),
                FilterList(
                    "easyprivacy", "EasyPrivacy", "https://easylist.to/easylist/easyprivacy.txt", tracker = true,
                ),
                FilterList(
                    "adguard-dns", "AdGuard DNS filter",
                    "https://adguardteam.github.io/HostlistsRegistry/assets/filter_1.txt",
                ),
                FilterList(
                    "hagezi-popups", "HaGeZi pop-up ads",
                    "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/adblock/popupads.txt",
                ),
            )
            // Only the list for this install's language ships, so nobody has to scroll past two dozen off switches.
            val regional = RegionalFilterLists.filter { locale.language in it.languages }
                .map { FilterList(it.id, it.name, it.url) }
            val optional = listOf(
                FilterList(
                    "pgl", "Peter Lowe's ad & tracking servers",
                    "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
                    enabled = false,
                ),
                FilterList(
                    "stevenblack", "StevenBlack unified hosts",
                    "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts", enabled = false,
                ),
            )
            return base + regional + optional
        }

        val DefaultFilterLists: List<FilterList> by lazy { defaultFilterLists(Locale.getDefault()) }

        private fun encodeShortcuts(list: List<Shortcut>) = JSONArray().also { arr ->
            list.forEach {
                arr.put(
                    JSONObject().put("id", it.id).put("t", it.title).put("u", it.url)
                        .put("s", it.shape).put("c", it.color).put("i", it.icon),
                )
            }
        }.toString()

        private fun decodeShortcuts(json: String): List<Shortcut> = runCatching {
            val arr = JSONArray(json)
            List(arr.length()) {
                val o = arr.getJSONObject(it)
                Shortcut(o.getString("id"), o.getString("t"), o.getString("u"), o.optInt("s"), o.optInt("c"), o.optString("i", "auto"))
            }
        }.getOrDefault(DefaultShortcuts)

        private fun encodeEngines(list: List<SearchEngine>) = JSONArray().also { arr ->
            list.forEach {
                arr.put(JSONObject().put("id", it.id).put("n", it.name).put("s", it.searchUrl).put("g", it.suggestUrl ?: ""))
            }
        }.toString()

        private fun decodeEngines(json: String): List<SearchEngine> = runCatching {
            val arr = JSONArray(json)
            List(arr.length()) {
                val o = arr.getJSONObject(it)
                SearchEngine(o.getString("id"), o.getString("n"), o.getString("s"), o.optString("g").ifBlank { null })
            }
        }.getOrDefault(emptyList())

        private fun encodeFilterLists(list: List<FilterList>) = JSONArray().also { arr ->
            list.forEach {
                arr.put(JSONObject().put("id", it.id).put("n", it.name).put("u", it.url).put("e", it.enabled).put("b", it.builtIn).put("t", it.tracker))
            }
        }.toString()

        private fun decodeFilterLists(json: String, seen: Set<String>?): List<FilterList> = runCatching {
            val arr = JSONArray(json)
            val saved = List(arr.length()) {
                val o = arr.getJSONObject(it)
                FilterList(o.getString("id"), o.getString("n"), o.getString("u"), o.optBoolean("e", true), o.optBoolean("b"), o.optBoolean("t"))
            }
            mergeDefaults(saved, seen)
        }.getOrDefault(DefaultFilterLists)

        /**
         * Lists shipped after the user's settings were written are added, keeping their default state. Older settings
         * have no record, but their decoder already re-added every default, so all count as seen.
         */
        internal fun mergeDefaults(
            saved: List<FilterList>, seen: Set<String>?, defaults: List<FilterList> = DefaultFilterLists,
        ): List<FilterList> {
            val known = seen ?: defaults.map { it.id }.toSet()
            return saved + defaults.filter { d -> d.id !in known && saved.none { it.id == d.id || it.url == d.url } }
        }

        /**
         * The record only grows. Every write stores the defaults of the current language, so replacing the record
         * would forget a list the user removed and the decoder would add it back after a language change.
         */
        internal fun seenDefaults(
            previous: Set<String>?, defaults: List<FilterList> = DefaultFilterLists,
        ): Set<String> = previous.orEmpty() + defaults.map { it.id }

        internal fun encodeDataTypes(types: Set<DataType>): String =
            DataType.entries.filter { it in types && it != DataType.PASSWORDS }.joinToString(",") { it.name }

        internal fun decodeDataTypes(raw: String): Set<DataType> =
            raw.split(',').mapNotNullTo(mutableSetOf()) { name ->
                DataType.entries.firstOrNull { it.name == name && it != DataType.PASSWORDS }
            }
    }
}
