package com.orion.store.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * Reads an APK's package name from the network without downloading the APK.
 *
 * This is the one thing a tracker needs before it can follow an app at all: the package name is what
 * Android reports an installed version under. A tracker that downloads the whole APK to learn it spends
 * tens of megabytes per app; an APK is a ZIP, so three small ranges are enough:
 *
 *  1. the last 64 KB, to find the End Of Central Directory record;
 *  2. the central directory itself, to find where `AndroidManifest.xml` starts;
 *  3. that entry plus its 30-byte local header.
 *
 * The manifest is binary XML, so [axmlPackage] walks its string pool and reads the `package` attribute
 * off the `<manifest>` element.
 *
 * Everything here is best-effort: a server that ignores Range, a ZIP64 archive, an encrypted or
 * obfuscated manifest, or any parse surprise returns null and the caller stays with what it had.
 */
object OrbitApkProbe {

    private const val MANIFEST = "AndroidManifest.xml"
    private const val MAX_MANIFEST = 4L * 1024 * 1024

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun packageOf(url: String): String? =
        withContext(Dispatchers.IO) { runCatching { probe(url) }.getOrNull() }

    /**
     * A ranged GET. Returns the bytes plus the total file size from `Content-Range`, or null when the
     * server ignores Range and sends the whole body instead of a 206.
     */
    private fun range(url: String, start: Long, end: Long): Pair<ByteArray, Long?>? {
        if (start < 0 || end < start) return null
        val req = Request.Builder().url(url).header("Range", "bytes=$start-$end").build()
        return runCatching {
            client.newCall(req).execute().use { r ->
                if (r.code != 206) return@use null
                val total = r.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                r.body.bytes() to total
            }
        }.getOrNull()
    }

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8))
    private fun u32(b: ByteArray, o: Int) = (b[o].toLong() and 0xFF) or
        ((b[o + 1].toLong() and 0xFF) shl 8) or
        ((b[o + 2].toLong() and 0xFF) shl 16) or
        ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun probe(url: String): String? {
        if (!url.startsWith("http")) return null
        // A bundle (.apks/.xapk) keeps its APKs inside a deflated ZIP, so the manifest cannot be
        // reached by range at all. Bailing here costs no requests; the caller falls back to a
        // downloaded copy (Bundles.parts already handles those) or to the manual link action.
        val lower = url.substringBefore('?').lowercase()
        if (lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || lower.endsWith(".zip")) return null

        // 1. Tail: End Of Central Directory. Its own size is 22 bytes plus a comment of up to 64 KB.
        val total = range(url, 0, 0)?.second ?: return null
        if (total < 22 * 2) return null
        val tailStart = (total - 65536).coerceAtLeast(0)
        val tail = range(url, tailStart, total - 1)?.first ?: return null
        var eocd = -1
        var i = tail.size - 22
        while (i >= 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() && tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()) { eocd = i; break }
            i--
        }
        if (eocd < 0) return null
        val cdSize = u32(tail, eocd + 12)
        val cdOff = u32(tail, eocd + 16)
        // ZIP64 stores 0xFFFFFFFF in both: rare for APKs, and not worth a second code path.
        if (cdOff == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || cdSize <= 0L || cdSize > 32L * 1024 * 1024) return null
        if (cdOff + cdSize > total) return null

        // 2. Central directory: locate the manifest entry.
        val cd = range(url, cdOff, cdOff + cdSize - 1)?.first ?: return null
        var p = 0
        var method = -1
        var csize = 0L
        var lho = 0L
        while (p + 46 <= cd.size && cd[p] == 0x50.toByte() && cd[p + 1] == 0x4b.toByte() && cd[p + 2] == 0x01.toByte() && cd[p + 3] == 0x02.toByte()) {
            val m = u16(cd, p + 10)
            val cs = u32(cd, p + 20)
            val nlen = u16(cd, p + 28)
            val xlen = u16(cd, p + 30)
            val clen = u16(cd, p + 32)
            val off = u32(cd, p + 42)
            if (p + 46 + nlen <= cd.size) {
                val name = String(cd, p + 46, nlen, Charsets.UTF_8)
                if (name == MANIFEST) { method = m; csize = cs; lho = off; break }
            }
            p += 46 + nlen + xlen + clen
            if (clen < 0 || p <= 0) return null
        }
        if (method < 0 || csize <= 0L || csize > MAX_MANIFEST) return null
        if (lho + csize > total) return null

        // 3. Local header, then the entry's data.
        val lh = range(url, lho, lho + 29)?.first ?: return null
        if (lh.size < 30 || lh[0] != 0x50.toByte() || lh[1] != 0x4b.toByte() || lh[2] != 0x03.toByte() || lh[3] != 0x04.toByte()) return null
        val dataOff = lho + 30 + u16(lh, 26) + u16(lh, 28)
        if (dataOff + csize > total) return null
        val raw = range(url, dataOff, dataOff + csize - 1)?.first ?: return null
        val xml = if (method == 8) inflate(raw) ?: return null else raw
        return axmlPackage(xml)
    }

    private fun inflate(raw: ByteArray): ByteArray? = runCatching {
        val out = java.io.ByteArrayOutputStream(raw.size * 4)
        val buf = ByteArray(16 * 1024)
        // Inflater has end(), not close(), so it cannot go through use {}.
        val inf = Inflater(true)
        try {
            inf.setInput(raw)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_MANIFEST) return null
            }
        } finally {
            inf.end()
        }
        out.toByteArray()
    }.getOrNull()

    /**
     * Binary XML: collect the string pool, then read the `package` attribute of the `<manifest>` element.
     * Attribute indices are into that pool, and a raw-value index of -1 means the value is typed instead.
     */
    private fun axmlPackage(xml: ByteArray): String? {
        if (xml.size < 8 || xml[0] != 0x03.toByte() || xml[1] != 0x00.toByte()) return null
        val strings = ArrayList<String>()
        var pos = 8
        while (pos + 8 <= xml.size) {
            val type = u16(xml, pos)
            val hsize = u16(xml, pos + 2)
            val csize = u32(xml, pos + 4)
            if (csize <= 0L || pos + csize > xml.size) break
            if (type == 0x0001) {
                val count = u32(xml, pos + 8).toInt()
                val flags = u32(xml, pos + 16)
                val start = u32(xml, pos + 20).toInt()
                val utf8 = (flags and 0x100L) != 0L
                val base = pos + start
                for (k in 0 until count.coerceAtMost(4096)) {
                    val idx = pos + hsize + 4 * k
                    if (idx + 4 > xml.size) break
                    var q = base + u32(xml, idx).toInt()
                    if (q < 0 || q >= xml.size) continue
                    strings += runCatching {
                        if (utf8) {
                            q += if (xml[q].toInt() and 0x80 != 0) 2 else 1
                            var len = xml[q].toInt() and 0xFF; q++
                            if (len and 0x80 != 0) { len = ((len and 0x7F) shl 8) or (xml[q].toInt() and 0xFF); q++ }
                            String(xml, q, len, Charsets.UTF_8)
                        } else {
                            var len = u16(xml, q); q += 2
                            if (len and 0x8000 != 0) { len = ((len and 0x7FFF) shl 16) or u16(xml, q); q += 2 }
                            String(xml, q, len * 2, Charsets.UTF_16LE)
                        }
                    }.getOrDefault("")
                }
                break
            }
            pos += csize.toInt()
        }
        if (strings.isEmpty()) return null

        pos = 8
        while (pos + 8 <= xml.size) {
            val type = u16(xml, pos)
            val csize = u32(xml, pos + 4)
            if (csize <= 0L || pos + csize > xml.size) break
            if (type == 0x0102 && pos + 30 <= xml.size) {
                val nameIdx = u32(xml, pos + 20).toInt()
                if (nameIdx in strings.indices && strings[nameIdx] == "manifest") {
                    val attrStart = u16(xml, pos + 24)
                    val attrSize = u16(xml, pos + 26)
                    val attrCount = u16(xml, pos + 28)
                    var a = pos + 16 + attrStart
                    repeat(attrCount.coerceAtMost(64)) {
                        if (a + 20 > xml.size || attrSize <= 0) return@repeat
                        val aName = u32(xml, a + 4).toInt()
                        val aRaw = u32(xml, a + 8).toInt()
                        if (aName in strings.indices && strings[aName] == "package" && aRaw in strings.indices) {
                            return strings[aRaw].takeIf { '.' in it && it.length < 200 }
                        }
                        a += attrSize
                    }
                }
            }
            pos += csize.toInt()
        }
        return null
    }
}
