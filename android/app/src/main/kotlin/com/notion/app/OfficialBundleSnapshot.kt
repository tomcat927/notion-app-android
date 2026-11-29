package com.notion.app

import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 一代本地资源包的不可变快照。
 *
 * 快照只在后台线程构建，构建完成后整体挂到 [OfficialAssetBundle] 的 `@Volatile` 字段上，
 * `shouldInterceptRequest` 只读它，绝不做文件扫描/JSON 解析/su 调用。切换快照时整对象替换，
 * 因此同一个页面不会混用两代 headers/文件。
 *
 * @param root 版本目录（新版为 `versions/<ver>`，旧布局为 `notion_official_assets` 本身）
 * @param version 官方版本号（旧布局取 version.txt，缺失记为 legacy）
 * @param contentTypes 归一化路径 -> content-type
 * @param etags 归一化路径 -> etag
 * @param lastModified 归一化路径 -> last-modified
 * @param assetsCanonicalPath assets 目录的 canonicalPath，用于前缀防穿越
 */
internal class BundleSnapshot private constructor(
    val root: File,
    val version: String,
    val contentTypes: Map<String, String>,
    val etags: Map<String, String>,
    val lastModified: Map<String, String>,
    private val assetsCanonicalPath: String,
) {

    private val assetsDir: File = File(root, "assets")

    /**
     * 把 URL path 映射到本地文件；任何越界、目录、不存在都返回 null。
     * canonicalPath 前缀校验是路径遍历的最后一道闸（`..` 预检之外再兜一层）。
     */
    fun fileFor(path: String): File? {
        val rel = path.trimStart('/')
        if (rel.isEmpty() || rel.contains("..") || rel.contains('\u0000')) return null
        return try {
            val file = File(assetsDir, rel)
            if (!file.isFile) return null
            val canonical = file.canonicalPath
            val prefix = assetsCanonicalPath + File.separator
            if (!canonical.startsWith(prefix)) return null
            file
        } catch (_: Exception) {
            null
        }
    }

    fun contentTypeForPath(path: String): String? {
        val key = normalizePath(path) ?: return null
        return contentTypes[key]
    }

    fun etagForPath(path: String): String? {
        val key = normalizePath(path) ?: return null
        return etags[key]
    }

    fun lastModifiedForPath(path: String): String? {
        val key = normalizePath(path) ?: return null
        return lastModified[key]
    }

    companion object {

        /**
         * 解析版本目录（assets + headers.json）构建快照。
         * headers.json 解析失败不算致命：MIME 有扩展名兜底，缓存头退化为 no-cache。
         */
        fun load(root: File, version: String): BundleSnapshot? {
            val assets = File(root, "assets")
            if (!assets.isDirectory) return null
            val canonical = try {
                assets.canonicalPath
            } catch (e: IOException) {
                BrowserWebViewHolder.writeBrowserLog("localbundle: assets canonical failed: $e")
                return null
            }

            val types = HashMap<String, String>()
            val etags = HashMap<String, String>()
            val modified = HashMap<String, String>()
            val headersFile = File(root, "headers.json")
            if (headersFile.isFile) {
                try {
                    val json = JSONObject(headersFile.readText())
                    val names = json.keys()
                    while (names.hasNext()) {
                        val rawKey = names.next()
                        val path = normalizePath(rawKey) ?: continue
                        when (val value = json.opt(rawKey)) {
                            is JSONObject -> {
                                val fields = value.keys()
                                var contentType = ""
                                var etag = ""
                                var lastModified = ""
                                while (fields.hasNext()) {
                                    val field = fields.next()
                                    val fieldValue = value.optString(field)
                                    if (fieldValue.isBlank()) continue
                                    when (field.lowercase()) {
                                        "content-type" -> contentType = fieldValue
                                        "etag" -> etag = fieldValue
                                        "last-modified" -> lastModified = fieldValue
                                    }
                                }
                                if (contentType.isNotBlank()) types[path] = contentType
                                if (etag.isNotBlank()) etags[path] = etag
                                if (lastModified.isNotBlank()) modified[path] = lastModified
                            }
                            // 少数版本 headers.json 直接给 content-type 字符串
                            is String -> {
                                if (value.isNotBlank()) types[path] = value
                            }
                        }
                    }
                } catch (e: Exception) {
                    BrowserWebViewHolder.writeBrowserLog("localbundle: headers.json parse failed: $e")
                }
            }
            return BundleSnapshot(root, version, types, etags, modified, canonical)
        }

        /** 版本目录里的 key 与实际 URL path 对齐：去 query/fragment、补前导斜杠、折叠重复斜杠。 */
        fun normalizePath(raw: String): String? {
            var path = raw.trim()
            if (path.isEmpty()) return null
            path = path.substringBefore('?').substringBefore('#')
            // 兼容 headers.json 存整条 URL 的情况
            val schemeIndex = path.indexOf("://")
            if (schemeIndex >= 0) {
                val slash = path.indexOf('/', schemeIndex + 3)
                path = if (slash >= 0) path.substring(slash) else "/"
            }
            if (!path.startsWith("/")) path = "/$path"
            while (path.contains("//")) path = path.replace("//", "/")
            return path
        }
    }
}