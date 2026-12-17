package com.instinct.cimanow

import android.util.Base64
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.WebViewResolver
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.atomic.AtomicReference

/**
 * CimaNow (cimanow.cc).
 *
 * Catalog, search and details are plain WordPress HTML plus a JSON-LD Movie object.
 *
 * Playback is not plain: the play button opens an ad gateway, and the real player page
 * (<post>/watching/?token=<64 hex>) only exists after the ad page's 10 second countdown
 * and a real tap on its "مشاهدة وتحميل" button (the page checks event.isTrusted, so no
 * script can fake it). That is why this provider opens the gateway in a WebView and lets
 * the user tap the site's own button once per playback.
 *
 * The token URL is single-use and dies seconds after it is served, so the page is read
 * inside the WebView by an injected script and returned through scriptCallback. Nothing
 * re-requests the token URL afterwards.
 *
 * NOTE on filenames: the two mirrors do not share a convention. The Cima Now mirror on
 * nanoN.worldcdn.online uses "uploads/YYYY/MM/DD/_Cima-Now.CoM_ Title.Dotted.Year.HD/"
 * with a SPACE after CoM and DOTS between words; the Forafile mirror uses
 * forafile.com/<id>/[Cima-Now.CoM]_Title.Year.HD-1080p.mp4.html with UNDERSCORES.
 * Only the Forafile one is ever exact (it comes from the page); the nano4 path was
 * confirmed on a single film and 404s on the rest of the sample, so it is a bonus guess.
 *
 * The film itself comes from the Forafile mirror: the watching page carries
 * `var ffQualities = {"1":{"Ff1080":"...","Ff720":"...","Ff480":"...","Ff360":"..."}}`,
 * and https://player.forafile.com/api/resolve?data=<base64 of "1080p|url\n720p|url...">
 * answers with direct mp4 URLs (verified 200/206, range support, ftypisom).
 */
class CimaNowProvider : MainAPI() {

    override var mainUrl = "https://cimanow.cc"
    override var name = "CimaNow"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val LATEST = "latest"
        private const val CAT = "cat:"

        private const val CAPTURE_JS = """
            (function(){
              try {
                var h = document.documentElement.outerHTML;
                if (h.indexOf('ffQualities') === -1 && h.indexOf('data-index') === -1) return '';
                var m = h.match(/var\s+ffQualities\s*=\s*(\{[\s\S]*?\});/);
                var w = document.getElementById('watch');
                var d = document.getElementById('download');
                var urls = (h.match(/https?:\/\/[^"'\s<>]*worldcdn\.online[^"'\s<>]*\.mp4[^"'\s<>]*/g) || []).slice(0, 12);
                var payload = JSON.stringify({
                  ff: m ? m[1] : '',
                  watch: w ? w.outerHTML : '',
                  dl: d ? d.outerHTML : '',
                  cdn: urls
                });
                return btoa(unescape(encodeURIComponent(payload)));
              } catch (e) { return ''; }
            })()
        """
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

    override val mainPage = mainPageOf(
        mainPage(LATEST, "أحدث الإضافات"),
        mainPage(CAT + "افلام-اجنبية", "أفلام أجنبية"),
        mainPage(CAT + "افلام-عربية", "أفلام عربية"),
        mainPage(CAT + "المسلسلات", "مسلسلات"),
        mainPage(CAT + "برامج-تلفزيونية", "برامج تلفزيونية"),
        mainPage(CAT + "رمضان", "رمضان"),
        mainPage(CAT + "اطفال", "أطفال")
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val url = when {
            data == LATEST -> if (page <= 1) "$mainUrl/الاحدث/" else "$mainUrl/الاحدث/page/$page/"
            data.startsWith(CAT) -> {
                val slug = data.removePrefix(CAT)
                if (page <= 1) "$mainUrl/category/$slug/" else "$mainUrl/category/$slug/page/$page/"
            }
            else -> return newHomePageResponse(request.name, emptyList<SearchResponse>())
        }
        val res = Http.getResponse(url, headers())
        return newHomePageResponse(request.name, parseCards(res.body, res.finalUrl))
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.trim()
        t = t.replaceFirst(Regex("^\\s*مشاهدة\\s+(فيلم|مسلسل|مسرحية)\\s*"), "")
        t = t.replace(Regex("""\s*[\[(]?\s*\b(19|20)\d{2}\b\s*[\])]?\s*"""), " ")
        t = t.replace(Regex("""\s*(مترجم|مدبلج|اون\s?لاين|اونلاين|كامل|HD|FHD|WEB-?DL|Blu-?Ray)\b.*$""", RegexOption.IGNORE_CASE), "")
        return t.trim().trim('(', ')', '[', ']', '-', ':').trim().ifBlank { raw.trim() }
    }

    private fun parseCards(html: String, base: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        if (html.isBlank()) return out
        val doc = Jsoup.parse(html, base)
        val seen = HashSet<String>()
        for (card in doc.select("article")) {
            val a = card.selectFirst("picture a[href]") ?: card.selectFirst("a[href]") ?: continue
            val href = a.absUrl("href").ifBlank { a.attr("href") }
            if (href.isBlank() || !seen.add(href)) continue
            val img = card.selectFirst("img")
            var title = card.selectFirst("li[aria-label='title']")?.text()?.trim().orEmpty()
            if (title.isBlank()) title = a.attr("title").trim()
            if (title.isBlank()) title = img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) continue
            val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")?.ifBlank { null }
            val year = card.selectFirst("a[href*='/release-year/']")?.text()?.trim()?.toIntOrNull()
            val r = newMovieSearchResponse(cleanTitle(title), resolve(href), TvType.Movie)
            r.posterUrl = poster
            r.year = year
            out.add(r)
        }
        return out
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val res = Http.getResponse("$mainUrl/?s=$q", headers())
        return parseCards(res.body, res.finalUrl)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val res = Http.getResponse(resolve(url), headers())
        val html = res.body
        if (html.isBlank() || html.contains("Just a moment", true)) return null
        val doc = Jsoup.parse(html, res.finalUrl)

        var title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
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
                if (root.optString("@type") != "Movie" && root.optString("@type") != "TVSeries") continue
                if (root.optString("name").isNotBlank()) title = root.optString("name")
                if (root.optString("description").isNotBlank()) plot = root.optString("description")
                when (val img = root.opt("image")) {
                    is String -> if (img.isNotBlank()) poster = img
                    is JSONObject -> if (img.optString("url").isNotBlank()) poster = img.optString("url")
                }
                root.optString("datePublished").take(4).toIntOrNull()?.let { year = it }
                Regex("""PT(?:(\d+)H)?(?:(\d+)M)?""").find(root.optString("duration"))?.let { m ->
                    val h = m.groupValues[1].toIntOrNull() ?: 0
                    val min = m.groupValues[2].toIntOrNull() ?: 0
                    if (h * 60 + min > 0) duration = h * 60 + min
                }
                root.optJSONArray("genre")?.let { g ->
                    for (i in 0 until g.length()) {
                        val v = g.optString(i)
                        if (v.isNotBlank() && !tags.contains(v)) tags.add(v)
                    }
                }
                root.optJSONArray("director")?.let { d ->
                    for (i in 0 until d.length()) d.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
                }
            } catch (e: Exception) {
            }
        }
        if (poster == null) poster = doc.selectFirst("figure img")?.let { it.absUrl("src").ifBlank { it.attr("src") } }
        if (title.isBlank()) title = "CimaNow"

        return newMovieLoadResponse(cleanTitle(title), res.finalUrl, TvType.Movie, res.finalUrl) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
        }
    }

    /** base64 of "1080p|url\n720p|url\n..." the way the site's own Forafile button builds it. */
    private fun forafilePayload(ff: JSONObject): String {
        val lines = ArrayList<String>()
        for ((key, label) in listOf("Ff1080" to "1080p", "Ff720" to "720p", "Ff480" to "480p", "Ff360" to "360p")) {
            for (i in 0 until ff.length()) {
                val q = ff.optJSONObject(ff.names().optString(i)) ?: continue
                val u = q.optString(key)
                if (u.isNotBlank()) lines.add("$label|${u.trim()}")
            }
        }
        if (lines.isEmpty()) return ""
        val joined = lines.joinToString("\n")
        return Base64.encodeToString(joined.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    private suspend fun emit(callback: (ExtractorLink) -> Unit, url: String, quality: Int, label: String) {
        callback.invoke(
            newExtractorLink(
                source = name,
                name = label,
                url = url,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://player.forafile.com/"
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
        val postUrl = resolve(data)
        val postHtml = Http.get(postUrl, headers())
        if (postHtml.isBlank()) return false

        // Fast path: the "Cima Now" mirror lives on nanoN.worldcdn.online with a path built from
        // the post metadata. It only lands for some films, so every candidate is HEAD-checked and
        // anything that is not 200 falls through to the WebView capture below.
        if (tryDirectCdn(postHtml, postUrl, callback)) return true

        // ffQualities sometimes ride along on the post page itself; then no tap is needed.
        val inlineFf = Regex("""var\s+ffQualities\s*=\s*(\{[\s\S]*?\});""").find(postHtml)?.groupValues?.get(1)
        if (inlineFf != null && resolveForafile(inlineFf, callback)) return true

        val gateway = Jsoup.parse(postHtml, postUrl)
            .selectFirst("a[href*='loadon/?link='], a[href*='freex2line']")
            ?.absUrl("href")?.ifBlank { null }
            ?: return false

        val captured = AtomicReference<String?>(null)
        val resolver = WebViewResolver(
            interceptUrl = Regex(""".*cvt-s1\.agl006\.host/.*"""),
            additionalUrls = emptyList(),
            userAgent = null,
            useOkhttp = false,
            script = CAPTURE_JS,
            scriptCallback = { raw ->
                val cleaned = raw?.trim()?.trim('"')?.replace("\\\"", "\"") ?: ""
                if (cleaned.isNotEmpty() && cleaned != "null" && captured.get() == null) {
                    captured.set(cleaned)
                }
            },
            timeout = 180_000L
        )
        val client = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(resolver)
            .build()
        try {
            val request = Request.Builder()
                .url(gateway)
                .header("User-Agent", UA)
                .header("Referer", postUrl)
                .build()
            client.newCall(request).execute().close()
        } catch (e: Exception) {
        }

        val raw = captured.get() ?: return false
        val payload = try {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            return false
        }
        val json = try {
            JSONObject(payload)
        } catch (e: Exception) {
            return false
        }

        val cdn = json.optJSONArray("cdn")
        if (cdn != null && cdn.length() > 0) {
            var n = 0
            for (i in 0 until cdn.length()) {
                val u = cdn.optString(i)
                if (u.isBlank()) continue
                val q = Regex("""(\d{3,4})p""").find(u)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                emit(callback, u, q, "$name - Cima Now")
                n++
            }
            if (n > 0) return true
        }

        val ff = json.optString("ff")
        if (ff.isNotBlank()) {
            try {
                if (resolveForafile(ff, callback)) return true
            } catch (e: Exception) {
            }
        }

        // fallback: quality rows in the download tab
        val dl = json.optString("dl")
        if (dl.isNotBlank()) {
            val doc = Jsoup.parse(dl)
            var emitted = 0
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").ifBlank { a.attr("href") }
                if (!href.startsWith("http")) continue
                val q = Regex("""(\d{3,4})""").find(a.text())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                emit(callback, href, q, "$name - ${a.text().trim().ifBlank { "تحميل" }}")
                emitted++
            }
            if (emitted > 0) return true
        }
        return false
    }


    /** Builds the nanoN.worldcdn.online candidates from post metadata and keeps whatever answers 200. */
    private suspend fun tryDirectCdn(html: String, postUrl: String, callback: (ExtractorLink) -> Unit): Boolean {
        val doc = Jsoup.parse(html, postUrl)
        val tags = doc.select("meta[property='article:tag']").map { it.attr("content").trim() }
        val latinTag = tags.firstOrNull { t -> t.isNotEmpty() && t.none { it.code in 0x0600..0x06FF } }
        var name = ""
        var date = ""
        var year = 0
        for (el in doc.select("script[type=application/ld+json]")) {
            val raw = el.data()
            if (!raw.contains("@type")) continue
            try {
                val root = JSONObject(raw)
                if (root.optString("@type") != "Movie") continue
                date = root.optString("datePublished").take(10)
                val ldName = root.optString("name")
                name = latinTag ?: Regex("""[A-Za-z0-9][A-Za-z0-9 :'&.,-]*""").find(ldName)?.value?.trim().orEmpty()
                year = Regex("""\b(19|20)\d{2}\b""").find(ldName)?.value?.toIntOrNull() ?: 0
            } catch (e: Exception) {
            }
        }
        if (name.isBlank() || date.length < 10 || year == 0) return false
        name = name.replace(Regex("""\s*\b(19|20)\d{2}\b\s*$"""), "").trim()
        if (name.isBlank()) return false
        val (y, m, d) = date.split("-").takeIf { it.size == 3 } ?: return false
        val variants = ArrayList<String>()
        val base = name.replace(" ", ".")
        variants.add(base)
        if (base.contains(":")) {
            variants.add(base.replace(":", ""))
            variants.add(base.replace(":", "."))
        }
        var emitted = 0
        for (v in variants) {
            for (q in listOf(1080 to "1080p", 720 to "720p", 480 to "480p", 360 to "360p")) {
                val url = "https://nano4.worldcdn.online/uploads/$y/$m/$d/_Cima-Now.CoM_%20$v.$year.HD/" +
                    "%5BCima-Now.CoM%5D%20$v.$year.HD-${q.second}.mp4"
                val code = Http.head(url, mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"))
                if (code == 200 || code == 206) {
                    emit(callback, url, q.first, "$name - ${q.second}")
                    emitted++
                }
            }
            if (emitted > 0) break
        }
        return emitted > 0
    }

    /** ffQualities JSON -> Forafile resolve API -> direct mp4 links. */
    private suspend fun resolveForafile(ffJson: String, callback: (ExtractorLink) -> Unit): Boolean {
        val ff = try {
            JSONObject(ffJson)
        } catch (e: Exception) {
            return false
        }
        val b64 = forafilePayload(ff)
        if (b64.isEmpty()) return false
        val apiUrl = "https://player.forafile.com/api/resolve?data=" + URLEncoder.encode(b64, "UTF-8")

        var res = Http.getResponse(apiUrl, headers("https://player.forafile.com/"))
        if (res.code == 429) {
            Thread.sleep(2500)
            res = Http.getResponse(apiUrl, headers("https://player.forafile.com/"))
        }
        if (res.body.isBlank()) return false
        val qualities = try {
            JSONObject(res.body).optJSONArray("qualities") ?: JSONArray()
        } catch (e: Exception) {
            return false
        }
        var emitted = 0
        for (i in 0 until qualities.length()) {
            val q = qualities.optJSONObject(i) ?: continue
            val url = q.optString("url")
            if (url.isBlank()) continue
            val quality = Regex("""(\d{3,4})""").find(q.optString("name"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
            emit(callback, url, quality, "$name - ${q.optString("name").ifBlank { "Forafile" }}")
            emitted++
        }
        return emitted > 0
    }
}
