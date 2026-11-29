package com.mwalczak.player.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SavedSearchesTest {

    @Test
    fun `a search is kept once, however it is typed, and can be forgotten`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = LibraryStore(ApplicationProvider.getApplicationContext<Context>(), scope)
        store.toggleSavedSearch("  tnt   sport ")
        assertEquals(listOf("tnt sport"), store.library.value.savedSearches)
        assertTrue(store.library.value.isSavedSearch("TNT Sport"))
        assertTrue(store.library.value.isSavedSearch("sport tnt"))
        assertFalse(store.library.value.isSavedSearch("tnt"))

        store.toggleSavedSearch("polsat")
        store.toggleSavedSearch("   ")
        assertEquals(listOf("tnt sport", "polsat"), store.library.value.savedSearches)

        // Toggling it again (from its bookmark) forgets it.
        store.toggleSavedSearch("TNT SPORT")
        assertEquals(listOf("polsat"), store.library.value.savedSearches)
        scope.cancel()
    }

    @Test
    fun `saved searches from another device are added, not doubled`() {
        val merged = Libraries.merge(Library(savedSearches = listOf("tnt sport")), Library(savedSearches = listOf("TNT Sport", "eleven")))
        assertEquals(listOf("tnt sport", "eleven"), merged.savedSearches)
    }

    @Test
    fun `a saved search finds channels in any word order`() {
        val catalog = Catalog(
            listOf(Category("1", "Sport")),
            listOf(Channel(1, "UK: TNT Sports 1 HD", categoryId = "1"), Channel(2, "Sport TNT 2", categoryId = "1"), Channel(3, "Eurosport", categoryId = "1")),
            0,
        )
        assertEquals(listOf(1, 2), catalog.search("tnt sport", limit = Int.MAX_VALUE).map { it.streamId })
    }
}
