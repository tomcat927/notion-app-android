# 官方 Notion Android 逆向笔记（用于复刻编辑器）

> 目的：为「复刻官方 App 编辑器体验」提供事实依据，避免重复研究。
> 所有结论均为 2026-11-29 实机取证；未复核前不要改写。

## 设备
- 动态分析机：**红米 Note 9 4G / Redmi 9T（lime，M2010J19SG，2f510aef0b20，Android 12，API 32，root/Magisk）**，官方 `notion.id` 已登录，我们的 `com.notion.app` 也已登录。
- 主验收机（部分时间离线）：**OnePlus Ace 3 Pro（OP5D06L1，PJX110，2ef961c6，Android 16，root）**。

## 官方 App 架构（静态 + 动态确认）
- 包 `notion.id` 0.6.4324；Compose UI；主 Activity `notion.local.id.MainActivity`。
- **页面内容由 WebView 渲染**：动态 `Java.choose('android.webkit.WebView')` = 1 个实例。
- **动作栏是原生 Compose**：`notion.local.id.mobileactionbar.v1.*`，网页通过 bridge 下发 schema：
  - `MobileActionBarProps(schema=MobileActionBarSchema(nativeMenus=MobileActionBarNativeMenus(insertBlock/turnInto/textColor/textSelectionColor)))`
  - 按钮动作：`webAction_genericAction`（menuType + actionId）或 `nativeAction_setMenuType`。
- 动作栏完整定义（动态 dump）：
  - 25 个按钮：`mab.button.ai/insert/turnInto/bold/italic/underline/strikethrough/code/link/indent/unindent/moveUp/moveDown/comment/delete/equation/filePicker/mention/more/undo/back/speech/dismissKeyboard/textFormatting.textSelectionColor.native`
  - `turnInto` 23 项 actionId：`turn into text-Text`、`header-Heading 1`、`sub_header-Heading 2`、`sub_sub_header-Heading 3`、`header_4-Heading 4`、`page-Page`、`bulleted_list`、`numbered_list`、`to_do`、`toggle`、`code`、`quote`、`callout`、`equation`、`transclusion_container`、`toggle_format_header_block`(折叠标题1)、…`header_4_block`、`column2_block`…`column5_block`
  - 颜色 `textColor`/`textSelectionColor` 各 20 项：`action color default/gray/brown/orange/yellow/teal/blue/purple/pink/red` + `*_background`
  - `insertBlock` 71+ 项：`insert image-Image`、`video`、`file`、`divider`、`page`、`table`…（含 100+ 集成 actionId）
- 图标即 `app.notion.com/images/mab/**`（与本仓 `res/drawable/ic_nb_*` 同源）。

## 原生核心（静态）
- `split_config.arm64_v8a.apk` 内 Rust `.so`：`libnotion-crdt-core`（rustc/cargo 符号）、`formulas-core`、`collections-core`、`rollups-core`、`json-patch-core`、`sqlite3x`、`zstd-kmp` 等。
- CRDT JNI：`notion.local.id.crdt.Native.boltffi_*`（`apply_text_operations`、`insert/delete`、`apply_annotation`、`get_operations_for_create_block/update_block`、`replace_title`、`block_model_and_upsert_operations` 等）。

## 本地 Web 前端包（官方"秒开"根因）
- `/data/data/notion.id/app_assetManager/<ver>/`：
  - `assets/`（约 268MB，路径镜像 URL：`/_assets/mobile/...`、`/icons`、`/katex`）
  - `assets.json`（`entry`、`localeHtml`、`files[{path,hash,size}]`）
  - `headers.json`（4951 条 `path -> content-type/etag/last-modified`）
  - `metadata.sqlite`（`asset(path,headers)`、`bundle(manifest)`）
- 我们的方案（PR #3，`OfficialAssetBundle.kt`）：
  - 从官方 app_assetManager（root/su）复制 `assets + assets.json + headers.json + version` 到我们 `filesDir/notion_official_assets`；
  - `WebViewClient.shouldInterceptRequest`：仅对 `app.notion.com|www.notion.so` 的 `/_assets/**`、`/icons/**`、`/katex/**` 静态资源本地返回；
  - **HTML 与 API 一律走网络**（保留服务端 preload/CSRF/CSP/SRI 与 bridge 版本协商）；缺失/版本不匹配返回 `null` 自动回退网络（软失败）。
  - 目的：消掉冷加载的整包 chunk 下载（集体 stall 主因），同时不改变登录态与编辑器行为。

## 动态工具链（可用）
- frida-server 17.23.3（红米 `/data/local/tmp/frida-server`）；
- Frida 17 不再内置 Java bridge：用 npm `frida-java-bridge` + `frida-compile` 编译 agent（`frida-agent/agent.ts`）；
- Python: `frida==17.23.3`；脚本 `frida_run.py <pid> <agent.js> <out.json>`。
- 注意：frida 16 的 Java bridge 在该 ROM 上报 `Unable to load SELinux policy / ClassLinker field offsets`，不可用。
- Ghidra 12.2（`E:\Runtime_Environment\ghidra`）需 JDK25（`E:\Runtime_Environment\jdk25`）；`analyzeHeadless` 已验证可启动。

## 本地产物（临时目录，勿依赖长期保留）
- `C:\Users\admin\AppData\Local\Temp\opencode\official2\`（官方 base/arm64 APK、notion.db、native.db、static_extract.json）
- `am_meta\assets.json / headers.json / metadata.sqlite`
- `mab_full.txt`、`mab_menus.txt`、`dump2_out.json`、`agent4_out.json`

## 已验证/待验证
- ✅ 官方动作栏 schema、按钮/菜单/actionId、CRDT JNI、缓存库结构、frida 动态可用。
- ✅ 本地静态回源端到端验证（2026-11-29）：
  - 官方更新机制：`POST https://www.notion.so/api/v3/getAssetsJsonV3`（`{hash, latestMigrationVersion:134}`，匿名 200；`{}`=无更新，否则完整 manifest）；资源文件公开可下 `GET https://www.notion.so<path>`；`version.json`=下次启动版本、`serving-version.json`=当前服务版本。
  - 官方 `AssetManagerPeriodicSyncWorker` 只是把一次性 worker 重新入队（15min 延迟）；手动 `cmd jobscheduler run -f notion.id <job>` 可触发，但实测只下到 **906/6334** 文件（不完整）。
  - 完整包：用上述 API 拉 manifest（23.13.20261128.1659 / 6334 files），PC 并发下载（`localeSetup-*`/`index-*.html` 个性化文件 md5/size 不符 → 放宽校验接受 200）；`adb push` 348MB 约 6s。
  - 红米实测：`localbundle stats: ver=23.13.20261128.1659 hits=397 misses=2 rate=99.5%`；探针 `kbPeak=4044KB`（此前 9–11MB）、`loadFirstMs=12472`、`rcPeak=925`；页面渲染与行内编辑正常。
  - 结论：本地静态回源把冷加载流量降约 60%，命中率 99.5%；剩余瓶颈是 HTML/API 的链路 TTFB。
- ✅ 版本升级策略（2026-11-29）：已接 `getAssetsJsonV3` 在 App 内自动下载（免 root，`RemoteBundleDownloader`），
  官方目录 `su` 复制保留为 fallback。流程/种子维护见 `docs/official-notion-re/remote-bundle-downloader.md`。
- ✅ 免 root 自下载端到端（2026-11-29，红米，WiFi）：
  - 干净状态（删除本地包/清退避）→ 打开笔记触发 → `remote update done ok=6296 reuse=0 relaxed=979 failed=0 elapsed=655s`；
  - `bundle activated: 23.13.20261128.1659`，`active.txt` 落盘，目录 236MB（跳过非当前语言包）；
  - 重开页面：`localbundle stats: hits=900 misses=3 rate=99.7%`，`kbPeak=4017KB`；页面/编辑正常。
  - 注意：首次下载约 11 分钟（236MB/6296 文件），后续同 hash 复用 + 只下变化文件。
