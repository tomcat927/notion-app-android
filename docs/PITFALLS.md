# 踩坑与规避手册（本仓库 / 本机 / 本设备）

> 面向换会话、换 agent：先读这里，再动手。每条都来自本会话实测，含"现象→根因→规避"。

## 1. 构建 / CI
- **只查询一次 run 状态就以为会收到通知**：不会。**每次触发构建后必须起 `gh run watch <id>` 后台任务**，否则构建失败无人感知。
- **`concurrency: cancel-in-progress`**：在构建进行中推新提交（哪怕只改 docs）会**取消当前构建**。要保留产物就先别推，或等它结束。
- **构建机网络抖动**：`Execution failed for task ':gradle:compileGroovy' / Gradle threw an error while downloading artifacts` 是网络问题，重跑即可，不是代码错。
- **`gh api .../artifacts` 偶发 `EOF`**：循环重试 3–5 次。
- **Kotlin 编译错误要读 `e: file`**：本次 `OfficialAssetBundle` 调 `writeBrowserLog` 未解析（作用域在 holder 内），改为 `BrowserWebViewHolder.writeBrowserLog`。
- **docs-only 免构建**：`paths-ignore` 在 PR 上**不一定生效**（PR 事件可能用 base 分支的 workflow）；实测把 workflow 改动合并到 main 后才生效。合并前推 docs 仍会构建，可手动取消。
- **PR 产物下载**：`gh run download <runId> -n <artifactName> -D <dir>` + `adb install -r`。

## 2. PowerShell / 本机命令
- **函数名 `R` 是 `Invoke-History` 别名**：命令会静默不执行。用 `Rem`。
- **`$PID`/`$PROFILE` 等自动变量只读**：`$pid = ...` 报 "只读变量"；用 `$npid`。
- **PowerShell 不支持 heredoc（`<<'PY'`）**：要跑 Python 先 `write` 成 `.py` 再执行。
- **`Set-Content -Encoding` 在本机会报参数错**：用 `Set-Content -Path` 或交给 Python 写。
- **`adb shell su -c 'cmd1; cmd2'` 只会执行 cmd1**（引号被拆）：正确做法：
  1) 本地写 `.sh` → `adb push` 到 `/data/local/tmp`；
  2) `& adb -s <dev> shell 'su' '-c' "'sh /data/local/tmp/x.sh'"`；
  或 `cmd /c "adb ... shell su -c ""cmd1; cmd2"" "`。
- **`adb pull` 目录要 755**：用 `chmod 755 <dir>; chmod 644 <dir>/*`，否则 Permission denied。

## 3. 设备自动化（一加/红米）
- **`am start .../.BrowserActivity` 需 root**（Activity 不导出）：`su -c "am start ..."`。
- **截图坐标 ≠ adb 点击坐标**：截图是缩略图（约 490×1080），物理 1264×2780；用 `mobile_list_elements_on_screen` 的 `at=` 边界，或换算。
- **首次 tap 常被吃掉**：连点两次 / 先确认 `topResumedActivity`。
- **`back` 键异常**：用 `keyevent 111`（ESC）。
- **scrcpy 虚拟显示**会造成坐标漂移；稳定用 accessibility 坐标。
- **别在常用机（一加）上跑 frida-server**：frida 16 与 Android 16 的 SELinux policy 不兼容，曾导致 SystemUI 软重启（`uptime` 仍是 9 天，不是真重启）。动态分析放**红米 Note 9 4G / Redmi 9T（lime，M2010J19SG，2f510aef0b20，Android 12）**。
- **frida-server 启动方式**：`/data/local/tmp/frida-server -D` 在 `adb shell` 里会挂住（未脱离 stdio）。要用
  `nohup /data/local/tmp/frida-server >/dev/null 2>&1 &`，脚本立即 exit。
- **frida CLI（frida-ps / frida-ls-devices）需要控制台**：无 console 的 PowerShell 里会 `NoConsoleScreenBufferError`/挂死；**只用 Python API**。

## 4. 编辑工具栏 / 转换（本 App）
- **Notion 的“转换/颜色/更多”动作栏只在“真实触摸进入的编辑态”存在**；把键盘收起就销毁，`JS focus`/程序化 `showSoftInput` 都重建不出来。
- **测试块类型**：`equation`（公式块）没有动作栏 → 会出现 `bar=false / open-fail` 的**假阴性**。**每次用 API 新建一个 `paragraph` 测试**（不要复用旧块）。
- **回放点击必须用实时坐标**：`scrollIntoView({block:'center'})` 后取 `getBoundingClientRect`，按 `webView.width / innerWidth` 换算；用历史屏幕坐标会打到相邻块（本次把空块变成 H1）。
- **禁止斜杠回退**：Notion 移动网页**没有 `/` 斜杠菜单**，`execCommand('insertText','/')` 只会把 `/` 写进正文。
- **功能互斥**：转换面板开着时点 `图片/颜色/Aa/更多` 必须先关面板并恢复编辑态再执行；否则颜色/更多返回 `NO_BAR`（看起来“没反应”）。
- **测试文档** `42604cb835038118a6d3ebd1de2b6934` 首块是 equation，不能拿它测转换。

## 5. 性能 / 预热
- **预热后不能 `force-stop`**：WebView 磁盘缓存索引没落盘，等于白预热。
- **批量测不同笔记不能只清一次缓存**：后面的页会沾前面加载的公共 chunk；要**每页单独清缓存**。
- **`resourceCount` 会被 SPA 页内路由重置**：`t15/t30` 变小不是变快；只看 `t5s`/`rcPeak`。
- **n=1 方差极大（4–5×）**：禁止用单次 A/B 下结论。
- **不要动**：`cacheMode`（保持 `LOAD_DEFAULT`，`LOAD_CACHE_ELSE_NETWORK` 会吃旧 SPA 壳）；不要用 `pushState` 做笔记间跳转（返回栈 bug）；不要做 fetch 层缓存。
- **`aif.notion`** 同时覆盖 `.so/.com`；实测 `aif.notion.com/aif-production.html` 30207ms → 拦截后 0ms。

## 6. 逆向官方 App
- 官方 `notion.id` = **WebView 内容 + 原生 Compose 动作栏**；动作栏 schema 由网页下发（`MobileActionBarProps/Menus`），`turnInto` 23 项、颜色 20 项、`insertBlock` 70+ 项（actionId 形如 `turn into text-Text`）。
- **Rust 核心**：`libnotion-crdt-core` 等（`notion.local.id.crdt.Native.boltffi_*`）。
- **本地 Web 前端包**：`/data/data/notion.id/app_assetManager/<ver>/assets`（约 268MB），带 `assets.json`/`headers.json`/`metadata.sqlite`。
- **本地回源只拦静态资源**（`/_assets/**`、`/icons/**`、`/katex/**`），**HTML/API 必须走网络**（否则丢 preload/CSRF/CSP/SRI/bridge 版本协商）；缺失自动回退（软失败）。
- **官方升级**：hash 全变，需按 `version.txt` 重新复制；不要在仓库分发官方资源（仅个人设备本地复制）。

## 8. 官方资源包 / 本地回源（2026-11-29 新增）
- **不要以为“官方 App 会自己更新资源包”**：`AssetManagerPeriodicSyncWorker` 平时不跑；手动 `cmd jobscheduler run -f notion.id <job>` 可触发，但实测只下 **906/6334** 文件（不完整），且 `version.json` 不会立刻切 active。
- **完整包用公开接口拿**：`POST https://www.notion.so/api/v3/getAssetsJsonV3`，体 `{"hash":"<当前hash>","latestMigrationVersion":134}`（匿名可 200）；`{}`=无更新；返回 manifest 后逐文件 `GET https://www.notion.so<path>`，资源公开可下。
- **个性化文件不能按 manifest 的 md5/size 校验**：`localeSetup-*`、`index-*.html` 等按语言/会话生成，服务端返回体与 manifest 的 md5/size 不一致（实测 1017 个）；对这些放宽为“200 且非空”即可，仍能正常工作。
- **Service Worker 不是低命中原因**：清掉 SW 缓存后仍 hits=2/misses=375；真正原因是**包只有 906 文件**；补全 6334 文件后 `hits=397 misses=2 rate=99.5%`。
- **日志节流会骗人**：旧代码 `local asset served` 每 200 次才打一条，冷加载通常 <200 → 看起来“只命中 1 个”；要看新代码的 `localbundle stats: hits=.. misses=.. rate=..`。
- **部署**：`adb push` 348MB 实测 ~6s；版本目录 `versions/<ver>/{assets,assets.json,version.txt,READY}` + `active.txt`，`chown -R <app uid>`；HTML/API 仍走网络，本地只服务 `/_assets|/icons|/katex`。
- **效果**：完整包下 `kbPeak 9–11MB → 4.0MB`、命中率 99.5%；剩余瓶颈是线上 HTML/API 的 TTFB。
- **App 内下载别设 `Accept-Encoding: identity`**：会导致 `localeSetup-*` 大文件 **HTTP 502**、且 `relaxed` 异常高；用默认 gzip（HttpURLConnection 透明解压）。
- **别下所有语言包**：只下当前所需 locale（zh-CN/zh-TW/en）；其它语言包在切换语言时才需要，可跳过约 170MB 并规避 502。
- **文件域名要可回退**：`www.notion.so` 失败自动尝试 `app.notion.com`。
- **免 root 首下实测**：6296 文件/236MB，655s；`remote update done ok=6296 failed=0`，重开页面 `hits=900/misses=3=99.7%`。

## 7. 协作与流程
- **先读仓库已有文档**（`docs/perf-analysis/`、`docs/conversation-export-20260926.md`）再研究，避免重复造轮子。
- **必须起构建 watcher**；长耗时命令不要用 shell 死等，转后台并记录 PID。
- **高耗时/高风险操作先让对抗审查 agent 批判**（本次审查直接否决了"拦截 HTML"，改为静态 only）。
- **结论要有端到端证据**：日志关键字 + API 复核（如块类型）+ 视觉截图，三者缺一不可。
- **卸载重装是不可逆高风险操作**：本 App 的登录 token 虽是明文存 `FlutterSharedPreferences.xml`（`flutter.notion_token`），但 `FlutterSecureStorage.xml`/`FlutterSecureKeyStorage.xml` 与 Android Keystore 绑定；`pm uninstall` 会销毁 Keystore 条目，重装后 uid 变化（本例 10400→10404），旧 `FlutterSecureStorage.xml` 解密失败 → Dart `main()` 在 `runApp()` 前抛异常 → **全白屏且 Flutter UI 树无子节点**（`uiautomator dump` 只有空 FrameLayout）。卸载前必须先 `tar` 备份 `/data/data/<pkg>` 并取得用户明确授权。
- **白屏修复（保留数据）**：把 `shared_prefs/FlutterSecureStorage.xml`、`FlutterSecureKeyStorage.xml` 改名（不要删）为 `*.stale`，重启后 App 恢复正常、登录态由明文 token 恢复；WebView Cookie（`app_webview/Default/Cookies`）实测仍有效，页面内容与图片可正常渲染。
- **锁屏时 `adb install`/`am start` 会卡住或产生异常包状态**：安装/启动前先确认 `topResumedActivity` 不是 Keyguard，且设备已解锁。
