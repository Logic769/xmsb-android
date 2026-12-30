package com.xmsb.app.util

import org.joda.time.DateTime
import org.joda.time.DateTimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 纯 JVM 单测：价值取分/分档、YMD 校验与管理端本地时间展示（固定时区，测后恢复默认时区）。 */
class FormatsTest {

    private lateinit var originalZone: DateTimeZone

    @Before
    fun setUp() {
        originalZone = DateTimeZone.getDefault()
        DateTimeZone.setDefault(DateTimeZone.forID("Asia/Shanghai"))
    }

    @After
    fun tearDown() {
        DateTimeZone.setDefault(originalZone)
    }

    @Test
    fun scorePercentNullNaNClampsAndRounds() {
        assertNull(scorePercent(null))
        assertNull(scorePercent(Double.NaN))
        assertEquals(0, scorePercent(-0.2))
        assertEquals(0, scorePercent(0.0))
        assertEquals(80, scorePercent(0.795))
        assertEquals(100, scorePercent(1.0))
        assertEquals(100, scorePercent(1.5))
    }

    @Test
    fun scoreLevelBoundaries() {
        assertEquals(ScoreLevel.HIGH, scoreLevel(100))
        assertEquals(ScoreLevel.HIGH, scoreLevel(80))
        assertEquals(ScoreLevel.MEDIUM, scoreLevel(79))
        assertEquals(ScoreLevel.MEDIUM, scoreLevel(60))
        assertEquals(ScoreLevel.LOW, scoreLevel(59))
        assertEquals(ScoreLevel.LOW, scoreLevel(0))
    }

    @Test
    fun valuePercentPrefersValueScoreThenFallsBackToLegacyRelevance() {
        assertEquals(92, valuePercent(0.916, 0.2))
        assertEquals(20, valuePercent(null, 0.2))
        assertEquals(80, valuePercent(null, 0.795))
        assertEquals(0, valuePercent(-1.0, null))
        assertEquals(100, valuePercent(1.5, null))
        assertEquals(77, valuePercent(Double.NaN, 0.77))
        assertNull(valuePercent(null, null))
    }

    @Test
    fun valueBandDrivesBadgeColorLevelWithPercentFallback() {
        // 徽标颜色按档位映射：high=绿 / medium=橙 / low=红
        assertEquals(ScoreLevel.HIGH, valueBandLevel("high"))
        assertEquals(ScoreLevel.HIGH, valueBandLevel(" HIGH "))
        assertEquals(ScoreLevel.MEDIUM, valueBandLevel("medium"))
        assertEquals(ScoreLevel.LOW, valueBandLevel("low"))
        assertNull(valueBandLevel(null))
        assertNull(valueBandLevel(""))
        assertNull(valueBandLevel("unknown"))

        assertEquals(ScoreLevel.MEDIUM, valueLevel(95, "medium"))
        assertEquals(ScoreLevel.HIGH, valueLevel(50, "high"))
        assertEquals(ScoreLevel.LOW, valueLevel(90, "low"))
        assertEquals(ScoreLevel.HIGH, valueLevel(80, null))
        assertEquals(ScoreLevel.MEDIUM, valueLevel(60, ""))
        assertEquals(ScoreLevel.LOW, valueLevel(59, "bogus"))
        assertNull(valueLevel(null, null))
    }

    @Test
    fun highValuePrefersServerBandThenFallsBackToPercent() {
        assertTrue(isHighValue(50, "high"))
        assertFalse(isHighValue(95, "medium"))
        assertFalse(isHighValue(95, "low"))
        assertTrue(isHighValue(80, null))
        assertFalse(isHighValue(79, null))
        assertFalse(isHighValue(null, null))

        assertTrue(isHighValue(0.91, 0.1, null))
        assertTrue(isHighValue(null, 0.80, null))
        assertFalse(isHighValue(0.96, 0.1, "medium"))
        assertTrue(isHighValue(0.1, 0.1, "high"))
    }

    @Test
    fun isYmdAcceptsOnlyRealCalendarDates() {
        assertTrue(isYmd("2024-02-29"))
        assertTrue(isYmd(" 2026-12-28 "))
        assertFalse(isYmd("2023-02-29"))
        assertFalse(isYmd("2026-13-01"))
        assertFalse(isYmd("2026-04-31"))
        assertFalse(isYmd("2026-1-1"))
        assertFalse(isYmd("2026/01/01"))
        assertFalse(isYmd(""))
        assertFalse(isYmd("   "))
        assertFalse(isYmd(null))
    }

    @Test
    fun formatLocalDateTimeWallClockDoesNotConvert() {
        assertEquals("暂无日期", formatLocalDateTime(null))
        assertEquals("暂无日期", formatLocalDateTime("   "))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T10:20:30"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28 10:20:30.123"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T10:20"))
    }

    @Test
    fun formatLocalDateTimeConvertsZonedTimesToDeviceZone() {
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T02:20:30Z"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T02:20:30z"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T10:20:30+08:00"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-28T03:20:30+0100"))
        assertEquals("2026-12-28 10:20", formatLocalDateTime("2026-12-27T23:20:30-03:00"))
    }

    @Test
    fun formatLocalDateTimeFallsBackToTrimmedRawForInvalidZonedText() {
        assertEquals("2026-13-40T10:00:00Z", formatLocalDateTime(" 2026-13-40T10:00:00Z "))
    }

    @Test
    fun displayPublishedAtPrefersWallClockThenFallsBackToUtc() {
        assertEquals(
            "2026-12-28 10:20:30",
            displayPublishedAt(" 2026-12-28 10:20:30 ", "2026-12-28T02:20:30Z"),
        )
        assertEquals("2026-12-28 10:20", displayPublishedAt(null, "2026-12-28T02:20:30Z"))
        assertEquals("2026-12-28 18:20", displayPublishedAt("", "2026-12-28 10:20:30"))
        assertNull(displayPublishedAt(null, null))
        assertNull(displayPublishedAt("   ", "   "))
        assertEquals("not-a-date", displayPublishedAt(null, "not-a-date"))
    }

    @Test
    fun dayPartNormalizesTAndTruncates() {
        assertEquals("", dayPart(null))
        assertEquals("", dayPart("   "))
        assertEquals("2026-12-28", dayPart("2026-12-28T10:20:30"))
        assertEquals("2026-12-28", dayPart("  2026-12-28 10:20:00  "))
    }

    @Test
    fun formatDateTimeParsesOrTruncatesToSixteenChars() {
        assertEquals("暂无日期", formatDateTime(null))
        assertEquals("暂无日期", formatDateTime("  "))
        assertEquals("2026-12-28 10:20", formatDateTime("2026-12-28T10:20:30"))
        assertEquals("2026-12-28 10:20", formatDateTime(" 2026-12-28 10:20:30 "))
        assertEquals("2026-13-40 10:20", formatDateTime("2026-13-40T10:20:30"))
        assertEquals("bad-date", formatDateTime("bad-date"))
    }

    @Test
    fun formatRelativeTimeBuckets() {
        assertEquals("暂无日期", formatRelativeTime(null))
        assertEquals("暂无日期", formatRelativeTime("   "))
        val now = DateTime.now()
        assertEquals("刚刚", formatRelativeTime(now.minusSeconds(10).toString("yyyy-MM-dd HH:mm:ss")))
        assertEquals("5 分钟前", formatRelativeTime(now.minusMinutes(5).toString("yyyy-MM-dd HH:mm:ss")))
        assertEquals("2 小时前", formatRelativeTime(now.minusHours(2).toString("yyyy-MM-dd HH:mm:ss")))
        assertEquals("昨天", formatRelativeTime(now.minusDays(1).toString("yyyy-MM-dd HH:mm:ss")))
        assertEquals("3 天前", formatRelativeTime(now.minusDays(3).toString("yyyy-MM-dd HH:mm:ss")))
        assertEquals("2025-01-02", formatRelativeTime("2025-01-02T03:04:05"))
        assertEquals("bad-date", formatRelativeTime("bad-date"))
        val future = now.plusHours(2).toString("yyyy-MM-dd HH:mm:ss")
        assertEquals(future.take(10), formatRelativeTime(future))
    }
}
