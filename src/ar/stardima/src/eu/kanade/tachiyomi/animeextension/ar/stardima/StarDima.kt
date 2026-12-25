package eu.kanade.tachiyomi.animeextension.ar.stardima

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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

class StarDima : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "StarDima"
    override val lang = "ar"
    override val baseUrl = "https://stardima.app"
    override val supportsLatest = true

    private val candidates = listOf(
        "https://f5f-efgeg59852-zfz2d-mmltizwwcvb5567r2r63e-zd46.stardima.app",
        "https://app.stardima.com",
        "https://jcartoonapp.wiib.top",
    )
    private var apiBase: String? = null

    private val apiKey = "vGIu8q9aap55zyANSD3jvmbttClhuRmykbQjzsIQxoWloFmp29W2qqdTSrwR"
    private val secureToken = "HACKER_DETECTED_TAMPERED_APK"
    private val aesKey = "ANASS_ELKADI_SECURE_KEY_2026!!XZ"
    private val aesIv = "ANASS_ELKADI_IV1"
    private val appHeaders get() = Headers.Builder()
        .add("User-Agent", "jcartoonApp/1.0.8 (Android)")
        .add("Accept", "application/json")
        .add("Accept-Language", "ar")
        .add("x-api-key", apiKey)
        .add("x-app-version", "1.0.8")
        .add("x-app-name", "stardima")
        .add("x-device", "Xiaomi M2006C3MG")
        .add("x-platform", "Android 14")
        .add("X-Timestamp", (System.currentTimeMillis() / 1000L).toString())
        .add("X-Secure-Token", secureToken)
        .build()

    private fun JsonObject.str(vararg keys: String): String? {
        for (key in keys) {
            val value = this[key] as? JsonPrimitive ?: continue
            val text = value.contentOrNull ?: continue
            if (text.isNotBlank() && text != "null") return text
        }
        return null
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private suspend fun json(url: String): JsonObject? = try {
        client.get(url.toHttpUrl(), appHeaders).parseAs<JsonObject>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun base(): String {
        apiBase?.let { return it }
        for (candidate in candidates) {
            val info = json("$candidate/api/app/info")?.obj("data") ?: continue
            val resolved = info.str("server_url")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: candidate
            apiBase = resolved
            return resolved
        }
        return candidates.first()
    }

    private fun videoId(value: String): String =
        value.substringAfterLast('/').substringBefore('?').filter { it.isDigit() }

    private fun JsonObject.toAnime(): SAnime? {
        val id = str("id") ?: return null
        val title = str("title") ?: return null
        return SAnime.create().apply {
            url = id
            this.title = title
            thumbnail_url = str("poster_url", "background_url")
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val host = base()
        val tabs = json("$host/api/tabs?all=true")?.arr("tabs").orEmpty()
        val items = mutableListOf<SAnime>()
        for (tab in tabs) {
            val type = tab.str("type") ?: "last_episodes"
            val options = tab.str("options").orEmpty()
            val path = "$host/api/searchByOption?type=${encode(type)}&query=&options=${encode(options)}&per_page=24&page=$page&subscription_user=false"
            val results = json(path)?.arr("videos").orEmpty()
            items += results.mapNotNull { it.toAnime() }
        }
        val unique = items.distinctBy { it.url }
        return AnimesPage(unique, unique.size >= 24)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val host = base()
        val url = "$host/api/search?categories%5B%5D=all&query=${encode(query)}&language=all&media=all&status=all&premium=all&per_page=40&page=$page&gener=all&sort=newest&year=all"
        val items = json(url)?.arr("videos").orEmpty().mapNotNull { it.toAnime() }
        return AnimesPage(items, items.size >= 40)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val host = base()
        val detail = json("$host/api/video/${videoId(anime.url)}")
            ?: throw Exception("StarDima: تعذّر تحميل تفاصيل العمل")
        return anime.apply {
            title = detail.str("title") ?: title
            description = detail.str("description")
            thumbnail_url = detail.str("poster_url", "background_url") ?: thumbnail_url
            genre = detail.str("tags")?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.joinToString(", ")
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val host = base()
        val id = videoId(anime.url)
        val detail = json("$host/api/video/$id") ?: return emptyList()
        val isSeries = detail.str("type")?.let { it.equals("series", true) || it.equals("tv", true) } == true
        if (!isSeries) {
            return listOf(SEpisode.create().apply {
                url = "movie:$id"
                name = "الفيلم"
                episode_number = 1f
                preview_url = anime.thumbnail_url
            })
        }

        val episodes = mutableListOf<SEpisode>()
        detail.arr("seasons").forEachIndexed { seasonIndex, season ->
            val seasonId = season.str("id") ?: return@forEachIndexed
            val seasonNumber = season.str("season_number")?.toIntOrNull() ?: seasonIndex + 1
            val list = json("$host/api/episodes/$seasonId?page=1&per_page=200&q=")?.arr("data").orEmpty()
            list.forEachIndexed { epIndex, ep ->
                val epId = ep.str("id") ?: return@forEachIndexed
                val number = ep.str("episode_number")?.toIntOrNull() ?: epIndex + 1
                episodes += SEpisode.create().apply {
                    url = "episode:$epId"
                    name = ep.str("title") ?: "الموسم $seasonNumber - الحلقة $number"
                    episode_number = (seasonNumber * 1000 + number).toFloat()
                    preview_url = anime.thumbnail_url
                }
            }
        }
        return episodes.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "StarDima"))

    private fun decrypt(payload: String): String? = try {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(aesIv.toByteArray(Charsets.UTF_8)),
        )
        String(cipher.doFinal(Base64.decode(payload, Base64.DEFAULT)), Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    private suspend fun servers(host: String, data: String): List<JsonObject> {
        val isMovie = data.startsWith("movie:")
        val id = data.substringAfter(':').filter { it.isDigit() }
        if (id.isBlank()) return emptyList()
        val output = mutableListOf<JsonObject>()
        if (isMovie) {
            output += json("$host/api/video/$id")?.arr("servers").orEmpty()
        } else {
            output += json("$host/api/episodes/$id/servers")?.arr("servers").orEmpty()
            val encrypted = json("$host/api/episodes/$id/serversvip")?.str("encrypted_payload")
            val decrypted = encrypted?.let { decrypt(it) }
            val vip = decrypted?.let { runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            output += (vip?.get("servers") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        }
        return output.distinctBy { it.str("url") }
    }

    private fun unwrap(url: String): String {
        if (!url.contains("strema.top/embed")) return url
        return runCatching {
            url.toHttpUrl().queryParameter("id")?.takeIf { it.startsWith("http") } ?: url
        }.getOrDefault(url)
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val host = base()
        val data = hoster.hosterUrl
        val all = servers(host, data)
        val output = mutableListOf<Video>()
        for (server in all) {
            val raw = server.str("url")?.trim()?.takeIf { it.startsWith("http") } ?: continue
            val url = unwrap(raw)
            val label = server.str("label", "name") ?: "سيرفر"
            val type = server.str("type").orEmpty()
            val isDirect = type.equals("backup", true) || label.equals("backup", true) ||
                url.contains("worldnow.top") || url.endsWith(".mp4", true) ||
                url.endsWith(".m3u8", true) || url.endsWith(".mkv", true)
            if (isDirect) {
                output += Video(
                    videoUrl = url,
                    videoTitle = "StarDima - $label",
                    headers = Headers.headersOf("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36", "Referer", "$host/"),
                )
            } else {
                // Some hosts expose the playable URL directly in their embed HTML.
                val page = try {
                    client.get(url.toHttpUrl(), Headers.headersOf(
                        "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36",
                        "Referer", "$host/",
                    )).body.string()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    ""
                }
                val stream = Regex("""(?:file|src)\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)(?:\?[^"']*)?)["']""")
                    .find(page)?.groupValues?.get(1)?.replace("\\/", "/")
                if (!stream.isNullOrBlank()) {
                    output += Video(
                        videoUrl = stream,
                        videoTitle = "StarDima - $label",
                        headers = Headers.headersOf("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36", "Referer", url),
                    )
                }
            }
        }
        return output.distinctBy { it.videoUrl }
    }
}
