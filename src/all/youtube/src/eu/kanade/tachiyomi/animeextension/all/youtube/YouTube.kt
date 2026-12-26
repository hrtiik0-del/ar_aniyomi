package eu.kanade.tachiyomi.animeextension.all.youtube

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import androidx.preference.PreferenceScreen
import extensions.utils.Source
import extensions.utils.get
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

class YouTube : Source() {
    override val name = "YouTube"
    override val lang = "all"
    override val baseUrl = "https://yewtu.be"
    override val supportsLatest = true

    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .addHeader("User-Agent", "Mozilla/5.0 (Android 15; Mobile) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
        .addHeader("Accept", "application/json")

    private suspend fun api(path: String): String? = try {
        val response = client.get((baseUrl.trimEnd('/') + path).toHttpUrl(), headers)
        response.use { if (it.isSuccessful) it.body.string() else null }
    } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }

    private fun JSONArray.items(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONObject.str(vararg keys: String): String {
        for (key in keys) {
            val value = optString(key).trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return ""
    }

    private fun JSONObject.toVideo(): SAnime? {
        val id = str("videoId", "id")
        if (id.isBlank()) return null
        val thumb = optJSONArray("videoThumbnails")?.items()?.firstOrNull { it.optString("quality") == "medium" }?.optString("url").orEmpty()
        return SAnime.create().apply {
            url = id
            title = str("title").ifBlank { "YouTube video" }
            thumbnail_url = thumb.ifBlank { str("thumbnail", "thumbnailUrl") }.ifBlank { "https://i.ytimg.com/vi/${id}/hqdefault.jpg" }
            description = str("author")
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val json = api("/api/v1/trending?type=Music") ?: return AnimesPage(emptyList(), false)
        return AnimesPage(runCatching { JSONArray(json).items().mapNotNull { it.toVideo() } }.getOrDefault(emptyList()), false)
    }
    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1 || query.isBlank()) return AnimesPage(emptyList(), false)
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val json = api("/api/v1/search?q=${encoded}&type=video") ?: return AnimesPage(emptyList(), false)
        return AnimesPage(runCatching { JSONArray(json).items().mapNotNull { it.toVideo() } }.getOrDefault(emptyList()), false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val json = api("/api/v1/videos/${anime.url}") ?: return anime
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return anime
        return anime.apply {
            title = obj.str("title").ifBlank { title }
            description = obj.str("description").ifBlank { obj.str("author") }
            genre = obj.optJSONArray("genre")?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.joinToString(", ") }.orEmpty()
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = listOf(SEpisode.create().apply {
        url = anime.url
        name = anime.title
        episode_number = 1f
        preview_url = anime.thumbnail_url
    })
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(Hoster(hosterUrl = episode.url, hosterName = "YouTube"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val json = api("/api/v1/videos/${hoster.hosterUrl}") ?: return emptyList()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val output = mutableListOf<Video>()
        for (format in (obj.optJSONArray("formatStreams") ?: JSONArray()).items()) {
            val url = format.str("url")
            if (url.isNotBlank()) {
                val quality = format.str("qualityLabel", "quality")
                output += Video(videoUrl = url, videoTitle = "YouTube $quality", resolution = quality.filter { it.isDigit() }.toIntOrNull())
            }
        }
        for (format in (obj.optJSONArray("adaptiveFormats") ?: JSONArray()).items()) {
            if (!format.str("type").startsWith("video/")) continue
            val url = format.str("url")
            if (url.isNotBlank()) {
                val quality = format.str("qualityLabel", "quality")
                output += Video(videoUrl = url, videoTitle = "YouTube $quality", resolution = quality.filter { it.isDigit() }.toIntOrNull())
            }
        }
        return output.distinctBy { it.url }
    }
}
