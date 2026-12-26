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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
        val href = attr("abs:href").ifBlank { return null }
        if (!href.startsWith(baseUrl)) return null
        val path = href.substringAfter(baseUrl).substringBefore("?").trimEnd('/')
        // Only anime detail pages: /anime/<slug>; exclude genre/filter pages.
        if (!path.matches(Regex("^/anime/[^/]+$"))) return null
        val img = selectFirst("img") ?: return null
        val image = img.attr("abs:data-src")
            .ifBlank { img.attr("abs:data-lazy-src") }
            .ifBlank { img.attr("abs:src") }
            .takeIf { it.startsWith("http") } ?: return null
        val title = selectFirst("h2,h3,.title,.anime-title")?.text()?.trim().orEmpty()
            .ifBlank { img.attr("alt").trim() }
            .ifBlank { attr("title").trim() }
            .replace(Regex("""\s+"""), " ")
        if (title.isBlank()) return null
        return SAnime.create().apply {
            url = href.substringBefore("#")
            this.title = title
            thumbnail_url = image
        }
    }

    private fun Document.animeCards(): List<SAnime> =
        select("a[href*='/anime/']").mapNotNull { it.toAnime() }.distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val doc = page("$baseUrl/anime?page=$page")
            ?: return AnimesPage(emptyList(), false)
        val items = doc.animeCards()
        val hasNext = doc.select("a[href]").any {
            it.text().contains("التالي") || it.attr("rel").contains("next", true)
        }
        return AnimesPage(items, hasNext && items.isNotEmpty())
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val doc = page("$baseUrl/latest?page=$page")
            ?: return AnimesPage(emptyList(), false)
        val items = doc.animeCards()
        val hasNext = doc.select("a[href]").any {
            it.text().contains("التالي") || it.attr("rel").contains("next", true)
        }
        return AnimesPage(items, hasNext && items.isNotEmpty())
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = page("$baseUrl/?s=$q&page=$page") ?: return AnimesPage(emptyList(), false)
        val items = doc.animeCards()
        return AnimesPage(items, doc.selectFirst("a[rel=next],a.next") != null)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = page(anime.url) ?: return anime
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = doc.selectFirst("meta[name=description]")?.attr("content")
            ?: doc.selectFirst("article p,.description,.synopsis")?.text()
        return anime.apply {
            if (title.isNotBlank()) this.title = title
            if (!description.isNullOrBlank()) this.description = description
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
        }.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = page(episode.url) ?: return emptyList()
        val candidates = linkedMapOf<String, String>()
        val urlPattern = Regex("""https?://[^\s"'<>]+""")
        val relativePattern = Regex("""(?:"|')((?:/|\.\/|\.\./)(?:embed|player|watch|server|video)[^"'\s]*)["']""", RegexOption.IGNORE_CASE)
        val episodeBase = runCatching { episode.url.toHttpUrl() }.getOrNull() ?: return emptyList()

        // AnimeNest server lists may store each mirror in li[data-watch],
        // rather than in an anchor href or iframe src.
        val selectors = "li[data-watch], [data-watch], a[href], iframe[src], button, [role=tab], [data-src], [data-link], [data-url], [data-embed], [data-embed-url], [data-server-url], [data-hoster], [onclick], [value]"
        for (el in doc.select(selectors)) {
            val label = el.selectFirst(".watch-server-name, .server-name, .server, .name")?.text()?.trim().orEmpty()
                .ifBlank { el.text().trim() }
                .ifBlank { el.attr("title") }
                .ifBlank { el.attr("data-server") }
                .ifBlank { el.attr("aria-label") }
                .ifBlank { "مشغل" }
            val values = mutableListOf<String>()
            listOf(
                "href", "src", "data-watch", "data-src", "data-link", "data-url", "data-embed",
                "data-embed-url", "data-server-url", "data-hoster", "onclick", "value",
            ).forEach { key ->
                val value = el.attr(key).trim()
                if (value.isNotEmpty()) {
                    values += value
                    urlPattern.findAll(value).forEach { values += it.value }
                    relativePattern.findAll(value).forEach { values += it.groupValues[1] }
                }
            }

            for (rawValue in values) {
                val raw = rawValue.trim().replace("&amp;", "&")
                val resolved = runCatching {
                    when {
                        raw.startsWith("//") -> "https:$raw"
                        raw.startsWith("http://") || raw.startsWith("https://") -> raw
                        raw.startsWith("/") || raw.startsWith("./") || raw.startsWith("../") ->
                            episodeBase.resolve(raw)?.toString().orEmpty()
                        else -> ""
                    }
                }.getOrDefault("")
                if (!resolved.startsWith("http")) continue

                val host = runCatching { resolved.toHttpUrl().host }.getOrDefault("")
                if (host.contains("facebook.com") || host.contains("twitter.com") ||
                    host.contains("instagram.com") || host.contains("t.me")) continue
                if (resolved.contains("/episode/") || resolved.contains("/anime/")) continue

                // Keep same-site embed/player endpoints; they may redirect to the actual server.
                if (host.endsWith("animenest.co") &&
                    !Regex("""/(?:embed|player|watch|server|video)(?:/|\\?|$)""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(resolved.substringAfter("animenest.co"))) continue

                candidates.putIfAbsent(resolved, label)
            }
        }

        return candidates.map { (url, label) ->
            Hoster(
                hosterUrl = url,
                hosterName = label,
                memo = buildJsonObject { put("episode", episode.url) },
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeReferer = hoster.memo["episode"]?.jsonPrimitive?.contentOrNull ?: baseUrl
        val streamRegex = Regex("""https?://[^\s"'<>\\]+?(?:\.(?:m3u8|mp4)\b|\bmaster\.txt\b)[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
        val found = linkedMapOf<String, String>()
        val visited = mutableSetOf<String>()

        suspend fun collect(url: String, referer: String, depth: Int) {
            val link = url.trim().let { if (it.startsWith("//")) "https:$it" else it }
            if (link.isBlank() || depth > 4 || !visited.add(link)) return
            if (streamRegex.containsMatchIn(link)) {
                found.putIfAbsent(link, referer)
                return
            }

            val host = runCatching { link.toHttpUrl().host.lowercase() }.getOrDefault("")
            if (host.contains("share4max") || host.contains("megamax")) {
                val mirrors = inertiaMirrorLinks(link, referer)
                for (mirror in mirrors) collect(mirror, link, depth + 1)
                if (mirrors.isNotEmpty()) return
            }

            val response = playerBody(link, referer) ?: return
            val html = response.first
            val finalUrl = response.second
            val unpacked = unpackPackedJs(html).orEmpty()
            val content = (html + "\n" + unpacked).replace("\\/", "/").replace("\\u0026", "&")

            streamRegex.findAll(content).forEach { match ->
                val media = match.value.replace("&amp;", "&").trimEnd(')', ';', ',')
                found.putIfAbsent(media, finalUrl)
            }

            val doc = Jsoup.parse(html, finalUrl)
            doc.select("video[src], video source[src], source[src]").forEach { el ->
                val media = el.attr("abs:src").ifBlank { el.attr("src") }
                if (streamRegex.containsMatchIn(media)) found.putIfAbsent(media, finalUrl)
            }

            doc.select("iframe[src], iframe[data-src]").forEach { el ->
                val child = el.attr("abs:src").ifBlank { el.attr("abs:data-src") }
                if (child.startsWith("http") && !child.contains("google") &&
                    !child.contains("doubleclick") && !child.contains("googlesyndication")) {
                    collect(child, finalUrl, depth + 1)
                }
            }
        }

        collect(hoster.hosterUrl, episodeReferer, 0)

        return found.map { (mediaUrl, referer) ->
            Video(
                videoUrl = mediaUrl,
                videoTitle = hoster.hosterName,
                resolution = Regex("""(2160|1440|1080|720|480|360)""")
                    .find(mediaUrl)?.value?.toIntOrNull(),
                headers = requestHeaders.newBuilder().set("Referer", referer).build(),
            )
        }.distinctBy { it.videoUrl }
    }

    private suspend fun inertiaMirrorLinks(url: String, referer: String): List<String> {
        val first = playerBody(url, referer) ?: return emptyList()
        val script = Jsoup.parse(first.first, first.second).selectFirst("script[data-page=app]")
            ?.let { it.data().ifBlank { it.html() } }
            ?.takeIf { it.isNotBlank() } ?: return emptyList()

        val version = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(script)
                .jsonObject["version"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return emptyList()

        val partial = playerBody(
            url,
            referer,
            mapOf(
                "X-Inertia" to "true",
                "X-Inertia-Partial-Component" to "files/mirror/video",
                "X-Inertia-Partial-Data" to "streams",
                "X-Inertia-Version" to version,
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "application/json, text/plain, */*",
            ),
        ) ?: return emptyList()

        return runCatching {
            val data = kotlinx.serialization.json.Json.parseToJsonElement(partial.first)
                .jsonObject["props"]?.jsonObject
                ?.get("streams")?.jsonObject?.get("data")?.jsonArray
                ?: return@runCatching emptyList()
            data.flatMap { quality ->
                quality.jsonObject["mirrors"]?.jsonArray?.mapNotNull { mirror ->
                    mirror.jsonObject["link"]?.jsonPrimitive?.contentOrNull?.let {
                        when {
                            it.startsWith("//") -> "https:$it"
                            it.startsWith("http://") || it.startsWith("https://") -> it
                            else -> null
                        }
                    }
                } ?: emptyList()
            }.distinct()
        }.getOrDefault(emptyList())
    }

    private suspend fun playerBody(
        url: String,
        referer: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Pair<String, String>? = try {
        val headers = requestHeaders.newBuilder().set("Referer", referer).apply {
            extraHeaders.forEach { (key, value) -> set(key, value) }
        }.build()
        val response = client.get(url.toHttpUrl(), headers, ensureSuccess = false)
        if (response.isSuccessful) {
            response.body.string() to response.request.url.toString()
        } else {
            response.close()
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun unpackPackedJs(html: String): String? {
        val match = PACKED_JS.find(html) ?: return null
        val payload = unescapeJs(match.groupValues[1])
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val words = match.groupValues[4].split('|')
        var result = payload
        for (index in count - 1 downTo 0) {
            val word = words.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: continue
            val encoded = encodeBase(index, radix)
            result = result.replace(Regex("\\b${Regex.escape(encoded)}\\b")) { word }
        }
        return result
    }

    private fun unescapeJs(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                append(when (value[i + 1]) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'b' -> '\b'
                    'f' -> '\u000C'
                    else -> value[i + 1]
                })
                i += 2
            } else {
                append(value[i])
                i++
            }
        }
    }

    private fun encodeBase(value: Int, radix: Int): String {
        if (value == 0) return "0"
        var rest = value
        val out = StringBuilder()
        while (rest > 0) {
            out.insert(0, BASE62[rest % radix])
            rest /= radix
        }
        return out.toString()
    }

    private companion object {
        private const val BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val PACKED_JS = Regex(
            """eval\(function\(p,a,c,k,e,[a-z]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
