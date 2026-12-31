package com.notion.app

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.webkit.WebView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.system.exitProcess

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler()
        super.onCreate(savedInstanceState)
        writeHistoricalProcessExits()
        startMainThreadWatchdog()
        startMemoryDiagnostics()
        if (intent?.getBooleanExtra("install_update", false) == true) {
            Handler(Looper.getMainLooper()).postDelayed({ installPendingUpdate() }, 1500)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // UI_HIDDEN 是每次退到后台的正常信号，交给生命周期日志；这里只记录内存压力。
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // 先记录内存水位（此时 WebView 还没被回收），再按需回收。
            MemoryDiagnostics.snapshot(
                this,
                "trimMemory",
                extra = "level=$level webViewAlive=${BrowserWebViewHolder.hasLiveWebView()}",
            )
            // 浏览器 WebView 未挂载时可直接回收，挂载中（用户正在看笔记）则保留。
            BrowserWebViewHolder.onMemoryPressure()
            writeNativeCrashLog(
                applicationContext,
                buildString {
                    appendLine("source=trimMemory")
                    appendLine("level=$level")
                },
            )
        }
    }

    private val mainThreadWatchHandler = Handler(Looper.getMainLooper())
    private var mainThreadWatchScheduledAt = 0L
    private val mainThreadWatchRunnable: Runnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val delayMs = now - mainThreadWatchScheduledAt
            if (mainThreadWatchScheduledAt > 0 &&
                delayMs > MAIN_THREAD_WATCH_DELAY_THRESHOLD_MS
            ) {
                writeNativeCrashLog(
                    applicationContext,
                    buildString {
                        appendLine("source=mainThreadWatchdog")
                        appendLine("delayMs=$delayMs")
                    },
                )
            }
            mainThreadWatchScheduledAt = now
            mainThreadWatchHandler.postDelayed(this, MAIN_THREAD_WATCH_INTERVAL_MS)
        }
    }

    private fun startMainThreadWatchdog() {
        mainThreadWatchScheduledAt = SystemClock.elapsedRealtime()
        mainThreadWatchHandler.postDelayed(
            mainThreadWatchRunnable,
            MAIN_THREAD_WATCH_INTERVAL_MS,
        )
    }

    /**
     * 周期性记录内存水位（默认 120s 一条）。
     *
     * 崩溃/被杀是**外部**发生的（SIGKILL），App 抓不到现场；有周期采样后，
     * 即使进程被杀，也能从最后几条看出被杀前内存是否在涨。
     * 进程内只启动一次（用 companion 的 Handler），避免 Activity 重建导致重复。
     */
    private fun startMemoryDiagnostics() {
        if (memoryDiagStarted) return
        memoryDiagStarted = true
        val appContext = applicationContext
        val runnable = object : Runnable {
            override fun run() {
                MemoryDiagnostics.snapshot(
                    appContext,
                    "periodic",
                    extra = "prewarm=$prewarmActive " +
                        "webViewAlive=${BrowserWebViewHolder.hasLiveWebView()} " +
                        "browserForeground=${BrowserWebViewHolder.currentActivity != null}",
                )
                memoryDiagHandler.postDelayed(this, MEMORY_DIAG_INTERVAL_MS)
            }
        }
        memoryDiagHandler.postDelayed(runnable, MEMORY_DIAG_INTERVAL_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("install_update", false)) {
            installPendingUpdate()
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/updater")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "installUpdate" -> installUpdate(call.argument<String>("path"), result)
                    "showUpdateNotification" -> {
                        showUpdateNotification()
                        result.success(true)
                    }
                    "enqueueUpdateDownload" -> enqueueUpdateDownload(call, result)
                    "queryUpdateDownload" -> queryUpdateDownload(call, result)
                    "processUpdateDownload" -> processUpdateDownload(call, result)
                    "updatePackagePath" -> {
                        result.success(UpdateDownloadManager.canonicalApk(this).absolutePath)
                    }
                    "ensureNotificationPermission" -> {
                        result.success(ensureNotificationPermission())
                    }
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/proxy")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getSystemProxy" -> result.success(getSystemProxy())
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/webview")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getFileUri" -> getFileUri(call.argument<String>("path"), result)
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/browser")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                   "openPage" -> openPageBrowser(
                       call.argument<String>("pageId"),
                       call.argument<String>("title"),
                       call.argument<Boolean>("openExternalLinksInApp"),
                       call.argument<Boolean>("showElementInspector"),
                        call.argument<String>("blockId"),
                        call.argument<String>("snippet"),
                       result,
                   )
                    "openCreatingPage" -> openCreatingPageBrowser(
                        call.argument<String>("title"),
                        call.argument<Boolean>("openExternalLinksInApp"),
                        call.argument<Boolean>("showElementInspector"),
                        result,
                    )
                    "navigatePage" -> navigatePageBrowser(
                        call.argument<String>("pageId"),
                        call.argument<String>("title"),
                        result,
                    )
                    "failPendingCreate" -> failPendingCreateBrowser(
                        call.argument<String>("message"),
                        result,
                    )
                    "prewarm" -> {
                        prewarmWebView()
                        result.success(true)
                    }
                    "prewarmNote" -> {
                        prewarmLikelyNote(call.argument<String>("pageId"))
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/cookie")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getCookies" -> result.success(getCookies(call.argument<String>("url")))
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/crash_logs")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "readNativeCrashLog" -> result.success(readNativeCrashLog())
                    "clearNativeCrashLog" -> {
                        clearNativeCrashLog()
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.notion.app/cache_cleanup")
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "clearWebViewCache" -> clearWebViewCache(result)
                    else -> result.notImplemented()
                }
            }

        applyWebViewProxy()
    }

    private fun installCrashHandler() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true

        val appContext = applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writeNativeCrashLog(
                appContext,
                buildString {
                    appendLine("source=uncaughtException")
                    appendLine("thread=${thread.name}")
                    appendLine("exception=${throwable.javaClass.name}: ${throwable.message ?: ""}")
                    appendLine(stackTraceToString(throwable))
                },
            )
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                exitProcess(10)
            }
        }
    }

    private fun writeHistoricalProcessExits() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        try {
            val activityManager = getSystemService(ActivityManager::class.java) ?: return
            val prefs = getSharedPreferences("native_crash_log_state", Context.MODE_PRIVATE)
            val lastTimestamp = prefs.getLong("last_exit_timestamp", 0L)
            var newestTimestamp = lastTimestamp

            activityManager.getHistoricalProcessExitReasons(packageName, 0, 10)
                .sortedBy { it.timestamp }
                .forEach { info ->
                    if (info.timestamp <= lastTimestamp) return@forEach
                    if (!shouldLogExitReason(info.reason)) return@forEach
                    newestTimestamp = maxOf(newestTimestamp, info.timestamp)

                    val trace = readExitTrace(info)
                    writeNativeCrashLog(
                        applicationContext,
                        buildString {
                            appendLine("source=historicalProcessExit")
                            appendLine("reason=${exitReasonLabel(info.reason)}")
                            appendLine("status=${info.status}")
                            appendLine("importance=${info.importance}")
                            appendLine("processName=${info.processName ?: ""}")
                            appendLine("description=${info.description ?: ""}")
                            if (trace.isNotBlank()) {
                                appendLine("--- trace ---")
                                appendLine(trace)
                            }
                        },
                    )
                }

            if (newestTimestamp > lastTimestamp) {
                prefs.edit().putLong("last_exit_timestamp", newestTimestamp).apply()
            }
        } catch (ignored: Exception) {
            // Historical process-exit logging is best-effort only.
        }
    }

    private fun shouldLogExitReason(reason: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return when (reason) {
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_OTHER,
            -> true
            else -> false
        }
    }

    private fun exitReasonLabel(reason: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return reason.toString()
        return when (reason) {
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> reason.toString()
        }
    }

    private fun readExitTrace(info: ApplicationExitInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return try {
            info.traceInputStream?.bufferedReader()?.use { reader ->
                reader.readText().take(MAX_TRACE_CHARS)
            } ?: ""
        } catch (ignored: Exception) {
            ""
        }
    }

    private fun readNativeCrashLog(): String {
        val file = nativeCrashLogFile(applicationContext)
        return try {
            if (file.isFile) file.readText() else ""
        } catch (ignored: Exception) {
            ""
        }
    }

    private fun clearNativeCrashLog() {
        try {
            val file = nativeCrashLogFile(applicationContext)
            if (file.exists()) file.delete()
        } catch (ignored: Exception) {
            // Best-effort cleanup.
        }
    }

    private fun getCookies(url: String?): Map<String, String> {
        if (url.isNullOrBlank()) {
            return emptyMap()
        }

        return try {
            val cookieManager = CookieManager.getInstance()
            val rawCookieHeader = cookieManager.getCookie(url) ?: ""
            val cookies = mutableMapOf<String, String>()
            for (pair in rawCookieHeader.split(";")) {
                val trimmed = pair.trim()
                if (trimmed.isEmpty()) continue
                val eqIndex = trimmed.indexOf("=")
                if (eqIndex <= 0) continue
                val name = trimmed.substring(0, eqIndex).trim()
                val value = trimmed.substring(eqIndex + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) {
                    cookies[name] = value
                }
            }
            cookies
        } catch (error: Exception) {
            emptyMap()
        }
    }

    private var prewarmWebView: WebView? = null
    private var prewarmAttempt = 0
    private val prewarmHandler = Handler(Looper.getMainLooper())

    /**
     * 当前有效的轮询链编号。
     *
     * `onPageFinished` 在 SPA 上会**触发多次**（实测 2–3 次：主文档、客户端路由、
     * 以及 chunk 加载引起的后续回调）。早期实现每次都开一条新轮询链，且多条链
     * **共用**计数状态 —— 3 条链时每 3s 窗口内 idle 会被累加 3 次，
     * 只需一轮「静默」就凑满释放判据，页面稍微喘口气就被误判为加载完毕而提前释放
     * （实测出现过只加载 362 个资源就释放的异常轮次）。
     *
     * 这里改为单调自增的 token：每次 `onPageFinished` 作废旧链，只保留最新一条，
     * 且计数状态沿链传递（函数参数），不再共享字段。
     */
    private var prewarmPollToken = 0

    /** logcat 标签：`adb logcat -s NotionPrewarm` 可直接看预热生命周期。 */
    private val prewarmTag = "NotionPrewarm"

    /**
     * 预热 WebView 的起始 URL。
     *
     * 必须与笔记页**同源**：笔记最终加载的是 `app.notion.com`
     * （`www.notion.so/<pageId>` 会 302 跳过来），SPA 的 ~900 个 chunk 也全在
     * `app.notion.com` 上。
     *
     * 历史上这里写的是 `https://www.notion.so`（营销站，与笔记**不同源**），
     * 实测它返回 200 且不跳转 —— 预热它只会写 cookie，**一个 SPA chunk 都灌不进缓存**，
     * 等于白预热。证据见 docs/perf-analysis/notion-log-analysis-v5-cold-cache-ab.md。
     */
    private val prewarmUrl = "https://app.notion.com"

    /**
     * `onPageFinished` 之后**不再用固定等待**，改为轮询「还有没有新资源加载完」。
     *
     * SPA 的 `onPageFinished` 只代表「主文档 + 同步子资源」完成；真正的懒加载 chunk
     * 是在这之后才开始下载的。若在 `onPageFinished` 里立刻 `destroy()`，
     * 这些在途请求会被一并掐断，chunk 落不进 HTTP 缓存，预热依然无效。
     *
     * **为什么不能用固定 10s**（实测，见 docs §7.5）：预热能灌进多少 chunk 完全取决于
     * 「链路速度 × 等待时长」。同一段代码、只因链路快慢不同，实测缓存条目数在
     * **197 ~ 618 之间摆动（3 倍差距）**：
     *   - 快链路：`onPageFinished` 1.5s，10s 内就灌满 618 条；
     *   - 慢链路：`onPageFinished` 3.5s，10s 到点时只灌进 ~250 条就被掐断。
     * 而一篇笔记实际要用 ~950 个资源 —— 慢链路下预热只覆盖了 1/3，这正是 stall 仍在的原因。
     * 所以判据必须是「加载真的停了」，而不是「等够了」。
     * （改成自适应后稳定在 ~920 个资源，见 §7.5。）
     */
    private val prewarmPollIntervalMs = 3_000L

    /** 连续这么多次轮询都没有新资源完成，才认为加载停了（3 × 3s ≈ 9s 静默）。 */
    private val prewarmIdlePollsToRelease = 3

    /**
     * 静默判据的**下限保护**：从首次 `onPageFinished` 起，至少等这么久才允许释放。
     *
     * 单靠「9s 静默」仍可能被骗：SPA 是分波加载的，若两波之间的空档超过 9s，
     * 会被误判为加载完毕而提前释放。实测出现过只加载 362 个资源就释放的轮次。
     * 正常轮次在 onPageFinished 后约 19s 才静默，故取 20s 作下限 —— 对正常路径
     * 几乎无影响，只用于拦掉过早释放。
     */
    private val prewarmMinSettleMs = 20_000L

    /** 本轮预热首次 `onPageFinished` 的时刻（`SystemClock.elapsedRealtime`）。 */
    private var prewarmFirstFinishedAtMs = 0L

    /**
     * 兜底：单次预热最多存活这么久。
     *
     * 实测预热本身也是一次完整 SPA 冷加载，会撞上链路抖动。这是**绝对上限**，
     * 大多数情况会先被「静默释放」触发（快链路约 20–30s 就静默）。
     *
     * 120s 曾不够：实测慢链路一轮在 120s 到点时资源数仍在以约 5 个/秒的速度增长
     * （648 个），被硬掐断后只灌进 592 条；按增速推算要 ~175s 才能到 ~920。
     * 240s 仍偏紧：更慢的窗口实测在 240s 到点仍 `resources=648` 在涨（覆盖率只有 ~592）。
     * 故放宽到 480s —— 只影响慢链路（快链路会被「静默释放」在 20–30s 提前结束），
     * 配合新的 pending 判据，正常路径不会因此变慢。
     *
     * 放宽的代价可控：预热下载的就是笔记打开时本来也要下载的那批 chunk（同一批资源），
     * 只是提前下载；且用户一旦打开笔记会立即释放预热（见 openPageBrowser），不会抢带宽。
     */
    private val prewarmMaxLifetimeMs = 480_000L

    /**
     * 预热失败（主文档加载出错）时的重试次数与间隔。
     *
     * 实测预热成功率约 7/10：失败时缓存停在 64K，笔记退回冷加载。
     * 且失败**成簇**出现（与网络/节点状态相关），重试可覆盖这类瞬时故障。
     */
    private val prewarmMaxAttempts = 3
    private val prewarmRetryDelayMs = 3_000L

    private fun prewarmWebView() {
        if (prewarmWebView != null) return
        startPrewarmAttempt()
    }

    private fun startPrewarmAttempt() {
        prewarmAttempt += 1
        val attempt = prewarmAttempt
        prewarmFirstFinishedAtMs = 0L
        prewarmActive = true
        writeNativeCrashLog(applicationContext, "source=prewarm\nstate=start attempt=$attempt")
        val webView = WebView(this)
        prewarmWebView = webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 与 BrowserWebViewHolder 保持一致：LOAD_DEFAULT。若预热自身吃到陈旧的
            // no-cache HTML，会去拉一批已下线的旧 chunk，等于白预热。
            cacheMode = WebSettings.LOAD_DEFAULT
            // 必须与 BrowserWebViewHolder.MOBILE_USER_AGENT 完全一致：
            // 若响应带 Vary: User-Agent，UA 不一致会让预热灌的缓存命中不到。
            userAgentString = "Mozilla/5.0 (Linux; Android 10; K) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/141.0.0.0 Mobile Safari/537.36"
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                // 迟到的回调：这个 WebView 已被重试替换/释放，忽略。
                val target = view ?: return
                if (prewarmWebView !== target) return
                Log.i(prewarmTag, "attempt $attempt onPageFinished: $url")
                // 不能立刻 destroy：chunk 还在下载，掐断就白预热了。
                // 改为轮询「还有没有新资源完成」，静默后才释放（见 prewarmPollIntervalMs 注释）。
                if (prewarmFirstFinishedAtMs == 0L) {
                    prewarmFirstFinishedAtMs = SystemClock.elapsedRealtime()
                }
                // 作废旧链（onPageFinished 会触发多次），只保留最新一条。
                prewarmPollToken += 1
                Log.i(prewarmTag, "attempt $attempt start poll chain=$prewarmPollToken")
                postPrewarmPoll(target, attempt, prewarmPollToken, -1, 0)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame != true) return
                if (prewarmWebView !== view) return
                val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    "code=${error?.errorCode} desc=${error?.description}"
                } else {
                    "unknown"
                }
                Log.w(prewarmTag, "attempt $attempt main-frame error: $detail")
                schedulePrewarmRetry(attempt, detail)
            }
        }
        Log.i(prewarmTag, "attempt $attempt loadUrl $prewarmUrl")
        webView.loadUrl(prewarmUrl)
        prewarmHandler.postDelayed({ releasePrewarmWebView("max-lifetime") }, prewarmMaxLifetimeMs)
    }

    /**
     * 轮询 SPA 的「已完成资源数 + 在飞 script/stylesheet 数」，连续 N 次既无新增、
     * 又没有在飞请求，才释放预热 WebView。
     *
     * `performance.getEntriesByType('resource')` 只统计**已完成**的资源，长度不变
     * 通常意味着没有在飞的请求；但慢链路上单个请求可能 >9s，这期间计数不增长，
     * 单看它会被误判为「整页静默」（假静默隐患，见 docs §7.6·D）。故叠加 DOM 层的
     * 在飞 script/stylesheet 计数作为第二判据。
     */
    private fun postPrewarmPoll(
        view: WebView,
        attempt: Int,
        token: Int,
        lastCount: Int,
        idlePolls: Int,
    ) {
        prewarmHandler.postDelayed(
            {
                // 迟到的回调：WebView 已被重试替换/释放，或本链已被更新的链取代。
                if (prewarmWebView !== view) return@postDelayed
                if (token != prewarmPollToken) {
                    Log.i(prewarmTag, "attempt $attempt poll chain=$token superseded")
                    return@postDelayed
                }
                // 同时返回「已完成资源数」与「在飞的 script/stylesheet 数」。
                // 只看已完成数会在慢链路上被骗：单个 >9s 的在飞请求期间计数不增长，
                // 会被误判为「整页静默」而提前释放（见 docs §7.6·D 的假静默隐患）。
                val script = "(function(){try{" +
                    "var c=performance.getEntriesByType('resource').length;" +
                    "var p=0;" +
                    "try{document.querySelectorAll('script[src],link[rel=stylesheet][href]')" +
                    ".forEach(function(el){var s=el.src||el.href||'';" +
                    "if(s&&performance.getEntriesByName(s).length===0)p++;});}catch(e){p=-1;}" +
                    "return c+'|'+p;}catch(e){return '-1|-1'}})()"
                view.evaluateJavascript(script) { raw ->
                    if (prewarmWebView !== view) return@evaluateJavascript
                    if (token != prewarmPollToken) return@evaluateJavascript
                    val parts = (raw?.trim()?.trim('"') ?: "").split("|")
                    val count = parts.getOrNull(0)?.toIntOrNull() ?: -1
                    val pending = parts.getOrNull(1)?.toIntOrNull() ?: -1
                    // pending 取不到（-1）时退回旧口径，避免被误判成「永不静默」。
                    val noPending = pending <= 0
                    val nextIdle =
                        if (count > 0 && count == lastCount && noPending) idlePolls + 1 else 0
                    val nextLast = if (count > 0) count else lastCount
                    Log.i(
                        prewarmTag,
                        "attempt $attempt chain=$token resources=$count " +
                            "pending=$pending idle=${nextIdle}x",
                    )
                    val settled =
                        SystemClock.elapsedRealtime() - prewarmFirstFinishedAtMs >= prewarmMinSettleMs
                    if (nextIdle >= prewarmIdlePollsToRelease && settled) {
                        releasePrewarmWebView(
                            "idle ${nextIdle * prewarmPollIntervalMs}ms @ $count resources",
                        )
                    } else {
                        if (nextIdle >= prewarmIdlePollsToRelease) {
                            // 静默够了但还没到下限：继续等，别被两波之间的空档骗了。
                            Log.i(prewarmTag, "attempt $attempt idle but not settled yet")
                        }
                        postPrewarmPoll(view, attempt, token, nextLast, nextIdle)
                    }
                }
            },
            prewarmPollIntervalMs,
        )
    }

    private fun schedulePrewarmRetry(attempt: Int, reason: String) {
        // 先释放（顺带取消 pending 的 settle / max-lifetime 回调），再挂重试，
        // 顺序不能反 —— releasePrewarmWebView 会清掉 handler 上的所有回调。
        releasePrewarmWebView(reason)
        if (attempt >= prewarmMaxAttempts) {
            Log.w(prewarmTag, "giving up after $attempt attempt(s), last=$reason")
            return
        }
        prewarmHandler.postDelayed({ startPrewarmAttempt() }, prewarmRetryDelayMs)
    }

    private fun releasePrewarmWebView(reason: String) {
        prewarmHandler.removeCallbacksAndMessages(null)
        prewarmWebView?.destroy()
        prewarmWebView = null
        prewarmActive = false
        writeNativeCrashLog(applicationContext, "source=prewarm\nstate=release reason=$reason")
        Log.i(prewarmTag, "released ($reason)")
    }

    // ==================== 最可能笔记预加载（prewarmNote） ====================
    //
    // ADR（docs/editor-mode-decision.md）允许的降延迟手段：主页加载完最近访问
    // 列表后，把「最可能打开的笔记」（最近访问第 1 条）的页面提前在隐藏 WebView
    // 里加载一遍，用户点击时命中 HTTP 缓存 + SPA 已有数据，接近「点开即用」。
    //
    // 设计约束（刻意与 prewarmWebView 解耦，不触碰它的任何参数）：
    // - 只在浏览器未打开、SPA 预热已结束后执行，不与预热抢带宽；
    // - 每次 App 运行至多 1 次（Dart 侧保证），至多预加载 1 篇；
    // - 用户打开任意笔记（openPageBrowser / openCreatingPageBrowser）时立即释放，
    //   避免和真实页面抢链路；
    // - 独立的生命周期：onPageFinished 后再等 NOTE_PRELOAD_SETTLE_MS 释放，
    //   最长 NOTE_PRELOAD_MAX_LIFETIME_MS 兜底。
    private var notePreloadWebView: WebView? = null
    private val notePreloadHandler = Handler(Looper.getMainLooper())
    private val notePreloadTag = "NotionNotePreload"
    private val notePreloadSettleMs = 20_000L
    private val notePreloadMaxLifetimeMs = 90_000L

    /** 预热未结束时最多重试等待的次数（15s × 8 ≈ 2 分钟），超过后直接开始预加载。 */
    private val notePreloadMaxPrewarmWaits = 8

    private fun prewarmLikelyNote(pageId: String?) {
        val normalized = pageId?.trim()?.replace("-", "").orEmpty()
        if (normalized.isEmpty()) {
            Log.i(notePreloadTag, "skipped: empty pageId")
            return
        }
        if (BrowserWebViewHolder.currentActivity != null) {
            // 浏览器正开着：用户在阅读，预加载没有意义还抢带宽。
            Log.i(notePreloadTag, "skipped: browser activity open")
            return
        }
        if (notePreloadWebView != null) {
            Log.i(notePreloadTag, "already running, keeping existing preload")
            return
        }
        if (prewarmWebView != null) {
            // SPA 预热还在跑：等它结束再预加载笔记，避免抢同一条代理链路。
            waitForPrewarmThenPreloadNote(normalized, 1)
            return
        }
        startNotePreload(normalized)
    }

    private fun waitForPrewarmThenPreloadNote(pageId: String, waitCount: Int) {
        if (waitCount > notePreloadMaxPrewarmWaits) {
            // SPA 预热的 WebView 在生命周期内 pending 可能一直不归零（2026-12-31 真机
            // 回归实测 pending=22 的 script 节点无 perf entry，idle 计数始终归零，
            // 预热要等到 480s max-lifetime 才释放）。若在这里放弃，笔记预加载在正常
            // 冷启动路径下永远跑不到，功能被饿死。等满 2 分钟时预热的大头（SPA 壳 +
            // 页面资源）已完成，剩余只是空闲轮询，直接开始预加载即可。
            Log.w(notePreloadTag, "prewarm busy after $waitCount tries, proceeding anyway")
            if (BrowserWebViewHolder.currentActivity == null) {
                startNotePreload(pageId)
            }
            return
        }
        if (BrowserWebViewHolder.currentActivity != null) {
            Log.i(notePreloadTag, "browser opened while waiting, abort preload")
            return
        }
        notePreloadHandler.postDelayed(
            {
                if (prewarmWebView != null) {
                    waitForPrewarmThenPreloadNote(pageId, waitCount + 1)
                } else if (BrowserWebViewHolder.currentActivity == null) {
                    startNotePreload(pageId)
                }
            },
            15_000L,
        )
    }

    private fun startNotePreload(pageId: String) {
        try {
            val view = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/141.0.0.0 Mobile Safari/537.36"
                CookieManager.getInstance().setAcceptCookie(true)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, url: String) {
                        Log.i(notePreloadTag, "onPageFinished: $url")
                        notePreloadHandler.postDelayed(
                            { releaseNotePreloadWebView("settled") },
                            notePreloadSettleMs,
                        )
                    }

                    override fun onReceivedError(
                        v: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        if (request.isForMainFrame) {
                            Log.w(notePreloadTag, "main frame error: ${error.description}")
                            releaseNotePreloadWebView("error")
                        }
                    }
                }
            }
            notePreloadWebView = view
            val url = "https://www.notion.so/$pageId"
            Log.i(notePreloadTag, "loadUrl $url")
            writeNativeCrashLog(applicationContext, "source=notePreload\nstate=start pageId=$pageId")
            view.loadUrl(url)
            notePreloadHandler.postDelayed(
                { releaseNotePreloadWebView("max-lifetime") },
                notePreloadMaxLifetimeMs,
            )
        } catch (error: Exception) {
            Log.w(notePreloadTag, "start failed: $error")
            try {
                notePreloadWebView?.destroy()
            } catch (ignored: Exception) {
                // Best-effort cleanup.
            }
            notePreloadWebView = null
        }
    }

    private fun releaseNotePreloadWebView(reason: String) {
        notePreloadHandler.removeCallbacksAndMessages(null)
        try {
            notePreloadWebView?.stopLoading()
            notePreloadWebView?.destroy()
        } catch (ignored: Exception) {
            // Best-effort cleanup.
        }
        notePreloadWebView = null
        Log.i(notePreloadTag, "released ($reason)")
    }

    private fun clearWebViewCache(result: MethodChannel.Result) {
        try {
            WebView(this).apply {
                clearCache(true)
                destroy()
            }
            result.success(true)
        } catch (error: Exception) {
            result.error(
                "webview_cache_cleanup_failed",
                error.message ?: "无法清理 WebView 缓存",
                null,
            )
        }
    }

    private fun getSystemProxy(): Map<String, String?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return mapOf("host" to null, "port" to null)
        }

        val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val proxy = connectivityManager?.defaultProxy
        val host = proxy?.host
        val port = proxy?.port?.toString()

        return mapOf("host" to host, "port" to port)
    }

    private fun getFileUri(path: String?, result: MethodChannel.Result) {
        if (path.isNullOrBlank()) {
            result.error("invalid_argument", "缺少文件路径", null)
            return
        }

        val file = File(path)
        if (!file.isFile) {
            result.error("file_not_found", "文件不存在: $path", null)
            return
        }

        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            result.success(uri.toString())
        } catch (error: Exception) {
            result.error("file_uri_failed", error.message ?: "无法生成 content URI", null)
        }
    }

   private fun openPageBrowser(
       pageId: String?,
       title: String?,
       openExternalLinksInApp: Boolean?,
       showElementInspector: Boolean?,
        blockId: String?,
        snippet: String?,
       result: MethodChannel.Result,
   ) {
        if (pageId.isNullOrBlank()) {
            result.error("invalid_argument", "缺少页面 ID", null)
            return
        }

        // 用户要开笔记了：立刻停掉后台预热，避免它和笔记页抢同一条链路的带宽。
        // 此时预热该灌的 chunk 已经灌得差不多了（实测 4s 就有 ~250 条、11s 到 ~580 条），
        // 继续跑只会互相拖慢。
        if (prewarmWebView != null) {
            releasePrewarmWebView("page opening")
        }
        // 同理释放「最可能笔记」预加载，把链路让给用户真正要打开的页面。
        if (notePreloadWebView != null) {
            releaseNotePreloadWebView("page opening")
        }

        try {
            val intent = Intent(this, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_PAGE_ID, pageId)
                putExtra(BrowserActivity.EXTRA_TITLE, title.orEmpty())
                putExtra(
                    BrowserActivity.EXTRA_OPEN_EXTERNAL_LINKS_IN_APP,
                    openExternalLinksInApp == true,
                )
               putExtra(
                   BrowserActivity.EXTRA_SHOW_ELEMENT_INSPECTOR,
                   showElementInspector == true,
               )
                putExtra(BrowserActivity.EXTRA_BLOCK_ID, blockId.orEmpty())
                putExtra(BrowserActivity.EXTRA_SNIPPET, snippet.orEmpty())
            }
            startActivity(intent)
            result.success(true)
        } catch (error: Exception) {
            result.error("browser_open_failed", error.message ?: "无法打开内嵌浏览器", null)
        }
    }

    /**
     * 打开内嵌浏览器并进入「正在创建笔记」加载态。
     *
     * 与 [openPageBrowser] 不同：此时页面还没创建（没有 pageId），先把浏览器就位，
     * **不释放预热**（让预热继续灌 SPA chunk），等创建接口返回后再 [navigatePageBrowser]。
     */
    private fun openCreatingPageBrowser(
        title: String?,
        openExternalLinksInApp: Boolean?,
        showElementInspector: Boolean?,
        result: MethodChannel.Result,
    ) {
        // 浏览器要就位了：释放笔记预加载，把链路留给创建 + 导航。
        if (notePreloadWebView != null) {
            releaseNotePreloadWebView("creating page opening")
        }
        try {
            val intent = Intent(this, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_PENDING_CREATE, true)
                putExtra(BrowserActivity.EXTRA_TITLE, title.orEmpty())
                putExtra(
                    BrowserActivity.EXTRA_OPEN_EXTERNAL_LINKS_IN_APP,
                    openExternalLinksInApp == true,
                )
                putExtra(
                    BrowserActivity.EXTRA_SHOW_ELEMENT_INSPECTOR,
                    showElementInspector == true,
                )
            }
            startActivity(intent)
            result.success(true)
        } catch (error: Exception) {
            result.error("browser_open_failed", error.message ?: "无法打开内嵌浏览器", null)
        }
    }

    /**
     * 让已打开的内嵌浏览器导航到目标页面。
     *
     * BrowserActivity 为 singleTop 且与 MainActivity 同 task，因此再次 startActivity
     * 会命中 [BrowserActivity.onNewIntent]，复用同一个 WebView 导航，无需冷启动。
     */
    private fun navigatePageBrowser(
        pageId: String?,
        title: String?,
        result: MethodChannel.Result,
    ) {
        if (pageId.isNullOrBlank()) {
            result.error("invalid_argument", "缺少页面 ID", null)
            return
        }
        // 真正的笔记页要开始加载了：停掉后台预热，避免和它抢同一条链路带宽。
        if (prewarmWebView != null) {
            releasePrewarmWebView("page opening")
        }
        try {
            val intent = Intent(this, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_PAGE_ID, pageId)
                putExtra(BrowserActivity.EXTRA_TITLE, title.orEmpty())
            }
            startActivity(intent)
            result.success(true)
        } catch (error: Exception) {
            result.error("browser_navigate_failed", error.message ?: "无法导航到新页面", null)
        }
    }

    /**
     * 通知内嵌浏览器：后台创建失败，切换为错误提示态。
     *
     * 仅当浏览器仍在前台（已绑定 Activity）时才投递，避免用户已经退出后又被
     * 拉起一个空的浏览器页面。
     */
    private fun failPendingCreateBrowser(message: String?, result: MethodChannel.Result) {
        if (BrowserWebViewHolder.currentActivity == null) {
            result.success(false)
            return
        }
        try {
            val intent = Intent(this, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_CREATE_ERROR, message.orEmpty())
            }
            startActivity(intent)
            result.success(true)
        } catch (error: Exception) {
            result.error("browser_create_error_failed", error.message ?: "无法通知创建失败", null)
        }
    }

    private fun applyWebViewProxy() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return

        val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val proxy = connectivityManager?.defaultProxy

        val host = proxy?.host
        val port = proxy?.port

        if (host == null || port == null) {
            // No system proxy detected — clear any previously set proxy override
            // (e.g., Clash was closed but left WebView proxy stale).
            try {
                ProxyController.getInstance().clearProxyOverride(
                    Executors.newSingleThreadExecutor(),
                    Runnable {},
                )
            } catch (_: Exception) {
                // Best-effort; WebView can still load directly.
            }
            return
        }

        try {
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule("$host:$port")
                .build()

            ProxyController.getInstance().setProxyOverride(
                proxyConfig,
                Executors.newSingleThreadExecutor(),
                Runnable {},
            )
        } catch (_: Exception) {
            // WebView proxy support is best-effort; the page can still load directly.
        }
    }

    private fun showUpdateNotification() {
        UpdateDownloadManager.showUpdateReadyNotification(this)
    }

    private fun enqueueUpdateDownload(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")
        val sha256 = call.argument<String>("sha256")
        val title = call.argument<String>("title")
        if (url.isNullOrBlank() || sha256.isNullOrBlank()) {
            result.error("invalid_argument", "缺少下载参数", null)
            return
        }
        try {
            result.success(
                UpdateDownloadManager.enqueue(this, url, sha256, title ?: "Notion Lite 更新包"),
            )
        } catch (error: Exception) {
            result.error("enqueue_failed", error.message ?: "无法启动系统下载", null)
        }
    }

    private fun queryUpdateDownload(call: MethodCall, result: MethodChannel.Result) {
        val id = (call.argument<Any?>("id") as? Number)?.toLong() ?: -1L
        try {
            result.success(UpdateDownloadManager.query(this, id))
        } catch (error: Exception) {
            result.error("query_failed", error.message ?: "查询下载状态失败", null)
        }
    }

    private fun processUpdateDownload(call: MethodCall, result: MethodChannel.Result) {
        val id = (call.argument<Any?>("id") as? Number)?.toLong() ?: -1L
        try {
            UpdateDownloadManager.processCompleted(this, id)
            result.success(true)
        } catch (error: Exception) {
            result.error("process_failed", error.message ?: "处理下载完成失败", null)
        }
    }

    /**
     * Android 13+ 通知需运行时授权；未授权时系统下载进度与"更新就绪"通知都不显示。
     * 返回当前是否已授权，未授权则弹出系统授权框。
     */
    private fun ensureNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST,
            )
        }
        return granted
    }

    private fun installPendingUpdate() {
        val apkFile = UpdateDownloadManager.canonicalApk(this)
        if (!apkFile.exists()) return
        if (!hasInstallPermission()) {
            rememberPendingInstall(apkFile)
            openInstallPermissionSettings()
            return
        }
        try {
            startApkInstaller(apkFile)
        } catch (_: Exception) {
        }
    }

    private fun installUpdate(path: String?, result: MethodChannel.Result) {
        if (path.isNullOrBlank()) {
            result.error("invalid_argument", "缺少更新包路径", null)
            return
        }

        val apkFile = File(path)
        if (!apkFile.isFile) {
            result.error("file_not_found", "更新包不存在", null)
            return
        }

        if (!hasInstallPermission()) {
            rememberPendingInstall(apkFile)
            if (openInstallPermissionSettings()) {
                result.error("permission_required", "需要允许安装未知应用", null)
            } else {
                result.error("permission_unavailable", "设备不支持安装权限设置入口", null)
            }
            return
        }

        try {
            startApkInstaller(apkFile)
            result.success(true)
        } catch (error: Exception) {
            result.error("install_failed", error.message ?: "无法启动安装器", null)
        }
    }

    private val installStatePrefs by lazy {
        getSharedPreferences("update_install_state", MODE_PRIVATE)
    }
    private var resumeInstallScheduled = false

    private fun hasInstallPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    /** 记下"待安装"的包，等用户从系统设置页返回时自动续装。 */
    private fun rememberPendingInstall(file: File) {
        installStatePrefs.edit()
            .putString(KEY_PENDING_INSTALL_PATH, file.absolutePath)
            .apply()
    }

    private fun clearPendingInstall() {
        installStatePrefs.edit().remove(KEY_PENDING_INSTALL_PATH).apply()
    }

    private fun openInstallPermissionSettings(): Boolean = try {
        startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:$packageName")),
        )
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun startApkInstaller(apkFile: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    override fun onResume() {
        super.onResume()
        resumePendingInstallIfAllowed()
    }

    /** 用户去"安装未知应用"设置页授权后回到 App，自动继续安装，不必再点检测更新。 */
    private fun resumePendingInstallIfAllowed() {
        val path = installStatePrefs.getString(KEY_PENDING_INSTALL_PATH, null) ?: return
        if (!hasInstallPermission() || resumeInstallScheduled) return
        val file = File(path)
        if (!file.isFile) {
            clearPendingInstall()
            return
        }
        clearPendingInstall()
        resumeInstallScheduled = true
        Handler(Looper.getMainLooper()).postDelayed({
            resumeInstallScheduled = false
            try {
                startApkInstaller(file)
            } catch (_: Exception) {
            }
        }, 500)
    }

    companion object {
        private const val KEY_PENDING_INSTALL_PATH = "pending_install_path"
        private const val MAX_NATIVE_CRASH_LOG_BYTES = 256 * 1024
        private const val MAX_TRACE_CHARS = 40_000
        private const val NOTIFICATION_PERMISSION_REQUEST = 4102
        private const val MAIN_THREAD_WATCH_INTERVAL_MS = 5_000L
        private const val MAIN_THREAD_WATCH_DELAY_THRESHOLD_MS = 10_000L
        private const val MEMORY_DIAG_INTERVAL_MS = 120_000L
        private val memoryDiagHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var crashHandlerInstalled = false

        @Volatile
        private var memoryDiagStarted = false

        /** 预热 WebView 是否存活（供周期内存诊断标注）。 */
        @Volatile
        private var prewarmActive = false

        private fun nativeCrashLogFile(context: Context): File =
            File(context.filesDir, "notion_app_native_crash.log")

        private fun writeNativeCrashLog(context: Context, message: String) {
            try {
                synchronized(APP_DIAG_LOG_LOCK) {
                    val file = nativeCrashLogFile(context)
                    if (file.length() > MAX_NATIVE_CRASH_LOG_BYTES) {
                        file.writeText("")
                    }
                    val timestamp = SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                        Locale.US,
                    ).format(Date())
                    file.appendText("[$timestamp] [NativeCrash]\n$message\n\n")
                }
            } catch (ignored: Exception) {
                // Never throw from crash logging.
            }
        }

        private fun stackTraceToString(throwable: Throwable): String {
            val writer = StringWriter()
            throwable.printStackTrace(PrintWriter(writer))
            return writer.toString()
        }
    }

}
