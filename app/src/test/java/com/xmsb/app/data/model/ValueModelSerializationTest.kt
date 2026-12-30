package com.xmsb.app.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** v2 价值字段的 @SerialName 映射与 legacy 缺省兼容。 */
class ValueModelSerializationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun articleSummaryMapsValueV2Fields() {
        val item = json.decodeFromString(
            ArticleSummary.serializer(),
            """{"article_id":"a1","title":"t","relevance_score":0.55,"value_score":0.91,"value_band":"high","category_fit":0.86,"score_version":"value-v2"}""",
        )
        assertEquals(0.91, item.valueScore)
        assertEquals("high", item.valueBand)
        assertEquals(0.86, item.categoryFit)
        assertEquals("value-v2", item.scoreVersion)
        assertEquals(0.55, item.relevanceScore)
    }

    @Test
    fun searchItemMapsValueV2Fields() {
        val payload = json.decodeFromString(
            SearchPayload.serializer(),
            """{"query":"q","total":1,"groups":[{"category":"other","count":1,"items":[{"article_id":"a2","title":"t2","relevance_score":0.62,"value_score":0.34,"value_band":"low","category_fit":0.2,"score_version":"value-v2"}]}]}""",
        )
        val item = payload.groups.single().items.single()
        assertEquals(0.34, item.valueScore)
        assertEquals("low", item.valueBand)
        assertEquals(0.2, item.categoryFit)
        assertEquals("value-v2", item.scoreVersion)
        assertEquals(0.62, item.relevanceScore)
    }

    @Test
    fun articleDetailMapsValueV2Fields() {
        val detail = json.decodeFromString(
            ArticleDetail.serializer(),
            """{"article_id":"a3","source":"s","url":"u","title":"t3","relevance_score":0.5,"value_score":0.7,"value_band":"medium","category_fit":0.4,"score_version":"value-v2"}""",
        )
        assertEquals(0.7, detail.valueScore)
        assertEquals("medium", detail.valueBand)
        assertEquals(0.4, detail.categoryFit)
        assertEquals("value-v2", detail.scoreVersion)
        assertEquals(0.5, detail.relevanceScore)
    }

    @Test
    fun legacyPayloadLeavesValueFieldsNull() {
        val summary = json.decodeFromString(
            ArticleSummary.serializer(),
            """{"article_id":"a4","title":"legacy","relevance_score":0.83}""",
        )
        assertNull(summary.valueScore)
        assertNull(summary.valueBand)
        assertNull(summary.categoryFit)
        assertNull(summary.scoreVersion)
    }
}
