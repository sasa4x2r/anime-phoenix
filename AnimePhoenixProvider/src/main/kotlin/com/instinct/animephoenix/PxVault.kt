package com.instinct.animephoenix

/**
 * Decoder for the player vault the site ships in every episode/movie page:
 *   <style id="px-vk">:root{--px-vt:"..."}</style>
 *   <script type="text/plain" id="px-vlt" data-s="...">BASE64URL</script>
 *
 * Binary layout: "PXV1" | uint16 entryCount | entries
 * entry: uint8 idLen | id bytes | uint8 type | uint32 len | uint32 mac | ciphertext
 * cipher: ChaCha-style permutation over a 16 word state, 64 bytes of keystream per block.
 * type 0x77 = JSON {"name","type","link"}, 0x64 = plain url, 0x70 = player html
 */
object PxVault {

    private const val M = 0xFFFFFFFFL

    private fun rotl(x: Long, n: Int): Long = ((x shl n) or (x ushr (32 - n))) and M

    private fun qr(s: LongArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] = (s[a] + s[b]) and M; s[d] = rotl(s[d] xor s[a], 16)
        s[c] = (s[c] + s[d]) and M; s[b] = rotl(s[b] xor s[c], 12)
        s[a] = (s[a] + s[b]) and M; s[d] = rotl(s[d] xor s[a], 8)
        s[c] = (s[c] + s[d]) and M; s[b] = rotl(s[b] xor s[c], 7)
    }

    private fun permute(s: LongArray) {
        for (i in 0 until 10) {
            qr(s, 0, 4, 8, 12); qr(s, 1, 5, 9, 13); qr(s, 2, 6, 10, 14); qr(s, 3, 7, 11, 15)
            qr(s, 0, 5, 10, 15); qr(s, 1, 6, 11, 12); qr(s, 2, 7, 8, 13); qr(s, 3, 4, 9, 14)
        }
    }

    private fun block(init: LongArray): LongArray {
        val w = init.copyOf()
        permute(w)
        for (i in 0 until 16) w[i] = (w[i] + init[i]) and M
        return w
    }

    private fun derive(): LongArray {
        val c = longArrayOf(
            0x56984134L, 0x8ee122ebL, 0x12d1025bL, 0x829bd3deL,
            0x49c359d8L, 0x8ae717eeL, 0x15997d96L, 0x58d344e1L
        )
        val m = 0x3c91a753L
        var a = (0x556b1f33L xor 0x25134902L) and M
        val q = (0xdf1f75adL xor 0x41280c14L) and M
        val y = (0xd5d1f77dL xor 0x17635948L) and M
        val z = LongArray(8)
        for (i in 0 until 8) {
            var x = (c[i] xor (m xor ((i.toLong() * 0x09172b3dL) and M))) and M
            x = (x xor a) and M
            x = (x + q + (((i + 1).toLong() shl 24) and M)) and M
            x = rotl(x, 13)
            x = (x xor (x ushr 16)) and M
            a = ((a + x) xor y) and M
            z[i] = x
        }
        return z
    }

    private fun state(p1: LongArray, p2: LongArray, p3: LongArray, si: Int, ct: Int, dm: Long): LongArray {
        val s = LongArray(16)
        s[0] = p3[0]; s[1] = p3[1]; s[2] = p3[2]; s[3] = p3[3]
        for (i in 0 until 4) s[4 + i] = (p1[i] xor p3[4 + i]) and M
        s[8] = (p2[0] xor p3[7]) and M
        s[9] = (p2[1] xor p3[6]) and M
        s[10] = (p2[2] xor p3[5]) and M
        s[11] = (p2[3] xor p3[4]) and M
        s[12] = ct.toLong() and M
        s[13] = si.toLong() and M
        s[14] = dm and M
        s[15] = ((((p1[0] + p2[3]) and M) + si) and M) xor p3[4]
        return s
    }

    private fun keystream(p1: LongArray, p2: LongArray, p3: LongArray, si: Int, ct: Int, dm: Long): ByteArray {
        val w = block(state(p1, p2, p3, si, ct, dm))
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = w[i]
            out[i * 4] = (v and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun b64url(s: String): ByteArray? {
        var t = s.trim().replace('-', '+').replace('_', '/')
        if (t.isEmpty()) return null
        while (t.length % 4 != 0) t += "="
        return try {
            android.util.Base64.decode(t, android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
    }

    private fun words(b: ByteArray?): LongArray? {
        if (b == null || b.size != 16) return null
        val w = LongArray(4)
        for (i in 0 until 4) {
            w[i] = ((b[i * 4].toLong() and 0xFF)) or
                    ((b[i * 4 + 1].toLong() and 0xFF) shl 8) or
                    ((b[i * 4 + 2].toLong() and 0xFF) shl 16) or
                    ((b[i * 4 + 3].toLong() and 0xFF) shl 24)
        }
        return w
    }

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun u16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    /** Returns (id, payload) pairs for the JSON entries (type 0x77) found in the page. */
    fun extract(html: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val tagRe = Regex("<script[^>]*id=[\"']px-vlt[\"'][^>]*>", RegexOption.IGNORE_CASE)
            val tag = tagRe.find(html) ?: return out
            val start = tag.range.last + 1
            val end = html.indexOf("</script>", start)
            if (end < 0) return out
            val body = html.substring(start, end).trim()
            val s1 = Regex("data-s=[\"']([^\"']+)[\"']").find(tag.value)?.groupValues?.get(1) ?: return out
            val vt = Regex("--px-vt\\s*:\\s*[\"']([A-Za-z0-9_\\-+/=]+)[\"']").find(html)?.groupValues?.get(1)
                ?: Regex("--px-vt\\s*:\\s*([A-Za-z0-9_\\-+/=]+)").find(html)?.groupValues?.get(1)
                ?: return out

            val p1 = words(b64url(s1)) ?: return out
            val p2 = words(b64url(vt)) ?: return out
            val p3 = derive()
            val raw = b64url(body) ?: return out
            if (raw.size < 6) return out
            if (!(raw[0] == 0x50.toByte() && raw[1] == 0x58.toByte() && raw[2] == 0x56.toByte() && raw[3] == 0x31.toByte())) return out

            val count = u16(raw, 4)
            val dk = (0x68707712L xor 0x23232323L) and M
            var off = 6
            for (si in 0 until count) {
                if (off + 1 > raw.size) break
                val il = raw[off].toInt() and 0xFF; off++
                if (off + il + 9 > raw.size) break
                val id = String(raw, off, il, Charsets.UTF_8); off += il
                val tb = raw[off].toInt() and 0xFF; off++
                val el = u32(raw, off).toInt(); off += 4
                off += 4 // mac
                if (el < 0 || off + el > raw.size) break
                val pt = ByteArray(el)
                var blockIdx = 0
                var p = 0
                while (p < el) {
                    val ks = keystream(p1, p2, p3, si, blockIdx, dk)
                    blockIdx++
                    val cl = minOf(64, el - p)
                    for (q in 0 until cl) pt[p + q] = (raw[off + p + q].toInt() xor ks[q].toInt()).toByte()
                    p += cl
                }
                off += el
                if (tb == 0x77) out.add(id to String(pt, Charsets.UTF_8))
            }
        } catch (e: Exception) {
            // malformed vault - caller falls back to the legacy player template
        }
        return out
    }
}
