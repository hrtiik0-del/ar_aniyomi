package eu.kanade.tachiyomi.animeextension.ar.animenest

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AnimeNest : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "AnimeNest"
    override val lang = "ar"
    override val baseUrl = "https://www.animenest.co"
    override val supportsLatest = true

    private val ua = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
    private val requestHeaders = Headers.Builder()
        .add("User-Agent", ua)
        .add("Accept-Language", "ar,en-US;q=0.9")
        .build()

    private suspend fun page(url: String, referer: String? = null): Document? = try {
        val h = requestHeaders.newBuilder().apply { referer?.let { set("Referer", it) } }.build()
        val response = client.get(url.toHttpUrl(), h, ensureSuccess = false)
        if (!response.isSuccessful) {
            response.close()
            null
        } else {
            response.use { Jsoup.parse(it.body.string(), url) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.toAnime(): SAnime? {
        val a = selectFirst("a[href*=/anime/]:not([href*=episode])") ?: return null
        val href = a.attr("abs:href")
        val title = (selectFirst("h2,h3,.title")?.text() ?: a.text()).trim()
        if (href.isBlank() || title.isBlank()) return null
        val img = selectFirst("img")
        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = img?.run {
                attr("abs:src").ifBlank { attr("abs:data-src") }.ifBlank { attr("abs:data-lazy-src") }
            }?.takeIf { it.isNotBlank() }
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val doc = page(if (page == 1) "$baseUrl/anime" else "$baseUrl/anime?page=$page")
            ?: return AnimesPage(emptyList(), false)
        val items = doc.select("a[href*=/anime/]").mapNotNull { a ->
            val card = a.parent()?.parent() ?: a
            card.toAnime()
        }.distinctBy { it.url }
        return AnimesPage(items, doc.selectFirst("a[rel=next],a.next") != null)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = page(if (page == 1) "$baseUrl/latest" else "$baseUrl/latest?page=$page")
            ?: return AnimesPage(emptyList(), false)
        val items = doc.select("a[href*=/anime/]").mapNotNull { a ->
            (a.parent()?.parent() ?: a).toAnime()
        }.distinctBy { it.url }
        return AnimesPage(items, doc.selectFirst("a[rel=next],a.next") != null)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = page("$baseUrl/?s=$q&page=$page") ?: return AnimesPage(emptyList(), false)
        val items = doc.select("a[href*=/anime/]").mapNotNull { a ->
            (a.parent()?.parent() ?: a).toAnime()
        }.distinctBy { it.url }
        return AnimesPage(items, doc.selectFirst("a[rel=next],a.next") != null)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = page(anime.url) ?: return anime
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst("article p,.description,.synopsis")?.text()
        val image = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("article img")?.attr("abs:src")
        return anime.apply {
            if (title.isNotBlank()) this.title = title
            if (!description.isNullOrBlank()) this.description = description
            if (!image.isNullOrBlank()) thumbnail_url = image
            genre = doc.select("a[href*=/genre/],a[href*=/tag/]").eachText().joinToString(", ")
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = page(anime.url) ?: return emptyList()
        return doc.select("a[href*=/episode/]").mapNotNull { a ->
            val href = a.attr("abs:href")
            if (href.isBlank()) return@mapNotNull null
            val label = a.text().trim().ifBlank { "حلقة" }
            val number = Regex("""\d+""").find(label)?.value?.toFloatOrNull() ?: 0f
            SEpisode.create().apply {
                url = href
                name = label
                episode_number = number
            }
        }.distinctBy { it.url }.reversed()
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = page(episode.url) ?: return emptyList()
        val candidates = doc.select("a[href],iframe[src], [data-src]")
            .mapNotNull { el ->
                val href = when (el.tagName()) {
                    "iframe" -> el.attr("abs:src")
                    else -> el.attr("abs:href").ifBlank { el.attr("abs:data-src") }
                }
                val label = el.text().trim().ifBlank { el.attr("title") }.ifBlank { "مشغل" }
                if (href.startsWith("http") && !href.contains("animenest.co") &&
                    !href.contains("mega.nz") && !href.contains("facebook.com")) href to label else null
            }
            .distinctBy { it.first }
        return candidates.map { (url, label) ->
            Hoster(
                hosterUrl = url,
                hosterName = label,
                memo = buildJsonObject { put("episode", episode.url) },
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val referer = hoster.memo["episode"]?.jsonPrimitive?.contentOrNull ?: baseUrl
        val target = hoster.hosterUrl
        val direct = target.contains(".m3u8") || target.contains(".mp4")
        val urls = if (direct) listOf(target) else {
            val doc = page(target, referer) ?: return emptyList()
            val found = linkedSetOf<String>()
            doc.select("video[src],source[src],iframe[src]").forEach { el ->
                val src = el.attr("abs:src")
                if (src.startsWith("http")) found.add(src)
            }
            Regex("""https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""")
                .findAll(doc.html()).forEach { found.add(it.value.replace("&amp;", "&")) }
            found.toList()
        }
        return urls.map { url ->
            Video(
                videoUrl = url,
                videoTitle = hoster.hosterName,
                resolution = Regex("""(2160|1440|1080|720|480|360)""").find(url)?.value?.toIntOrNull(),
                headers = requestHeaders.newBuilder().set("Referer", target).build(),
            )
        }.distinctBy { it.videoUrl }
    }
}
