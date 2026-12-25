package eu.kanade.tachiyomi.animeextension.ar.vodu

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import kotlinx.coroutines.CancellationException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Vodu : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Vodu"
    override val lang = "ar"
    override val baseUrl = "https://movie.vodu.me"
    override val supportsLatest = true

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    override val headers: Headers
        get() = Headers.headersOf("User-Agent", ua, "Referer", "$baseUrl/", "Accept-Language", "ar,en-US;q=0.9")

    private fun abs(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val clean = url.replace("&amp;", "&").trim()
        return baseUrl.toHttpUrl().resolve(clean)?.toString()
    }

    private suspend fun doc(url: String, referer: String = baseUrl): Document? = try {
        val requestHeaders = headers.newBuilder().set("Referer", referer).build()
        val response = client.get(url.toHttpUrl(), requestHeaders, ensureSuccess = false)
        if (!response.isSuccessful) null else Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.toAnime(): SAnime? {
        val link = abs(attr("href")) ?: return null
        if (!link.contains("/item/")) return null
        val title = selectFirst("p.truncate")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        if (title.isBlank()) return null
        return SAnime.create().apply {
            url = link
            this.title = title
            thumbnail_url = abs(selectFirst("img")?.let { it.attr("src").ifBlank { it.attr("data-src") } })
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val d = doc(baseUrl) ?: return AnimesPage(emptyList(), false)
        val items = d.select("div:has(h2.tv-row-title) a[href*='/item/']")
            .mapNotNull { it.toAnime() }.distinctBy { it.url }
            .ifEmpty { d.select("div.grid a[href*='/item/']").mapNotNull { it.toAnime() }.distinctBy { it.url } }
        return AnimesPage(items, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page == 1) "$baseUrl/movies" else "$baseUrl/movies?p=$page"
        val d = doc(url) ?: return AnimesPage(emptyList(), false)
        val items = d.select("div.grid a[href*='/item/']").mapNotNull { it.toAnime() }.distinctBy { it.url }
        return AnimesPage(items, d.selectFirst("a[rel=next], a:contains(›)") != null)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val d = doc("$baseUrl/search?q=$q&sort=newest&sortBy=adddate&sortType=desc&p=$page")
            ?: return AnimesPage(emptyList(), false)
        val items = d.select("div.grid a[href*='/item/']").mapNotNull { it.toAnime() }.distinctBy { it.url }
        return AnimesPage(items, d.selectFirst("a[rel=next], a:contains(›)") != null)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val d = doc(anime.url) ?: throw Exception("Vodu: تعذر فتح صفحة العمل")
        return anime.apply {
            title = d.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: title
            thumbnail_url = abs(d.selectFirst("div.w-32 img")?.attr("src")) ?: thumbnail_url
            description = d.selectFirst("p.max-w-2xl")?.text()?.trim()
            genre = d.selectFirst("p:contains(Genres:)")?.text()?.removePrefix("Genres:")?.trim()
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val d = doc(anime.url) ?: return emptyList()
        val panels = d.select("div[id^=seasonPanel_]")
        if (panels.isNotEmpty()) {
            return panels.flatMapIndexed { seasonIndex, panel ->
                panel.select("a[href*='/play/episode/']").mapIndexedNotNull { epIndex, a ->
                    val href = abs(a.attr("href")) ?: return@mapIndexedNotNull null
                    val label = a.selectFirst("p.font-semibold")?.text()?.trim() ?: "Episode ${epIndex + 1}"
                    SEpisode.create().apply {
                        url = href
                        name = label
                        season = seasonIndex + 1
                        episode_number = (epIndex + 1).toFloat()
                        preview_url = anime.thumbnail_url
                    }
                }
            }.reversed()
        }
        val play = abs(d.selectFirst("a[href*='/play/']")?.attr("href"))
            ?: anime.url.replace("/item/", "/play/")
        return listOf(SEpisode.create().apply {
            url = play
            name = "تشغيل"
            episode_number = 1f
            preview_url = anime.thumbnail_url
        })
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "Vodu"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val d = doc(hoster.hosterUrl, hoster.hosterUrl) ?: return emptyList()
        val html = d.html()
        val qualities = Regex("""const\\s+qualitiesRaw\\s*=\\s*(\\{.*?\\});""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
        val out = mutableListOf<Video>()
        if (!qualities.isNullOrBlank()) {
            val pattern = Regex(""""([^"]+)"\\s*:\\s*\\{\\s*"url"\\s*:\\s*"([^"]+)"""")
            pattern.findAll(qualities).forEach { m ->
                val label = m.groupValues[1]
                val raw = m.groupValues[2].replace("\\\\/", "/")
                out += Video(
                    videoUrl = abs(raw) ?: raw,
                    videoTitle = "Vodu $label",
                    resolution = label.filter { it.isDigit() }.toIntOrNull(),
                    headers = Headers.headersOf("User-Agent", ua, "Referer", "$baseUrl/"),
                )
            }
        }
        if (out.isEmpty()) {
            val fallback = Regex("""const\\s+fallbackUrl\\s*=\\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            fallback?.let {
                val raw = it.replace("\\\\/", "/")
                out += Video(
                    videoUrl = abs(raw) ?: raw,
                    videoTitle = "Vodu",
                    headers = Headers.headersOf("User-Agent", ua, "Referer", "$baseUrl/"),
                )
            }
        }
        return out.distinctBy { it.videoUrl }
    }
}