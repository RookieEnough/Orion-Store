package com.orion.store.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ISO date/time helpers built on java.text/java.util only. `java.time` exists from API 26 and minSdk is 24, so the catalog,
 * Orbit and Magisk paths that read release dates crashed on Android 7 when they touched it. Everything here runs on every
 * supported release.
 */
object IsoTime {
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    private fun fmt(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = UTC }

    fun nowIso(): String = fmt("yyyy-MM-dd'T'HH:mm:ss'Z'").format(Date())

    fun isoDateFromEpochSeconds(sec: Long): String = fmt("yyyy-MM-dd").format(Date(sec * 1000L))

    fun isoFromEpochSeconds(sec: Long): String = fmt("yyyy-MM-dd'T'HH:mm:ss'Z'").format(Date(sec * 1000L))

    /** Parses ISO-8601 timestamps (full `2026-12-04T15:02:00Z`, with fractional seconds or an offset, or date-only
     *  `2026-12-04`) to UTC epoch milliseconds. Returns 0 when nothing matches. */
    fun parseMillis(raw: String?): Long {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return 0L
        var cleaned = s.replace(Regex("""\.\d+"""), "")
        if (cleaned.endsWith("Z", ignoreCase = true)) cleaned = cleaned.dropLast(1) + "+0000"
        cleaned = cleaned.replace(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
        if (cleaned.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) {
            return runCatching { fmt("yyyy-MM-dd").parse(cleaned)?.time ?: 0L }.getOrDefault(0L)
        }
        for (p in listOf("yyyy-MM-dd'T'HH:mm:ssZ", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ssZ", "yyyy-MM-dd HH:mm:ss")) {
            runCatching { fmt(p).parse(cleaned)?.time }.getOrNull()?.let { return it }
        }
        return 0L
    }

    /** RFC 1123 date (`Mon, 22 Sep 2026 10:00:00 GMT`) as `yyyy.MM.dd`, the dotted form Orbit's variants use. */
    fun rfc1123Dotted(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        return runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = UTC }.parse(s) }
            .getOrNull()?.let { fmt("yyyy.MM.dd").format(it) }
    }

    /** Whole days since a `yyyy-MM-dd` date, compared at UTC midnight. Null when the date is unusable. */
    fun daysSince(date: String?, nowMs: Long): Int? {
        val d = date?.take(10).orEmpty()
        if (d.length < 10 || d[4] != '-' || d[7] != '-') return null
        val published = parseMillis(d)
        if (published <= 0L) return null
        val todayStart = (nowMs / 86_400_000L) * 86_400_000L
        return ((todayStart - published) / 86_400_000L).toInt()
    }

    /** yyyyMMdd of the local today, the seed for the daily storefront shuffle. */
    fun dailySeed(nowMs: Long = System.currentTimeMillis()): Int {
        val c = Calendar.getInstance().apply { timeInMillis = nowMs }
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
    }
}
