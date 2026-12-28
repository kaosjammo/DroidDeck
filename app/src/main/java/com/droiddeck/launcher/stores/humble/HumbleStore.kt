package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreFront
import com.droiddeck.launcher.stores.StoreShelves
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject
import java.net.URI
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** The Humble Store's DRM-free games, from the store's own search, for the Stores tab's shelves and search. */
internal object HumbleStore {
    private const val PRODUCT = "product"
    private const val GAME_PRODUCT = "storefront-game-product"
    private const val STORE_URL_PREFIX = "store_url_"
    private const val NEGATIVE_PREFIX = "404|"
    private const val NEGATIVE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val RESOLVE_HITS = 20
    private val VALID_SLUG = Regex("^[A-Za-z0-9._-]+$")

    private var front: StoreFront? = null

    fun front(context: Context): StoreFront = synchronized(this) {
        val app = context.applicationContext
        front ?: StoreFront(Store.HUMBLE, { HumblePrefs.get(app) }, { fetch(app) }).also { front = it }
    }

    private fun fetch(app: Context): StoreFront.Catalog {
        fun shelf(sort: String) = HumbleApi.search(app, "", 1, sort)?.products.orEmpty().mapNotNull(::item)
        val newest = shelf("newest")
        val deals = shelf("top-discounts").filter { it.isDiscounted }
        val trending = shelf("bestselling")
        val free = shelf("price").filter { it.isFree }
        return StoreFront.Catalog(StoreShelves(newest, deals, free, trending, art = trending.mapNotNull { it.imageUrl }.take(8)))
    }

    fun search(context: Context, query: String): List<CatalogItem> {
        val out = ArrayList<CatalogItem>()
        for (page in 1..2) {
            val result = HumbleApi.search(context.applicationContext, query, page) ?: break
            out += result.products.mapNotNull(::item)
            if (page >= result.totalPages) break
        }
        StoresState.logLine("Humble search: \"$query\" returned ${out.size} games")
        return out.distinctBy { it.id }
    }

    internal fun productUrl(rawUrl: String?, slug: String): String {
        val raw = rawUrl?.trim().orEmpty()
        if (raw.isEmpty()) return "${HumbleApi.STORE}/$slug"
        val candidate = if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
            raw
        } else {
            "${HumbleApi.SITE}/${raw.trimStart('/')}"
        }
        return canonicalStoreUrl(candidate) ?: "${HumbleApi.STORE}/$slug"
    }

    internal fun canonicalStoreUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host != "www.humblebundle.com" && host != "humblebundle.com") return null
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        if (segments.size != 2 || !segments[0].equals("store", ignoreCase = true)) return null
        val slug = segments[1]
        if (slug == "." || slug == ".." || slug.equals("search", ignoreCase = true) || !VALID_SLUG.matches(slug)) return null
        return "${HumbleApi.STORE}/$slug"
    }

    private fun isNegativelyCached(raw: String?, now: Long): Boolean {
        if (raw == null || !raw.startsWith(NEGATIVE_PREFIX)) return false
        val at = raw.removePrefix(NEGATIVE_PREFIX).toLongOrNull() ?: return false
        return now - at in 0 until NEGATIVE_TTL_MS
    }

    private fun matchStoreUrl(candidates: List<CatalogItem>, titleKey: String): String? {
        val matches = candidates.mapNotNull { c ->
            if (StoreFront.titleKey(c.title) != titleKey) return@mapNotNull null
            val url = canonicalStoreUrl(c.storeUrl) ?: return@mapNotNull null
            c to url
        }
        if (matches.isEmpty()) return null
        val expectedSlug = titleKey.replace(' ', '-')
        return matches.firstOrNull { it.first.extra["slug"].equals(expectedSlug, ignoreCase = true) }?.second
            ?: matches.first().second
    }

    internal fun cachedStoreUrlLookup(context: Context): (String) -> String? =
        cachedStoreUrlLookup(context, front(context))

    internal fun cachedStoreUrlLookup(context: Context, catalog: StoreFront): (String) -> String? {
        val grouped = LinkedHashMap<String, MutableList<CatalogItem>>()
        for (card in catalog.everything()) {
            val key = StoreFront.titleKey(card.title)
            if (key.isNotEmpty() && canonicalStoreUrl(card.storeUrl) != null) {
                grouped.getOrPut(key) { ArrayList() }.add(card)
            }
        }
        val byTitle = grouped.mapValues { (key, candidates) -> matchStoreUrl(candidates, key) }
        val prefs = HumblePrefs.get(context)
        return { title ->
            val key = StoreFront.titleKey(title)
            if (key.isEmpty()) null
            else byTitle[key] ?: canonicalStoreUrl(prefs.getString("$STORE_URL_PREFIX$key", null))
        }
    }

    fun resolveStoreUrl(context: Context, item: CatalogItem): String? =
        resolveStoreUrl(context, item, front(context))

    internal fun resolveStoreUrl(
        context: Context,
        item: CatalogItem,
        catalog: StoreFront,
        search: (String) -> List<CatalogItem>? = { query ->
            // Bundle-owned games are often listed on the Humble Store only as Steam keys, not DRM-free downloads.
            HumbleApi.search(context.applicationContext, query, page = 1, drmFree = false, perPage = RESOLVE_HITS)
                ?.products?.mapNotNull(::item)
        },
        now: () -> Long = System::currentTimeMillis,
    ): String? {
        canonicalStoreUrl(item.storeUrl)?.let { return it }
        val titleKey = StoreFront.titleKey(item.title).ifEmpty { return null }
        val prefs = HumblePrefs.get(context)
        val prefKey = "$STORE_URL_PREFIX$titleKey"
        matchStoreUrl(catalog.everything(), titleKey)?.let { url ->
            prefs.edit().putString(prefKey, url).apply()
            return url
        }
        val cached = prefs.getString(prefKey, null)
        canonicalStoreUrl(cached)?.let { return it }
        val ts = now()
        if (isNegativelyCached(cached, ts)) return null
        val results = search(item.title) ?: return null
        val resolved = matchStoreUrl(results, titleKey)
        if (resolved != null) {
            prefs.edit().putString(prefKey, resolved).apply()
            return resolved
        }
        if (canonicalStoreUrl(prefs.getString(prefKey, null)) == null) {
            prefs.edit().putString(prefKey, "$NEGATIVE_PREFIX$ts").apply()
        }
        return null
    }

    fun item(p: JSONObject): CatalogItem? {
        if (p.optString("productType").let { it.isNotEmpty() && it != GAME_PRODUCT }) return null
        val slug = p.optString("slug").ifBlank { p.optString("productKey") }.ifBlank { return null }
        val title = p.optString("title").trim().ifBlank { return null }
        val price = p.optJSONObject("displayPrice")
        val current = price?.optJSONObject("currentPrice")
        val base = price?.optJSONObject("basePrice")
        val cents = current?.optLong("centAmount", -1L) ?: -1L
        val baseCents = base?.optLong("centAmount", -1L) ?: -1L
        val discount = if (cents >= 0 && baseCents > cents) ((baseCents - cents) * 100 / baseCents).toInt() else 0
        val platforms = strings(p, "platforms").map { HumbleVariant.platform(it) }
        val image = p.optString("titleImageUrl").ifBlank { p.optString("thumbnail") }.takeIf { it.startsWith("https://") }
        return CatalogItem(
            store = Store.HUMBLE, id = "$PRODUCT:$slug", title = title, imageUrl = image,
            tags = platforms.joinToString(","), isFree = cents == 0L, hasPrice = cents >= 0,
            finalPrice = if (cents >= 0) money(cents, current) else "", originalPrice = if (discount > 0) money(baseCents, base) else "",
            discountPercent = discount, storeUrl = productUrl(p.optString("url"), slug),
            releaseDate = p.optString("releaseDate").takeUnless { it == "\$undefined" }.orEmpty(),
            extra = mapOf("slug" to slug, "platforms" to platforms.joinToString(",")),
        )
    }

    fun isProduct(item: CatalogItem): Boolean = item.id.startsWith("$PRODUCT:")

    private fun strings(o: JSONObject, key: String): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    private fun money(cents: Long, price: JSONObject?): String {
        val code = price?.optString("currencyCode").orEmpty().ifBlank { "USD" }
        val digits = price?.optInt("fractionDigits", 2) ?: 2
        return runCatching {
            NumberFormat.getCurrencyInstance(Locale.getDefault()).apply { currency = Currency.getInstance(code) }
                .format(cents / Math.pow(10.0, digits.toDouble()))
        }.getOrDefault("$code ${cents / 100}.${"%02d".format(cents % 100)}")
    }
}
