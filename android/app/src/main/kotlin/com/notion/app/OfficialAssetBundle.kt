package com.notion.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地回源官方 Web 前端包（复刻官方 App 的「本地 shell」架构）。
 *
 * 官方 Notion Android 把网页前端整包放在
 * `/data/data/notion.id/app_assetManager/<version>/assets`，并附带
 * assets.json（entry/localeHtml/files）与 headers.json（path→content-type/etag）。
 *
 * 本对象用 root 把「当前最新版本」复制到我们 App 的 filesDir，并在
 * WebViewClient.shouldInterceptRequest 里只把 `app.notion.com` 的静态资源
 * （/_assets、/icons、/katex）改为本地返回；HTML 与 API 一律走网络（保留
 * 服务端 preload/CSRF/CSP/SRI 与 bridge 版本协商）。缺失自动回退网络。
 *
 * 关键约束：
 *  - `shouldInterceptRequest` 只读 [snapshot]，绝不做 su、复制、JSON 解析或阻塞等待；
 *  - 版本检查/复制全部在 [worker] 后台线程，带 6h 节流与失败退避；
 *  - 新一代快照先挂 pending，等 onPageFinished / 下次 obtain 再切换，避免同一页面混代。
 */
internal object OfficialAssetBundle {

    private const val PREFS_NAME = "official_asset_bundle"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_LAST_COPIED_VER = "last_copied_ver"
    private const val KEY_FAIL_COUNT = "fail_count"
    private const val KEY_LAST_FAIL_MS = "last_fail_ms"
    private const val KEY_DRIFT = "drift_suspected"

    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val BACKOFF_FIRST_MS = 1L * 60 * 60 * 1000
    private const val BACKOFF_SECOND_MS = 6L * 60 * 60 * 1000
    private const val BACKOFF_LATER_MS = 24L * 60 * 60 * 1000

    private const val DRIFT_MAX_RATE_PERCENT = 50.0

    private val STATIC_PREFIXES = arrayOf("/_assets/", "/icons/", "/katex/")

    /** 文件名里含 8 位以上十六进制片段才视为内容哈希命名，可长缓存；其余一律 no-cache。 */
    private val CONTENT_HASH_IN_NAME = Regex("[0-9a-f]{8,}", RegexOption.IGNORE_CASE)

    @Volatile
    private var snapshot: BundleSnapshot? = null

    /** 后台构建完成、等待安全时机切换的新快照。 */
    @Volatile
    private var pendingSnapshot: BundleSnapshot? = null

    private val hitCount = AtomicLong()
    private val missCount = AtomicLong()

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "local-bundle")
    }
    private val refreshInFlight = AtomicBoolean(false)
    private val snapshotLoadQueued = AtomicBoolean(false)

    private fun log(message: String) {
        BrowserWebViewHolder.writeBrowserLog("localbundle: $message")
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 启动/打开浏览器时调用（主线程，非阻塞）：按节流策略决定是否去探测官方版本。
     * 6h 节流；失败按 1h→6h→24h 退避；[forceRefresh] 忽略节流；
     * 上次会话有 drift 标记时跳过 6h 节流（但保留失败退避）。
     */
    fun refreshIfStale(context: Context, forceRefresh: Boolean = false) {
        val app = context.applicationContext
        ensureSnapshotLoaded(app)
        val prefs = prefs(app)
        if (!forceRefresh && !shouldCheckNow(prefs)) return
        if (!refreshInFlight.compareAndSet(false, true)) return
        worker.execute {
            try {
                refreshNow(app, prefs, forceRefresh)
            } catch (t: Throwable) {
                log("refresh crashed: $t")
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    private fun shouldCheckNow(prefs: SharedPreferences): Boolean {
        val now = System.currentTimeMillis()
        val failCount = prefs.getInt(KEY_FAIL_COUNT, 0)
        if (failCount > 0) {
            val lastFail = prefs.getLong(KEY_LAST_FAIL_MS, 0)
            if (now - lastFail < backoffMs(failCount)) return false
        } else {
            val drift = prefs.getBoolean(KEY_DRIFT, false)
            val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0)
            if (!drift && now - lastCheck < CHECK_INTERVAL_MS) return false
        }
        return true
    }

    private fun backoffMs(failCount: Int): Long = when {
        failCount <= 1 -> BACKOFF_FIRST_MS
        failCount == 2 -> BACKOFF_SECOND_MS
        else -> BACKOFF_LATER_MS
    }

    private fun refreshNow(context: Context, prefs: SharedPreferences, forceRefresh: Boolean) {
        val now = System.currentTimeMillis()
        val active = OfficialBundleSync.resolveActive(context)

        // 主路径：App 自己向官方接口查版本并 HTTP 下载（免 root）。
        val remote = try {
            RemoteBundleDownloader.checkForUpdate(context)
        } catch (t: Throwable) {
            // 接口失败 / 无网 → 回退官方目录 su 复制
            log("remote check failed, fallback to official copy: $t")
            fallbackCopyOfficial(context, prefs, now, forceRefresh, active)
            return
        }

        if (remote != null) {
            if (active != null &&
                OfficialBundleSync.compareVersions(active.version, remote.version) > 0
            ) {
                // 接口给了更旧的一代（官方回滚）：保留我们更新的一代，别用旧包覆盖
                log("keep newer local bundle: local=${active.version} remote=${remote.version}")
                recordSuccess(prefs, now, active.version)
                return
            }
            if (active != null && !active.legacy &&
                OfficialBundleSync.compareVersions(active.version, remote.version) == 0
            ) {
                // 同版本号已在本地（新布局），不重复下载，避免删除正在服务的 active 目录
                log("remote manifest same as active: ${active.version}")
                recordSuccess(prefs, now, active.version)
                return
            }
            log(
                "remote update available: active=${active?.version ?: "none"} " +
                    "remote=${remote.version} force=$forceRefresh"
            )
            val outcome = RemoteBundleDownloader.download(context, remote)
            if (outcome.ok) {
                recordSuccess(prefs, now, remote.version)
                // 下载完成只准备 pending，实际切 snapshot 等 onPageFinished / 下次 obtain
                loadPendingSnapshot(context)
                return
            }
            log("remote download failed, fallback to official copy: ${outcome.reason}")
            fallbackCopyOfficial(context, prefs, now, forceRefresh, active)
            return
        }

        // 接口明确「无更新」
        if (active != null) {
            log("remote up to date: ${active.version}")
            recordSuccess(prefs, now, active.version)
            return
        }
        // 既没有本地包、接口又没给 manifest：回退官方目录复制
        log("no local bundle and no remote manifest, fallback to official copy")
        fallbackCopyOfficial(context, prefs, now, forceRefresh, active)
    }

    /** Fallback：从官方 App 的 app_assetManager 目录用 su 复制（原逻辑，保留）。 */
    private fun fallbackCopyOfficial(
        context: Context,
        prefs: SharedPreferences,
        now: Long,
        forceRefresh: Boolean,
        active: ActiveBundle?,
    ) {
        val officialVersion = OfficialBundleSync.probeVersion(context)
        if (officialVersion == null) {
            recordFailure(prefs, now, "official version probe failed")
            return
        }

        if (active != null) {
            val cmp = OfficialBundleSync.compareVersions(active.version, officialVersion)
            if (cmp > 0) {
                // 官方被降级/回滚：保留我们更新的一代，别用旧包覆盖
                log("keep newer local bundle: local=${active.version} official=$officialVersion")
                recordSuccess(prefs, now, active.version)
                return
            }
            if (cmp == 0 && !active.legacy) {
                log("bundle up to date (official copy): $officialVersion")
                recordSuccess(prefs, now, officialVersion)
                return
            }
        }

        log(
            "refreshing bundle from official dir: active=${active?.version ?: "none"} " +
                "official=$officialVersion force=$forceRefresh"
        )
        val outcome = OfficialBundleSync.copyVersion(context, officialVersion)
        if (!outcome.ok) {
            recordFailure(prefs, now, outcome.reason)
            return
        }
        recordSuccess(prefs, now, officialVersion)
        // 复制完成只准备 pending，实际切 snapshot 等 onPageFinished / 下次 obtain
        loadPendingSnapshot(context)
    }

    private fun recordSuccess(prefs: SharedPreferences, now: Long, version: String) {
        prefs.edit()
            .putLong(KEY_LAST_CHECK_MS, now)
            .putString(KEY_LAST_COPIED_VER, version)
            .putInt(KEY_FAIL_COUNT, 0)
            .putLong(KEY_LAST_FAIL_MS, 0)
            .putBoolean(KEY_DRIFT, false)
            .apply()
    }

    private fun recordFailure(prefs: SharedPreferences, now: Long, reason: String) {
        val failCount = prefs.getInt(KEY_FAIL_COUNT, 0) + 1
        log("refresh failed (#$failCount): $reason")
        prefs.edit()
            .putInt(KEY_FAIL_COUNT, failCount)
            .putLong(KEY_LAST_FAIL_MS, now)
            .putLong(KEY_LAST_CHECK_MS, now)
            .apply()
    }

    /** 冷启动先把现有 active 包读成快照；不受刷新节流影响，也不阻塞主线程。 */
    private fun ensureSnapshotLoaded(context: Context) {
        if (snapshot != null || pendingSnapshot != null) return
        if (!snapshotLoadQueued.compareAndSet(false, true)) return
        worker.execute {
            try {
                loadPendingSnapshot(context)
            } catch (t: Throwable) {
                log("snapshot load crashed: $t")
            } finally {
                snapshotLoadQueued.set(false)
            }
        }
    }

    private fun loadPendingSnapshot(context: Context) {
        val active = OfficialBundleSync.resolveActive(context)
        if (active == null) {
            log("no active bundle to snapshot")
            return
        }
        val loaded = BundleSnapshot.load(active.root, active.version)
        if (loaded == null) {
            log("snapshot load failed: ${active.root.absolutePath}")
            return
        }
        pendingSnapshot = loaded
        log(
            "snapshot prepared: ver=${loaded.version} headers=${loaded.contentTypes.size} " +
                "legacy=${active.legacy}"
        )
    }

    /**
     * 在安全时机把 pending 快照切成当前快照（onPageFinished / 下次 obtain）。
     * 切换时清空命中统计，让漂移信号反映当前这一代而不是历史累计。
     */
    fun applyPendingSwitch() {
        val pending = pendingSnapshot ?: return
        pendingSnapshot = null
        val current = snapshot
        if (current != null &&
            current.version == pending.version &&
            current.root.absolutePath == pending.root.absolutePath
        ) {
            return
        }
        snapshot = pending
        hitCount.set(0)
        missCount.set(0)
        val previous = current?.version?.let { " (was $it)" } ?: ""
        log("snapshot switched: ver=${pending.version}$previous")
    }

    /** 页面加载完成回调：先应用 pending 切换（本页已结束，不会混代），再输出命中统计。 */
    fun onPageFinished(context: Context) {
        applyPendingSwitch()
        logStats(context.applicationContext)
    }

    private fun logStats(context: Context) {
        val current = snapshot
        val hits = hitCount.get()
        val misses = missCount.get()
        val total = hits + misses
        val rate = if (total == 0L) 0.0 else hits * 100.0 / total
        val rateText = "%.1f".format(Locale.US, rate)
        BrowserWebViewHolder.writeBrowserLog(
            "localbundle stats: ver=${current?.version ?: "none"} " +
                "hits=$hits misses=$misses rate=$rateText%"
        )
        if (current != null &&
            misses > hits &&
            rate < DRIFT_MAX_RATE_PERCENT
        ) {
            val prefs = prefs(context)
            if (!prefs.getBoolean(KEY_DRIFT, false)) {
                prefs.edit().putBoolean(KEY_DRIFT, true).apply()
            }
            BrowserWebViewHolder.writeBrowserLog(
                "localbundle stale suspected: ver=${current.version} " +
                    "hits=$hits misses=$misses rate=$rateText%"
            )
        }
    }

    /**
     * 供 shouldInterceptRequest 调用；非本地可服务请求返回 null（走网络）。
     *
     * ⚠️ 只服务静态资源（/_assets、/icons、/katex）。**绝不拦截 HTML/API**：
     * HTML 带服务端 preload/CSRF/CSP/SRI 与 bridge 版本协商，本地返回会白屏或丢登录态；
     * 静态资源缺失/版本不匹配时返回 null 自动回退网络（软失败）。
     * 带 Range 的请求直接放行网络（本地只实现了 200 全量响应）。
     */
    fun responseFor(
        uri: Uri,
        isMainFrame: Boolean,
        requestHeaders: Map<String, String> = emptyMap(),
    ): WebResourceResponse? {
        if (isMainFrame) return null // 主文档永远走线上（保留服务端注入与登录态）
        val host = uri.host?.lowercase() ?: return null
        if (host != "app.notion.com") return null
        val path = uri.path ?: return null
        if (!isStaticPath(path)) return null
        if (requestHeaders.keys.any { it.equals("Range", ignoreCase = true) }) return null

        // 只读快照：没有快照/文件缺失都走网络；此时不计 miss，避免把“尚未加载”误判为版本落后
        val current = snapshot ?: return null
        return try {
            serve(current, path)
        } catch (e: IOException) {
            missCount.incrementAndGet()
            log("serve failed: $path $e")
            null
        } catch (e: SecurityException) {
            missCount.incrementAndGet()
            log("serve denied: $path $e")
            null
        }
    }

    private fun serve(current: BundleSnapshot, path: String): WebResourceResponse? {
        val file = current.fileFor(path)
        if (file == null) {
            missCount.incrementAndGet()
            return null
        }

        val headerType = current.contentTypeForPath(path)
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val contentType = headerType ?: contentTypeFor(path)

        val headers = HashMap<String, String>(4)
        headers["Cache-Control"] = if (isContentHashed(file.name)) {
            "public, max-age=31536000, immutable"
        } else {
            "no-cache"
        }
        current.etagForPath(path)?.let { headers["ETag"] = it }
        current.lastModifiedForPath(path)?.let { headers["Last-Modified"] = it }
        headers["Content-Length"] = file.length().toString()

        // 二进制资源不传 charset，否则部分 WebView 会按文本解码 wasm/字体/图片
        val encoding = if (isTextual(contentType)) "utf-8" else null
        hitCount.incrementAndGet()
        return WebResourceResponse(
            contentType,
            encoding,
            200,
            "OK",
            headers,
            BufferedInputStream(FileInputStream(file), 64 * 1024),
        )
    }

    private fun isStaticPath(path: String): Boolean =
        STATIC_PREFIXES.any { path.startsWith(it) }

    private fun isContentHashed(fileName: String): Boolean {
        val stem = fileName.substringBeforeLast('.', fileName)
        return CONTENT_HASH_IN_NAME.containsMatchIn(stem)
    }

    private fun isTextual(mime: String): Boolean {
        val base = mime.substringBefore(';').trim().lowercase()
        return base.startsWith("text/") ||
            base == "application/json" || base.endsWith("+json") ||
            base == "application/javascript" || base == "application/x-javascript" ||
            base == "application/xml" || base.endsWith("+xml") ||
            base == "image/svg+xml"
    }

    private fun contentTypeFor(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "js", "mjs" -> "text/javascript"
            "css" -> "text/css"
            "html" -> "text/html"
            "json", "map" -> "application/json"
            "webmanifest" -> "application/manifest+json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "mp4" -> "video/mp4"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
        }
    }
}