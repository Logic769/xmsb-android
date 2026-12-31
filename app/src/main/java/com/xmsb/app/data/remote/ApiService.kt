package com.xmsb.app.data.remote

import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.AdminCreatedUser
import com.xmsb.app.data.model.AdminDeletedSite
import com.xmsb.app.data.model.AdminResetPasswordResponse
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.data.model.AdminStats
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.BatchDeleteRequest
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.CategoryDef
import com.xmsb.app.data.model.CategoryStat
import com.xmsb.app.data.model.ChangePasswordRequest
import com.xmsb.app.data.model.ChangedResponse
import com.xmsb.app.data.model.ChecklistGenerateRequest
import com.xmsb.app.data.model.ClearHistoryResponse
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.FavoriteRequest
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.HistoryRequest
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.LoginRequest
import com.xmsb.app.data.model.LoginResponse
import com.xmsb.app.data.model.LogoutResponse
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.model.OperationLog
import com.xmsb.app.data.model.Preferences
import com.xmsb.app.data.model.PreferencesRequest
import com.xmsb.app.data.model.ReadAllResponse
import com.xmsb.app.data.model.RecordHistoryResponse
import com.xmsb.app.data.model.SchemaDef
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.model.User
import kotlinx.serialization.json.JsonObject
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * M1 认证接口 + M2 首页/分类接口；M3 起继续加检索、详情、个人中心、通知、管理端。
 * 相对路径不带前导 "/"：baseUrl 是 .../insight/api/。
 * 不用 Kotlin 默认参数，避免 Retrofit 代理对 default 方法的兼容问题。
 */
interface ApiService {

    @POST("v1/auth/login")
    suspend fun login(@Body body: LoginRequest): ApiEnvelope<LoginResponse>

    @GET("v1/auth/me")
    suspend fun me(): ApiEnvelope<User>

    @POST("v1/auth/logout")
    suspend fun logout(@Header("Authorization") authorization: String): ApiEnvelope<LogoutResponse>

    @POST("v1/auth/password")
    suspend fun changePassword(@Body body: ChangePasswordRequest): ApiEnvelope<ChangedResponse>

    // ---- M2：首页 & 分类浏览 ----

    @GET("v1/articles")
    suspend fun listArticles(
        @Query("category") category: String?,
        @Query("tag") tag: String?,
        @Query("source") sources: List<String>?,
        @Query("industry") industry: String?,
        @Query("published_from") publishedFrom: String?,
        @Query("published_to") publishedTo: String?,
        @Query("value_band") valueBand: String?,
        @Query("sort") sort: String,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): ApiEnvelope<List<ArticleSummary>>

    @GET("v1/recommendations")
    suspend fun recommendations(@Query("limit") limit: Int): ApiEnvelope<List<ArticleSummary>>

    @GET("v1/todos")
    suspend fun todos(@Query("limit") limit: Int): ApiEnvelope<List<TodoItem>>

    @GET("v1/categories")
    suspend fun categories(): ApiEnvelope<List<CategoryDef>>

    @GET("v1/categories/stats")
    suspend fun categoryStats(): ApiEnvelope<List<CategoryStat>>

    @GET("v1/schemas")
    suspend fun schemas(): ApiEnvelope<List<SchemaDef>>

    @GET("v1/sources")
    suspend fun sources(): ApiEnvelope<List<SourceStat>>

    @GET("v1/industries")
    suspend fun industries(): ApiEnvelope<List<IndustryDef>>

    // ---- M3：信息检索 ----

    @GET("v1/search")
    suspend fun search(
        @Query("q") q: String,
        @Query("per_category") perCategory: Int,
        @Query("include_body") includeBody: Boolean,
        @Query("category") categories: List<String>?,
        @Query("industry") industries: List<String>?,
        @Query("source") sources: List<String>?,
        @Query("published_from") publishedFrom: String?,
        @Query("published_to") publishedTo: String?,
        @Query("value_band") valueBand: String?,
        @Query("sort") sort: String,
    ): ApiEnvelope<SearchPayload>

    @GET("v1/tags")
    suspend fun tags(): ApiEnvelope<List<TagDef>>

    // ---- M4：公告详情 / 清单 / 收藏 ----

    @GET("v1/articles/{articleId}")
    suspend fun articleDetail(@Path("articleId") articleId: String): ApiEnvelope<ArticleDetail>

    @GET("v1/articles/{articleId}/checklist")
    suspend fun checklist(@Path("articleId") articleId: String): ApiEnvelope<ArticleChecklist>

    @POST("v1/articles/{articleId}/checklist")
    suspend fun generateChecklist(
        @Path("articleId") articleId: String,
        @Body body: ChecklistGenerateRequest,
    ): ApiEnvelope<ArticleChecklist>

    @POST("v1/me/favorites")
    suspend fun addFavorite(@Body body: FavoriteRequest): ApiEnvelope<FavoriteResponse>

    @DELETE("v1/me/favorites/{articleId}")
    suspend fun removeFavorite(@Path("articleId") articleId: String): ApiEnvelope<FavoriteResponse>

    /** WP9 契约 v2 批量删除收藏（单事务；Idempotency-Key 同 key 重放原结果）。 */
    @POST("v1/me/favorites/batch-delete")
    suspend fun batchDeleteFavorites(
        @Body body: BatchDeleteRequest,
        @Header("Idempotency-Key") idempotencyKey: String,
    ): ApiEnvelope<BatchDeleteResponse>

    // ---- M5：个人中心（收藏 / 历史 / 偏好）与站内通知 ----

    @GET("v1/me/favorites")
    suspend fun favorites(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): ApiEnvelope<List<FavoriteItem>>

    @GET("v1/me/history")
    suspend fun history(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): ApiEnvelope<List<HistoryItem>>

    @POST("v1/me/history")
    suspend fun recordHistory(@Body body: HistoryRequest): ApiEnvelope<RecordHistoryResponse>

    @DELETE("v1/me/history")
    suspend fun clearHistory(): ApiEnvelope<ClearHistoryResponse>

    @GET("v1/me/preferences")
    suspend fun preferences(): ApiEnvelope<Preferences>

    @PUT("v1/me/preferences")
    suspend fun savePreferences(@Body body: PreferencesRequest): ApiEnvelope<Preferences>

    @GET("v1/notifications")
    suspend fun notifications(
        @Query("limit") limit: Int,
        @Query("unread_only") unreadOnly: Boolean,
    ): ApiEnvelope<List<NotificationItem>>

    @POST("v1/notifications/{id}/read")
    suspend fun markNotificationRead(@Path("id") id: Long): ApiEnvelope<NotificationItem>

    @POST("v1/notifications/read-all")
    suspend fun markAllNotificationsRead(): ApiEnvelope<ReadAllResponse>

    // ---- M6：管理控制台（第一批只读闭环） ----

    @GET("v1/admin/stats")
    suspend fun adminStats(@Query("days") days: Int): ApiEnvelope<AdminStats>

    @GET("v1/admin/sites")
    suspend fun adminSites(): ApiEnvelope<List<AdminSite>>

    @GET("v1/admin/users")
    suspend fun adminUsers(
        @Query("q") q: String?,
        @Query("role") role: String?,
        @Query("status") status: String?,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): ApiEnvelope<List<User>>

    @GET("v1/admin/operation-logs")
    suspend fun adminOperationLogs(
        @Query("action") action: String?,
        @Query("username") username: String?,
        @Query("date_from") dateFrom: String?,
        @Query("date_to") dateTo: String?,
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
    ): ApiEnvelope<List<OperationLog>>

    // ---- M6：管理控制台第二批（站点/账号写入；请求体统一用 JsonObject，只带适用字段） ----

    @POST("v1/admin/sites")
    suspend fun adminCreateSite(@Body body: JsonObject): ApiEnvelope<AdminSite>

    @PATCH("v1/admin/sites/{name}")
    suspend fun adminUpdateSite(
        @Path("name") name: String,
        @Body body: JsonObject,
    ): ApiEnvelope<AdminSite>

    @DELETE("v1/admin/sites/{name}")
    suspend fun adminDeleteSite(@Path("name") name: String): ApiEnvelope<AdminDeletedSite>

    @POST("v1/admin/users")
    suspend fun adminCreateUser(@Body body: JsonObject): ApiEnvelope<AdminCreatedUser>

    @PATCH("v1/admin/users/{userId}")
    suspend fun adminUpdateUser(
        @Path("userId") userId: Int,
        @Body body: JsonObject,
    ): ApiEnvelope<User>

    @POST("v1/admin/users/{userId}/reset-password")
    suspend fun adminResetPassword(@Path("userId") userId: Int): ApiEnvelope<AdminResetPasswordResponse>

    // ---- 异步作业（WP4 兼容增量字段；202 只代表已接收，需轮询到终态） ----

    @POST("v1/jobs")
    suspend fun submitJob(
        @Body body: JsonObject,
        @Header("Idempotency-Key") idempotencyKey: String?,
    ): ApiEnvelope<JobInfo>

    @GET("v1/jobs/{jobId}")
    suspend fun getJob(@Path("jobId") jobId: String): ApiEnvelope<JobInfo>

    @GET("v1/jobs")
    suspend fun listJobs(
        @Query("limit") limit: Int,
        @Query("offset") offset: Int,
        @Query("status") status: String?,
    ): ApiEnvelope<List<JobInfo>>

    @POST("v1/jobs/{jobId}/resume")
    suspend fun resumeJob(@Path("jobId") jobId: String): ApiEnvelope<JobInfo>
}
