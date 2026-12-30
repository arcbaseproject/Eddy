package app.eddy.browser

import app.eddy.browser.data.preferences.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Each install ships the EasyList supplement for its own language, and nothing else on top of the base lists. */
class DefaultFilterListsTest {

    private fun regionalOn(locale: Locale) =
        SettingsStore.defaultFilterLists(locale).filter { it.id.startsWith("easylist-") }

    @Test fun germanInstallGetsOnlyTheGermanList() {
        val regional = regionalOn(Locale.GERMANY).single()
        assertEquals("easylist-de", regional.id)
        assertEquals("EasyList Germany", regional.name)
        assertEquals("https://easylist.to/easylistgermany/easylistgermany.txt", regional.url)
        assertTrue(regional.enabled)
    }

    @Test fun englishInstallShipsNoRegionalList() {
        assertEquals(emptyList<String>(), regionalOn(Locale.US).map { it.id })
    }

    // The legacy codes (iw, in) only exist in the deprecated constructor, and older Android versions report them.
    @Suppress("DEPRECATION")
    @Test fun everyShippedRegionalListStartsOnForItsOwnLanguage() {
        val expected = mapOf(
            Locale.ITALY to "easylist-it",
            Locale.FRANCE to "easylist-fr",
            Locale("pl", "PL") to "easylist-pl",
            Locale("nl", "NL") to "easylist-nl",
            Locale("pt", "BR") to "easylist-pt",
            Locale("es", "ES") to "easylist-es",
            Locale.SIMPLIFIED_CHINESE to "easylist-cn",
            Locale("cs", "CZ") to "easylist-cz",
            Locale("sk", "SK") to "easylist-cz",
            Locale.KOREA to "easylist-kr",
            Locale("he", "IL") to "easylist-il",
            Locale("iw", "IL") to "easylist-il",
            Locale("lt", "LT") to "easylist-lt",
            Locale("lv", "LV") to "easylist-lv",
            Locale("ro", "RO") to "easylist-ro",
            Locale("ru", "RU") to "easylist-ru",
            Locale("uk", "UA") to "easylist-ru",
            Locale("bg", "BG") to "easylist-bg",
            Locale("vi", "VN") to "easylist-vn",
            Locale("id", "ID") to "easylist-id",
            Locale("in", "ID") to "easylist-id",
            Locale("ar", "EG") to "easylist-ar",
            Locale("da", "DK") to "easylist-no",
            Locale("nb", "NO") to "easylist-no",
            Locale("fi", "FI") to "easylist-no",
            Locale("hi", "IN") to "easylist-in",
            Locale("bn", "IN") to "easylist-in",
            Locale("si", "LK") to "easylist-in",
        )
        // Exactly one list per language, so a language claimed twice would show up here.
        expected.forEach { (locale, id) ->
            assertEquals(locale.toString(), listOf(id), regionalOn(locale).filter { it.enabled }.map { it.id })
        }
    }

    @Test fun keepsThePreviousDefaultsOn() {
        val on = SettingsStore.defaultFilterLists(Locale.US).filter { it.enabled }.map { it.id }
        assertEquals(
            listOf("builtin-ads", "builtin-trackers", "easylist", "easyprivacy", "adguard-dns", "hagezi-popups"),
            on,
        )
    }

    @Test fun listsAreDistinctAndServedOverHttps() {
        val lists = SettingsStore.defaultFilterLists(Locale.GERMANY)
        assertEquals(lists.size, lists.map { it.id }.toSet().size)
        assertEquals(lists.size, lists.map { it.url }.toSet().size)
        lists.filterNot { it.builtIn }.forEach { assertTrue(it.url, it.url.startsWith("https://")) }
    }
}
