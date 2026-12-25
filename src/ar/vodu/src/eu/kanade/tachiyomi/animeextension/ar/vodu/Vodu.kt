package eu.kanade.tachiyomi.animeextension.ar.vodu

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URLEncoder

class Vodu : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Vodu"
    override val lang = "ar"
    override val baseUrl = "https://movie.vodu.me"
    override val supportsLatest = true

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private fun headers(referer: String = "$baseUrl/") = Headers.headersOf(
        "User-Agent", userAgent,
        "Referer", referer,
        "Accept-Language", "ar,en-US;q=0.9",
    )

    private fun absolute(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return baseUrl.toHttpUrl().resolve(url.replace("&amp;", "&").trim())?.toString()
    }

    private suspend fun document(url: String, referer: String = "$baseUrl/"): Document? = try {
        val response = client.get(url.toHttpUrl(), headers(referer))
        Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun Element.toAnime(): SAnime? {
        val href = absolute(attr("href")) ?: return null
        if (!href.contains("/item/")) return null

        val image = selectFirst("img")
        val title = selectFirst("p.truncate")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: image?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = absolute(image?.let { it.attr("src").ifBlank { it.attr("data-src") } })
        }
    }

    private fun parseItems(document: Document): List<SAnime> =
        document.select("a[href*='/item/']")
            .mapNotNull { it.toAnime() }
            .distinctBy { it.url.orEmpty() }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val doc = document(baseUrl) ?: return AnimesPage(emptyList(), false)
        val items = mutableListOf<SAnime>()
        val sections = doc.select("div:has(h2.tv-row-title)")

        if (sections.isNotEmpty()) {
            sections.forEach { section ->
                items += section.select("a[href*='/item/']").mapNotNull { it.toAnime() }
            }
        } else {
            items += parseItems(doc)
        }

        return AnimesPage(items.distinctBy { it.url.orEmpty() }, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val moviesDoc = document("$baseUrl/movies?p=$page")
        val seriesDoc = document("$baseUrl/series?p=$page")
        val movies = moviesDoc?.let { parseItems(it) }.orEmpty()
        val series = seriesDoc?.let { parseItems(it) }.orEmpty()
        val items = (movies + series).distinctBy { it.url.orEmpty() }

        val hasNext = moviesDoc?.selectFirst("a[rel=next], a:contains(›)") != null ||
            seriesDoc?.selectFirst("a[rel=next], a:contains(›)") != null
        return AnimesPage(items, hasNext)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$baseUrl/search?q=$encoded&sort=newest&sortBy=adddate&sortType=desc&p=$page"
        val doc = document(url) ?: return AnimesPage(emptyList(), false)

        val queryLower = query.lowercase().trim()
        val items = parseItems(doc).sortedByDescending { anime ->
            val title = anime.title.lowercase()
            when {
                title == queryLower -> 100
                title.startsWith(queryLower) -> 80
                title.contains(queryLower) -> 60
                else -> queryLower.split(Regex("\\s+")).count { it.isNotBlank() && title.contains(it) }
            }
        }

        val hasNext = doc.selectFirst("a[rel=next], a:contains(›)") != null ||
            doc.select("ul.flex a[href*='p=${page + 1}']").isNotEmpty()
        return AnimesPage(items, hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url) ?: throw Exception("Vodu: تعذر فتح صفحة العمل")
        return anime.apply {
            title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: title
            thumbnail_url = absolute(
                doc.selectFirst("div.aspect-\\[2\\/3\\] img, div.w-32 img")?.attr("src")
            ) ?: thumbnail_url
            description = doc.selectFirst("p.max-w-2xl")?.text()?.trim()
            genre = doc.selectFirst("p:contains(Genres:)")?.text()
                ?.removePrefix("Genres:")?.trim()
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url) ?: return emptyList()
        val panels = doc.select("div[id^='seasonPanel_']")

        if (panels.isNotEmpty()) {
            return panels.flatMapIndexed { seasonIndex, panel ->
                panel.select("a[href*='/play/episode/']").mapIndexedNotNull { episodeIndex, element ->
                    val episodeUrl = absolute(element.attr("href")) ?: return@mapIndexedNotNull null
                    val episodeName = element.selectFirst("p.font-semibold")?.text()?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: "الحلقة ${episodeIndex + 1}"

                    SEpisode.create().apply {
                        url = episodeUrl
                        name = "الموسم ${seasonIndex + 1} - $episodeName"
                        episode_number = (episodeIndex + 1).toFloat()
                        preview_url = anime.thumbnail_url
                    }
                }
            }.reversed()
        }

        val playUrl = absolute(doc.selectFirst("a[href*='/play/']")?.attr("href"))
            ?: anime.url.replace("/item/", "/play/")
        return listOf(SEpisode.create().apply {
            url = playUrl
            name = "تشغيل"
            episode_number = 1f
            preview_url = anime.thumbnail_url
        })
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "Vodu"))

    private fun parseSubtitleTracks(html: String): List<Track> {
        val raw = Regex(
            """buildSubtitleTracks\\((\\[\\{.*?\\}\\])\\s*\\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html)?.groupValues?.get(1) ?: Regex(
            """const\\s+subtitlesRaw\\s*=\\s*(\\[\\{.*?\\}\\]);""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html)?.groupValues?.get(1) ?: return emptyList()

        val subtitles = runCatching {
            Json.parseToJsonElement(raw) as? JsonArray
        }.getOrNull() ?: return emptyList()

        return subtitles.mapNotNull { item ->
            val subtitle = item as? JsonObject ?: return@mapNotNull null
            val path = (subtitle["path"] as? JsonPrimitive)?.contentOrNull
                ?.replace("\\\\/", "/")
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val url = absolute(path) ?: return@mapNotNull null
            val language = (subtitle["label"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: (subtitle["lang_code"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: "Arabic"
            Track(url, language)
        }.distinctBy { it.url }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val doc = document(hoster.hosterUrl, hoster.hosterUrl) ?: return emptyList()
        val html = doc.html()
        val output = mutableListOf<Video>()
        val subtitleTracks = parseSubtitleTracks(html)

        val qualities = Regex(
            """const\s+qualitiesRaw\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html)?.groupValues?.get(1)

        if (!qualities.isNullOrBlank()) {
            val itemPattern = Regex(
                """"([^"]+)"\s*:\s*\{\s*"url"\s*:\s*"([^"]+)"""",
                RegexOption.DOT_MATCHES_ALL,
            )
            itemPattern.findAll(qualities).forEach { match ->
                val label = match.groupValues[1]
                val rawUrl = match.groupValues[2]
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")
                val videoUrl = absolute(rawUrl) ?: rawUrl
                if (videoUrl.startsWith("http")) {
                    output += Video(
                        videoUrl = videoUrl,
                        videoTitle = "$name $label",
                        resolution = label.filter { it.isDigit() }.toIntOrNull(),
                        headers = headers(hoster.hosterUrl),
                        subtitleTracks = subtitleTracks,
                    )
                }
            }
        }

        if (output.isEmpty()) {
            val fallback = Regex(
                """const\s+fallbackUrl\s*=\s*"([^"]+)"""",
            ).find(html)?.groupValues?.get(1)

            fallback?.let { value ->
                val rawUrl = value.replace("\\/", "/").replace("\\u0026", "&")
                val videoUrl = absolute(rawUrl) ?: rawUrl
                if (videoUrl.startsWith("http")) {
                    output += Video(
                        videoUrl = videoUrl,
                        videoTitle = "$name Standard",
                        headers = headers(hoster.hosterUrl),
                        subtitleTracks = subtitleTracks,
                    )
                }
            }
        }

        return output.distinctBy { it.videoUrl }
    }
}
