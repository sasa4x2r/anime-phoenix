package com.instinct.myseed

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Minimal HTTP client so the plugin carries no extra runtime dependency. */
object Http {

    private val cookieJar = HashMap<String, String>()

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 25000): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = true
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val host = URL(url).host
            cookieJar[host]?.let { conn.setRequestProperty("Cookie", it) }
            conn.connect()
            conn.headerFields["Set-Cookie"]?.let { setCookies ->
                val jar = ArrayList<String>()
                for (c in setCookies) jar.add(c.substringBefore(";"))
                if (jar.isNotEmpty()) cookieJar[host] = jar.joinToString("; ")
            }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val buf = ByteArrayOutputStream()
            stream?.use { input ->
                val chunk = ByteArray(16384)
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    buf.write(chunk, 0, read)
                }
            }
            buf.toString("UTF-8")
        } catch (e: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }
}
