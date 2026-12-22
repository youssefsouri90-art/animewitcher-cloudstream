package com.animewitcher

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/**
 * AnimeWitcher: the app's own public backend (Algolia search + Firestore data).
 * No third-party API keys are needed. Subtitles are burned into the video.
 */
class AnimeWitcherProvider : MainAPI() {
    override var mainUrl = "https://aw.local"
    override var name = "AnimeWitcher"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    // These identify the AnimeWitcher app's public backend, not a personal account.
    private val project = "animewitcher-1c66d"
    private val fsKey = "AIzaSyAcbWRwfFNnCpoydDXlEALWnM_TYVcJOMU"
    private val algoliaApp = "TVNESH8OZY"
    private val algoliaKey = "54098ae17637c217f486e6165c8a913c"
    private val ua = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- Firestore helpers ----------
    private fun fsValue(v: JSONObject): Any? = when {
        v.has("stringValue") -> v.getString("stringValue")
        v.has("booleanValue") -> v.getBoolean("booleanValue")
        v.has("integerValue") -> v.get("integerValue").toString().toLongOrNull()
        v.has("doubleValue") -> v.getDouble("doubleValue")
        v.has("arrayValue") -> {
            val a = v.getJSONObject("arrayValue").optJSONArray("values")
            if (a == null) emptyList<Any?>() else (0 until a.length()).map { fsValue(a.getJSONObject(it)) }
        }
        v.has("mapValue") -> fsMap(v.getJSONObject("mapValue").optJSONObject("fields"))
        else -> null
    }

    private fun fsMap(fields: JSONObject?): Map<String, Any?> {
        if (fields == null) return emptyMap()
        val out = linkedMapOf<String, Any?>()
        fields.keys().forEach { k -> out[k] = fsValue(fields.getJSONObject(k)) }
        return out
    }

    private suspend fun fsDoc(path: String): Map<String, Any?> {
        val url = "https://firestore.googleapis.com/v1/projects/$project/databases/(default)/documents/$path?key=$fsKey"
        return fsMap(JSONObject(app.get(url, headers = mapOf("User-Agent" to ua)).text).optJSONObject("fields"))
    }

    private fun listOfMaps(v: Any?): List<Map<*, *>> = (v as? List<*>)?.mapNotNull { it as? Map<*, *> } ?: emptyList()

    // ---------- Algolia search ----------
    private suspend fun algolia(query: String, page: Int): List<SearchResponse> {
        val body = JSONObject().put("params", "query=${enc(query)}&hitsPerPage=20&page=$page").toString()
        val text = app.post(
            "https://$algoliaApp-dsn.algolia.net/1/indexes/series/query",
            headers = mapOf(
                "X-Algolia-Application-Id" to algoliaApp,
                "X-Algolia-API-Key" to algoliaKey,
                "User-Agent" to ua
            ),
            requestBody = body.toRequestBody("application/json; charset=UTF-8".toMediaTypeOrNull())
        ).text
        val hits = JSONObject(text).optJSONArray("hits") ?: return emptyList()
        return (0 until hits.length()).mapNotNull { i ->
            val h = hits.getJSONObject(i)
            val id = h.optString("path").substringAfterLast("/").ifBlank { h.optString("objectID") }
            if (id.isBlank()) return@mapNotNull null
            newAnimeSearchResponse(h.optString("name").ifBlank { id }, "$mainUrl/$id", TvType.Anime) {
                posterUrl = h.optJSONObject("poster")?.optString("large")?.ifBlank { null }
                    ?: h.optString("poster_uri").ifBlank { null }
            }
        }
    }

    override val mainPage = mainPageOf("" to "AnimeWitcher")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val list = algolia("", page - 1)
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty() && page < 25)
    }

    override suspend fun search(query: String): List<SearchResponse> = algolia(query, 0)

    // ---------- details and episodes ----------
    override suspend fun load(url: String): LoadResponse {
        val id = url.removePrefix("$mainUrl/").substringBefore("/")
        val doc = fsDoc("anime_list/$id")
        val summary = fsDoc("anime_list/$id/episodes_summery/summery")
        val title = doc["name"]?.toString()?.ifBlank { null } ?: id
        val episodes = listOfMaps(summary["episodes"]).mapNotNull { e ->
            val docId = e["doc_id"]?.toString() ?: return@mapNotNull null
            val num = docId.toIntOrNull() ?: Regex("""\d+""").find(e["name"]?.toString().orEmpty())?.value?.toIntOrNull()
            newEpisode("$mainUrl/$id/$docId") {
                name = e["title_translated"]?.toString()?.ifBlank { null } ?: e["name"]?.toString()
                episode = num
                posterUrl = e["thumb_uri"]?.toString()?.ifBlank { null }
            }
        }
        val poster = doc["poster_uri"]?.toString()?.ifBlank { null }
        val plot = doc["story"]?.toString()?.ifBlank { null }
        val tagList = (doc["tags"] as? List<*>)?.mapNotNull { it?.toString() }
        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.AnimeMovie, "$mainUrl/$id/001") {
                posterUrl = poster; this.plot = plot; tags = tagList
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster; this.plot = plot; tags = tagList
            }
        }
    }

    // ---------- links ----------
    private suspend fun playable(url: String): Boolean = runCatching {
        val r = app.get(url, headers = mapOf("User-Agent" to ua, "Range" to "bytes=0-15"), timeout = 15L)
        val ct = r.headers["content-type"]?.lowercase().orEmpty()
        r.code in 200..299 && (ct.contains("video/") || ct.contains("octet-stream"))
    }.getOrDefault(false)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.removePrefix("$mainUrl/").split("/")
        if (parts.size < 2) return false
        val srv = fsDoc("anime_list/${parts[0]}/episodes/${parts[1]}/servers2/all_servers")
        var found = false

        for (s in listOfMaps(srv["servers"])) {
            if (s["visible"] == false) continue
            val link = s["link"]?.toString() ?: continue
            val label = s["name"]?.toString() ?: "Server"
            val q = s["quality"]?.toString() ?: ""

            val pd = Regex("""pixeldrain\.com/u/([\w-]+)""").find(link)
            if (pd != null) {
                val direct = "https://pixeldrain.com/api/file/${pd.groupValues[1]}"
                if (playable(direct)) {
                    found = true
                    callback(newExtractorLink(name, "$label $q".trim(), direct, ExtractorLinkType.VIDEO) {
                        quality = getQualityFromName(q)
                        headers = mapOf("User-Agent" to ua)
                    })
                }
            } else {
                // Other hosts (Krakenfiles, MediaFire ...) go through CloudStream's own extractors.
                runCatching {
                    loadExtractor(link, mainUrl, subtitleCallback) { found = true; callback(it) }
                }
            }
        }
        return found
    }
}
