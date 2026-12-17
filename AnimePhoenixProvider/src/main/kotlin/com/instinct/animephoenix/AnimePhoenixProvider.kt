package com.instinct.animephoenix

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType

import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AnimePhoenixProvider : MainAPI() {

    override var mainUrl = "https://anime-phoenix.com"
    override var name = "Anime Phoenix"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Movie)

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val PUBLIC_KEY = "c8052e98457156515d839dd050a95ac1b862437995778d89422a45f117478009"
    }

    private fun headers(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to referer
    )

    // Cloudstream pairs are (data to name): the first value is the request key, the second is the row label.
    override val mainPage = mainPageOf(
        "animes" to "أحدث الأنمي",
        "episodes" to "أحدث الحلقات",
        "movies" to "أفلام"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when (request.data) {
            "animes" -> sitemapEntries("sitemap-animes.xml", "/animes/", TvType.Anime, 40)
            "movies" -> sitemapEntries("sitemap-movies.xml", "/movies/", TvType.Movie, 40)
            else -> latestEpisodes(40)
        }
        return newHomePageResponse(request.name, items)
    }

    private suspend fun sitemap(name: String): List<Pair<String, String>> {
        val xml = Http.get("$mainUrl/$name", headers())
        val out = ArrayList<Pair<String, String>>()
        val re = Regex("<loc>([^<]+)</loc>\\s*<lastmod>([^<]+)</lastmod>")
        re.findAll(xml).forEach { out.add(it.groupValues[1].trim() to it.groupValues[2].trim()) }
        out.sortByDescending { it.second }
        return out
    }

    private fun slugOf(url: String): String = url.trimEnd('/').substringAfterLast('/')

    private fun prettyTitle(slug: String): String =
        slug.split('-').filter { it.isNotBlank() }
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercaseChar() } }

    private suspend fun sitemapEntries(
        file: String,
        path: String,
        type: TvType,
        limit: Int
    ): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        for ((url, _) in sitemap(file).take(limit)) {
            val slug = slugOf(url)
            if (slug.isBlank()) continue
            val link = "$mainUrl$path$slug"
            out.add(
                if (type == TvType.Movie) newMovieSearchResponse(prettyTitle(slug), link, type)
                else newAnimeSearchResponse(prettyTitle(slug), link, type)
            )
        }
        return out
    }

    private suspend fun latestEpisodes(limit: Int): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for ((url, _) in sitemap("sitemap-episodes-3.xml")) {
            val slug = slugOf(url)
            val anime = Regex("^(.*)-episode-\\d+$").find(slug)?.groupValues?.get(1) ?: continue
            if (!seen.add(anime)) continue
            out.add(newAnimeSearchResponse(prettyTitle(anime), "$mainUrl/animes/$anime", TvType.Anime))
            if (out.size >= limit) break
        }
        return out
    }

    private fun hmac(key: String, msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(msg.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        try {
            val ts = System.currentTimeMillis() / 1000
            val canonical = "$ts:$query:all:::::1:relevance"
            val sig = hmac(PUBLIC_KEY, canonical)
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "$mainUrl/api/search.php?q=$q&dropdown=0&type=all&page=1"
            val res = Http.get(url, headers() + mapOf("X-PX-Timestamp" to ts.toString(), "X-PX-Signature" to sig))
            val arr = JSONObject(res).optJSONObject("data")?.optJSONArray("results") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val slug = o.optString("slug")
                val kind = o.optString("item_type")
                val link = o.optString("url").ifBlank {
                    when (kind) {
                        "movie" -> if (slug.isNotBlank()) "$mainUrl/movies/$slug" else ""
                        "tvshow" -> if (slug.isNotBlank()) "$mainUrl/animes/$slug" else ""
                        else -> ""
                    }
                }
                if (link.isBlank()) continue
                val title = o.optString("title_ar").ifBlank { o.optString("title_en") }
                    .ifBlank { prettyTitle(slugOf(link)) }
                val poster = o.optString("thumbnail_url").ifBlank { null }
                if (kind == "movie") {
                    val r = newMovieSearchResponse(title, link, TvType.Movie)
                    r.posterUrl = poster
                    out.add(r)
                } else {
                    val r = newAnimeSearchResponse(title, link, TvType.Anime)
                    r.posterUrl = poster
                    out.add(r)
                }
            }
        } catch (e: Exception) {
            // search endpoint unavailable - empty result instead of a crash
        }
        return out
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val html = Http.get(url, headers())
        if (html.contains("Just a moment", true)) return null
        val doc = Jsoup.parse(html, url)

        var title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        var poster: String? = null
        var plot: String? = null
        var year: Int? = null
        var isMovie = url.contains("/movies/")
        val tags = ArrayList<String>()

        for (el in doc.select("script[type=application/ld+json]")) {
            val raw = el.data()
            if (!raw.contains("@type")) continue
            try {
                val o = JSONObject(raw)
                val t = o.optString("@type")
                if (t != "TVSeries" && t != "Movie") continue
                if (title.isBlank()) title = o.optString("name")
                if (poster == null) poster = o.optString("image").ifBlank { null }
                if (plot == null) plot = o.optString("description").ifBlank { null }
                val g = o.optJSONArray("genre")
                if (g != null) for (i in 0 until g.length()) {
                    val v = g.optString(i)
                    if (v.isNotBlank() && !tags.contains(v)) tags.add(v)
                }
                if (t == "Movie") isMovie = true
            } catch (e: Exception) {
            }
        }
        if (poster == null) poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        if (title.isBlank()) title = prettyTitle(slugOf(url))
        Regex("(20\\d\\d)").find(doc.title())?.let { year = it.groupValues[1].toIntOrNull() }

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
            }
        }

        val episodes = ArrayList<Episode>()
        val seen = HashSet<String>()
        for (a in doc.select("a.FJ-EpPill")) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank() || !seen.add(href)) continue
            val n = Regex("-episode-(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val ep = newEpisode(href)
            ep.episode = n
            if (n > 0) ep.name = "الحلقة $n"
            episodes.add(ep)
        }
        episodes.sortBy { it.episode ?: 0 }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.episodes = mapOf<DubStatus, List<Episode>>(DubStatus.Subbed to episodes).toMutableMap()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = Http.get(data, headers())
        if (html.contains("Just a moment", true)) return false

        var emitted = 0
        for ((id, payload) in PxVault.extract(html)) {
            try {
                val o = JSONObject(payload)
                val link = o.optString("link")
                if (!link.startsWith("http")) continue
                val serverName = o.optString("name").ifBlank { "Phoenix $id" }
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = serverName,
                        url = link,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = 1080
                    }
                )
                emitted++
            } catch (e: Exception) {
            }
        }

        if (emitted == 0) {
            val re = Regex("<source[^>]+src=[\"']([^\"']+\\.mkv[^\"']*)[\"']", RegexOption.IGNORE_CASE)
            for (m in re.findAll(html)) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "Phoenix Server",
                        url = m.groupValues[1],
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = 1080
                    }
                )
                emitted++
            }
        }
        return emitted > 0
    }
}
