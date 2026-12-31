package com.xmsb.app.ui.article

import com.xmsb.app.data.model.ArticleDetail
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 详情页渲染缓存（纯 Kotlin，可 JVM 单测）：
 * - 正文主体（含大 bodyHtml）只在 ArticleDetail 实例变化时构建/编码一次，收藏切换等状态变化不重新编码/不重渲染；
 * - 清单/标签/相关公告只在内容变化时下发增量 setChecklist/setTags/setRelated。
 */
class ArticleRenderCache(private val json: Json) {
    private var mainDetail: ArticleDetail? = null
    private var mainPayload: ArticlePayload? = null
    private var mainJsonText: String? = null
    private var lastChecklistJson: String? = null
    private var lastTagsJson: String? = null
    private var lastRelatedJson: String? = null

    var mainBuildCount: Int = 0
        private set
    var mainEncodeCount: Int = 0
        private set

    /** 仅当 detail 引用变化时重建主载荷；收藏/次要状态更新命中缓存。 */
    fun mainPayload(detail: ArticleDetail, build: () -> ArticlePayload): ArticlePayload {
        if (detail !== mainDetail || mainPayload == null) {
            mainDetail = detail
            mainPayload = build()
            mainJsonText = null
            lastChecklistJson = null
            lastTagsJson = null
            lastRelatedJson = null
            mainBuildCount += 1
        }
        return mainPayload!!
    }

    fun mainJson(payload: ArticlePayload): String {
        mainJsonText?.let { return it }
        mainEncodeCount += 1
        return json.encodeToString(ArticlePayload.serializer(), payload).also { mainJsonText = it }
    }

    /** 页面重新加载（WebView onPageStarted）后需重新下发增量，但主载荷 JSON 仍复用缓存。 */
    fun onPageStarted() {
        lastChecklistJson = null
        lastTagsJson = null
        lastRelatedJson = null
    }

    fun reset() {
        mainDetail = null
        mainPayload = null
        mainJsonText = null
        onPageStarted()
    }

    fun checklistUpdate(payload: ChecklistPayload): String? {
        val text = json.encodeToString(ChecklistPayload.serializer(), payload)
        if (text == lastChecklistJson) return null
        lastChecklistJson = text
        return text
    }

    fun tagsUpdate(tags: List<TagPayload>): String? {
        val text = json.encodeToString(ListSerializer(TagPayload.serializer()), tags)
        if (text == lastTagsJson) return null
        lastTagsJson = text
        return text
    }

    fun relatedUpdate(related: List<RelatedPayload>): String? {
        val text = json.encodeToString(ListSerializer(RelatedPayload.serializer()), related)
        if (text == lastRelatedJson) return null
        lastRelatedJson = text
        return text
    }
}
