package eu.kanade.tachiyomi.animeextension.ar.dramaworld

import androidx.preference.PreferenceScreen
import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

class DramaWorld : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "DramaWorld"
    override val lang = "ar"
    override val baseUrl = "https://dwapp.arabypros.com"
    override val supportsLatest = false

    private val key = "4F5A9C3D9A86FA54EACEDDD635185"
    private val uuid = "d506abfd-9fe2-4b71-b979-feff21bcad13"
    private val apiRoot = "$baseUrl/api"
    private val requestHeaders = Headers.Builder()
        .add("User-Agent", "okhttp/4.12.0")
        .add("Accept", "application/json, text/plain, */*")
        .build()

    private fun api(path: String) = "$apiRoot/$path/$key/$uuid/"
    private fun enc(value: String) = URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

    private suspend fun getText(url: String): String? = try {
        client.get(url.toHttpUrl(), requestHeaders).use { it.body.string() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun getObject(url: String): JsonObject? = try {
        getText(url)?.let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonObject }
    } catch (_: Throwable) { null }

    private suspend fun getArray(url: String): JsonArray? = try {
        getText(url)?.let { kotlinx.serialization.json.Json.parseToJsonElement(it).jsonArray }
    } catch (_: Throwable) { null }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonArray.objects(): List<JsonObject> = mapNotNull { it as? JsonObject }

    private fun decodeSources(raw: String): JsonArray? = try {
        val text = raw.trim()
        val decoded = if (text.startsWith("[")) text else {
            val start = text.indexOf("W3s")
            if (start < 0) return null
            String(Base64.decode(text.substring(start), Base64.DEFAULT), Charsets.UTF_8)
        }
        kotlinx.serialization.json.Json.parseToJsonElement(decoded).jsonArray
    } catch (_: Throwable) { null }

    private fun toAnime(item: JsonObject): SAnime? {
        val id = strId(item) ?: return null
        val title = item.str("title")?.trim().orEmpty()
        if (title.isBlank()) return null
        val isSeries = item.str("type").orEmpty().let {
            it.equals("serie", true) || it.equals("series", true) || it.equals("tv", true)
        }
        return SAnime.create().apply {
            url = if (isSeries) "$baseUrl/detail/serie/$id" else "$baseUrl/detail/movie/$id"
            this.title = title
            thumbnail_url = item.str("image") ?: item.str("cover")
        }
    }

    private fun strId(item: JsonObject): String? = item.str("id")?.takeIf { it.isNotBlank() && it != "0" }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val root = getObject(api("first")) ?: return AnimesPage(emptyList(), false)
        val results = mutableListOf<SAnime>()
        root.arr("slides")?.objects()?.forEach { slide ->
            slide.obj("poster")?.let { toAnime(it)?.let(results::add) }
        }
        root.arr("genres")?.objects()?.forEach { genre ->
            genre.arr("posters")?.objects()?.forEach { toAnime(it)?.let(results::add) }
        }
        return AnimesPage(results.distinctBy { it.url }, false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val root = getObject(api("search/${enc(query)}/0"))
            ?: return AnimesPage(emptyList(), false)
        val results = root.arr("posters")?.objects()?.mapNotNull(::toAnime).orEmpty()
        return AnimesPage(results, false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val id = anime.url.substringAfterLast("/")
        val root = getObject(api("movie/by/$id")) ?: return anime
        return anime.apply {
            title = root.str("title") ?: title
            description = root.str("description")
            thumbnail_url = root.str("image") ?: root.str("cover") ?: thumbnail_url
            genre = root.str("classification")
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val id = anime.url.substringAfterLast("/")
        if (anime.url.contains("/movie/")) {
            return listOf(SEpisode.create().apply {
                url = "movie:$id"
                name = anime.title
                episode_number = 1f
            })
        }
        val seasons = getArray(api("season/by/serie/$id"))?.objects().orEmpty()
        val result = mutableListOf<SEpisode>()
        seasons.forEachIndexed { seasonIndex, season ->
            val seasonName = season.str("title").orEmpty()
            val seasonNumber = Regex("\\d+").find(seasonName)?.value?.toIntOrNull() ?: seasonIndex + 1
            season.arr("episodes")?.objects()?.forEachIndexed { episodeIndex, episode ->
                val epId = strId(episode) ?: return@forEachIndexed
                result += SEpisode.create().apply {
                    url = "episode:$epId"
                    name = episode.str("title") ?: "الحلقة ${episodeIndex + 1}"
                    episode_number = (episodeIndex + 1).toFloat()
                    if (seasonNumber > 1) name = "موسم $seasonNumber — $name"
                }
            }
        }
        return result
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val token = episode.url.substringBefore(":")
        val id = episode.url.substringAfter(":")
        val endpoint = when (token) {
            "movie" -> api("movie/source/by/$id")
            "episode" -> api("episode/source/by/$id")
            else -> return emptyList()
        }
        val raw = getText(endpoint) ?: return emptyList()
        val sources = decodeSources(raw)?.objects().orEmpty()
        // Preserve the server names and source URLs supplied by DramaWorld's API.
        return sources.mapNotNull { source ->
            val url = source.str("url")?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@mapNotNull null
            val label = runCatching { url.toHttpUrl().host }.getOrNull()
                ?: source.str("title") ?: "سيرفر"
            Hoster(hosterUrl = url, hosterName = label)
        }.distinctBy { it.hosterUrl }
    }

    private data class ScraperRule(val endpoint: String, val post: Boolean)

    private val scraperBase = "https://mawdhou3.com/"
    private val browserHeaders = Headers.Builder()
        .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("Accept", "text/html,application/xhtml+xml,application/json,*/*")
        .build()

    private val scraperRules = mapOf(
        "earnvids" to ScraperRule("scrapefinal/earnvids.php", true),
        "minochinos" to ScraperRule("scrapefinal/earnvids.php", true),
        "callistanise" to ScraperRule("scrapefinal/earnvids.php", true),
        "hanerix" to ScraperRule("scrapefinal/earnvids.php", true),
        "morencius" to ScraperRule("scrapefinal/earnvids.php", true),
        "streamwish" to ScraperRule("scrapefinal/earnvids.php", true),
        "mp4plus" to ScraperRule("scrapefinal/earnvids.php", true),
        "stmruby" to ScraperRule("scrapefinal/earnvids.php", true),
        "streamruby" to ScraperRule("scrapefinal/earnvids.php", true),
        "vidspeed" to ScraperRule("scrapefinal/earnvids.php", true),
        "vidspeeds" to ScraperRule("scrapefinal/earnvids.php", true),
        "vidoba" to ScraperRule("scrapefinal/turki.php", false),
        "vidobahd" to ScraperRule("scrapefinal/turki.php", false),
        "film77" to ScraperRule("scrapefinal/turki.php", false),
        "okhd" to ScraperRule("scrapefinal/turki.php", false),
        "laroza" to ScraperRule("scrapefinal/turki.php", false),
        "turkiiiijdid" to ScraperRule("scrapefinal/turki.php", false),
        "upzur" to ScraperRule("scrapefinal/upzur.php", true),
        "vidaraa" to ScraperRule("scrapefinal/vidaara.php", true),
        "vidara" to ScraperRule("scrapefinal/vidaara.php", true),
        "luluvdo" to ScraperRule("scrapefinal/extractm3u8.php", true),
        "lulustream" to ScraperRule("scrapefinal/extractm3u8.php", true),
        "uqload" to ScraperRule("scrapefinal/uqload.php", false)
    )

    private fun hostLabel(url: String): String? {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return null
        val parts = host.split('.').filter { it.isNotBlank() }
        return if (parts.size >= 2) parts[parts.size - 2] else parts.firstOrNull()
    }

    private suspend fun requestText(
        url: String,
        headers: Headers,
        referer: String? = null,
        body: okhttp3.RequestBody? = null
    ): String? = try {
        withContext(Dispatchers.IO) {
            val builder = okhttp3.Request.Builder().url(url).headers(headers)
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (body == null) builder.get() else builder.post(body)
            client.newCall(builder.build()).execute().use { response ->
                if (response.isSuccessful) response.body.string() else null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun isDirectMediaUrl(value: String): Boolean {
        val path = runCatching { java.net.URI(value).path }.getOrNull() ?: return false
        return Regex("""(?i)\.(m3u8|mp4|webm|mkv|mpd)$""").containsMatchIn(path)
    }

    private fun parseMediaLinks(body: String?): List<Pair<String, Int?>> {
        if (body.isNullOrBlank()) return emptyList()
        val text = body.replace("\\/", "/").replace("&amp;", "&").trim()
        val found = linkedMapOf<String, Int?>()

        fun valueString(value: kotlinx.serialization.json.JsonElement?): String? =
            (value as? JsonPrimitive)?.contentOrNull

        fun add(urlValue: String?, qualityValue: String? = null) {
            val url = urlValue?.trim()?.trimEnd(')', ']', '}', ',', ';')
                ?.takeIf { (it.startsWith("http://") || it.startsWith("https://")) && isDirectMediaUrl(it) }
                ?: return
            val quality = qualityValue?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
            found[url] = quality
        }

        fun addArray(content: JsonArray?, qualities: JsonArray? = null) {
            content?.forEachIndexed { index, item ->
                val itemObject = item as? JsonObject
                val url = valueString(item) ?: itemObject?.let {
                    valueString(it["file"]) ?: valueString(it["url"]) ?: valueString(it["src"])
                }
                val quality = valueString(qualities?.getOrNull(index))
                    ?: itemObject?.let { valueString(it["label"]) ?: valueString(it["quality"]) }
                add(url, quality)
            }
        }

        // Traverse nested public JSON payloads, but emit only explicit media-file URLs.
        fun scanJson(element: kotlinx.serialization.json.JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    if (key.lowercase() in setOf("file", "url", "src", "source", "link", "video", "stream")) {
                        add(valueString(value))
                    }
                    scanJson(value)
                }
                is JsonArray -> element.forEach(::scanJson)
                else -> Unit
            }
        }

        val json = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(text)
        }.getOrNull()
        when (json) {
            is JsonObject -> {
                addArray(json["availableQualities"] as? JsonArray)
                addArray(
                    json["filtered_content"] as? JsonArray,
                    (json["Quality"] ?: json["qualities"]) as? JsonArray
                )
                addArray(json["sources"] as? JsonArray)
                addArray(json["links"] as? JsonArray)
                add(valueString(json["file"]) ?: valueString(json["url"]))
                scanJson(json)
            }
            is JsonArray -> {
                addArray(json)
                scanJson(json)
            }
            else -> Unit
        }

        val filePattern = Regex("""(?is)file\s*[:=]\s*["'](https?://[^"']+)["']""")
        filePattern.findAll(text).forEach { match ->
            val url = match.groupValues[1].trim()
            val tail = text.substring(match.range.last + 1).take(300)
            val quality = Regex("""(?i)label\s*[:=]\s*["']([^"']+)["']""")
                .find(tail)?.groupValues?.getOrNull(1)
            add(url, quality)
        }
        val mediaPattern = Regex(
            """(?i)(https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|webm|mkv|mpd)(?:\?[^\s"'<>]*)?)"""
        )
        mediaPattern.findAll(text).forEach { match ->
            add(match.groupValues[1])
        }
        return found.map { it.key to it.value }
    }
    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val pageUrl = hoster.hosterUrl.trim()
        if (!pageUrl.startsWith("https://") && !pageUrl.startsWith("http://")) return emptyList()

        val host = runCatching { java.net.URI(pageUrl).host?.lowercase() }.getOrNull() ?: return emptyList()
        val playHeaders = Headers.Builder()
            .add("User-Agent", browserHeaders["User-Agent"] ?: "Mozilla/5.0")
            .add("Accept-Language", browserHeaders["Accept-Language"] ?: "en-US,en;q=0.9")
            .add("Referer", "https://" + host + "/")
            .add("Origin", "https://" + host)
            .build()

        fun videos(links: List<Pair<String, Int?>>): List<Video> = links.distinctBy { it.first }.map { (url, quality) ->
            Video(
                videoUrl = url,
                videoTitle = if (quality != null) hoster.hosterName + " " + quality + "p" else hoster.hosterName,
                resolution = quality ?: Regex("(2160|1440|1080|720|480|360)").find(url)?.value?.toIntOrNull(),
                headers = playHeaders.newBuilder().set("Referer", pageUrl).build()
            )
        }

        // A source URL may already be a public media file.
        if (isDirectMediaUrl(pageUrl)) {
            return videos(listOf(pageUrl to null))
        }

        // Fetch the embed using the same browser identity used for playback.
        val embedHtml = requestText(pageUrl, browserHeaders, referer = baseUrl + "/")
        val direct = parseMediaLinks(embedHtml)
        if (direct.isNotEmpty()) return videos(direct)

        // Match the host-specific public resolver used by the original DramaWorld provider.
        val rule = scraperRules[hostLabel(pageUrl)] ?: return emptyList()
        val encodedUrl = URLEncoder.encode(pageUrl, "UTF-8")
        val scraperHeaders = browserHeaders.newBuilder()
            .set("Referer", scraperBase)
            .build()

        val resolved = if (rule.post && !embedHtml.isNullOrBlank()) {
            val form = okhttp3.FormBody.Builder()
                .add("content", embedHtml)
                .add("url", pageUrl)
                .build()
            parseMediaLinks(
                requestText(scraperBase + rule.endpoint, scraperHeaders, referer = scraperBase, body = form)
            )
        } else {
            emptyList()
        }
        if (resolved.isNotEmpty()) return videos(resolved)

        // Some resolver endpoints accept the embed URL as an api query parameter.
        val fallback = parseMediaLinks(
            requestText(scraperBase + rule.endpoint + "?api=" + encodedUrl, scraperHeaders, referer = scraperBase)
        )
        if (fallback.isNotEmpty()) return videos(fallback)

        // Keep a final direct-page scan for hosts whose resolver is not listed.
        return videos(parseMediaLinks(embedHtml))
    }
}
