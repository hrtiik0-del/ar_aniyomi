package eu.kanade.tachiyomi.animeextension.ar.egywatch

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

class Egywatch : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Egywatch"
    override val lang = "ar"
    override val baseUrl = "https://gateway.egywatch.live"
    override val supportsLatest = true

    private val code = "p2lbgWkFrykA4QyUmpHihzmc5BNzIABq"
    private val apiBases = listOf(
        "https://gateway.egywatch.live/egywatchapp/public/api/",
        "https://rn62mwg.com/egywatchapp/public/api/",
    )
    private val appHeaders = Headers.headersOf(
        "User-Agent", "EasyPlex (Android 14; M2006C3MG; Redmi angelica; en)",
        "packagename", "com.linkletter.app",
        "Accept", "application/json",
    )
    private val browserHeaders = Headers.headersOf(
        "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/141.0.0.0 Safari/537.36",
        "Accept-Language", "en-US,en;q=0.9",
    )

    private fun JsonObject.str(vararg keys: String): String? {
        for (key in keys) {
            val value = this[key] as? JsonPrimitive ?: continue
            val result = value.contentOrNull ?: continue
            if (result.isNotBlank() && result != "null") return result
        }
        return null
    }

    private fun JsonObject.arr(vararg keys: String): List<JsonObject> {
        for (key in keys) {
            val array = this[key] as? JsonArray ?: continue
            return array.mapNotNull { it as? JsonObject }
        }
        return emptyList()
    }

    private fun JsonObject.element(key: String): JsonElement? = this[key]
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private suspend fun request(path: String): JsonObject? {
        var last: Throwable? = null
        for (attempt in 0..2) {
            for (base in apiBases) {
                try {
                    val result = client.get((base + path).toHttpUrl(), appHeaders).parseAs<JsonObject>()
                    if (result.size == 1 && result.containsKey("message")) continue
                    return result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    last = e
                }
            }
        }
        return null
    }

    private fun detailUrl(type: String, id: String) = "$baseUrl/detail/$type/$id"

    private fun JsonObject.toAnime(): SAnime? {
        val id = str("id") ?: return null
        val title = str("name", "title", "original_name") ?: return null
        val type = str("type").orEmpty().lowercase()
        return SAnime.create().apply {
            url = detailUrl(
                when {
                    type.contains("serie") || type.contains("series") -> "serie"
                    type.contains("anime") -> "anime"
                    type.contains("live") || type.contains("stream") -> "live"
                    else -> "movie"
                },
                id,
            )
            this.title = title
            thumbnail_url = str("poster_path", "backdrop_path")
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val paths = listOf(
            "movies/latestadded", "movies/byrating", "movies/byviews",
            "series/latestadded", "series/byrating", "series/byviews",
            "animes/byrating", "categories/streaming/show/streaming",
        )
        val items = paths.flatMap { path ->
            request("$path/$code?page=$page")?.arr("data", "anime", "suggested").orEmpty()
        }.mapNotNull { it.toAnime() }.distinctBy { it.url }
        return AnimesPage(items, items.size >= 24)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val result = request("search/${encode(query)}/$code") ?: return AnimesPage(emptyList(), false)
        val items = result.arr("search", "data").mapNotNull { it.toAnime() }
        return AnimesPage(items, false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val parts = anime.url.substringAfter("/detail/").split("/")
        val type = parts.getOrNull(0).orEmpty()
        val id = parts.getOrNull(1) ?: throw Exception("Egywatch: رابط غير صالح")
        val path = when (type) {
            "serie" -> "series/show/$id/$code"
            "anime" -> "animes/show/$id/$code"
            "live" -> "stream/show/$id/$code"
            else -> "media/detail/$id/$code"
        }
        val data = request(path) ?: throw Exception("Egywatch: تعذّر تحميل التفاصيل")
        return anime.apply {
            title = data.str("title", "name", "original_name") ?: title
            description = data.str("overview")
            thumbnail_url = data.str("poster_path", "backdrop_path") ?: thumbnail_url
            genre = data.arr("genreslist").mapNotNull { it.str("name", "title") }
                .joinToString(", ").ifBlank { null }
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val parts = anime.url.substringAfter("/detail/").split("/")
        val type = parts.getOrNull(0).orEmpty()
        val id = parts.getOrNull(1) ?: return emptyList()
        if (type == "movie" || type == "live") {
            return listOf(SEpisode.create().apply {
                url = "$type:$id"
                name = if (type == "live") "بث مباشر" else "الفيلم"
                episode_number = 1f
                preview_url = anime.thumbnail_url
            })
        }
        val showPath = if (type == "anime") "animes/show" else "series/show"
        val seasonPath = if (type == "anime") "animes/season" else "series/season"
        val show = request("$showPath/$id/$code") ?: return emptyList()
        val seasons = show.arr("seasons")
        val episodes = mutableListOf<SEpisode>()
        seasons.forEachIndexed { index, season ->
            val seasonId = season.str("id") ?: return@forEachIndexed
            val seasonNo = season.str("season_number")?.toIntOrNull() ?: index + 1
            val seasonData = request("$seasonPath/$seasonId/$code") ?: return@forEachIndexed
            seasonData.arr("episodes").forEachIndexed { epIndex, ep ->
                val epNo = ep.str("episode_number")?.toIntOrNull() ?: epIndex + 1
                episodes += SEpisode.create().apply {
                    url = "ep:$seasonId:$epNo"
                    name = ep.str("name") ?: "الموسم $seasonNo - الحلقة $epNo"
                    episode_number = (seasonNo * 10000 + epNo).toFloat()
                    preview_url = ep.str("still_path")
                }
            }
        }
        return episodes.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = name))

    // API deployments may wrap the payload in data/result/item objects, and
    // some episode records contain videos below another nested object.
    private fun collectVideoItems(element: JsonElement?, depth: Int = 0): List<JsonObject> {
        if (element == null || depth > 8) return emptyList()
        return when (element) {
            is JsonArray -> element.flatMap { collectVideoItems(it, depth + 1) }
            is JsonObject -> {
                if (element.str("link", "url")?.startsWith("http") == true) {
                    listOf(element)
                } else {
                    element.values.flatMap { collectVideoItems(it, depth + 1) }
                }
            }
            else -> emptyList()
        }
    }

    private fun findEpisode(element: JsonElement?, episodeNo: Int, depth: Int = 0): JsonObject? {
        if (element == null || depth > 8) return null
        return when (element) {
            is JsonArray -> element.firstNotNullOfOrNull { findEpisode(it, episodeNo, depth + 1) }
            is JsonObject -> {
                if (element.str("episode_number")?.toIntOrNull() == episodeNo &&
                    collectVideoItems(element["videos"]).isNotEmpty()
                ) element
                else element.values.firstNotNullOfOrNull { findEpisode(it, episodeNo, depth + 1) }
            }
            else -> null
        }
    }

    private suspend fun videosFor(rawToken: String): List<JsonObject> {
        val token = rawToken.substringAfterLast("/").substringAfterLast("?").let {
            if (it.startsWith("movie:") || it.startsWith("live:") || it.startsWith("ep:")) it
            else rawToken.substringAfter("movie:", rawToken.substringAfter("live:", rawToken.substringAfter("ep:", rawToken)))
                .let { value ->
                    when {
                        rawToken.contains("movie:") -> "movie:$value"
                        rawToken.contains("live:") -> "live:$value"
                        rawToken.contains("ep:") -> "ep:$value"
                        else -> value
                    }
                }
        }
        val parts = token.split(":")
        val codeId = parts.getOrNull(1)?.substringBefore("/") ?: return emptyList()
        val data: JsonElement? = when (parts.firstOrNull()) {
            "movie" -> request("media/detail/$codeId/$code")
            "live" -> request("stream/show/$codeId/$code")
            "ep" -> {
                val epNo = parts.getOrNull(2)?.toIntOrNull() ?: return emptyList()
                var found: JsonObject? = null
                for (prefix in listOf("series/season", "animes/season")) {
                    val season = request("$prefix/$codeId/$code") ?: continue
                    found = findEpisode(season, epNo)
                    if (found != null) break
                }
                found
            }
            else -> null
        }
        return collectVideoItems(data?.let { if (it is JsonObject) it["videos"] ?: it else it })
            .distinctBy { it.str("link", "url") }
    }

    private fun parseHeader(raw: String?): Pair<String?, Map<String, String>> {
        if (raw.isNullOrBlank()) return null to emptyMap()
        if (raw.startsWith("http") && !raw.contains("|")) return raw to emptyMap()
        var referer: String? = null
        val headers = mutableMapOf<String, String>()
        raw.split("|").forEach { part ->
            val index = part.indexOf(":")
            if (index <= 0) return@forEach
            val key = part.substring(0, index).trim()
            val value = part.substring(index + 1).trim()
            when (key.lowercase()) {
                "referer", "referrer" -> referer = value
                "origin" -> headers["Origin"] = value
            }
        }
        return referer to headers
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val output = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for (item in videosFor(hoster.hosterUrl)) {
            val link = item.str("link", "url")?.trim()?.takeIf { it.startsWith("http") } ?: continue
            val server = item.str("server") ?: "Egywatch"
            val ua = item.str("useragent")
            val (referer, extraHeaders) = parseHeader(item.str("header"))
            val headers = buildMap {
                put("User-Agent", ua ?: browserHeaders["User-Agent"].orEmpty())
                putAll(extraHeaders)
                if (!referer.isNullOrBlank()) put("Referer", referer)
            }
            val direct = Regex("(?i)\\.(mp4|m3u8|mkv|webm)(\\?.*)?$").containsMatchIn(link)
            if (direct) {
                if (seen.add(link)) output += Video(
                    videoUrl = link,
                    videoTitle = server,
                    headers = Headers.Builder().apply { headers.forEach { (k, v) -> add(k, v) } }.build(),
                )
                continue
            }

            // Common embed pages expose direct media URLs in their player configuration.
            val page = try {
                client.get(link.toHttpUrl(), Headers.Builder().apply {
                    headers.forEach { (k, v) -> add(k, v) }
                }.build()).body.string()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                ""
            }
            val candidates = Regex("""(?i)(?:file|src|source)\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4|mkv)(?:\?[^"']*)?)["']""")
                .findAll(page).map { it.groupValues[1].replace("\\/", "/") }
            var extracted = false
            for (stream in candidates) {
                if (!stream.startsWith("http") || !seen.add(stream)) continue
                val playHeaders = Headers.Builder().apply {
                    headers.forEach { (k, v) -> add(k, v) }
                    add("Referer", referer ?: link)
                }.build()
                output += Video(videoUrl = stream, videoTitle = "$server - مباشر", headers = playHeaders)
                extracted = true
            }

            // Keep the original server entry visible when its page does not expose
            // a direct media URL. Some hosts require their own player.
            if (!extracted && seen.add(link)) {
                output += Video(
                    videoUrl = link,
                    videoTitle = "$server - فتح المصدر",
                    headers = Headers.Builder().apply {
                        headers.forEach { (k, v) -> add(k, v) }
                    }.build(),
                )
            }
        }
        return output
    }
}
