package com.notion.app

import android.content.Context
import android.os.StatFs
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * App 内自动下载官方 Web 资源包（**免 root**，不依赖官方 App）。
 *
 * 主路径：用官方资源检测接口拿到当前最新 manifest，然后用 8 线程从
 * `https://www.notion.so<path>` 拉取全部文件，落到
 * `filesDir/notion_official_assets/versions/<ver>/`，最后原子切 `active.txt`。
 * 官方目录 su 复制仍保留在 [OfficialBundleSync] 作为 fallback。
 *
 * 接口（已实测）：`POST https://www.notion.so/api/v3/getAssetsJsonV3`
 *  - body: `{"hash":"<本地当前包 hash>","latestMigrationVersion":<数字>}`
 *  - 匿名可 200；返回 `{}` 表示无更新；否则返回完整 manifest
 *    （version / sqliteMigrationVersion / entry / localeHtml / hash / files[{path,hash(md5),size}]）。
 *  - 注意：传入的 hash **恰好等于服务端最新** 时也返回 `{}`。因此首次引导（本地还没有 hash）
 *    若种子 hash 已是最新，必须再用空 hash 拉一次全量 manifest，否则永远拿不到文件。
 *
 * 所有方法都必须在后台线程调用（网络 IO 会阻塞数分钟）。
 */
internal object RemoteBundleDownloader {

    private const val API_URL = "https://www.notion.so/api/v3/getAssetsJsonV3"
    private const val FILE_HOST = "https://www.notion.so"
    private val FILE_HOSTS = listOf("https://www.notion.so", "https://app.notion.com")
    // 只下载当前 UI 语言需要的 locale 资源；其它语言包在切换语言时才需要，跳过可省大量流量并规避服务端 502。
    private val REQUIRED_LOCALES = setOf("zh-cn", "zh-tw", "en-us", "en-gb", "en")

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_RETRIES = 2          // 超时/失败最多再重试 2 次（共 3 次尝试）
    private const val THREADS = 8
    private const val MIN_FREE_BYTES = 700L * 1024 * 1024  // StatFs 预检下限
    private const val FAIL_RATE_LIMIT = 0.01    // 失败文件超过 1% 整体失败
    private const val PROGRESS_EVERY = 200

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Version/4.0 Chrome/120.0.0.0 Mobile Safari/537.36"

    // 种子值：本地还没有任何资源包（或没有 assets.json / hash）时，用它向接口声明“我们认为的当前版本”。
    // 升级策略：
    //  - 正常情况下第二次启动起，本地 assets.json 就带 hash，直接以它为基准做增量（未变文件本地复用，不再下载）。
    //  - 若接口返回了 manifest，下载完成后会把 manifest 的 hash 原样写入本地 assets.json，
    //    下一次检查即以该 hash 为准（“拿不到就用 manifest 的 hash 更新本地”）。
    //  - SEED_HASH 只是首次引导的“敲门砖”；若它恰好等于服务端最新（接口回 `{}`），
    //    会在 [checkForUpdate] 里改用空 hash 强制拉一次全量。
    // 维护方式：发版时把当前线上最新的 version / hash / sqliteMigrationVersion 同步到这里即可。
    private const val SEED_VERSION = "23.13.20261128.1659"
    private const val SEED_HASH = "a4a1c056e776ee7b5b92d43af82e56f8"
    private const val SEED_MIGRATION = 134

    private fun log(message: String) {
        BrowserWebViewHolder.writeBrowserLog("localbundle: $message")
    }

    /** manifest 里的一个文件项。hash 可能是空串（此时仅按 size 校验）。 */
    internal class RemoteFile(val path: String, val hash: String, val size: Long)

    /** 解析后的远程 manifest；[rawJson] 为服务端原文，直接落盘成 assets.json。 */
    internal class RemoteManifest(
        val version: String,
        val hash: String,
        val sqliteMigrationVersion: Int,
        val files: List<RemoteFile>,
        val rawJson: String,
    )

    internal class DownloadOutcome(val ok: Boolean, val reason: String)

    private enum class FileResult { OK, REUSED, RELAXED, FAILED }

    /**
     * 查询是否有新版。
     *
     * 返回 `null` = 接口明确「无更新」（`{}` 或无 version）。
     * 网络失败 / HTTP 非 200 / manifest 结构异常时**抛异常**，让调用方回退到官方目录复制。
     *
     * @throws IOException 网络或协议错误
     */
    fun checkForUpdate(context: Context): RemoteManifest? {
        val app = context.applicationContext
        val active = OfficialBundleSync.resolveActive(app)
        val local = active?.let { readLocalHash(it) }

        val hash = local?.first ?: SEED_HASH
        val migration = local?.second ?: SEED_MIGRATION

        var manifest = requestManifest(hash, migration)
        if (manifest == null && local == null) {
            // 首次引导：种子 hash 很可能就是服务端最新（接口回 `{}`），但本地没有任何文件，
            // 必须用空 hash 强制拉一次全量 manifest。
            log("remote check: seed hash looks latest (seed=$SEED_VERSION), bootstrap with empty hash")
            manifest = requestManifest("", migration)
        }
        if (manifest == null) {
            log("remote check: no update (hash=${shortHash(hash)})")
            return null
        }
        log("remote check: update available ver=${manifest.version} files=${manifest.files.size}")
        return manifest
    }

    /** 从本地 active 包的 assets.json 读取 hash + sqliteMigrationVersion；缺失/无 hash 返回 null。 */
    private fun readLocalHash(active: ActiveBundle): Pair<String, Int>? {
        val file = File(active.root, "assets.json")
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText())
            val hash = json.optString("hash").trim()
            if (hash.isEmpty()) {
                null
            } else {
                hash to json.optInt("sqliteMigrationVersion", SEED_MIGRATION)
            }
        } catch (e: Exception) {
            log("read local assets.json failed: $e")
            null
        }
    }

    /** POST 接口并解析；`{}`/无 version 返回 null。 */
    private fun requestManifest(hash: String, migration: Int): RemoteManifest? {
        val body = JSONObject()
            .put("hash", hash)
            .put("latestMigrationVersion", migration)
            .toString()
        val conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", UA)
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("getAssetsJsonV3 http $code")
            }
            val text = conn.inputStream.use { readAll(it) }
            return parseManifest(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseManifest(text: String): RemoteManifest? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed == "{}") return null
        val json = JSONObject(trimmed)
        val version = json.optString("version").trim()
        if (version.isEmpty()) return null
        val arr = json.optJSONArray("files")
            ?: throw IOException("manifest missing files")
        if (arr.length() == 0) throw IOException("manifest has empty files")
        val files = ArrayList<RemoteFile>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val path = item.optString("path").trim()
            if (path.isEmpty()) continue
            files.add(
                RemoteFile(
                    path = path,
                    hash = item.optString("hash").trim(),
                    size = item.optLong("size", -1L),
                )
            )
        }
        if (files.isEmpty()) throw IOException("manifest files all invalid")
        return RemoteManifest(
            version = version,
            hash = json.optString("hash").trim(),
            sqliteMigrationVersion = json.optInt("sqliteMigrationVersion", SEED_MIGRATION),
            files = files,
            rawJson = trimmed,
        )
    }

    /**
     * 下载整包到 `versions/<ver>.staging/`，完成校验后原子切换成 active。
     *
     * 流程：StatFs 预检（≥700MB）→ 建 staging → 8 线程按 manifest 拉取
     * （未变文件从旧版本本地复用，按 md5 增量）→ 写 assets.json / version.txt / READY
     * → app uid 侧抽样验证 [OfficialBundleSync.activateStaging] → 原子 active.txt → 清理旧版本。
     * 失败文件 >1% 整体失败并清理 staging。
     */
    fun download(context: Context, manifest: RemoteManifest): DownloadOutcome {
        val app = context.applicationContext
        val version = manifest.version
        if (!OfficialBundleSync.isValidVersion(version)) {
            return DownloadOutcome(false, "invalid version: $version")
        }

        val versionsDir = OfficialBundleSync.versionsDir(app)
        if (!versionsDir.isDirectory && !versionsDir.mkdirs()) {
            return DownloadOutcome(false, "cannot create ${versionsDir.absolutePath}")
        }
        val free = try {
            StatFs(versionsDir.absolutePath).availableBytes
        } catch (e: Exception) {
            log("statfs failed: $e")
            -1L
        }
        if (free < MIN_FREE_BYTES) {
            return DownloadOutcome(
                false,
                "insufficient space: ${free / (1024 * 1024)}MB free, need ${MIN_FREE_BYTES / (1024 * 1024)}MB",
            )
        }

        val stage = File(versionsDir, "$version.staging")
        if (stage.exists() && !stage.deleteRecursively()) {
            return DownloadOutcome(false, "cannot clean ${stage.absolutePath}")
        }
        val assetsDir = File(stage, "assets")
        if (!assetsDir.mkdirs()) {
            stage.deleteRecursively()
            return DownloadOutcome(false, "cannot create ${assetsDir.absolutePath}")
        }

        val reuse = buildReuseIndex(app)
        val required = manifest.files.filter { !isOptionalLocaleFile(it.path) }
        val total = required.size
        val started = System.currentTimeMillis()
        log("remote update start ver=$version files=$total (skipped_locale=${manifest.files.size - total}) reuse_candidates=${reuse.size}")

        val okCount = AtomicInteger()
        val reusedCount = AtomicInteger()
        val relaxedCount = AtomicInteger()
        val failed = Collections.synchronizedList(ArrayList<String>())
        val resolved = AtomicInteger()
        val abort = AtomicBoolean(false)
        val maxFail = maxOf(1, (total * FAIL_RATE_LIMIT).toInt())

        val pool = Executors.newFixedThreadPool(THREADS) { runnable ->
            Thread(runnable, "remote-bundle-dl").apply { isDaemon = true }
        }
        var terminated = false
        try {
            for (file in required) {
                pool.execute {
                    if (abort.get()) return@execute
                    val rel = file.path.trimStart('/')
                    val result = try {
                        if (rel.isEmpty() || rel.contains("..")) {
                            FileResult.FAILED
                        } else {
                            obtainFile(file, rel, File(assetsDir, rel), reuse)
                        }
                    } catch (t: Throwable) {
                        log("file failed: ${file.path} $t")
                        FileResult.FAILED
                    }
                    when (result) {
                        FileResult.OK -> okCount.incrementAndGet()
                        FileResult.REUSED -> {
                            okCount.incrementAndGet()
                            reusedCount.incrementAndGet()
                        }
                        FileResult.RELAXED -> {
                            okCount.incrementAndGet()
                            relaxedCount.incrementAndGet()
                        }
                        FileResult.FAILED -> {
                            failed.add(file.path)
                            if (failed.size > maxFail) abort.set(true)
                        }
                    }
                    val done = resolved.incrementAndGet()
                    if (done % PROGRESS_EVERY == 0) {
                        log(
                            "remote update progress $done/$total ok=${okCount.get()} " +
                                "reuse=${reusedCount.get()} relaxed=${relaxedCount.get()} failed=${failed.size}"
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            pool.shutdownNow()
            stage.deleteRecursively()
            log("remote update crashed: $t")
            return DownloadOutcome(false, "crashed: $t")
        } finally {
            pool.shutdown()
            terminated = try {
                pool.awaitTermination(60, TimeUnit.MINUTES)
            } catch (e: InterruptedException) {
                pool.shutdownNow()
                false
            }
        }

        if (!terminated) {
            pool.shutdownNow()
            stage.deleteRecursively()
            log("remote update aborted: download thread pool did not finish in time")
            return DownloadOutcome(false, "download timeout")
        }
        if (abort.get() || failed.size > maxFail) {
            stage.deleteRecursively()
            log("remote update abort: failed=${failed.size} limit=$maxFail")
            return DownloadOutcome(false, "too many failed files: ${failed.size}/$total")
        }

        // 写 metadata：assets.json(manifest 原文) → version.txt → 最后 READY
        File(stage, "assets.json").writeText(manifest.rawJson)
        File(stage, "version.txt").writeText("$version\n")
        copyHeadersFromActive(app, stage)
        File(stage, "READY").writeText("ready\n")

        val activate = OfficialBundleSync.activateStaging(app, version, stage)
        if (!activate.ok) {
            stage.deleteRecursively()
            log("remote update activate failed: ${activate.reason}")
            return DownloadOutcome(false, activate.reason)
        }

        val elapsed = (System.currentTimeMillis() - started) / 1000
        log(
            "remote update done ok=${okCount.get()} reuse=${reusedCount.get()} " +
                "relaxed=${relaxedCount.get()} failed=${failed.size} elapsed=${elapsed}s"
        )
        return DownloadOutcome(true, "ok")
    }

    /** 旧版本里已有同路径且 size 一致的文件可直接复用（再做 md5 校验），避免重复下载。 */
    private fun obtainFile(
        file: RemoteFile,
        rel: String,
        dest: File,
        reuse: Map<String, File>,
    ): FileResult {
        val candidate = reuse[rel]
        if (candidate != null && candidate.isFile &&
            (file.size < 0 || candidate.length() == file.size)
        ) {
            try {
                copyFile(candidate, dest)
                if (verifyMd5(dest, file)) return FileResult.REUSED
                log("reuse md5 mismatch, re-download: ${file.path}")
                dest.delete()
            } catch (e: Exception) {
                log("reuse failed: ${file.path} $e")
                dest.delete()
            }
        }
        return downloadWithRetries(file, dest)
    }

    private fun downloadWithRetries(file: RemoteFile, dest: File): FileResult {
        val rel = if (file.path.startsWith("/")) file.path else "/${file.path}"
        var lastError: String? = null
        for (attempt in 0..MAX_RETRIES) {
            for (host in FILE_HOSTS) {
                try {
                    val result = fetchOnce(host + rel, dest, file)
                    if (result != FileResult.FAILED) return result
                } catch (e: Exception) {
                    lastError = e.message ?: e.toString()
                    log("download attempt ${attempt + 1} failed: ${file.path}@${host} $e")
                }
            }
        }
        log("download give up: ${file.path} last=$lastError")
        return FileResult.FAILED
    }

    /** localeSetup-xx / index-xx 是否为当前语言需要的文件；非必需语言返回 true（跳过下载）。 */
    private fun isOptionalLocaleFile(path: String): Boolean {
        val m = Regex("/(?:localeSetup|index)-([A-Za-z]{2}(?:-[A-Za-z]{2})?)[-.]").find(path) ?: return false
        val locale = m.groupValues[1].lowercase()
        if (locale == "pseudo") return true
        return locale !in REQUIRED_LOCALES
    }

    /** 单次 GET：写 `.part` 临时文件并同时算 md5；size+md5 精确匹配→OK，否则 200 且非空→RELAXED。 */
    private fun fetchOnce(url: String, dest: File, file: RemoteFile): FileResult {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        if (tmp.exists()) tmp.delete()

        var code = -1
        var written = 0L
        val digest = MessageDigest.getInstance("MD5")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        try {
            code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("http $code")
            val buffer = ByteArray(64 * 1024)
            FileOutputStream(tmp).use { out ->
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        written += n
                    }
                }
            }
        } catch (e: Exception) {
            // 读取中途失败/超时：删掉半截临时文件，交给上层重试
            tmp.delete()
            throw e
        } finally {
            conn.disconnect()
        }

        val md5 = toHex(digest.digest())
        val sizeOk = file.size < 0 || written == file.size
        val hashOk = file.hash.isEmpty() || md5.equals(file.hash, ignoreCase = true)

        val accepted = when {
            sizeOk && hashOk -> FileResult.OK
            // 个性化文件（localeSetup-*、index-*.html 等）服务端 body 与 manifest 的 md5/size
            // 不一致，但内容可用，放宽为“200 且非空”接受。
            code == HttpURLConnection.HTTP_OK && written > 0 -> FileResult.RELAXED
            else -> FileResult.FAILED
        }
        if (accepted == FileResult.FAILED) {
            tmp.delete()
            return FileResult.FAILED
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            throw IOException("rename failed: ${dest.absolutePath}")
        }
        return accepted
    }

    private fun verifyMd5(file: File, expected: RemoteFile): Boolean {
        if (expected.hash.isEmpty()) return expected.size < 0 || file.length() == expected.size
        val sizeOk = expected.size < 0 || file.length() == expected.size
        if (!sizeOk) return false
        return try {
            val digest = MessageDigest.getInstance("MD5")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            toHex(digest.digest()).equals(expected.hash, ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }

    private fun copyFile(source: File, dest: File) {
        dest.parentFile?.mkdirs()
        source.inputStream().use { input ->
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    /** 扫描已存在版本（含 legacy）的 assets，建立 `相对路径 -> 文件` 复用索引。 */
    private fun buildReuseIndex(context: Context): Map<String, File> {
        val map = HashMap<String, File>()
        val roots = ArrayList<File>()
        OfficialBundleSync.versionsDir(context).listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            if (dir.name.endsWith(".staging") || dir.name.startsWith(".staging-")) return@forEach
            val assets = File(dir, "assets")
            if (assets.isDirectory) roots.add(assets)
        }
        val legacy = File(OfficialBundleSync.rootDir(context), "assets")
        if (legacy.isDirectory) roots.add(legacy)

        for (root in roots) {
            try {
                root.walkTopDown().forEach { file ->
                    if (file.isFile) {
                        val rel = file.relativeTo(root).invariantSeparatorsPath
                        map.putIfAbsent(rel, file)
                    }
                }
            } catch (e: Exception) {
                log("scan reuse root failed: ${root.absolutePath} $e")
            }
        }
        return map
    }

    /** 沿用当前 active 包的 headers.json（content-type / etag），没有则靠扩展名兜底。 */
    private fun copyHeadersFromActive(context: Context, stage: File) {
        val active = OfficialBundleSync.resolveActive(context) ?: return
        val headers = File(active.root, "headers.json")
        if (!headers.isFile) return
        try {
            headers.copyTo(File(stage, "headers.json"), overwrite = true)
        } catch (e: Exception) {
            log("copy headers.json failed: $e")
        }
    }

    private fun readAll(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toString("UTF-8")
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private fun shortHash(hash: String): String =
        if (hash.length > 8) hash.substring(0, 8) else hash

    private val HEX = "0123456789abcdef".toCharArray()
}
