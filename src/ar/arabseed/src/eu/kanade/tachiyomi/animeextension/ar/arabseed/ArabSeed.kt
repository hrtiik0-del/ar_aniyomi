package eu.kanade.tachiyomi.animeextension.ar.arabseed

import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.post
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder

class ArabSeed : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "ArabSeed"
    override val lang = "ar"
    override val baseUrl = "https://m.myseed.pics"
    override val supportsLatest = true
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/140.0.0.0 Safari/537.36"

    private fun absolute(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { baseUrl.toHttpUrl().resolve(url)?.toString() }.getOrNull()
    }

    private suspend fun document(url: String): Document? = try {
        val response = client.get(url.toHttpUrl(), Headers.headersOf("User-Agent", userAgent))
        Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }

    private fun Element.toAnime(): SAnime? {
        val href = absolute(attr("href")) ?: return null
        val image = selectFirst("img")
        val title = attr("title").trim().ifBlank { image?.attr("alt")?.trim().orEmpty() }
        if (title.isBlank()) return null
        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = absolute(image?.attr("data-src")?.ifBlank { image.attr("src") })
        }
    }

    private fun Document.cards(): List<SAnime> = select("a.movie__block[title], a[title]").mapNotNull { el ->
        val href = el.attr("href")
        val decoded = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
        if (Regex("(فيلم|مسلسل|انمي|anime|movie|serie)-").containsMatchIn(decoded)) el.toAnime() else null
    }.distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val path = if (page <= 1) "main/" else "main/page/$page/"
        val doc = document("$baseUrl/$path") ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.size >= 20)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val moviePath = "$baseUrl/movies/" + if (page > 1) "?page=$page" else ""
        val seriesPath = "$baseUrl/series/" + if (page > 1) "?page=$page" else ""
        val items = (document(moviePath)?.cards().orEmpty() + document(seriesPath)?.cards().orEmpty()).distinctBy { it.url }
        return AnimesPage(items, items.size >= 20)
    }

    private fun csrf(html: String): String? =
        Regex("""csrf__token["':\s]+([a-f0-9]{6,})""").find(html)?.groupValues?.get(1)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1 || query.isBlank()) return AnimesPage(emptyList(), false)
        val home = document("$baseUrl/main/") ?: return AnimesPage(emptyList(), false)
        val token = csrf(home.html()) ?: return AnimesPage(emptyList(), false)
        val headers = Headers.headersOf(
            "User-Agent", userAgent, "X-Requested-With", "XMLHttpRequest",
            "Referer", "$baseUrl/", "Accept", "application/json, text/javascript, */*; q=0.01",
        )
        val body = FormBody.Builder().add("search", query.trim()).add("search_type", "").add("csrf_token", token).build()
        val response = try {
            client.post("$baseUrl/find__posts/", headers, body).body.string()
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { return AnimesPage(emptyList(), false) }
        val raw = Regex(""""html"\s*:\s*"(.*)"\s*[,}]""", RegexOption.DOT_MATCHES_ALL)
            .find(response)?.groupValues?.get(1) ?: return AnimesPage(emptyList(), false)
        val decoded = raw.replace("\\/", "/").replace("\\\"", "\"").replace("\\n", "\n")
        val items = Jsoup.parse(decoded).select("a.search__item").mapNotNull { it.toAnime() }
        return AnimesPage(items, false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url.trimEnd('/') + "/watch/") ?: document(anime.url)
            ?: throw Exception("ArabSeed: تعذر تحميل التفاصيل")
        return anime.apply {
            title = doc.selectFirst(".as-hero-title, h1")?.text()?.trim()?.ifBlank { null } ?: title
            thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotBlank() } ?: doc.selectFirst(".as-hero-image")?.attr("src") ?: thumbnail_url
            description = doc.selectFirst(".as-hero-story")?.text()?.trim()
                ?: doc.selectFirst("meta[name=description]")?.attr("content")
            genre = doc.select("a[href*='genre']").eachText().filter { it.isNotBlank() }.joinToString(", ").ifBlank { null }
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url.trimEnd('/') + "/watch/") ?: return emptyList()
        val entries = doc.select(".episodes__list a[href]")
        if (entries.isEmpty()) return listOf(SEpisode.create().apply {
            url = anime.url; name = "مشاهدة"; episode_number = 1f; preview_url = anime.thumbnail_url
        })
        return entries.mapIndexedNotNull { index, el ->
            val href = absolute(el.attr("href")) ?: return@mapIndexedNotNull null
            val label = el.selectFirst(".epi__num")?.text()?.trim().orEmpty()
            val number = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: index + 1
            SEpisode.create().apply {
                url = href; name = label.ifBlank { "الحلقة $number" }
                episode_number = number.toFloat(); preview_url = anime.thumbnail_url
            }
        }.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = name))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val pageUrl = if (hoster.hosterUrl.endsWith("/watch/")) hoster.hosterUrl else hoster.hosterUrl.trimEnd('/') + "/watch/"
        val doc = document(pageUrl) ?: return emptyList()
        val output = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for (el in doc.select("[data-link]")) {
            var link = el.attr("data-link").trim()
            if (link.isBlank()) continue
            if (link.contains("/vid/?id=")) {
                val encoded = link.substringAfter("id=").substringBefore("&")
                link = runCatching { String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
            }
            if (link.startsWith("//")) link = "https:$link"
            val parsedUrl = link.toHttpUrlOrNull() ?: continue
            link = parsedUrl.toString()
            if (!seen.add(link)) continue
            val server = el.attr("data-server").ifBlank { "ArabSeed" }
            val quality = el.attr("data-qu").ifBlank { "مشاهدة" }
            val direct = Regex("""(?i)\.(mp4|m3u8|mkv|webm)(\?.*)?$""").containsMatchIn(link)
            output += Video(
                videoUrl = link,
                videoTitle = if (direct) "$server - $quality" else "$server - فتح المصدر",
                resolution = Regex("""\d+""").find(quality)?.value?.toIntOrNull(),
                headers = Headers.headersOf("User-Agent", userAgent, "Referer", pageUrl),
            )
        }
        return output
    }
}
