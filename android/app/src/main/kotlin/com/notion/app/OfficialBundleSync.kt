package com.notion.app

import android.content.Context
import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Collections

/**
 * 官方资源目录（`/data/data/notion.id/app_assetManager`）的 root 侧探测与复制。
 *
 * 这里的所有方法都必须在后台线程调用：`su` 进程、目录遍历、JSON 解析都可能耗秒级。
 * 约定：
 *  - 新布局 `filesDir/notion_official_assets/versions/<ver>/{assets,assets.json,headers.json,version.txt,READY}`
 *    以及根目录 `active.txt`；旧布局 `filesDir/notion_official_assets/{assets,version.txt}` 作为 fallback 读取。
 *  - 复制只写 staging，验证通过后才切 `active.txt`；任何失败都不碰 active.txt。
 */
internal object OfficialBundleSync {

    private const val OFFICIAL_PKG = "notion.id"
    private const val OFFICIAL_BASE = "/data/data/$OFFICIAL_PKG/app_assetManager"
    private const val ROOT_DIR_NAME = "notion_official_assets"
    private const val VERSIONS_DIR_NAME = "versions"
    private const val ACTIVE_FILE = "active.txt"
    private const val READY_FILE = "READY"
    private const val VERSION_FILE = "version.txt"

    private const val PROBE_TIMEOUT_SEC = 8L
    private const val COPY_TIMEOUT_SEC = 180L

    /** StatFs 粗筛下限；真正复制（非硬链）还需要 COPY_SPACE_KB 的余量，由 su 脚本二次判定。 */
    private const val SPACE_FLOOR_BYTES = 64L * 1024 * 1024
    private const val COPY_SPACE_KB = 350L * 1024

    private val VERSION_REGEX = Regex("^\\d{2}\\.\\d+\\.\\d{8}(\\.\\d+)?$")

    /** 目录名（版本号）升序比较；不要用字符串排序。 */
    private val VERSION_DIR_COMPARATOR = Comparator<File> { a, b -> compareVersions(a.name, b.name) }

    private val VERSION_COMPARATOR = Comparator<String> { a, b -> compareVersions(a, b) }

    private fun log(message: String) {
        BrowserWebViewHolder.writeBrowserLog("localbundle: $message")
    }

    internal class CopyOutcome(val ok: Boolean, val reason: String)

    internal class SuResult(val exitCode: Int, val output: String, val timedOut: Boolean)

    fun isValidVersion(value: String): Boolean = VERSION_REGEX.matches(value)

    /** 逐段数字比较，禁止依赖 shell `sort -V`（toybox 不保证有，且字符串排序会把 23.9 排到 23.13 之后）。 */
    fun compareVersions(a: String, b: String): Int {
        val left = a.split('.')
        val right = b.split('.')
        val size = maxOf(left.size, right.size)
        for (i in 0 until size) {
            val x = left.getOrNull(i)?.toLongOrNull() ?: 0L
            val y = right.getOrNull(i)?.toLongOrNull() ?: 0L
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun rootDir(context: Context): File = File(context.filesDir, ROOT_DIR_NAME)

    fun versionsDir(context: Context): File = File(rootDir(context), VERSIONS_DIR_NAME)

    fun versionDir(context: Context, version: String): File = File(versionsDir(context), version)

    private fun stagingDir(context: Context, version: String): File =
        File(versionsDir(context), ".staging-$version")

    /**
     * 当前生效的本地包：优先 active.txt（要求 READY+assets 齐全），其次 versions 下自愈挑最大，
     * 最后回退旧布局（`assets/ + version.txt`）。
     */
    fun resolveActive(context: Context): ActiveBundle? {
        val root = rootDir(context)
        val activeFile = File(root, ACTIVE_FILE)
        val activeVer = activeFile
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
            ?.takeIf { isValidVersion(it) }
        if (activeVer != null) {
            val dir = versionDir(context, activeVer)
            if (isUsableVersionDir(dir)) return ActiveBundle(dir, activeVer, legacy = false)
            log("active.txt points to unusable version: $activeVer")
        }

        // active.txt 丢失/损坏时自愈，避免整包永远不可用
        val recovered = listReadyVersions(context)
            .maxWithOrNull(VERSION_DIR_COMPARATOR)
        if (recovered != null) {
            log("recovered active bundle from versions: ${recovered.name}")
            return ActiveBundle(recovered, recovered.name, legacy = false)
        }

        val legacyAssets = File(root, "assets")
        if (legacyAssets.isDirectory) {
            val legacyVer = File(root, VERSION_FILE)
                .takeIf { it.isFile }
                ?.let { runCatching { it.readText().trim() }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
                ?: "legacy"
            return ActiveBundle(root, legacyVer, legacy = true)
        }
        return null
    }

    private fun isUsableVersionDir(dir: File): Boolean =
        dir.isDirectory && File(dir, "assets").isDirectory && File(dir, READY_FILE).isFile

    private fun listReadyVersions(context: Context): List<File> =
        versionsDir(context).listFiles()
            ?.filter { it.isDirectory && isValidVersion(it.name) && isUsableVersionDir(it) }
            ?: emptyList()

    /**
     * 探测官方最新版本号：`<BASE>/version.json` 的 version 字段优先，否则 `ls -1 <BASE>` 后
     * Kotlin 正则过滤 + 逐段数字比较。8s 超时，超时 destroy。
     */
    fun probeVersion(context: Context): String? {
        val versionJson = runSu("cat '$OFFICIAL_BASE/version.json' 2>/dev/null", PROBE_TIMEOUT_SEC)
        if (!versionJson.timedOut && versionJson.exitCode == 0) {
            val fromJson = runCatching {
                JSONObject(versionJson.output.trim()).optString("version").trim()
            }.getOrNull()
            if (fromJson != null && isValidVersion(fromJson)) {
                log("official version.json -> $fromJson")
                return fromJson
            }
        }

        val listing = runSu("ls -1 '$OFFICIAL_BASE' 2>/dev/null", PROBE_TIMEOUT_SEC)
        if (listing.timedOut) {
            log("official version probe timed out")
            return null
        }
        if (listing.exitCode != 0) {
            log("official version probe exit=${listing.exitCode} out=${listing.output.take(200).trim()}")
            return null
        }
        val versions = listing.output.lineSequence()
            .map { it.trim() }
            .filter { isValidVersion(it) }
            .toList()
        val latest = versions.maxWithOrNull(VERSION_COMPARATOR)
        if (latest == null) log("official version probe found no valid version dir")
        return latest
    }

    /**
     * 原子复制一代资源包。流程：
     *  空间预检（StatFs + df -k）→ 拷到 `.staging-<ver>`（cp -al 优先）→ chown → 写 version.txt
     *  → 最后 touch READY → app uid 侧抽样验证 → staging 改名成正式目录 → 原子 mv active.txt。
     * 任一步失败都清理 staging 并返回原因，active.txt 保持原样。
     */
    fun copyVersion(
        context: Context,
        version: String,
        allowHardlink: Boolean = true,
    ): CopyOutcome {
        if (!isValidVersion(version)) return CopyOutcome(false, "invalid version: $version")

        val versionsDir = versionsDir(context)
        if (!versionsDir.isDirectory && !versionsDir.mkdirs()) {
            return CopyOutcome(false, "cannot create ${versionsDir.absolutePath}")
        }
        val availableBytes = try {
            StatFs(versionsDir.absolutePath).availableBytes
        } catch (e: Exception) {
            log("statfs failed: $e")
            -1L
        }
        if (availableBytes in 0L until SPACE_FLOOR_BYTES) {
            return CopyOutcome(false, "insufficient space: ${availableBytes / (1024 * 1024)}MB free")
        }

        val uid = android.os.Process.myUid()
        val stage = stagingDir(context, version)
        val script = buildCopyScript(version, versionsDir, stage, uid, allowHardlink)
        val result = runSu(script, COPY_TIMEOUT_SEC)
        log("copy exit=${result.exitCode} timeout=${result.timedOut} ver=$version out=${result.output.takeLast(300).trim()}")

        if (result.timedOut) {
            cleanupStaging(stage)
            return CopyOutcome(false, "su timed out after ${COPY_TIMEOUT_SEC}s")
        }
        if (result.exitCode != 0) {
            cleanupStaging(stage)
            return CopyOutcome(false, "su exit=${result.exitCode} out=${result.output.takeLast(300).trim()}")
        }

        val verifyError = verifyBundle(stage, version)
        if (verifyError != null) {
            cleanupStaging(stage)
            // 硬链会继承官方文件的 SELinux/权限属性，app uid 可能读不了；此时退回真实复制一次
            if (allowHardlink && result.output.contains("mode=hardlink")) {
                log("hardlink verify failed ($verifyError), retry with full copy")
                return copyVersion(context, version, allowHardlink = false)
            }
            return CopyOutcome(false, "verify failed: $verifyError")
        }

        val finalDir = versionDir(context, version)
        if (finalDir.exists() && !finalDir.deleteRecursively()) {
            cleanupStaging(stage)
            return CopyOutcome(false, "cannot remove old ${finalDir.absolutePath}")
        }
        if (!stage.renameTo(finalDir)) {
            cleanupStaging(stage)
            finalDir.deleteRecursively()
            return CopyOutcome(false, "staging rename failed")
        }

        // 最后一步才动 active.txt：写同目录临时文件再 rename，保证读者看到旧值或新值
        val activeNew = File(rootDir(context), "$ACTIVE_FILE.new")
        activeNew.writeText("$version\n")
        val active = File(rootDir(context), ACTIVE_FILE)
        if (!activeNew.renameTo(active)) {
            activeNew.delete()
            finalDir.deleteRecursively()
            return CopyOutcome(false, "active.txt switch failed")
        }

        pruneOldVersions(context, version)
        log("bundle activated: $version")
        return CopyOutcome(true, "ok")
    }

    /**
     * 把一个**外部已构建好**的 staging 目录（如 [RemoteBundleDownloader] 下载产物）校验后原子切换为 active。
     *
     * 与 [copyVersion] 尾段逻辑一致：app uid 侧抽样验证 → staging 改名成正式目录 →
     * 写 `active.txt.new` 再 rename → 清理旧版本。失败时清理 staging 并返回原因。
     * 注意：调用前 staging 里必须已写好 `assets/`、`assets.json`、`version.txt`、`READY`。
     */
    fun activateStaging(context: Context, version: String, stage: File): CopyOutcome {
        if (!isValidVersion(version)) return CopyOutcome(false, "invalid version: $version")

        val verifyError = verifyBundle(stage, version)
        if (verifyError != null) {
            cleanupStaging(stage)
            return CopyOutcome(false, "verify failed: $verifyError")
        }

        val finalDir = versionDir(context, version)
        if (finalDir.exists() && !finalDir.deleteRecursively()) {
            cleanupStaging(stage)
            return CopyOutcome(false, "cannot remove old ${finalDir.absolutePath}")
        }
        if (!stage.renameTo(finalDir)) {
            cleanupStaging(stage)
            finalDir.deleteRecursively()
            return CopyOutcome(false, "staging rename failed")
        }

        val activeNew = File(rootDir(context), "$ACTIVE_FILE.new")
        activeNew.writeText("$version\n")
        val active = File(rootDir(context), ACTIVE_FILE)
        if (!activeNew.renameTo(active)) {
            activeNew.delete()
            finalDir.deleteRecursively()
            return CopyOutcome(false, "active.txt switch failed")
        }

        pruneOldVersions(context, version)
        log("bundle activated: $version")
        return CopyOutcome(true, "ok")
    }

    private fun buildCopyScript(
        version: String,
        versionsDir: File,
        stage: File,
        uid: Int,
        allowHardlink: Boolean,
    ): String {
        val spaceFloorKb = SPACE_FLOOR_BYTES / 1024
        return buildString {
            append("set -e; ")
            append("BASE=").append(shQuote(OFFICIAL_BASE)).append("; ")
            append("VER=").append(shQuote(version)).append("; ")
            append("SRC=\"\$BASE/\$VER\"; ")
            append("VDIR=").append(shQuote(versionsDir.absolutePath)).append("; ")
            append("STAGE=").append(shQuote(stage.absolutePath)).append("; ")
            // 失败/中断时清 staging；成功切 CLEAN=0 保留（trap 在 EXIT 执行）
            append("CLEAN=1; ")
            append("trap 'if [ \"\$CLEAN\" = 1 ]; then rm -rf \"\$STAGE\"; fi' EXIT; ")
            append("test -d \"\$SRC/assets\" || { echo 'source assets missing'; exit 11; }; ")
            append("mkdir -p \"\$VDIR\"; ")
            append("AVAIL=\$(df -k \"\$VDIR\" 2>/dev/null | awk 'NR==2 {print \$4}'); ")
            append("case \"\$AVAIL\" in ''|*[!0-9]*) AVAIL=0;; esac; ")
            append("if [ \"\$AVAIL\" -lt $spaceFloorKb ]; then echo \"insufficient space: \${AVAIL}KB\"; exit 12; fi; ")
            append("rm -rf \"\$STAGE\"; mkdir -p \"\$STAGE\"; ")
            if (allowHardlink) {
                append("MODE=hardlink; ")
                append("if ! cp -al \"\$SRC/assets\" \"\$STAGE/assets\" 2>/dev/null; then ")
                append("MODE=copy; rm -rf \"\$STAGE\"; mkdir -p \"\$STAGE\"; ")
                append("if [ \"\$AVAIL\" -lt $COPY_SPACE_KB ]; then echo \"insufficient space for copy: \${AVAIL}KB\"; exit 12; fi; ")
                append("cp -r --no-preserve=context \"\$SRC/assets\" \"\$STAGE/assets\" 2>/dev/null ")
                append("|| { rm -rf \"\$STAGE/assets\"; cp -r \"\$SRC/assets\" \"\$STAGE/assets\"; }; ")
                append("fi; ")
            } else {
                append("MODE=copy; ")
                append("if [ \"\$AVAIL\" -lt $COPY_SPACE_KB ]; then echo \"insufficient space for copy: \${AVAIL}KB\"; exit 12; fi; ")
                append("cp -r --no-preserve=context \"\$SRC/assets\" \"\$STAGE/assets\" 2>/dev/null ")
                append("|| { rm -rf \"\$STAGE/assets\"; cp -r \"\$SRC/assets\" \"\$STAGE/assets\"; }; ")
            }
            append("cp \"\$SRC/assets.json\" \"\$STAGE/assets.json\"; ")
            append("if [ -f \"\$SRC/headers.json\" ]; then cp \"\$SRC/headers.json\" \"\$STAGE/headers.json\"; fi; ")
            append("echo \"\$VER\" > \"\$STAGE/version.txt\"; ")
            append("if [ \"\$MODE\" = copy ]; then ")
            append("chown -R $uid:$uid \"\$STAGE\"; ")
            append("else ")
            // 硬链会共享 inode：只 chown 目录（新 inode），文件用 chmod a+r 放宽读权限，
            // 避免 chown 官方文件把 notion.id 的归属改掉、连带破坏官方 App。
            append("find \"\$STAGE\" -type d -exec chown $uid:$uid {} +; ")
            append("find \"\$STAGE\" -type f -exec chmod a+r {} +; ")
            append("chown $uid:$uid \"\$STAGE/assets.json\" \"\$STAGE/version.txt\"; ")
            append("if [ -f \"\$STAGE/headers.json\" ]; then chown $uid:$uid \"\$STAGE/headers.json\"; fi; ")
            append("fi; ")
            append("touch \"\$STAGE/READY\"; CLEAN=0; echo \"mode=\$MODE ok\"")
        }
    }

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** app uid 侧验证：READY/version.txt/assets.json 结构 + 随机 3 个文件真实可读 1KB。 */
    private fun verifyBundle(dir: File, expectedVersion: String): String? {
        if (!File(dir, "assets").isDirectory) return "assets missing"
        if (!File(dir, READY_FILE).isFile) return "READY missing"
        val versionText = File(dir, VERSION_FILE)
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
        if (versionText != expectedVersion) return "version.txt=$versionText"

        val assetsJson = File(dir, "assets.json")
        if (!assetsJson.isFile) return "assets.json missing"
        val json = try {
            JSONObject(assetsJson.readText())
        } catch (e: Exception) {
            return "assets.json invalid: $e"
        }
        val files = json.optJSONArray("files")
        val samplePaths = ArrayList<String>()
        if (files != null && files.length() > 0) {
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                val path = item.optString("path").trim()
                if (path.isNotEmpty()) samplePaths.add(path)
            }
        }
        // 结构漂移兜底：files 缺失时用 entry 页面验证，避免直接判定整包不可用
        if (samplePaths.isEmpty()) {
            val entry = json.optString("entry").trim()
            if (entry.isEmpty()) return "assets.json files missing"
            samplePaths.add(entry)
        }
        Collections.shuffle(samplePaths)

        val assets = File(dir, "assets")
        val canonicalRoot = try {
            assets.canonicalPath
        } catch (e: Exception) {
            return "assets canonical failed: $e"
        }

        var checked = 0
        for (path in samplePaths) {
            if (checked >= 3) break
            val file = resolveAssetFile(assets, canonicalRoot, path)
                ?: return "unreadable sample: $path"
            val buffer = ByteArray(1024)
            val readable = try {
                FileInputStream(file).use { input -> input.read(buffer) > 0 }
            } catch (e: Exception) {
                log("verify sample open failed: $path $e")
                false
            }
            if (!readable) return "unreadable sample: $path"
            checked += 1
        }
        if (checked == 0) return "no readable sample files"
        return null
    }

    /** assets.json 的 path 可能是 URL path、带 assets/ 前缀或整条 URL，逐个候选尝试。 */
    private fun resolveAssetFile(assets: File, canonicalRoot: String, rawPath: String): File? {
        var normalized = rawPath.trim().substringBefore('?').substringBefore('#')
        val schemeIndex = normalized.indexOf("://")
        if (schemeIndex >= 0) {
            val slash = normalized.indexOf('/', schemeIndex + 3)
            normalized = if (slash >= 0) normalized.substring(slash) else "/"
        }
        val trimmed = normalized.trimStart('/')
        val candidates = LinkedHashSet<String>()
        candidates.add(trimmed)
        if (trimmed.startsWith("assets/")) candidates.add(trimmed.removePrefix("assets/"))
        val assetsIndex = trimmed.indexOf("/assets/")
        if (assetsIndex >= 0) candidates.add(trimmed.substring(assetsIndex + "/assets/".length))

        for (rel in candidates) {
            if (rel.isEmpty() || rel.contains("..")) continue
            val file = File(assets, rel)
            if (!file.isFile) continue
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
            if (!canonical.startsWith(canonicalRoot + File.separator)) continue
            return file
        }
        return null
    }

    private fun cleanupStaging(stage: File) {
        if (!stage.exists()) return
        val deleted = runCatching { stage.deleteRecursively() }.getOrDefault(false)
        if (!deleted) {
            // su 中途失败时目录可能是 root 属主，app 删不掉，交给 root 收尾
            runSu("rm -rf ${shQuote(stage.absolutePath)}", 20)
        }
    }

    /** 保留当前版本 + 最新一个可回滚版本，清理更老的版本与残留 staging。 */
    private fun pruneOldVersions(context: Context, keepVersion: String) {
        val versionsDir = versionsDir(context)
        val dirs = versionsDir.listFiles() ?: return
        val candidates = dirs
            .filter { it.isDirectory && isValidVersion(it.name) && it.name != keepVersion }
            .sortedWith(VERSION_DIR_COMPARATOR)
        val rollback = candidates.lastOrNull()
        for (dir in candidates) {
            if (dir !== rollback) {
                runCatching { dir.deleteRecursively() }
                    .onFailure { log("prune ${dir.name} failed: $it") }
            }
        }
        for (file in dirs) {
            // 兼容两种 staging 命名：旧 su 复制 `.staging-<ver>`、远程下载 `<ver>.staging`
            if (file.name.startsWith(".staging-") || file.name.endsWith(".staging")) {
                runCatching { file.deleteRecursively() }
            }
        }
        File(rootDir(context), "$ACTIVE_FILE.new").delete()
    }

    /**
     * 执行 su 脚本，output 异步收集，主线程等待 timeout 后 destroy，避免 8s/180s 卡死。
     * 不用 Process.waitFor(timeout, unit)（API 26+），手动线程 join 兼容低版本。
     */
    private fun runSu(script: String, timeoutSeconds: Long): SuResult {
        val process = try {
            ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return SuResult(-1, "su start failed: $e", timedOut = false)
        }

        val output = StringBuilder()
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().use { input ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(output) { output.append(buffer, 0, count) }
                    }
                }
            } catch (_: Exception) {
                // 进程被 destroy 时读线程正常退出即可
            }
        }, "local-bundle-su-out")
        reader.isDaemon = true
        reader.start()

        val exitCode = intArrayOf(-1)
        val waiter = Thread({
            try {
                exitCode[0] = process.waitFor()
            } catch (_: InterruptedException) {
                // 交给外层 timeout 分支处理
            }
        }, "local-bundle-su-wait")
        waiter.isDaemon = true
        waiter.start()

        try {
            waiter.join(timeoutSeconds * 1000)
        } catch (e: InterruptedException) {
            process.destroy()
        }
        if (waiter.isAlive) {
            process.destroy()
            try {
                waiter.join(1000)
            } catch (_: InterruptedException) {
            }
            reader.join(500)
            return SuResult(-1, synchronized(output) { output.toString() }, timedOut = true)
        }
        try {
            reader.join(1000)
        } catch (_: InterruptedException) {
        }
        return SuResult(exitCode[0], synchronized(output) { output.toString() }, timedOut = false)
    }
}

/** 当前生效的一代本地包。legacy=true 表示旧布局（根目录直接 assets/）。 */
internal class ActiveBundle(
    val root: File,
    val version: String,
    val legacy: Boolean,
)