package com.droiddeck.launcher.ui

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryDisplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        LibraryDisplay.load(context)
    }

    @Test fun storeNamesDefaultOffAndStayPicked() {
        assertFalse(LibraryDisplay.storeNames)
        LibraryDisplay.toggleStoreNames(context)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.storeNames)
        LibraryDisplay.toggleStoreNames(context)
        LibraryDisplay.load(context)
        assertFalse(LibraryDisplay.storeNames)
    }

    @Test fun titleSizeAndRatingsDefaultOff() {
        assertFalse(LibraryDisplay.title)
        assertFalse(LibraryDisplay.size)
        assertFalse(LibraryDisplay.ratings)
    }

    @Test fun savedChoicesStillLoad() {
        LibraryDisplay.toggleTitle(context)
        LibraryDisplay.toggleSize(context)
        LibraryDisplay.toggleRatings(context)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.title)
        assertTrue(LibraryDisplay.size)
        assertTrue(LibraryDisplay.ratings)
    }

    @Test fun soundtracksFallBackFromARatingSortButGamesKeepIt() {
        assertEquals("metacriticDesc", librarySort("metacriticDesc", ratings = true))
        assertEquals("lastPlayed", librarySort("steamRatingDesc", ratings = false))
        assertEquals("storyAsc", librarySort("storyAsc", ratings = true))
        assertEquals("storyDesc", librarySort("storyDesc", ratings = true))
        assertEquals("lastPlayed", librarySort("storyAsc", ratings = false))
        assertEquals("lastPlayed", librarySort("storyDesc", ratings = false))
        assertEquals("titleAsc", librarySort("titleAsc", ratings = false))
    }

    @Test fun soundtrackSortMenuHidesGameOnlySorts() {
        val gameSorts = librarySortOptions(ratings = true)
        val soundtrackSorts = librarySortOptions(ratings = false)
        assertTrue("storyAsc" in gameSorts)
        assertTrue("storyDesc" in gameSorts)
        assertFalse("storyAsc" in soundtrackSorts)
        assertFalse("storyDesc" in soundtrackSorts)
        assertFalse("metacriticDesc" in soundtrackSorts)
        assertFalse("steamRatingDesc" in soundtrackSorts)
    }

    @Test fun storesSortPersistsStorySortsAndRejectsUnknown() {
        com.droiddeck.launcher.session.SessionPrefs.setStoresSort(context, "storyAsc")
        assertEquals("storyAsc", com.droiddeck.launcher.session.SessionPrefs.storesSort(context))
        com.droiddeck.launcher.session.SessionPrefs.setStoresSort(context, "storyDesc")
        assertEquals("storyDesc", com.droiddeck.launcher.session.SessionPrefs.storesSort(context))
        com.droiddeck.launcher.session.SessionPrefs.setStoresSort(context, "notASort")
        assertEquals("lastPlayed", com.droiddeck.launcher.session.SessionPrefs.storesSort(context))
    }
}
