# AI 自动化优化日志（MoonClicker）

本文件由每小时自动代码优化循环维护，用于追踪历史优化记录与待办优先级队列。

## 已完成优化记录

### 2026-12-26 13:19 (+09:00) — AUD-B41 (v1.1.127)
- **【优先级】** P1 Workbench 认证单调时钟、TLS 代理启停并发/无 DNS 阻塞与 MCP 审计有界脱敏加固
- **【改动摘要】** 加固 `WorkbenchAuthStore`（单调时钟 `System.nanoTime()` 计算配对过期与防爆破锁定免疫壁钟回拨、`buildPairingUrl` 宿主机地址安全校验防路径/CRLF 注入、已授权令牌 `128` 上限）、`WorkbenchTlsProxy`（`lifecycleLock` 同步 `start()`/`stop()` 消除并发竞态 `SSLServerSocket` 泄漏、前置端口范围校验）、`WorkbenchTlsCertificateStore`（严格 IPv4 字面量解析替代 `InetAddress.getByName` 杜绝非法 SAN 触发 DNS 阻塞并补齐异常观测）及 `McpAuditStore`（非正数 `maxEntries`/`maxBytes` 钳制防 `coerceIn` 崩溃、大文件尾部有界读防 OOM、扩展复合敏感键名子串脱敏）。版本递增至 `1.1.127` (`VERSION_CODE=129`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchAuthStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchTlsProxy.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchTlsCertificateStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/McpAuditAndErrors.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchSecurityAndLifecycleHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 12:23 (+09:00) — AUD-B40 (v1.1.126)
- **【优先级】** P1 OCR/皮卡鱼/自定义组件与崩溃日志核心模块并发、有界流与原子替换加固
- **【改动摘要】** 加固 `OcrManager`（`jobLock` 并发互斥、卸载前取消活跃下载与校准、全量捕获校准异常与取消透传防 `Running` 卡死、`[1,16]` 线程数钳制）、`PikafishNnueManager`（`.bak` 备份回滚替换防覆盖失败破坏既有权重、回退 API `2MB` 有界读与 URL 协议校验、`importFromStream` 透传 `CancellationException`）、`CustomComponentManager`（`downloadToFile` 协议校验与 `256MB` 头/流双重上限、`.tmp` 原子元数据写盘、`manifest` `1MB` 上限防 OOM、`try/finally` 关闭 ZIP 条目与导出过滤 `.tmp`）及 `CrashLogManager`（`readCrashLog` `2MB` 有界读、`maxFiles >= 1` 钳制与写盘失败观测）。版本递增至 `1.1.126` (`VERSION_CODE=128`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/core/OcrManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/PikafishNnueManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/CustomComponentManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/CrashLogManager.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/core/CoreManagersHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 11:41 (+09:00) — AUD-B39 (v1.1.125)
- **【优先级】** P1 熄屏挂机并发背光防竞态、悬浮窗位置/皮肤原子清理与截屏防冲突/OOM 加固
- **【改动摘要】** 加固 `ScreenOffAfkManager`（单调时钟 `DoubleTapDetector` 防壁钟回拨误退出、修复提示淡出 `Runnable` 未取消缺陷、Root 背光读写单线程串行化 + `sessionToken` 防 `start()->stop()` 竞态锁死黑屏与 `[1,255]` 亮度还原钳制、补齐 `Timber.w` 观测）、`StaticFrameDetector`（已回收 `Bitmap` 保护与双精度百分比钳位）、`FloatingPositionStore`/`FloatingSkinStore`（过滤 `NaN`/`Infinity` 防 `roundToInt()` 崩溃、写盘失败与重置对称清理 `.tmp`）及 `FloatingScreenshotStore`（同毫秒严格单调唯一 ID 防突发截屏覆盖、`reloadFromDisk` 增加 `16MB` 单文件上限防 OOM）。版本递增至 `1.1.125` (`VERSION_CODE=127`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/ScreenOffAfkManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/StaticFrameDetector.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingPositionStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingSkinStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingScreenshotStore.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/overlay/OverlayHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 10:29 (+09:00) — AUD-B38 (v1.1.124)
- **【优先级】** P1 视觉校准持久化与图色/多尺度安全边界加固
- **【改动摘要】** 加固 `DisplayCalibrationCoordinator`（`.tmp` 原子落盘、失败清理与 `Timber.w` 观测、新增对称 `cleanupOrphanTemps()` 并在 `clearHistory` 同步清理）、`ColorSyntaxHelper`（修复 `+12345`/`-12345` 误解析为十六进制颜色并钳制生成片段容差）、`MultiScalePlanHelper`（修复 `NaN`/`Infinity` 缩放区间导致 `coerceIn` 崩溃并防范尺寸溢出）及 `MultiColorVerifier`（增加 `32MB` 输入与 `16M` 像素上限防像素炸弹 OOM、单调时钟耗时统计）。版本递增至 `1.1.124` (`VERSION_CODE=126`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/DisplayCalibrationCoordinator.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/ColorSyntaxHelper.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/MultiScalePlanHelper.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/MultiColorVerifier.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/vision/VisionHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 10:18 (+09:00) — AUD-B37 (v1.1.123)
- **【优先级】** P1 Root 截屏有界容错与 Shizuku 取消透传防误降级加固
- **【改动摘要】** 加固 `RootRawScreencapDecoder`/`RootScreencapEngine`（校验 `RGB_565` 展开后 `64MB` RGBA 预算、钳制熔断/探活阈值、隔离 `onModeTransition` 回调异常防丢帧）、`RootMoonClickerService`（有界 `ThreadPoolExecutor(16)` 与 `64MB` 子进程分块上限读防 OOM、强杀后有限等待防僵尸进程、`applyWmResolution` 范围校验与非有限坐标拦截）及 `ShizukuManager`（`withService` 区分外部取消与超时避免误触发故障降级、`connect` 透传取消防误清活跃引用、`stopUserService` 对称复位 `_isBinding`）。版本递增至 `1.1.123` (`VERSION_CODE=125`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/RootRawScreencapDecoder.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/RootMoonClickerService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/shizuku/ShizukuManager.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/RootAndShizukuHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 08:21 (+09:00) — AUD-B36 (v1.1.122)
- **【优先级】** P1 截屏帧泵、帧池与无障碍通道并发容错加固
- **【改动摘要】** 加固 `LocalDisplayFramePump`（拦截 `NaN`/`Infinity` 帧率并钳制最小间隔、`putIfAbsent` 原子去重与 `DeadObjectException` 死 Binder 回滚、单调时钟 `nanoTime` 防壁钟回拨冻结、新增 `activeSinkCount` 与 `Timber.w` 观测）、`BoundedFramePool`（按入池字节精确扣减防外部回收导致预算永久泄漏、负数参数钳制与释放异常观测）、`AccessibilityHealthMonitor`（修复包名前缀边界误匹配与异常日志）及 `AccessibilityMoonClickerService`（隔离 `rootInActiveWindow` 异常、非有限坐标校验与 `Timber.w` 观测）。版本递增至 `1.1.122` (`VERSION_CODE=124`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/LocalDisplayFramePump.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/BitmapFramePool.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/AccessibilityHealthMonitor.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/AccessibilityMoonClickerService.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/FramePumpAndAccessibilityHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 07:22 (+09:00) — AUD-B35 (v1.1.121)
- **【优先级】** P1 音量键急停防抖与脚本会话生命周期稳定性加固
- **【改动摘要】** 加固 `VolumeKeyEmergencyStopper`（修复壁钟回拨导致急停被误拦截、钳制负数防抖、新增对称 `reset()` 与 `fromStorageId` 规范化）及 `ScriptSession`（`physicalMirrorHeldForScript` 升级为 `AtomicBoolean`+CAS、`pause`/`resume`/`togglePauseAll` 幂等防重复钩子、`stop`/`stopAll`/`stopAndAwait` 对称日志与单引擎异常隔离、`openFullscreen` 后台启动异常隔离、`observeRunCompletion` `try/finally` 保障显示校准注销、`preflightDisplay`/`launchRun` 透传 `CancellationException`、`openIntentUri` 拦截空白/控制字符）。版本递增至 `1.1.121` (`VERSION_CODE=123`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/VolumeKeyEmergencyStopper.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSessionAndStopperHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 06:33 (+09:00) — AUD-B34 (v1.1.120)
- **【优先级】** P1 温控保护、通知隔离与系统广播稳定性加固
- **【改动摘要】** 加固 `BatteryThermalGuard`（新增 `safeOverheatTempC` 对齐摘要与健康体检阈值、修复自动暂停期间低电量/过热原因演变未更新 `autoPausedReason` 缺陷、修复 `0.0°C` 识别与 `fromRawExtras` 越界电量钳制）、`ScriptStatusNotifier`（引入线程安全 `ScriptNotificationIdAllocator` 环形分配与槽位回收隔离各通知 ID 区间、补齐 `cancelAllRunning`/`cancelProtectionAlert` 与异常隔离）、`SystemHealthService`（重抛 `CancellationException` 与 `Timber.w` 日志）及 `ScriptScheduleReceiver`（隔离广播启动异常防崩溃）。版本递增至 `1.1.120` (`VERSION_CODE=122`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/BatteryThermalGuard.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/ScriptStatusNotifier.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/permission/SystemHealthService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptScheduleReceiver.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/notification/BatteryThermalAndNotifierHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-26 05:37 (+09:00) — AUD-B33 (v1.1.119)
- **【优先级】** P1 远程订阅安全与可靠性加固
- **【改动摘要】** 加固 `ScriptSubscriptionManager` 与 `DownloadPayloadVerifier`：引入 `stateLock` 消除订阅配置并发竞态并对称清理 `script_subscriptions.json.tmp`；全链路强制 `requireHttpUrl` 拦截 manifest/Atom 危险协议与 CRLF 注入；`defaultHttpFetcher` 升级 `64MB` 头/流有界读取与 `4KB` 错误体截断；修复 `importFromUrl`/`fetchWithDefaultFeedFallback` 吞没 `CancellationException` 问题并补齐 Atom 订阅增量跳过与 diff 汇总；`DownloadPayloadVerifier.verifyPayload` 新增体积上限与 `sha256:` 前缀规范化。版本递增至 `1.1.119` (`VERSION_CODE=121`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSubscriptionManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/AtomicScriptTransaction.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSubscriptionHardeningTest.kt`
  - `version.properties`
  - `AUDIT_BACKLOG.md`
  - `AI_OPTIMIZE_LOG.md`

### 2026-12-21 22:28 (+09:00)
- **【时间】** 2026-12-21 22:28 (+09:00)
- **【优先级】** P0 稳定性与防崩溃
- **【改动摘要】** 修复 `MoonClickerAccessibilityService.captureScreenBitmap()` 在主线程（`mainExecutor`）执行 `HardwareBuffer` 到 `ARGB_8888` 软件 `Bitmap` 拷贝导致的卡顿/ANR 与死锁风险；引入专用后台单线程 `screenshotExecutor`（在 `onDestroy()` 中 `shutdownNow()` 释放），并增加 `abandoned` 原子标记，在 `latch.await` 超时或线程中断时跳过拷贝并安全回收已生成的 `Bitmap` 与底层 `hw` 对象，彻底消除超时场景下的 OOM 内存泄漏。版本号递增至 `1.1.5` (`VERSION_CODE=7`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/MoonClickerAccessibilityService.kt`
  - `version.properties`
- **【验证结果】**
  - `assembleDebug` 编译通过（含 `arm64-v8a` / `x86` / `x86_64` 原生库）。
  - `:engine:testDebugUnitTest`、`:hidden-api-contract:testDebugUnitTest` 全部通过；`:app:testDebugUnitTest` 200/210 通过（10 项失败为既有 `ScriptSessionTest` 的 `ClassCastException`，与本次改动无关）。
- **【遗留/下一步建议】**
  - **P0**：修复 `LocalDisplayFramePump` 启停竞态条件（旧工作线程退出时 `running.set(false)` 可能误杀新启动线程）以及 `Bitmap.Config.HARDWARE` 拷贝失败回退导致软件 `Canvas` 抛异常问题。
  - **P0**：修复 `RootMoonClickerService.captureScreenBitmap()` 中 `proc.inputStream.readBytes()` 在 `waitFor` 之前无限阻塞的超时失效风险。
  - **P0**：修复既有单元测试 `ScriptSessionTest` 的 `ClassCastException`。
  - **P1**：优化 `LocalDisplayFramePump` 与 `FloatingScreenshotStore` 的内存复用与截屏帧率。

### 2026-12-21 23:30 (+09:00)
- **【时间】** 2026-12-21 23:30 (+09:00)
- **【优先级】** P0 稳定性与防崩溃
- **【改动摘要】** 修复 `LocalDisplayFramePump` 帧泵线程启停竞态条件：引入 `workerLock` 与单调递增的 `workerGeneration` 代数编号，防止旧线程退出时误停新启动的工作线程，并在退出瞬间检测到新 `sink` 挂载时自动补启；修复 `Bitmap.Config.HARDWARE` 拷贝失败时回退原硬件 Bitmap 导致软件 `Canvas.drawBitmap()` 崩溃及泄漏问题，并补充 `lockCanvas` 判空保护与回归单元测试。版本号递增至 `1.1.6` (`VERSION_CODE=8`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/LocalDisplayFramePump.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/LocalDisplayFramePumpTest.kt`
  - `version.properties`
- **【验证结果】**
  - `assembleDebug` 编译通过，新增 `LocalDisplayFramePumpTest` 及 `:engine:testDebugUnitTest` 全部通过。
- **【遗留/下一步建议】**
  - **P0**：修复 `RootMoonClickerService.captureScreenBitmap()` 中 `proc.inputStream.readBytes()` 在 `waitFor` 之前无限阻塞的超时失效风险。
  - **P0**：修复既有单元测试 `ScriptSessionTest` 的 `ClassCastException`。
  - **P1**：优化 `LocalDisplayFramePump` 与 `FloatingScreenshotStore` 的内存复用与截屏帧率。

### 2026-12-22 00:29 (+09:00)
- **【时间】** 2026-12-22 00:29 (+09:00)
- **【优先级】** P0 稳定性与防崩溃（含每日凌晨 APK 构建上传）
- **【改动摘要】** 修复 `RootMoonClickerService.captureScreenBitmap()` 与 `runSu()` 中同步调用 `inputStream.readBytes()/readText()` 在 `waitFor` 之前无限阻塞导致超时机制失效与僵尸进程问题；新增守护线程池 `processReaderExecutor` 与 `readProcessBytesWithTimeout()` 工具方法，异步排空 stdout 并在超时或中断时立即 `destroyForcibly()` 强杀子进程；同时将 `screencap -p` 的 stderr 重定向至 `/dev/null` 防止管道写满死锁或污染 PNG 字节流，并补充子进程超时中断回归单测。版本号递增至 `1.1.7` (`VERSION_CODE=9`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/RootMoonClickerService.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/RootMoonClickerServiceTest.kt`
  - `version.properties`
- **【验证结果】**
  - `assembleDebug` 编译通过，新增 `RootMoonClickerServiceTest`、`LocalDisplayFramePumpTest` 及 `:engine:testDebugUnitTest` 全部通过。
  - 已执行每日凌晨 APK 构建并上传 `arm64-v8a`、`x86` Debug APK 及 `v1.1.7` 源码包至谷歌云盘 `xq` 目录（因沙盒 `/working_dir` 磁盘空间不足，Release 原生链接受限，已改传已签名的 Debug APK）。
- **【遗留/下一步建议】**
  - **P0**：修复既有单元测试 `ScriptSessionTest` 的 `ClassCastException`。
  - **P1**：优化 `LocalDisplayFramePump` 与 `FloatingScreenshotStore` 的内存复用与截屏帧率。
  - **P2**：补全 Lua 实用 API（如随机偏移防检测点击、多点找色 `findMultiColor` 等）。

### 2026-12-22 02:37 (+09:00)
- **【时间】** 2026-12-22 02:37 (+09:00)
- **【优先级】** P0 稳定性与防崩溃
- **【改动摘要】** 修复 `FloatingControlService.captureForMcp()` 中的三处稳定性隐患：将 `screenshotStore.record()` 的 PNG 写盘与旧文件清理移至 `Dispatchers.IO` 消除主线程磁盘 I/O 卡顿/ANR；引入 `isCapturing` 防连点重入保护并用 `try/finally` 确保异常或取消时必定恢复悬浮窗可见状态；优化 `removeOverlay()` 在主线程同步调用 `removeViewImmediate()` 避免服务销毁后触发 `WindowLeaked`。版本号递增至 `1.1.8` (`VERSION_CODE=10`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `version.properties`
- **【验证结果】**
  - `assembleDebug`（`arm64-v8a`）、`:app:testDebugUnitTest`（`backend.*`）及 `:engine:testDebugUnitTest` 全部通过。
- **【遗留/下一步建议】**
  - **P0**：修复既有单元测试 `ScriptSessionTest` 的 `ClassCastException`。
  - **P1**：优化 `LocalDisplayFramePump` 与 `FloatingScreenshotStore` 的内存复用与截屏帧率。
  - **P2**：补全 Lua 实用 API（如随机偏移防检测点击、多点找色 `findMultiColor` 等）。

## v1.1.9 (VERSION_CODE=11) - 2026-12-22
- **皮卡鱼原生 UCI 引擎集成**：交叉编译 `arm64-v8a` 版 `libpikafish.so`（`-DNNUE_EMBEDDING_OFF`，独立外置 `pikafish.nnue`），新增 `UciEngineManager` 多实例进程池与 Lua `uci.info` / `uci.start` / `uci.bestmove` / `uci.command` / `uci.stop` API。
- **自动截图能力**：新增 Lua `screen.save(path?, roi?)` 与设置页后台定时自动截图开关及间隔配置（3s/5s/10s/30s/60s）。
- **脚本定时运行**：新增 `ScriptScheduler` + `ScriptScheduleReceiver`，支持每日固定时间与间隔循环自动触发，在脚本详情页可直接配置。
- **脚本编辑与变量规则**：升级 `ScriptDetailScreen`，新增 `ScriptVariableRule`（支持 `-- @var` 规则注释与顶层简单变量自动识别、范围/选项/开关/文本可视化修改与校验写回）以及内嵌源码编辑保存。
- **脚本精灵风格悬浮球 & 快捷键 & UI 调整**：重构 `FloatingControlService` 为脚本精灵风格矢量悬浮球，支持拖动自动贴边吸附、闲置半透明、切换脚本、启动/暂停/停止与熄屏挂机（移除悬浮截屏按钮）；支持音量减快捷键快速停止脚本（兼容 Shizuku/Root/无障碍）；移除设置页分辨率切换栏；关于页及更新栏加入二次开发说明、Q群 `399688980`（点击复制）及「版本更新：暂未发布正式版」。

### 2026-12-22 03:36 (+09:00)
- **【时间】** 2026-12-22 03:36 (+09:00)
- **【优先级】** P0 稳定性与防崩溃
- **【改动摘要】** 修复 `ScriptSession.resolveDisplay()` 在虚拟显示不可用回退至实体屏（`displayId == 0`）时仍调用 `setDisplayKeyboardEnabled(0, false)` 导致误禁用本机系统输入法的隐患；同步修复既有单元测试 `ScriptSessionTest` 中未 mock `emulatorAdaptMode`/`workMode` `StateFlow` 引发的 10 项 `ClassCastException` 并补充实体屏回退不改输入法断言。版本号递增至 `1.1.10` (`VERSION_CODE=12`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSessionTest.kt`
  - `version.properties`
- **【验证结果】**
  - `:app:testDebugUnitTest`（全量 100% 通过）、`:engine:testDebugUnitTest` 与 `:app:assembleDebug` 全部编译通过。
- **【遗留/下一步建议】**
  - **P1**：优化 `VisionMatcher.cpp` 多点找色与 `FloatingScreenshotStore` 内存复用。
  - **P2**：补全 Lua 随机偏移防检测点击与贝塞尔曲线滑动 API。

## 2026-12-21 v1.1.11（功能新增：默认仓库订阅弹窗下载 + 皮卡鱼权重一键下载）
- **优先级**：用户定制需求（P1）
- **改动摘要**：
  1. `ScriptSubscriptionManager` 首次启动默认预置 `https://github.com/1hwsawf/luaegg` 订阅，新增 `listGitHubZipFiles()` 扫描仓库内所有 `.zip` 压缩包，同时支持仓库直连同步 `.zip`。
  2. `ScriptsViewModel` / `ScriptsScreen` 在点击订阅“更新”时，若仓库含 `.zip` 文件则自动弹出文件选择框（如 `xq.zip`），点击即可下载并导入脚本。
  3. 新增 `PikafishNnueManager` 与设置页 `PikafishSettingsSection`（样式对齐“文字识别”区块），支持一键从 `1hwsawf/luaegg` Releases 下载 `pikafish.nnue` 至 `pikafish/pikafish.nnue`，带实时进度条、取消与卸载。
- **修改文件**：`ScriptSubscriptionManager.kt`, `ScriptsViewModel.kt`, `ScriptsScreen.kt`, `PikafishNnueManager.kt`, `PikafishSettingsSection.kt`, `SettingsScreen.kt`, `version.properties`
- **验证结果**：`:app:testDebugUnitTest`、`:engine:testDebugUnitTest`、`:app:assembleRelease`（arm64-v8a R8 签名包）全部通过。

## 2026-12-21 v1.1.12（界面微调：版本更新对齐与关于页 Q 群跳转链接）
- **优先级**：用户界面微调（P3）
- **改动摘要**：
  1. `SettingsScreen` 中「版本更新」行补齐 `horizontal = 16.dp, vertical = 12.dp` 内边距，与下方「关于」「开发者选项」严格对齐；副标题精简为 `暂未发布正式版`，不再重复显示 Q 群号。
  2. `AboutScreen` 中「交流 Q 群」点击改为直接跳转官方加群链接，并增加页面垂直滚动支持。
- **修改文件**：`SettingsScreen.kt`, `AboutScreen.kt`, `version.properties`
- **验证结果**：`:app:testDebugUnitTest`、`:app:assembleRelease`（arm64-v8a R8 签名包）全部通过。

## 2026-12-22 04:35 (+09:00) v1.1.13 [M2-1] 拟人化防检测触控引擎 + 每日自动发版
- **所属里程碑**：M2-1 实战级 Lua 自动化生态（初始化 `AI_ROADMAP.md` 18 项演进路线图）
- **核心新增/重构内容**：
  1. 新增 Native C++ 拟人化触控模块 `HumanTouch.h/.cpp`：实现二维截断高斯分布点击偏移、按压时长随机抖动、抬起微漂移，以及带 Smoothstep S 型加减速与法线微抖的三阶贝塞尔曲线滑动轨迹生成器。
  2. 在 `LuaBindings.cpp` 注册 3 个向后兼容的新原生 API：`input.human_tap(x, y, radius_or_opts?)`、`input.human_swipe(x1, y1, x2, y2, durationMs?, opts?)` 与 `input.bezier_points(x1, y1, x2, y2, opts?)`。
  3. 完成 2026-12-22 每日自动发版：`AutoLua_20261222_v1.1.13-arm64-v8a.apk`（arm64-v8a R8 签名包，分卷上传至谷歌云盘 `xq` 目录）。
- **修改文件清单**：`AI_ROADMAP.md`, `engine/src/main/cpp/HumanTouch.h`, `engine/src/main/cpp/HumanTouch.cpp`, `engine/src/main/cpp/CMakeLists.txt`, `engine/src/main/cpp/LuaBindings.cpp`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：C++ 1900 次数学断言测试、`:engine:testDebugUnitTest`、`:app:testDebugUnitTest`、`:app:assembleDebug`、`:app:assembleRelease` 全部通过。
- **下一轮接力计划**：推进 **M2-2 本地持久化 KV 存储扩展 (`data.*`)**，补齐 `data.get` / `data.remove` / `data.keys` / `data.clear`。

## 2026-12-22 04:40 (+09:00) v1.1.13 [P0修复 + M2-1] 修复 uci/http cjson 桥接根因 + 拟人化触控引擎 + 每日发版
- **所属里程碑**：P0 线上报错紧急修复 + M2-1 实战级 Lua 自动化生态（初始化 `AI_ROADMAP.md`）
- **核心新增/重构内容**：
  1. **P0 修复**：`LuaBindings.cpp` 中 `encodeHeadersTableToJson`、`invokeHostHttp`、`invokeHostUci` 原通过 `lua_getglobal(L, "cjson")` 获取模块，但 `LuaEngine.cpp` 以 `glb = 0` 仅将 `cjson` 加载到 `package.loaded`，导致 `uci.info()`/`uci.start()`/`http.*` 必然返回 `uci bridge error`；现统一改为从 `LUA_LOADED_TABLE` 读取 `cjson`（保留 `_G.cjson` 兜底），彻底修复内置皮卡鱼引擎检测与调用。
  2. **M2-1**：新增 Native C++ 拟人化触控模块 `HumanTouch.h/.cpp` 及 `input.human_tap`、`input.human_swipe`、`input.bezier_points` 三个原生 Lua API。
  3. **每日自动发版**：构建签名 `AutoLua_20261222_v1.1.13-arm64-v8a.apk` 并分卷上传至谷歌云盘 `xq`。
- **修改文件清单**：`AI_ROADMAP.md`, `engine/src/main/cpp/HumanTouch.h`, `engine/src/main/cpp/HumanTouch.cpp`, `engine/src/main/cpp/CMakeLists.txt`, `engine/src/main/cpp/LuaBindings.cpp`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：C++ 数学断言测试、`:engine:testDebugUnitTest`、`:app:testDebugUnitTest`（216/216 全部通过）、`:app:assembleDebug`、`:app:assembleRelease` 全部通过。
- **下一轮接力计划**：推进 **M2-2 本地持久化 KV 存储扩展 (`data.*`)**。

## 2026-12-22 04:55 (+09:00) v1.1.14 [P0修复] 修复皮卡鱼首次 bestmove 超时 6000ms 与进程退出诊断
- **改动摘要**：
  1. `UciEngineManager` 启动阶段新增 `position startpos` + `go nodes 1` 预热（超时 25s），提前完成 48 MB ZSTD `pikafish.nnue` 解压，避免实战首步因解压耗时触发 6000ms 超时。
  2. `readerThread` 退出时写入 `EOF_SENTINEL`，`readUntilPrefix` 立即感知引擎进程退出并返回最后 4 行引擎真实输出与退出码，不再盲等超时。
  3. 配套优化 `engine.lua`（`threads=2`, `hash=32`, `movetime=800`, `timeout_ms=15000`，仅在进程真正退出时重建句柄）。
- **修改文件**：`engine/src/main/java/com/xaxaxax/moonclicker/uci/UciEngineManager.kt`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`:engine:testDebugUnitTest`、`:app:testDebugUnitTest`、`:app:assembleRelease` 全部通过。

## 2026-12-22（用户反馈修复 · v1.1.15）
- **所属里程碑**：P0 稳定性与皮卡鱼本地引擎兼容修复
- **核心新增/重构内容**：
  - 修复内置 `libpikafish.so`（基于 `official-pikafish/Pikafish` master 编译）加载 `1hwsawf/luaegg` 旧版权重报 `The network file ... was not loaded successfully` 退出的问题。
  - 将 `PikafishNnueManager.DEFAULT_NNUE_RELEASE_URL` 切换为官方兼容权重源 `https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue`（50,308,806 bytes）。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/core/PikafishNnueManager.kt`
  - `version.properties`（`VERSION_CODE=17`, `VERSION_NAME=1.1.15`）
  - `AI_OPTIMIZE_LOG.md`
- **发版结果**：`AutoLua_20261222_v1.1.15-arm64-v8a.apk`（已签名 + 5MB 分卷 `.001`/`.002`）与 `MoonClicker-xq-v1.1.15-src.zip` 上传至 Google Drive `xq` 目录。
- **下一轮接力计划**：继续按 `AI_ROADMAP.md` 推进 `M2-2 本地持久化 KV 存储扩展 (data.*)`。

## 2026-12-22（用户需求迭代 · v1.1.16）
- **所属里程碑**：M3 交互与配置体验优化
- **核心新增/重构内容**：
  - **脚本变量支持删除**：在 `ScriptVariableRule` 新增 `remove()` 及 `apply(..., removedNames)`，支持删除带 `-- @var` 规则注释及自动识别的顶层变量声明；在 `ScriptDetailScreen` 卡片操作栏新增删除按钮与二次确认弹窗，同步写回 `main.lua` 并补充单元测试。
  - **设置页重构为分类二级菜单**：将原单页长列表拆分为「运行模式与权限」「悬浮窗与挂机」「扩展组件与引擎」「通用与显示」四个二级子页面，首页仅展示分类入口与实时状态摘要及系统/关于入口。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptVariableRule.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerNavigation.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerNavGraph.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsScreen.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptVariableRuleTest.kt`
  - `version.properties`（`VERSION_CODE=18`, `VERSION_NAME=1.1.16`）
  - `AI_OPTIMIZE_LOG.md`
- **发版结果**：`AutoLua_20261222_v1.1.16-arm64-v8a.apk`（5MB 分卷 `.001`/`.002`）与 `MoonClicker-xq-v1.1.16-src.zip` 上传至 Google Drive `xq` 目录。

### [2026-12-22] v1.1.17 (VERSION_CODE=19) — 01极简磨砂多屏悬浮窗、静止检测截图、Cronjob定时与Shizuku导航键防抢焦点优化
- **核心新增/重构内容**：
  1. **01 极简磨砂折叠胶囊悬浮窗**：默认收起态为极简磨砂胶囊（不展示画面），点击后展开卡片；顶部支持多虚拟屏切换（`屏1 | 屏2 | 屏3`），中部实时预览所选虚拟屏画面，底部极简四键（运行/暂停/停止/隐藏，单击隐藏收起回胶囊、长按关闭悬浮窗）。
  2. **画面静止检测自动截图**：新增 `StaticFrameDetector`，当画面静止超过设定秒数时自动保存截图（画面再次变化后重新计时），设置页提供「静止触发时间（2~60秒）」与「画面静止检测阈值（1%~20%）」双参数调节。
  3. **移除熄屏挂机（AFK）**：从悬浮窗与设置页移除熄屏挂机入口与控制项。
  4. **Cronjob 语法定时任务**：`ScriptScheduler` 新增 5 段标准 Unix Cron 表达式解析器（`分 时 日 月 周`），支持实时校验、下次触发时间预览与常用预设，完全向后兼容既有每日/间隔任务。
  5. **Shizuku 虚拟屏三大金刚键防抢焦点优化**：`VirtualDisplayLifecycle` 在 Android 14+ 为虚拟屏启用 `VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED`；`InputInjector` 将 `wakeDisplayGroupIfOwned` 节流至每 3 秒最多一次并补全键盘事件 `SOURCE_KEYBOARD`；悬浮窗移除 `FLAG_LAYOUT_IN_SCREEN` 并避让导航栏区域。
- **修改文件清单**：
  - `engine/src/main/java/com/xaxaxax/moonclicker/service/VirtualDisplayLifecycle.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/service/InputInjector.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/StaticFrameDetector.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptScheduler.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/AppSettings.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/settings/SettingsViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/settings/SettingsScreen.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptVariableRuleTest.kt`
  - `version.properties`
- **验证与构建**：`:engine:testDebugUnitTest`、`:app:testDebugUnitTest` 全部通过；已签名构建 `AutoLua_20261222_v1.1.17-arm64-v8a.apk`。

### [2026-12-22 06:12] M2-2 本地持久化 KV 存储扩展 (`data.*`) · v1.1.18 (VERSION_CODE=20)
- **所属里程碑**：M2 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 新增纯 Kotlin 零依赖原子落盘 KV 存储 `ScriptKvStore`（`.tmp` -> `.json` 原子替换、损坏 JSON 自动恢复、路径穿越防护），默认按脚本目录隔离（`<scriptDir>/.moonclicker_kv.json`），支持传入自定义 `namespace` 实现跨脚本共享存储。
  - 在 C++ JNI 桥接与 `LuaBindings` 完整扩展 `data.*` 模块：完全向后兼容既有 `data.set(key, val)` 的实时 `_sharedData` 语义，并新增持久化读写 `data.get(key [, default [, ns]])`、`data.remove(key [, ns])`、`data.has(key [, ns])`、`data.keys([ns])`、`data.all([ns])`、`data.clear([ns])`，原生支持 string / number / boolean / table 无损序列化。
  - 补充 `ScriptKvStoreTest` 覆盖重启恢复、命名空间隔离、路径穿越防护、全操作分发协议与损坏自愈场景。
- **修改文件清单**：
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptKvStore.kt`（新增）
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ScriptEngine.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ReplSession.kt`
  - `engine/src/main/cpp/ScriptRuntime.h`
  - `engine/src/main/cpp/ScriptRuntime.cpp`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `engine/src/test/java/com/xaxaxax/moonclicker/script/ScriptKvStoreTest.kt`（新增）
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:testDebugUnitTest` 全部通过；`:app:assembleDebug`（含 arm64-v8a NDK 编译）0 错误通过。
- **下一轮接力计划**：推进 `M2-4 剪贴板与设备状态增强 (device.*)` 或 `M2-5 Lua 脚本异常精准堆栈定位`。

### [2026-12-22 06:26] M2-5 Lua 脚本异常精准堆栈定位 · v1.1.19 (VERSION_CODE=21)
- **所属里程碑**：M2 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 重构 C++ `ScriptRuntime.cpp` 的 `traceback()` 与 `luaL_loadfile` 错误报告：遍历 `lua_getstack` 还原完整未截断的脚本相对路径与精确行号，自动读取出错文件前后 3 行源码上下文并用 `>>` 标记报错行，同时输出精简调用栈（兼容 REPL 原始回退）。
  - 在 `ScriptEngine.onEvent` 将 `EngineEventType.ERROR` 诊断同步写入 `_logLines` 实时日志流。
  - 新增 `LuaErrorDiagnostic` / `LuaErrorFormatter` 及单元测试，并在 `ScriptDetailScreen` 落地等宽字体异常诊断卡片（高亮报错行 + 调用栈 + 一键复制报错）。
- **修改文件清单**：
  - `engine/src/main/cpp/ScriptRuntime.h`
  - `engine/src/main/cpp/ScriptRuntime.cpp`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ScriptEngine.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/LuaErrorDiagnostic.kt`（新增）
  - `engine/src/test/java/com/xaxaxax/moonclicker/script/LuaErrorDiagnosticTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:testDebugUnitTest` 全部通过；`:app:assembleDebug`（含 arm64-v8a NDK 编译）0 错误通过。
- **下一轮接力计划**：推进 `M2-4 剪贴板与设备状态增强 (device.*)`。

### [2026-12-22 07:52] M2-4 剪贴板与设备状态增强 (`device.*`) · v1.1.20 (VERSION_CODE=22)
- **所属里程碑**：M2 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 新增 `DeviceBridge` 设备能力桥接类：剪贴板读写自动切回主线程 `Handler` 同步执行防后台 Looper 崩溃；支持电池电量/充电态/温度/电压读取、物理屏幕真实宽高/密度/DPI 查询、Android O+/S+ 自定义时长与振幅震动以及设备型号/SDK/ABI 信息查询。
  - 在 C++ JNI (`ScriptRuntime`) 与 `LuaBindings` 扩展 `device.*` 模块，在 100% 兼容原有 `device.notify` 与 `device.open_uri` 的前提下新增 `device.get_clipboard`、`device.set_clipboard`、`device.battery`、`device.screen_size`、`device.vibrate`、`device.info`。
  - 补充 `VIBRATE` 权限声明及 `DeviceBridgeTest` 单元测试。
- **修改文件清单**：
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/DeviceBridge.kt`（新增）
  - `engine/src/test/java/com/xaxaxax/moonclicker/script/DeviceBridgeTest.kt`（新增）
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ScriptEngine.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ReplSession.kt`
  - `engine/src/main/cpp/ScriptRuntime.h`
  - `engine/src/main/cpp/ScriptRuntime.cpp`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `app/src/main/AndroidManifest.xml`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:testDebugUnitTest` 全部通过；`:app:assembleDebug`（含 arm64-v8a NDK 编译）0 错误通过。
- **下一轮接力计划**：推进 `M2-6 多点找色快捷封装与色差工具` 或 `M1-1 多点找色与区域找图 SIMD/ROI 步长加速`。

### [2026-12-22 08:22] M1-1 多点找色与区域找图 SIMD/ROI 步长加速 · v1.1.21 (VERSION_CODE=23)
- **所属里程碑**：M1 核心引擎与性能跃迁
- **核心新增/重构内容**：
  - **零拷贝帧快照 + 三槽复用缓冲池**：重构 `VisionMatcher::onFrame` 与 `snapshot()`，通过 `refcount == 1` 槽位复用与锁外拷贝，让 `snapshot()` 从每次 10MB 深拷贝降至 O(1) 零拷贝引用返回，高频 `get_color` / `match_colors` / `find_multi_color` 消除巨量 memcpy 与锁竞争。
  - **区域找图 ROI 预裁剪**：在 `VisionMatcher::matchEach` 中对带 ROI 的模板匹配先裁剪 ROI 再执行 `cv::resize` 与 `cv::cvtColor`，避免对整张全屏影格做无效缩放与灰度转换。
  - **ARM64 NEON SIMD 多点找色加速**：预编译 `PreparedColor` 无分支区间与 `PreparedOffset` 字节偏移表；在 ARM64 RGBA 4 通道步长 1 场景下启用 NEON `vld4q_u8` 一次向量化筛选 16 个像素，未命中整批跳过，大幅降低 CPU 占用。
- **修改文件清单**：
  - `engine/src/main/cpp/VisionMatcher.h`
  - `engine/src/main/cpp/VisionMatcher.cpp`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:testDebugUnitTest` 全部通过；`:app:assembleDebug`（含 arm64-v8a NEON C++ 编译）0 错误通过。
- **下一轮接力计划**：推进 `M4-2 全局未捕获异常崩溃日志持久化` 或 `M3-4 脚本详情页日志导出与快速分享`。

### [2026-12-22 10:00] M4-2 全局未捕获异常崩溃日志持久化 · v1.1.22 (VERSION_CODE=24)
- **所属里程碑**：M4 极致稳定性与防杀
- **核心新增/重构内容**：
  - 新增 `CrashLogManager`，在 `MoonClickerApplication.onCreate()` 挂载全局 `UncaughtExceptionHandler`，自动将崩溃时间戳、App 版本、设备型号/Android API/ABI、线程名与完整堆栈原子落盘至 `files/crash_logs/`，按最新 20 份自动滚动清理并防范路径穿越。
  - 在 `AboutViewModel` 与 `AboutScreen` 新增「崩溃日志（本地持久化）」入口与弹窗查看器，支持查看日志列表、等宽字体阅读完整堆栈、一键复制与一键清空。
  - 新增 `CrashLogManagerTest` 覆盖落盘格式、倒序列表、滚动清理与路径穿越拦截。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/core/CrashLogManager.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/core/CrashLogManagerTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/about/AboutViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/about/AboutScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M3-4 脚本详情页日志导出与快速分享` 或 `M3-3 一键权限体检与保活引导页`。

### [2026-12-22 11:09] M3-4 脚本详情页日志导出与快速分享 · v1.1.23 (VERSION_CODE=25)
- **所属里程碑**：M3 交互与调试生产力升级
- **核心新增/重构内容**：
  - 在 `ScriptSession` 新增按脚本隔离的 500 行带时间戳环形日志缓冲区（`logHistory` / `logsOf(scriptId)` / `clearLogs(scriptId)`），持久化保留最近一次运行输出。
  - 新增 `ScriptLogExporter`，实现日志结构化导出、大小写不敏感关键词过滤与原子落盘至 `files/script_logs/`（自动按最新 30 份滚动清理），并补充 `ScriptLogExporterTest` 单元测试。
  - 在 `ScriptDetailViewModel` 与 `ScriptDetailScreen` 新增运行日志控制台区域，支持实时浏览、关键词筛选、等宽显示、一键复制、导出本地文件、调用 Android 系统 `ACTION_SEND` 快速分享以及一键清空。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptLogExporter.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptLogExporterTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest`（含 `ScriptLogExporterTest`）与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M3-3 一键权限体检与保活引导页` 或 `M2-6 多点找色快捷封装与色差工具`。

### [2026-12-22 12:46] M3-3 一键权限体检与保活引导页 · v1.1.24 (VERSION_CODE=26)
- **所属里程碑**：M3 交互与调试生产力升级
- **核心新增/重构内容**：
  - 新增 `KeepAliveHealthChecker` 权限体检与保活诊断引擎：基于当前工作模式（Shizuku / Root / 无障碍）汇总注入通道、悬浮窗权限、通知权限、电池优化白名单与厂商后台自启动/防杀策略，计算 0~100 健康评分、风险等级与缺失修复项，并提供一键直达系统设置页与小米/华为/OPPO/vivo/三星/一加等主流厂商保活指引。
  - 新增 `HealthCheckViewModel` 与 `HealthCheckScreen`，支持下拉/点击一键复检、生命期返回前台自动刷新、可视化健康仪表盘卡片、逐项状态徽章与一键修复跳转。
  - 在 `AndroidManifest.xml` 声明 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，并在 `MoonClickerNavigation`、`MoonClickerNavGraph`、`SettingsScreen` 接入「一键权限体检与保活引导」独立页面路由与入口；补充 `KeepAliveHealthCheckerTest` 单元测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/permission/KeepAliveHealthChecker.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/permission/KeepAliveHealthCheckerTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/permission/HealthCheckViewModel.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/permission/HealthCheckScreen.kt`（新增）
  - `app/src/main/AndroidManifest.xml`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerNavigation.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerNavGraph.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest`（全部 226 项通过，含 `KeepAliveHealthCheckerTest`）与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M2-6 多点找色快捷封装与色差工具` 或 `M4-3 无障碍服务断连监听与友好恢复提示`。

### [2026-12-22 13:16] 全面扩充 56 项演进路线图并实现 M7-1 Gradle 动态多 ABI 构建 · v1.1.26 (VERSION_CODE=28)
- **所属里程碑**：M7 Workbench 联调、跨架构构建与工程质量
- **核心新增/重构内容**：
  - 将 56 项全量架构与功能演进清单按 P0/P1/P2 优先级整合并入 `AI_ROADMAP.md`（覆盖 M1~M8 共 8 大里程碑），供每小时自动演进循环按序推进。
  - 在 `app/build.gradle.kts` 与 `engine/build.gradle.kts` 实现 `-Pabi=...` 动态多 ABI 构建参数（默认保持 `arm64-v8a`，支持 `-Pabi=x86` 或 `-Pabi=arm64-v8a,x86` 一键切换，无需再手动修改构建脚本）。
- **修改文件清单**：
  - `AI_ROADMAP.md`
  - `app/build.gradle.kts`
  - `engine/build.gradle.kts`
  - `version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:assembleDebug` 默认 `arm64-v8a` 验证 0 错误通过。
- **下一轮接力计划**：按 `AI_ROADMAP.md` 中 P0 优先级依次推进 `M1-2 截屏帧缓冲复用池`、`M2-2 Lua 引擎死循环毫秒级强杀增强`、`M3-6 color.* 多点找色快捷封装` 等高价值垂直切片。

### [2026-12-22 15:10] M3-6 多点找色快捷封装与色差工具 (`color.*`) · v1.1.27 (VERSION_CODE=29)
- **所属里程碑**：M3 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 新增 C++ 颜色解析与色差引擎 `ColorUtils.h/.cpp`：支持 `#RRGGBB`、`0xRRGGBB`、`RRGGBB`、偏色语法 `0xRRGGBB-0xDRDGDB` 及大漠/按键精灵风格多点偏移字串（`dx|dy|0xRRGGBB,dx2|dy2|#RRGGBB-#101010|tol`），内置最大通道差、欧式距离、相似度与 RGB→HSV 转换。
  - 在 `LuaBindings.cpp` 升级 `readColorPointList` 无缝兼容字符串语法（100% 保持既有 `vision.*` 表语法兼容），并新增全局 `color.*` 模块（`get`、`rgb`、`hex`、`hsv`、`diff`、`similar`、`parse_points`、`match`、`find`、`find_all`、`wait`、`wait_match`）。
  - 新增 Kotlin 侧 `ColorSyntaxHelper` 与 `ColorSyntaxHelperTest`，提供同构解析器与多点找色 Lua 代码片段生成能力（为后续悬浮窗取色器 `M4-4` 复用）。
- **修改文件清单**：
  - `engine/src/main/cpp/ColorUtils.h`（新增）
  - `engine/src/main/cpp/ColorUtils.cpp`（新增）
  - `engine/src/main/cpp/CMakeLists.txt`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/ColorSyntaxHelper.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/vision/ColorSyntaxHelperTest.kt`（新增）
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest`（含 `ColorSyntaxHelperTest`）与 `:app:assembleDebug`（含 C++ `arm64-v8a` 编译）均 0 错误通过。
- **下一轮接力计划**：推进 `M1-2 截屏帧缓冲复用池` 或 `M2-2 Lua 引擎死循环毫秒级强杀增强`。

### [2026-12-22 15:42] M1-2 截屏帧缓冲复用池与内存预算管控 · v1.1.28 (VERSION_CODE=30)
- **所属里程碑**：M1 核心视觉引擎与性能跃迁
- **核心新增/重构内容**：
  - 新增 `BoundedFramePool<T>` 与 `BitmapFramePool`（按最大槽位数与最大字节预算执行 LRU 淘汰、不可复用/超预算对象自动回收及运行命中率统计）。
  - `LocalDisplayFramePump` 支持接入 `BitmapFramePool` 归还帧缓冲并在 `shutdown()` 自动清空，同时复用 `Rect` 消除每帧绘制临时对象分配；`RootMoonClickerService` 接入 `inBitmap` 零分配 PNG 解码与分辨率变化安全回退。
  - `DisplayScreenshot` 接入 `BitmapFramePool` 并合并裁边与等比缩放为单次 `Canvas.drawBitmap` 绘制（消除中间 `cropped` Bitmap 分配）。
  - `FloatingScreenshotStore` 新增 8MB 内存字节预算淘汰机制、`memoryBytes()` 与 `clearMemoryCache()`，并补充 `BitmapFramePoolTest` 与 `FloatingScreenshotStoreTest`。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/BitmapFramePool.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/LocalDisplayFramePump.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/RootMoonClickerService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/DisplayScreenshot.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingScreenshotStore.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/BitmapFramePoolTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/overlay/FloatingScreenshotStoreTest.kt`（新增）
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M2-2 Lua 引擎死循环毫秒级强杀增强` 或 `M2-3 Root 常驻交互式 Shell 通道复用`。

### [2026-12-22 16:43] M2-2 Lua 引擎死循环毫秒级强杀与统一取消令牌 · v1.1.29 (VERSION_CODE=31)
- **所属里程碑**：M2 注入通道与底层架构稳定性
- **核心新增/重构内容**：
  - 新增 `ScriptCancellationToken` 统一取消令牌，并在 `ScriptHost` 中登记在途 `HttpURLConnection` 断连回调与 UCI 引擎停止动作；`ScriptEngine.stop()` 在 `nativeStop` 阻塞 `luaThread.join()` 前先触发 `host.cancelActiveCalls()`，将长超时 HTTP/UCI 阻塞的停止耗时从最高 120s 降至毫秒级。
  - 在 `ScriptRuntime` 将常规 `lua_sethook` 计数粒度收紧至 256 指令，并在 `stop()` 瞬间利用 Lua 5.5 原子 `hookmask` 将活跃 `lua_State` 钩子重设为 `count=1` 实现紧密死循环次条指令强杀；同时为 `on_stop()` 收尾阶段新增 `cleanupStopHook` 2000ms 看门狗，彻底杜绝收尾死循环卡死停止流程。
  - 在 `LuaBindings.cpp` 的 `http` / `uci` 宿主调用前后增加 `isRunning()` 校验，取消后立即抛出停止信号；补充 `ScriptCancellationTokenTest` 单元测试。
- **修改文件清单**：
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptCancellationToken.kt`（新增）
  - `engine/src/test/java/com/xaxaxax/moonclicker/script/ScriptCancellationTokenTest.kt`（新增）
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/engine/ScriptEngine.kt`
  - `engine/src/main/cpp/ScriptRuntime.h`
  - `engine/src/main/cpp/ScriptRuntime.cpp`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:testDebugUnitTest`、`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M2-3 Root 常驻交互式 Shell 通道复用` 或 `M4-5 音量键快捷急停/暂停脚本`。

### [2026-12-22 18:01] M2-3 Root 常驻交互式 Shell 通道复用 · v1.1.30 (VERSION_CODE=32)
- **所属里程碑**：M2 注入通道与底层架构稳定性
- **核心新增/重构内容**：
  - 新增 `PersistentShellSession`，通过持久化交互式 Shell 与每命令唯一哨兵帧（`__MC_EOF_<seq>_<uuid>__:<code>`）提取完整输出与真实退出码，支持超时强杀并自动重建会话，避免管道污染与卡死。
  - 重构 `RootMoonClickerService.runSu()` 优先复用共享常驻 `su` 会话（异常时自动回退单次 `su -c`），并在 `destroy()` 时安全关闭常驻进程，大幅降低 Root 模式下点击、滑动、按键与 `uiautomator` 调用延迟。
  - 新增 `PersistentShellSessionTest` 真实 `/bin/sh` 集成单测，验证同 PID 复用、多行输出、非零退出码与超时自愈重建。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/PersistentShellSession.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/PersistentShellSessionTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/RootMoonClickerService.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M4-5 音量键快捷急停/暂停脚本` 或 `M1-3 多分辨率自适应缩放找图 (find_image_multi_scale)`。

### [2026-12-22 19:04] M4-5 全模式音量下键快捷急停/暂停控制 · v1.1.31 (VERSION_CODE=33)
- **所属里程碑**：M4 悬浮窗交互与真机调试生产力
- **核心新增/重构内容**：
  - 新增 `VolumeKeyShortcutAction`（急停脚本 / 暂停与继续 / 关闭）与 `VolumeKeyEmergencyStopper`（内置 600ms 双通道防抖与音量下降判定）。
  - 在 `MoonClickerApplication` 同时接入无障碍 `onKeyEvent` 与系统 `android.media.VOLUME_CHANGED_ACTION` 广播监听，实现 Shizuku / Root / 无障碍三模式全覆盖，且不发生重复触发。
  - 在 `AppSettings` 持久化配置，并在设置页「悬浮窗与挂机」分类下新增 Material 3 三档 `FilterChip` 切换卡片；补充 `VolumeKeyEmergencyStopperTest` 单元测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/VolumeKeyEmergencyStopper.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/overlay/VolumeKeyEmergencyStopperTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/core/AppSettings.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M1-3 多分辨率自适应缩放找图 (find_image_multi_scale)` 或 `M8-2 前台保活通知与异常自恢复强化`。

### [2026-12-22 20:25] M1-3 多分辨率自适应缩放找图 (find_image_multi_scale) · v1.1.32 (VERSION_CODE=34)
- **所属里程碑**：M1 底层视觉与截屏引擎性能突破
- **核心新增/重构内容**：
  - 在 `VisionMatcher` 新增 `MultiScaleRequest` 与 `findImageMultiScale(...)`，支持按「上次命中缓存比例 → 基准分辨率（`base_width`/`base_height`）锚点及 ±5% 微调 → 显式 `scales` 列表或居中由内向外多尺度扫描」三级优先级自适应缩放模板，并支持 ROI 预裁剪、灰度加速与高置信度（`>= max(threshold, 0.94)`）提前终止。
  - 在 `VisionHit` 新增 `matchedScale` 字段，并在 `LuaBindings.cpp` 暴露 `vision.find_image_multi_scale` 与 `vision.wait_image_multi_scale`（兼容字符串简写与完整配置表，命中结果附带 `matched_scale`）。
  - 新增 Kotlin 同构尺度调度器 `MultiScalePlanHelper` 与 `MultiScalePlanHelperTest`（5 项单元测试覆盖缓存优先、锚点推算、居中展开、去重过滤与尺寸越界保护）。
- **修改文件清单**：
  - `engine/src/main/cpp/VisionMatcher.h`
  - `engine/src/main/cpp/VisionMatcher.cpp`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/MultiScalePlanHelper.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/vision/MultiScalePlanHelperTest.kt`（新增）
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:buildCMakeDebug[arm64-v8a]`、`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M8-2 前台保活通知与异常自恢复强化`。

### [2026-12-22 20:35] M8-2 前台保活通知交互强化与低电量/过热自动保护 · v1.1.33 (VERSION_CODE=35)
- **所属里程碑**：M8 极致稳定性、保活与安全
- **核心新增/重构内容**：
  - 升级 `ScriptStatusNotifier` 与 `ScriptNotificationReceiver`：常驻通知支持动态切换「暂停 / 继续」与「停止」按钮，汇总通知新增「全部急停」快捷操作，并在 `ScriptSession` 中实时同步暂停状态到通知栏；新增 `showProtectionAlert` 保护提醒通道。
  - 新增 `BatteryThermalGuard` 状态机与 `ACTION_BATTERY_CHANGED` 全局监听（接入 `MoonClickerApplication`）：未充电低电量或电池过热时自动暂停脚本并推送提醒，恢复至回差安全区间（+5% 电量或接通充电、温度回落 3°C）后自动继续运行，且不干扰用户手动暂停。
  - 在 `AppSettings`、`SettingsViewModel` 与 `SettingsScreen` 新增「低电量与过热自动保护」开关及阈值快捷档位（10%/15%/20%/30%、42°C/45°C/48°C/50°C）；新增 `BatteryThermalGuardTest` 6 项单元测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/BatteryThermalGuard.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/notification/BatteryThermalGuardTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/ScriptStatusNotifier.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/ScriptNotificationReceiver.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/AppSettings.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/setting/SettingsScreen.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M2-1 无障碍服务断连监听与友好恢复提示`。

### [2026-12-22 22:15] M2-1 无障碍服务断连监听与主页/悬浮窗友好恢复引导 · v1.1.34 (VERSION_CODE=36)
- **所属里程碑**：M2 注入通道与底层架构稳定性
- **核心新增/重构内容**：
  - 新增 `AccessibilityHealthMonitor` 健康状态机与系统设置解析器，精准区分 `CONNECTED`、`NOT_ENABLED`、`DISCONNECTED_ZOMBIE`（系统开关仍开但服务被强杀/回收）与 `INTERRUPTED` 四态，并提供一键直达系统无障碍设置入口。
  - 增强 `MoonClickerAccessibilityService` 生命周期追踪（`onServiceConnected` / `onInterrupt` / `onUnbind` / `onDestroy`），暴露 `lifecycleEventFlow`、`wasEverConnected`、`wasInterrupted`、`disconnectCount` 与全局断连回调；在 `MoonClickerApplication` 中接入断连高可见提醒通知。
  - 在 `ScriptsViewModel` 与 `ScriptsScreen` 顶部接入响应式 `AccessibilityRecoveryBanner` 恢复卡片（仅无障碍模式未连接时展示），并在 `FloatingControlService` 悬浮胶囊中增加红色断连警示点与展开卡片「⚠ 无障碍已断连 · 点此恢复」一键跳转条；补充 `AccessibilityHealthMonitorTest` 7 项单元测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/AccessibilityHealthMonitor.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/AccessibilityHealthMonitorTest.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/MoonClickerAccessibilityService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scripts/ScriptsViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scripts/ScriptsScreen.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M3-7 中文与 Emoji 文本输入增强 (input.type)`。

### [2026-12-22 22:55] M3-7 中文与 Emoji 文本输入增强 (input.type) · v1.1.35 (VERSION_CODE=37)
- **所属里程碑**：M3 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 在 `LuaBindings.cpp`、`ScriptRuntime.h/.cpp` 新增 `input.type(text [, clear_or_opts])` API，通过原始 UTF-8 `byte[]` 跨 JNI 传递（彻底避免 JNI Modified UTF-8 破坏 4-byte Emoji），支持 `{ clear = true, restore_clipboard = true, submit = false }` 配置，并 100% 保持既有 `input.text` 向后兼容。
  - 新增 `UnicodeTextInputHelper` 三级自适应输入引擎并接入 `ScriptHost` 与 `DeviceBridge`：① 实体屏优先走无障碍焦点 `ACTION_SET_TEXT`（智能忽略提示占位字且不污染剪贴板）；② 纯可印 ASCII 无清空时直走硬件键事件；③ 通用剪贴板 + `KEYCODE_PASTE` / `Ctrl+V` 降级通道（支持全选清空、回车提交与自动恢复原剪贴板），全面兼容 Shizuku / Root / 虚拟屏与无障碍模式。
  - 在 `MoonClickerAccessibilityService` 新增 `setFocusedInputText` 与 `KEYCODE_PASTE` 节点粘贴支持并在 `MoonClickerApplication` 完成钩子装配；补充 `UnicodeTextInputHelperTest` 6 项单元测试。
- **修改文件清单**：
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/UnicodeTextInputHelper.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/script/UnicodeTextInputHelperTest.kt`（新增）
  - `engine/src/main/cpp/ScriptRuntime.h`
  - `engine/src/main/cpp/ScriptRuntime.cpp`
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/DeviceBridge.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/MoonClickerAccessibilityService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:buildCMakeDebug[arm64-v8a]`、`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M3-5 无障碍节点链式查询与超时等待 (node.*)`。

### [2026-12-22 23:38] M3-5 无障碍节点链式查询与超时等待 (node.*) · v1.1.36 (VERSION_CODE=38)
- **所属里程碑**：M3 实战级 Lua 自动化生态
- **核心新增/重构内容**：
  - 新增 `engine/src/main/cpp/NodeModule.h` 并在 `LuaBindings.cpp` 注册全局 `node` 模块（与既有 `ui.*` 100% 兼容并行）：支持不可变流式链式选择器（`text` / `textContains` / `textMatches` / `desc` / `descContains` / `id` / `idContains` / `className` / `packageName` / `clickable` / `enabled` / `checked` / `boundsInside` / `depth` / `index`），支持 `findOne`、`findAll`、`exists`、`count`、`waitFor`、`waitGone` 与一键 `:click(timeout_ms)`。
  - 返回的节点对象完整保留原始坐标与属性，并内置 `bounds()`、`center()`、`click(opts)`（支持拟人点击）、`longClick()`、`setText()`（自动联动 `input.type` 支持中文/Emoji）、`parent()`、`clickableParent()`、`child()` 与子树 `findOne`/`findAll`。
  - 新增 Kotlin 同构节点树解析与查询器 `NodeSelectorHelper` 及 `NodeSelectorHelperTest` 单元测试。
- **修改文件清单**：
  - `engine/src/main/cpp/NodeModule.h`（新增）
  - `engine/src/main/cpp/LuaBindings.cpp`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/NodeSelectorHelper.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/script/NodeSelectorHelperTest.kt`（新增）
  - `version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **验证与构建**：`:engine:buildCMakeDebug[arm64-v8a]`、`:app:testDebugUnitTest` 与 `:app:assembleDebug` 均 0 错误通过。
- **下一轮接力计划**：推进 `M2-0 注入通道故障自动降级与无感恢复`（跨过午夜 00:00 后同步执行每日自动发版上传至 Google Drive `xq` 目录）。

## [2026-12-22 23:59] 五大防冲突治理方案全面落地与首批核心缺口清零 (v1.1.37)
- **所属里程碑**：AUD-A1 / AUD-B1 / AUD-B2 / AUD-C1 + 五大防冲突治理体系
- **核心新增/重构内容**：
  1. **全生命周期闭环（AUD-A1）**：`ScriptScheduler` 与详情页 UI 补齐定时停止 Cron、单次最长运行时长自动停止、多闹钟最早唤醒聚合及 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 重启恢复。
  2. **UI/Lua/MCP 三端对齐（AUD-B1 / AUD-B2）**：新增 `ScriptAssetRepository`（`script://<scriptId>/<path>` + `templates.json` ROI + `SafePath` 防穿越），在 `WorkbenchMcpRoutes` 开放 `list_script_assets`、`get_script_asset`、`get_script_schedule`、`set_script_schedule`、`remove_script_schedule`。
  3. **默认自动落盘日志底座（AUD-C1）**：新增 `PersistentLogStore`，打通 `ScriptSession`、`ScriptScheduler`、详情页与 MCP `script_logs`（支持跨重启回溯与关键词过滤）。
  4. **防冲突治理与存量清零优先**：建立 `AUDIT_BACKLOG.md`、`AI_QUALITY_GATES.md`、更新 `AI_ROADMAP.md` 裁决规则并同步更新“升级lua”每小时定时任务提示词（P0 存量缺口 100% 优先）。
  5. **自动化门禁与契约测试**：新增 `scripts/verify_gates.sh` 及 4 组端到端契约测试（`PersistentLogStoreTest`、`ScriptAssetRepositoryTest`、`ScriptSchedulerSymmetryTest`、`WorkbenchMcpParityContractTest`）。
- **验证结果**：`scripts/verify_gates.sh` 全量 276 项单元测试与 `:app:assembleDebug` 全部通过。
- **下一轮接力计划**：优先清零 `AUDIT_BACKLOG.md` 下一个 P0 缺口（AUD-A2 注入通道故障自动降级与无感恢复 / AUD-B3 MCP 脚本变量读写对齐）。
## [2026-12-23 01:48] AUD-B3 [P0] MCP 脚本配置变量读写与删除对齐 (v1.1.38)
- **所属里程碑**：`AUDIT_BACKLOG.md` AUD-B3 [P0]（UI / Lua / MCP 三端能力对齐）
- **核心新增/重构内容**：
  1. 新增 `ScriptVariableRepository` 统一解析、校验、写入与删除脚本内 `-- @var` 及顶层简单配置变量，并落盘记录变量变更审计日志至 `PersistentLogStore`。
  2. 重构 `ScriptDetailViewModel` 与 `ScriptStore` 复用同一套变量仓库逻辑，消除 UI 端与服务端的双份解析漂移。
  3. 在 `WorkbenchMcpRoutes` 与 `WorkbenchServer` 对外注册 `get_script_variables`、`set_script_variable`、`remove_script_variable` 三个 MCP 工具，实现读/写/删全生命周期对称。
  4. 新增 `ScriptVariableRepositoryTest` 契约测试，并在 `WorkbenchMcpParityContractTest` 与 `WorkbenchMcpRoutesTest` 补充三端对齐与异常边界断言。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptVariableRepository.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptVariableRepositoryTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutesTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh`（静态占位检查 + `:app:testDebugUnitTest` + `:app:assembleDebug`）全部通过。
- **下一轮接力计划**：清零下一个 `[P0]` 存量缺口 **AUD-A2 注入通道故障自动降级与无感恢复**（或 **AUD-D1 定时任务并发冲突策略补全**）。
- **每日发版结果（2026-12-23）**：已构建签名 `arm64-v8a` Release APK `AutoLua_20261223.apk`（7.42 MB），分 4 卷上传至 Google Drive `xq` 目录（part01~part04），同步输出完整压缩包 `AutoLua_20261223_v1.1.38_arm64-release_apk.zip`。

## 2026-12-23 04:28 (+09:00) — v1.1.39 (VERSION_CODE=41)
- **本轮目标**：清零 `[P0]` 存量缺口 **AUD-A2 注入通道故障自动降级与无感恢复**（同步关闭 `AI_ROADMAP.md` **M2-0 [P0]**）。
- **核心改动**：
  1. 新增 `ChannelFailoverController`，实现 Shizuku / Root / 无障碍通道健康心跳探测（`startHeartbeat`/`stopHeartbeat` 生命周期对称）、原地重连优先、确定性故障降级链（`SHIZUKU -> ROOT -> ACCESSIBILITY`）、首选通道恢复后自动无感回切，并将所有切换/恢复事件落盘至 `PersistentLogStore`（`_system_channel`）。
  2. 在 `ShizukuManager` 与 `CoreModule` 接入 `ChannelFailoverController` 与 `_activeModeOverride`（降级不污染用户首选设置），在 `BinderDeadListener`、`onServiceDisconnected` 及 `withService` 异常时自动触发探测恢复并执行一次无感重试，随租约计数自动启停心跳。
  3. 在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 暴露 `ChannelHealthController` 及 `get_channel_health` / `recover_channel` MCP 工具，实现 UI/底层通道/MCP 三端健康状态查询、手动/自动恢复与持久化日志回溯。
  4. 新增 `ChannelFailoverControllerTest`（5 组单测）并在 `WorkbenchMcpParityContractTest` 补充 MCP 降级/回切/日志落盘端到端契约测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/backend/ChannelFailoverController.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/di/CoreModule.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/shizuku/ShizukuManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/backend/ChannelFailoverControllerTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest`（285/285）全量通过；`:app:assembleDebug`（复用已编译原生库）打包通过。
- **下一轮接力计划**：清零最后一个 `[P0]` 存量缺口 **AUD-D1 定时任务并发冲突策略补全**。

## 2026-12-23 04:55 (+09:00) — v1.1.40 (VERSION_CODE=42)
- **本轮目标**：清零最后一项 `[P0]` 存量缺口 **AUD-D1 定时任务并发冲突策略补全**（至此 `AUDIT_BACKLOG.md` 全部 `[P0]` 项 100% 清零）。
- **核心改动**：
  1. 新增 `ScheduleConflictCoordinator` 与 `ScheduleConflictPolicy`（`SKIP` / `RESTART` / `QUEUE`），统一处理 `AlreadyRunning` 与 `DisplayBusy` 两类并发冲突：支持跳过并落盘告警、停止冲突脚本后重启、排队并在后续心跳自动重试及超时自动取消，所有事件均落盘至 `PersistentLogStore`。
  2. 在 `ScriptScheduler` 扩展 `conflictPolicy`、`queuedAtMs`、`queueTimeoutMinutes` 持久化字段（100% 向后兼容旧 JSON），以协程防重入方式异步分发定时启动与排队重试，并在开机恢复与策略切换时清理陈旧排队态。
  3. 在 `ScriptDetailViewModel`、`ScriptDetailScreen` 与 `WorkbenchMcpRoutes`（`set_script_schedule` / `get_script_schedule`）三端对齐并发策略配置、排队状态展示与非法策略参数校验。
  4. 新增 `ScheduleConflictCoordinatorTest`（5 组契约单测）并在 `WorkbenchMcpParityContractTest` 补充 `conflictPolicy` 端到端校验。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScheduleConflictCoordinator.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptScheduler.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScheduleConflictCoordinatorTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest`（全量 290 项）与 `:app:assembleDebug` 全部通过。
- **下一轮接力计划**：进入 P1 存量缺口清零阶段（80% P1 / 20% 新特性），优先推进 **AUD-A3 [P1] 虚拟屏生命周期清理与孤儿显示回收**。

## 2026-12-23 05:25 (+09:00) — v1.1.41 (VERSION_CODE=43)
- **本轮目标**：推进 P1 存量缺口 **AUD-A3 [P1] 虚拟屏生命周期清理与孤儿显示回收**。
- **核心改动**：
  1. 新增 `VirtualDisplayReclaimer` 与原子持久化租约存储 `FileDisplayLeaseStore`（`filesDir/display_leases.json`），对称记录/释放虚拟屏与物理屏镜像租约；支持注册活跃脚本显示器提供者以防误杀在跑任务，回收结果及异常边界统一落盘至 `PersistentLogStore`（`_system_display`）。
  2. 在 `CoreModule` 注入 `@Singleton VirtualDisplayReclaimer`；在 `ScriptSession` 启动时自动触发孤儿显示回收（仅清理崩溃/强杀遗留的持久化租约，不误伤手动创建的空闲虚拟屏），并在脚本启停全链路对称登记/释放虚拟屏与物理屏镜像租约。
  3. 在 `DisplaysViewModel` / `DisplaysScreen` 对齐人工销毁释放租约并新增顶栏「回收孤儿屏」一键回收入口与 Toast 反馈；在 `WorkbenchServer` / `WorkbenchMcpRoutes` 新增 `inspect_orphan_displays` 与 `reclaim_orphan_displays` MCP 工具（返回孤儿/活跃/已追踪租约及持久化日志）。
  4. 新增 `VirtualDisplayReclaimerTest`（3 组契约单测：崩溃重启自动回收、活跃脚本保护、销毁失败容错与落盘）并在 `WorkbenchMcpParityContractTest` 补齐 MCP 端到端契约测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/shizuku/VirtualDisplayReclaimer.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/di/CoreModule.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/displays/DisplaysViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/displays/DisplaysScreen.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/shizuku/VirtualDisplayReclaimerTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSessionTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest` 与 `:app:assembleDebug`（复用已编译原生库）全部通过。
- **下一轮接力计划**：继续 P1 存量缺口清零，推进 **AUD-A4 [P1] 脚本订阅更新失败回滚与断点校验**。

## 2026-12-23 07:03 (+09:00) — v1.1.42 (VERSION_CODE=44)
- **本轮目标**：推进 P1 存量缺口 **AUD-A4 [P1] 脚本订阅更新失败回滚与断点校验**。
- **核心改动**：
  1. 新增 `AtomicScriptTransaction` 与 `DownloadPayloadVerifier`：支持 HTTP `Content-Length` 截断拦截、GitHub Tree 字节长度与 Manifest `sha256` 摘要校验、`.lua` 空文件/二进制 NUL/HTML 错误页拦截、覆盖前备份与事务日志 `.sub-tx-*.json` 落盘、切换失败自动回滚及启动时崩溃中断恢复。
  2. 将 `ScriptArchive.moveToDestination` 与 `ScriptSubscriptionManager`（文件夹脚本 / 单 `.lua` / `.zip` / Manifest 清单）统一收口至原子事务提交，并接入 `PersistentLogStore`（`_system_subscription` 与单脚本回滚日志），配置保存改为 `.tmp` 原子替换且 100% 向后兼容旧 JSON。
  3. 在 `ScriptsViewModel` 透出失败回滚数量提示；在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 暴露 `list_subscriptions` 与 `sync_subscription` MCP 工具，返回订阅状态、回滚列表、错误信息与持久化日志。
  4. 新增 `ScriptSubscriptionRollbackTest`（5 组契约单测：截断下载、SHA-256 失配、损坏 ZIP/HTML 拦截、切换中断原子回滚、强杀重启事务恢复）并在 `WorkbenchMcpParityContractTest` 补齐 MCP 端到端测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/AtomicScriptTransaction.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptArchive.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSubscriptionManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scripts/ScriptsViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSubscriptionRollbackTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest` 与 `:app:assembleDebug`（复用已编译原生库）全部通过。
- **下一轮接力计划**：继续 P1 存量缺口清零，推进 **AUD-A5 [P1] 悬浮窗服务与全屏镜像双向状态同步**。

## 2026-12-23 07:48 (+09:00) — v1.1.43 (VERSION_CODE=45)
- **本轮目标**：推进 P1 存量缺口 **AUD-A5 [P1] 悬浮窗服务与全屏镜像双向状态同步**（至此 A 类生命周期与状态对称性 P0/P1 缺口全部清零）。
- **核心改动**：
  1. 新增 `OverlayMirrorCoordinator` 双向状态协调器：统一维护悬浮窗服务运行/展开态、全屏镜像 `displayId` 与熄屏挂机黑屏遮罩状态，强制执行进入全屏自动撤黑屏+隐悬浮窗、全屏期间禁止开黑屏、悬浮窗暂停/停止/音量减急停/关闭服务自动撤黑屏、旧 `displayId` 延迟退出不覆盖新目标等不变式，所有状态切换落盘至 `PersistentLogStore`（`_system_overlay`）。
  2. 升级 `ScreenOffAfkManager` 接入 `OverlayMirrorCoordinator` 撤销回调，并引入单调递增 `sessionToken` 修复快速 `start() -> stop()` 异步 `addView` 竞态，彻底杜绝残留黑屏遮罩。
  3. 在 `FloatingControlService`、`FullscreenDisplayViewModel` 与 `FullscreenDisplayActivity` 完成全生命周期双向同步；在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 暴露 `get_overlay_state` 与 `clear_black_overlay` 应急清屏 MCP 工具。
  4. 新增 `OverlayMirrorCoordinatorTest`（5 组状态机契约单测）并在 `WorkbenchMcpParityContractTest` 补齐 MCP 端到端契约测试。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/OverlayMirrorCoordinator.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/ScreenOffAfkManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/displaydetail/FullscreenDisplayViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/displaydetail/FullscreenDisplayActivity.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/overlay/OverlayMirrorCoordinatorTest.kt`（新增）
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest`（306/306 全量重跑）与 `:app:assembleDebug`（复用已编译原生库）全部通过。
- **下一轮接力计划**：推进 B 类三端能力对齐 P1 缺口 **AUD-B4 [P1] MCP 模板裁剪与写入能力对齐**。

## 2026-12-23 09:07 (+09:00) — v1.1.44 (VERSION_CODE=46)
- **本轮目标**：推进 P1 存量缺口 **AUD-B4 [P1] MCP 模板裁剪与写入能力对齐**。
- **核心改动**：
  1. 新增 `PngCropper`：将整屏 PNG 按逻辑坐标 ROI 与缩放比例精准映射并裁切为模板 PNG（Android 运行时走 `BitmapFactory`，JVM 单测环境自动回退至 `ImageIO`，拦截越界 ROI）。
  2. 在 `ScriptAssetRepository` 统一收口 `writeTemplate`（支持 `overwrite=false` 冲突保护与 `overwrite=true` 原子覆盖、`SafePath` 路径防穿越及 ROI/大小校验）与 `deleteTemplate`（同步清理图片与 `templates.json`）。
  3. 在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 注册对称 MCP 工具 `save_script_template`、`crop_script_template`、`delete_script_template`，写删操作均同步广播 `ScriptFileChange` 通知 VS Code 客户端并落盘 `PersistentLogStore`。
  4. 扩展 `ScriptAssetRepositoryTest`、`WorkbenchMcpRoutesTest` 与 `WorkbenchMcpParityContractTest`，覆盖实时裁切、base64 写入、冲突/覆盖、路径防穿越与 URI 删除端到端链路。
- **修改文件清单**：
  - `app/src/main/java/com/xaxaxax/moonclicker/script/PngCropper.kt`（新增）
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptAssetRepository.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptAssetRepositoryTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutesTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
- **验证结果**：静态占位检查通过；`:app:testDebugUnitTest`（309/309）与 `:app:assembleDebug`（复用已编译原生库）全部通过。
- **下一轮接力计划**：继续 P1 存量缺口清零，推进 **AUD-B6 [P1] MCP 注入通道与权限健康状态查询**（或 **AUD-C2 [P1] 脚本运行历史统计与退出原因持久化**）。

### 2026-12-23 09:25 (+09:00)
- **【时间】** 2026-12-23 09:25 (+09:00)
- **【优先级】** AUD-B6 [P1] MCP 注入通道与权限健康状态查询
- **【改动摘要】** 将 `BatteryThermalGuard` 升级为 Hilt 单例并暴露 `stateFlow`/`latestSnapshot` 供全局复用，自动暂停/恢复事件落盘至 `PersistentLogStore`（`_system_health`）；新增统一健康检查服务 `SystemHealthService`、`SystemHealthEvaluator` 与 `SystemHealthFormatter`，聚合工作模式、Shizuku/Root/无障碍通道、权限体检分及电量温控保护状态并输出可执行性结论与阻塞项；在 `WorkbenchServer` / `WorkbenchMcpRoutes` 暴露 `get_health_status` MCP 工具（支持 `refresh` 重探、`text`/`json` 双格式及持久化日志附带）。版本号递增至 `1.1.45` (`VERSION_CODE=47`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/notification/BatteryThermalGuard.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/MoonClickerApplication.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/permission/SystemHealthService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/permission/SystemHealthEvaluatorTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - 治理文档与静态占位检查通过；`:app:testDebugUnitTest`（315/315 全量通过）与 `:app:assembleDebug` 全部通过。
- **【遗留/下一步建议】**
  - **P1**：推进 `AUD-C2 [P1]` 脚本运行历史统计与退出原因持久化（记录开始/结束时间、耗时、触发来源与退出原因，UI 与 MCP 统一可查）。

### 2026-12-23 10:56 (+09:00)
- **【时间】** 2026-12-23 10:56 (+09:00)
- **【优先级】** AUD-C2 [P1] 脚本运行历史统计与退出原因持久化（同步关闭 M5-3）
- **【改动摘要】** 新增 `ScriptRunHistoryStore`（原子落盘 `<files>/script_run_history/<safeId>.json`，上限 200 条滚动保留，启动自愈收敛遗留 `RUNNING` 为 `APP_INTERRUPTED`）与 `ScriptRunHistoryFormatter`；在 `ScriptSession`、`ScriptScheduler`、`FloatingControlService`、`WorkbenchServer` 全链路接入触发来源（手动/定时/MCP/悬浮窗/重跑）与退出原因（正常/手动停/定时停/超时/崩溃/启动失败）自动记录；详情页 `ScriptDetailScreen` 新增运行统计与历史卡片（含清空按钮），MCP 新增对称工具 `get_script_run_history`（支持 `exitReason` 过滤与 `text`/`json` 格式）和 `clear_script_run_history`。版本号递增至 `1.1.46` (`VERSION_CODE=48`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptRunHistoryStore.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptScheduler.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/scriptdetail/ScriptDetailScreen.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptRunHistoryStoreTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSessionTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - 治理文档与静态占位检查通过；`:app:testDebugUnitTest`（319/319 全量通过）与 `:app:assembleDebug` 全部通过。
- **【遗留/下一步建议】**
  - **P1**：推进 `AUD-C3 [P1]` 崩溃日志与 Lua 异常报告统一归档与 MCP 可读（打通 `CrashLogManager` 与 `LuaErrorDiagnostic`）。

### 2026-12-23 11:34 (+09:00)
- **【时间】** 2026-12-23 11:34 (+09:00)
- **【优先级】** AUD-C3 [P1] 崩溃日志与 Lua 异常报告统一归档与 MCP 可读
- **【改动摘要】** 扩展 `CrashLogManager` 为 Hilt 单例并新增 `CrashReportKind`（`JVM_CRASH` / `LUA_ERROR`）与 `writeLuaError`（接入 `LuaErrorFormatter` 自动提取定位、前后 3 行源码上下文与调用栈），支持按 `kind`/`scriptId` 过滤及单条安全删除（防路径穿越）；在 `ScriptSession` 引擎报错终态自动归档 Lua 异常报告并交叉记录至 `PersistentLogStore`，关于页 `AboutViewModel` 复用同一单例查看；MCP 新增对称工具 `list_crash_reports`、`get_crash_report`（支持缺省读最新）与 `clear_crash_reports`。版本号递增至 `1.1.47` (`VERSION_CODE=49`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/core/CrashLogManager.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/di/CoreModule.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/ui/about/AboutViewModel.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/core/CrashLogManagerTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptSessionTest.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpParityContractTest.kt`
  - `AUDIT_BACKLOG.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - 治理文档与静态占位检查通过；`:app:testDebugUnitTest`（321/321 全量通过）与 `:app:assembleDebug` 全部通过。
- **【遗留/下一步建议】**
  - **P1**：推进 `AUD-D2 [P1]` Workbench 未配对/Token 失效友好降级与路由回归覆盖（补全 `/scripts`、`/vision`、`/repl`、`/mcp` 在异常输入、路径穿越与空目录时的契约测试）。

### 2026-12-23 — v1.1.48 (AUD-D2 [P1] Workbench 未配对/Token 失效友好降级与路由回归覆盖)
- `WorkbenchServer.kt`：鉴权拦截器升级为结构化 JSON 错误（区分 `NOT_PAIRED`/`TOKEN_MISSING`/`TOKEN_INVALID` 并附带 `paired`/`pairingActive`/`hint` 与 `WWW-Authenticate` 头），新增免鉴权 `GET /auth/status` 探针，鉴权失败与配对事件自动落盘到 `PersistentLogStore`（`_system_workbench`）。
- `WorkbenchVisionRoutes.kt` / `WorkbenchReplRoutes.kt`：修复 `/vision-test` 图像路径穿越漏洞（拦截绝对路径与 `..`/`\` 并收口到 `SafePath.resolve`）、校验正整数 ROI，加固 `/templates` 与 `/repl/open` 的 `scriptId`/模板名校验。
- `WorkbenchRouteResilienceContractTest.kt`：新增未配对/缺 Token/吊销 Token 降级与 `/scripts`/`/vision`/`/repl`/`/mcp` 路径穿越、空目录、异常入参回归契约测试；324/324 单测通过。

### 2026-12-23 13:23 (+09:00) — v1.1.49 (AUD-D3 [P1] 多分辨率/旋转后模板匹配与坐标偏移端到端校验)
- `DisplayCoordinateGeometry.kt`：新增零 Framework 依赖的逻辑几何与坐标一致校验引擎，实现 0°/90°/180°/270° 点与 ROI 严格可逆旋转、跨分辨率 ROI 投影与裁剪、旋转错配自动识别、截图缩放反算与 `vision.*`→`input.*` 零漂移映射。
- `MultiScalePlanHelper.kt`：新增 `buildRotationAwarePlan`，结合基准分辨率/旋转角与目标显示几何生成旋转感知多尺度锚点与投影 ROI。
- `WorkbenchMcpRoutes.kt`：新增 MCP 诊断工具 `verify_display_coordinates`，实时校验显示 ROI/点击坐标边界与旋转错配，异常自动落盘至 `PersistentLogStore`（`_system_vision`）。
- `DisplayCoordinateConsistencyContractTest.kt` / `WorkbenchMcpRoutesTest.kt`：补齐 4 方向旋转、Viewport 镜像触摸、截图缩放反算、多分辨率旋转投影及 MCP 端到端契约测试；329/329 单测与 Debug 构建通过。

## v1.1.50 (2026-12-23) - 用户体验与闭环体验五项重点升级
- **设置页权限整合与一键获取权限**：将「运行模式与权限」中的分散权限入口统一整合至「一键权限获取与保活引导」，主按钮升级为「一键获取权限」顺序引导授权（含 Android 13+ 通知运行时授权弹窗、Shizuku/无障碍/Root、悬浮窗、电池白名单）。
- **悬浮窗与静止截图排版及手机端适配**：将「低电量与过热自动保护」归入独立卡片并修正对齐与间距；将「静止触发时间」与「画面静止检测阈值（1%~50%）」改为 `FlowRow` + `FilterChip` 自适应换行，彻底消除手机窄屏截断。
- **脚本截图路径展示、大图预览与分享**：在脚本详情页模板/截图区块展示确切保存目录并支持一键复制路径，支持点击图片弹出大图预览窗口及通过 `FileProvider` 唤起系统图片分享。
- **脚本日志持久化防丢失**：`ScriptSession.logsOf()` 直接响应式绑定 `PersistentLogStore`（支持 1MB 滚动落盘、重启不丢失），详情页展示日志保存路径并在清空前增加二次确认弹窗。
- **定时任务事件自启动开关**：支持「连接 WiFi 时」「连接蓝牙设备时」「开始充电时」自动启动脚本（`ScriptSchedule` 持久化 + `MoonClickerApplication` / `ScriptScheduleReceiver` 系统事件监听 + UI 开关 + MCP 同步）。

## v1.1.51 (2026-12-23) - 扩展组件与引擎全生命周期管理 + 国内加速镜像与第三方下载源
- **国内加速镜像与第三方下载源**：新增 `DownloadMirrorResolver` 与统一「下载源与国内加速线路」切换（默认优先国内 GitHub 加速镜像自动回退，支持切换「第三方自定义源」与「GitHub 官方直链」），解决国内设备直连 GitHub 无法下载问题。
- **OCR 套件全操作补齐**：支持查看与复制保存目录、配置第三方 ZIP 下载地址、本地 ZIP 侧载导入、导出已安装套件为 ZIP 备份以及二次确认卸载。
- **皮卡鱼象棋引擎权重全操作补齐**：支持查看与复制权重文件路径、配置第三方 `.nnue`/`.zip` 直链下载、本地导入（支持 `.nnue` 或自动解压 `.zip`）、导出备份与二次确认删除。
- **自定义插件与扩展组件模块**：新增 `CustomComponentManager` 与设置页区块，支持 ZIP 压缩包导入（防 Zip-Slip 路径穿越并自动读取 manifest）、URL 在线下载导入（可选国内加速）、单文件导入、查看/复制保存目录、导出 ZIP 备份与彻底删除。

## 2026-12-23 · v1.1.52（版本码 54）— AUD-B5 [P1] 清零：悬浮窗实时日志控制台与实时取色器对齐（同步闭环 M4-3/M4-4）
- **新增 `FloatingDebugToolsController.kt`**：提供 `FloatingLogConsoleController`（复用 `PersistentLogStore` + `ScriptLogExporter`，支持全部/仅错误/调度过滤、暂停滚动冻结快照、导出复制与对称清空）与 `FloatingColorPickerController`（精准处理 `FIT_CENTER` 留白黑边并映射到真实逻辑帧坐标，复用 `ColorSyntaxHelper.formatMultiColorLuaSnippet` 生成标准 `color.find(...)` 多点找色代码）。
- **改造 `FloatingControlService.kt`**：展开卡片新增「画面 / 日志 / 取色」三模式切换栏，日志模式实时订阅 `PersistentLogStore.logUpdates` 并自动暂停画面拉流省电；取色模式点击实时预览帧即可采点、撤销、清空并一键复制 Lua 代码；收起或销毁时严格取消预览与日志协程。
- **契约单测与门禁**：新增 `FloatingDebugToolsControllerTest`，覆盖日志过滤/冻结/对称清空与取色坐标映射/Lua 双向解析；静态占位检查、`:app:testDebugUnitTest` 与 `:app:assembleDebug` 全部通过。`AUDIT_BACKLOG.md` 所有 P0/P1 项至此全部清零。

## 2026-12-23 · v1.1.53（版本码 55）— AUD-A6 [P2] 闭环：模板删除与孤儿图片扫描清理三端对齐
- **底层存储闭环（`TemplateStore` / `ScriptAssetRepository`）**：新增 `scanOrphans` / `cleanupOrphans`（支持 `dryRun` 预览与 `pruneStaleMeta` 失效条目修剪），自动保护 `templates.json` 已登记项及 `.lua` 源码引用的图片，`templates.json` 损坏时拒绝误删并显式报错，路径严格过 `SafePath`。
- **三端能力对齐**：
  - App 详情页（`ScriptDetailViewModel` / `ScriptDetailScreen`）：新增孤儿图片/失效登记提示条、一键清理入口与单张模板/图片安全删除按钮，同步落盘 `PersistentLogStore`。
  - MCP（`WorkbenchMcpRoutes`）：注册 `cleanup_orphan_templates` 工具（默认 `dryRun=true` 预览，`dryRun=false` 执行清理并写入系统日志与文件变更广播）。
  - Workbench HTTP（`WorkbenchVisionRoutes`）：新增 `POST /scripts/{id}/templates/cleanup-orphans` 路由。
- **契约测试与门禁**：新增 `TemplateOrphanCleanupTest` 并同步更新 `WorkbenchMcpRoutesTest`，全部 339 项单测与 `:app:assembleDebug` 通过。

## 2026-12-23 · v1.1.54（版本码 56）— AUD-C4 [P2] 闭环：MCP 调用审计日志与结构化错误码标准化
- **新增 `McpAuditAndErrors.kt`**：定义 `McpErrorCode`（`INVALID_ARGUMENT` / `SECURITY_VIOLATION` / `NOT_FOUND` / `CONFLICT` / `SERVICE_UNAVAILABLE` / `EXECUTION_FAILED` / `INTERNAL_ERROR`）与 `McpErrorClassifier`；新增 `@Singleton McpAuditStore`，将 MCP 关键写操作（启停脚本、修改定时、执行 REPL、模板/变量变更、触控注入等）及全部失败调用落盘至 JSONL（支持滚动裁剪与 `pngBase64`/`token`/`password` 敏感参数脱敏）。
- **接入 `WorkbenchMcpRoutes.kt` & `WorkbenchServer.kt`**：在 `McpTools.call` 统一拦截耗时、错误码与审计落盘，错误响应保留原文本并附带结构化 `errorCode` / `error` 字段；对称开放 MCP `get_mcp_audit_logs` / `clear_mcp_audit_logs` 与 HTTP `GET/DELETE /mcp/audit`。
- **契约单测与门禁**：新增 `McpAuditAndErrorsTest` 覆盖落盘/脱敏/滚动裁剪/重启恢复/标准化错误码与清空对称性，全量单测与 `:app:assembleDebug` 全部通过。

## 2026-12-23 · v1.1.55（版本码 57）— AUD-D4 [P2] 闭环：四道自动化门禁升级与 MCP Schema 契约快照校验（AUDIT_BACKLOG 全量清零）
- **MCP Schema 契约快照与对称性校验（`McpSchemaContractTest.kt` + `docs/mcp-schema-snapshot.json`）**：覆盖全量 42 个已注册 MCP 工具的 JSON Schema 结构完整性、10 组生命周期启停/读写对称对、`McpAuditStore.AUDITED_WRITE_TOOLS` 100% 精确对齐及快照漂移阻断（支持 `UPDATE_MCP_SNAPSHOT=true` 显式更新）。
- **修正审计白名单漂移（`McpAuditAndErrors.kt`）**：将 4 处历史漂移工具名对齐为真实注册名（`recover_channel` / `reclaim_orphan_displays` / `sync_subscription` / `clear_black_overlay`）并补录 `clear_script_run_history`。
- **升级四道门禁脚本（`scripts/verify_gates.sh`）**：拆分为 Gate 1（治理文档/版本号/快照完整性）、Gate 2（静态卫生检查阻断 `TODO()`/`NotImplementedError`/空 `catch`）、Gate 3（MCP Schema 契约 + 342 项全量单测）、Gate 4（`:app:assembleDebug` + 本地 NDK 自动探测）；同步消除 `RootMoonClickerServiceTest` 子进程销毁竞态。`AUDIT_BACKLOG.md` 全部 P0/P1/P2 项至此 100% 清零。

## 2026-12-23 · v1.1.56（版本码 58）— M5-4 [P1] 上线：定时任务充电/Wi-Fi 条件约束、失败自动重试与执行结果通知
- **调度模型与协调器增强（`ScriptScheduler.kt` / `ScheduleConflictCoordinator.kt`）**：`ScriptSchedule` 向下兼容新增 `requireCharging`、`requireWifi`、`maxRetryCount`（0~5）、`retryDelaySeconds`（10~1800s）、`notifyOnResult` 及持久化重试状态（`pendingRetryCount`/`nextRetryAtMs`），接入 `earliestPendingAlarmMs()` 与 `evaluateTick()` 实现精准唤醒重试及重启清理。
- **结果通知与环境检测（`ScriptStatusNotifier.kt` / `ScriptScheduler.kt`）**：新增 `showScheduleResult` 汇报定时启动成功、条件不满足跳过、重试耗尽失败与定时/超时停止，通过 `ACTION_BATTERY_CHANGED` 与 `NetworkCapabilities.TRANSPORT_WIFI` 安全读取设备环境。
- **三端对齐与契约单测**：同步更新 `ScriptDetailViewModel`/`ScriptDetailScreen`（`FlowRow` + `FilterChip` 自适应排版）与 `WorkbenchMcpRoutes`（`set_script_schedule`/`get_script_schedule` 及 `docs/mcp-schema-snapshot.json`），新增 `ScheduleConditionsAndRetryTest`；全部 4 道门禁通过。

## 2026-12-23 · v1.1.57（版本码 59）— M2-6 [P1] 上线：脚本启动前画面与镜像预检及对称租约回滚
- **新增 `DisplayPreflightChecker.kt`**：抽象 `DisplayPreflightPort` / `ServiceDisplayPreflightPort`，启动前依次校验目标显示器存在性（`DISPLAY_NOT_FOUND`）、主屏镜像激活与申请（`MIRROR_UNAVAILABLE`）及 Surface 有效帧尺寸短轮询（`SURFACE_NOT_READY`）；若新申请镜像后 Surface 持续 0x0 立即对称释放镜像，避免租约泄漏与空帧死等。
- **接入 `ScriptSession.kt`**：在 `launchRun` 进入 `ScriptEngine.start` 前执行预检并落盘 `PersistentLogStore`（`PREFLIGHT` 标签）与 `ScriptRunHistoryStore`；同步修复 `DisplayBusy`/`Failed` 分支未释放新建主屏镜像租约的对称缺口；新增无副作用 `preflightDisplay(...)` 供诊断调用。
- **MCP 对齐与契约单测**：在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 注册只读工具 `preflight_display` 并更新 `docs/mcp-schema-snapshot.json`（43 个工具），新增 `DisplayPreflightCheckerTest` 6 项单测；四道门禁全量通过。

## 2026-12-23 · v1.1.58（版本码 60）— M7-4 [P1] 上线：Workbench MCP 在线多点找色验证与远程热推运行闭环
- **新增 `MultiColorVerifier.kt`**：复用 `ColorSyntaxHelper` 解析多点特征串与 `#RRGGBB-#DRDGDB` 偏色，支持 Android `BitmapFactory` 与 JVM `ImageIO` 双解码，提供 ROI 区域扫描、逻辑坐标缩放映射（`logicalWidth`/`logicalHeight`）、每点偏差诊断与可直接粘贴的 `color.find(...)` Lua 片段输出。
- **扩展 `WorkbenchMcpRoutes.kt` 核心工具集（共 46 项）**：
  - `verify_multi_color`（只读）：支持基于实时显示器截图（`displayId`）或离线脚本资源（`script://<scriptId>/<path>`）在线验证多点找色并返回命中坐标与偏移。
  - `read_script_source`（只读）：通过 `SafePath.resolve` 安全读取脚本目录下 UTF-8 源码（默认 `main.lua`，512 KB 上限）。
  - `push_and_run_script`（写操作 + 审计落盘）：原子写入 `main.lua`（新脚本自动补齐含 UUID `uniqueId` 的 `script.json`），触发 `onScriptSourceChanged`、记录 `HOT_PUSH` 持久化日志，并支持运行中热重启（`restartIfRunning=true`）与即时启动（`run=true`）。
- **审计、契约快照与门禁**：将 `push_and_run_script` 纳入 `McpAuditStore.AUDITED_WRITE_TOOLS`（自动截断 `code` 参数），在 `McpSchemaContractTest` 增加 `read_script_source`/`push_and_run_script` 读写对称校验并更新 `docs/mcp-schema-snapshot.json`，新增 `McpVisionAndHotPushTest` 覆盖找色/热推/路径穿越拦截；四道质量门禁全量通过。

## 2026-12-23 · v1.1.59（版本码 61）— M6-4 [P1] 上线：皮卡鱼权重多镜像故障转移、HTTP Range 断点续传与 SHA-256 校验
- **新增 `ResumableMirrorDownloader.kt`（纯 JVM 可测引擎）**：支持多镜像源自动故障转移、`Range` + `If-Range` HTTP 206 断点续传、跨镜像续传、`200 OK` 回退重下、`416` 边界恢复以及流式 SHA-256 完整性校验（不匹配时自动销毁损坏分片并切换下一镜像，绝不覆盖既有有效权重）。
- **升级 `PikafishNnueManager.kt` & `AppSettings.kt`**：接入 `ResumableMirrorDownloader`，取消/断网保留 `.part` 与 `.part.meta.json` 供一键续传并提供对称 `clearPartialDownload()`；新增已安装元信息 `pikafish.nnue.meta.json`、可选期望 SHA-256 配置与主动 `verifyInstalledIntegrity()` 校验，关键事件落盘至 `PersistentLogStore`。
- **升级 `PikafishSettingsSection.kt` & 契约单测**：设置页展示当前镜像线路/续传偏移、断点缓存清理、SHA-256 摘要与一键校验入口及弹窗期望 SHA-256 配置；新增 `PikafishResumableDownloadTest` 9 项真实本地 HTTP 服务端契约单测，四道质量门禁全量通过。

## 2026-12-23 · v1.1.60（版本码 62）— M4-6 [P1] 上线：悬浮窗区域框选截图、模板裁剪保存与 ROI 一键复制
- **扩展 `FloatingDebugToolsController.kt`**：新增 `FloatingPanelMode.REGION_CROP`（「框选」）模式与纯 JVM 可测的 `FloatingRegionCropController`，支持 `FIT_CENTER` 留白黑边钳位与反向拖动框选、逻辑分辨率到高清位图裁剪区换算（`computeBitmapCropForLogicalRoi`）、标准 Lua ROI 表及与 Native `lua_vision_find` 对齐的 `vision.find(...)` 代码片段生成，并统一经 `ScriptAssetRepository.writeTemplate` 落盘 PNG 与 `templates.json`（UI / Lua `script://` / MCP 三端同步）。
- **升级 `FloatingControlService.kt`**：在预览区叠加 `CropSelectionOverlayView`（选区外暗化遮罩 + 青色边框与四角标线），框选模式下支持直接拖动画面划定选区，优先抓取高清原图裁剪保存模板并记录 `CROP_TEMPLATE` 持久化日志，提供「保存模板 / 复制ROI / 复制Lua / 清空」四键闭环。
- **契约单测与门禁**：在 `FloatingDebugToolsControllerTest` 补齐反向拖动、黑边钳位、高清缩放映射、三端 `script://` 回读与对称删除校验，四道质量门禁全量通过。

## 2026-12-23 · v1.1.61（版本码 63）— M4-7 [P1] 上线：悬浮窗无障碍节点树实时拾取器
- **扩展 `FloatingDebugToolsController.kt`**：新增 `FloatingPanelMode.NODE_PICKER`（「节点」）模式与纯 JVM 可测的 `FloatingNodePickerController`，兼容解析 `MoonClickerAccessibilityService.dumpViewTreeJson()` / `IMoonClickerService.getViewTree()` 标准 JSON，按最小面积与最深层级命中元素，支持向上步进父容器、反向投影 `FIT_CENTER` 预览框坐标，并一键生成与 Native `NodeModule.h` (`node.*`) 完全对齐的链式 Lua 代码（含字符串转义与无属性节点的 `className + boundsInside` 回退）。
- **升级 `FloatingControlService.kt`**：在预览区叠加 `NodeHighlightOverlayView`（琥珀色高亮边框 + 类名徽标），支持无障碍服务与 Shizuku/Root 虚拟屏双源拉取节点树，提供「刷新树 / 父节点 / 复制node / 清空」四键闭环并将复制记录落盘至 `PersistentLogStore`。
- **契约单测与门禁**：在 `FloatingDebugToolsControllerTest` 补齐多层节点树解析、叶节点精准命中、父容器步进、引号转义、`boundsInside` 回退与反向投影校验，四道质量门禁全量通过。

## 2026-12-24 · v1.1.62（版本码 64）— M5-1 [P1] 上线：内置轻量级 Lua 代码编辑器
- **新增 `LuaEditorEngine.kt`（纯 JVM 可测引擎）**：实现 `LuaSyntaxTokenizer`（关键字、MoonClicker 内置 API、单双引号/长方括号串、行/块注释、十六进制/浮点数字与运算符非重叠词法扫描）、`LuaAutoIndent`（回车继承缩进 + `then`/`do`/`function`/`else`/`repeat`/`{` 自动缩进 + Tab/快捷片段光标定位）与 `LuaUndoHistory`（60 步有界撤销/重做栈）。
- **新增 `LuaCodeEditor.kt` 并接入 `ScriptDetailScreen.kt`**：提供暗/亮色自适应语法高亮、同步行号栏、撤销/重做与 Tab 工具栏、行数字符统计及底部 MoonClicker 常用 API（`vision.find`/`color.find`/`node.text`/`input.tap`/`sleep`/`log`/`data.get`/`uci.bestmove` 等）快捷补全栏；只读态同步升级为带行号语法高亮的 `LuaHighlightedCodeViewer`。
- **契约单测与门禁**：新增 `LuaEditorEngineTest` 覆盖词法无重叠扫描、块头自动缩进、撤销/重做分支截断与容量淘汰、快捷片段光标定位，四道质量门禁全量通过。
- **每日发版结果（2026-12-24）**：已构建签名 `arm64-v8a` Release APK `AutoLua_20261224.apk`（`v1.1.62` / `VERSION_CODE=64`，7.7 MB，APK v2 签名验证通过，SHA-256 `bfe3d86a9c0ee27f2c692ee5a523b4e96fb3faf0158fd19d2e128a809b34b881`），分 4 卷上传至 Google Drive `xq` 目录（[xq 文件夹](https://drive.google.com/drive/folders/1RLWcSb363Ufm1LLzNN4L8QO8TlVIaGO9)，`part01`~`part04`）。

## 2026-12-24 01:39 (+09:00) — v1.1.63 (VERSION_CODE=65)
- **本轮目标**：推进 `AI_ROADMAP.md` **M7-3 [P1] `WorkbenchServer` 局域网扫码配对与 Web 调试面板**（`AUDIT_BACKLOG.md` 已 100% 清零）。
- **核心改动**：
  1. 新增纯 Kotlin 零依赖标准 QR Code 编码器 `QrCodeEncoder`（ISO/IEC 18004 EC-M V1~V10），可在纯 JVM 与 Compose Canvas 中直接生成可扫描二维码。
  2. 扩展 `WorkbenchAuthStore`：配对模式启动时同步签发 24 位加密随机一次性配对令牌 `oneTimePairingToken` 与 `buildPairingUrl()`，核销接口 `pairWithOneTimeToken()` 采用常量时间比对、共享防爆破锁定与 5 分钟 TTL，并在首次成功后立即单次失效；停止配对模式时对称清空。
  3. 新增 `WorkbenchWebPanelRoutes`（`POST /pair/token` 一次性令牌核销与日志落盘、`GET /web` 零外链离线 Web 调试面板）及 `WorkbenchDisplayRoutes` 实时截屏接口 `GET /displays/{id}/screenshot`（附逻辑宽高响应头并暴露 CORS），支持浏览器扫码自动登录、实时投屏/点击注入、可视化多点取色与 `vision.match_color`/`find_multi_color` 代码生成、以及在线 Lua REPL 全生命周期操作。
  4. 在 `SettingsViewModel` 与 `DeveloperOptionsScreen` 接入扫码二维码展示与一键复制配对链接。
  5. 新增 `WorkbenchWebPanelContractTest` 覆盖 QR 编码规范、一次性令牌核销/重放拒绝/防爆破锁定、日志落盘、实时截屏与 REPL 端到端契约。
- **修改文件清单**：`QrCodeEncoder.kt`, `WorkbenchAuthStore.kt`, `WorkbenchDisplayRoutes.kt`, `WorkbenchWebPanelRoutes.kt`, `WorkbenchServer.kt`, `SettingsViewModel.kt`, `DeveloperOptionsScreen.kt`, `WorkbenchWebPanelContractTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（文档版本校验 + 静态卫生检查 + 全量单测/MCP 契约测试 + Debug APK 构建）全部通过。
- **下一轮接力计划**：推进 **M5-2 [P1] 脚本导入前静态语法预检**（或 **M3-10 [P1] `fs.*` 沙盒文件读写模块**）。

## 2026-12-24 02:38 (+09:00) — v1.1.64 (VERSION_CODE=66)
- **本轮目标**：推进 `AI_ROADMAP.md` **M5-2 [P1] 脚本导入前静态语法预检**（`AUDIT_BACKLOG.md` 已 100% 清零）。
- **核心改动**：
  1. 新增纯 Kotlin 零依赖 Lua 5.4 词法与递归下降静态语法预检器 `LuaSyntaxChecker`（支持 `<const>`/`<close>` 属性、`goto`/`::label::`、位运算、多级长字符串/长注释、BOM/Shebang），精准定位 `file:line:col` 语法错误（缺失 `end`/`then`/`until`、未闭合字符串/注释、括号失配与残缺表达式）。
  2. 接入 `ScriptArchive.import`（解压后安装前预检全部 `.lua` 文件，失败即清理暂存目录并拦截坏脚本）与 `ScriptSubscriptionManager`（文件夹与单文件订阅在载荷校验后执行语法预检，失败写 `PersistentLogStore` 且不触碰既有可用脚本）。
  3. 接入 `WorkbenchMcpRoutes` 的 `push_and_run_script`（写入前拦截坏脚本并落盘 `[SYNTAX_PRECHECK]` 日志）与 `ScriptDetailViewModel.saveSource`（保存时即时反馈行号级语法诊断）。
  4. 新增 `LuaSyntaxCheckerContractTest` 覆盖 Lua 5.4 全语法、仓库内置示例回归、行号精度、ZIP 导入拦截与 MCP 热推送拦截契约。
- **修改文件清单**：`LuaSyntaxChecker.kt`, `ScriptArchive.kt`, `ScriptSubscriptionManager.kt`, `WorkbenchMcpRoutes.kt`, `ScriptDetailViewModel.kt`, `ScriptArchiveTest.kt`, `LuaSyntaxCheckerContractTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（379/379 单测与契约测试 + 静态卫生检查 + Debug APK 全量编译）全部通过。
- **下一轮接力计划**：推进 **M5-5 [P2] 脚本分组标签、置顶收藏与关键词搜索**（或 **M5-7 [P2] `.mcbackup` 整机脚本与配置一键迁移**）。

## 2026-12-24 04:53 (+09:00) — v1.1.65 (VERSION_CODE=67)
- **本轮目标**：推进 `AI_ROADMAP.md` **M5-5 [P2] 脚本分组标签、置顶收藏与关键词搜索**（`AUDIT_BACKLOG.md` 已 100% 清零，全部 Kotlin 层 P1 项已完成）。
- **核心改动**：
  1. 新增 `ScriptOrganizationStore`，采用 `.tmp -> .json` 原子写入持久化 `script_organization.json`（不改动既有 `script.json` 兼容格式），提供置顶/取消置顶对称切换、标签空白折叠与大小写无关去重 CRUD、损坏 JSON 自动恢复，以及 `filterAndSort`（置顶优先排序 + 关键词/标签/仅置顶多维组合筛选）和 `collectAvailableTags`。
  2. 扩展 `ScriptsViewModel` 与 `ScriptsUiState`，注入 `ScriptOrganizationStore` 并驱动响应式的 `searchQuery`、`selectedTag`、`pinnedOnly`、`availableTags` 与 `organization` 状态流，新增 `setSearchQuery`、`selectTag`、`togglePinnedOnly`、`clearFilters`、`togglePin`、`updateTags` 操作。
  3. 升级 `ScriptsScreen`：新增 `ScriptSearchAndFilterBar`（关键词搜索框 + `全部`/`置顶收藏`/动态标签 `FilterChip`）、`EmptyFilterState`（含一键重置筛选）、`ScriptItem` 置顶星标/标签编辑入口与标签 `AssistChip` 展示，以及 `EditScriptTagsDialog` 自定义标签管理弹窗。
  4. 新增 `ScriptOrganizationStoreTest`，覆盖置顶对称性、标签归一化、磁盘重载持久化、损坏 JSON 恢复与多维组合筛选排序契约。
- **修改文件清单**：`ScriptOrganizationStore.kt`, `ScriptsViewModel.kt`, `ScriptsScreen.kt`, `ScriptOrganizationStoreTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（382/382 单测与契约测试 + 静态卫生检查 + Debug APK 全量编译）全部通过。
- **下一轮接力计划**：推进 **M5-7 [P2] `.mcbackup` 整机脚本与配置一键迁移**（或 **M5-6 [P2] `ScriptSubscriptionManager` 增量更新与回滚**）。

## 2026-12-24 06:51 (+09:00) — v1.1.66 (VERSION_CODE=68)
- **本轮目标**：推进 `AI_ROADMAP.md` **M5-7 [P2] `.mcbackup` 整机脚本与配置一键迁移**（`AUDIT_BACKLOG.md` 已 100% 清零，全部 Kotlin 层 P1 项已完成）。
- **核心改动**：
  1. 新增 `FullBackupArchive`，实现 `.mcbackup` 整机迁移归档的打包导出（`export`）、只读清单与冲突预览（`inspect`）及恢复导入（`import`），完整覆盖脚本源码、`script.json`、`templates.json` 与模板图片、脚本私有 KV（`.moonclicker_kv.json`）、全局 KV（`kv/*.json`）、分组标签与置顶（`script_organization.json`）、订阅源（`script_subscriptions.json`）与定时任务（`schedules.json`），排除敏感凭据与运行日志；导入前强制经由 `SafePath` 阻断 ZipSlip 并通过 `LuaSyntaxChecker` 全量语法预检，支持 `MERGE_SKIP_EXISTING` 与 `OVERWRITE_EXISTING` 两种模式，全程审计日志落盘至 `PersistentLogStore`（`_system_backup`）。
  2. 为 `ScriptOrganizationStore`、`ScriptSubscriptionManager` 补充 `reload()`，为 `ScriptScheduler` 补充 `exportSchedulesJson()` 与 `importSchedulesJson()`（导入后重算触发时间并同步 AlarmManager）。
  3. 在 `ScriptsViewModel` 与 `ScriptsScreen` 接入 SAF 导出/导入 `.mcbackup`、顶部整机备份菜单及 `RestoreBackupDialog` 预览确认弹窗（展示脚本/模板/全局变量/附带配置与冲突数，支持合并或覆盖恢复）。
  4. 新增 `FullBackupArchiveTest` 端到端契约测试，覆盖全量往返迁移、合并与覆盖冲突策略、坏 Lua 语法预检中止回滚、ZipSlip 与非法清单拦截。
- **修改文件清单**：`FullBackupArchive.kt`, `ScriptOrganizationStore.kt`, `ScriptSubscriptionManager.kt`, `ScriptScheduler.kt`, `ScriptsViewModel.kt`, `ScriptsScreen.kt`, `FullBackupArchiveTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（386/386 单测与契约测试 + 静态卫生检查 + Debug APK 全量编译）全部通过。
- **下一轮接力计划**：推进 **M4-10 [P2] 悬浮窗横竖屏独立位置记忆**（或 **M5-6 [P2] `ScriptSubscriptionManager` 增量更新与回滚**）。

## 2026-12-24 06:59 (+09:00) — v1.1.67 (VERSION_CODE=69)
- **本轮目标**：推进 `AI_ROADMAP.md` **M4-10 [P2] 悬浮窗横竖屏独立位置记忆**（`AUDIT_BACKLOG.md` 已 100% 清零，全部 Kotlin 层 P1 项已完成）。
- **核心改动**：
  1. 新增 `FloatingPositionStore`，以 `.tmp -> .json` 原子写入 `floating_positions.json` 独立保存横屏（`LANDSCAPE`）与竖屏（`PORTRAIT`）的收起态贴边侧/纵向比例及展开态坐标；首次旋转至未记录方向时自动继承另一方向贴边侧并按新屏幕安全区（状态栏与底部导航栏避让）裁剪，损坏 JSON 自动回退，并提供对称的 `resetAll()` 清零。
  2. 升级 `FloatingControlService`：启动时自动恢复当前方向记忆坐标，收起吸附与展开拖拽松手后自动持久化对应方向坐标，新增 `onConfigurationChanged` 旋转实时贴边重排防遮挡，并支持 `ACTION_RESET_POSITION` 实时归位。
  3. 在 `SettingsViewModel` 与 `SettingsScreen` 悬浮控制窗操作行新增「重置停靠位置」按钮，支持一键清零并同步归位运行中的悬浮窗。
  4. 新增 `FloatingPositionStoreTest` 单元测试，覆盖横竖屏独立持久化与重载、首次旋转安全区裁剪、展开态防溢出、重置归位与损坏 JSON 自愈。
- **修改文件清单**：`FloatingPositionStore.kt`, `FloatingControlService.kt`, `SettingsViewModel.kt`, `SettingsScreen.kt`, `FloatingPositionStoreTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（390/390 单测与契约测试 + 静态卫生检查 + Debug APK 全量编译）全部通过。
- **下一轮接力计划**：推进 **M5-6 [P2] `ScriptSubscriptionManager` 增量更新与回滚**（或 **M4-8 [P2] 悬浮控制样式皮肤系统**）。

## 2026-12-24 07:30 (+09:00) — v1.1.68 (VERSION_CODE=70)
- **本轮目标**：推进 `AI_ROADMAP.md` **M5-6 [P2] `ScriptSubscriptionManager` 增量更新与回滚**（`AUDIT_BACKLOG.md` 已 100% 清零，全部 Kotlin 层 P1 项已完成）。
- **核心改动**：
  1. 新增 `ScriptVersionSnapshotStore`：基于确定性 SHA-256 目录指纹（忽略 `.moonclicker_kv.json` 与 `.tmp`）实现增量差异检测（`diffDirectories`）与 `main.lua` 行级增删统计；覆盖升级前自动归档上一可用版本 ZIP 快照（每脚本保留最近 5 份并自动清理过期包），支持原子一键回滚（`rollbackToSnapshot`）且完整保留运行期 `.moonclicker_kv.json`。
  2. 升级 `ScriptSubscriptionManager`：单文件、文件夹与清单订阅同步统一接入增量比对（无变化跳过覆写并落盘 `SYNC_SKIP_UNCHANGED`）、可选 `version`/`changelog` 解析、升级前自动打快照及 `rollbackScript()`/`rollbackSnapshots` 响应式流，所有操作与回滚事件均落盘 `PersistentLogStore`。
  3. 升级 `ScriptsViewModel` 与 `ScriptsScreen` 的 `SubscriptionsDialog`：展示增量同步统计（更新数与跳过未变更数）、更新日志预览与历史快照一键回滚入口。
  4. 新增 `ScriptSubscriptionIncrementalTest` 端到端契约测试，覆盖无变化跳过、升级差异与变更日志、快照留存上限、一键回滚保留 KV 与损坏快照防御。
- **修改文件清单**：`ScriptVersionSnapshotStore.kt`, `ScriptSubscriptionManager.kt`, `ScriptsViewModel.kt`, `ScriptsScreen.kt`, `ScriptSubscriptionIncrementalTest.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 四道门禁（392/392 单测与契约测试 + 静态卫生检查 + Debug APK 全量编译）全部通过。
- **下一轮接力计划**：推进 **M4-8 [P2] 悬浮控制样式皮肤系统**（或 **M4-9 [P2] 悬浮窗 FPS 与脚本耗时 HUD 浮标**）。

## 2026-12-24 08:31 (v1.1.69 / VERSION_CODE=71) — M4-8 [P2] 悬浮控制样式皮肤系统
- **新增 `FloatingSkinStore.kt`**：提供 4 套内置视觉主题（曜石磨砂 / 冰川玻璃 / 赛博霓虹 / 琥珀极简）、工作态/空闲态不透明度（35%~100% / 20%~90%）、贴边半隐藏与运行态呼吸状态灯开关，原子落盘至 `floating_skin.json` 并支持异常 JSON 回退与对称重置。
- **实时联动 `FloatingControlService.kt`**：订阅 `FloatingSkinStore.config` 动态刷新胶囊与展开卡片配色/描边/圆角/图标着色；空闲 3 秒后按停靠边缘执行贴边半隐藏位移，运行态启用状态点呼吸动效并在 `onDestroy()` 中释放动画器。
- **接入设置中心 (`SettingsViewModel.kt` / `SettingsScreen.kt`)**：在「悬浮窗与息屏挂机」新增「悬浮窗样式皮肤」分区，支持主题芯片切换、双透明度滑块、贴边半隐藏/呼吸灯开关及「恢复默认皮肤」。
- **质量门禁**：全量四道门禁 PASS（JVM 单元测试 397/397 通过，新增 `FloatingSkinStoreTest` 5 项测试；Debug APK 构建通过）。

## 2026-12-24 10:08 (v1.1.70 / VERSION_CODE=72) — M4-9 [P2] 悬浮窗 FPS 与脚本耗时 HUD 浮标
- **新增 `FloatingHudMetrics.kt`**：滑动 5 秒时间窗实时计算预览 FPS 与单帧抓取耗时，支持找图/找色/OCR 单次耗时与滑动均值统计、脚本日志耗时自动提取及暂停冻结/恢复续计的脚本运行计时器，并提供对称 `resetMetrics()`。
- **实时联动 `FloatingControlService.kt` & `FloatingSkinStore.kt`**：扩展 `FloatingSkinConfig.hudEnabled`（默认关闭、向后兼容既有 JSON）；开启后在收起态胶囊显示紧凑单行 HUD、在展开态卡片顶部显示完整 FPS/帧耗时/识别耗时/运行计时栏，自动测量预览 `captureFrame` 耗时并订阅 `scriptSession.logLines` 提取识别耗时；关闭或 `onDestroy()` 时对称停止定时刷新与日志采集协程，零后台开销。
- **接入设置中心 (`SettingsViewModel.kt` / `SettingsScreen.kt`)**：在「悬浮窗样式皮肤」分区新增「性能与耗时 HUD 浮标」开关。
- **质量门禁**：全量四道门禁 PASS（JVM 单元测试 402/402 通过，新增 `FloatingHudMetricsTest` 5 项测试；Debug APK 构建通过）。

## 2026-12-24 10:33 (v1.1.71 / VERSION_CODE=73) — M8-3 [P2] Keystore 敏感凭据加密与备份隔离
- **新增 `KeystoreSecretCipher.kt` (`:engine`)**：实现基于 Android Keystore 的 AES-256-GCM 硬件级加密底座（`enc:v1:` 密文前缀、12 字节随机 IV、128 位认证标签、历史明文无损兼容与纯 JVM 密钥测试注入）及 `SensitiveKeyDetector` 敏感键识别器。
- **凭据与 KV 透明加密 (`WorkbenchAuthStore.kt` & `ScriptKvStore.kt`)**：`WorkbenchAuthStore` 授权 Bearer Token 落盘自动加密并支持旧明文自动迁移与损坏密文安全剔除；`ScriptKvStore` 对 `token`/`secret`/`password`/`cookie`/`api_key`/`secret:*` 等敏感键透明加密落盘，保持 Lua `data.*` API 与非敏感明文 JSON 100% 向后兼容。
- **备份隔离 (`data_extraction_rules.xml` & `backup_rules.xml`)**：替换默认模板，在云备份与跨设备迁移规则中显式排除 `workbench_auth.xml`、`kv/`、`logs/`、`crash_logs/`、`mcp_audit.jsonl` 与 `floating_screenshots/`。
- **质量门禁**：全量四道门禁 PASS（`:app` 单测 405/405、`:engine` 单测 41/41 全部通过，Debug APK 构建通过）。

## 2026-12-24 11:26 (v1.1.72 / VERSION_CODE=74) — M3-16 [P2] 内置实战示例脚本库扩充 (`BundledExamples`)
- **新增 4 套实战示例脚本模板**（`:app:bundleExamples` 自动打包至 `assets/examples/*.zip`，内置示例库由 2 套扩充至 6 套）：
  - `demo-multi-color-human-touch`：多点找色（`color.find`/`color.diff` 大漠偏移串）+ 贝塞尔拟人防检测触控（`input.human_tap`/`input.human_swipe`）+ `data.*` 持久化计数。
  - `demo-ocr-watcher`：`vision.wait_any` 多关键词动态 ROI OCR 弹窗监控 + 耗时日志（联动 M4-9 HUD）+ `device.notify` 断线告警。
  - `demo-node-picker-automation`：无障碍 `node.*` 链式选择器（`text_contains`/`desc_contains`/`clickable`/`wait_for`/`bounds`/`human_click`）。
  - `demo-http-webhook-sync`：`http.get`/`http.post` + `cjson` 远程配置拉取、电量状态采集、Webhook 推送与 Keystore 加密 `api_token` 演示。
- **扩展契约测试 (`BundledExamplesTest.kt`)**：自动扫描全仓 `examples/` 目录，逐一执行 `LuaSyntaxChecker` Lua 5.4 静态语法预检、`BundledExamples.read` 元数据解析与 `ScriptArchive.import` 端到端导入验证。
- **质量门禁**：全量四道门禁 PASS（JVM 单元测试 406/406 通过，6 份内置示例 ZIP 打包进 Debug APK 通过）。

### 2026-12-24 — `v1.1.73` (`VERSION_CODE=75`)：MCP / Workbench 双栈支持 HTTP + HTTPS (TLS 1.2/1.3)
- **背景与目标**：在 100% 保留原有 HTTP 8787 端口兼容性的前提下，为 MCP 服务及 Workbench 全路由新增原生 HTTPS/TLS 支持，满足现代 MCP 客户端与远程加密传输需求。
- **核心改动**：
  1. 新增零第三方依赖自签名 X.509 v3 证书仓库 `WorkbenchTlsCertificateStore.kt`：纯标准库生成 RSA-2048 + SHA256withRSA 证书（自动写入 `DNS:localhost`、`IP:127.0.0.1` 及当前局域网 IPv4 SAN），以 PKCS#12 原子落盘至 `files/workbench_tls.p12`，局域网 IP 变更或过期/损坏时自动重建。
  2. 新增本地 TLS 1.2/1.3 反向代理终结器 `WorkbenchTlsProxy.kt`：在 `8788` 端口完成 TLS 握手并全双工透明转发至本机 `127.0.0.1:8787`，使 `/mcp`、`/web`、`/pair`、REST 与 `wss://` 全路由同时支持 HTTP 与 HTTPS。
  3. 集成至 `WorkbenchServer.kt`：对称启停 `tlsProxy`，暴露 `httpsAddress` 与 `tlsFingerprint` 状态流；新增免鉴权 `GET /tls/info`（JSON 元数据）与 `GET /tls/cert`（PEM 证书下载）；Wi-Fi IP 切换时通过 `refreshAddress()` 自动校验 SAN 并刷新证书。
  4. 更新 `SettingsViewModel.kt` 与 `DeveloperOptionsScreen.kt`：展示 HTTP/HTTPS 双栈 MCP 地址、一键复制按钮、自签名 PEM 下载地址及 SHA-256 指纹。
  5. 在 `data_extraction_rules.xml` 与 `backup_rules.xml` 中排除 `workbench_tls.p12`，防止 TLS 私钥被云备份或跨机迁移。
- **验证结果**：新增 `WorkbenchHttpsMcpTest`（2 项端到端测试，含严格证书 Pin 校验与 HTTP/HTTPS 双栈 `/mcp` `initialize`/`tools/list` 互通验证）；`scripts/verify_gates.sh` 全部 4 道质量门禁通过（`:app` `408/408` 通过，0 失败）。

### 2026-12-24 — `v1.1.74` (`VERSION_CODE=76`)：M2-4 [P1] Root `screencap` 原始帧直读加速
- **本轮目标**：推进 `AI_ROADMAP.md` **M2-4 [P1] Root `screencap` 原始帧直读加速**。
- **核心改动**：
  1. 新增 `RootRawScreencapDecoder.kt`：实现 Android 5~7（12 字节头）与 Android 8+（16 字节头）原始帧零拷贝解析，支持 `RGBA_8888`（零拷贝切片）、`RGBX_8888`、`BGRA_8888` 与 `RGB_565` 像素归一化；内置双通道 `RootScreencapEngine`（原始帧优先 + 当帧无缝降级 PNG + 连续失败熔断与周期探活恢复 + 对称 `reset()`）。
  2. 集成至 `RootMoonClickerService.kt` 与 `ShizukuManager.kt`：复用 `BitmapFramePool` 写入像素、帧泵间隔由 200ms 提升至 100ms、将 RAW↔PNG 切换事件落盘至 `PersistentLogStore`（`_system_channel`），并在 `debug()` 暴露实时耗时与命中统计。
  3. 新增 `RootRawScreencapDecoderTest.kt`（4 组端到端契约单测）。
- **验证结果**：`scripts/verify_gates.sh` 全部 4 道质量门禁通过（`:app` `412/412` 通过，0 失败）。

### 2026-12-24 — `v1.1.75` (`VERSION_CODE=77`)：修复脚本详情页下滑卡死、移除手机端源码编辑器并优化四分页交互
- **根因定位**：① 原 `ScriptDetailScreen` 下方包含全量同步高亮渲染的 `LuaHighlightedCodeViewer` 与非虚拟化模板图列表，在大型 Lua 脚本下滑时阻塞主线程；② `ScriptDetailViewModel` 原先在主线程 `combine` 中每次日志刷新都重复执行 `TemplateStore.scanOrphans`、`store.readSource` 与 `ScriptVariableRule.parse`；③ `LazyColumn` 内嵌套了 `Column.verticalScroll` 日志与历史框。
- **核心改动**：
  1. 重构 `ScriptDetailViewModel.kt`：将全部磁盘读取、变量解析、模板扫描与孤儿检测下沉至独立 `scriptDiskFlow.flowOn(Dispatchers.IO)`，预计算 `TemplateFileSummary`（相对路径与文件大小），与高频日志/状态流完全解耦。
  2. 重构 `ScriptDetailScreen.kt`：按用户需求彻底移除手机端 Lua 源码编辑器与高亮代码区；改为「顶部常驻运行状态与启停卡片 + 日志 / 参数 / 定时 / 模板四分页」布局，彻底消除嵌套 `verticalScroll`，日志与模板图片全部采用 `LazyColumn` 原生虚拟化 `items` 渲染。
- **验证结果**：`scripts/verify_gates.sh` 全部 4 道质量门禁通过，`:app` 412/412 单测通过。

## 2026-12-24 14:10 (+09:00) v1.1.76 [UI 专项优化] 脚本列表页 #07 + 脚本详情页 #09 + 新增变量规则弹窗 #04
- **改动摘要**：
  1. **脚本列表页（方案 #07）**：保持顶栏、搜索框、筛选芯片、悬浮加号与底栏原样不动；仅重构 `ScriptItem` 与 `RunningBadge`，将卡片压缩至紧凑高度，置顶星标内联标题前，运行中徽章强制单行不换行（`maxLines = 1, softWrap = false`），右侧次要图标（置顶/标签）折叠进 `⋯` 下拉菜单，仅保留 `⋯` 与主启停按钮。
  2. **脚本详情页（方案 #09）**：移除顶部大卡片，将状态与统计浓缩为 `TopAppBar` 副标题；四分页紧贴顶栏；日志区改为单行紧凑搜索与图标工具栏（复制/导出/分享/清空），日志显示自动精简日期前缀；运行/停止与「在指定显示器运行」改为右下角悬浮扩展按钮组合。
  3. **新增/编辑变量规则弹窗（方案 #04）**：改为顶部「关闭 + 标题 + 保存」操作栏、变量名/显示名称并排双列、四等分分段类型选择器（`数值 / 开关 / 文本 / 选项` 永不裁切）及底部「参数页实时预览」卡片。
- **修改文件**：`ScriptsScreen.kt`, `ScriptDetailScreen.kt`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`scripts/verify_gates.sh` 4 道质量门禁全绿（全量单测 + Debug APK 编译通过），并完成 `arm64-v8a` 正式签名 Release APK 构建与验签。

### 2026-12-24 14:58 (+09:00)
- **【时间】** 2026-12-24 14:58 (+09:00)
- **【优先级】** P1 架构演进（AI_ROADMAP M2-5）
- **【改动摘要】** 完成 **M2-5 虚拟屏旋转/分辨率变更坐标自校准**：新增纯 JVM 可测的 `DisplayCalibrationCoordinator`，提供对称生命周期（`registerDisplay` / `unregisterDisplay` / `resetBaseline` / `clearHistory`）、90°/180°/270° 旋转与分辨率缩放的点/ROI 重投影校准、变更去重防抖与 100 条上限 JSONL 持久化（`display_calibration_events.jsonl`）；`VirtualDisplays.kt` 补充向后兼容的 `rotation` 字段读取；`ScriptSession.kt` 在脚本运行期间对称注册/反注册 `DisplayManager.DisplayListener`，在启动基线登记、虚拟屏 `resizeVirtualDisplay` 与系统旋转回调时实时校准并向该屏所有运行中脚本写入 `[CALIBRATION]` 持久化日志通知；`WorkbenchServer.kt` 与 `WorkbenchMcpRoutes.kt` 在保持 MCP Schema 快照零破坏的前提下，为 `verify_display_coordinates` 增补实时校准态、重投影点/ROI 与历史计数遥测。版本号递增至 `1.1.77` (`VERSION_CODE=79`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/vision/DisplayCalibrationCoordinator.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/core/VirtualDisplays.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchServer.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/workbench/WorkbenchMcpRoutes.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/vision/DisplayCalibrationCoordinatorTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `scripts/verify_gates.sh` 四道门禁全绿（静态卫生检查、MCP Schema 契约快照、全量 JVM 单元测试与 `:app:assembleDebug` 全部通过）。
- **【遗留/下一步建议】**
  - **P1**：推进 `AI_ROADMAP.md` 中纯 Kotlin/JVM 可闭环项 **M3-8 `app.*` 应用控制扩展** 或 **M3-10 `fs.*` 沙盒文件读写模块**（在无本地 NDK 环境下保持零 C++ 改动与门禁全绿）。

### 2026-12-24 15:52 (+09:00)
- **【时间】** 2026-12-24 15:52 (+09:00)
- **【优先级】** P2 新特性推进（M6-5 UCI 引擎 `MultiPV` 与动态思考预算）
- **【改动摘要】** 完成路线图 M6-5 垂直切片：新增纯 JVM 辅助模块 `UciMultiPvSupport` 并在 `UciEngineManager` 中接入完整能力——（1）支持启动及单步 `bestmove` 动态切换 `MultiPV`（1~10），解析全部候选分支最深评分/主变/WDL 并在 `candidates` 数组返回，同时 100% 兼容既有顶层字段；（2）新增基于剩余时间 `remaining_ms`、每步加秒 `increment_ms`、阶段 `ply` 与安全上限的动态思考预算分配并透出 `allocated_movetime_ms`；（3）新增 `configure` 动作支持运行期热切换与对称卸载开局库（`book_file`）、残局库（`tb_path`）与权重（`eval_file`），强制拦截控制字符与 `..` 路径穿越并在 `isready/readyok` 同步后返回。版本号递增至 `1.1.79` (`VERSION_CODE=81`)。
- **【修改文件】**
  - `engine/src/main/java/com/xaxaxax/moonclicker/uci/UciMultiPvSupport.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/uci/UciEngineManager.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/uci/UciMultiPvSupportTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `UciMultiPvSupportTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。
- **【遗留/下一步建议】**
  - 继续按 `AI_ROADMAP.md` 推进纯 Kotlin/JVM 高价值垂直切片（如 M3-8 `app.*` 应用控制扩展、M3-10 `fs.*` 沙盒文件模块或 M3-14 `crypto.*` 编解码与哈希模块）。

### 2026-12-24 16:40 (+09:00)
- **【时间】** 2026-12-24 16:40 (+09:00)
- **【优先级】** P2 性能与功耗演进（M1-10 `GlesDistributor` 空闲低功耗休眠）
- **【改动摘要】** 完成路线图 M1-10 垂直切片：新增纯 JVM 状态机 `GlesIdleSleepController`（含 `ACTIVE` / `IDLE_PENDING` / `SLEEPING` / `AFK_LOW_POWER` 四态与可观测指标 `GlesPowerMetrics`）并全链路接入 `GlesDistributor` 与 `VirtualDisplayLifecycle`——（1）无活跃消费者超过 3 秒宽限期自动进入 `SLEEPING`，将虚拟屏 Surface 帧率降至 1 FPS 并延后休眠期无效旋转同步；（2）任意消费者接入时同步取消定时器、秒级唤醒并恢复用户配置的目标帧率及挂起旋转；（3）支持 `setAfkLowPower` 息屏挂机 2 FPS 低功耗节流态对称开关，注销显示器时清理全部定时器无泄漏；（4）补充 `GlesIdleSleepControllerTest` 端到端契约单测。版本号递增至 `1.1.80` (`VERSION_CODE=82`)。
- **【修改文件】**
  - `engine/src/main/java/com/xaxaxax/moonclicker/service/GlesIdleSleepController.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/service/GlesDistributor.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/service/VirtualDisplayLifecycle.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/service/GlesIdleSleepControllerTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `GlesIdleSleepControllerTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。
- **【遗留/下一步建议】**
  - 评估剩余纯 Kotlin 路线图切片（如将 `ScreenOffAfkManager` 熄屏状态进一步联动 `IMoonClickerService` 虚拟屏低功耗提示，或推进 M3-12 生命周期钩子 / M3-13 动态配置表单）。

### 2026-12-24 18:15 (+09:00)
- **【时间】** 2026-12-24 18:15 (+09:00)
- **【优先级】** P1 生态能力推进（M3-13 `ui.*` 动态脚本配置表单 API）
- **【改动摘要】** 完成路线图 M3-13 垂直切片：（1）`ScriptVariableRule` 扩展支持 `ui.form({...})` / `ui.config({...})` 声明式表单解析与原地 `default` 回写，并统一兼容 `switch`/`slider`/`dropdown`/`text` 别名；（2）新增纯 JVM 可测控制器 `FloatingParamFormController`，提供开关切换、数值步进/范围钳位、下拉循环切换、草稿对称重置与批量保存（同步写回 `main.lua`、`PersistentLogStore` 审计日志及脚本私有 KV `ui_param.<name>` 供运行中脚本实时读取）；（3）在 `FloatingPanelMode` 与 `FloatingControlService` 落地「调参」悬浮窗面板；（4）新增 `FloatingParamFormControllerTest` 端到端契约单测。版本号递增至 `1.1.81` (`VERSION_CODE=83`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptVariableRule.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingParamFormController.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingDebugToolsController.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/overlay/FloatingControlService.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/overlay/FloatingParamFormControllerTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `FloatingParamFormControllerTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。
- **【遗留/下一步建议】**
  - 继续推进 `AI_ROADMAP.md` 剩余高价值纯 Kotlin 垂直切片（如将 `ScreenOffAfkManager` 与 `GlesDistributor` 低功耗节流打通，或评估 M3-12 脚本生命周期钩子）。

### 2026-12-24 18:28 (+09:00)
- **【时间】** 2026-12-24 18:28 (+09:00)
- **【优先级】** P1 生态能力推进（M3-12 脚本生命周期钩子 `on_stop`/`on_pause`/`on_error`）
- **【改动摘要】** 完成路线图 M3-12 垂直切片：新增纯 JVM 可测模块 `ScriptLifecycleHooks`（`ScriptLifecycleHookParser` + `ScriptLifecycleHookDispatcher`）并全链路接入 `ScriptSession` 的暂停、恢复、停止与异常退出事件——（1）支持 `-- @hook <event> <action>` 及快捷写法 `-- @on_stop`/`@on_pause`/`@on_resume`/`@on_error` 声明 `notify`、`webhook`（限 http/https 协议、3 秒超时）、`kv_set`、`kv_clear`（对称清理）与 `log` 动作及 `{{script}}`/`{{reason}}`/`{{error}}`/`{{duration_s}}` 模板渲染；（2）每次生命周期流转自动原子写入 `_lifecycle.*` 快照至脚本私有 KV 并在 `PersistentLogStore` 落盘审计，单条钩子失败严格隔离；（3）新增 `ScriptLifecycleHooksTest` 端到端契约单测。版本号递增至 `1.1.82` (`VERSION_CODE=84`)。
- **【修改文件】**
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptLifecycleHooks.kt`
  - `app/src/main/java/com/xaxaxax/moonclicker/script/ScriptSession.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptLifecycleHooksTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `ScriptLifecycleHooksTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。
- **【遗留/下一步建议】**
  - 继续推进 `AI_ROADMAP.md` 剩余纯 Kotlin/JVM 高价值垂直切片（如 M3-11 `http.*` 高级网络能力扩展或 M3-8 `app.*` 应用控制扩展）。

### 2026-12-24 19:39 (+09:00)
- **【时间】** 2026-12-24 19:39 (+09:00)
- **【优先级】** P1 生态能力推进（M3-11 `http.*` 高级网络能力扩展）
- **【改动摘要】** 完成路线图 M3-11 垂直切片：新增纯 Kotlin 零依赖 `ScriptHttpClient` 并接入 `ScriptHost.httpRequest`，在 100% 向后兼容既有 `http.get`/`http.post`/`http.request` 的基础上新增：（1）独立连接/读取超时控制（`X-MC-Connect-Timeout-Ms` / `X-MC-Read-Timeout-Ms`）；（2）按脚本目录原子落盘的 Cookie 持久化罐（`.moonclicker_cookies.json`）及对称清空（`X-MC-Cookie-Clear`）；（3）沙盒流式文件下载（`X-MC-Download-To`，`.part` 原子替换 + 路径穿越拦截 + 取消中断）；（4）沙盒 `multipart/form-data` 文件上传（`X-MC-Multipart-File` / `X-MC-Multipart-Fields`）；（5）HTTP/SOCKS5/Direct 代理配置与局域网直连保护，内部控制头发送前自动剥离不外泄；（6）新增基于真实本地 `HttpServer` 的端到端契约单测 `ScriptHttpClientTest`。版本号递增至 `1.1.83` (`VERSION_CODE=85`)。
- **【修改文件】**
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHttpClient.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptCancellationToken.kt`
  - `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`
  - `app/src/test/java/com/xaxaxax/moonclicker/script/ScriptHttpClientTest.kt`
  - `AI_ROADMAP.md`
  - `version.properties`
  - `AI_OPTIMIZE_LOG.md`
- **【验证结果】**
  - `bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `ScriptHttpClientTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。
- **【遗留/下一步建议】**
  - 继续评估剩余纯 Kotlin 路线图项或将 `ScreenOffAfkManager` 与 `GlesDistributor` 低功耗状态打通。

### 2026-12-24 21:05 — M3-9 [P1] `device.*` 系统状态与控制扩展（`v1.1.85` / `VERSION_CODE=87`）
- **背景与目标**：`AUDIT_BACKLOG.md` 存量缺陷已全部清零，按路线图推进 `AI_ROADMAP.md` M3-9，为 `DeviceBridge` 补齐亮灭屏/锁屏检测、音量与亮度对称读写、网络类型查询及本地提示音播放/停止能力，同时保持既有 `device.*` API 与 JSON 契约 100% 向后兼容。
- **核心改动**：
  1. 扩展 `engine/.../script/DeviceBridge.kt`：引入可测试 `DeviceSystemAdapter` 与 `AndroidDeviceSystemAdapter`，新增 `screen_state`（亮屏/锁屏检测）、`get_volume` / `set_volume`（多音频流别名、百分比与原始档位、返回 `previous_volume` 支持对称恢复）、`get_brightness` / `set_brightness`（手动/自动亮度模式、百分比/0..255、写入前校验 `WRITE_SETTINGS` 权限防崩溃）、`network`（WiFi/蜂窝/以太网/VPN/离线与计费/连通校验）、`beep` / `play_tone` 与对称 `stop_tone`（`ToneGenerator` 播放与自动释放）。
  2. 更新 `engine/.../script/ScriptHost.kt`：在 `cancelActiveCalls()` 与 `close()` 中对称调用 `deviceBridge.close()`，确保脚本停止或强停时立即停止提示音并释放音频资源。
  3. 新增 `app/src/test/.../script/DeviceBridgeExtendedTest.kt`：完整覆盖亮灭屏、音量/亮度读写与权限拦截、网络类型、提示音播放/停止/释放及空上下文降级的端到端契约单测。
- **验证结果**：`bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `DeviceBridgeExtendedTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。

### 2026-12-24 22:00 — M3-10 [P1] `fs.*` 沙盒文件读写模块（`v1.1.86` / `VERSION_CODE=88`）
- **背景与目标**：`AUDIT_BACKLOG.md` 存量缺陷已全部清零，按路线图推进 `AI_ROADMAP.md` M3-10，为脚本提供严格锁定在脚本目录内的沙盒文件读写、列目录、哈希校验与安全 ZIP 压缩/解压能力。
- **核心改动**：
  1. 新增 `engine/.../script/ScriptFileSystem.kt`：实现与 `SafePath` 同源的规范路径防穿越校验，拒绝绝对路径、`..` 逃逸、空字节注入与删除沙盒根目录；对称提供 `read_text`/`write_text`/`append_text`（原子临时文件落盘）、`read_bytes`/`write_bytes`（纯 Kotlin Base64）、`exists`/`stat`/`list`/`mkdir`/`delete`/`rename`/`copy`、`hash`（MD5/SHA-1/SHA-256/SHA-512）及防 Zip-Slip / Zip-Bomb 与支持取消中断的 `zip`/`unzip`。
  2. 更新 `engine/.../script/ScriptHost.kt`：集成 `ScriptFileSystem` 并暴露 `@Keep fun fsRequest(...)`，透传 `cancellationToken` 实现停止时秒级中断压缩/解压。
  3. 新增 `app/src/test/.../script/ScriptFileSystemTest.kt`：覆盖文本/二进制读写持久化、列目录/复制/重命名/递归删除、标准哈希向量、`zip`/`unzip` 往返、恶意 Zip-Slip 拦截、路径穿越拦截与取消中断的端到端契约单测。
- **验证结果**：`bash scripts/verify_gates.sh` 全部 4 道质量门禁通过（含新增 `ScriptFileSystemTest` 契约单测、MCP Schema 快照校验与 `:app:assembleDebug` 构建）。

## 2026-12-24 23:10 (+09:00) v1.1.88 [M3-8] `app.*` 应用控制扩展（前台查询/安全强停/已安装查询）
- **所属里程碑**：M3-8 [P1] 实战级 Lua 自动化生态（`AUDIT_BACKLOG.md` 全量清零后按路线图推进纯 Kotlin P1 特性）
- **核心新增/重构内容**：
  1. 新增纯 Kotlin 应用控制桥接模块 `AppControlBridge.kt` 并通过 `ScriptHost.appRequest` 暴露，零外部依赖且 100% 兼容既有 `app.launch`/`app.list`/`app.mute`。
  2. 实现 `app.current`（按虚拟屏 `displayId` 优先匹配 `IMoonClickerService.appTasks`，降级无障碍实时窗口与 `dumpsys` Android 10–15 多格式解析）、`app.force_stop`（严格包名正则校验防 Shell 注入 + 防自杀本应用保护 + `am force-stop`/后台清理双路执行）、`app.installed`/`is_installed`/`info`（支持系统应用过滤与包名/名称关键词检索）及对称 `launch`/`mute` 调度。
  3. 在 `MoonClickerAccessibilityService` 接入 `TYPE_WINDOW_STATE_CHANGED` 前台窗口缓存与 `onServiceConnected`/`markDisconnected` 对称注册释放。
  4. 新增 `AppControlBridgeTest.kt` 覆盖前台解析、防自杀与注入拦截、系统/关键词过滤及对称操作契约测试。
- **修改文件清单**：`engine/src/main/java/com/xaxaxax/moonclicker/script/AppControlBridge.kt`, `engine/src/test/java/com/xaxaxax/moonclicker/script/AppControlBridgeTest.kt`, `engine/src/main/java/com/xaxaxax/moonclicker/script/ScriptHost.kt`, `app/src/main/java/com/xaxaxax/moonclicker/backend/MoonClickerAccessibilityService.kt`, `AI_ROADMAP.md`, `version.properties`, `AI_OPTIMIZE_LOG.md`
- **验证结果**：`:engine:testDebugUnitTest`、`:app:testDebugUnitTest`、静态代码卫生检查与 `:app:assembleDebug` 全部通过。
- **下一轮接力计划**：推进 **M3-14 [P2] `crypto.*` 常用编解码与哈希模块**（Base64、MD5、SHA256、HMAC、URL 编解码，纯 Kotlin 零依赖 + 端到端契约单测）。

### 2026-12-24 23:55 (+09:00) — v1.1.90 (VERSION_CODE=92) [M3-14]
- **目标**：`AI_ROADMAP.md` **M3-14 [P2] `crypto.*` 常用编解码与哈希模块**（`AUDIT_BACKLOG.md` 已 100% 清零）。
- **交付内容**：
  - 新增纯 JVM `ScriptCryptoBridge`，提供对称编解码（Base64 标准/URL-Safe、Hex、RFC 3986 URL）、摘要哈希（MD5/SHA-1/SHA-256/SHA-512）、HMAC 签名与恒定时间 `verify_hmac` / `constant_time_equals`、以及有界 `random_hex` / `uuid`，内置 16MB 输入上限防 OOM 与结构化 JSON 错误返回。
  - 在 `ScriptHost.cryptoRequest` 接入桥接入口，并在 `LuaEditorEngine` 补充 `crypto.sha256` / `crypto.hmac` 快捷补全。
  - 新增 `ScriptCryptoBridgeTest` 覆盖 RFC 2104/3986/4231 测试向量、对称往返与畸形输入边界。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁（含 `:engine:testDebugUnitTest`、`:app:testDebugUnitTest`、`:app:assembleDebug`）全量通过。

### 2026-12-25 00:28 (+09:00) — v1.1.91 (VERSION_CODE=93) [M3-15 + 每日发版]
- **目标**：`AI_ROADMAP.md` **M3-15 [P2] `ws.*` WebSocket 实时通信客户端**，并执行 2026-12-25 每日凌晨签名正式版发版。
- **交付内容**：
  - 新增纯 Kotlin 零依赖 RFC 6455 `ScriptWebSocketClient`（`ws://`/`wss://` 握手与 `Sec-WebSocket-Accept` 校验、4 字节强制掩码、7/16/64-bit 变长帧与分片重组、自动回复 Pong、有界 256 条收件队列、带 `ScriptCancellationToken` 毫秒级取消的 `recv` 与非阻塞 `poll`、优雅 `close`/`close_all`）。
  - 接入 `ScriptHost.wsRequest` 并在 `cancelActiveCalls`/`close` 中对称清理所有活跃连接；内置编辑器补充 `ws.connect` 快捷补全。
  - 新增 `ScriptWebSocketClientTest` 本地回环 RFC 6455 服务端端到端契约单测。
- **验证与发版**：通过 `:engine:testDebugUnitTest`、`scripts/verify_gates.sh` 四道质量门禁，并构建已签名 `arm64-v8a` Release APK（`AutoLua_20261225_v1.1.91-arm64-release.apk`，含完整 3 个原生 `.so` 且通过 `apksigner verify`），按用户偏好直接随聊天交付（不上传 APK 至网盘）。

### 2026-12-25 01:41 (+09:00) — v1.1.92 (VERSION_CODE=94) [M2-7]
- **目标**：`AI_ROADMAP.md` **M2-7 [P2] 多点触控手势支持 (`input.pinch` / `input.multi_touch`)**（至此 `AI_ROADMAP.md` 中所有纯 Kotlin/JVM 项均已 100% 清零，剩余项均为 Native C++/NDK 编译项）。
- **交付内容**：
  - 新增 `MultiTouchGestureBridge`，基于 `IMoonClickerService.multiTouchSwipe` 实现 Smoothstep 双指缩放 `pinch`、双指旋转 `rotate`、最多 10 指错峰并发 `multi_touch` 及 `release`/`release_all`/`active_pointers` 对称释放。
  - 接入 `ScriptHost.multiTouchRequest` 并在 `cancelActiveCalls`/`close` 中强制抬起所有在途/按住指针，防止幽灵触点；内置编辑器补充 `input.pinch` 快捷补全。
  - 新增 `MultiTouchGestureBridgeTest` 覆盖缩放/旋转几何精度、多指按住对称释放与取消令牌中断抬起。
- **验证**：`:engine:testDebugUnitTest` 与 `scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 03:05 (+09:00) — v1.1.93 (VERSION_CODE=95) [AUD-B7]
- **目标**：全仓深度审计新登记并立即闭环 `AUDIT_BACKLOG.md` **AUD-B7 [P1] 开机自启配置与状态控制三端对齐（MCP + 统一持久化日志 + 审计闭环）**。
- **交付内容**：
  - 修复 `BootAutoStartCoordinator` 在 `scriptId` 为空时日志未落盘的盲区，新增统一持久化通道 `BOOT_LOG_ID = "_system_boot"`，跨重启可回溯完整开机启动与网络等待轨迹。
  - 在 `WorkbenchServer` 与 `WorkbenchMcpRoutes` 新增 `BootAutoStartController` 及对称 MCP 工具 `get_boot_autostart`、`set_boot_autostart`（带 `SafePath` 路径穿越拦截与脚本存在性校验）、`cancel_boot_autostart`，并接入 `McpAuditStore.AUDITED_WRITE_TOOLS` 与 `BOOT_AUTOSTART` 审计分类。
  - 新增 `WorkbenchBootAutoStartMcpTest` 端到端契约单测，并同步更新 `McpSchemaContractTest` 对称校验与 `docs/mcp-schema-snapshot.json` 快照。
  - 按用户要求重构「扩展组件与引擎」页为模块化卡片布局（`ComponentsAndEnginesHub.kt`，严格沿用 `MoonClickerTheme` 主题色与单色图标），主列表仅展示已安装/下载中组件并支持搜索，将未下载组件与本地/URL 导入统一收纳至右下角 `+` 按钮底部弹窗。
  - 将 OCR（`ocr-pack-arm64-v8a-zip`）与皮卡鱼权重（`pikafish-nnue`）的默认优先下载源接入 AutoLua 官方接口（`https://lua.24356.ccwu.cc/extensions/...` / `https://24356.ccwu.cc/extensions/...`），并保留 GitHub 镜像/官方源自动回退。
  - 将默认脚本订阅切换为 `https://24356.ccwu.cc/scripts/feed.xml`（自动回退 `https://lua.24356.ccwu.cc/scripts/feed.xml` 并平滑迁移旧默认订阅），新增 Atom 1.0 XML 解析器与内网/回环 `enclosure` 链接自动重写为公网 origin，补充 `ScriptSubscriptionAtomFeedTest` 端到端单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 03:45 (+09:00) — v1.1.94 (VERSION_CODE=96) [AUD-B8]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B8 [P1] 远程脚本订阅全生命周期对称治理与 MCP 闭环**。
- **交付内容**：
  - 在 `ScriptSubscriptionManager` 新增 `requireHttpUrl` 协议白名单校验（拒绝 `file://` 等非法协议与控制字符）、`addSubscription(syncNow)` 可选即时同步以及 `SUB_ADD`/`SUB_UPDATE`/`SUB_REMOVE` 持久化事件日志落盘，并将 `removeSubscription` 升级为返回 `Boolean` 对称反馈是否存在。
  - 在 `WorkbenchServer`、`WorkbenchMcpRoutes` 与 `McpAuditAndErrors` 新增对称 MCP 工具 `add_subscription`、`remove_subscription`、`rollback_subscription_script`（含 `SafePath` 路径穿越拦截），在 `list_subscriptions` 输出可用回滚快照摘要，并将三者接入 `McpAuditStore.AUDITED_WRITE_TOOLS` 与 `SUBSCRIPTION` 审计分类。
  - 新增 `WorkbenchSubscriptionMcpTest` 端到端契约单测，并更新 `McpSchemaContractTest` 对称性断言与 `docs/mcp-schema-snapshot.json`（52 个工具）。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 04:55 (+09:00) — v1.1.95 (VERSION_CODE=97) [AUD-B9]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B9 [P1] 扩展组件与内置引擎安全路径校验、持久化日志与 MCP 观测闭环**。
- **交付内容**：
  - 修复 `CustomComponentManager.exportToZip`/`delete` 缺少 `SafePath` 校验与删除不存在目录返回 `true` 的缺陷，新增统一持久化日志通道 `COMPONENT_LOG_ID = "_system_components"`。
  - 在 `WorkbenchServer` 注入 `PikafishNnueManager` 与 `CustomComponentManager`，新增 `ExtensionsController` 与对称 MCP 工具 `list_components`、`delete_component`，并接入 `McpAuditStore.AUDITED_WRITE_TOOLS` 与 `COMPONENT` 审计分类。
  - 新增 `WorkbenchComponentsMcpTest` 端到端契约单测，并同步更新 `McpSchemaContractTest` 与 `docs/mcp-schema-snapshot.json`（54 个工具）。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 06:06 (+09:00) — v1.1.96 (VERSION_CODE=98) [AUD-B10]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B10 [P1] 自定义组件解压安全上限、ZipSlip 显式拦截、残留清理与全生命周期日志**。
- **交付内容**：
  - 将 `CustomComponentManager.importFromZip` 改为统一通过 `SafePath.resolve` 显式拒绝 `../` 路径穿越（不再静默跳过），并新增 `MAX_ZIP_ENTRIES=1000` 与 `MAX_EXTRACT_BYTES=256MB` 解压炸弹上限；同步加固 `importSingleFile` 路径与体积边界。
  - 新增 `cleanupOrphanTemps()` 对称清理中断遗留的 `*.tmp` 与 `url_download_*.part`，并在导入成功/失败/取消全链路写入 `_system_components` 持久化日志。
  - 新增 `CustomComponentManagerSecurityTest` 端到端契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 06:44 (+09:00) — v1.1.97 (VERSION_CODE=99) [AUD-B11]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B11 [P1] 皮卡鱼 NNUE 解压安全上限、本地导入失败日志、孤儿临时清理与元数据原子落盘**。
- **交付内容**：
  - 将 `PikafishNnueManager.extractNnueFromZip` 下沉为可测静态工具，接入 `SafePath.resolve` 路径穿越拦截（`.nnue` 越界抛 `SecurityException`，非 `.nnue` 越界告警跳过），新增 `MAX_ZIP_ENTRIES=1000` 与 `MAX_EXTRACT_BYTES=256MB` 上限及 `closeEntry`/失败删残留保障。
  - 新增 `copyWithLimit` 加固 `importFromStream` 防无限写入，并在导入失败路径补齐 `NNUE_FAIL` 持久化日志。
  - 新增 `cleanupOrphanTemps()` 并在 `clearPartialDownload`、`uninstall` 中对称调用与落盘 `NNUE_CLEANUP` / `NNUE_UNINSTALL`；元数据 `readInstalledMeta`/`writeInstalledMeta` 移除静默吞异常并改为临时文件原子落盘。
  - 新增 `PikafishNnueSecurityTest` 6 项契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 08:06 (+09:00) — v1.1.98 (VERSION_CODE=100) [AUD-B12]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B12 [P1] 脚本删除级联清理、运行历史/组织仓库异常日志与孤儿文件对称回收**。
- **交付内容**：
  - 修复 `ScriptRunHistoryStore` 中 `readFileLocked`/`writeFileLocked` 静默吞异常问题（补齐 `Timber.w`/`Timber.e` 与失败清理 `.tmp`），升级 `clear()` 同步清理 `.json.tmp`，新增 `cleanupOrphanTemps()`（接入 `recoverInterruptedRuns` 自愈流程）与 `pruneOrphans(existingScriptIds)`。
  - 在 `ScriptOrganizationStore` 补齐 `persistLocked` 异常删 `.tmp` 与 `pruneOrphans(existingScriptIds)` 对称回收。
  - 在 `ScriptDetailViewModel.delete()` 中改为确认 `store.delete(script)` 成功后，对称级联清理定时规则、置顶标签、运行历史、运行日志与版本回滚快照，杜绝删脚本后孤儿数据残留。
  - 新增 `ScriptLifecycleCleanupTest` 5 项端到端契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 08:21 (+09:00) — v1.1.99 (VERSION_CODE=101) [AUD-B13]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B13 [P1] 版本快照仓库安全路径校验、回滚解压上限、单条/孤儿回收与启动自愈闭环**。
- **交付内容**：
  - 在 `ScriptVersionSnapshotStore` 新增 `resolveSnapshotZip` 统一经 `SafePath.resolve` 校验快照文件名，拦截被篡改的 `../` `snapshotId`；在 `rollbackToSnapshot` 增加 `MAX_SNAPSHOT_ENTRIES=1000` 与 `MAX_SNAPSHOT_BYTES=128MB` 流式解压上限及 `closeEntry` 保障；修复 `saveHistoryLocked` 写盘失败残留 `.tmp`。
  - 补齐对称 API `deleteSnapshot(scriptId, snapshotId)`、`cleanupOrphanTemps()` 与 `pruneOrphans(existingScriptIds)`，并在 `ScriptSubscriptionManager` 暴露 `deleteRollbackSnapshot` 且于 `recoverInterruptedUpdates()` 自动清理快照孤儿临时文件并记录 `RECOVERY` 日志。
  - 新增 `ScriptVersionSnapshotSecurityTest` 4 项安全与清理契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 10:14 (+09:00) — v1.1.100 (VERSION_CODE=102) [AUD-B14]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B14 [P1] 悬浮截屏仓库重启恢复/对称删除与持久化日志异常可观测、孤儿清理闭环**。
- **交付内容**：
  - 在 `FloatingScreenshotStore` 补齐原子 `.tmp -> .png` 写盘与 `Timber.w` 告警，新增启动自动 `reloadFromDisk()` 实现重启后历史截屏可查，补齐对称 `deleteById()`（含路径穿越拦截与 `SafePath` 校验）、`clearAll()` 与 `cleanupOrphanTemps()`。
  - 在 `PersistentLogStore` 移除读写/裁剪/清理全路径静默吞异常（补齐 `Timber.w` 与失败清理 `.tmp`），升级 `clear()` 同步清理 `.log.tmp`，新增 `cleanupOrphanTemps()` 与 `pruneOrphans(existingScriptIds)`（自动保留 `_` 前缀系统日志通道）。
  - 新增 `StorageObservabilityAndSymmetryTest` 3 项端到端契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 10:51 (+09:00) — v1.1.101 (VERSION_CODE=103) [AUD-B15]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B15 [P1] Workbench 认证并发防重放/高熵令牌安全加固与崩溃日志异常清理闭环**。
- **交付内容**：
  - 加固 `WorkbenchAuthStore`：新增 `synchronized(lock)` 消除多线程并发重放一次性配对令牌与暴力破解计数竞态；PIN 改用 `SecureRandom` 生成，新颁发 Bearer Token 升级为 32 字节（256-bit）`SecureRandom` 十六进制串（向后兼容旧 UUID 令牌）；`isValidToken` 改用 `MessageDigest.isEqual` 常量时间校验；`revokeToken` 返回对称 `Boolean`。
  - 加固 `CrashLogManager`：移除 `readCrashLog`/`parseEntry` 静默吞异常（补齐 `Timber.w`），修复 `writeAtomically` 失败残留 `.tmp`，升级 `deleteCrashLog` 同步删除 `.log.tmp`，新增 `cleanupOrphanTemps()` 并接入 `pruneOldFiles()`。
  - 新增 `AuthAndCrashSecurityTest` 并发防重放与路径安全契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 11:21 (+09:00) — v1.1.102 (VERSION_CODE=104) [AUD-B16]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B16 [P1] MCP 审计日志落盘容错/敏感脱敏扩充与 TLS 证书对称清理闭环**。
- **交付内容**：
  - 加固 `McpAuditStore`：`record`/`readRecent` 补齐 `Timber` 容错降级，防止磁盘异常阻断 MCP 正常返回或坏行导致读取崩溃；`rewriteLocked` 异常时删除 `.tmp`；`clear()` 同步清理 `.jsonl.tmp` 并新增 `cleanupOrphanTemps()`；扩充 `REDACTED_KEYS` 覆盖 `apikey`/`api_key`/`bearer`/`cookie`/`privatekey`/`private_key`/`passphrase`。
  - 加固 `WorkbenchTlsCertificateStore`：写盘失败清理敏感 `.p12.tmp`，新增对称 `clearCertificate()` 与 `cleanupOrphanTemps()`（在 `getOrCreate`/`regenerate` 自动清理遗留 `.tmp`）。
  - 新增 `AuditAndTlsStoreSecurityTest` 契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 12:23 (+09:00) — v1.1.103 (VERSION_CODE=105) [AUD-B17]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B17 [P1] 模板与脚本资源/变量仓库路径安全、原子落盘、并发互斥与孤儿临时清理闭环**。
- **交付内容**：
  - 加固 `TemplateStore`：`write`/`delete` 强制经 `SafePath.resolve` 阻止路径穿越（含被篡改的 `templates.json` 键）；引入 `ioLock` 互斥锁与原子 `.tmp` 落盘（元数据写失败自动回滚新图并清理 `.tmp`）；`scanOrphans` 防范符号链接越界并补齐 `Timber.w` 异常观测；支持 `overwrite` 原子替换并新增 `cleanupOrphanTemps()`。
  - 升级 `ScriptAssetRepository`：`writeTemplate(..., overwrite = true)` 改走 `TemplateStore.write(..., overwrite = true)` 消除先删后写的数据丢失窗口；`listAssets` 过滤越界符号链接；暴露 `cleanupOrphanTemps()`。
  - 加固 `ScriptVariableRepository`：引入 `ioLock` 消除 UI/MCP 并发修改 `main.lua` 竞态，升级为 `main.lua.tmp` 原子落盘并补齐 `Timber.w` 日志与 `cleanupOrphanTemps()`。
  - 新增 `TemplateAndVariableStoreSecurityTest` 3 项安全/并发/原子性契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 13:55 (+09:00) — v1.1.104 (VERSION_CODE=106) [AUD-B18]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B18 [P1] 脚本仓库原子落盘/边界安全删除与 ZIP 导入导出防泄露清理闭环**。
- **交付内容**：
  - 加固 `ScriptStore`：`writeSource` 接入 `writeLock` 与 `writeTextAtomically` 原子写盘（失败自动清理 `.tmp`）；`readSource` 补齐 `Timber.w` 观测；`templates()` 过滤符号链接越界；`delete` 经 `safeDeleteScriptDir`（`SafePath` + 规范路径边界校验）防止误删 `root` 或越界目录；`init` 自动调用 `ScriptArchive.cleanupOrphanStagingDirs(root)` 回收过期孤儿暂存。
  - 加固 `ScriptArchive`：`extractZip` 以 `try/finally` 保障每次循环均调用 `zip.closeEntry()`；`import` 异常出口强制回收 `stagingDir` 防泄露；`ensureUniqueId` 原子写盘 `script.json`；`export` 过滤 `*.tmp` 临时文件并拦截越界符号链接；补齐 `readMeta`/`moveToDestination` 的 `Timber.w` 日志并新增 `cleanupOrphanStagingDirs()`。
  - 新增 `ScriptStoreAndArchiveSecurityTest` 3 项安全/原子性/孤儿清理契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 14:18 (+09:00) — v1.1.105 (VERSION_CODE=107) [AUD-B19]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B19 [P1] 整机备份归档安全导出/配置 JSON 预检与原子事务崩溃恢复保护闭环**。
- **交付内容**：
  - 加固 `AtomicScriptTransaction`：新增 `MCBACKUP_IMPORT_PREFIX` 纳入 `isInternalDirName` 及崩溃恢复清理，修复恢复失败时误删备份目录与事务日志的数据丢失隐患，清理 `.sub-tx-*.json.tmp` 并补齐 `Timber.w` 日志与 `ScriptStore.writeTextAtomically` 原子日志写入。
  - 加固 `FullBackupArchive`：`export` 过滤越界符号链接与 `.tmp`；`inspect`/`extractZipSecurely` 保障每次 `zip.closeEntry()` 释放；`import` 在覆盖全局 KV、分组配置与订阅源前强制校验合法 JSON Object/Array，损坏时记录告警并保留既有配置；统一原子写盘并新增 `cleanupOrphanStagingDirs()`。
  - 新增 `BackupAndTransactionSecurityTest` 3 项安全/恢复契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 15:37 (+09:00) — v1.1.106 (VERSION_CODE=108) [AUD-B20]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B20 [P1] 定时调度器并发互斥、纯 Kotlin JSON 编解码、路径穿越拦截与孤儿规则清理闭环**。
- **交付内容**：
  - 加固 `ScriptScheduler`：引入 `stateLock` 串行化全部定时状态变更与落盘（`checkDueSchedules` 在锁外派发异步任务避免锁反转），修复 `dispatchScheduledStartAsync` 捕获 `CancellationException` 隐患；补齐 `alarmManager.cancel` 与 `readEnvironmentSnapshot` 的 `Timber.w` 观测。
  - 将定时规则 JSON 序列化迁移至向后兼容的纯函数 `kotlinx.serialization.json`（`encodeSchedulesJson`/`parseSchedulesJson`/`mergeImportedSchedules`/`pruneOrphanSchedules`），强制校验 `isValidScriptId` 拦截空值与 `..`/`/`/`\` 路径穿越注入，并新增对称 `pruneOrphans()` 清理已删除脚本的孤儿定时规则。
  - 新增 `ScriptSchedulerPersistenceTest` 3 项编解码、导入合并/覆盖与孤儿清理契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### 2026-12-25 16:26 (+09:00) — v1.1.107 (VERSION_CODE=109) [AUD-B21]
- **目标**：深度审计新登记并闭环 `AUDIT_BACKLOG.md` **AUD-B21 [P1] REPL 管理器虚拟屏防误回收、租约防泄露、对称批量关闭与日志持久化闭环**。
- **交付内容**：
  - 加固 `ReplManager`：在 `init` 向 `VirtualDisplayReclaimer` 注册活跃 REPL 显示器 ID，杜绝孤儿回收误毁 REPL 正在使用的虚拟屏；引入 `resolveReplBaseDir` 经 `SafePath` 拦截非法/路径穿越 `scriptId`；通过 `safeCloseResources` 保障 `session.close()` 异常时 `logJob.cancel()` 与 `shizukuManager.leases.release()` 必然执行；新增对称 `closeAll()` 批量关闭；接入 `PersistentLogStore`（`_system_repl`）落盘 REPL 生命周期事件与 `log(...)` 输出，补齐 `Timber.w` 观测。
  - 加固 `ScriptSession`：为实体屏镜像释放（停止/启动中止路径）补齐 `Timber.w` 异常日志。
  - 新增 `ReplManagerLifecycleTest` 3 项路径安全、租约防泄露与系统日志通道保护契约单测。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁全量通过。

### v1.1.108 (2026-12-25) — AUD-B22 Workbench 文件路由安全边界、REPL 对称批量关闭与服务停服清理
- **严格边界与防误删**：`SafePath` 新增 `isStrictlyInside`；`WorkbenchScriptRoutes` 拦截 `DELETE /files/.` 与 `rename` 指向 `.` 误删脚本根目录，修复 `from==to` 覆盖自删与目录移入自身缺陷，`/tree` 过滤 `.tmp` 与越界符号链接，脚本文本创建与删除统一走 `ScriptStore` 原子/安全接口。
- **原子落盘与防 OOM**：`PUT /scripts/{id}/files/*` 改用 `.tmp` 原子写盘并实施 `32MB` 有界流读取（超限返回 `413`），`WorkbenchVisionRoutes` 模板上传同步实施 `16MB` 上限保护。
- **生命周期对称与可观测性**：`WorkbenchReplRoutes` 新增 `POST /repl/close-all`，`WorkbenchServer.stop()` 同步触发 `replManager.closeAll()` 防租约泄露；`WorkbenchService` 补齐网络回调与 mDNS 幂等注册及 `Timber.w` 异常观测。
- **验证**：新增 `WorkbenchScriptRoutesSecurityTest` 5 项契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.109 (2026-12-25) — AUD-B23 TLS 反向代理并发上限/有界回收与串流边界加固
- **TLS 代理防耗尽与无阻塞回收**：`WorkbenchTlsProxy` 升级为有界 `ThreadPoolExecutor` + 并发连接上限（默认 64），在 `acceptLoop` 提交前无竞态登记 `activeSockets` 并处理 `RejectedExecutionException`，下行转发关闭等待增加 2s 有界超时防线程长期挂死，新增连接计数观测与 `awaitTermination`。
- **串流与手势边界修复**：`WorkbenchDisplayRoutes` 的 H.264 WebSocket 显式重抛 `CancellationException`，`MirrorGesture.toLogical` 防护零/负尺寸崩溃；`WorkbenchStreamSupport` 安全编码 `NaN`/`Infinity` 非有限浮点。
- **验证**：新增 `WorkbenchTlsProxyAndStreamResilienceTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.110 (2026-12-25) — AUD-B24 虚拟屏回收与启动预检取消防泄露、断连租约保护
- **预检镜像防泄露**：`DisplayPreflightChecker.checkAndPrepare` 轮询等待期间若遇协程取消或异常中断，强制对称释放新申请的主屏镜像；`ServiceDisplayPreflightPort` 全路径补齐 `Timber.w` IPC 异常观测。
- **回收器与租约存储加固**：`VirtualDisplayReclaimer` 修复挂起端口误吞 `CancellationException`、断连返回空显示列表误清持久化租约与 `onDisplayCleaned` 回调异常中断循环问题，补齐 `unregisterActiveDisplayProvider` 对称注销；`FileDisplayLeaseStore` 补齐 `.tmp` 失败清理、对称 `clear()` 与 `cleanupOrphanTemps()`。
- **验证**：新增 `DisplayLifecycleHardeningTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.111 (2026-12-25) — AUD-B25 调度与悬浮窗协调器异常隔离、对称注销与残留全屏重置
- **调度协调器容错闭环**：`ScheduleConflictCoordinator` 隔离 `resultNotifier` 异常并落盘日志，避免丢失 `autoStopAtMs`/重试态；`environmentProvider` 异常按条件未满足保守跳过；`port.start`/`stopAndAwait` 显式重抛 `CancellationException`，业务/IPC 异常统一转入失败重试与告警闭环。
- **悬浮窗协调器对称治理**：`OverlayMirrorCoordinator` 新增带引用身份校验的对称 `unregisterScreenOffDismisser`、残留全屏状态应急恢复 `forceResetFullscreenState` 与 `Timber.w` 观测。
- **验证**：新增 `CoordinatorResilienceTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.112 (2026-12-25) — AUD-B26 生命周期钩子并发 KV 加固与开机自启网络等待防挂死
- **生命周期钩子并发与安全加固**：`ScriptLifecycleHooks` 为 `mutateKv` 引入按目录粒度的并发互斥锁与失败 `.tmp` 清理，补齐 KV 与 `main.lua` 读取 `Timber.w` 观测及 `cleanupOrphanTemps` 对称清理；`defaultWebhookPost` 禁用自动 HTTP 重定向（`instanceFollowRedirects = false`）防 SSRF 与自定义请求头泄露。
- **开机自启协调器状态收敛与防挂死**：`BootAutoStartCoordinator` 以 `jobLock` 保护 `trigger`/`cancel` 竞态、修正循环存活检查为 `currentCoroutineContext().isActive`，并将网络/后端/脚本启动的非取消异常统一收敛为 `FAILED` 状态与持久化日志；`AndroidBootNetworkGate` 通过 `AtomicBoolean` 消除双恢复竞态并在 `registerDefaultNetworkCallback` 失败时自动降级轮询兜底。
- **验证**：新增 `LifecycleAndBootHardeningTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.113 (2026-12-25) — AUD-B27 脚本 HTTP 有界流读/Cookie 防伪造与 KV 外部写入热感知
- **HTTP 客户端安全与防 OOM**：`ScriptHttpClient` 新增可取消有界内存响应读取（默认 8MB）与流式下载上限（默认 256MB）、唯一 `.part` 临时文件与 `cleanupOrphanTemps()`；拦截请求头及 multipart CRLF 注入；按 RFC 6265 拒绝跨域 `Set-Cookie` 注入并修复 Cookie 路径段精确匹配，补齐 Cookie 持久化异常 `Timber.w` 观测与 `.tmp` 清理。
- **KV 存储实时一致性与容错**：`ScriptKvStore` 缓存绑定磁盘元信息（`exists`/`lastModified`/`length`），运行中脚本可即时感知悬浮窗调参（`ui_param.*`）与生命周期钩子（`_lifecycle.*`）的外部落盘更新；采用写时复制防止写盘失败污染内存、异常清理 `.tmp`、`dispatch` 返回结构化错误 JSON 并新增 `cleanupOrphanTemps()`。
- **验证**：新增 `HttpAndKvHardeningTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁与 `:engine:testDebugUnitTest` 全部通过。

### v1.1.114 (2026-12-25) — AUD-B28 WebSocket 握手/控制帧加固与沙盒文件系统防自毁隔离
- **WebSocket 协议与内存防泄漏**：`ScriptWebSocketClient` 新增握手单行 16KB / 头数 128 上限、URL CRLF 拦截、RFC 6455 控制帧不可分片与 ≤125B 校验，以及 `pruneClosedConnections()` / `prune_closed` 自动与对称回收过期关闭连接句柄。
- **沙盒文件系统安全与原子化**：`ScriptFileSystem` 修复自重命名删文件与自拷贝截断清零缺陷、拦截目录移入自身、升级 `copy` 为 `.tmp` 原子替换、`list`/`zip` 过滤越界符号链接与 `.tmp` 并补齐 `zip` 总字节上限、`unzip` 超限/取消自动删除半截残片且 `try/finally` 释放 `closeEntry`，补齐 `Timber.w` 观测与 `cleanupOrphanTemps()`。
- **验证**：新增 `WebSocketAndFileSystemHardeningTest` 端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁与 `:engine:testDebugUnitTest` 全部通过。

### v1.1.115 (2026-12-26) — AUD-B29 UCI 引擎队列/注入防护与 OCR 模型包原子回滚
- **UCI 引擎安全与生命周期闭环**：`UciEngineManager` 补齐最大并发会话上限（`4`）与有界输出队列（`8192` 行）防子进程刷屏 OOM，拦截 `start`/`bestmove`/`command` 中的 `\r`/`\n` 协议注入，并新增 `pruneDeadSessions()` 与 EOF 死会话自动清理。
- **OCR 模型包安装器原子化与校验**：`OcrPackInstaller` 增加损坏 ZIP 暂存目录清理、`.bak` 备份与失败自动回滚、新增 `hasCompleteFiles()` 完整文件非空校验、`512MB` 下载体积上限、`httpDownload` 协议校验与断流保护、`Timber.w` 观测以及对称 `cleanupOrphanTemps()`。
- **验证**：新增 `UciAndOcrHardeningTest` 端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁与 `:engine:testDebugUnitTest` 全部通过。
- **每日自动发版（2026-12-26）**：构建签名 Release 包 `AutoLua_20261226.apk`（`v1.1.115` / `versionCode=117`，3.6 MB，SHA-256 `95a427ba922c811603e6fc29681ed0c69aa84d2464b93ee55a3f367bf92dd766`），已上传至谷歌云盘 `xq` 目录（[AutoLua_20261226.apk](https://drive.google.com/file/d/1jgoXJsLTj4z9H4i-P__zTPKDPODDUtZs/view?usp=drivesdk)）。

### v1.1.116 (2026-12-26) — AUD-B30 常驻 Shell 有界输出与通道故障切换原子激活加固
- **常驻 Shell 稳定性与防 OOM**：`PersistentShellSession` 新增 `maxOutputChars`（默认 1MB）有界截断与完整管道排空（防大输出 OOM 且不污染后续命令）、改用 16 线程有界读取池并容错饱和拒绝、拦截 NUL 字符命令、强杀回收等待与 `Timber.w` 观测。
- **通道故障切换原子性与防竞态**：`ChannelFailoverController` 全路径显式传播 `CancellationException`，修复 `activateChannel` 抛异常时仍误改 `activeMode` 的状态失步缺陷（降级自动跳过坏候选继续回退，回切失败保留降级态并落盘日志），引入 `heartbeatGeneration` 消除快速启停心跳的 ABA 竞态。
- **验证**：新增 `BackendChannelAndShellHardeningTest` 3 项端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.117 (2026-12-26) — AUD-B31 镜像地址严格校验与断点续传安全上限/原子元数据闭环
- **镜像解析安全加固**：`DownloadMirrorResolver.isValidHttpUrl` 改用 `URI` 严格校验非空 `host`、协议白名单与空白/控制字符（CRLF）拦截。
- **断点续传防超限与防损坏**：`ResumableMirrorDownloader` 新增 `maxDownloadBytes`（默认 512MB）响应头与流式双上限及超限自动清片、`If-Range`/`User-Agent` 防 CRLF 注入、HTTP `206` 缺失 `Content-Range` 起始偏移自动安全重置重下、`.meta.json` 原子 `.tmp` 落盘、`Timber.w` 观测与对称 `cleanupOrphanTemps()`。
- **验证**：新增 `MirrorDownloaderHardeningTest` 端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

### v1.1.118 (2026-12-26) — AUD-B32 应用内更新有界读取、文件名清洗与异常隔离加固
- **发布元数据解析与防 OOM**：`GitHubReleases` 修复超大版本号整数溢出崩溃、过滤空 `sha256:` 避免误报损坏，并为 `httpGet` 增加 `2MB` 有界响应读取与 http/https 协议校验。
- **更新下载器安全与状态容错**：`UpdateDownloader` 新增 `sanitizeApkFileName` 拦截远端资产路径穿越、校验下载地址协议、隔离 `backend.enqueue`/`remove`/`query` 与 `onVerified` 回调异常（确保 `cancel()` 必清本地状态、通知权限异常不破坏 `Ready` 态），并在 `SystemDownloadBackend.open` 补齐 `SecurityException` 容错与 `Timber.w` 观测。
- **验证**：新增 `UpdateHardeningTest` 端到端契约单测，全量 `scripts/verify_gates.sh` 四道门禁通过。

## v1.1.128 (2026-12-26) — AUD-B42：脚本快照/整机备份/归档与原子事务防符号链接越界、防 OOM 与异常隔离
- **根因与风险**：`ScriptVersionSnapshotStore.collectTrackedFiles` 未校验规范路径存在符号链接越界打包隐患，且指纹计算与目录 diff 使用整文件 `readBytes()` 存在大资产 OOM 风险；`FullBackupArchive.import` 读取解压后的清单与配置文件未限制体积，且 `onImportSchedules` 未校验 JSON 与隔离异常导致已提交脚本被误报整包失败；`ScriptArchive.sanitizeId` 未剥离 Windows 反斜杠路径；`AtomicScriptTransaction` 校验暂存文件与恢复事务日志缺少体积上限，且目录复制失败可能残留半截目标。
- **核心改动**：
  1. `ScriptVersionSnapshotStore.kt`：增加规范路径越界过滤、流式 SHA-256 与分块 `filesContentEquals`、`try/finally` `closeEntry()`、索引写盘失败清理未登记 ZIP、`2MB` 历史读上限与 `rollbackToSnapshot` 参数钳制。
  2. `FullBackupArchive.kt`：统一 `readBoundedUtf8` 有界读取、`schedules.json` 数组预检与 `onImportSchedules` 异常隔离（写入 `warnings`）、条目控制字符拦截及 `mergeSubscriptionsJson` 非对象元素容错。
  3. `ScriptArchive.kt` & `AtomicScriptTransaction.kt`：`sanitizeId` 剥离 Unix/Windows 路径与大小写 `.zip`、`readMeta`/`verifyStagingScriptDir`/`recoverInterruptedTransactions` 体积上限保护及 `moveOrCopyDir` 失败清理。
  4. 新增 `ScriptArchiveAndSnapshotHardeningTest.kt` 覆盖符号链接隔离、分块对比、调度回调异常隔离、控制字符拦截与超大元数据/日志防护。
- **验证**：`scripts/verify_gates.sh` 四道质量门禁（含 Gate 4 `.so` 完整性校验）全通过。

## v1.1.129 (2026-12-26) — AUD-B43：Shizuku 体检状态精细化诊断、一键直连与权限系统查询异常防护
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B43）
- **【改动摘要】** 加固 `KeepAliveHealthChecker`（新增 `HealthFixAction.CONNECT_SHIZUKU`，区分 6 种 `ShizukuConnectionStatus` 消除按需待命 `DISCONNECTED` 误报缺失、小米/HyperOS 指引补充「USB 调试（安全设置）」与 Shizuku 自启动提示、`collectSnapshot` 系统查询 `runCatching` + `Timber.w` 防 OEM 异常、`launchFixAction` 失败日志）、`HealthCheckViewModel`（响应 `CONNECT_SHIZUKU` 主动拉起服务、修复 `initialValue` 工作模式硬编码、`refresh()` 透传 `CancellationException`）、`PermissionManager`（系统设置与权限查询异常防护）及 `SystemHealthEvaluator`（按状态输出精准 Shizuku 阻塞原因），补齐 `PermissionHealthHardeningTest` 契约单测。版本递增至 `1.1.129` (`VERSION_CODE=131`)。
- **【修改文件】** `KeepAliveHealthChecker.kt`、`HealthCheckViewModel.kt`、`PermissionManager.kt`、`SystemHealthService.kt`、`PermissionHealthHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.130 (2026-12-26) — AUD-B44：运行历史/分组标签/持久化日志/日志导出与 PNG 裁图并发、有界读与防像素炸弹加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B44）
- **【改动摘要】** 加固 `ScriptRunHistoryStore`（规范化锁键消除读写与恢复/回收竞态、钳制 `maxRecordsPerScript >= 1`、`4MB` 读盘上限防 OOM、`AtomicLong` 原子修订号、`SafePath.resolve`）、`ScriptOrganizationStore`（`addTag`/`removeTag` 锁内原子化防并发丢标签、控制字符清洗、`2MB` 读盘上限、`cleanupOrphanTemps()`）、`PersistentLogStore`（规范化锁键、非正数参数钳制、CRLF 与 `8192` 字符单行截断、`RandomAccessFile` 尾部有界读防 OOM）、`ScriptLogExporter`（`maxFiles >= 1` 钳制、失败清理 `.tmp` 与 `Timber.w` 观测、头部 CRLF 清洗）及 `PngCropper`（`Long` 防 ROI 整数溢出、`32MB` 上限与 PNG IHDR/`inJustDecodeBounds` `16M` 像素炸弹前置阻断），新增 `ScriptStoresAndCropperHardeningTest` 契约单测。版本递增至 `1.1.130` (`VERSION_CODE=132`)。
- **【修改文件】** `ScriptRunHistoryStore.kt`、`ScriptOrganizationStore.kt`、`PersistentLogStore.kt`、`ScriptLogExporter.kt`、`PngCropper.kt`、`ScriptStoresAndCropperHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.131 (2026-12-26) — AUD-B45：变量规则防代码注入、节点选择器防栈溢出与语法预检安全边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B45）
- **【改动摘要】** 加固 `ScriptVariableRule`（拦截 Lua 保留关键字与 `NaN`/`Infinity`、清洗 `-- @var` 规则注释 `label`/`options` 换行与控制字符防代码注入、补齐 `\r`/`\u0000` 转义并修复 `unquoteLuaValue` 单趟反转义顺序缺陷）、`NodeSelectorHelper`（损坏 JSON 安全降级与 `Timber.w`、`MAX_PARSE_DEPTH=128`/`MAX_TOTAL_NODES=10000` 预算、迭代式 DFS `findAll`/`findOne`、`clickableParent` 防环及 `boundsInside` `Long` 防溢出）及 `LuaSyntaxChecker`（`8MB` 源码/文件上限、`500` 文件上限与 `SafePath.isStrictlyInside` 越界符号链接过滤），新增 `ScriptParsingAndSelectorHardeningTest` 契约单测。版本递增至 `1.1.131` (`VERSION_CODE=133`)。
- **【修改文件】** `ScriptVariableRule.kt`、`NodeSelectorHelper.kt`、`LuaSyntaxChecker.kt`、`ScriptParsingAndSelectorHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.132 (2026-12-26) — AUD-B46：核心 UI ViewModel 协程取消透传、刷新态防卡死与备份暂存上限加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B46）
- **【改动摘要】** 新增 `ViewModelCoroutines.kt`（`runCatchingNonCancellation` 严格透传 `CancellationException`、`resetRefreshingAfterDelay` 保障延迟取消必复位刷新态、`copyStreamWithLimit` 有界流拷贝），同步加固 `DisplaysViewModel`（`refreshJob` 取消重叠刷新、刷新态防卡死与失败观测）、`SettingsViewModel`（取消透传、悬浮窗权限 OEM 防护及 `WorkbenchService` 前台启动异常隔离）、`ScriptsViewModel`（全链路导入/订阅/回滚/备份异常隔离与 `256MB` 备份暂存上限）及 `ScriptDetailViewModel`（导出与模板删除取消透传与日志观测），新增 `ViewModelCoroutineHardeningTest` 契约单测。版本递增至 `1.1.132` (`VERSION_CODE=134`)。
- **【修改文件】** `ViewModelCoroutines.kt`、`DisplaysViewModel.kt`、`SettingsViewModel.kt`、`ScriptsViewModel.kt`、`ScriptDetailViewModel.kt`、`ViewModelCoroutineHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.133 (2026-12-26) — AUD-B47：引擎脚本桥接层防越界读取、非有限手势拦截与剪贴板恢复容错加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B47）
- **【改动摘要】** 加固 `LuaErrorFormatter`（`resolveSafeScriptFile` 规范路径 containment 防越界读取、`4MB` 源码上下文上限与 `radius` `[0,50]` 钳制、`Timber.w` 观测）、`MultiTouchGestureBridge`（`pinch`/`rotate`/`multi_touch` 全面 `isFinite()` 校验、单轨迹 `256` 点上限，以及错峰手势取消时立即释放已注入在途指针防幽灵触点）、`ScriptCryptoBridge`（`maxInputBytes >= 1` 钳制、`constant_time_equals` 与 `verify_hmac` 长度上限校验、Base64 填充 4 字节对齐校验）及 `UnicodeTextInputHelper`（隔离无障碍/ASCII 通道 OEM 异常确保平滑降级，捕获 `getClipboard` 与 `finally` 剪贴板恢复异常），新增 `EngineScriptBridgesHardeningTest` 契约单测。版本递增至 `1.1.133` (`VERSION_CODE=135`)。
- **【修改文件】** `LuaErrorDiagnostic.kt`、`MultiTouchGestureBridge.kt`、`ScriptCryptoBridge.kt`、`UnicodeTextInputHelper.kt`、`EngineScriptBridgesHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.134 (2026-12-26) — AUD-B48：引擎网络客户端、KV 存储与取消令牌边界/协议/并发加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B48）
- **【改动摘要】** 加固 `ScriptHttpClient`（构造上限钳制、Cookie 罐 `2MB` 读盘上限、`Max-Age` 10 年钳制防 `Long` 溢出回绕、拒绝单标签顶级域 `Domain=com` 通配 Cookie、`resolveSandboxFile` 异常与根路径防护）、`ScriptWebSocketClient`（非正数构造上限钳制、`AtomicReference<Socket>` 取消可见性、严格 HTTP `101` 状态行正则校验、拦截孤立续帧与未完成分片重入及 `Long` 防溢出）、`ScriptKvStore`（`8MB` 文件/`2MB` 单值上限、损坏 JSON `Timber.w` 告警与 `onDefaultRemoved` 异常隔离）及 `ScriptCancellationToken`（独立节点身份防相同引用误注销与 `Timber.w` 异常观测），新增 `EngineNetworkAndKvHardeningTest` 契约单测。版本递增至 `1.1.134` (`VERSION_CODE=136`)。
- **【修改文件】** `ScriptHttpClient.kt`、`ScriptWebSocketClient.kt`、`ScriptKvStore.kt`、`ScriptCancellationToken.kt`、`EngineNetworkAndKvHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.135 (2026-12-26) — AUD-B49：引擎文件系统、应用控制与设备桥接层上限/防死锁/非有限参数加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B49）
- **【改动摘要】** 加固 `ScriptFileSystem`（追加写累计体积上限阻断无限膨胀、4 项构造上限钳制、重命名 `.bak.tmp` 备份与失败自动回滚、拒绝非末尾 Base64 填充及规范路径异常隔离）、`AppControlBridge`（`execShellBounded` 异步有界排空 `1MB` + 3 秒硬超时防 `su`/`dumpsys` 管道死锁、`dispatch` 与各分支补齐异常隔离及 `Timber.w` 观测）及 `DeviceBridge`（`parseVolumeLevel`/`parseBrightnessLevel` 拦截 `NaN%`/`Infinity%` 防崩溃、`dispatch` 隔离适配器 OEM 异常、`runOnMainSync` 中断恢复与 `AndroidDeviceSystemAdapter.playTone` 并发 `ToneGenerator` 释放防泄漏），新增 `EngineFsAppDeviceHardeningTest` 契约单测。版本递增至 `1.1.135` (`VERSION_CODE=137`)。
- **【修改文件】** `ScriptFileSystem.kt`、`AppControlBridge.kt`、`DeviceBridge.kt`、`EngineFsAppDeviceHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.136 (2026-12-26) — AUD-B50：引擎主密钥空明文修复、OCR 安装防炸弹与 UCI 解析/预算边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B50）
- **【改动摘要】** 加固 `KeystoreSecretCipher`（修复空明文 28 字节 AES-GCM 密文误判截断缺陷、同步初始化 `cachedDefault` 并补齐 `Timber.w` 观测）、`OcrPackInstaller`（钳制非正数 `maxDownloadBytes`、前置校验 `download.length`、解压阶段累加拦截 Zip 炸弹并清理暂存目录、`exportToZip` 补齐 `try/finally` `closeEntry()`）、`UciMultiPvSupport`（过滤 `NaN`/`Infinity` `urgencyFactor`、忽略 `info string` 调试行、`sanitizeOptionPath` 拦截全量 ASCII 控制字符）及 `UciJson`（`MAX_PARSE_DEPTH=64` 与 `2MB` 长度上限防栈溢出/OOM、`optDouble` 过滤非有限浮点），新增 `EngineSecurityOcrUciHardeningTest` 契约单测。版本递增至 `1.1.136` (`VERSION_CODE=138`)。
- **【修改文件】** `KeystoreSecretCipher.kt`、`OcrPackInstaller.kt`、`UciMultiPvSupport.kt`、`UciJson.kt`、`EngineSecurityOcrUciHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.137 (2026-12-26) — AUD-B51：引擎执行器/REPL 会话防泄漏、截屏异常释放与 MCP 视图树迭代防护
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B51）
- **【改动摘要】** 加固 `ScriptEngine`（`stop()` 锁外清理并逐项异常隔离 + `finally` 必然注销防 `DisplayBusy` 卡死、`launch()` 失败对称关闭 `scriptHost`、`start()` 异常兜底注销）、`ReplSession`（`close()` 先取消在途调用并用 `try/finally` 必唤醒 `pending` 与复位 `isOpen`、`eval()` 取消对称清理 `pending`、`launch()`/`open()` 失败对称关闭 `replHost`）、`DisplayScreenshot`（全路径异常释放物理屏镜像与 `BitmapFramePool`、`AtomicBoolean` 单次恢复防重入崩溃与 `HandlerThread` 异常隔离、`maxEdge` 下界钳制）及 `McpViewTree`（畸形 JSON/非原始类型字段安全降级、显式迭代栈防深树 `StackOverflowError` 与深度/节点/输出预算限制），新增 `EngineAndWorkbenchHardeningTest` 契约单测。版本递增至 `1.1.137` (`VERSION_CODE=139`)。
- **【修改文件】** `ScriptEngine.kt`、`ReplSession.kt`、`DisplayScreenshot.kt`、`McpViewTree.kt`、`EngineAndWorkbenchHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.138 (2026-12-27) — M9-1：无线 ADB 密钥持久化、mDNS 端口发现与 TLS+SPAKE2 配对客户端
- **【优先级】** P1 新特性路线图推进（`AI_ROADMAP.md` M9-1）
- **【改动摘要】** 新增 `adb/` 模块零第三方依赖落地免 Shizuku 无线 ADB 基础设施：`AdbKeyStore`（RSA-2048 密钥与 X.509 v3 证书 PKCS#12 原子落盘、AOSP 524 字节 `android_pubkey` 编码、AUTH 令牌签名与对称清理/孤儿回收）、`AdbMdnsDiscovery` + `AdbMdnsEndpointRegistry`（Android 11+ `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp` mDNS 端口自动发现、本机地址过滤与对称启停）及 `AdbPairingProtocol`（6 字节协议帧、8192 字节 `AdbPeerInfo`、HKDF-SHA256 + AES-128-GCM 会话加密、纯 Kotlin Ed25519-SHA512 SPAKE2 握手与 TLSv1.3 `AdbPairingClient`），新增 `WirelessAdbPairingTest` 端到端回环契约单测。版本递增至 `1.1.138` (`VERSION_CODE=140`)。
- **【修改文件】** `AdbKeyStore.kt`、`AdbMdnsDiscovery.kt`、`AdbPairingProtocol.kt`、`WirelessAdbPairingTest.kt`、`version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`
- **【每日发版 2026-12-27】** 已构建签名 Release 包 `AutoLua_20261227.apk`（`v1.1.138` / `VERSION_CODE=140`，`7.9 MB`，含完整 `libmoonclicker_native.so`/`libc++_shared.so`/`libpikafish.so`，SHA-256 `b8f3629eae889d48aa4334caa533adb77e8c4451b97cbbd4aab9b37703014ed4`）；调用谷歌云盘上传时因内置完整 Native 库后体积达 `7.9 MB`（Base64 约 `10.5 MB`）触发单请求 413 体积上限未能自动上传，APK 已留存待后续或手动上传。

## v1.1.139 (2026-12-27) — M9-2：内置无线 ADB 协议客户端与 `app_process` 自举常驻服务
- **【优先级】** P1 新特性路线图推进（`AI_ROADMAP.md` M9-2）
- **【改动摘要】** 落地 `AdbProtocolClient`（24 字节小端 ADB 帧校验、Android 11+ `A_STLS` TLSv1.3 升级与 Android 10 `AUTH` RSA 签名双模式握手、`execShell` 有界输出与对称 `A_CLSE`）、`WirelessAdbBootstrap`（严格防 Shell 注入的 `app_process` 自举/停止/状态命令构造、恒定时间令牌 `WirelessAdbBinderReceiver` 及 `WirelessAdbBootstrapper` 一键拉起与对称停止）与 `WirelessAdbServerMain`（UID 2000 `shell` 进程内实例化 `MoonClickerService`、落盘 PID 并经 `ContentProvider` 回传 Binder），新增 `WirelessAdbProtocolAndBootstrapTest` 端到端回环契约单测。版本递增至 `1.1.139` (`VERSION_CODE=141`)。
- **【修改文件】** `AdbProtocolClient.kt`、`WirelessAdbBootstrap.kt`、`WirelessAdbServerMain.kt`、`WirelessAdbProtocolAndBootstrapTest.kt`、`version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.140 (2026-12-27) — AUD-B52：引擎服务层触控指针、显示消费者、GLES 休眠与 H264 参数集加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B52）
- **【改动摘要】** 加固 `TouchPointers`（修复奇数坐标错位、浮点漂移漏终点与超长时长溢出、`ACTION_DOWN` 失败回滚与 `ACTION_UP` `finally` 防幽灵触点、新增对称 `cancelDisplay`/`cancelAll`）、`InputInjector`/`DisplayControl`/`MoonClickerService`（`MotionEvent.recycle()` `finally` 保障、shell 旋转 3 秒超时强杀、虚拟屏与服务销毁对称清理）、`DisplaySinks`（`holdAwake`/`linkToDeath` 失败回滚、逐项隔离 `unlinkToDeath`/`detachSurface`/`releaseAwake` 防唤醒锁泄漏、新增 `detachAll`/`activeSinkCount`）、`GlesIdleSleepController`（默认单调时钟、隔离回调/取消器/调度器异常、新增对称 `clearAll`）及 `ParameterSetPrepender`（`@Volatile` 防御拷贝、空/超 `64KB` 配置拦截、关键帧 SPS/PPS 去重与对称 `reset`），新增 `EngineServiceHardeningTest` 契约单测。版本递增至 `1.1.140` (`VERSION_CODE=142`)。
- **【修改文件】** `TouchPointers.kt`、`InputInjector.kt`、`DisplayControl.kt`、`DisplaySinks.kt`、`GlesIdleSleepController.kt`、`ParameterSetPrepender.kt`、`MoonClickerService.kt`、`EngineServiceHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.141 (2026-12-27) — AUD-B53：引擎镜像引用计数防泄漏、静音原子仓库、视图树回收与状态机终态锁存
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B53）
- **【改动摘要】** 修复 `DisplayMirroring` 在 Android < 14（API < 34）下重复 `acquireDisplayMirror` 漏判 Legacy 镜像导致旧 SurfaceControl/GLES 泄漏及引用计数重置的缺陷，抽出同步 `DisplayMirrorRegistry` 并补齐尺寸校验、回滚隔离与对称 `releaseAll()`；加固 `AppMuting`（抽出 `AppMutingRecordStore` 1MB 有界读/单条容错/失败清 `.tmp`/孤儿清理与回滚写盘异常隔离）；加固 `ViewTreeQuery`（修复异常后空转定时器与 `HandlerThread` 泄漏、新增 `shutdown()`、单节点异常隔离与 4096 字符截断并接入 `MoonClickerService.destroy()`）；加固 `EngineStateRepository`（终态锁存防迟到 `RUNNING` 回退、错误截断、纯 Kotlin `UciJson.parseArray` 有界解析与单条畸形/非有限容错），新增 `EngineServiceMutingMirrorStateTest`。版本递增至 `1.1.141` (`VERSION_CODE=143`)。
- **【修改文件】** `UciJson.kt`、`DisplayMirroring.kt`、`AppMuting.kt`、`ViewTreeQuery.kt`、`EngineStateRepository.kt`、`MoonClickerService.kt`、`EngineServiceMutingMirrorStateTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.142 (2026-12-27) — M9-3：无线 ADB 通道接入 WorkMode、故障切换与三端健康观测
- **【优先级】** P1 新特性路线图推进（`AI_ROADMAP.md` M9-3）
- **【改动摘要】** 新增 `WorkMode.WIRELESS_ADB`（及 `supportsVirtualDisplay` 统一放行虚拟屏），落地 `WirelessAdbChannelManager` 与 `WirelessAdbBinderProvider`（注册 `${applicationId}.wireless_adb_bridge`）管理配对态、Binder 存活 `DeathRecipient`、原地重连、对称断开与 `PersistentLogStore` 落盘；全链路接入 `ShizukuManager`、`ChannelFailoverController`（故障降级顺序与 `channelDetail` 观测）、`ScriptSession`、`SettingsScreen`、`HealthCheckViewModel`、`KeepAliveHealthChecker`、`SystemHealthService`（文本与 JSON 透出 `wirelessAdb` 状态）及 MCP `get_channel_health`/`get_health_status`/`recover_channel`，新增 `WirelessAdbChannelIntegrationTest` 契约单测。版本递增至 `1.1.142` (`VERSION_CODE=144`)。
- **【修改文件】** `WorkMode.kt`、`WirelessAdbChannelManager.kt`、`ChannelFailoverController.kt`、`ShizukuManager.kt`、`KeepAliveHealthChecker.kt`、`SystemHealthService.kt`、`ScriptSession.kt`、`SettingsScreen.kt`、`HealthCheckViewModel.kt`、`AndroidManifest.xml`、`strings.xml`（默认/简/繁）、`WirelessAdbChannelIntegrationTest.kt`、`version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.143 (2026-12-27) — AUD-B54：引擎虚拟屏并发/帧率、唤醒锁对称释放、H264 防泄漏与 VirtualDevice 有界执行加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B54）
- **【改动摘要】** 加固 `VirtualDisplayLifecycle`（`ConcurrentHashMap` 并发安全、`VirtualDisplayPolicy` 分辨率/DPI/非有限帧率校验、`ManagedDisplay`/`releaseAll` 异常隔离与 `createVirtualDisplay` 异常回收原生 GLES 分发器）、`DisplayGroupWakeLocks`（`DisplayGroupWakeLockRegistry` 幂等释放与对称 `releaseAll()`）、`H264EncoderSink`（独立 `stop()`/`release()` 防硬件编码器永久泄漏、失败路径必释放 `inputSurface`、`H264EncoderConfig` 偶数尺寸/码率/帧率归一化与 `duplicate()` 无损拷贝 CSD、`CancellationException` 透传）、`VirtualDevices`（`VirtualDevicePayloadBuilder` XML 转义与 `64KB`/5s 有界子进程强杀、`Created.close` 幂等与 `finally` 释放关联槽位）及 `DisplayLaunchGeometry`（旋转 `0..3` 归一化与异常观测），新增 `EngineVirtualDisplayAndStreamingHardeningTest` 契约单测。版本递增至 `1.1.143` (`VERSION_CODE=145`)。
- **【修改文件】** `VirtualDisplayLifecycle.kt`、`DisplayGroupWakeLocks.kt`、`VirtualDevices.kt`、`H264EncoderSink.kt`、`DisplayLaunchGeometry.kt`、`EngineVirtualDisplayAndStreamingHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.144 (2026-12-27) — AUD-B55：引擎应用缓存/启动/任务/权限校验与 UserService 租约自动停止对称加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B55）
- **【改动摘要】** 加固 `LauncherAppsCache`（抽出 `LauncherAppFormatter` 清洗 `|` 与控制字符、`MAX_LABEL_LENGTH=128`、空标签回退包名、`synchronized(rebuildLock)` 及 `queryIntentActivities`/逐条 `loadLabel` 异常隔离）、`ActivityLauncher`（`ActivityLaunchValidator` 包名校验与 API 29+ 错误码 `-91`/`-92`/`-95`/`-96` 兼容）、`TaskQuery`（`TaskQueryNormalizer` 过滤非法包名/负 `displayId`/去重并收敛 `getTasks(256)` 替代 `Int.MAX_VALUE`、隔离单条异常）、`PermissionGrants`（`PermissionGrantValidator` 校验、`permissionToOp` 判空与 `Timber.w` 观测）、`UserServiceAutoStopper`（实现 `Closeable` 对称 `close()` 取消观察协程、负数 `grace` 归零、隔离 `stop()` 异常防协程死亡）及 `UserServiceLeases`（新增 `tryRelease()` 与幂等 `acquireHandle(): Closeable`），新增 `EngineServiceAppTaskAndLeaseHardeningTest` 契约单测。版本递增至 `1.1.144` (`VERSION_CODE=146`)。
- **【修改文件】** `LauncherAppsCache.kt`、`ActivityLauncher.kt`、`TaskQuery.kt`、`PermissionGrants.kt`、`UserServiceAutoStopper.kt`、`UserServiceLeases.kt`、`EngineServiceAppTaskAndLeaseHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.145 (2026-12-27) — AUD-B56：工作台视觉/OCR 临时脚本防注入与清理、流编码防 NaN 刷屏与模板仓库有界读加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B56）
- **【改动摘要】** 加固 `VisionTestScript`/`OcrTestScript`（转义全部 `<0x20` 控制字符阻断 Lua 注入、`sanitizeThreshold`/`sanitizeIntervalMs` 防非有限浮点与越界间隔、`.tmp` 原子写盘及对称 `cleanup()`）、`WorkbenchStreamSupport`（先归一化 `toStructValue()` 再做 diff 修复 `Double.NaN` 无限重发并引入 `256KB` `truncateStreamText` 防日志/REPL 刷屏 OOM）、`WorkbenchVisionRoutes`（严格校验 ROI、阈值、间隔与控制字符路径/模板名）及 `TemplateStore`（拦截控制字符名称，为 `templates.json` 与 `scanOrphans` `.lua` 扫描增加 `4MB` 上限防 OOM），新增 `WorkbenchVisionStreamAndTemplateHardeningTest` 契约单测。版本递增至 `1.1.145` (`VERSION_CODE=147`)。
- **【修改文件】** `VisionTestScript.kt`、`OcrTestScript.kt`、`WorkbenchStreamSupport.kt`、`WorkbenchVisionRoutes.kt`、`TemplateStore.kt`、`WorkbenchVisionStreamAndTemplateHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.146 (2026-12-27) — AUD-B57：工作台显示/REPL/脚本路由与脚本资源/变量仓储有界读写、备份回滚与安全校验加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B57）
- **【改动摘要】** 加固 `WorkbenchDisplayRoutes`（拦截负数 `displayId`、H264 流 `size` 长度与正尺寸校验、`MirrorGesture` 非有限坐标防护）、`WorkbenchReplRoutes`/`ReplManager`（`1M` REPL 代码上限与 `client` 清洗、`closeAll` 异常隔离与取消透传、`openLocked` 失败对称回滚会话与租约、控制字符拦截）、`WorkbenchScriptRoutes`（文件下载有界流读防 OOM、`/tree` 并发容错、`rename` 覆盖 `.bak.tmp` 备份回滚防数据丢失、控制字符路径拦截）、`ScriptAssetRepository`（URI/名称控制字符拦截、流式有界读取消除 TOCTOU OOM、`listAssets` 坏链接容错）及 `ScriptVariableRepository`（`main.lua` 8MB 有界读、修复 `"NaN"`/`"Infinity"` 类型误判、控制字符拦截），新增 `WorkbenchRoutesAndRepositoriesHardeningTest` 契约单测。版本递增至 `1.1.146` (`VERSION_CODE=148`)。
- **【修改文件】** `WorkbenchDisplayRoutes.kt`、`WorkbenchReplRoutes.kt`、`WorkbenchScriptRoutes.kt`、`ReplManager.kt`、`ScriptAssetRepository.kt`、`ScriptVariableRepository.kt`、`WorkbenchRoutesAndRepositoriesHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.147 (2026-12-27) — M9-4：无线 ADB 通知栏 6 位配对码直填、免重配一键重连与 OEM 安全开关指引 UI
- **【优先级】** P1 新特性路线图推进（`AI_ROADMAP.md` M9-4）
- **【改动摘要】** 落地 `WirelessAdbPairingService`（前台服务持续运行 mDNS 发现 `_adb-tls-pairing._tcp`/`_adb-tls-connect._tcp`，发布带 `RemoteInput` 6 位配对码直填与对称「停止配对」动作的高优先级通知，支持纯 6 位码及 `配对码:端口` 解析，配对成功后自动触发自举连接并全链路落盘至 `PersistentLogStore`）、纯 JVM 可测 `WirelessAdbPairingCoordinator`/`WirelessAdbPairingCodeParser`/`WirelessAdbOemGuideCatalog`（自动识别小米/HyperOS「USB 调试（安全设置）」、OPPO/一加「禁止权限监控」、vivo/iQOO「USB 模拟点击」与通用 Android 11+ 指引）、`WirelessAdbChannelManager.pair()` 与 `WirelessAdbSetupDialog`/`WirelessAdbSetupViewModel`（全链路接入权限体检页 `HealthCheckScreen` 与设置页 `SettingsScreen`），新增 `WirelessAdbPairingUiAndServiceTest` 契约单测。版本递增至 `1.1.147` (`VERSION_CODE=149`)。
- **【修改文件】** `WirelessAdbPairingService.kt`、`WirelessAdbChannelManager.kt`、`WirelessAdbSetupDialog.kt`、`HealthCheckScreen.kt`、`SettingsScreen.kt`、`AndroidManifest.xml`、`WirelessAdbPairingUiAndServiceTest.kt`、`version.properties`、`AI_ROADMAP.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.148 (2026-12-27) — AUD-B58：路径安全、脚本仓库有界读、预检异常隔离、缩略图/视口与 HUD 遥测边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B58）
- **【改动摘要】** 加固 `SafePath.resolve`（拦截 NUL/控制字符并捕获 `canonicalPath` `IOException`）、`ScriptStore`（`readUtf8Bounded` 为 `main.lua` 8MB 与 `script.json` 1MB 设限防 OOM、`templates` 异常保护与对称 `cleanupOrphanTemps`）、`DisplayPreflightChecker`（钳制轮询上限并隔离 `SURFACE_NOT_READY` 路径 `releaseMirror` 异常）、`DisplayThumbnailCache`（拦截非法/已回收 `Bitmap`、0 尺寸缩放崩溃修复、`32` 项缓存上限与对称 `clear()`）、`Viewport`（`NaN`/`Infinity` 非有限防护）及 `FloatingHudMetrics`（修复壁钟回拨虚假超高 FPS、`512` 字符有界正则扫描与防超大数字溢出 `roundToLong()` 崩溃），新增 `ScriptStorePreflightDisplayHudHardeningTest` 契约单测。版本递增至 `1.1.148` (`VERSION_CODE=150`)。
- **【修改文件】** `SafePath.kt`、`ScriptStore.kt`、`DisplayPreflightChecker.kt`、`DisplayThumbnailCache.kt`、`Viewport.kt`、`FloatingHudMetrics.kt`、`ScriptStorePreflightDisplayHudHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.149 (2026-12-27) — AUD-B59：无线 ADB 全链路安全校验、帧上限、TOCTOU 竞态与取消恢复加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B59）
- **【改动摘要】** 加固 `AdbKeyStore`（`1MB` 密钥文件读盘上限防 OOM、`sanitizeKeyLabel` 控制字符/空白清洗与 `signAdbAuthToken` 长度校验）、`AdbProtocolClient`（防重复连接泄漏、握手/跳过帧数上限、命令 `64KB`/输出 `16MB` 上限、修复 `remoteId==0` 误匹配他流 `A_CLSE` 缺陷与控制字符主机名拦截）、`AdbPairingProtocol`（`AdbPairingCipher` nonce 溢出防护、`Ed25519Spake2` 单次会话防重入与单位元拦截、前置载荷尺寸校验）、`WirelessAdbBootstrap`（`deliverBinder` 锁内校验消除 TOCTOU 竞态、超时/取消失效待决令牌与端点校验）、`WirelessAdbChannelManager`（`connectMutex` 互斥、`CancellationException` 状态复位与日志异常隔离）、`AdbMdnsDiscovery`（控制字符/空白拦截、`64` 项上限与对称 `pruneStale`）及 `WirelessAdbPairingService`（协调器取消状态回退、`hostOverride` 清洗与 `startForeground` 异常隔离），新增 `WirelessAdbHardeningTest` 契约单测。版本递增至 `1.1.149` (`VERSION_CODE=151`)。
- **【修改文件】** `AdbKeyStore.kt`、`AdbProtocolClient.kt`、`AdbPairingProtocol.kt`、`WirelessAdbBootstrap.kt`、`WirelessAdbChannelManager.kt`、`AdbMdnsDiscovery.kt`、`WirelessAdbPairingService.kt`、`WirelessAdbHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.150 (2026-12-27) — AUD-B60：工作台服务/Web 面板并发安全、配对请求有界读、二维码校验与 Lua 编辑器内核边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B60）
- **【改动摘要】** 加固 `WorkbenchServer`（`lifecycleLock` 消除 `start`/`refreshAddress`/`stop` 并发泄漏 TLS 代理竞态、`localIpv4Address` 容错与 `isUp` 过滤、`displaySource.touch` 偶数坐标与正屏高校验、未认证 `/pair` `4KB` 有界体读超限回 `413`、WebSocket Echo `64KB` 上限与 `/mcp/audit` 参数钳制）、`WorkbenchService`（`startForeground` 失败对称回滚服务/mDNS/网络回调与 `createChannel` 容错）、`WorkbenchWebPanelRoutes`（`/pair/token` `4KB` 有界体读及 `/web` 防嗅探/防点击劫持安全头）、`QrCodeEncoder`（前置 `213B` 上限拦截与 `QrMatrix` 构造不变量校验）及 `LuaEditorEngine`（`512KB` 分词上限与 `64` 个 `=` 上限防 DoS、字符串感知的 `stripTrailingLineComment` 修复含 `--` 文本缩进失效、`LuaUndoHistory` 钳制 `maxSnapshots>=1`），新增 `WorkbenchServerAndEditorHardeningTest` 契约单测。版本递增至 `1.1.150` (`VERSION_CODE=152`)。
- **【修改文件】** `WorkbenchServer.kt`、`WorkbenchService.kt`、`WorkbenchWebPanelRoutes.kt`、`QrCodeEncoder.kt`、`LuaEditorEngine.kt`、`WorkbenchServerAndEditorHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.151 (2026-12-27) — AUD-B61：应用内更新全链路并发/时钟回拨/有界存储/广播安装容错与核心语言显示边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B61）
- **【改动摘要】** 加固 `UpdateChecker`（修复壁钟回拨与异常负时间戳致 `isRecent()` 永久阻断自动更新、并发 `checkIfDue()` 锁内二次校验去重与对称 `clearSkip()`）、`UpdateStore`（抽出 `UpdateStoreCodec` 补齐 `1MB` 有界 JSON 编解码与 `Timber.w` 观测、非负时间戳钳制）、`UpdateInstaller`（拦截负数 `downloadId`、全路径隔离 `isScriptRunning`/`canInstall`/`notifier`/`launchInstaller` 异常并修复 `DownloadManager` 空指针）、`UpdateDownloadReceiver`（`SupervisorJob` 隔离后台广播异常、透传取消并保证 `pending.finish()` 对称释放）、`UpdateNotifier`（通道创建/投递/取消异常隔离）及核心基础类 `AppLocale`（BCP-47 标签严格校验防污染 JVM 默认 `Locale`）、`DisplayConfig`（`sanitized()` 边界归一化）与 `VirtualDisplays`（负 ID/零尺寸拦截、旋转归一化与 `DisplayManager` 异常隔离），新增 `UpdateLifecycleAndCoreHardeningTest` 契约单测。版本递增至 `1.1.151` (`VERSION_CODE=153`)。
- **【修改文件】** `UpdateChecker.kt`、`UpdateStore.kt`、`UpdateInstaller.kt`、`UpdateDownloadReceiver.kt`、`UpdateNotifier.kt`、`AppLocale.kt`、`DisplayConfig.kt`、`VirtualDisplays.kt`、`UpdateLifecycleAndCoreHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.152 (2026-12-27) — AUD-B62：悬浮窗调试/调参防注入与防栈溢出、内置示例有界解压及全局配置清洗加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B62）
- **【改动摘要】** 加固 `FloatingDebugToolsController`（钳制 `maxLines`/`maxSamples`/`minEdgePx`、拦截 `NaN`/`Infinity` 触摸与框选坐标、模板名 Lua 字符串转义防注入、`FloatingNodePickerController` 迭代式 DFS + `128` 深度/`10000` 节点/`8MB` 体积上限防栈溢出与 OOM、`Long` 边界防溢出及控制字符全转义）、`FloatingParamFormController`（非有限数值拦截、`2MB` 有界 KV 读盘、失败清理 `.tmp` 与对称 `cleanupOrphanTemps`）、`BundledExamples`（`isValidAssetName` 路径穿越拦截、`1MB` 有界 `script.json` 读、`1000` 条目上限与 `closeEntry` 保障）及 `AppSettings`（OCR 线程数 `[0,16]` 钳制、单行设置/包名/开机脚本 ID 清洗与 `readAppLanguageTag` 异常隔离），新增 `FloatingDebugParamExamplesSettingsHardeningTest` 契约单测。版本递增至 `1.1.152` (`VERSION_CODE=154`)。
- **【修改文件】** `FloatingDebugToolsController.kt`、`FloatingParamFormController.kt`、`BundledExamples.kt`、`AppSettings.kt`、`FloatingDebugParamExamplesSettingsHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.153 (2026-12-27) — AUD-B63：前景租约幂等对称、镜像触控防泄漏、通知广播容错、坐标几何防溢出与全屏镜像清理加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B63）
- **【改动摘要】** 加固 `UserServiceForegroundLease`（`AtomicBoolean` 严格幂等 `onStart`/`onStop` 防止重复获租约泄漏或未获即释崩主线程）、`DisplayRepository`（拦截负 `displayId`、防空列表与 `Timber.w` 观测）、`MirrorTouch`（负 ID 拦截与 `transform` 移入 `try/finally` 防 `MotionEvent` 泄漏）、`ScriptNotificationReceiver`（`scriptId` 清洗与广播主线程异常隔离）、`DisplayCoordinateGeometry`（`clampRoi`/`validateRoiForDisplay` 改用 `Long` 消除整数溢出绕过越界、`mapScreenshotPointToLogical` 拦截非有限浮点）及 `FullscreenDisplayViewModel`（`addSurface` 替换对称关闭旧 `DisplaySink`、隔离 `onCleared`/`captureThumbnail` 异常、`parseAppEntries` 过滤空白包名），新增 `DisplayLeaseTouchReceiverGeometryHardeningTest` 契约单测。版本递增至 `1.1.153` (`VERSION_CODE=155`)。
- **【修改文件】** `UserServiceForegroundLease.kt`、`DisplayRepository.kt`、`MirrorTouch.kt`、`ScriptNotificationReceiver.kt`、`DisplayCoordinateGeometry.kt`、`FullscreenDisplayViewModel.kt`、`DisplayLeaseTouchReceiverGeometryHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.154 (2026-12-27) — AUD-B64：引擎 DisplaySink/OCR 校准/Binder 异常截断与 Shizuku 引导/关于页/集合边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B64）
- **【改动摘要】** 加固 `DisplaySink`（拦截负数 `displayId`、新增同步 `isClosed`/`isAttached` 观测）、`OcrCalibrator`（抽出 `selectCandidateThreads`/`medianMillisOrNull` 过滤非正/超核/重复线程数、校验 `handle != 0L`、`fastest` 过滤 `NaN`/`Infinity`/负耗时）、`OcrRuntime`（新增 `safeThreads` `[1,16]` 钳制）、`BinderExceptions`（超长消息 `4096` 字符截断防 `TransactionTooLargeException`）、`ShizukuSetupViewModel`（隔离无浏览器/启动/权限请求异常并回退 `refreshAccess()`）、`AboutViewModel`（隔离崩溃日志列表/读取/清空存储异常）及 `Utils.kt`（修复 `List.update(index, item)` 越界崩溃与 `transform` 重载对称），新增 `DisplaySinkOcrAndUiViewModelHardeningTest` 契约单测。版本递增至 `1.1.154` (`VERSION_CODE=156`)。
- **【修改文件】** `DisplaySink.kt`、`OcrCalibrator.kt`、`OcrRuntime.kt`、`BinderExceptions.kt`、`ShizukuSetupViewModel.kt`、`AboutViewModel.kt`、`Utils.kt`、`DisplaySinkOcrAndUiViewModelHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.155 (2026-12-27) — AUD-B65：应用入口与核心页面 ViewModel 生命周期对称、并发去重及异常边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B65）
- **【改动摘要】** 加固 `MoonClickerActivity`（隔离 `reconcileWorkbenchState` 前台服务启动与 `onStart` 更新检查异常、新增 `normalizeNavTarget` 导航白名单）、`MoonClickerApplication`（`safeRegisterReceiver` 与广播/WiFi 回调异常隔离、`AtomicBoolean` 修复 WiFi 首次回调竞态）、`DisplaysViewModel`（`DisplayConfig.sanitized()`、拦截负 `displayId` 与孤儿回收异常隔离）、`HealthCheckViewModel`（`refreshJob` 并发去重与 `executeFix` 容错）、`SettingsViewModel`（构造读状态容错、`refreshPermissions` 去重、`setVirtualDeviceEnabled` `try/finally` 防按钮永久锁死、`AppLocale` 语言校验与 `isValidEmulatorResolution` 边界检查）及 `UpdateSettingsViewModel`（补齐 `onCleared()` 对称清理与 `cancelDownload` 取消进度追踪、全路径协程异常隔离），新增 `AppEntryAndViewModelLifecycleHardeningTest` 契约单测。版本递增至 `1.1.155` (`VERSION_CODE=157`)。
- **【修改文件】** `MoonClickerActivity.kt`、`MoonClickerApplication.kt`、`DisplaysViewModel.kt`、`HealthCheckViewModel.kt`、`SettingsViewModel.kt`、`UpdateSettings.kt`、`AppEntryAndViewModelLifecycleHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.156 (2026-12-27) — AUD-B66：Script 元数据防穿越与 Scripts/ScriptDetail ViewModel 暂存清理及级联删除隔离加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B66）
- **【改动摘要】** 加固 `Script`（新增 `isValidUniqueId` 拦截 `.`/`..` 与超长 ID、`256KB` 有界 `script.json` 解析与 `Timber.w` 观测、清洗控制字符及 `DisplayConfig.sanitized()`）、`ScriptsViewModel`（替换冲突与 `onCleared()` 对称释放 `.import-*` 暂存目录、`prepareRestoreBackup` 异常/取消必删临时 `.mcbackup`、新增 `sanitizeImportDisplayName` 并隔离刷新/置顶/标签/示例/冲突处理/删订阅异常）及 `ScriptDetailViewModel`（`newDisplayConfig` 归一化、`refreshDisplays` 并发去重、`saveSource` 语法检查迁入 IO 线程、拦截空白 `deleteVariable`、`delete()` 5 个子系统清理逐项隔离异常防孤儿残留），新增 `ScriptsAndDetailViewModelHardeningTest` 契约单测。版本递增至 `1.1.156` (`VERSION_CODE=158`)。
- **【修改文件】** `Script.kt`、`ScriptsViewModel.kt`、`ScriptDetailViewModel.kt`、`ScriptsAndDetailViewModelHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.157 (2026-12-27) — AUD-B67：无线 ADB 配对互斥、通道异常恢复、密钥边界与 mDNS 代次防竞态加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B67）
- **【改动摘要】** 加固 `WirelessAdbPairingService`（`WirelessAdbPairingCoordinator` 引入 `operationMutex` 序列化并发配对/重连并隔离 `lastEndpointProvider`/日志异常；服务层校验 `EXTRA_PORT` 范围并隔离 `RemoteInput`/Shizuku/`stopForeground`/`ensureChannel` 异常）、`WirelessAdbChannelManager`（`attachServiceBinder` 清洗主机与端口、`pair()`/`connect()` 异常复位 `binderReceiver` 防卡死 `CONNECTING`、`WirelessAdbBinderProvider` 异常容错）、`AdbKeyStore`（`hasPersistedKey()` 校验有界文件大小防误判超大损坏文件）、`AdbMdnsDiscovery`（`generation` 代次校验防 `stop()` 后迟到回调回写脏端点）及 `WirelessAdbBootstrap`（`parsePidMarker` 拒绝 `PID=0`、`awaitBinder` 钳制超时上限 `60s`），扩展 `WirelessAdbHardeningTest` 契约单测。版本递增至 `1.1.157` (`VERSION_CODE=159`)。
- **【修改文件】** `WirelessAdbPairingService.kt`、`WirelessAdbChannelManager.kt`、`AdbKeyStore.kt`、`AdbMdnsDiscovery.kt`、`WirelessAdbBootstrap.kt`、`WirelessAdbHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.158 (2026-12-27) — AUD-B68：backend 通道故障切换、Root/无障碍服务边界与帧缓冲池异常隔离加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B68）
- **【改动摘要】** 加固 `ChannelFailoverController`（`safeFailureThreshold` 钳制、隔离 `currentPreferredMode()` 与全部 6 处 `PersistentLogStore` 落盘异常）、`AccessibilityHealthMonitor`（拒绝空白包名/类名防 `/` 误判）、`AccessibilityMoonClickerService`（`DisplayManager` 安全可空强转与 `launchInDisplay` 校验）、`MoonClickerAccessibilityService`（隔离音量键/断连回调与销毁线程池异常）、`RootMoonClickerService`（修复 `runSu` NUL 命令穿透至 `su -c` 回退分支、`isSafeShellArg` 参数校验、`parseUiAutomatorXmlToJson` 负坐标/防 `Int` 溢出及 `8MB`/`10000` 节点/`128` 深度上限、`destroy()` 异常隔离）及 `BitmapFramePool`（隔离 `isReusable`/`canReuseFor` 回调异常防损坏条目崩池），扩展 `BackendChannelAndShellHardeningTest` 契约单测。版本递增至 `1.1.158` (`VERSION_CODE=160`)。
- **【修改文件】** `ChannelFailoverController.kt`、`AccessibilityHealthMonitor.kt`、`AccessibilityMoonClickerService.kt`、`MoonClickerAccessibilityService.kt`、`RootMoonClickerService.kt`、`BitmapFramePool.kt`、`BackendChannelAndShellHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.159 (2026-12-28) — 资源站（hwsawf.asia）脚本/扩展插件在线下载与分享码解析闭环
- **【需求来源】** 用户定向功能需求（对接自建资源站 `https://hwsawf.asia`）
- **【改动摘要】** 新增 `PortalRepository`（对接 `GET /api/v1/scripts`、`GET /api/v1/extensions`、`GET /api/v1/share/:code`、`GET /s/:code/download` 与 `/scripts/feed.xml`，支持流式有界下载、SHA-256 完整性校验与 `PersistentLogStore` 审计落盘；支持纯分享编号或完整 `/s/` / `?code=` 链接解析）；在 `AppSettings` 新增可配置 `portalBaseUrl`（默认 `https://hwsawf.asia`）；新增 `PortalDialogs`（`PortalShareCodeDialog` 分享码预览与一键导入、`PortalMarketDialog` 资源站脚本/插件搜索浏览与全站 `feed.xml` 一键订阅）；在 `ScriptsViewModel`/`ScriptsScreen`（脚本页顶栏与 `+` 菜单）与 `CustomComponentSection`（设置页「自定义组件与插件」导入菜单）双向接入；新增 `PortalRepositoryContractTest` 本地真实 HTTP 端到端契约单测。版本递增至 `1.1.159` (`VERSION_CODE=161`)。
- **【修改文件】** `PortalRepository.kt`、`AppSettings.kt`、`PortalDialogs.kt`、`ScriptsViewModel.kt`、`ScriptsScreen.kt`、`CustomComponentSection.kt`、`PortalRepositoryContractTest.kt`、`ScriptsAndDetailViewModelHardeningTest.kt`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## 2026-12-28 (v1.1.160 / VC 162) — 组件/引擎接入 hwsawf.asia 订购、皮卡鱼自动解压重命名与资源站自动更新闭环
- **改动范围**：
  - `DownloadMirrorResolver.kt`：`AUTOLUA_PORTAL_PRIMARY_URL` 升级为 `https://hwsawf.asia`（兼容 `http://hwsawf.asia`），新增按当前资源站域名动态生成 OCR/皮卡鱼下载链路方法。
  - `PortalRepository.kt`：新增 `/api/v1/apks`、`/api/v1/latest-apk`、`/api/v1/health`、`/releases/feed.xml` 与 `findMatchingExtensions` 扩展动态发现能力。
  - `PikafishNnueManager.kt` & `OcrManager.kt`：自动从资源站发现最新皮卡鱼/OCR 扩展链接；支持 `.zip` / `.nnue.gz` / 任意时间戳命名 `.nnue`（如 `pikafish_1798465603_278d3349.nnue`）自动解压并原子重命名为 `pikafish.nnue`。
  - `ComponentsAndEnginesHub.kt`、`CustomComponentSection.kt`、`ScriptsViewModel.kt`：在「组件与引擎」中心开放资源站订购与分享码导入入口，下载皮卡鱼权重或 OCR 模型包时自动路由并完成解压重命名。
  - `UpdateChecker.kt`、`MoonClickerActivity.kt`、`UpdateSettings.kt`、`AppSettings.kt`：应用更新优先检测 `hwsawf.asia` 最新 Release APK，新增「发现新版本自动下载」开关。
  - `PortalRepositoryContractTest.kt`：新增资源站更新检测、健康检查、皮卡鱼 ZIP/GZIP 解压重命名契约单测。

## 2026-12-28 (v1.1.161 / VC 163) — 正式版网站更新闭环、关于页官网展示、默认订阅源迁移与设置二级页导航修复
- **改动范围**：
  - `SettingsScreen.kt` & `AboutScreen.kt` & `UpdateChecker.kt`：彻底移除「暂未发布正式版」占位文案，设置页与关于页全面接入 `UpdateRow` / `UpdateSettingsHost`，版本检测与 APK 下载统一走 `https://hwsawf.asia`；设置页直接提供「自动更新」总开关；关于页新增「官方网站（`https://hwsawf.asia`）」与「官方版本发布页」，移除旧 GitHub 官网链接。
  - `ScriptSubscriptionManager.kt`：默认脚本订阅源升级为 `https://hwsawf.asia/scripts/feed.xml`（兼容 `http://hwsawf.asia/scripts/feed.xml`），启动时自动将旧版 GitHub（`1hwsawf/luaegg`）及 `ccwu.cc` 订阅迁移至新站。
  - `MoonClickerNavGraph.kt`：修复在设置二级页（如「关于」、子分类页）切换到「脚本」再切回「设置」时仍停留在二级页的问题，确保每次切回设置 Tab 始终打开设置主页。

## v1.1.162 (2026-12-29)
- 移除设置页「检查更新」下方重复的「自动更新」开关（该能力已统一收口至「检查更新」右侧齿轮弹窗内），并修复 `UpdateRow` 双重水平缩进与缺失左侧图标的结构错位，使其与「关于」「开发者选项」严格对齐。
- 修复 `MoonClickerNavGraph.navigateToTopLevel` 在混合 `saveState/restoreState` 下打开设置页后无法切回「脚本」的问题：切换到已存在顶层页时优先 `popBackStack(route, inclusive = false)` 直达，切入设置始终打开主页，切走设置不保留二级菜单栈。
- 修正更新设置弹窗内检测源文案（移除 `/api/v1/apks` 多余后缀）及三语种 `settings_include_prereleases_note` 残留的 GitHub 描述。

## v1.1.163 (2026-12-29)
- 推进 `AI_ROADMAP.md` **M1-5 [P1] 动态帧率自适应节流**：新增 `AdaptiveFrameRateController`（零分配 8×8 网格 FNV-1a 指纹检测，静止达阈值自动在 ACTIVE / IDLE / DEEP_IDLE 档位平滑降频省电，任意像素变化零延迟恢复高频；显式手动 `setTargetFps` 时自动让位）。
- 接入 `LocalDisplayFramePump` 主循环与卸载重置生命周期，暴露 `setAdaptiveThrottleEnabled()` 与 `frameRateSnapshot()` 可观测快照。
- 新增 `AdaptiveFrameRateControllerTest` 5 项单测与边界契约测试。

## v1.1.164 (2026-12-29)
- 实现单帧内存缓存（一帧多用）：Kotlin 侧新增 `SingleFrameCache`/`FrameBuffer`（零历史队列复用 ByteBuffer，直接按 `y * stride + x * 4` 取色/找色，分辨率/旋转变化与停止时自动解锁），C++ 侧同步落地 `VisionMatcher::getActiveFrame`、`keepFrame`、`captureFrame` 及 Lua API `screen.keep_frame(bool)` / `screen.capture()`。
- 实现离线 ONNX Runtime OCR 两档预设与推理优化：新增 `OcrPreset`（`fast` 轻量默认 / `accurate` 高精度中文）热重载、严格缺失模型文件提示（禁止静默回退）、UI 档位切换与下载入口；落地 `OcrImagePreprocessor` 及 C++ `Ocr::recognizeWithOptions` / `ocr.recognize(x, y, w, h, opts)`（支持 `<32px` 单行跳过 det + 2x~3x 放大加 padding、`colors+tolerance`、`outline_color`、`binarize` 及标准 `[OCR]` 单行结构化日志）。
- 新增 `SingleFrameBufferAndOcrOptTest` 5 项验收契约测试。

## v1.1.165 (2026-12-29) — AUD-B69：单帧缓存/OCR预处理/资源站原子下载与帧率控制器边界加固
- **【优先级】** P1 存量缺陷清零（`AUDIT_BACKLOG.md` AUD-B69）
- **【改动摘要】** 加固 `SingleFrameBuffer`（`Long` 防溢出 + `64MB` 预算、修复负 ROI 越界裁剪、锁内读与 `withActiveFrame` 防并发半帧撕裂、`parseHex` 拒符号串、对称 `clear()`）、`OcrImagePreprocessor`（`16M` 像素缩放预算与日志控制字符/非有限耗时清洗）、`OcrManager`（下载/导入/卸载后同步刷新 `presetAvailability` 与原子 `reloadGeneration`）、`PortalRepository`（`.tmp` 原子下载防覆盖损坏、`4KB` 有界错误流、拦截控制字符与危险协议）及 `AdaptiveFrameRateController`（静止帧饱和防溢出与回收 `Bitmap` 异常隔离）；新增 `VisionAndPortalHardeningTest` 5 项端到端契约测试。版本递增至 `1.1.165` (`VERSION_CODE=167`)。
- **【修改文件】** `SingleFrameBuffer.kt`、`OcrImagePreprocessor.kt`、`OcrManager.kt`、`PortalRepository.kt`、`AdaptiveFrameRateController.kt`、`VisionAndPortalHardeningTest.kt`、`version.properties`、`AUDIT_BACKLOG.md`、`AI_OPTIMIZE_LOG.md`

## v1.1.166 (2026-12-29) — M1-9：帧差分运动与静止检测引擎（vision.diff_ratio / vision.wait_stable）
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M1-9；在 P0/P1 存量缺陷全部清零后按 80/20 治理节奏推进）
- **【改动摘要】** 新增 `FrameMotionDetector` 实现基于 `FrameBuffer` 的零整图拷贝帧差分比例计算（`computeDiffRatio`，支持负 ROI 裁剪与分辨率变化判定）与单调时钟静止等待状态机（`waitStable`，仅快照 ROI 字节兼容 `SingleFrameCache` 原地复用缓冲，具备超时与取消令牌对称中断及非有限阈值兜底）；接入 `SingleFrameCache.waitStable(...)` 与内置编辑器 `LUA_QUICK_SNIPPETS`（补充 `vision.wait_stable`/`screen.keep_frame`/`ocr.recognize` 快捷补全）；新增 `FrameMotionDetectorTest` 4 项端到端契约测试。版本递增至 `1.1.166` (`VERSION_CODE=168`)。
- **【修改文件】** `FrameMotionDetector.kt`、`SingleFrameBuffer.kt`、`LuaEditorEngine.kt`、`FrameMotionDetectorTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## v1.1.167 (2026-12-29) — M1-7：HSV 色彩空间找色与区域颜色占比统计（vision.find_hsv / vision.color_ratio）
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M1-7）
- **【改动摘要】** 新增 `HsvColorMatcher` 实现零整图拷贝 RGB→HSV 转换、支持色相环绕（如跨 0° 红色区间 `350°..10°`）与非有限参数清洗的 `findAllHsv`、`computeColorRatio` 及 `computeHsvColorRatio`；接入 `SingleFrameCache`（`findHsv`/`findAllHsv`/`colorRatio`/`hsvColorRatio` 均在 `withActiveFrame` 锁内共享 `keep_frame` 缓存）与内置编辑器 `vision.color_ratio` 快捷补全；新增 `HsvColorMatcherTest` 端到端契约测试。版本递增至 `1.1.167` (`VERSION_CODE=169`)。
- **【修改文件】** `HsvColorMatcher.kt`、`SingleFrameBuffer.kt`、`LuaEditorEngine.kt`、`HsvColorMatcherTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## v1.1.168 (2026-12-29) — M1-8：模板缓存 O(1) LRU 双上限淘汰与内存压力对称回收
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M1-8）
- **【改动摘要】** 升级 C++ `VisionMatcher` 模板缓存为 O(1) LRU 双上限（`128 项 / 64MB`）及多尺度缩放提示 LRU（`256 项`），补齐 `clearTemplateCache()`（接入 `shutdown()`）与 `templateCacheStats()` 可观测统计；Kotlin 侧新增线程安全 `TemplateLruCache` 与全局 `TemplateByteCache`（`128 项 / 32MB`、文件 `mtime/length` 新鲜度自动失效与超大条目不冲刷热缓存保护），对称接入 `TemplateStore`（写入/覆写/删除/孤儿清理自动失效）与 `MoonClickerApplication.onTrimMemory`（低内存减半收缩/临界清空）；新增 `TemplateLruCacheTest` 5 项端到端契约与并发压力测试。版本递增至 `1.1.168` (`VERSION_CODE=170`)。
- **【修改文件】** `TemplateLruCache.kt`、`TemplateStore.kt`、`MoonClickerApplication.kt`、`VisionMatcher.h`、`VisionMatcher.cpp`、`TemplateLruCacheTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## v1.1.169 (2026-12-29) — M6-1：OCR 字符白名单、置信度阈值过滤与 ROI 方向矫正增强
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M6-1）
- **【改动摘要】** 扩展 C++ `OcrRecognizeOptions`、`Ocr::recognizeWithOptions` 与 `LuaBindings.cpp` (`ocr.recognize`)，新增 `whitelist`（支持 `digits`/`number`/`alnum`/`hex` 预设及自定义 UTF-8 字符集）、`digits_only`、`min_confidence`（非有限兜底 `[0,1]`）及 `rotate`（`0°/90°/180°/270°` 顺时针 ROI 方向矫正与识别框逆映射）；Kotlin 侧新增 `OcrPostProcessor` 并扩展 `OcrImagePreprocessor` 支持纯内存 RGBA ROI 旋转与 Unicode 字符过滤，内置编辑器补充 `ocr.digits` 快捷补全；新增 `OcrWhitelistAndOrientationTest` 4 项端到端契约单测。版本递增至 `1.1.169` (`VERSION_CODE=171`)。
- **【修改文件】** `OcrPostProcessor.kt`、`OcrImagePreprocessor.kt`、`LuaEditorEngine.kt`、`Ocr.h`、`Ocr.cpp`、`LuaBindings.cpp`、`OcrWhitelistAndOrientationTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## v1.1.170 (2026-12-30) — M1-6：透明通道 PNG 掩码找图引擎（C++ VisionMatcher + Kotlin SingleFrameCache）
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M1-6）
- **【改动摘要】** 升级 C++ `VisionMatcher` 支持自动提取 4 通道 PNG 的 Alpha 二值掩码（`alpha >= 128`）并与模板本体共同计入 O(1) LRU 字节预算，常规找图与多尺度找图统一走 `matchTemplateWithOptionalMask`（RGB 通道剥离 + 掩码缩放 + `patchNaNs` 零方差防护）；Kotlin 侧新增零整图拷贝 `AlphaMaskTemplateMatcher`（掩码归一化互相关、纯色前景回退、多目标 NMS 与负 ROI 裁剪）并接入 `SingleFrameCache.findTemplateMasked`/`findAllTemplatesMasked` 共享单帧缓存；新增 `AlphaMaskTemplateMatcherTest` 3 项端到端契约单测。版本递增至 `1.1.170` (`VERSION_CODE=172`)。
- **【修改文件】** `AlphaMaskTemplateMatcher.kt`、`SingleFrameBuffer.kt`、`VisionMatcher.h`、`VisionMatcher.cpp`、`AlphaMaskTemplateMatcherTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`

## v1.1.171 (2026-12-30) — M6-2：OCR / ONNX Runtime 硬件加速自适应（NNAPI / XNNPACK / CPU 与动态线程调优）
- **【优先级】** P1 新功能路线图推进（`AI_ROADMAP.md` M6-2）
- **【改动摘要】** 新增 `OcrAcceleratorPolicy` / `OcrExecutionProvider` / `DeviceHardwareProfile` / `OcrAcceleratorPlan`，支持基于 SDK 版本、内存容量、可用执行后端与温控状态自动择优 NNAPI / XNNPACK / CPU，在低内存或高热降频时自动规避 NNAPI 并将推理线程封顶至 `<=2`，同时严格保证终端 `CPU` 回退链与 `manual > calibrated > heuristic` 线程优先级（`[1,16]` 钳制）；扩展 `OcrRuntime` 与 C++ `OrtLoader`/`Ocr.h`/`Ocr.cpp`（动态 `dlsym` 加载 `OrtSessionOptionsAppendExecutionProvider_Nnapi` FP16 与 `XNNPACK`，异常/非空状态自动降级 `CPU`）；接入 `AppSettings` 持久化、`OcrManager` 热切换/校准候选线程与 `OcrSettingsSection` 后端选择弹窗及运行计划展示；新增 `OcrAcceleratorPolicyTest` 4 项端到端契约单测。版本递增至 `1.1.171` (`VERSION_CODE=173`)。
- **【修改文件】** `OcrAcceleratorPolicy.kt`、`OcrRuntime.kt`、`OrtLoader.h`、`OrtLoader.cpp`、`Ocr.h`、`Ocr.cpp`、`AppSettings.kt`、`OcrManager.kt`、`OcrSettingsSection.kt`、`OcrAcceleratorPolicyTest.kt`、`AI_ROADMAP.md`、`version.properties`、`AI_OPTIMIZE_LOG.md`
