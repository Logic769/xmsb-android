package com.xmsb.app.util

import org.joda.time.DateTime
import org.joda.time.DateTimeZone
import org.joda.time.Days
import org.joda.time.LocalDate
import org.joda.time.format.ISODateTimeFormat

enum class ScoreLevel { HIGH, MEDIUM, LOW }

/** 分数 0-1 → 0-100 整数（先夹到 [0,1] 再四舍五入，与网页端 scoreToPercent 一致）。 */
fun scorePercent(score: Double?): Int? {
    if (score == null || score.isNaN()) return null
    val clamped = score.coerceIn(0.0, 1.0)
    return Math.round(clamped * 100).toInt()
}

fun scoreLevel(percent: Int): ScoreLevel = when {
    percent >= 80 -> ScoreLevel.HIGH
    percent >= 60 -> ScoreLevel.MEDIUM
    else -> ScoreLevel.LOW
}

/** 价值取分：优先 value_score；缺失（或非法）时回退旧 relevance_score。 */
fun valuePercent(valueScore: Double?, relevanceScore: Double? = null): Int? =
    scorePercent(valueScore) ?: scorePercent(relevanceScore)

/** 服务端价值档位 → 展示档位；缺失或未知值返回 null，由百分比阈值兜底。 */
fun valueBandLevel(band: String?): ScoreLevel? = when (band?.trim()?.lowercase()) {
    "high" -> ScoreLevel.HIGH
    "medium" -> ScoreLevel.MEDIUM
    "low" -> ScoreLevel.LOW
    else -> null
}

/** 档位：优先服务端 value_band；无 value_band 时按四舍五入后的百分比 ≥80/≥60 分档。 */
fun valueLevel(percent: Int?, band: String?): ScoreLevel? =
    valueBandLevel(band) ?: percent?.let(::scoreLevel)

/** 高价值判断：优先 value_band == high；无 value_band 时回退百分比 ≥80。 */
fun isHighValue(percent: Int?, band: String?): Boolean =
    valueLevel(percent, band) == ScoreLevel.HIGH

/** 高价值判断（直接传原始分）：value_score 优先，档位优先 value_band。 */
fun isHighValue(valueScore: Double?, relevanceScore: Double?, band: String?): Boolean =
    isHighValue(valuePercent(valueScore, relevanceScore), band)

/** 发布时间展示值：优先站点墙钟 published_at；缺失时回退 published_at_utc 换算到本地时间。 */
fun displayPublishedAt(publishedAt: String?, publishedAtUtc: String?): String? {
    val local = publishedAt?.trim()
    if (!local.isNullOrEmpty()) return local
    val utc = publishedAtUtc?.trim().orEmpty()
    if (utc.isEmpty()) return null
    return runCatching {
        val dt = ISODateTimeFormat.dateTimeParser().withZoneUTC()
            .parseDateTime(utc.replace(' ', 'T'))
            .withZone(DateTimeZone.getDefault())
        dt.toString("yyyy-MM-dd HH:mm")
    }.getOrNull() ?: utc
}

/** 相对时间：刚刚 / N 分钟前 / N 小时前 / 昨天 / N 天前 / 具体日期（对齐网页端 formatRelativeTime）。 */
fun formatRelativeTime(value: String?): String {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return "暂无日期"
    val dt = runCatching {
        ISODateTimeFormat.dateTimeParser().parseDateTime(text.replace(' ', 'T'))
    }.getOrNull() ?: return text.replace('T', ' ').take(10)
    val now = DateTime.now()
    val diffMs = now.millis - dt.millis
    if (diffMs < 0) return text.replace('T', ' ').take(10)
    val minutes = diffMs / 60_000L
    if (minutes < 1) return "刚刚"
    if (minutes < 60) return "$minutes 分钟前"
    val hours = minutes / 60
    if (hours < 24) return "$hours 小时前"
    val calendarDays = Days.daysBetween(dt.toLocalDate(), now.toLocalDate()).days
    if (calendarDays == 1) return "昨天"
    if (calendarDays in 2..6) return "$calendarDays 天前"
    return text.replace('T', ' ').take(10)
}

/** 严格的 YYYY-MM-DD 校验（日期必须真实存在；与网页端 isYmd 同口径）。 */
fun isYmd(value: String?): Boolean {
    val text = value?.trim().orEmpty()
    if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(text)) return false
    return runCatching { LocalDate.parse(text) }.isSuccess
}

/** 墙钟日期部分（前 10 位，把 T 当空格处理）。 */
fun dayPart(value: String?): String = value?.trim().orEmpty().replace('T', ' ').take(10)

/** 完整日期时间 yyyy-MM-dd HH:mm（详情 meta / 清单下载用）；无法解析时截断原文前 16 位。 */
fun formatDateTime(value: String?): String {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return "暂无日期"
    val dt = runCatching {
        ISODateTimeFormat.dateTimeParser().parseDateTime(text.replace(' ', 'T'))
    }.getOrNull()
    return dt?.toString("yyyy-MM-dd HH:mm") ?: text.replace('T', ' ').take(16)
}

private val LOCAL_TZ_SUFFIX = Regex("""\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:[zZ]|[+-]\d{2}:?\d{2})$""")

/**
 * 管理端时间展示（设备本地时区）：
 * - 仅当原文末尾带时区标识（Z / z / ±HH:MM / ±HHMM）时用 Joda 解析成真实时刻，再转设备本地时区；
 * - 无时区的墙钟时间只把 T 换成空格并截断 16 位，不做时区换算；
 * - 空值返回「暂无日期」，非法值回退原文，任何情况都不抛异常。
 * 注意：不使用 java.time（minSdk 21），旧 formatDateTime 保持不变。
 */
fun formatLocalDateTime(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return "暂无日期"
    if (!LOCAL_TZ_SUFFIX.containsMatchIn(text)) {
        return text.replace('T', ' ').take(16)
    }
    var normalized = text
    if (normalized.endsWith("z")) {
        normalized = normalized.dropLast(1) + "Z"
    }
    normalized = normalized.replace(' ', 'T')
    val dt = runCatching {
        ISODateTimeFormat.dateTimeParser()
            .withOffsetParsed()
            .parseDateTime(normalized)
            .withZone(DateTimeZone.getDefault())
    }.getOrNull() ?: return text
    return dt.toString("yyyy-MM-dd HH:mm")
}

/** 当前本地时间的 HH:mm，用于「数据更新于」。 */
fun formatClockTime(): String = DateTime.now().toString("HH:mm")
