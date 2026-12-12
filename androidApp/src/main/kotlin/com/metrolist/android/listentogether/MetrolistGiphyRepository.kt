package com.metrolist.android.listentogether

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

data class MetrolistGiphyItem(
    val id: String,
    val previewUrl: String,
    val title: String,
)

/** Direct-to-GIPHY client with a bounded in-memory cache for resolved media URLs. */
class MetrolistGiphyRepository {
    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    private val cacheLock = Any()
    private val mediaUrlCache =
        object : LinkedHashMap<String, Pair<String, Long>>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Pair<String, Long>>?,
            ): Boolean = size > 300
        }

    fun search(apiKey: String, query: String, stickers: Boolean): List<MetrolistGiphyItem> {
        require(apiKey.isNotBlank()) { "Add your GIPHY API key first." }
        require(query.length <= 50) { "Search must be at most 50 characters." }
        val kind = if (stickers) "stickers" else "gifs"
        val operation = if (query.isBlank()) "trending" else "search"
        val endpoint = "https://api.giphy.com/v1/$kind/$operation"
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("api_key", apiKey.trim())
            .apply { if (query.isNotBlank()) addQueryParameter("q", query.trim()) }
            .addQueryParameter("limit", "24")
            .addQueryParameter("rating", "g")
            .build()
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("GIPHY search failed (${response.code}). Check the API key or try again later.")
            val root = JSONObject(raw)
            val data = root.optJSONArray("data") ?: return emptyList()
            return buildList {
                for (index in 0 until data.length()) {
                    val item = data.optJSONObject(index) ?: continue
                    val images = item.optJSONObject("images") ?: continue
                    val preview = images.optJSONObject("fixed_width")?.optString("url").orEmpty()
                    if (preview.startsWith("https://")) {
                        add(MetrolistGiphyItem(
                            id = item.optString("id"),
                            previewUrl = preview,
                            title = item.optString("title").ifBlank { if (stickers) "GIPHY sticker" else "GIPHY GIF" },
                        ))
                    }
                }
            }
        }
    }
    fun getMediaUrl(apiKey: String, giphyId: String, stickers: Boolean = false): String {
        require(apiKey.isNotBlank()) { "Add your GIPHY API key first." }
        require(giphyId.matches(Regex("[A-Za-z0-9]{3,80}"))) { "Invalid GIPHY content ID." }

        val mediaKind = if (stickers) "stickers" else "gifs"
        val cacheKey = "$mediaKind:$giphyId"
        val now = System.nanoTime()

        synchronized(cacheLock) {
            val cached = mediaUrlCache[cacheKey]
            if (cached != null && cached.second > now) return cached.first
            mediaUrlCache.remove(cacheKey)
        }

        val url = "https://api.giphy.com/v1/$mediaKind/$giphyId".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", apiKey.trim())
            .addQueryParameter("rating", "g")
            .build()
        val request = Request.Builder().url(url).get().build()

        val mediaUrl = client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("GIPHY couldn't load this item (${response.code}).")
            val data = JSONObject(raw).optJSONObject("data") ?: error("GIPHY item is unavailable.")
            val resolved = data.optJSONObject("images")?.optJSONObject("original")?.optString("url").orEmpty()
            require(resolved.startsWith("https://") && java.net.URI(resolved).host?.endsWith(".giphy.com") == true) {
                "GIPHY returned an invalid media URL."
            }
            resolved
        }

        // GIPHY media URLs are reusable; expire cached entries after six hours.
        val expiresAt = System.nanoTime() + 6L * 60L * 60L * 1_000_000_000L
        synchronized(cacheLock) {
            mediaUrlCache[cacheKey] = mediaUrl to expiresAt
        }
        return mediaUrl
    }

}
