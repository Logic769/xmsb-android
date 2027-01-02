package com.xmsb.app.ui.article

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.load
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.SessionBus
import com.xmsb.app.push.Notifier
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.databinding.ActivityArticleBinding
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.util.displayPublishedAt
import com.xmsb.app.util.AppMotion
import com.xmsb.app.util.formatDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 公告详情（M4）：原生 IT之家风格顶栏（返回 / 收藏 / 分享 / 原文）+ WebView 模板正文。
 * - 模板：assets/templates/article.html + article.css + article.js（自写，仅加载本地 asset）
 * - 原生 → JS：window.XmsbArticle.render(payload) / setChecklist / setTags / setRelated / setTheme
 * - JS → 原生：XmsbBridge.openArticle / openExternal / toggleFavorite / toggleChecklist /
 *   downloadChecklist / openImage / copyText / share / openInBrowser
 * - 下载清单：Android 10+ 走 MediaStore 写入「下载」目录；更低版本写应用专属下载目录（免存储权限）
 */
class ArticleActivity : AppCompatActivity() {

    private lateinit var binding: ActivityArticleBinding
    private val container get() = (application as App).container

    private val viewModel: ArticleViewModel by lazy {
        val articleId = intent.getStringExtra(EXTRA_ARTICLE_ID).orEmpty()
        ViewModelProvider(this, ArticleViewModel.factory(container, articleId))[ArticleViewModel::class.java]
    }

    private var pageReady = false
    private var webFailed = false
    /** 渲染进程崩溃后 WebView 不可复用：重试改为重建 Activity */
    private var rendererGone = false
    private var imageDialog: Dialog? = null
    /** 已推送到 WebView 的主载荷缓存代次（ArticleRenderCache.mainBuildCount）；detail 变化自动失效。 */
    private var mainPushedGeneration: Int = -1
    private val renderCache by lazy { ArticleRenderCache(container.json) }
    private var savedScrollCssY: Int = 0
    private var pendingScrollRestore: Boolean = false
    private var lastFavoriteErrorShown: String? = null
    private var lastFavorited: Boolean? = null
    private var lastFavArticleId: String? = null
    private var favBurstAnim: ValueAnimator? = null
    private var suppressFinishAnim = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val articleId = ArticleWebPolicy.sanitizeArticleId(intent.getStringExtra(EXTRA_ARTICLE_ID))
        if (articleId == null) {
            finish()
            return
        }
        // 临时密码未改：后端只放行改密接口（含从旧系统通知冷启动进入详情的情况）→ 回主壳「我的」改密
        if (container.authRepository.currentUser()?.mustChangePassword == true) {
            suppressFinishAnim = true
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_START_TAB, MainActivity.TAB_PROFILE)
                },
            )
            finish()
            return
        }
        binding = ActivityArticleBinding.inflate(layoutInflater)
        setContentView(binding.root)
        savedScrollCssY = savedInstanceState?.getInt(KEY_SCROLL_Y, 0) ?: 0
        pendingScrollRestore = savedScrollCssY > 0

        binding.ivBack.setOnClickListener { finish() }
        binding.ivFavorite.setOnClickListener { viewModel.toggleFavorite() }
        binding.ivShare.setOnClickListener { shareCurrent() }
        binding.ivOpenOriginal.setOnClickListener {
            viewModel.state.value.article?.url?.let { openExternalUrl(it) }
        }
        binding.btnRetry.setOnClickListener { retryAll() }

        setupWebView()

        // 从系统通知点进来：顺手把这条通知标已读（失败静默，不影响阅读）
        val notificationId = intent.getLongExtra(Notifier.EXTRA_NOTIFICATION_ID, -1L)
        if (notificationId > 0) {
            lifecycleScope.launch {
                runCatching { container.meRepository.markRead(notificationId) }
            }
        }

        // 返回键：清单弹窗打开时先关弹窗（问 JS），否则正常关闭详情页
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pageReady && !webFailed) {
                    val js = "(function(){try{return !!(window.XmsbArticle && window.XmsbArticle.closeModalIfOpen && window.XmsbArticle.closeModalIfOpen());}catch(e){return false;}})()"
                    binding.webView.evaluateJavascript(js) { result ->
                        if (result != "true") {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionBus.expired.collect { finish() }
            }
        }
    }

    /** 重试：数据重新拉取 + 重新加载本地模板（清除上次的渲染标记，保证重新下发全量载荷）。 */
    private fun retryAll() {
        if (rendererGone) {
            rendererGone = false
            recreate()
            return
        }
        webFailed = false
        pageReady = false
        mainPushedGeneration = -1
        renderCache.reset()
        pendingScrollRestore = false
        savedScrollCssY = 0
        // 重试会先从 loading 态（favorited=false）重新发射：清空上次收藏态，避免已收藏文章重载时误播爆裂
        lastFavorited = null
        lastFavArticleId = null
        cancelFavoriteBurst()
        binding.webView.loadUrl(ASSET_URL)
        viewModel.load()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val wv = binding.webView
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = false
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.settings.setSupportZoom(false)
        wv.settings.builtInZoomControls = false
        // 抓取正文里的 http 图片 / 内嵌媒体在 file:// 模板里也允许加载；图片自动加载
        wv.settings.loadsImagesAutomatically = true
        // 明确保留 COMPATIBILITY：后端抓取的正文常含 http:// 图片，改成 NEVER_ALLOW 会让这些图片全部加载失败；
        // 待后端提供 HTTPS 图片代理后再收紧为 NEVER_ALLOW。
        wv.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        @Suppress("DEPRECATION")
        run {
            wv.settings.allowFileAccessFromFileURLs = false
            wv.settings.allowUniversalAccessFromFileURLs = false
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                // 页面重载（含系统字体/夜间模式重建 WebView）后需要重新下发主载荷
                pageReady = false
                mainPushedGeneration = -1
                renderCache.onPageStarted()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                applyTheme()
                render(viewModel.state.value)
            }

            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                if (failingUrl == ASSET_URL) failWeb(description ?: "页面加载失败")
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                val description = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    error?.description?.toString()
                } else {
                    null
                }
                if (request?.isForMainFrame == true) failWeb(description ?: "页面加载失败")
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                rendererGone = true
                failWeb("页面渲染进程异常，请重试")
                return true
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return interceptUrl(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return interceptUrl(request?.url?.toString())
            }
        }
        wv.addJavascriptInterface(Bridge(), "XmsbBridge")
        wv.loadUrl(ASSET_URL)
    }

    private fun failWeb(message: String) {
        webFailed = true
        pageReady = false
        if (!::binding.isInitialized) return
        val b = binding
        b.loadingView.visibility = View.GONE
        b.webView.visibility = View.GONE
        b.tvErrorDesc.text = message
        b.errorView.visibility = View.VISIBLE
    }

    private fun interceptUrl(url: String?): Boolean {
        // 只放行模板自身的精确地址；带查询串/相对路径的其他 file:// 一律拦截。
        if (!ArticleWebPolicy.shouldInterceptInWebView(url)) return false
        // 与 JS Bridge 共用同一外部链接策略：仅 http/https/mailto，且拒绝控制字符/空白/超长输入
        ArticleWebPolicy.sanitizeExternalUrl(url)?.let { openExternalUrl(it) }
        return true
    }

    // ---------------- 原生 → JS ----------------

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun applyTheme() {
        binding.webView.setBackgroundColor(ContextCompat.getColor(this, R.color.window_background))
        if (pageReady) {
            val theme = if (isNightMode()) "dark" else "light"
            eval("window.XmsbArticle && window.XmsbArticle.setTheme('$theme');")
        }
    }

    private fun eval(js: String) {
        if (!::binding.isInitialized) return
        binding.webView.evaluateJavascript(js, null)
    }

    /** 行分隔符 U+2028/U+2029 在旧 JS 引擎里是非法的字符串换行，塞进脚本前转义掉。 */
    private fun String.jsSafe(): String =
        replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    private fun render(state: ArticleViewModel.UiState) {
        val b = binding
        val hasArticle = state.article != null
        val showWeb = hasArticle && !webFailed
        b.loadingView.visibility = if (state.loading && !webFailed) View.VISIBLE else View.GONE
        b.errorView.visibility = if (!state.loading && (state.error != null || webFailed)) View.VISIBLE else View.GONE
        b.webView.visibility = if (showWeb) View.VISIBLE else View.GONE
        if (!webFailed && state.error != null) b.tvErrorDesc.text = state.error

        val fav = state.favorited
        val prevFav = lastFavorited
        lastFavorited = fav
        b.ivFavorite.setImageResource(if (fav) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
        b.ivFavorite.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (fav) R.color.ithome_red else R.color.core_text),
        )
        b.ivFavorite.alpha = if (state.favoriteBusy) 0.5f else 1f
        b.ivFavorite.isEnabled = hasArticle && !state.favoriteBusy
        b.ivFavorite.contentDescription = if (fav) "取消收藏" else "收藏"
        // 收藏成功：播放 IT之家点赞同款爆裂 + 星标弹跳（仅同一篇已加载文章上的 未收藏→收藏 状态变化）
        val favArticleId = state.article?.articleId
        val burstNow = fav && prevFav == false && !state.loading &&
            favArticleId != null && favArticleId == lastFavArticleId
        if (prevFav == true && !fav && !state.favoriteBusy) {
            cancelFavoriteBurst()
        }
        if (favArticleId != null && !state.loading) {
            lastFavArticleId = favArticleId
        }
        if (burstNow) {
            playFavoriteBurst()
        }

        val favoriteError = state.favoriteError
        if (favoriteError.isNullOrBlank()) {
            lastFavoriteErrorShown = null
        } else if (favoriteError != lastFavoriteErrorShown) {
            lastFavoriteErrorShown = favoriteError
            Toast.makeText(this, favoriteError, Toast.LENGTH_SHORT).show()
        }

        if (hasArticle && !webFailed) {
            val detail = state.article
            if (detail != null) {
                // 仅 detail 引用变化才重建/重编码正文；收藏切换只更新原生图标，不重渲染正文、不跳回顶部
                val payload = renderCache.mainPayload(detail) {
                    viewModel.payload(state) ?: error("article payload missing")
                }
                pushToWebIfReady(state, payload)
            }
        }
    }

    /**
     * 收藏成功动效（对齐 IT之家 9.56 收藏/点赞）：
     * - 彩点 + 圆环由 Lottie（likeBurst / res/raw/like_burst.json）播放（约 1.03s）
     * - 星标本体按 click_comment_like 关键帧弹跳：1→4 帧缩没，9 帧出现 0→1.10→0.80→1.03→1.00（共 1s）
     */
    private fun playFavoriteBurst() {
        if (!AppMotion.animationsEnabled(this)) return
        val icon = binding.ivFavorite
        binding.likeBurst.playAnimation()
        favBurstAnim?.cancel()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            addUpdateListener {
                if (favBurstAnim === it) {
                    val frame = (it.animatedValue as Float) * 30f
                    val scale = favoritePopScale(frame).coerceAtLeast(0.2f)
                    icon.scaleX = scale
                    icon.scaleY = scale
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (favBurstAnim === animation) {
                        favBurstAnim = null
                        icon.scaleX = 1f
                        icon.scaleY = 1f
                    }
                }
            })
        }
        favBurstAnim = anim
        anim.start()
    }

    private fun favoritePopScale(frame: Float): Float = when {
        frame <= 1f -> 1f
        frame < 4f -> 1f - (frame - 1f) / 3f
        frame < 9f -> 0.2f
        frame < 14f -> 1.10f * easeOutCubic((frame - 9f) / 5f)
        frame < 21f -> 1.10f + (0.80f - 1.10f) * easeOutCubic((frame - 14f) / 7f)
        frame < 28f -> 0.80f + (1.03f - 0.80f) * easeOutCubic((frame - 21f) / 7f)
        frame < 31f -> 1.03f + (1.00f - 1.03f) * ((frame - 28f) / 3f)
        else -> 1f
    }

    private fun easeOutCubic(t: Float): Float {
        val x = 1f - t.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    private fun cancelFavoriteBurst() {
        favBurstAnim?.cancel()
        favBurstAnim = null
        if (::binding.isInitialized) {
            binding.likeBurst.cancelAnimation()
            // cancelAnimation 只停止播放并停在当前帧，需显式回到第 0 帧（该帧所有图层不可见）
            binding.likeBurst.progress = 0f
            binding.ivFavorite.scaleX = 1f
            binding.ivFavorite.scaleY = 1f
        }
    }

    private fun pushToWebIfReady(state: ArticleViewModel.UiState, payload: ArticlePayload) {
        if (!pageReady) return
        if (mainPushedGeneration != renderCache.mainBuildCount) {
            val text = renderCache.mainJson(payload).jsSafe()
            eval("window.XmsbArticle && window.XmsbArticle.render($text);")
            mainPushedGeneration = renderCache.mainBuildCount
            viewModel.consumeJustGenerated()
            if (pendingScrollRestore) {
                pendingScrollRestore = false
                // 保存的是 CSS 像素；render() 后双 rAF 等布局稳定再滚动
                eval(ArticleScrollPosition.restoreScrollJs(savedScrollCssY))
            }
        }
        renderCache.checklistUpdate(viewModel.checklistPayload(state))?.let { checklistJson ->
            eval("window.XmsbArticle && window.XmsbArticle.setChecklist(${checklistJson.jsSafe()});")
        }
        val detail = state.article ?: return
        renderCache.tagsUpdate(buildTagPayloads(detail.tags, state.tagDefs))?.let { tagsJson ->
            eval("window.XmsbArticle && window.XmsbArticle.setTags(${tagsJson.jsSafe()});")
        }
        renderCache.relatedUpdate(buildRelatedPayloads(state.related))?.let { relatedJson ->
            eval("window.XmsbArticle && window.XmsbArticle.setRelated(${relatedJson.jsSafe()});")
        }
    }

    // ---------------- JS 桥 ----------------

    inner class Bridge {
        @JavascriptInterface
        fun openArticle(articleId: String?) {
            // JS 线程先校验入参；主线程 openArticlePage 内再次校验，非法参数不调度
            val id = ArticleWebPolicy.sanitizeArticleId(articleId) ?: return
            onMain { openArticlePage(id) }
        }

        @JavascriptInterface
        fun openExternal(url: String?) {
            val target = ArticleWebPolicy.sanitizeExternalUrl(url) ?: return
            onMain { openExternalUrl(target) }
        }

        @JavascriptInterface
        fun toggleFavorite() {
            onMain { viewModel.toggleFavorite() }
        }

        @JavascriptInterface
        fun toggleChecklist(force: Boolean) {
            onMain { viewModel.generateChecklist(force) }
        }

        @JavascriptInterface
        fun downloadChecklist() {
            onMain { this@ArticleActivity.saveChecklistAndToast() }
        }

        @JavascriptInterface
        fun openImage(url: String?) {
            val target = ArticleWebPolicy.sanitizeImageUrl(url) ?: return
            onMain { showImage(target) }
        }

        @JavascriptInterface
        fun copyText(text: String?) {
            val value = ArticleWebPolicy.sanitizeSharedText(text)
            if (value.isEmpty()) return
            onMain { copyToClipboard(value) }
        }

        @JavascriptInterface
        fun share(text: String?) {
            val value = ArticleWebPolicy.sanitizeSharedText(text)
            if (value.isBlank()) return
            onMain { shareText(value) }
        }

        @JavascriptInterface
        fun openInBrowser() {
            onMain { viewModel.state.value.article?.url?.let { openExternalUrl(it) } }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    // ---------------- 动作 ----------------

    @Suppress("DEPRECATION")
    private fun openArticlePage(articleId: String) {
        val id = ArticleWebPolicy.sanitizeArticleId(articleId) ?: return
        startActivity(Intent(this, ArticleActivity::class.java).putExtra(EXTRA_ARTICLE_ID, id))
        overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    private fun shareCurrent() {
        val article = viewModel.state.value.article ?: return
        shareText(article.title + "\n" + article.url)
    }

    private fun shareText(text: String) {
        val value = ArticleWebPolicy.sanitizeSharedText(text)
        if (value.isBlank()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, value)
        }
        runCatching { startActivity(Intent.createChooser(send, "分享公告")) }
    }

    private fun copyToClipboard(text: String) {
        val value = ArticleWebPolicy.sanitizeSharedText(text)
        if (value.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("申报助手", value))
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
    }

    private fun openExternalUrl(raw: String) {
        val url = ArticleWebPolicy.sanitizeExternalUrl(raw)
        if (url == null) {
            if (raw.isNotBlank()) {
                Toast.makeText(this, "不支持打开该链接", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            Toast.makeText(this, "没有可用的浏览器打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showImage(url: String) {
        if (isFinishing || isDestroyed) return
        val target = ArticleWebPolicy.sanitizeImageUrl(url) ?: return
        imageDialog?.dismiss()
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val ctx = this
        val root = FrameLayout(ctx).apply { setBackgroundColor(Color.BLACK) }
        val image = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(image)
        image.load(target)
        dialog.setContentView(root)
        dialog.setOnDismissListener { if (imageDialog === dialog) imageDialog = null }
        imageDialog = dialog
        // 全屏预览：点击任意处按 IT之家 album_zoom_out（100ms 1→0.9 + 淡出）后再关闭
        root.setOnClickListener { closeImageDialog(dialog, root) }
        dialog.show()
        // 打开动效：IT之家 album_zoom_in（100ms 0.9→1 + 0.1→1）
        root.startAnimation(AnimationUtils.loadAnimation(this, R.anim.album_zoom_in))
    }

    private fun closeImageDialog(dialog: Dialog, root: View) {
        if (!dialog.isShowing || !root.isClickable) return
        root.isClickable = false
        root.startAnimation(AnimationUtils.loadAnimation(this, R.anim.album_zoom_out))
        root.postDelayed({ if (dialog.isShowing && !isDestroyed) dialog.dismiss() }, 100L)
    }

    private fun saveChecklistAndToast() {
        val state = viewModel.state.value
        val article = state.article ?: return
        val checklist = state.checklist ?: return
        if (checklist.items.isEmpty()) return
        val content = buildChecklistText(article, checklist)
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { saveChecklistFile(article.articleId, content) }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            if (saved != null) {
                Toast.makeText(this@ArticleActivity, "清单已保存：$saved", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@ArticleActivity, "保存清单失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildChecklistText(article: ArticleDetail, checklist: ArticleChecklist): String {
        val published = formatDateTime(displayPublishedAt(article.publishedAt, article.publishedAtUtc))
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.append(article.title).append("\r\n")
        sb.append("来源：").append(SourceNames.name(article.source)).append("\r\n")
        sb.append("发布时间：").append(published).append("\r\n")
        sb.append("原文：").append(article.url).append("\r\n\r\n")
        sb.append("申报准备清单：\r\n")
        checklist.items.forEachIndexed { index, item ->
            sb.append(index + 1).append(". ").append(item.text).append("\r\n")
        }
        return sb.toString()
    }

    private fun saveChecklistFile(articleId: String, content: String): String {
        val name = "申报准备清单-${articleId.take(8)}.txt"
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("insert failed")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("open failed")
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                // 清理未完成的待发布条目，避免「下载」目录残留 0 字节文件
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            return "下载/$name"
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val file = File(dir, name)
        file.writeBytes(bytes)
        return file.absolutePath
    }

    // ---------------- 生命周期 ----------------

    /** 关闭详情页：返回上一页（IT之家 in_left / out_right 转场）。 */
    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (!suppressFinishAnim) {
            overridePendingTransition(R.anim.in_left, R.anim.out_right)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) binding.webView.onResume()
    }

    override fun onPause() {
        if (::binding.isInitialized) binding.webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        favBurstAnim?.cancel()
        favBurstAnim = null
        imageDialog?.dismiss()
        imageDialog = null
        if (::binding.isInitialized) {
            val wv = binding.webView
            wv.stopLoading()
            wv.removeJavascriptInterface("XmsbBridge")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::binding.isInitialized && pageReady) {
            outState.putInt(
                KEY_SCROLL_Y,
                ArticleScrollPosition.cssYFromPhysical(
                    binding.webView.scrollY,
                    resources.displayMetrics.density,
                ),
            )
        }
    }

    companion object {
        const val EXTRA_ARTICLE_ID = "article_id"
        private const val KEY_SCROLL_Y = "article_scroll_y"
        private const val ASSET_URL = ArticleWebPolicy.ASSET_URL

        fun intent(context: Context, articleId: String): Intent =
            Intent(context, ArticleActivity::class.java).putExtra(EXTRA_ARTICLE_ID, articleId)
    }
}
