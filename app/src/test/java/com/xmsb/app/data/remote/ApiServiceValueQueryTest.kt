package com.xmsb.app.data.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.http.Query

/** /v1/articles 与 /v1/search 的 query 参数：新增 value_band，不再发送 min_relevance。 */
class ApiServiceValueQueryTest {

    private fun queryNames(methodName: String): List<String> =
        ApiService::class.java.declaredMethods
            .filter { it.name == methodName }
            .flatMap { method -> method.parameterAnnotations.flatMap { it.toList() } }
            .filterIsInstance<Query>()
            .map { it.value }

    @Test
    fun listArticlesUsesValueBandAndDropsMinRelevance() {
        val names = queryNames("listArticles")
        assertTrue(names.toString(), names.contains("value_band"))
        assertFalse(names.toString(), names.contains("min_relevance"))
    }

    @Test
    fun searchUsesValueBandAndDropsMinRelevance() {
        val names = queryNames("search")
        assertTrue(names.toString(), names.contains("value_band"))
        assertFalse(names.toString(), names.contains("min_relevance"))
    }
}
