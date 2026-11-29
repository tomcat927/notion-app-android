# 决策记录：编辑器形态（ADR）

- 状态：**已决定（2026-11-29）**，替代 `docs/conversation-export-20260926.md` 里"分阶段原生编辑器"的设想。
- 硬需求（用户明确）：**官方 App 式原生编辑体验——点哪改哪、行内直接编辑，不要"阅读态/编辑态"切换**。

## 结论（一句话）
**唯一能满足"行内编辑 + 视觉=Notion"的，是继续用 Notion 自己的编辑器（当前 `BrowserActivity` 的常驻 WebView）。**
只读渲染器 / 混合模式（本地渲染阅读 + 切换进 WebView 编辑）**不满足行内编辑这一硬需求，已否决，不再作为方案提出**。

## 评估过的方案与实测结果

| 方案 | 结果 | 证据 |
|---|---|---|
| **A. 当前 WebView 编辑器**（`BrowserActivity` 常驻，直接打开 notion.so 页面） | ✅ 保留：行内编辑、样式/块类型与 Notion 官方网页一致；缺点仅"冷加载慢" | 本仓 `BrowserActivity.kt`；`docs/perf-analysis/*` |
| **B. Flutter 原生渲染器**（`lib/features/editor/editor_screen.dart`） | ❌ 已试过并回退：仅支持段落/标题/列表/代码；图片不渲染、行内格式差、视觉离官方太远；曾尝试设为默认阅读页，最终恢复 BrowserActivity | `docs/conversation-export-20260926.md` §"9/29-9/30"（提交 `5fefe29`~`349ba52`）；`editor_screen.dart` 仍在但非主路径 |
| **C. react-notion-x / notion-client 只读渲染** | ❌ 否决：只能看不能改，必须"切模式进编辑"，与硬需求冲突 | GitHub `NotionX/react-notion-x`（renderer，无编辑器、无写回） |
| **D. 用 react-notion-x 直接做编辑器** | ❌ 不可行：等于重写 Notion（富文本编辑器 + 块模型 + 写回/CRDT + 数据库视图） | 无成熟开源实现 |
| **E. 复刻官方原生架构**（SQLite 缓存 + CRDT 同步 + Rust 原生 + 原生 UI） | ❌ 不做：官方闭源、工程量=重写客户端 | `conversation-export-20260926.md` §15 对官方 App 的拆解结论 |
| **F. 把 Notion 前端包固化进 App** | ❌ 不做：版本强耦合（哈希频繁变）、版权、APK 体积、需 `shouldInterceptRequest` 自维护镜像 | `conversation-export-20260926.md`；本会话讨论 |

## 允许做的工作（都在"不换编辑器"前提下）
1. **降低打开延迟**：预热 `app.notion.com`（已做）、保留 WebView 磁盘缓存（`LOAD_DEFAULT`，勿清）、拦第三方/AI 域（`aif.notion` 等）。
2. **预加载"上一篇/最可能打开的笔记"的 WebView**（后台常驻），实现"点列表即进入、可直接编辑"——这是最接近官方"无白屏"的低风险手段。
3. **稳定链路**：TUN/代理抖动是冷加载 stall 的放大器；热缓存下代理/直连无差，冷加载时方差 4–5×。
4. 性能探针与回归：见 `docs/regression-checklist.md` §5。

## 明确禁止再提（Non-goals）
- ❌ 只读本地渲染 + "点编辑再切 WebView"的混合模式（用户明确不要切换）。
- ❌ 用 react-notion-x / notion-client 作为主编辑器。
- ❌ 本地打包 Notion 前端资源、逆向官方 `notion.db` 缓存格式。
- ❌ 用 `webview_flutter` 替换 `BrowserActivity`（底层同一个 Android WebView，无收益）。

## 历史研究索引
- `docs/conversation-export-20260926.md` —— 2026-09 架构探索：原生渲染器尝试与回退、常驻 WebView、官方 App 拆解、blockId 全链路。
- `docs/perf-analysis/HANDOFF.md`、`notion-log-analysis-v5-cold-cache-ab.md` —— 冷/热、代理/直连、预热结论。
- `docs/regression-checklist.md` —— 当前编辑工具栏与性能回归步骤、踩坑。
- `docs/notion-outline-investigation.md` —— 页面仍由 BrowserActivity/WebView 渲染。
