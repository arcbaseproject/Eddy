package app.eddy.browser

import app.eddy.browser.data.models.FilterList
import app.eddy.browser.data.preferences.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * A default list reaches an install once. Lists shipped by a later version still arrive, while a list the user removed
 * stays away, also when the language and with it the set of default lists changes.
 */
class FilterListMigrationTest {

    private val french = SettingsStore.defaultFilterLists(Locale.FRANCE)
    private val english = SettingsStore.defaultFilterLists(Locale.US)

    private fun regionalIds(lists: List<FilterList>) = lists.filter { it.id.startsWith("easylist-") }.map { it.id }

    @Test fun regionalListArrivesForInstallsThatRecordedTheOldDefaults() {
        // An install from before the regional lists shipped knows every default it then had and recorded them as seen.
        val seen = english.map { it.id }.toSet()
        assertEquals(listOf("easylist-fr"), regionalIds(SettingsStore.mergeDefaults(english, seen, french)))
    }

    @Test fun savedListsAreNotAddedTwice() {
        // Everything the French defaults hold is already saved, so a merge must not duplicate a single list.
        val seen = english.map { it.id }.toSet()
        assertEquals(french.size, SettingsStore.mergeDefaults(french, seen, french).size)
    }

    @Test fun removedRegionalListStaysRemovedAfterLanguageChange() {
        // A French install removes Liste FR, and every settings write records the defaults of the current language ...
        val saved = french.filterNot { it.id == "easylist-fr" }
        val seenAfterDelete = SettingsStore.seenDefaults(null, french)
        // ... before the language switches to English and the next write happens.
        val seenAfterSwitch = SettingsStore.seenDefaults(seenAfterDelete, english)
        assertEquals(emptyList<String>(), regionalIds(SettingsStore.mergeDefaults(saved, seenAfterSwitch, french)))
    }

    @Test fun noRecordCountsEveryDefaultAsSeen() {
        // Settings written before the record existed count as having seen every default, so a regional list added
        // later never reaches those installs. This pins today's behaviour, not the behaviour we want.
        assertEquals(emptyList<String>(), regionalIds(SettingsStore.mergeDefaults(english, null, french)))
    }
}
