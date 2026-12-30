package com.xmsb.app.ui.article

import com.xmsb.app.data.model.ArticleDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 详情载荷：价值分优先/legacy 回退，AI 摘要优先 value_band=high。 */
class ArticlePayloadValueTest {

    private val checklist = ChecklistPayload(
        applicable = false,
        canGenerate = false,
        has = false,
        fetching = false,
        loading = false,
        isAdmin = false,
    )

    private fun detail(
        valueScore: Double? = null,
        valueBand: String? = null,
        relevanceScore: Double? = null,
        reason: String? = "价值理由",
    ) = ArticleDetail(
        articleId = "a1",
        source = "stcsm_xmsb",
        url = "https://example.com/a1",
        title = "标题",
        body = "正文",
        relevanceScore = relevanceScore,
        relevanceReason = reason,
        valueScore = valueScore,
        valueBand = valueBand,
    )

    private fun payload(detail: ArticleDetail) =
        buildArticlePayload(detail, emptyList(), emptyList(), checklist, favorited = false)

    @Test
    fun v2ValueScoreWinsOverLegacyRelevance() {
        val p = payload(detail(valueScore = 0.916, valueBand = "high", relevanceScore = 0.1))
        assertEquals(92, p.scorePercent)
        assertEquals("high", p.valueBand)
        assertEquals("价值理由", p.aiSummary)
    }

    @Test
    fun legacyFallsBackToRelevanceScoreAndPercentThreshold() {
        val p = payload(detail(relevanceScore = 0.85))
        assertEquals(85, p.scorePercent)
        assertNull(p.valueBand)
        assertEquals("价值理由", p.aiSummary)
    }

    @Test
    fun serverBandOverridesPercentForAiSummary() {
        val medium = payload(detail(valueScore = 0.92, valueBand = "medium", relevanceScore = 0.92))
        assertEquals(92, medium.scorePercent)
        assertNull(medium.aiSummary)

        val high = payload(detail(valueScore = 0.5, valueBand = "high", relevanceScore = 0.5))
        assertEquals(50, high.scorePercent)
        assertEquals("价值理由", high.aiSummary)
    }

    @Test
    fun blankReasonOrMissingScoresHideAiSummaryAndBadge() {
        assertNull(payload(detail(valueScore = 0.95, reason = "  ")).aiSummary)
        val none = payload(detail())
        assertNull(none.scorePercent)
        assertNull(none.aiSummary)
    }
}
