package com.instinct.qfilm

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

class QFilmProvider : MainAPI() {

    override var mainUrl = "https://a.qfilm.tv"
    override var name = "QFilm"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie)

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val HERO = "hero"
        private const val LATEST = "latest"
        private const val CAT = "cat:"

        // Hosts that hand back a player page with no direct media URL. They need a WebView,
        // which a plugin cannot drive, so they are skipped instead of costing the user a wait.
        private val WEBVIEW_ONLY = listOf("ok.ru", "vk.ru", "vk.com", "abyssplayer.com", "vidara.to", "vidaraa.cc", "bysetayico.com")
    }

    private fun headers(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to referer
    )

    private fun resolve(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (s.startsWith("//")) s = "https:$s"
        if (!s.startsWith("http")) s = if (s.startsWith("/")) "$mainUrl$s" else "$mainUrl/$s"
        return s
    }

    private fun vidOf(url: String): String? =
        Regex("""[?&]vid=([0-9a-zA-Z]+)""").find(url)?.groupValues?.get(1)

    private fun bigPoster(vid: String) = "$mainUrl/social-thumb.php?vid=$vid"

    override val mainPage = mainPageOf(
        mainPage(HERO, "مميز", true),
        mainPage(LATEST, "أحدث الإضافات"),
        mainPage(CAT + "foreign-movies", "أفلام أجنبي"),
        mainPage(CAT + "aflam-araby", "أفلام عربي"),
        mainPage(CAT + "2026-movies", "أفلام 2026"),
        mainPage(CAT + "egyptian-movies", "أفلام مصرية"),
        mainPage(CAT + "dubbed-movies", "أفلام مدبلجة"),
        mainPage(CAT + "anime-movies", "أنيميشن"),
        mainPage(CAT + "indian-movies", "أفلام هندي"),
        mainPage(CAT + "turkish-movies", "أفلام تركية")
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        if (page > 1 && (data == HERO || data == LATEST)) {
            return newHomePageResponse(request.name, emptyList<SearchResponse>())
        }
        val items = when {
            data == HERO -> {
                val res = Http.getResponse("$mainUrl/", headers())
                parseHero(res.body, res.finalUrl)
            }
            data == LATEST -> {
                val res = Http.getResponse("$mainUrl/rss.php", headers())
                parseFeed(res.body)
            }
            data.startsWith(CAT) -> {
                val slug = data.removePrefix(CAT)
                val res = Http.getResponse("$mainUrl/category.php?cat=$slug&page=$page", headers("$mainUrl/category.php?cat=$slug"))
                parseCards(res.body, res.finalUrl)
            }
            else -> emptyList()
        }
        return newHomePageResponse(request.name, items)
    }

    /** The site's own featured strip: div.header-featured-box > a.header-featured-item. */
    private fun parseHero(html: String, base: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        if (html.isBlank()) return out
        val doc = Jsoup.parse(html, base)
        for (a in doc.select("a.header-featured-item")) {
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val vid = vidOf(href) ?: continue
            var title = a.selectFirst(".header-featured-name")?.text()?.trim().orEmpty()
            if (title.isBlank()) title = a.attr("title").trim()
            if (title.isBlank()) continue
            val r = newMovieSearchResponse(cleanTitle(title), resolve(href), TvType.Movie)
            r.posterUrl = bigPoster(vid)
            out.add(r)
        }
        return out
    }

    /** rss.php gives the 20 newest films with title, poster and duration, no HTML parsing needed. */
    private fun parseFeed(xml: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        if (xml.isBlank()) return out
        for (item in Regex("""<item\b.*?</item>""", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val block = item.value
            val vid = Regex("""vid=([0-9a-zA-Z]+)""").find(block)?.groupValues?.get(1) ?: continue
            val raw = Regex("""<media:title>(.*?)</media:title>""", RegexOption.DOT_MATCHES_ALL)
                .find(block)?.groupValues?.get(1)?.trim().orEmpty()
            if (raw.isBlank()) continue
            val thumb = Regex("""<media:thumbnail[^>]*url="([^"]+)"""")
                .find(block)?.groupValues?.get(1)
            val r = newMovieSearchResponse(cleanTitle(raw), "$mainUrl/watch.php?vid=$vid", TvType.Movie)
            r.posterUrl = thumb ?: bigPoster(vid)
            out.add(r)
        }
        return out
    }

    /** Grid cards: li.col-xs-6 .thumbnail, real poster in img[data-echo] (src is a lazy placeholder). */
    private fun parseCards(html: String, base: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        if (html.isBlank()) return out
        val doc: Document = Jsoup.parse(html, base)
        val seen = HashSet<String>()
        for (card in doc.select("li .thumbnail")) {
            val a = card.selectFirst("a[href*='watch.php']") ?: continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            val vid = vidOf(href) ?: continue
            if (!seen.add(vid)) continue
            val title = a.attr("title").trim().ifBlank { a.text().trim() }
            if (title.isBlank()) continue
            val img = card.selectFirst("img")
            val poster = img?.attr("data-echo")?.ifBlank { null } ?: img?.attr("src")?.ifBlank { null }
            val r = newMovieSearchResponse(cleanTitle(title), resolve(href), TvType.Movie)
            r.posterUrl = poster
            out.add(r)
        }
        return out
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.trim()
        t = t.replaceFirst(Regex("^\\s*مشاهدة\\s+(فيلم|مسلسل)\\s*"), "")
        t = t.replace(Regex("""\s*[\[(]?\s*\b(19|20)\d{2}\b\s*[\])]?\s*"""), " ")
        t = t.replace(Regex("""\s*(مترجم|مدبلج|اون\s?لاين|اونلاين|كامل|HD|FHD|WEB-?DL|Blu-?Ray)\b.*$""", RegexOption.IGNORE_CASE), "")
        t = t.trim().trim('(', ')', '[', ']', '-', ':').trim()
        return t.ifBlank { raw.trim() }
    }

    private fun yearOf(raw: String): Int? =
        Regex("""\b(19|20)\d{2}\b""").find(raw)?.value?.toIntOrNull()

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val res = Http.getResponse("$mainUrl/search.php?keywords=$q", headers())
        return parseCards(res.body, res.finalUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val res = Http.getResponse(resolve(url), headers())
        val html = res.body
        if (html.isBlank() || html.contains("Just a moment", true)) return null
        val canonical = res.finalUrl
        val vid = vidOf(canonical) ?: vidOf(url) ?: return null
        val doc = Jsoup.parse(html, canonical)

        val block = Regex("""var\s+pm_video_data\s*=\s*\{.*?\n\}""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.value.orEmpty()

        fun field(key: String): String {
            val m = Regex("""$key\s*:\s*(?:"([^"]*)"|'([^']*)'|([\w.]+))""").find(block) ?: return ""
            return m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
        }

        val rawTitle = field("title").ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
        val title = cleanTitle(rawTitle).ifBlank { "QFilm" }
        val seconds = field("duration").toIntOrNull() ?: 0
        val plot = doc.selectFirst("div.MetaDesc")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.ifBlank { null }
        val poster = field("thumb_url").ifBlank { "$mainUrl/uploads/thumbs/$vid-1.jpg" }

        return newMovieLoadResponse(title, "$mainUrl/watch.php?vid=$vid", TvType.Movie, "$mainUrl/watch.php?vid=$vid") {
            this.posterUrl = bigPoster(vid)
            this.plot = plot
            this.year = yearOf(rawTitle)
            this.duration = if (seconds > 0) seconds / 60 else null
            this.tags = listOf("أفلام")
            if (poster.isNotBlank()) this.backgroundPosterUrl = poster
        }
    }

    /** Dean Edwards packer used by the mirror pages (eval(function(p,a,c,k,e,d){...}('...',a,c,'k|k'))). */
    private fun unpack(src: String): String {
        val m = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(src) ?: return src
        val p = m.groupValues[1].replace("\\'", "'").replace("\\\"", "\"")
        val a = m.groupValues[2].toIntOrNull() ?: return src
        val k = m.groupValues[4].split("|")
        return Regex("""\b[0-9a-zA-Z]{1,6}\b""").replace(p) { mo ->
            val w = mo.value
            val n = w.toIntOrNull(a)
            if (n != null && n < k.size && k[n].isNotEmpty()) k[n] else w
        }
    }

    private fun serverLinks(page: String): List<Pair<String, Int>> {
        val found = LinkedHashMap<String, Int>()
        for (m in Regex("""file\s*:\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']\s*,\s*label\s*:\s*["'](\d{3,4})p""").findAll(page)) {
            found[m.groupValues[1]] = m.groupValues[2].toIntOrNull() ?: 0
        }
        for (m in Regex("""(?:file|src)\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""").findAll(page)) {
            val k1 = m.groupValues[1]
            if (!found.containsKey(k1)) found[k1] = 0
        }
        if (found.isEmpty()) {
            for (m in Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""").findAll(page)) {
                val k2 = m.groupValues[0]
                if (!found.containsKey(k2)) found[k2] = 0
            }
        }
        return found.map { Pair(it.key, it.value) }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val watchUrl = resolve(data)
        val vid = vidOf(watchUrl) ?: return false
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        val embed = Http.get(embedUrl, headers(watchUrl))
        if (embed.isBlank() || embed.contains("Just a moment", true)) return false

        val servers = Regex("""<option value="([^"]+)">\s*([^<]*)""")
            .findAll(embed)
            .map { Pair(it.groupValues[2].trim().ifBlank { "سيرفر" }, it.groupValues[1].replace("&amp;", "&")) }
            .toList()
        if (servers.isEmpty()) return false

        var emitted = 0
        for ((label, serverUrl) in servers) {
            val host = try {
                java.net.URL(serverUrl).host.lowercase()
            } catch (e: Exception) {
                continue
            }
            if (WEBVIEW_ONLY.any { host == it || host.endsWith(".$it") }) continue

            val page = unpack(Http.get(serverUrl, headers(watchUrl)))
            if (page.isBlank()) continue
            for ((link, quality) in serverLinks(page)) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name - $label",
                        url = link,
                        type = if (link.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = serverUrl
                        this.quality = quality
                    }
                )
                emitted++
            }
            if (emitted >= 12) break
        }
        return emitted > 0
    }
}
