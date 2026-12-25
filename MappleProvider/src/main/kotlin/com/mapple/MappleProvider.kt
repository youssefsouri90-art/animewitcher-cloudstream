package com.mapple

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbLink
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Mapple: catalog and metadata come from CloudStream's own TMDB provider (no personal key);
 * this class only resolves the streams and the separate subtitle tracks.
 */
class MappleProvider : TmdbProvider() {
    override var mainUrl = "https://mapple.fun"
    override val apiName = "Mapple"
    override var name = "Mapple"
    override val instantLinkLoading = false
    override val useMetaLoadResponse = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
    private val browser = mapOf(
        "User-Agent" to ua,
        "Accept" to "*/*",
        "Accept-Language" to "en-GB,en-US;q=0.9,en;q=0.8",
        "sec-ch-ua" to "\"Chromium\";v=\"140\", \"Not=A?Brand\";v=\"24\", \"Google Chrome\";v=\"140\"",
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\"",
        "sec-fetch-dest" to "empty",
        "sec-fetch-mode" to "cors",
        "sec-fetch-site" to "same-origin",
        "Origin" to mainUrl
    )
    private val sources = listOf("mapple", "s28", "s25", "s27", "s19", "s16", "s1", "s8", "s2", "s3", "s4", "s9", "s10", "s12", "s6", "s7")

    // Last known id of the site's subtitle action; it changes whenever the site is redeployed,
    // so it is rediscovered from the site's scripts when it stops working.
    @Volatile private var subtitleAction = "408b3c776e981e622e339a1dd7a4372bb6f8295727"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private suspend fun post(path: String, body: JSONObject, cookie: String, referer: String): JSONObject? {
        val r = app.post(
            "$mainUrl$path",
            headers = browser + mapOf("Referer" to referer, "Cookie" to cookie),
            requestBody = body.toString().toRequestBody("application/json".toMediaTypeOrNull()),
            timeout = 20L
        )
        return runCatching { JSONObject(r.text) }.getOrNull()
    }

    // ---------- proof of work (SHA-256, leading zero bits) ----------
    private fun leadingZeroBits(d: ByteArray): Int {
        var c = 0
        for (b in d) {
            val v = b.toInt() and 0xff
            if (v == 0) c += 8 else { c += Integer.numberOfLeadingZeros(v) - 24; break }
        }
        return c
    }

    private suspend fun solvePow(challenge: String, difficulty: Int): Long = withContext(Dispatchers.Default) {
        val md = MessageDigest.getInstance("SHA-256")
        val prefix = challenge.toByteArray()
        var n = 0L
        while (n < 40_000_000L) {
            md.reset(); md.update(prefix)
            if (leadingZeroBits(md.digest(n.toString().toByteArray())) >= difficulty) return@withContext n
            n++
        }
        -1L
    }

    // ---------- one source ----------
    private suspend fun resolveSource(
        src: String, id: Int, type: String, scope: String,
        rt: String, mt: String, cookie: String, referer: String
    ): String? = withTimeoutOrNull(9000) {
        val data = JSONObject().put("mediaId", id).put("mediaType", type).put("tv_slug", scope).put("source", src)
        val prep = post("/api/media/prepare",
            JSONObject().put("data", data).put("endpoint", "stream-encrypted").put("requestToken", rt),
            cookie, referer)
        val url = prep?.optString("url")?.ifBlank { null } ?: return@withTimeoutOrNull null
        val r = app.get("$mainUrl$url&requestToken=${enc(rt)}&token=${enc(mt)}",
            headers = browser + mapOf("Referer" to referer, "Cookie" to cookie), timeout = 20L)
        val su = runCatching { JSONObject(r.text).optJSONObject("data")?.optString("stream_url") }.getOrNull()
        su?.takeIf { it.isNotBlank() && "playback-unavailable" !in it }
    }

    // ---------- subtitles (all languages; the player lists them) ----------
    private suspend fun callSubtitleAction(action: String, page: String, id: Int, tv: Boolean, season: Int?, episode: Int?, cookie: String): List<JSONObject> {
        val arg = JSONObject().put("mediaId", id).put("mediaType", if (tv) "tv" else "movie")
        if (tv) arg.put("season", season ?: 1).put("episode", episode ?: 1)
        val r = app.post(
            "$mainUrl$page",
            headers = browser + mapOf("Accept" to "text/x-component", "Next-Action" to action,
                "Referer" to "$mainUrl$page", "Cookie" to cookie),
            requestBody = JSONArray().put(arg).toString().toRequestBody("text/plain;charset=UTF-8".toMediaTypeOrNull()),
            timeout = 20L
        ).text
        val line = r.lines().firstOrNull { it.startsWith("1:") } ?: return emptyList()
        val arr = runCatching { JSONArray(line.removePrefix("1:").trim()) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { it.optString("url").isNotBlank() }
    }

    private suspend fun discoverAction(html: String): String? {
        val chunks = Regex("/_next/static/[^\"']+\\.js").findAll(html).map { it.value }.distinct().toList()
        val re = Regex("\"([0-9a-f]{40,48})\",[^)]{0,140}\"fetchSubtitlesAction\"")
        for (batch in chunks.chunked(8)) {
            val found = coroutineScope {
                batch.map { c ->
                    async { runCatching { re.find(app.get("$mainUrl$c", headers = mapOf("User-Agent" to ua), timeout = 20L).text)?.groupValues?.get(1) }.getOrNull() }
                }.awaitAll()
            }.firstOrNull { it != null }
            if (found != null) return found
        }
        return null
    }

    private suspend fun loadSubtitles(page: String, html: String, id: Int, tv: Boolean, season: Int?, episode: Int?,
                                      cookie: String, cb: (SubtitleFile) -> Unit) {
        var list = runCatching { callSubtitleAction(subtitleAction, page, id, tv, season, episode, cookie) }.getOrDefault(emptyList())
        if (list.isEmpty()) {
            val fresh = discoverAction(html)
            if (fresh != null && fresh != subtitleAction) {
                subtitleAction = fresh
                list = runCatching { callSubtitleAction(fresh, page, id, tv, season, episode, cookie) }.getOrDefault(emptyList())
            }
        }
        list.forEach { s ->
            val label = s.optString("label").ifBlank { s.optString("lang") }
            cb(newSubtitleFile(label, s.optString("url")))
        }
    }

    // ---------- links ----------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val link = parseJson<TmdbLink>(data)
        val id = link.tmdbID ?: return false
        val tv = link.season != null
        val type = if (tv) "tv" else "movie"
        val scope = if (tv) "${link.season}-${link.episode ?: 1}" else ""
        val page = if (tv) "/watch/tv/$id-$scope" else "/watch/movie/$id"
        val pageUrl = "$mainUrl$page"

        // 1) site session
        val pageRes = app.get(pageUrl, headers = mapOf("User-Agent" to ua), timeout = 25L)
        val cookie = pageRes.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        delay(1500)
        val rt = post("/api/ui/bootstrap", JSONObject(), cookie, pageUrl)?.optString("token")?.ifBlank { null } ?: return false

        // 2) proof of work -> media token
        val base = JSONObject().put("mediaId", id).put("mediaType", type).put("tv_slug", scope).put("requestToken", rt)
        val pow = post("/api/media-session", base, cookie, pageUrl)?.optJSONObject("pow") ?: return false
        val nonce = solvePow(pow.getString("challenge"), pow.getInt("difficulty"))
        if (nonce < 0) return false
        val mt = post("/api/media-session",
            JSONObject(base.toString()).put("pow", JSONObject().put("challengeId", pow.getString("challengeId")).put("nonce", nonce.toString())),
            cookie, pageUrl)?.optString("token")?.ifBlank { null } ?: return false

        // 3) sources and subtitles in parallel
        var found = false
        val streamHeaders = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/", "Origin" to mainUrl)
        coroutineScope {
            val subs = async { runCatching { withTimeoutOrNull(15000) { loadSubtitles(page, pageRes.text, id, tv, link.season, link.episode, cookie, subtitleCallback) } } }
            val seen = mutableSetOf<String>()
            for (batch in sources.chunked(8)) {
                if (found && seen.size >= 6) break
                val results = batch.map { src -> async { src to runCatching { resolveSource(src, id, type, scope, rt, mt, cookie, pageUrl) }.getOrNull() } }.awaitAll()
                for ((src, url) in results) {
                    if (url == null || seen.size >= 6) continue
                    val full = if (url.startsWith("http")) url else "$mainUrl$url"
                    if (!seen.add(full)) continue
                    found = true
                    val hls = Regex("m3u8|playlist", RegexOption.IGNORE_CASE).containsMatchIn(full)
                    callback(newExtractorLink("Mapple", "Mapple $src", full, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                        quality = Qualities.Unknown.value
                        headers = streamHeaders
                        referer = "$mainUrl/"
                    })
                }
            }
            subs.await()
        }
        return found
    }
}
