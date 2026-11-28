# 回归验证手册（编辑工具栏 / 性能基线）

> 面向换会话/换 agent：按本文即可复现验证，避免重复踩坑。
> 所有结论来自 2026-11-29 在一加上的实测；未复测前不要改写历史结论。

## 0. 设备与前置

- 设备：**OnePlus Ace 3 Pro（OP5D06L1，PJX110，2ef961c6，Android 16，root 可用）**。
  （另有一台 Redmi Note 12 Turbo（marble，23049RAD8C，bd6e7d6b，Android 13 LineageOS），本手册未覆盖。）
- 分支：`feat/native-editor-toolbar` → PR #2。构建走 GitHub Actions，**不在本地编译**。
- 安装后先看版本：`adb -s 2ef961c6 shell dumpsys package com.notion.app | Select-String versionCode`
- 测试文档 pageId：`42604cb835038118a6d3ebd1de2b6934`
  ⚠️ 该页首块是 **equation（公式块）**，**不能用于验证「转换」**（见 §3）。

## 1. 构建 / 安装

```powershell
cd "C:\Users\admin\.zcode\workspace\default\notion-app-android"
$env:GH_TOKEN=(gh auth token 2>$null)
gh run list --repo tomcat927/notion-app-android --branch feat/native-editor-toolbar --limit 1
# 下载 artifact（gh artifact API 偶发 EOF，必须重试）
$dir="C:\Users\admin\AppData\Local\Temp\opencode\<run>-apk"
$art=gh api repos/tomcat927/notion-app-android/actions/runs/<runId>/artifacts --jq '.artifacts[0].name'
gh run download <runId> --repo tomcat927/notion-app-android -n "$art" -D $dir
$apk=(Get-ChildItem $dir -Recurse -Filter *.apk|Select-Object -First 1)
adb -s 2ef961c6 install -r $apk.FullName
```

- PR 触发 `.github/workflows/pr-build.yml`（只出 APK）；合并 main 由 `release.yml` 出正式 Release。
- 装包后保留 Cookie/缓存（`install -r` 不会清）。

## 2. 编辑工具栏功能回归清单

前置：打开任意笔记 → 点进一个**普通段落** → 键盘弹出，原生栏应出现在键盘正上方。

| 功能 | 操作 | 预期 | 日志/证据 |
|---|---|---|---|
| 隐藏网页动作栏 | 打开笔记 | 页面里不再出现红框动作栏 | — |
| 贴键盘 | 聚焦正文 | 原生栏在键盘上方；收起键盘消失 | — |
| 撤回 | 输入文本后点↶ | 文本回退 | 等价 `Ctrl+Z`（`input keycombination 113 54` 可单独验证） |
| 前进 | 点↷ | 文本恢复 | 等价 `Ctrl+Y`（`keycombination 113 53`） |
| 图片 | 点「图片」→系统相册选图 | 图片块插入并上传 | `[image] encoded ...` → `paste -> "PASTE:prevented imgs=N"` → `result -> "ok:imgs=N->N+1"`；刷新后仍在 |
| Aa 字体 | 点 Aa → B/I/U/S/链接/代码 | 加粗/斜体/下划线/删除线/行内代码生效 | `keyevent: code=30(B)/37(I)/49(U)/47 shift=true(S)/33(E)/39(K)` |
| 颜色 | 点「颜色」 | 打开颜色菜单 | `[color] -> "OK:11:颜色"` |
| 更多 | 点「更多」 | 块操作菜单（评论/颜色/转换成/插入/删除/复制/移动） | `[more] -> "OK:13:更多"` |
| 收起 | 点「收起」 | 键盘收起、面板隐藏、第二排折叠 | — |
| 横滑 | 第一排左滑 | 露出更多按钮 | — |

**功能互斥（2026-11-29 起）**：同一时刻只允许一个"模式"生效。
- 转换面板打开时，点 `图片/颜色/Aa/撤回/前进/更多` 会**先退出转换并恢复编辑态**（`replayBlockTap` 让网页动作栏回来）再执行；
  - `颜色/更多` 需要动作栏，延时 ~1.75s；`图片/撤回/前进/Aa` ~0.8s。
- 打开「转换」会自动收起「Aa」第二排；点其它功能也会收起 Aa。
- 若在面板打开时点 `颜色/更多` 却发现"没反应"，根因是键盘收起后网页动作栏不存在（`NO_BAR`）——本修复已覆盖。

## 3. 「转换」九宫格回归（最容易踩坑）

### 3.1 必须用普通 paragraph 块
- **公式块（equation）编辑器是独立的公式弹窗，没有键盘动作栏**，用它测会得到 `bar=false → open-fail` 的**假阴性**（本会话踩过）。
- 测试前用 Notion API 确认块类型：

```python
# notion-mcp-setup 的 token；或本仓库 MCP 工具 API-get-block-children
GET /v1/blocks/{page_id}/children?page_size=100
# 只看 type=paragraph / type=equation
```

- 需要干净测试段时，用 API 追加一个 paragraph：
  `API-patch-block-children(block_id=page, children=[paragraph rich_text "NLITE-PARA-N"])`
  测完用 `API-delete-a-block` 删掉，别留垃圾。

### 3.2 正确操作与预期
0. **每次测试用 Notion API 新建一个 paragraph**（不要复用旧块/公式块），并在 App 里用
   `am start ... --es blockId <block_id>` 直接定位到它（长文档不必手滑）。
1. 点普通段落 → 键盘/原生栏出现；
2. 点「转换」→ 键盘收起、九宫格占据键盘位置、`转换` 变灰；
3. 点「标题 1」等类型 →
   - 日志：`[turninto] tapPoint -> "PT:<cssX>x<cssY>x<innerWidth>"` → `tapAt ... scale=...`
     → `barState="true"` → `[turninto:h1] result -> "clicked:标题 1"`
   - 界面：该块**真的**变成对应块类型，键盘自动回来。
4. **公式块(equation) 等无动作栏的块**：日志 `barState="false"` → `result -> "open-fail:NO_BAR"`，
   只弹 Toast「该块类型没有转换菜单」，**不修改正文**（已用 API 复核块类型不变）。

### 3.3 原理与实现要点（最终版）
- Notion 移动网页的动作栏**只存在于"真实触摸进入的编辑态"**；隐藏键盘即销毁，
  JS `focus()`/程序化 `showSoftInput` 都重建不出来。
- 最终实现：
  1. `dispatchTouchEvent` 记录用户在 WebView 内的触摸（备用）；
  2. 选类型时先关面板，调 JS `__nliteBlockTapPoint()`：对记住的编辑块 `scrollIntoView({block:'center'})`
     后返回其 **实时 rect 中心**（CSS px + `innerWidth`）；
  3. Kotlin 用 **`webView.width / innerWidth`** 换算成物理坐标，`dispatchTouchEvent` 注入一次
     ACTION_DOWN/UP，重新进入编辑态（动作栏出现）；
  4. `runTurnInto` 打开网页「转换」菜单并按别名文字点选目标类型。
- ⚠️ **踩过的坑：不要用"历史屏幕坐标"回放**。收起面板/键盘会改变滚动位置，历史坐标会打到相邻块
  （实测把下面空块变成了 H1，目标块没动）。必须 `scrollIntoView` 后取实时 rect。
- **禁止**用 `execCommand('insertText','/')` 做斜杠菜单：**Notion 移动网页没有斜杠菜单**
  （普通段落/空段落都实测过，只会把 `/` 或 `、` 写进正文）。

## 4. 设备自动化坑（一加特有）

1. `am start -n com.notion.app/.BrowserActivity` **必须 root**（Activity 不导出）：`adb shell 'su -c "am start ..."'`。
2. 截图是缩放图（约 490×1080），真实屏幕 1264×2780；点击坐标请用 `mobile_list_elements_on_screen` 的 `at=x,y` 边界，或换算 `x*2.58 / y*2.57`。
3. 这台机 `input tap` **首次常被吃掉**：连点两次或先确认 `topResumedActivity`。
4. `back` 键行为异常：关网页菜单用 `keyevent 111`（ESC）。
5. **PowerShell 坑**：不要定义名为 `R` 的函数（是 `Invoke-History` 别名，命令静默不执行）；用 `Rem`。写文件别用 `Set-Content -Encoding`（本机报参数错），用 `Set-Content -Path`。
6. `gh api .../artifacts` 偶发 `EOF`：循环重试 3–5 次。
7. 原生日志 `notion_app_native_crash.log` 由 BrowserWebView 写入，**>256KB 保留后半段**：靠"release"等日志行会被轮转裁掉，用缓存曲线/`page perf` 代替。
8. 读日志（root）：`adb -s 2ef961c6 exec-out su -c "tail -n 200 <log>"`。

## 5. 性能基线复测（P0）

### 5.1 协议
1. `force-stop` → 清 HTTP 缓存（**保留 Cookie**）：
   `rm -rf /data/data/com.notion.app/cache/WebView/Default/HTTP*`
2. 冷启 `MainActivity`（Dart home 会调 `prewarmWebView()` 预热 `app.notion.com`）。
3. 每 12s 采样缓存 `MB / 文件数 / grep app.notion.com 命中数`，直到预热缓存走平。

### 5.2 指标口径（别被 SPA 误导）
- Notion 页内路由会**重置 performance 资源缓冲**：`resourceCount` 在 `t15/t30` 会变小。**只看 `t5s` 峰值 / `rcPeak`**。
- 探针字段（已增强）：`url/pageId/elMs/rcPeak/kbPeak/loadFirstMs`；采样 5/15/30/60/90/120s。
- 读探针：日志中 `page perf: {json}`。

### 5.3 本机基线（2026-11-29，OnePlus，TUN 代理，n=1，仅定性）
| 场景 | 峰值请求 | 传输 | stall 簇 |
|---|---|---|---|
| 真冷（无预热） | 698–936 | 9.6–11.4MB | 4/4 页 YES |
| 预热后首轮 | 54–893（不稳定） | 0.6–11MB | 2/4 页 YES |
| 同页再访（热） | 17–108（最好） | 0.1–0.8MB | 无 |
- 预热缓存：约 50s 灌到 **20.3MB / ~1875 文件** 后走平。
- 结论：预热能"削峰"但不稳定；硬上限是链路。**同条件方差 4–5×，禁止单次 A/B 下定量结论**。

### 5.3b 正确协议 A/B（2026-11-29 定稿，4 篇，每页独立清缓存）
方法：每页单独 `force-stop → 清缓存 → 只开该页`（真冷）；预热组 `force-stop → 清缓存 → 启 MainActivity 预热到走平 → **不杀进程** → 只开该页`。
| 页面 | 真冷 rcPeak / kbPeak / loadFirst | 预热后 rcPeak / kbPeak / loadFirst |
|---|---|---|
| 刷机(5c) | 361 / 5.5MB / 0 | 393 / 6.6MB / 17.6s |
| 邮箱(7c) | 820 / 10.7MB / 0 | **108 / 0.8MB / 5.3s** |
| 出租房(0c) | 703 / 9.4MB / 0 | 817 / 10.2MB / 7.1s |
| 图床(2c) | 595 / 8.8MB / 32.5s | **102 / 1.7MB / 5.5s** |
- 结论：预热 **2/4 页收益巨大（≈热基线），2/4 页几乎无收益**；stall 簇 7/8 仍在。**预热可削峰但不可靠**，与历史结论一致。
- `aif.*` 全部样本 **0 次 / 0ms**（修复前 30207ms）→ `aif.notion` 拦截冷场景确认有效。
- 方法学教训：① 批量跑不能只清一次缓存（后面的页会沾前面公共 chunk）；② 预热后 **不能 force-stop**（索引未落盘=白预热）。

### 5.4 不要动的点（历史踩坑结论）
- `cacheMode` 保持 `LOAD_DEFAULT`：改 `LOAD_CACHE_ELSE_NETWORK` 会忽略 `no-cache` 吃到旧版 SPA 外壳。
- 不要用 `pushState/popstate` 做笔记间跳转：Notion SPA 自身 pushState 不触发 `onPageFinished`，会堆积历史 → 返回栈 bug（`a0149ef`/`edb1f6f`）。
- 不要做页面级 fetch 缓存：破坏实时同步一致性。
- 预热参数（idle 3×/20s 下限/480s 上限/在飞第二判据）已调优，别重排。
- `BLOCKED_HOSTS` 用 `aif.notion` 覆盖 `aif.notion.so/.com`；实测 `aif.notion.com/aif-production.html` 卡 30207ms。

## 6. 相关文档
- `docs/perf-analysis/HANDOFF.md`（性能总纲，部分内容已过时：预热 URL 已改 `app.notion.com`；cacheMode 已改 `LOAD_DEFAULT`）
- `docs/perf-analysis/notion-log-analysis-v3.md`（返回栈 bug）
- `docs/perf-analysis/notion-log-analysis-v5-cold-cache-ab.md`（冷/热 × 代理/直连四象限，最有价值）
- `android/app/src/main/kotlin/com/notion/app/BrowserActivity.kt`（工具栏/转换/探针）
- `android/app/src/main/kotlin/com/notion/app/BrowserWebViewHolder.kt`（BLOCKED_HOSTS/cacheMode/日志）
