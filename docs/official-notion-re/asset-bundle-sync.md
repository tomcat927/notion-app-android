# 官方静态资源包本地回源：版本同步与快照化读取

> 2026-11-29 改动记录。目标：官方升级后自动跟随，且不把不完整/不兼容的一代资源暴露给正在加载的页面。
> 本文只记录设计与验证要点；实机结论（命中率、SELinux 硬链可读性）仍需构建后在设备上复测。

## 改动文件

- `android/app/src/main/kotlin/com/notion/app/OfficialAssetBundle.kt`（重写）
- `android/app/src/main/kotlin/com/notion/app/BrowserWebViewHolder.kt`（3 处接线）
- 新增 `android/app/src/main/kotlin/com/notion/app/OfficialBundleSnapshot.kt`
- 新增 `android/app/src/main/kotlin/com/notion/app/OfficialBundleSync.kt`

## 目录布局

```
filesDir/notion_official_assets/
  active.txt                       # 内容为当前生效版本号
  versions/<ver>/
    assets/                        # 官方 assets 目录镜像
    assets.json
    headers.json                   # 可选
    version.txt
    READY                          # 最后写入的完成标记
```

旧布局 `notion_official_assets/assets + version.txt` 仍作为只读 fallback（`ActiveBundle.legacy`），
下次成功复制后自动迁移到新布局；旧目录暂不删除。

## 版本探测与刷新

- 探测：先 `su -c "cat <BASE>/version.json"`（8s，version 字段优先），失败再
  `su -c "ls -1 <BASE>"`（8s）。版本号用 Kotlin 正则 `^\d{2}\.\d+\.\d{8}(\.\d+)?$` 过滤，
  逐段转 Long 比较取最大；**不依赖 shell `sort -V`**。
- 节流：SharedPreferences `official_asset_bundle` 记录 `last_check_ms / last_copied_ver /
  fail_count / last_fail_ms / drift_suspected`。成功 6h 内不再探测；失败按 1h→6h→24h 退避；
  `refreshIfStale(..., forceRefresh = true)` 绕过节流；drift 标记只绕过 6h 节流，不绕过失败退避。
- 只在 `BrowserWebViewHolder.obtain()`（后台 worker）触发，`shouldInterceptRequest` 里没有任何 su/等待。

## 原子复制（后台，su 超时 180s destroy）

1. StatFs 粗筛 ≥64MB。
2. su 脚本内 `df -k` 复查：硬链模式 ≥64MB，真实复制 ≥350MB。
3. 复制到 `versions/.staging-<ver>`：优先 `cp -al`（同分区硬链，秒级）；
   失败退 `cp -r --no-preserve=context`，再失败退普通 `cp -r`。
4. 处理属主：真实复制 `chown -R <myUid>`；硬链模式只 `chown` 目录（新 inode），文件用
   `chmod a+r`。**刻意不对硬链文件做 chown**——硬链共享 inode，chown 会把官方 `notion.id`
   的资源文件属主改掉，可能直接破坏官方 App。
5. 写 `version.txt` → 最后 `touch READY`；脚本失败由 EXIT trap 清 staging。
6. app uid 侧验证：`READY`/`version.txt`/`assets.json.files` 结构 + 随机 3 个文件各读 1KB；
   hardlink 若因 SELinux category/权限不可读，自动清 staging 并退回一次真实复制。
7. 验证通过后 `staging → versions/<ver>`，再写 `active.txt.new` 并 `rename` 成 `active.txt`
   （同目录原子替换）。任何失败都不碰 `active.txt`。
8. 成功后保留当前 + 最新一个回滚版本，清理更老版本与残留 staging。

## 快照化读取

- `BundleSnapshot(root, version, contentTypes, etags, lastModified, assetsCanonicalPath)` 为不可变对象。
- `responseFor` 只读 `@Volatile snapshot`；为空直接返回 null（走网络）。
- 后台复制完成只设置 `pendingSnapshot`；`applyPendingSwitch()` 在
  `onPageFinished` / 下一次 `obtain` 才把 pending 切成 current，避免同一页面混代。
- 切换时清零 hits/misses，让漂移信号反映当前代。

## 响应修正

- 仅 host `app.notion.com`；仍只服务 `/_assets/`、`/icons/`、`/katex/`，HTML/API 永远走网络。
- headers.json key 归一化（去 query、补前导 `/`、折叠 `//`、兼容整条 URL；key 大小写按字段小写匹配）。
- MIME 补充 wasm/map/otf/avif/ico/mp4/webmanifest；二进制不传 charset。
- 只有文件名含 ≥8 位十六进制内容哈希时才 `immutable`，其余 `no-cache` 并回带
  headers.json 的 `ETag`/`Last-Modified`。
- 带 `Range` 的请求返回 null（交给网络），本地只实现 200 全量。
- `localFile` 用 `canonicalPath` 前缀校验；`responseFor` 捕获 IOException/SecurityException 返回 null。

## 命中统计与漂移信号

- `AtomicLong` 统计 hit/miss；每次 `onPageFinished` 输出
  `localbundle stats: ver=.. hits=.. misses=.. rate=..%`。
- `misses > hits` 且 rate <50% 时输出 `localbundle stale suspected` 并写
  `drift_suspected=true`，下次启动跳过 6h 节流。snapshot 为空时不计 miss，避免冷启动误判。

## 构建后需要实机验证

1. `localbundle: bundle activated` / `snapshot switched` 日志，`active.txt` 与 `versions/<ver>/READY` 落盘。
2. 红米 Note 9 4G（lime，M2010J19SG，2f510aef0b20）上 App 能读取 `/katex`、`/_assets/**`
   （重点看 hardlink 是否因 SELinux 被拒，若被拒应出现 `retry with full copy` 后成功）。
3. 页面正常渲染/编辑，HTML 与 API 仍走网络（日志无本地 HTML 响应）。
4. 升级模拟：改官方版本目录后 `forceRefresh`，确认新版本被复制、旧页面不混代、命中率上升。
5. `localbundle stats` 的 rate 是否显著高于旧实现（旧实现只命中 1 个 katex）。