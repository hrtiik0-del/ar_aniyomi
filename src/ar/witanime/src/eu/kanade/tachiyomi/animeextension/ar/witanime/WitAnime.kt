package eu.kanade.tachiyomi.animeextension.ar.witanime

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import extensions.utils.Source
import extensions.utils.get
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class WitAnime : Source() {

    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override val name = "WitAnime"
    override val lang = "ar"
    override val baseUrl = "https://witanime.site"
    override val supportsLatest = true

    private fun Element.toAnime(): SAnime? {
        val link = selectFirst("a[href]") ?: return null
        val href = link.attr("abs:href").ifBlank { link.attr("href") }
        val title = selectFirst("h3")?.text()?.trim()
            ?: link.selectFirst("h3")?.text()?.trim()
            ?: link.text().trim()
        if (href.isBlank() || title.isBlank()) return null
        return SAnime.create().apply {
            url = href
            this.title = title
            val image: Element? = select("img").firstOrNull()
            thumbnail_url = image?.let { img ->
                img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { img.absUrl("data-lazy-src") }
            }
        }
    }

    private suspend fun document(url: String): Document {
        val response = client.get(url.toHttpUrl())
        return Jsoup.parse(response.body.string(), response.request.url.toString())
    }

    private fun Document.cards(): List<SAnime> = select("div[data-preview-card]").mapNotNull { it.toAnime() }
        .distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val path = if (page <= 1) "/browse" else "/browse/page/$page"
        val doc = document(baseUrl + path)
        val next = doc.selectFirst("a[rel=next], button[wire:click=nextPage]:not([disabled])") != null
        return AnimesPage(doc.cards(), next)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = document("$baseUrl/new-episodes?page=$page")
        val items = doc.select("a[href*=/watch/]").mapNotNull { element ->
            val title = element.selectFirst("h3")?.text()?.trim().orEmpty()
            val href = element.absUrl("href")
            if (title.isBlank() || href.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                url = href
                this.title = title
                thumbnail_url = element.selectFirst("img")?.absUrl("src")
            }
        }.distinctBy { it.url }
        return AnimesPage(items, doc.selectFirst("a[rel=next]") != null)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val url = "$baseUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build()
        return AnimesPage(document(url.toString()).cards(), false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url)
        val isMovie = anime.url.contains("/movie/")
        val info = doc.select("div.grid > div:has(> span.text-neutral-400 + p)").associate {
            it.selectFirst("> span")?.text().orEmpty() to it.selectFirst("> p")?.text().orEmpty()
        }
        return anime.apply {
            title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: title
            thumbnail_url = doc.selectFirst("img[src*=/posters/]")?.absUrl("src") ?: thumbnail_url
            genre = doc.select("h1 ~ div.flex-wrap > span.rounded-full").eachText().joinToString()
            status = when {
                isMovie -> SAnime.COMPLETED
                doc.selectFirst("h1 ~ div > span.bg-neutral-800")?.text() == "مستمر" -> SAnime.ONGOING
                doc.selectFirst("h1 ~ div > span.bg-neutral-800")?.text() == "مكتمل" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                doc.selectFirst("p.leading-relaxed")?.text()?.let { append(it) }
                info.filterKeys { it != "الاستوديو" }.forEach { (key, value) ->
                    if (key.isNotBlank() && value.isNotBlank()) append("\n").append(key).append(": ").append(value)
                }
            }.trim()
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url)
        val links = doc.select("div[data-episode-list] a[href*=/watch/]")
        val episodes = links.mapNotNull { element ->
            val href = element.absUrl("href")
            if (href.isBlank()) return@mapNotNull null
            val number = href.substringAfterLast("/").toFloatOrNull() ?: 0f
            SEpisode.create().apply {
                url = href
                episode_number = number
                name = "الحلقة ${number.toInt().takeIf { it > 0 } ?: element.text().trim()}"
            }
        }.distinctBy { it.url }.reversed()
        if (episodes.isNotEmpty()) return episodes
        val movie = doc.selectFirst("a[href*=/watch/movie/]")
        if (movie != null) {
            return listOf(
                SEpisode.create().apply {
                    url = movie.absUrl("href")
                    name = "الفيلم"
                    episode_number = 1f
                },
            )
        }
        return emptyList()
    }
}
