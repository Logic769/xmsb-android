package com.xmsb.app.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 检索/文章查询参数：仅高价值筛选发送 value_band=high，搜索默认排序仍为 relevance。 */
class SearchQueryTest {

    @Test
    fun highValueFilterSendsValueBandHigh() {
        val query = buildSearchQuery(q = "补贴", highValueOnly = true)
        assertEquals("high", query.valueBand)
        assertEquals("relevance", query.sort)
    }

    @Test
    fun defaultSearchDoesNotSendValueBand() {
        val query = buildSearchQuery(q = "补贴")
        assertNull(query.valueBand)
        assertEquals("relevance", query.sort)
    }

    @Test
    fun articleQueryCarriesValueBand() {
        assertEquals("high", ArticleQuery(valueBand = "high").valueBand)
        assertNull(ArticleQuery().valueBand)
    }
}
