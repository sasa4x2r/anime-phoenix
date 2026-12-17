package com.instinct.cimanow

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Minimal HTTP client so the plugin carries no extra runtime dependency. */
object Http {

    private val cookieJar = HashMap<String, String>()

    data class Response(val body: String, val code: Int, val finalUrl: String)

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 25000): String =
        request(url, headers, timeoutMs).body

    fun head(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.instanceFollowRedirects = true
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            conn.connect()
            conn.responseCode
        } catch (e: Exception) {
            0
        } finally {
            conn?.disconnect()
        }
    }

    fun getResponse(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 25000): Response =
        request(url, headers, timeoutMs)

    /**
     * GET with redirects followed by hand, so a 301 from m.myseed.tv to myseed.sbs keeps the path,
     * the query, the request headers and the cookies of the host we land on.
     */
    private fun request(startUrl: String, headers: Map<String, String>, timeoutMs: Int): Response {
        var current = startUrl
        var hop = 0
        var lastBody = ""
        var lastCode = 0
        while (hop <= 6) {
            var conn: HttpURLConnection? = null
            var code = 0
            var body = ""
            var location: String? = null
            try {
                val target = URL(current)
                conn = target.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                for ((k, v) in headers) conn.setRequestProperty(k, v)
                cookieJar[target.host]?.let { conn.setRequestProperty("Cookie", it) }
                conn.connect()
                code = conn.responseCode
                conn.headerFields["Set-Cookie"]?.let { setCookies ->
                    val jar = ArrayList<String>()
                    for (c in setCookies) jar.add(c.substringBefore(";"))
                    if (jar.isNotEmpty()) cookieJar[target.host] = jar.joinToString("; ")
                }
                if (code in 300..399) location = conn.getHeaderField("Location")
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val buf = ByteArrayOutputStream()
                stream?.use { input ->
                    val chunk = ByteArray(16384)
                    while (true) {
                        val read = input.read(chunk)
                        if (read <= 0) break
                        buf.write(chunk, 0, read)
                    }
                }
                body = buf.toString("UTF-8")
            } catch (e: Exception) {
                return Response("", code, current)
            } finally {
                conn?.disconnect()
            }
            lastBody = body
            lastCode = code
            if (code in 300..399 && !location.isNullOrBlank()) {
                current = try {
                    URL(URL(current), location).toString()
                } catch (e: Exception) {
                    return Response(body, code, current)
                }
                hop++
                continue
            }
            return Response(body, code, current)
        }
        return Response(lastBody, lastCode, current)
    }
}
