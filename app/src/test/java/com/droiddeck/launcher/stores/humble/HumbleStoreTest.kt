package com.droiddeck.launcher.stores.humble

import android.app.Application
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreFront
import com.droiddeck.launcher.stores.StoreShelves
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class HumbleStoreTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() {
        HumblePrefs.get(app).edit().clear().commit()
    }

    private fun emptyCatalog(key: String = "test_empty") = StoreFront(
        Store.HUMBLE,
        { HumblePrefs.get(app) },
        { StoreFront.Catalog(StoreShelves(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())) },
        key = key,
    )

    private fun shelfCatalog(vararg items: CatalogItem, key: String = "test_shelf"): StoreFront {
        val front = StoreFront(
            Store.HUMBLE,
            { HumblePrefs.get(app) },
            { StoreFront.Catalog(StoreShelves(items.toList(), emptyList(), emptyList(), emptyList(), emptyList())) },
            key = key,
        )
        front.shelves(force = true)
        return front
    }

    private fun product(slug: String, title: String, url: String = "/store/$slug") = CatalogItem(
        store = Store.HUMBLE,
        id = "product:$slug",
        title = title,
        imageUrl = null,
        storeUrl = HumbleStore.productUrl(url, slug),
        extra = mapOf("slug" to slug),
    )

    @Test fun canonicalStoreUrlAcceptsStorePagesAndRejectsLibraryAndUnsafeUrls() {
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.canonicalStoreUrl("https://www.humblebundle.com/store/psychonauts"))
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.canonicalStoreUrl("https://humblebundle.com/store/psychonauts/?partner=abc"))
        assertEquals(
            "https://www.humblebundle.com/store/machinarium-collectors-edition",
            HumbleStore.canonicalStoreUrl("https://www.humblebundle.com/store/machinarium-collectors-edition"),
        )
        for (bad in listOf(
            null,
            "",
            "http://www.humblebundle.com/store/psychonauts",
            "https://www.humblebundle.com/home/library",
            "https://www.humblebundle.com/home/library/content/guid-123",
            "https://www.humblebundle.com/store",
            "https://www.humblebundle.com/store/",
            "https://www.humblebundle.com/store/search?search=psychonauts",
            "https://www.humblebundle.com/store/promo/summer",
            "https://www.humblebundle.com/store/..",
            "https://www.humblebundle.com/store/a%2fb",
            "https://evil.example/store/psychonauts",
        )) {
            assertNull("Expected rejection for: $bad", HumbleStore.canonicalStoreUrl(bad))
        }
    }

    @Test fun productUrlNormalizesRelativeAndAbsoluteUrls() {
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.productUrl("/store/psychonauts", "psychonauts"))
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.productUrl("store/psychonauts", "psychonauts"))
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.productUrl("", "psychonauts"))
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.productUrl("https://www.humblebundle.com/store/psychonauts", "psychonauts"))
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.productUrl("https://evil.example/store/psychonauts", "psychonauts"))
    }

    @Test fun cachedStoreUrlLookupUsesSameSlugTieBreakAsResolver() {
        val catalog = shelfCatalog(
            product("hollow-knight-deluxe", "Hollow Knight"),
            product("hollow-knight", "Hollow Knight"),
        )
        val lookup = HumbleStore.cachedStoreUrlLookup(app, catalog)
        assertEquals("https://www.humblebundle.com/store/hollow-knight", lookup("Hollow Knight"))
    }

    @Test fun resolveStoreUrlUsesCachedShelvesWithoutSearching() {
        val catalog = shelfCatalog(product("psychonauts", "Psychonauts"))
        var searched = 0
        val libItem = CatalogItem(Store.HUMBLE, "c1", "Psychonauts", null, owned = true, storeUrl = "${HumbleApi.LIBRARY}/content/guid-1")

        val url = HumbleStore.resolveStoreUrl(app, libItem, catalog, search = { searched++; emptyList() })
        assertEquals("https://www.humblebundle.com/store/psychonauts", url)
        assertEquals(0, searched)
        assertEquals("https://www.humblebundle.com/store/psychonauts", HumbleStore.cachedStoreUrlLookup(app)("Psychonauts"))
    }

    @Test fun resolveStoreUrlSearchesPicksExactMatchAndCachesResult() {
        val catalog = emptyCatalog()
        var searched = 0
        val libItem = CatalogItem(Store.HUMBLE, "c2", "Hollow Knight", null, owned = true, storeUrl = "${HumbleApi.LIBRARY}/content/guid-2")

        val url = HumbleStore.resolveStoreUrl(
            app,
            libItem,
            catalog,
            search = {
                searched++
                listOf(
                    product("hollow-knight-official-soundtrack", "Hollow Knight - Official Soundtrack"),
                    product("hollow-knight-silksong", "Hollow Knight: Silksong"),
                    product("hollow-knight", "Hollow Knight"),
                )
            },
        )
        assertEquals("https://www.humblebundle.com/store/hollow-knight", url)
        assertEquals(1, searched)

        val cached = HumbleStore.resolveStoreUrl(app, libItem, catalog, search = { searched++; emptyList() })
        assertEquals("https://www.humblebundle.com/store/hollow-knight", cached)
        assertEquals(1, searched)
    }

    @Test fun resolveStoreUrlAcceptsCanonicalSlugThatDiffersFromTitle() {
        val catalog = emptyCatalog()
        val libItem = CatalogItem(Store.HUMBLE, "c3", "Machinarium", null, owned = true, storeUrl = "${HumbleApi.LIBRARY}/content/guid-3")

        val url = HumbleStore.resolveStoreUrl(
            app,
            libItem,
            catalog,
            search = { listOf(product("machinarium-collectors-edition", "Machinarium")) },
        )
        assertEquals("https://www.humblebundle.com/store/machinarium-collectors-edition", url)
    }

    @Test fun resolveStoreUrlNegativelyCachesConfirmedMissAndExpiresAfterTtl() {
        val catalog = emptyCatalog()
        var searched = 0
        var clock = 1_000_000L
        val libItem = CatalogItem(Store.HUMBLE, "c4", "World of Goo", null, owned = true, storeUrl = "${HumbleApi.LIBRARY}/content/guid-4")

        assertNull(
            HumbleStore.resolveStoreUrl(
                app, libItem, catalog,
                search = { searched++; listOf(product("world-of-goo-2", "World of Goo 2")) },
                now = { clock },
            ),
        )
        assertEquals(1, searched)

        clock += 60_000L
        assertNull(
            HumbleStore.resolveStoreUrl(
                app, libItem, catalog,
                search = { searched++; listOf(product("world-of-goo", "World of Goo")) },
                now = { clock },
            ),
        )
        assertEquals(1, searched)

        clock += 24L * 60L * 60L * 1000L
        assertEquals(
            "https://www.humblebundle.com/store/world-of-goo",
            HumbleStore.resolveStoreUrl(
                app, libItem, catalog,
                search = { searched++; listOf(product("world-of-goo", "World of Goo")) },
                now = { clock },
            ),
        )
        assertEquals(2, searched)
    }

    @Test fun resolveStoreUrlDoesNotNegativelyCacheSearchFailure() {
        val catalog = emptyCatalog()
        var searched = 0
        val libItem = CatalogItem(Store.HUMBLE, "c5", "Psychonauts", null, owned = true, storeUrl = "${HumbleApi.LIBRARY}/content/guid-5")

        assertNull(HumbleStore.resolveStoreUrl(app, libItem, catalog, search = { searched++; null }))
        assertEquals(1, searched)

        assertEquals(
            "https://www.humblebundle.com/store/psychonauts",
            HumbleStore.resolveStoreUrl(app, libItem, catalog, search = { searched++; listOf(product("psychonauts", "Psychonauts")) }),
        )
        assertEquals(2, searched)
    }

    @Test fun humbleLibraryItemUsesCachedCanonicalStoreUrlWhenKnown() {
        val entry = HumbleEntry.from(
            JSONObject().put("id", "guid-p").put("contentId", "c-p").put("title", "Psychonauts")
                .put("deliveryMethods", JSONArray().put("download")),
        )!!
        val variant = HumbleVariant("v", "k", "windows", listOf(HumbleFile("Download", 10, "md5", "psychonauts.zip")))
        val cached = HumbleLibrary.Cached(1L, listOf(variant), "", "")

        val fallback = HumbleLibrary.item(entry, cached)!!
        assertEquals("${HumbleApi.LIBRARY}/content/guid-p", fallback.storeUrl)

        val resolved = HumbleLibrary.item(entry, cached, "https://www.humblebundle.com/store/psychonauts")!!
        assertEquals("https://www.humblebundle.com/store/psychonauts", resolved.storeUrl)

        val rejected = HumbleLibrary.item(entry, cached, "https://www.humblebundle.com/store/search?search=psychonauts")!!
        assertEquals("${HumbleApi.LIBRARY}/content/guid-p", rejected.storeUrl)
    }
}
