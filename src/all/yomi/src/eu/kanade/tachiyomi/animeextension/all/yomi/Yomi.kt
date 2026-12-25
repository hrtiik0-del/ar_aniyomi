package eu.kanade.tachiyomi.animeextension.all.yomi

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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

class Yomi : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Yomi"
    override val lang = "all"
    override val baseUrl = "https://yomi.to"
    override val supportsLatest = true
    private val apiUrl = "https://yomi-api.vercel.app/api"

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    private fun JsonObject.int(key: String): Int? = str(key)?.toDoubleOrNull()?.toInt()
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonArray.objects(): List<JsonObject> = mapNotNull { it as? JsonObject }

    private fun JsonObject.title(): String =
        obj("title")?.let { it.str("english") ?: it.str("romaji") ?: it.str("native") }
            ?: str("title") ?: "Unknown"

    private suspend fun api(path: String): JsonObject? = try {
        client.get("$apiUrl/$path".toHttpUrl(), headers).parseAs<JsonObject>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.toAnime(): SAnime? {
        val id = int("id") ?: return null
        return SAnime.create().apply {
            url = id.toString()
            title = this@toAnime.title()
            thumbnail_url = obj("coverImage")?.str("large") ?: obj("coverImage")?.str("medium")
            description = str("description")
            genre = arr("genres")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(", ")
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val data = api("trending?page=$page&perPage=25") ?: return AnimesPage(emptyList(), false)
        val items = data.arr("results")?.objects()?.mapNotNull { it.toAnime() } ?: emptyList()
        val hasNext = data.obj("pagination")?.str("hasNextPage")?.toBooleanStrictOrNull() ?: (items.size >= 25)
        return AnimesPage(items, hasNext)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val data = api("search?q=$q&page=$page&perPage=25") ?: return AnimesPage(emptyList(), false)
        val items = data.arr("results")?.objects()?.mapNotNull { it.toAnime() } ?: emptyList()
        val hasNext = data.obj("pagination")?.str("hasNextPage")?.toBooleanStrictOrNull() ?: (items.size >= 25)
        return AnimesPage(items, hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val data = api("detail?id=${anime.url}") ?: throw Exception("Unable to load anime details")
        return anime.apply {
            title = data.title()
            description = data.str("description") ?: description
            thumbnail_url = data.obj("coverImage")?.str("large") ?: thumbnail_url
            genre = data.arr("genres")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(", ") ?: genre
            status = when (data.str("status")) {
                "FINISHED" -> SAnime.COMPLETED
                "RELEASING" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val data = api("detail?id=${anime.url}") ?: return emptyList()
        val count = data.int("episodes") ?: return emptyList()
        if (count <= 0) return emptyList()
        return (1..count).map { number ->
            SEpisode.create().apply {
                url = "${anime.url}/$number"
                name = "Episode $number"
                episode_number = number.toFloat()
            }
        }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("/")
        if (parts.size < 2) return emptyList()
        val animeId = parts[0]
        val episodeNumber = parts[1]
        val servers = listOf("MegaPlay", "MegaFlix", "TryEmbed", "CinexStream", "NontonGo")
        return servers.flatMapIndexed { index, server ->
            val id = index + 1
            val langs = if (id == 5) listOf("SUB") else listOf("SUB", "DUB")
            langs.map { lang ->
                Hoster(
                    hosterUrl = "$apiUrl/watch?animeId=$animeId&ep=$episodeNumber&server=$id&dub=${lang == "DUB"}",
                    hosterName = "$server ($lang)",
                )
            }
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val data = try {
            client.get(hoster.hosterUrl.toHttpUrl(), headers).parseAs<JsonObject>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return emptyList()
        }
        return data.arr("sources")?.objects()?.mapNotNull { source ->
            val url = source.str("embedUrl") ?: source.str("url") ?: return@mapNotNull null
            Video(videoUrl = url, videoTitle = source.str("serverName") ?: hoster.hosterName)
        } ?: emptyList()
    }
}
