# MoonClicker 全仓存量审计与缺陷清零总表 (AUDIT_BACKLOG)

本文件作为 **MoonClicker 存量缺陷与半成品缺口的唯一权威清单**，与 `AI_ROADMAP.md`（新功能路线图）及 `AI_QUALITY_GATES.md`（验收门禁）协同工作：
- **优先级裁决规则（避免冲突）**：每小时自动化演进必须优先消化本清单中未勾选的 **P0 → P1** 缺口；**只要存在未关闭的 P0 缺口，100% 优先清零 P0**；P0 清零后保持 **至少 80% 轮次修存量 P1 缺口、20% 轮次推进 `AI_ROADMAP.md` 新特性**。
- **关闭条件**：每一项勾选 `[x]` 前，必须全部通过 `AI_QUALITY_GATES.md` 的四道硬门禁（生命周期对称、三端能力对齐、默认持久化、端到端契约测试）。

## A. 生命周期与状态对称性缺口（有启无停 / 无清理 / 无恢复）
- [x] **AUD-A1 [P0] 定时任务闭环补全（启停对称 + 超时自停 + 重启恢复）**：`ScriptScheduler` 原仅支持定时启动，缺少定时停止 Cron、最长运行时长自动停止、停止闹钟联动调度及 `BOOT_COMPLETED` 开机重注册。
- [x] **AUD-A2 [P0] 注入通道故障自动降级与无感恢复**：Shizuku / Root / 无障碍通道断连后缺少健康心跳探测与自动切换/重连闭环（同步关闭 `AI_ROADMAP.md` M2-0）。
- [x] **AUD-A3 [P1] 虚拟屏生命周期清理与孤儿显示回收**：脚本异常退出或 App 强杀后，遗留的虚拟屏镜像租约与 Surface 需支持自动检测与一键/自动回收。
- [x] **AUD-A4 [P1] 脚本订阅更新失败回滚与断点校验**：`ScriptSubscriptionManager` 更新远程脚本若中途失败或包损坏，需原子回滚至上一可用版本并记录失败日志。
- [x] **AUD-A5 [P1] 悬浮窗服务与全屏镜像双向状态同步**：熄屏挂机（`ScreenOffAfkManager`）与悬浮窗暂停/停止操作在边界切换时需保证状态机严格一致，防止残留黑屏遮罩。
- [x] **AUD-A6 [P2] 模板删除与孤儿图片清理闭环**（v1.1.53 已闭环：`TemplateStore` 与 `ScriptAssetRepository` 新增孤儿图片扫描/安全清理与失效 `templates.json` 修剪，自动保护 Lua 源码引用图，并在 App 详情页、Workbench HTTP 与 MCP `cleanup_orphan_templates` 三端对齐上线）：`TemplateStore.delete` 当前仅删除 `templates.json` 内登记项，需补充孤儿图片扫描与一键清理入口。

## B. UI / Lua / MCP 三端能力对齐缺口（信息孤岛与接口不对称）
- [x] **AUD-B1 [P0] 脚本内部图片资源对 MCP 开放调用**：新增统一 `ScriptAssetRepository`（`script://<scriptId>/<path>`）并在 `WorkbenchMcpRoutes` 注册 `list_script_assets` 与 `get_script_asset`，自动携带 `templates.json` ROI。
- [x] **AUD-B2 [P0] 定时任务控制对 MCP 开放对齐**：在 `WorkbenchMcpRoutes` 新增 `get_script_schedule`、`set_script_schedule`、`remove_script_schedule`，与 App UI 共享同一套 `ScriptScheduler` 启停/时长能力。
- [x] **AUD-B3 [P0] MCP 脚本配置变量读写对齐**：`ScriptVariableRule` 目前仅在 App 详情页可编辑，需在 MCP 中开放 `get_script_variables` / `set_script_variable` 以便外部 Agent 直接调参。
- [x] **AUD-B4 [P1] MCP 模板裁剪与写入能力对齐**：MCP 仅能读脚本图片，尚未暴露与 `TemplateStore.write` / `delete` 对齐的模板创建与删除工具。
- [x] **AUD-B5 [P1] 悬浮窗实时日志控制台与取色工具对齐**（v1.1.52 已闭环：新增 `FloatingDebugToolsController`，在 `FloatingControlService` 展开卡片接入「画面 / 日志 / 取色」三模式切换，复用 `PersistentLogStore` 与 `ColorSyntaxHelper` 并通过单测验收）：在悬浮球菜单中落地实时日志面板（复用 `PersistentLogStore`）与实时取色器（复用 `ColorSyntaxHelper`），与 App 端能力一致（同步覆盖 M4-3/M4-4）。
- [x] **AUD-B6 [P1] MCP 注入通道与权限健康状态查询**：在 MCP 暴露 `get_health_status`（返回当前工作模式、无障碍/Shizuku/Root/电量温控状态），避免远程调用盲目失败。
- [x] **AUD-B7 [P1] 开机自启配置与状态控制三端对齐（MCP + 统一持久化日志 + 审计闭环）**（v1.1.93 已闭环：`BootAutoStartCoordinator` 新增 `_system_boot` 统一落盘通道避免空 `scriptId` 丢日志，`WorkbenchServer` 与 `WorkbenchMcpRoutes` 暴露对称 `get_boot_autostart` / `set_boot_autostart` / `cancel_boot_autostart` 并接入 `SafePath` 与 `McpAuditStore`）：开机自启（v1.1.87）原仅在 App 设置页可见，需打通 MCP 远程查询/调参/对称取消与持久化日志可观测性。

## C. 可观测性与持久化底座缺口（黑盒运行 / 重启丢数据）
- [x] **AUD-C1 [P0] 脚本运行日志默认自动落盘与跨重启可查**：新增 `PersistentLogStore`，`ScriptSession` 与 `ScriptScheduler` 自动落盘写入并滚动裁剪；App 详情页与 MCP `script_logs`（支持关键词过滤）统一读取持久化日志。
- [x] **AUD-C2 [P1] 脚本运行历史统计与退出原因持久化**：记录每次运行的开始时间、结束时间、耗时、触发来源（手动/定时/MCP）及退出原因（正常/手动停止/定时停止/超时/崩溃），在详情页与 MCP 可查。
- [x] **AUD-C3 [P1] 崩溃日志与 Lua 异常报告统一归档与 MCP 可读**：打通 `CrashLogManager` 与 `LuaErrorDiagnostic`，支持在 UI 与 MCP 一键查看最近崩溃上下文。
- [x] **AUD-C4 [P2] MCP 调用审计日志与错误码标准化**（v1.1.54 已闭环：新增 `McpAuditStore` JSONL 持久化审计与敏感参数脱敏、7 类 `McpErrorCode` 结构化错误返回，并开放 MCP `get_mcp_audit_logs`/`clear_mcp_audit_logs` 与 HTTP `GET/DELETE /mcp/audit`）：记录 MCP 关键写操作（启停脚本、修改定时、执行 REPL）审计轨迹，统一结构化错误返回。

## D. 容错、安全与契约测试覆盖缺口
- [x] **AUD-D1 [P0] 定时任务并发冲突策略补全**：当定时启动触发时若目标显示器被其他脚本占用或本脚本已在运行，支持可配置策略（跳过 / 重启 / 排队）并落盘告警日志。
- [x] **AUD-D2 [P1] Workbench 未配对/Token 失效友好降级与路由回归覆盖**：补全 `WorkbenchServer` 各路由（`/scripts`、`/vision`、`/repl`、`/mcp`）在异常输入、路径穿越与空目录时的契约测试。
- [x] **AUD-D3 [P1] 多分辨率/旋转后模板匹配与坐标偏移端到端校验**：校验 `VirtualDisplays` 旋转后 `vision.*` 与 `input.*` 逻辑坐标一致性。
- [x] **AUD-D4 [P2] 自动化门禁脚本持续扩展**（v1.1.55 已闭环：`scripts/verify_gates.sh` 升级为 4 道自动化门禁，接入静态卫生检查与 NDK 自动探测；新增 `McpSchemaContractTest` 与 `docs/mcp-schema-snapshot.json` 覆盖全部 42 个 MCP 工具的 JSON Schema、生命周期对称对与审计白名单对齐校验；`AUDIT_BACKLOG.md` 全量清零）：在 `scripts/verify_gates.sh` 中逐步接入静态检查（Detekt/Lint）与 MCP Schema 契约快照校验。
- [x] **AUD-B8 [P1] 远程脚本订阅全生命周期对称治理与 MCP 闭环（增/删/回滚/审计/日志）**：在 `ScriptSubscriptionManager` 增加 `http/https` URL 协议校验、`addSubscription(syncNow)` 可选同步以及 `SUB_ADD`/`SUB_UPDATE`/`SUB_REMOVE` 持久化日志落盘；在 `SubscriptionController` 与 `WorkbenchMcpRoutes` 对称暴露 `add_subscription`、`remove_subscription`、`rollback_subscription_script`（含 `SafePath` 路径穿越拦截与 `list_subscriptions` 回滚快照摘要），接入 `McpAuditStore` 的 `SUBSCRIPTION` 审计分类，并补齐 `WorkbenchSubscriptionMcpTest` 与 `McpSchemaContractTest` 契约单测。（v1.1.94 已闭环）
- [x] **AUD-B9 [P1] 扩展组件与内置引擎安全路径校验、持久化日志与 MCP 观测闭环**：修复 `CustomComponentManager` 中 `exportToZip`/`delete` 缺少 `SafePath` 目录穿越校验及删除不存在组件误返回 `true` 的缺陷，新增统一持久化日志通道 `_system_components`；在 `WorkbenchServer`、`WorkbenchMcpRoutes` 与 `McpAuditStore` 新增对称 MCP 工具 `list_components`（覆盖 OCR / 皮卡鱼 NNUE / 自定义组件与日志）与 `delete_component`（接入 `COMPONENT` 审计分类），并补齐 `WorkbenchComponentsMcpTest` 与 `McpSchemaContractTest`（54 个工具）。（v1.1.95 已闭环）
- [x] **AUD-B10 [P1] 自定义组件解压安全上限、ZipSlip 显式拦截、残留清理与全生命周期日志**：修复 `CustomComponentManager.importFromZip` 静默跳过 `..` 条目及无条目/体积上限（ZIP 炸弹风险）问题，统一改用 `SafePath.resolve` 并强制限制 `MAX_ZIP_ENTRIES=1000` / `MAX_EXTRACT_BYTES=256MB`；补齐 `importSingleFile` 路径与大小校验、`cleanupOrphanTemps()` 孤儿暂存回收及导入成功/失败/取消的 `_system_components` 日志落盘，新增 `CustomComponentManagerSecurityTest`。（v1.1.96 已闭环）
- [x] **AUD-B11 [P1] 皮卡鱼 NNUE 解压安全上限、本地导入失败日志、孤儿临时清理与元数据原子落盘**：加固 `PikafishNnueManager.extractNnueFromZip` 增加 `SafePath` 路径穿越拦截、`MAX_ZIP_ENTRIES=1000` / `MAX_EXTRACT_BYTES=256MB` 上限及 `zis.closeEntry()` 异常清理；为 `importFromStream` 增加 `copyWithLimit` 流式上限与 `NNUE_FAIL` 持久化日志；新增 `cleanupOrphanTemps()`（覆盖 `clearPartialDownload` 与 `uninstall`）并记录 `NNUE_UNINSTALL`/`NNUE_CLEANUP`；元数据读写补齐异常告警与临时文件原子替换，新增 `PikafishNnueSecurityTest`。（v1.1.97 已闭环）
- [x] **AUD-B12 [P1] 脚本删除级联清理、运行历史/组织仓库异常日志与孤儿文件对称回收**：修复 `ScriptRunHistoryStore` 读写静默吞异常及写入失败残留 `.tmp` 缺陷，补齐 `clear()` 同步清理 `.json.tmp`、`cleanupOrphanTemps()`（在 `recoverInterruptedRuns` 自动回收）及 `pruneOrphans()`；在 `ScriptOrganizationStore` 补齐写入失败 `.tmp` 回收与 `pruneOrphans()`；在 `ScriptDetailViewModel.delete()` 成功删除脚本后对称级联清理定时、置顶标签、运行历史、运行日志与回滚快照，新增 `ScriptLifecycleCleanupTest`。（v1.1.98 已闭环）
- [x] **AUD-B13 [P1] 版本快照仓库安全路径校验、回滚解压上限、单条/孤儿回收与启动自愈闭环**：加固 `ScriptVersionSnapshotStore` 统一经 `resolveSnapshotZip`/`SafePath.resolve` 拦截 `history.json` 篡改的 `snapshotId` 路径穿越，在 `rollbackToSnapshot` 增加 `MAX_SNAPSHOT_ENTRIES=1000` / `MAX_SNAPSHOT_BYTES=128MB` 解压上限与 `closeEntry` 保障，修复 `saveHistoryLocked` 失败残留 `.tmp`；补齐对称 `deleteSnapshot`、`cleanupOrphanTemps()`（接入 `ScriptSubscriptionManager.recoverInterruptedUpdates` 启动自愈）与 `pruneOrphans()`，新增 `ScriptVersionSnapshotSecurityTest`。（v1.1.99 已闭环）
- [x] **AUD-B14 [P1] 悬浮截屏仓库重启恢复/对称删除与持久化日志异常可观测、孤儿清理闭环**：修复 `FloatingScreenshotStore` 重启后内存与磁盘不对称及静默吞异常缺陷，补齐原子 `.tmp -> .png` 写盘、`init` 自动 `reloadFromDisk()`、`deleteById()`（含 `SafePath` 拦截）、`clearAll()` 与 `cleanupOrphanTemps()`；修复 `PersistentLogStore` 全路径静默吞异常及裁剪失败残留 `.tmp`，升级 `clear()` 同步清理 `.log.tmp`，新增 `cleanupOrphanTemps()` 与 `pruneOrphans()`（保护 `_` 前缀系统日志通道），新增 `StorageObservabilityAndSymmetryTest`。（v1.1.100 已闭环）
- [x] **AUD-B15 [P1] Workbench 认证并发防重放/高熵令牌安全加固与崩溃日志异常清理闭环**：修复 `WorkbenchAuthStore` 使用非密码学 `kotlin.random.Random` 生成配对 PIN、配对/令牌读写缺乏互斥锁（并发重放一次性令牌竞态）及 `Set.contains` 非常量时间比对问题，升级为全路径 `synchronized(lock)`、`SecureRandom` 生成 PIN 与 256-bit Bearer Token、`MessageDigest.isEqual` 常量时间校验及对称 `revokeToken(): Boolean`；修复 `CrashLogManager` 静默吞异常与写入失败残留 `.tmp`，升级 `deleteCrashLog()` 同步清理 `.log.tmp`，新增 `cleanupOrphanTemps()` 并接入 `pruneOldFiles()`，新增 `AuthAndCrashSecurityTest`。（v1.1.101 已闭环）
- [x] **AUD-B16 [P1] MCP 审计日志落盘容错/敏感脱敏扩充与 TLS 证书对称清理闭环**：加固 `McpAuditStore` 对 `record`/`readRecent` 补齐 `Timber` 异常容错（避免落盘失败阻断正常 MCP 响应），修复 `rewriteLocked` 失败残留 `.tmp`，升级 `clear()` 同步清理 `.jsonl.tmp`，新增 `cleanupOrphanTemps()` 并扩充 `REDACTED_KEYS`（覆盖 `api_key`/`bearer`/`cookie`/`private_key`/`passphrase`）；加固 `WorkbenchTlsCertificateStore` 写盘失败清理 `.p12.tmp`，补齐对称 `clearCertificate()` 与 `cleanupOrphanTemps()`（接入 `getOrCreate`/`regenerate`），新增 `AuditAndTlsStoreSecurityTest`。（v1.1.102 已闭环）
- [x] **AUD-B17 [P1] 模板与脚本资源/变量仓库路径安全、原子落盘、并发互斥与孤儿临时清理闭环**：加固 `TemplateStore` 在 `write`/`delete` 强制走 `SafePath.resolve` 拦截路径穿越（含被篡改 `templates.json` 键），全路径接入 `ioLock` 并发互斥、原子 `.tmp` 落盘与 `Timber.w` 异常观测，新增 `overwrite` 原子替换与 `cleanupOrphanTemps()`；升级 `ScriptAssetRepository` 改用原子覆盖（消除先删后写数据丢失窗口）、在 `listAssets` 防范符号链接越界并暴露 `cleanupOrphanTemps()`；加固 `ScriptVariableRepository` 接入 `ioLock` 并发互斥、`main.lua.tmp` 原子写盘与 `cleanupOrphanTemps()`；新增 `TemplateAndVariableStoreSecurityTest` 契约单测。（v1.1.103 已闭环）
