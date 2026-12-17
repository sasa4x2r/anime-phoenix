package com.instinct.myseed

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder

class MySeedProvider : MainAPI() {

    override var mainUrl = "https://myseed.sbs"
    override var name = "MySeed"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.AnimeMovie, TvType.Others)

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    private fun headers(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to referer
    )

    // Cloudstream pairs are (data to name): the first value is the request key, the second is the row label.
    override val mainPage = mainPageOf(
        "recently" to "أضيف حديثاً",
        "trend" to "الأكثر مشاهدة",
        "category/arabic-movies" to "أفلام عربية",
        "category/foreign-movies" to "أفلام أجنبية",
        "category/مسلسلات-كوريه" to "مسلسلات كورية"
    )

    private fun encodePath(path: String): String =
        path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = encodePath(request.data)
        val url = if (page <= 1) "$mainUrl/$path/" else "$mainUrl/$path/page/$page/"
        val items = parseBlocks(Http.get(url, headers()))
        return newHomePageResponse(request.name, items)
    }

    private fun parseBlocks(html: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        if (html.isBlank()) return out
        val doc = Jsoup.parse(html)
        for (a in doc.select("a.movie__block")) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank()) continue
            val title = a.attr("title").ifBlank { a.text().trim() }
            if (title.isBlank()) continue
            val img = a.selectFirst("img")?.let { it.absUrl("src").ifBlank { it.attr("src") } }
            val r = newMovieSearchResponse(title, href, TvType.Movie)
            r.posterUrl = img
            out.add(r)
        }
        return out
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        return parseBlocks(Http.get("$mainUrl/find/?word=$q&type=", headers()))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun isoMinutes(d: String): Int? {
        if (d.isBlank()) return null
        val m = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?""").find(d) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: 0
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val total = h * 60 + min
        return if (total > 0) total else null
    }

    override suspend fun load(url: String): LoadResponse? {
        val html = Http.get(url, headers())
        if (html.isBlank() || html.contains("Just a moment", true)) return null
        val doc = Jsoup.parse(html, url)

        var title = doc.title().substringBefore("|").trim()
        var plot: String? = null
        var poster: String? = null
        var year: Int? = null
        var duration: Int? = null
        val tags = ArrayList<String>()

        for (el in doc.select("script[type=application/ld+json]")) {
            val raw = el.data()
            if (!raw.contains("@type")) continue
            try {
                val root = JSONObject(raw)
                val nodes = root.optJSONArray("@graph") ?: JSONArray().put(root)
                for (i in 0 until nodes.length()) {
                    val n = nodes.optJSONObject(i) ?: continue
                    when (n.optString("@type")) {
                        "Movie", "TVSeries", "TVEpisode" -> {
                            if (n.optString("name").isNotBlank()) title = n.optString("name")
                            if (n.optString("description").isNotBlank()) plot = n.optString("description")
                            when (val img = n.opt("image")) {
                                is String -> if (img.isNotBlank()) poster = img
                                is JSONObject -> if (img.optString("url").isNotBlank()) poster = img.optString("url")
                                is JSONArray -> if (img.optString(0).isNotBlank()) poster = img.optString(0)
                            }
                            isoMinutes(n.optString("duration"))?.let { duration = it }
                            n.optString("datePublished").take(4).toIntOrNull()?.let { year = it }
                            n.optJSONArray("genre")?.let { g ->
                                for (j in 0 until g.length()) {
                                    val v = g.optString(j)
                                    if (v.isNotBlank() && !tags.contains(v)) tags.add(v)
                                }
                            }
                        }
                        "VideoObject" -> {
                            val thumb = n.opt("thumbnailUrl")
                            if (poster == null && thumb is String && thumb.isNotBlank()) poster = thumb
                        }
                    }
                }
            } catch (e: Exception) {
            }
        }
        if (poster == null) poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        if (title.isBlank()) title = "MySeed"

        val watch = url.trimEnd('/') + "/watch/"
        return newMovieLoadResponse(title, url, TvType.Movie, watch) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
        }
    }

    private suspend fun emit(callback: (ExtractorLink) -> Unit, url: String, quality: Int, label: String) {
        callback.invoke(
            newExtractorLink(
                source = name,
                name = label,
                url = url,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/"
                this.quality = quality
            }
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = 0
        var quality = 0

        val watchHtml = Http.get(data, headers())
        if (watchHtml.contains("Just a moment", true)) return false
        Regex("""(\d{3,4})p""").find(watchHtml)?.let { quality = it.groupValues[1].toIntOrNull() ?: 0 }

        // 1. watch page -> /vids.php?t=... -> player-gateway iframe -> <source src="...mp4">
        if (watchHtml.isNotBlank()) {
            val vidsPath = Regex("""(?:src|data-src)=["']([^"']*vids\.php[^"']*)["']""").find(watchHtml)?.groupValues?.get(1)
            if (!vidsPath.isNullOrBlank()) {
                val vidsUrl = if (vidsPath.startsWith("http")) vidsPath else mainUrl + vidsPath
                val vidsHtml = Http.get(vidsUrl, headers(data))
                val gateway = Regex("""(?:src|data-src)=["']([^"']*player-gateway\.php[^"']*)["']""")
                    .find(vidsHtml)?.groupValues?.get(1)?.replace("&amp;", "&")
                if (!gateway.isNullOrBlank()) {
                    val gw = if (gateway.startsWith("http")) gateway else "https:$gateway"
                    val gwHtml = Http.get(gw, headers("$mainUrl/"))
                    for (m in Regex("""https?://[^"'\s<>]+\.mp4[^"'\s<>]*""").findAll(gwHtml)) {
                        emit(callback, m.value, quality, "MySeed")
                        emitted++
                    }
                }
            }
        }

        // 2. fallback: the JSON-LD contentUrl on the details page (mainUrl/video/{id}.mp4)
        if (emitted == 0) {
            val details = Http.get(data.trimEnd('/').removeSuffix("/watch"), headers())
            for (m in Regex("""https?://[^"'\s<>]+\.mp4[^"'\s<>]*""").findAll(details)) {
                emit(callback, m.value, quality, "MySeed (schema)")
                emitted++
            }
        }
        return emitted > 0
    }
}
