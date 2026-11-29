# Repository Agent Rules

- 不要在本地安装 Flutter SDK、Android SDK、Gradle 或其他构建环境。
- 本地不要执行编译、打包或发布；这些工作交给 GitHub Actions。
- 提交或推送后检查 Build & Release workflow 的运行结果。

## 开发红线（铁律，任何 agent 必须遵守）

1. **不相信“已完成”，一律端到端验证**：代码写了 ≠ 生效。每个改动必须有可核查证据（`[BrowserWebView]`/`localbundle` 等日志关键字 + API 复核 + 真机截图），三者缺一不可；拿不到证据就说“未验证”。
2. **多用视觉能力，禁止盲改**：UI 布局/样式/截图报错/像素对齐/OCR 必须先看图再下结论；不要凭代码或日志推测外观。
3. **必须开 agent team 对抗审查**：高耗时或高风险方案先让独立子代理只做反驳（只接受“可复现/不可复现+反例/前提不成立”）。本会话中审查直接否决了“拦截 HTML”，必须保留这种对抗。
4. **SSH/远程操作格外小心**：任何可能挂起连接的操作用 `ssh -o ConnectTimeout=10`、`curl --max-time`；改 SSH 密码必须把新密码打印到对话并写入 `$env:SSH_MCP_SETUP_ROOT\servers.json`；不得删除密钥；保留容灾通道，绝不能把自己锁在门外。
5. **先读仓库再动手，资料要版本化**：先读 `docs/`、`docs/perf-analysis/`、`docs/conversation-export-*.md`、`docs/PITFALLS.md`、`git log`，禁止不看仓库重复研究；关键结论/线索/待办立即写进仓库文档或 commit message，防超长上下文丢失。跨多个仓库时记录“仓库→绝对路径→角色→脏净状态”。
6. **能自己做就不要让用户操作**：设备安装、日志抓取、构建跟踪、数据核对由 agent 完成；只有必须用户身份/密码/物理操作时才请用户介入。
7. **不要窄化任务、不要惧难治标**：目标是治本（如复刻编辑器优先研究官方架构与根因），不得用“换个壳/只改显示”充当完成。
8. **不要过度自信，主动质疑已钉死的结论**：本会话中“转换动作栏不可用”就是被错误块类型（equation）导致的假阴性；重要结论要复测、换条件复测、用 API 交叉验证。
9. **最高风险操作禁止当可逆测试**：改 SSH/防火墙/密钥、删数据、动生产、改全局规则前，必须 dry-run + 备份 + 第二通道实测 + 多 agent 对抗验证后才执行。

## 本仓库特定红线（踩坑总结，细则见 docs/PITFALLS.md）

- **每次构建必须起 `gh run watch` 后台任务**；只查一次状态等于感知不到失败。构建期间不要推新提交（`cancel-in-progress` 会取消当前构建）。
- **设备验证**：`am start BrowserActivity` 需 root；adb 坐标与截图缩放不同，优先用 `mobile_list_elements_on_screen`；首点可能被吃；`back` 用 `keyevent 111`。
- **动态分析**：frida 只用 Python API（CLI 无控制台会挂）；`frida-server` 用 `nohup ... >/dev/null 2>&1 &` 启动，禁止在常用机（一加）上跑 frida-server；动态放备用机（红米）。
- **编辑器测试**：转换/颜色/更多必须在**普通 paragraph**上测（equation 无动作栏=假阴性）；每次用 API 新建段落；动作栏只在真实触摸编辑态存在，回放点击必须 `scrollIntoView` 后取实时 rect 换算；禁止用 `/` 斜杠回退污染正文。
- **性能**：预热后禁止 `force-stop`；批量 A/B 每页单独清缓存；只看 `t5s/rcPeak`；同条件方差 4–5×，禁止单次下结论；不要动 `cacheMode`、`pushState` 路由、预热参数。
- **本地资源回源**：只允许拦截 `app.notion.com` 的 `/_assets|/icons|/katex` 静态资源；**HTML 与 API 必须走网络**；资源缺失/版本不匹配必须回退网络（软失败）；不得在仓库分发官方资源。

