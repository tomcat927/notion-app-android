# App 内自动下载官方 Web 资源包（免 root）

> 2026-11-29 改动记录。目标：不再依赖官方 App / root / `su`，让我们的 `com.notion.app`
> 自己通过官方接口 + 公开 HTTP 下载整包资源；官方目录 `su` 复制降级为 fallback。
> 本文描述流程与种子维护方式；实机结论（首次 332MB 下载耗时、增量、放宽文件数量）需构建后复测。

## 改动文件

- 新增 `android/app/src/main/kotlin/com/notion/app/RemoteBundleDownloader.kt`（接口查询 + 多线程下载 + 落盘切版）
- 改 `android/app/src/main/kotlin/com/notion/app/OfficialAssetBundle.kt`（`refreshNow` 主路径改为远程下载，失败回退官方复制）
- 改 `android/app/src/main/kotlin/com/notion/app/OfficialBundleSync.kt`
  （新增 `activateStaging`：校验外部 staging 后原子切版；`pruneOldVersions` 兼容清理 `<ver>.staging`）
- `BrowserWebViewHolder.kt` 不变（仍在 `obtain()` 后台 worker 触发 `refreshIfStale`）

## 接口

`POST https://www.notion.so/api/v3/getAssetsJsonV3`

```json
{"hash":"<本地当前包 hash>","latestMigrationVersion":134}
```

- 匿名可 200；返回 `{}` 表示无更新；否则返回完整 manifest。
- manifest 关键字段：`version`、`sqliteMigrationVersion`、`entry`、`localeHtml`、`hash`、
  `files:[{path,hash(md5),size}]`。
- **坑**：传入的 `hash` 恰好等于服务端最新时也返回 `{}`。所以首次引导（本地还没有 hash）
  若种子 hash 已是最新，必须再用**空 hash** 拉一次全量 manifest，否则永远拿不到文件。
- 文件公开可下：`GET https://www.notion.so<path>`，`Accept-Encoding: identity` 拿原始字节，
  正常文件 md5/size 与 manifest 一致。

## 首次 / 增量

- 首次（无本地包）：种子 `SEED_HASH`/`SEED_MIGRATION` 敲门 → 若回 `{}` 再用空 hash 拉全量 →
  8 线程下载 6334 文件（约 332MB）到 `versions/<ver>.staging/`。
- 后续：本地 `assets.json` 里有 `hash`，以其为基准请求；服务端没变化直接 `{}`（不下载）；
  有变化返回完整 manifest，但客户端会**按路径 + size 从旧版本本地复用未变文件**（复用后仍做 md5 校验），
  只对真正变化的文件走网络，即“按 hash 增量”。

## 下载与落盘流程（`RemoteBundleDownloader.download`）

1. `StatFs` 预检：`versions/` 可用 ≥ **700MB**，否则失败。
2. 建 `versions/<ver>.staging/assets/`。
3. 固定线程池 **8**，按 manifest 逐文件：
   - 旧版本有同路径且 size 一致 → 本地复制 + md5 校验，命中即 `REUSED`，不联网；
   - 否则 `GET`，边写 `.part` 边算 md5；`size+md5` 精确匹配 → `OK`；
     md5/size 不符但 HTTP 200 且写入长度 >0 → 接受并计 `relaxed`（个性化文件
     `localeSetup-*`、`index-*.html` 服务端 body 与 manifest 不一致）；
   - 超时/失败重试 2 次（共 3 次）；仍失败计入失败文件。
   - 每 200 文件打一条进度日志。
4. **失败文件 > 1%** → 整体失败，删除 staging，交回 fallback。
5. 全部完成：写 `assets.json`（manifest 原文）→ `version.txt` → 沿用旧 `headers.json`（有则拷）→
   最后写 `READY`。
6. `OfficialBundleSync.activateStaging`：app uid 侧随机抽 3 个文件各读 1KB 验证 →
   staging 改名成 `versions/<ver>` → 写 `active.txt.new` 再 `rename` 成 `active.txt`（原子）→
   清理旧版本（保留当前 + 最新一个回滚版本）。
7. 日志：`remote update start ver=.. files=..`、每 200 条 `remote update progress ..`、
   `remote update done ok=.. reuse=.. relaxed=.. failed=.. elapsed=..`（统一 `localbundle:` 前缀）。

## 刷新主流程（`OfficialAssetBundle.refreshNow`）

1. `RemoteBundleDownloader.checkForUpdate`（在后台 `local-bundle` 单线程 worker 内，绝不进
   `shouldInterceptRequest`）。
   - 抛异常 / 无网 → **回退官方目录 `su` 复制**（`probeVersion` + `copyVersion`，原逻辑）。
2. 有 manifest：
   - 本地版本比 manifest 更新（官方回滚）→ 保留本地，不降级；
   - 否则下载；成功 → `recordSuccess` + `loadPendingSnapshot`（等 `onPageFinished` 再切快照）；
     失败 → 回退官方 `su` 复制。
3. `checkForUpdate` 返回 `null`（接口明确无更新）：
   - 有本地包 → 视为已最新；
   - 无本地包 → 回退官方 `su` 复制。
4. 节流（6h）+ 失败退避（1h→6h→24h）沿用原逻辑，不变。

## 种子 hash 维护方式

- 常量在 `RemoteBundleDownloader`：`SEED_VERSION / SEED_HASH / SEED_MIGRATION`。
- 发版时用当前线上最新值同步：
  ```
  POST https://www.notion.so/api/v3/getAssetsJsonV3
  body: {"hash":"","latestMigrationVersion":134}
  ```
  取返回 manifest 的 `version` / `hash` / `sqliteMigrationVersion` 填进常量即可（空 hash 会强制返回 manifest）。
- 种子只是首次「敲门砖」：任何一次成功下载后，本地 `assets.json` 里就带上了服务端返回的 `hash`，
  下一次检查以它为准，种子不再参与（所以种子偶有滞后也不致命——最多首启多下一次全量）。

## 构建后需要实机验证

1. 断网/无官方 App 的干净环境首启：日志出现
   `remote check: seed hash looks latest ... bootstrap with empty hash` →
   `remote update start ver=.. files=6334` → `remote update done ok=6334 relaxed=.. failed=0`，
   `versions/<ver>/READY` 与 `active.txt` 落盘。
2. `localbundle: remote update done` 的 `relaxed` 数量与已知个性化文件数大致相符（不应把正常 JS 大量计入 relaxed）。
3. 第二次启动：日志 `remote up to date` / `no update`，不重复下载。
4. 模拟升级：服务端出新一代后重启，确认只下载变化文件（`reuse` 计数接近文件总数），旧页面不混代。
5. 失败回退：断网且接口 500 时，确认回退到官方目录 `su` 复制或保持旧版。
6. 页面渲染/编辑正常，HTML 与 API 仍走网络，`localbundle stats` 命中率维持高位。
