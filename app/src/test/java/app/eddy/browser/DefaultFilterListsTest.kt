package app.eddy.browser

import app.eddy.browser.data.preferences.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The empty-slot list ships inside the APK, so hiding the leftover boxes needs no download. */
class DefaultFilterListsTest {

    @Test fun emptySlotsListShipsWithEddy() {
        val slots = SettingsStore.DefaultFilterLists.single { it.id == "builtin-empty-slots" }
        assertTrue(slots.enabled)
        assertTrue(slots.builtIn)
        assertEquals("asset://filters/eddy-empty-slots.txt", slots.url)
    }

    @Test fun keepsTheExistingDefaults() {
        assertEquals(
            listOf(
                "builtin-ads", "builtin-trackers", "builtin-empty-slots", "easylist", "easyprivacy",
                "adguard-dns", "hagezi-popups", "pgl", "stevenblack",
            ),
            SettingsStore.DefaultFilterLists.map { it.id },
        )
    }
}
