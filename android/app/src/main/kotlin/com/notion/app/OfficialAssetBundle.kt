package com.notion.app

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地回源官方 Web 前端包（复刻官方 App 的「本地 shell」架构）。
 *
 * 官方 Notion Android 把网页前端整包放在
 * `/data/data/notion.id/app_assetManager/<version>/assets`，并附带
 * assets.json（entry/localeHtml/files）与 headers.json（path→content-type/etag）。
 *
 * 本对象在获得 root 的前提下把这份资源复制到我们 App 的 filesDir，然后在
 * WebViewClient.shouldInterceptRequest 里只把 `app.notion.com` 的静态资源
 * （/_assets、/icons、/katex）改为本地返回；HTML 与 API 一律走网络（保留
 * 服务端 preload/CSRF/CSP/SRI 与 bridge 版本协商）。缺失自动回退网络。
 */
internal object OfficialAssetBundle {

    private fun log(message: String) {
        BrowserWebViewHolder.writeBrowserLog("localbundle: $message")
    }

    private const val OFFICIAL_PKG = "notion.id"
    private const val ROOT_DIR_NAME = "notion_official_assets"
    private const val VERSION_FILE = "version.txt"

    @Volatile
    private var loaded = false

    @Volatile
    private var rootDir: File? = null

    @Volatile
    private var entryHtmlPath: String = "/_assets/mobile/index.html"

    /** path -> content-type */
    private val contentTypeByPath = HashMap<String, String>()

    private val copyStarted = AtomicBoolean(false)

    private fun officialRoot(context: Context): File =
        File(context.filesDir, ROOT_DIR_NAME)

    private fun assetsDir(context: Context): File =
        File(officialRoot(context), "assets")

    fun isAvailable(context: Context): Boolean {
        ensureLoaded(context)
        return loaded && assetsDir(context).isDirectory
    }

    /** 启动时调用：目录不存在则尝试 root 复制（后台线程）。 */
    fun ensureCopied(context: Context) {
        val root = officialRoot(context)
        if (File(root, VERSION_FILE).isFile && File(root, "assets").isDirectory) {
            log("local bundle ready: ${File(root, VERSION_FILE).readText().trim()}")
            return
        }
        if (!copyStarted.compareAndSet(false, true)) return
        Thread {
            val ok = runCatching { copyFromOfficial(context) }.getOrElse { e ->
                log("local bundle copy failed: $e")
                false
            }
            log("local bundle copy result=$ok")
        }.start()
    }

    private fun copyFromOfficial(context: Context): Boolean {
        val uid = android.os.Process.myUid()
        val dest = officialRoot(context)
        val tmp = File(context.filesDir, ROOT_DIR_NAME + ".tmp")
        val script = buildString {
            append("set -e; ")
            append("BASE=/data/data/$OFFICIAL_PKG/app_assetManager; ")
            append("VER=\$(ls \$BASE 2>/dev/null | grep -E '^[0-9]' | sort | tail -n 1); ")
            append("SRC=\$BASE/\$VER; ")
            append("test -d \$SRC/assets; ")
            append("rm -rf '${tmp.absolutePath}'; mkdir -p '${tmp.absolutePath}'; ")
            append("cp -a \$SRC/assets '${tmp.absolutePath}/assets'; ")
            append("cp \$SRC/assets.json '${tmp.absolutePath}/' 2>/dev/null || true; ")
            append("cp \$SRC/headers.json '${tmp.absolutePath}/' 2>/dev/null || true; ")
            append("echo \$VER > '${tmp.absolutePath}/$VERSION_FILE'; ")
            append("chown -R $uid:$uid '${tmp.absolutePath}'; ")
            append("rm -rf '${dest.absolutePath}'; mv '${tmp.absolutePath}' '${dest.absolutePath}'")
        }
        val proc = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        log("local bundle copy exit=$code out=${output.take(400)}")
        return code == 0 && File(dest, "assets").isDirectory
    }

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        val root = officialRoot(context)
        if (!File(root, "assets").isDirectory) return
        runCatching {
            val assetsJson = File(root, "assets.json")
            if (assetsJson.isFile) {
                val json = JSONObject(assetsJson.readText())
                // 中文环境优先 zh-CN
                val localeHtml = json.optJSONObject("localeHtml")
                val zh = localeHtml?.optString("zh-CN").orEmpty()
                if (zh.isNotBlank()) entryHtmlPath = zh
            }
            val headers = File(root, "headers.json")
            if (headers.isFile) {
                val json = JSONObject(headers.readText())
                val keys = json.keys()
                while (keys.hasNext()) {
                    val path = keys.next()
                    val v = json.optJSONObject(path) ?: continue
                    val ct = v.optString("content-type").orEmpty()
                    if (ct.isNotBlank()) contentTypeByPath[path] = ct
                }
            }
            rootDir = root
            loaded = true
            log("local bundle loaded: entry=$entryHtmlPath headers=${contentTypeByPath.size}")
        }.onFailure { log("local bundle load failed: $it") }
    }

    private fun contentTypeFor(path: String): String {
        contentTypeByPath[path]?.let { return it }
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "js", "mjs" -> "text/javascript"
            "css" -> "text/css"
            "html" -> "text/html"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    private fun localFile(context: Context, path: String): File? {
        val root = rootDir ?: return null
        val rel = path.trimStart('/')
        if (rel.isEmpty() || rel.contains("..")) return null
        val f = File(File(root, "assets"), rel)
        return if (f.isFile) f else null
    }

    /** 供 shouldInterceptRequest 调用；非本地可服务请求返回 null（走网络）。
     *  ⚠️ 只服务静态资源（/_assets、/icons、/katex）。**绝不拦截 HTML/API**：
     *  HTML 带服务端 preload/CSRF/CSP/SRI 与 bridge 版本协商，本地返回会白屏或丢登录态；
     *  静态资源缺失/版本不匹配时返回 null 自动回退网络（软失败）。
     */
    fun responseFor(context: Context, uri: Uri, isMainFrame: Boolean): WebResourceResponse? {
        val host = uri.host?.lowercase() ?: return null
        if (host != "app.notion.com" && host != "www.notion.so") return null
        if (isMainFrame) return null // 主文档永远走线上（保留服务端注入与登录态）
        ensureLoaded(context)
        if (!loaded) return null
        val path = uri.path ?: return null

        // 静态资源
        if (path.startsWith("/_assets/") || path.startsWith("/icons/") || path.startsWith("/katex/")) {
            val file = localFile(context, path) ?: return null
            val ct = contentTypeFor(path)
            return WebResourceResponse(ct, "utf-8", 200, "OK",
                mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
                file.inputStream())
        }
        return null
    }
}
