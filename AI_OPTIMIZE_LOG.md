# AI 自动化优化日志（MoonClicker）

本文件由每小时自动代码优化循环维护，用于追踪历史优化记录与待办优先级队列。

## 已完成优化记录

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
