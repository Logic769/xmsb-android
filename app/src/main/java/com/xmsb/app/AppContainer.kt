package com.xmsb.app

import android.content.Context
import com.xmsb.app.data.SessionBus
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.AuthInterceptor
import com.xmsb.app.data.remote.HttpsOnlyInterceptor
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.data.repo.AdminRepository
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.JobRepository
import com.xmsb.app.data.repo.MeRepository
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

/**
 * 手写依赖容器（对齐 IT之家：没有 Hilt/Koin 的证据）。
 * 所有单例都从这里取，持有 Application 级别生命周期。
 */
class AppContainer(context: Context) {

    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    val prefs: Prefs = Prefs(context.applicationContext)

    /** 仅该主机允许接收 Bearer token 与触发 401 会话失效；须在 okHttpClient 之前初始化。 */
    private val apiHost: String = BuildConfig.API_BASE_URL.toHttpUrlOrNull()?.host.orEmpty()

    private fun baseHttpClientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)

    val okHttpClient: OkHttpClient = baseHttpClientBuilder()
        .addInterceptor(
            AuthInterceptor(
                allowedHost = apiHost,
                sessionProvider = { authRepository.sessionSnapshot() },
                onUnauthorized = { token, epoch ->
                    // 旧 token 或旧会话代的迟到 401 不能清掉用户刚登录/刷新后的新会话
                    if (authRepository.invalidateSession(token, epoch)) {
                        SessionBus.expired.tryEmit(Unit)
                    }
                },
            ),
        )
        .apply {
            // API 24+ 由 NSC 禁明文；API 21-23 在每次真实网络请求（含重定向目标）前兜底拦截
            if (!BuildConfig.DEBUG) addNetworkInterceptor(HttpsOnlyInterceptor())
        }
        .build()

    /** 图片等外部资源专用：不含 AuthInterceptor（不携带 Bearer、不触发会话失效），Release 仍禁明文。 */
    val imageHttpClient: OkHttpClient = baseHttpClientBuilder()
        .apply {
            if (!BuildConfig.DEBUG) addNetworkInterceptor(HttpsOnlyInterceptor())
        }
        .build()

    val api: ApiService = Retrofit.Builder()
        .baseUrl(BuildConfig.API_BASE_URL)
        .client(okHttpClient)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(ApiService::class.java)

    /**
     * 长耗时接口专用（管理员生成申报清单走 LLM，后端上限 60s，网页端同样放宽到 90s）：
     * 复用同一 OkHttpClient（连接池 / 401 拦截器），仅把读超时放宽到 120s。
     */
    private val longApi: ApiService = Retrofit.Builder()
        .baseUrl(BuildConfig.API_BASE_URL)
        .client(okHttpClient.newBuilder().readTimeout(120, TimeUnit.SECONDS).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(ApiService::class.java)

    val authRepository: AuthRepository by lazy { AuthRepository(api, prefs, json) }
    val articleRepository: ArticleRepository = ArticleRepository(api, longApi, json)
    val meRepository: MeRepository = MeRepository(api, json)
    val adminRepository: AdminRepository = AdminRepository(api, json)
    val jobRepository: JobRepository = JobRepository(api, json)
}
