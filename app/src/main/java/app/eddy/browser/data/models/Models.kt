package app.eddy.browser.data.models

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class ToolbarPosition { BOTTOM, TOP }
enum class CookieMode { ALLOW_ALL, BLOCK_THIRD_PARTY, BLOCK_ALL }
enum class DataType { HISTORY, COOKIES, CACHE, DOWNLOADS, SITE_SETTINGS, PASSWORDS }

/** Default types preselected for one-off manual clearing. */
val DefaultManualClearTypes: Set<DataType> = setOf(DataType.HISTORY, DataType.CACHE)

/** Default types cleared when "Clear when I leave" is enabled (and for the [ProtectionLevel.STRICT] preset). */
val DefaultClearOnExitTypes: Set<DataType> = setOf(DataType.HISTORY, DataType.COOKIES, DataType.CACHE)

/** Presets over the privacy switches. The level is derived, never stored: any other mix of switches reads as CUSTOM. */
enum class ProtectionLevel {
    BALANCED, STRICT, CUSTOM;

    fun applyTo(s: Settings): Settings = if (this == CUSTOM) s else s.copy(
        adBlock = true, trackerProtection = true, doNotTrack = true, httpsOnly = true,
        cookieMode = CookieMode.BLOCK_THIRD_PARTY, clearOnExit = this == STRICT,
        clearOnExitTypes = if (this == STRICT) DefaultClearOnExitTypes else s.clearOnExitTypes,
    )

    companion object {
        fun of(s: Settings) = entries.firstOrNull { it != CUSTOM && it.applyTo(s) == s } ?: CUSTOM
    }
}
enum class HomepageMode { HOME, CUSTOM }
enum class ExternalLinks { ASK, ALWAYS, NEVER }
enum class TabLayout { GRID, LIST, COMPACT }
enum class MotionPref { FULL, REDUCED }
enum class HomeDensity { COMFORTABLE, COMPACT }
enum class ShortcutStyle { MIXED, SQUIRCLE, CIRCLE, FLOWER }

/** DNS over HTTPS servers with a JSON API, addressed by IP so finding them needs no DNS. A null [url] means Android's DNS. */
enum class DnsServer(val label: String, val url: String?) {
    SYSTEM("", null),
    CLOUDFLARE("Cloudflare (1.1.1.1)", "https://1.1.1.1/dns-query"),
    GOOGLE("Google (8.8.8.8)", "https://8.8.8.8/resolve"),
    ADGUARD("AdGuard (94.140.14.14)", "https://94.140.14.14/resolve"),
}
enum class DownloadLocation { DOWNLOADS, EDDY_FOLDER }
enum class CloseTabBehavior { ADJACENT, RECENT }
enum class UserAgentMode { DEFAULT, DESKTOP, CUSTOM }

/** [searchUrl] and [suggestUrl] contain a single `%s` placeholder for the URL-encoded query. */
data class SearchEngine(
    val id: String,
    val name: String,
    val searchUrl: String,
    val suggestUrl: String? = null,
    val builtIn: Boolean = false,
)

data class Shortcut(
    val id: String,
    val title: String,
    val url: String,
    val shape: Int = 0,
    val color: Int = 0,
    /** "auto" = favicon or initial, otherwise a key of [app.eddy.browser.ui.components.ShortcutIcons]. */
    val icon: String = "auto",
)

data class FilterList(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val builtIn: Boolean = false,
    /** Tracker lists follow the "Tracker protection" switch, others follow "Ad blocking". */
    val tracker: Boolean = false,
)

data class Settings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val amoled: Boolean = false,
    val dynamicColor: Boolean = true,
    val palette: Int = 0,
    val hiddenMenuItems: Set<String> = emptySet(),
    /** Menu item names in the order the user dragged them into; items missing from it keep their built-in place. */
    val menuOrder: List<String> = emptyList(),
    /** Keep the full toolbar on screen while scrolling instead of shrinking it to the address pill. */
    val keepToolbar: Boolean = false,
    /** Hide the toolbar entirely while scrolling, without leaving the address pill. [keepToolbar] wins over it. */
    val hideToolbar: Boolean = false,
    val showBackButton: Boolean = true,
    val showNewTabButton: Boolean = true,
    val showBlockingBadge: Boolean = false,
    val menuHalfHeight: Boolean = false,
    val toolbarPosition: ToolbarPosition = ToolbarPosition.BOTTOM,
    val homeDensity: HomeDensity = HomeDensity.COMFORTABLE,
    val motion: MotionPref = MotionPref.FULL,
    val shortcutStyle: ShortcutStyle = ShortcutStyle.MIXED,
    /** Start-page composition. */
    val homeShowTitle: Boolean = true,
    val homeShowSearch: Boolean = true,
    val homeShowShortcuts: Boolean = true,
    val homeShowFrequent: Boolean = true,
    val homeShowRecent: Boolean = true,
    val homeShowBackground: Boolean = true,
    /** 0 follows the screen width. */
    val homeColumns: Int = 0,
    val hapticsEnabled: Boolean = true,
    val searchEngineId: String = "duckduckgo",
    val customEngines: List<SearchEngine> = emptyList(),
    val searxngInstance: String = "https://searx.be",
    val searchSuggestions: Boolean = true,
    val clipboardSuggestions: Boolean = true,
    val homepageMode: HomepageMode = HomepageMode.HOME,
    val homepageUrl: String = "",
    val externalLinks: ExternalLinks = ExternalLinks.ASK,
    val downloadLocation: DownloadLocation = DownloadLocation.DOWNLOADS,
    /** Hands http(s) downloads to another app chosen by the user instead of downloading them here. */
    val externalDownloads: Boolean = false,
    val adBlock: Boolean = true,
    val trackerProtection: Boolean = true,
    val filterLists: List<FilterList> = emptyList(),
    val filterListsUpdatedAt: Long = 0L,
    val cookieMode: CookieMode = CookieMode.BLOCK_THIRD_PARTY,
    val javascript: Boolean = true,
    val doNotTrack: Boolean = true,
    /** Upgrades http:// pages to https:// and shows a warning when the secure version does not load. */
    val httpsOnly: Boolean = true,
    val dnsServer: DnsServer = DnsServer.SYSTEM,
    /** Clears the selected [clearOnExitTypes] when the app is swiped away or its process ends. */
    val clearOnExit: Boolean = false,
    val clearOnExitTypes: Set<DataType> = DefaultClearOnExitTypes,
    val onboardingCompleted: Boolean = false,
    /** versionCode whose changelog was last shown; a lower value means the app was updated since. */
    val changelogSeen: Int = 0,
    val savePasswords: Boolean = true,
    val autofillPasswords: Boolean = true,
    val restoreTabs: Boolean = true,
    /** Opens new tabs, links from other apps, the widget's search and each app start in an incognito tab, like Cromite. */
    val alwaysIncognito: Boolean = false,
    /** Lets screenshots, screen recording and the recents thumbnail show incognito tabs. */
    val incognitoScreenshots: Boolean = false,
    /** Whether a tab a page opens (target=_blank, window.open) comes to the front. */
    val switchToNewTabs: Boolean = true,
    val tabLayout: TabLayout = TabLayout.GRID,
    val closeTabBehavior: CloseTabBehavior = CloseTabBehavior.ADJACENT,
    val userAgentMode: UserAgentMode = UserAgentMode.DEFAULT,
    val customUserAgent: String = "",
    val textZoom: Int = 100,
    val darkenPages: Boolean = false,
    val webDebugging: Boolean = false,
    val shortcuts: List<Shortcut> = emptyList(),
) {
    val allEngines: List<SearchEngine>
        get() = SearchEngines.builtIn(searxngInstance) + customEngines

    val searchEngine: SearchEngine
        get() = allEngines.firstOrNull { it.id == searchEngineId } ?: allEngines.first()
}

object SearchEngines {
    fun builtIn(searxngInstance: String): List<SearchEngine> = listOf(
        SearchEngine(
            "duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s",
            "https://duckduckgo.com/ac/?type=list&q=%s", true,
        ),
        SearchEngine(
            "brave", "Brave Search", "https://search.brave.com/search?q=%s",
            "https://search.brave.com/api/suggest?q=%s", true,
        ),
        SearchEngine(
            "startpage", "Startpage", "https://www.startpage.com/do/search?q=%s",
            "https://www.startpage.com/suggestions?q=%s&format=opensearch", true,
        ),
        SearchEngine(
            "google", "Google", "https://www.google.com/search?q=%s",
            "https://suggestqueries.google.com/complete/search?client=firefox&q=%s", true,
        ),
        SearchEngine(
            "bing", "Bing", "https://www.bing.com/search?q=%s",
            "https://api.bing.com/osjson.aspx?query=%s", true,
        ),
        SearchEngine(
            "ecosia", "Ecosia", "https://www.ecosia.org/search?q=%s",
            "https://ac.ecosia.org/?q=%s&type=list", true,
        ),
        SearchEngine(
            "searxng", "SearXNG", searxngInstance.trimEnd('/') + "/search?q=%s", null, true,
        ),
    )
}
