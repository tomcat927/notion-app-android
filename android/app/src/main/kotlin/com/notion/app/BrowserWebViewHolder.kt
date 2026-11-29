package com.notion.app

import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * App 级 WebView 持有器：把 WebView 生命周期与 BrowserActivity 解耦。
 *
 * 后台任务合并为单 task 后，BrowserActivity 随返回键正常销毁；WebView 常驻在
 * 这里，重新打开页面时复用已加载的 SPA 客户端（秒开），空闲 5 分钟自动销毁释放。
 *
 * 约束：JS Bridge 一旦注入就随已加载页面存续（removeJavascriptInterface 摘不掉
 * 存活页面 window 上的旧对象），因此所有 Bridge（含图片查看器）都驻留本单例、
 * 经 currentActivity 路由回调，绝不直接持有 Activity，否则 WebView 复用时会
 * 回调到已销毁的 Activity 实例。
 */
internal object BrowserWebViewHolder {

    private var appContext: Context? = null
    private var webView: WebView? = null
    private var contextWrapper: MutableContextWrapper? = null
    private var lightbox: ImageLightbox? = null

    internal var currentActivity: BrowserActivity? = null
        private set

    internal val mainHandler = Handler(Looper.getMainLooper())
    private val rendererGoneTimestamps = mutableListOf<Long>()
    private val logExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "browser-log")
    }

    /** 累计拦截次数，仅用于节流日志（shouldInterceptRequest 在 IO 线程回调）。 */
    @Volatile
    private var blockCounter = 0

    /** 累计本地回源命中次数，仅用于节流日志。 */
    @Volatile
    private var localAssetCounter = 0

    private val idleReleaseRunnable = Runnable {
        writeBrowserLog("idle release timeout, releasing webview")
        destroyWebView()
        // WebView 被释放时 Activity 可能还挂在后台任务里，一并结束避免留下空白页。
        currentActivity?.finish()
    }

    /**
     * 取出常驻 WebView（不存在则创建），并绑定到当前 Activity。
     * 返回后由 Activity 挂进自己的视图树。
     */
    internal fun obtain(activity: BrowserActivity): WebView {
        cancelIdleRelease()
        if (appContext == null) appContext = activity.applicationContext
        // 只在安全时机（页面开始前）应用上一轮后台准备好的新快照，避免同页混代
        OfficialAssetBundle.applyPendingSwitch()
        OfficialAssetBundle.refreshIfStale(activity.applicationContext)
        val previous = currentActivity
        if (previous != null && previous !== activity) {
            writeBrowserLog("obtain: previous activity still bound, replacing")
        }
        currentActivity = activity
        var view = webView
        if (view == null) {
            view = createWebView()
        }
        (view.parent as? ViewGroup)?.removeView(view)
        contextWrapper?.setBaseContext(activity)
        return view
    }

    /** Activity 销毁时解绑：WebView 摘下来留用，并启动空闲释放计时。 */
    internal fun detach(activity: BrowserActivity) {
        if (currentActivity !== activity) return
        currentActivity = null
        val view = webView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        val context = appContext
        if (context != null) {
            contextWrapper?.setBaseContext(context)
        }
        startIdleRelease()
    }

    internal fun startIdleRelease() {
        if (webView == null) return
        mainHandler.removeCallbacks(idleReleaseRunnable)
        mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_DELAY_MS)
    }

    internal fun cancelIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
    }

    /** 是否仍有常驻 WebView（用于内存诊断：常驻 WebView 是主要内存占用）。 */
    internal fun hasLiveWebView(): Boolean = webView != null

    /** 系统内存压力回调（来自 MainActivity.onTrimMemory）：只回收未挂载的 WebView。 */
    internal fun onMemoryPressure() {
        if (currentActivity != null) return
        destroyWebView()
    }

    internal fun injectImageClickScript(view: WebView) {
        lightbox?.injectClickScript(view)
    }

    internal fun writeBrowserLog(message: String) {
        logExecutor.execute {
            val context = appContext ?: return@execute
            try {
                synchronized(APP_DIAG_LOG_LOCK) {
                    val file = File(context.filesDir, "notion_app_native_crash.log")
                    if (file.length() > MAX_BROWSER_LOG_BYTES) {
                        val content = file.readText()
                        file.writeText(content.substring(content.length / 2))
                    }
                    val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
                    file.appendText("[$timestamp] [BrowserWebView]\n$message\n\n")
                }
            } catch (ignored: Exception) {
                // Never fail because of diagnostics.
            }
        }
    }

    private fun createWebView(): WebView {
        val wrapper = MutableContextWrapper(appContext!!)
        contextWrapper = wrapper
        val view = WebView(wrapper)
        webView = view

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // LOAD_DEFAULT：尊重 HTTP 缓存与 Cache-Control。app.notion.com 的 HTML 是
            // `Cache-Control: no-cache`，必须回源校验；旧值 LOAD_CACHE_ELSE_NETWORK 会
            // 忽略 no-cache 直接吃缓存，可能加载到旧版 SPA 外壳。内容哈希命名的 chunk
            // 带长缓存，照常命中，不受影响。
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = MOBILE_USER_AGENT
        }
        view.addJavascriptInterface(ElementInspectorBridge(), "NotionElementInspector")
        view.addJavascriptInterface(InPageSearchBridge(), "NotionInPageSearchNative")
        // 提升渲染进程优先级，降低内存紧张时被系统回收的概率（回收会白屏重载）。
        // waivedWhenNotVisible=true：可见时保持重要优先级，退到后台（未挂载）则让位，
        // 避免常驻 WebView 长期占内存。API 26 起有效，低版本静默跳过。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                view.setRendererPriorityPolicy(
                    WebView.RENDERER_PRIORITY_IMPORTANT,
                    true,
                )
            } catch (_: Exception) {
                // 尽力而为，失败不影响加载。
            }
        }
        val box = ImageLightbox { currentActivity }
        lightbox = box
        box.install(view)
        CookieManager.getInstance().setAcceptCookie(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        }
        view.webViewClient = createWebViewClient()
        view.webChromeClient = createWebChromeClient()
        return view
    }

    private fun createWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && !request.isForMainFrame) {
                return false
            }
            return shouldOverrideNavigation(request.url)
        }

        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            return shouldOverrideNavigation(Uri.parse(url))
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url?.toString() ?: return null
            // 本地回源官方静态资源包（HTML/API 不拦，缺失自动回退网络）
            OfficialAssetBundle.responseFor(
                request.url,
                request.isForMainFrame,
                request.requestHeaders,
            )?.let { local ->
                localAssetCounter += 1
                if (localAssetCounter % 200 == 1) {
                    writeBrowserLog("local asset served (#$localAssetCounter): ${request.url?.path}")
                }
                return local
            }
            if (isBlockedRequest(url)) {
                // 立即返回空响应，避免请求真正发出后等 DNS/连接超时。
                // 实证（2026-10-09 perf 探针）：splunkcloud 4 次加载累计耗时 121.8s、
                // 传输 0 字节（全失败）；exp.notion.com 单次最长 30s。短路掉可省下这些纯等待。
                blockCounter += 1
                if (blockCounter % BLOCK_LOG_EVERY == 1) {
                    writeBrowserLog("blocked request (#$blockCounter): $url")
                }
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            return null
        }

        override fun onPageFinished(view: WebView, url: String) {
            currentActivity?.onBrowserPageFinished(view, url)
            // 本页已结束，切换新快照不会造成混代；同时输出命中统计/漂移信号
            OfficialAssetBundle.onPageFinished(view.context)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                writeBrowserLog("main frame error: ${error.errorCode} ${error.description}")
                currentActivity?.onBrowserPageError(
                    view,
                    request.url.toString(),
                    error.description.toString(),
                )
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                detail.didCrash()
            } else {
                false
            }
            writeBrowserLog("WebView renderer gone: didCrash=$didCrash priorityAtExit=${rendererPriority(detail)}")
            appContext?.let {
                MemoryDiagnostics.snapshot(it, "renderer_gone", extra = "didCrash=$didCrash")
            }
            destroyWebView(clearPage = false)
            val activity = currentActivity ?: return true
            if (tryBeginRendererRecovery()) {
                writeBrowserLog("renderer auto-recover: attempt=${rendererGoneTimestamps.size}")
                activity.onRendererAutoRecover()
            } else {
                activity.onRendererGoneView(didCrash)
            }
            return true
        }
    }

    private fun shouldOverrideNavigation(uri: Uri): Boolean {
        val activity = currentActivity ?: return false
        return activity.shouldOverrideNavigation(uri)
    }

    private fun tryBeginRendererRecovery(): Boolean {
        val now = SystemClock.elapsedRealtime()
        rendererGoneTimestamps.removeAll { now - it > AUTO_RECOVER_WINDOW_MS }
        if (rendererGoneTimestamps.size >= MAX_AUTO_RECOVERS) return false
        rendererGoneTimestamps.add(now)
        return true
    }

    private fun createWebChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            currentActivity?.onBrowserProgress(newProgress)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            val message = consoleMessage.message()
            // 性能瀑布采集回传：识别专用前缀，先于日志级别判断
            if (message.startsWith("NOTION_PERF:")) {
                writeBrowserLog("page perf: ${message.removePrefix("NOTION_PERF:")}")
                return true
            }
            when (consoleMessage.messageLevel()) {
                ConsoleMessage.MessageLevel.ERROR -> writeBrowserLog(
                    "js error: $message " +
                        "(${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
                )
                ConsoleMessage.MessageLevel.WARNING -> writeBrowserLog(
                    "js warn: $message",
                )
                else -> Unit
            }
            return true
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams,
        ): Boolean {
            val activity = currentActivity ?: return false
            return activity.onShowFileChooser(filePathCallback, fileChooserParams)
        }
    }

    private fun destroyWebView(clearPage: Boolean = true) {
        cancelIdleRelease()
        val view = webView ?: return
        webView = null
        try {
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.webChromeClient = null
            view.webViewClient = WebViewClient()
            if (clearPage) {
                view.loadUrl("about:blank")
            }
            view.removeAllViews()
            view.destroy()
        } catch (ignored: Exception) {
            // Best-effort cleanup.
        }
    }

    private fun rendererPriority(detail: RenderProcessGoneDetail): Int? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                detail.rendererPriorityAtExit()
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private class ElementInspectorBridge {
        @JavascriptInterface
        fun postMessage(payload: String) {
            BrowserWebViewHolder.mainHandler.post {
                BrowserWebViewHolder.currentActivity?.onInspectedElement(payload)
            }
        }
    }

    private class InPageSearchBridge {
        @JavascriptInterface
        fun log(message: String) {
            BrowserWebViewHolder.writeBrowserLog("in-page search: $message")
        }
    }

    internal const val IDLE_RELEASE_DELAY_MS = 5 * 60 * 1000L
    private const val MAX_BROWSER_LOG_BYTES = 256 * 1024
    private const val MAX_AUTO_RECOVERS = 1
    private const val AUTO_RECOVER_WINDOW_MS = 5 * 60 * 1000L
    private const val MOBILE_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/141.0.0.0 Mobile Safari/537.36"

    /** 每 N 次拦截打一条日志，避免污染诊断日志。 */
    private const val BLOCK_LOG_EVERY = 20

    /**
     * 被拦截的请求主机（子串匹配）。
     *
     * 分成两类：
     * 1. 埋点/实验 SDK —— 断网后 SDK 会容错，不影响渲染（2026-10-09 日志实证：
     *    拦截后仅剩 JS 层 warn，无网络请求）。
     * 2. 自身日志上报端点 —— 实测传输 0 字节且长时间拖超时（splunkcloud 4 次加载
     *    累计 121.8s；exp.notion.com 单次最长 30s），属纯浪费。
     *
     * 早期版本在 shouldInterceptRequest 里直接写 4 个域名，现集中管理。
     */
    private val BLOCKED_HOSTS = listOf(
        // 埋点 / 分析 / 功能开关 SDK
        "api.amplitude.com",
        "prod.web-sdk.amplitude.com",
        "api.statsig.com",
        "featuregates.org",
        // Notion 自身日志上报（实测纯浪费）
        "splunkcloud.com",
        // 实验下发（属 notion.com 后缀，默认走代理反而更慢）
        "exp.notion.com",
        // Notion AI 面板 iframe：日志实测 `aif-production.html` 传输 0 字节却卡
        // 154s / 169s / 292s（docs 日志页 perf 采样）；2026-11-29 又在
        // `aif.notion.com` 实测 30207ms。用 `aif.notion` 同时覆盖 .so/.com。
        // 本 App 明确移除 AI（见 docs/REQUIREMENTS.md），拦掉可消除纯等待。
        "aif.notion",
        // 第三方：错误上报 / 营销与站内消息 / 客服消息（实测各 0.5–1.4s）
        "ingest.sentry.io",
        "customer.io",
        "gist.build",
    )

    /** 判定 URL 是否应被短路。抽成函数便于单测与集中维护。 */
    private fun isBlockedRequest(url: String): Boolean =
        BLOCKED_HOSTS.any { url.contains(it) }
}
