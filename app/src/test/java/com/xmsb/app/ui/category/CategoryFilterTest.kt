package com.xmsb.app.ui.category

import org.joda.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 分类筛选纯逻辑：hasFilters、快捷/自定义日期范围、倒置判定与排序/分页常量。 */
class CategoryFilterTest {

    private val today = LocalDate(2026, 12, 28)

    @Test
    fun defaultsMatchWebPageState() {
        val filter = CategoryFilter()
        assertEquals("", filter.category)
        assertEquals("all", filter.timeRange)
        assertEquals("", filter.customFrom)
        assertEquals("", filter.customTo)
        assertTrue(filter.sources.isEmpty())
        assertEquals("", filter.industry)
        assertEquals("published_desc", filter.sort)
        assertEquals(10, filter.pageSize)
        assertFalse(filter.hasFilters)
    }

    @Test
    fun hasFiltersIgnoresSortPageSizeAndInactiveCustomDates() {
        assertTrue(CategoryFilter(category = "project_application").hasFilters)
        assertTrue(CategoryFilter(timeRange = "7d").hasFilters)
        assertTrue(CategoryFilter(timeRange = "custom").hasFilters)
        assertTrue(CategoryFilter(sources = listOf("stcsm_xmsb")).hasFilters)
        assertTrue(CategoryFilter(industry = "new_materials").hasFilters)
        assertFalse(CategoryFilter(sort = "value_score_desc").hasFilters)
        assertFalse(CategoryFilter(pageSize = 20).hasFilters)
        assertFalse(CategoryFilter(customFrom = "2026-01-01", customTo = "2026-01-31").hasFilters)
    }

    @Test
    fun resolveSevenDaysIncludesToday() {
        assertEquals(
            "2026-12-22" to "2026-12-28",
            resolveRange(CategoryFilter(timeRange = "7d"), today),
        )
        // 闰年 2 月：2024-03-01 往前 6 天 = 2024-02-24
        assertEquals(
            "2024-02-24" to "2024-03-01",
            resolveRange(CategoryFilter(timeRange = "7d"), LocalDate(2024, 3, 1)),
        )
    }

    @Test
    fun resolveThirtyDaysIncludesToday() {
        assertEquals(
            "2026-11-29" to "2026-12-28",
            resolveRange(CategoryFilter(timeRange = "30d"), today),
        )
    }

    @Test
    fun resolveAllAndUnknownReturnEmptyRange() {
        assertEquals("" to "", resolveRange(CategoryFilter(timeRange = "all"), today))
        assertEquals("" to "", resolveRange(CategoryFilter(timeRange = "bogus"), today))
        assertEquals("" to "", resolveRange(CategoryFilter(timeRange = ""), today))
    }

    @Test
    fun resolveCustomTrimsAndAllowsOpenEnded() {
        assertEquals(
            "2026-01-01" to "2026-01-31",
            resolveRange(
                CategoryFilter(timeRange = "custom", customFrom = " 2026-01-01 ", customTo = " 2026-01-31 "),
                today,
            ),
        )
        assertEquals(
            "2026-01-01" to "",
            resolveRange(CategoryFilter(timeRange = "custom", customFrom = "2026-01-01"), today),
        )
        assertEquals(
            "" to "2026-01-31",
            resolveRange(CategoryFilter(timeRange = "custom", customTo = " 2026-01-31"), today),
        )
    }

    @Test
    fun isRangeInvertedRequiresBothEndsAndLexicalOrder() {
        assertTrue(isRangeInverted("2026-02-01", "2026-01-31"))
        assertFalse(isRangeInverted("2026-01-31", "2026-02-01"))
        assertFalse(isRangeInverted("2026-01-31", "2026-01-31"))
        assertFalse(isRangeInverted("", "2026-01-31"))
        assertFalse(isRangeInverted("2026-01-31", ""))
        assertFalse(isRangeInverted("", ""))
    }

    @Test
    fun sortOptionsAndPageSizesMatchBackend() {
        assertEquals(
            listOf(
                "published_desc" to "发布时间 ↓",
                "published_asc" to "发布时间 ↑",
                "value_score_desc" to "价值 ↓",
                "value_score_asc" to "价值 ↑",
            ),
            CategoryFilter.SORT_OPTIONS,
        )
        assertEquals("published_desc", CategoryFilter.SORT_DEFAULT)
        assertEquals(listOf(10, 20, 50), CategoryFilter.PAGE_SIZES)
    }
}
