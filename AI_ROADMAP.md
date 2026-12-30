# MoonClicker (XQ 二次开发版) 自动化演进路线图

> **治理优先级与防冲突规则**：
> 1. 本项目由三份协同文档构成单一事实源：`AUDIT_BACKLOG.md`（存量缺陷与半成品清零总表）、`AI_QUALITY_GATES.md`（四道硬门禁）与本文件 `AI_ROADMAP.md`（新功能路线图）。
> 2. **防冲突优先级**：存在未关闭的 `AUDIT_BACKLOG.md` `[P0]` 项时，100% 优先清零 `AUDIT_BACKLOG.md`；P0 清零后，保持至少 80% 轮次修复存量 P1 缺口、20% 轮次推进本路线图新特性。
> 3. **提交前门禁**：所有改动必须通过 `scripts/verify_gates.sh` 及 `AI_QUALITY_GATES.md` 四道硬门禁。


本路线图聚焦实质性功能跃升、架构升级与底层性能优化，每小时按优先级（P0 -> P1 -> P2）按序推进一个完整垂直切片（Vertical Slice），严禁破坏既有 Lua API 兼容性。

---

## M1 核心视觉引擎与性能跃迁
- [x] **M1-1 多点找色与区域找图 SIMD/ROI 步长加速**：优化 `VisionMatcher.cpp` 的像素遍历与 ROI 边界预裁剪，减少无用颜色空间转换与拷贝开销。
- [x] **M1-2 [P0] 截屏帧缓冲复用池**：优化 `LocalDisplayFramePump` 与 `FloatingScreenshotStore` 的 Bitmap/Buffer 复用（`inBitmap`），降低高频截屏场景 GC 抖动与 OOM 风险。
- [x] **M1-3 [P0] 多分辨率自适应缩放找图 (`find_image_multi_scale`)**：在 `VisionMatcher` 中支持自动按目标分辨率/比例多尺度匹配模板，解决跨机型与不同长宽比适配。
- [ ] **M1-4 [P1] x86/x86_64 多点找色 SSE2/AVX2 向量化加速**：为 `VisionMatcher::findMultiColor` 补充 x86 家族 SIMD 路径，与 ARM64 NEON 保持同级性能。
- [x] **M1-5 [P1] 动态帧率节流（Kotlin `LocalDisplayFramePump` 已闭环）**：新增 `AdaptiveFrameRateController`（8×8 网格 FNV-1a 轻量指纹，支持 ACTIVE/IDLE/DEEP_IDLE 平滑降频与画面变化零延迟恢复，手动 `setTargetFps` 优先让位）；C++ `NativeImageReader` 侧待 NDK 环境跟进。
- [x] **M1-6 [P1] 透明通道 PNG 掩码找图**（v1.1.170 已上线：C++ `VisionMatcher` 自动提取 4 通道 PNG Alpha 二值掩码并随图像共同纳入 LRU 字节预算，在常规与多尺度 `matchTemplate` 中走掩码通道隔离与 `patchNaNs` 防护；Kotlin 新增零整图拷贝 `AlphaMaskTemplateMatcher` 支持掩码 NCC/纯色回退/多目标 NMS，并接入 `SingleFrameCache` 共享单帧缓存，附 3 项端到端契约单测；C++ 原生产物待 NDK 环境重编）：`VisionMatcher` 支持带 Alpha 掩码的模板匹配（忽略透明背景干扰）。
- [x] **M1-7 [P1] HSV 色彩空间找色与颜色占比统计 (`vision.color_ratio`)**（v1.1.167 已上线：新增零整图拷贝 `HsvColorMatcher` 支持色相环绕与非有限参数清洗的 HSV 找色及 RGB/HSV 区域颜色占比统计，全链路接入 `SingleFrameCache` 一帧多用锁与内置编辑器快捷补全，附端到端契约单测；C++ 原生绑定待 NDK 环境同步重编）：应对游戏光照/阴影变化与区域状态判定。
- [x] **M1-8 [P1] `VisionMatcher` 模板缓存 LRU 上限淘汰**（v1.1.168 已上线：C++ `VisionMatcher` 升级双上限 O(1) LRU 模板缓存 `128 项 / 64MB` 与 `256 项` 缩放提示 LRU 及 `shutdown()` 对称清空、`templateCacheStats()` 观测；Kotlin 新增线程安全 `TemplateLruCache`/`TemplateByteCache` 带文件新鲜度校验与超大条目保护，对称接入 `TemplateStore` 写/删/孤儿清理自动失效与 `MoonClickerApplication.onTrimMemory` 低内存分级回收，附 5 项端到端契约单测；C++ 原生产物待 NDK 环境重编）：防止长时间切换大量脚本导致 Native 内存持续膨胀。
- [x] **M1-9 [P1] 帧差分运动/静止检测 API (`vision.wait_stable` / `vision.diff_ratio`)**（v1.1.166 已上线：新增纯 Kotlin 零整图拷贝 `FrameMotionDetector` 并接入 `SingleFrameCache.waitStable`，支持单调时钟静止等待、ROI 边界裁剪、超时与取消令牌对称中断及内置编辑器快捷补全，附 4 项端到端契约单测；C++ 原生绑定待 NDK 环境同步重编）：等待弹窗/动画完全静止后再执行识别。
- [x] **M1-10 [P2] `GlesDistributor` 空闲低功耗休眠**（v1.1.80 已上线：新增纯 JVM 可测状态机 `GlesIdleSleepController` 并接入 `GlesDistributor` 与 `VirtualDisplayLifecycle`，在无活跃消费者超过宽限期时自动降频至 1 FPS 休眠并延后无效旋转同步，支持息屏挂机 2 FPS 节流态对称切换，消费者接入时同步秒级唤醒并恢复目标帧率与挂起旋转，附端到端契约单测）：无活跃消费者或息屏挂机静止时暂停无效 GL 重绘。

## M2 注入通道与底层架构稳定性
- [x] **M2-0 [P0] 注入通道故障自动降级与无感恢复**：在 Shizuku / Root / 无障碍通道间建立健康心跳探测，异常断连时自动降级或重连。
- [x] **M2-1 [P0] 无障碍服务断连监听与友好恢复提示**：检测 `MoonClickerAccessibilityService` 被系统强杀后的异常状态，在主页与悬浮窗及时给出恢复引导。
- [x] **M2-2 [P0] Lua 引擎死循环毫秒级强杀增强**：完善 `lua_sethook` 指令计数中断与原生阻塞调用（`sleep`/`http`/`uci`/`ocr`）统一取消令牌，确保任意死循环秒停。
- [x] **M2-3 [P0] Root 常驻交互式 Shell 通道复用**：重构 `RootMoonClickerService`，复用持久 `su` 会话消除每次点击/截屏反复拉起进程的 50~150ms 延迟。
- [x] **M2-4 [P1] Root `screencap` 原始帧直读加速**（v1.1.74 已上线：新增 `RootRawScreencapDecoder` 与 `RootScreencapEngine` 零拷贝直读 12/16 字节头原始帧并复用 `BitmapFramePool`，支持熔断降级 `screencap -p` 与周期探活恢复及 `PersistentLogStore` 落盘）：跳过 PNG 编解码，将 Root 截屏耗时从 ~300ms 压低至 ~40ms。
- [x] **M2-5 [P1] 虚拟屏旋转/分辨率变更坐标自校准**（v1.1.77 已上线：新增 `DisplayCalibrationCoordinator` 负责显示器基线/实时几何同步、旋转/缩放点与 ROI 自校准及 JSONL 历史持久化，`VirtualDisplays` 补齐 `rotation` 读取，`ScriptSession` 对称挂载 `DisplayManager.DisplayListener` 并在旋转或 `resizeVirtualDisplay` 后向运行中脚本写入 `[CALIBRATION]` 日志通知，`WorkbenchMcpRoutes` 的 `verify_display_coordinates` 同步透出实时校准态与重投影坐标，附端到端契约单测）：`VirtualDisplays` 旋转或变更尺寸后自动同步逻辑坐标并通知运行中脚本。
- [x] **M2-6 [P1] `ScriptRuntime` 启动前画面与镜像预检**（v1.1.57 已上线：新增 `DisplayPreflightChecker` 校验目标显示器存在性、主屏镜像激活与 Surface 有效帧尺寸，并在 Surface 未就绪或引擎启动失败时对称释放镜像租约，同步开放 MCP 只读 `preflight_display` 工具与 `DisplayPreflightCheckerTest`）：启动脚本前校验目标显示器的镜像与 Surface 状态，避免空帧死等超时。
- [x] **M2-7 [P2] 多点触控手势支持 (`input.pinch` / `input.multi_touch`)**（v1.1.92 已上线：新增 `MultiTouchGestureBridge` 并接入 `ScriptHost.multiTouchRequest` 与 `cancelActiveCalls`/`close` 对称抬起清理，基于 `IMoonClickerService.multiTouchSwipe` 支持 Smoothstep 双指缩放 `pinch`、双指旋转 `rotate` 与最多 10 指错峰并发 `multi_touch`，支持 `keep=true` 保持按压及 `release`/`release_all`/`active_pointers` 对称状态管理与取消令牌中断安全抬起，附端到端契约单测）：支持双指缩放与多指并发触控轨迹注入。

## M3 实战级 Lua 自动化生态
- [x] **M3-1 拟人化防检测触控引擎（Native C++）**：新增 `input.human_tap`、`input.human_swipe` 与 `input.bezier_points`。
- [x] **M3-2 本地持久化 KV 存储扩展 (`data.*`)**：新增 `data.get`、`data.remove`、`data.keys`、`data.clear`。
- [x] **M3-3 剪贴板与设备状态增强 (`device.*`)**：新增 `device.get_clipboard`、`device.set_clipboard`、`device.battery`、`device.screen_size`、`device.vibrate`。
- [x] **M3-4 Lua 脚本异常精准堆栈定位**：捕获并结构化输出出错 Lua 文件名、行号与前后 3 行源码上下文。
- [x] **M3-5 [P0] 无障碍节点链式查询与超时等待 (`node.*`)**：支持按 `text`/`desc`/`id`/`className` 查找、点击、读取边界与 `waitFor` 超时重试。
- [x] **M3-6 [P0] 多点找色快捷封装与色差工具 (`color.*`)**：支持 `0xRRGGBB` 十六进制、大漠/按键精灵风格偏移字符串与色差计算。
- [x] **M3-7 [P0] 中文与 Emoji 文本输入增强 (`input.type`)**：通过无障碍 `ACTION_SET_TEXT` 或剪贴板粘贴突破 `input text` 仅支持 ASCII 的限制。
- [x] **M3-8 [P1] `app.*` 应用控制扩展**（v1.1.88 已上线：新增 `AppControlBridge` 并接入 `ScriptHost.appRequest` 与 `MoonClickerAccessibilityService` 对称前台窗口钩子，支持 `app.current` 前台包名/Activity 查询、`app.force_stop` 包名校验与防自杀安全强停、`app.installed`/`is_installed`/`info` 已安装查询及 `launch`/`mute` 对称控制，附端到端契约单测）：新增 `app.current`（前台包名/Activity）、`app.force_stop`（强停应用）与已安装应用查询。
- [x] **M3-9 [P1] `device.*` 系统状态与控制扩展**：新增亮灭屏/锁屏检测、音量/亮度读写、网络类型查询与本地提示音播放。
- [x] **M3-10 [P1] `fs.*` 沙盒文件读写模块**：基于 `SafePath` 限制在脚本目录内，提供安全二进制/文本读写、列目录、文件哈希与 ZIP 解压。
- [x] **M3-11 [P1] `http.*` 高级网络能力扩展**（v1.1.83 已上线：新增纯 Kotlin 零依赖 `ScriptHttpClient` 并接入 `ScriptHost.httpRequest`，向后兼容既有 `http.*` API 同时支持独立连接/读取超时、`X-MC-Download-To` 沙盒流式原子下载、`X-MC-Multipart-File` 表单文件上传、`<scriptDir>/.moonclicker_cookies.json` Cookie 持久化与对称清空、`X-MC-Proxy` HTTP/SOCKS/直连代理配置及取消令牌即时中断，附基于本地 HttpServer 的端到端契约单测）：支持自定义超时、流式文件下载/multipart 上传、Cookie 持久化与代理配置。
- [x] **M3-12 [P1] 脚本生命周期钩子 (`on_stop` / `on_pause` / `on_error`)**（v1.1.82 已上线：新增 `ScriptLifecycleHookParser` 与 `ScriptLifecycleHookDispatcher` 并全链路接入 `ScriptSession` 暂停/恢复/停止/异常退出事件，支持 `-- @hook` 与 `-- @on_stop`/`@on_pause`/`@on_resume`/`@on_error` 声明式钩子执行系统通知、HTTP/HTTPS Webhook、私有 KV 写入与对称清理、日志落盘及 `_lifecycle.*` 状态快照持久化，附端到端契约单测）：允许脚本在停止、暂停或异常退出前执行清理或通知。
- [x] **M3-13 [P1] `ui.*` 动态脚本配置表单 API**（v1.1.81 已上线：`ScriptVariableRule` 扩展支持 `ui.form`/`ui.config` 声明式表单与 `switch`/`slider`/`dropdown`/`text` 别名解析及原地回写，新增 `FloatingParamFormController` 并在 `FloatingControlService` 落地「调参」悬浮窗面板，支持开关/步进数值/下拉选项即时修改、对称重置草稿与保存落盘至 `main.lua` + 私有 KV `ui_param.*` + `PersistentLogStore` 审计，附端到端契约单测）：支持脚本声明开关、滑块、下拉框并在启动前或悬浮窗中即时调参。
- [x] **M3-14 [P2] `crypto.*` 常用编解码与哈希模块**（v1.1.90 已上线：新增纯 JVM `ScriptCryptoBridge` 并接入 `ScriptHost.cryptoRequest` 与内置编辑器快捷补全，支持 Base64 标准/URL-Safe、Hex、RFC 3986 URL 对称编解码，MD5/SHA-1/SHA-256/SHA-512 哈希，HMAC 签名与恒定时间 `verify_hmac`/`constant_time_equals` 防侧信道校验，以及有界 `random_hex`/`uuid`，附 RFC 测试向量契约单测）：内置 Base64、MD5、SHA256、HMAC、URL 编解码。
- [x] **M3-15 [P2] `ws.*` WebSocket 实时通信客户端**（v1.1.91 已上线：新增纯 Kotlin 零依赖 RFC 6455 `ScriptWebSocketClient` 并接入 `ScriptHost.wsRequest` 与 `cancelActiveCalls`/`close` 对称清理，支持 `ws://`/`wss://` 握手校验、客户端掩码帧、变长/分片消息重组、自动回复 Pong、带超时与取消令牌的 `recv`、非阻塞 `poll`、`status`/`list` 与优雅 `close`/`close_all`，附本地回环 RFC 6455 端到端契约单测）：支持脚本与云端中控或桌面端双向实时通信。
- [x] **M3-16 [P2] 内置实战示例脚本库扩充 (`BundledExamples`)**：补充多点找色、拟人点击、OCR、节点查找与 HTTP 模板。

## M4 悬浮窗交互与真机调试生产力
- [x] **M4-1 一键权限体检与保活引导页**：汇总 Shizuku/Root/无障碍、悬浮窗、通知、电池优化白名单状态并提供一键直达修复。
- [x] **M4-2 脚本详情页日志导出与快速分享**：支持将单次运行日志实时筛选、一键复制、保存本地与系统分享。
- [x] **M4-3 [P0] 悬浮窗实时日志控制台**（v1.1.52 已上线：复用 `PersistentLogStore` 实时订阅、暂停滚动、级别过滤、复制与对称清空）：在悬浮球展开菜单中支持弹出/折叠可拖拽日志面板，支持暂停滚动、关键词过滤与一键清空。
- [x] **M4-4 [P0] 悬浮窗实时取色与取坐标工具**（v1.1.52 已上线：`FIT_CENTER` 坐标精准映射到逻辑分辨率、多点采色/撤销/清空、一键复制 `color.find(...)` Lua 代码）：拖拽十字准星配合放大镜实时显示 `(x, y)` 与 RGB/HEX 色值，一键复制多点找色代码片段。
- [x] **M4-5 [P0] 音量键快捷急停/暂停脚本**：支持按音量下键立即暂停或急停脚本，防止误触失控无法点停悬浮球。
- [x] **M4-6 [P1] 悬浮窗区域框选截图与模板裁剪**（v1.1.60 已上线：悬浮窗新增「框选」模式与 `CropSelectionOverlayView` / `FloatingRegionCropController`，支持拖动框选高清裁剪经 `ScriptAssetRepository.writeTemplate` 同步落盘 PNG 与 `templates.json`，一键复制 Lua ROI 表与 `vision.find` 片段并落盘日志）：直接框选屏幕保存模板 PNG 并一键复制 ROI 坐标表。
- [x] **M4-7 [P1] 悬浮窗无障碍节点树实时拾取器**（v1.1.61 已上线：悬浮窗新增「节点」模式与 `NodeHighlightOverlayView` / `FloatingNodePickerController`，双源拉取无障碍/Shizuku 节点树，支持叶节点命中与父节点步进、高亮边框、`id`/`text`/`desc`/`bounds` 展示及一键复制 Native `node.*` 链式 Lua 代码）：点选屏幕元素高亮边框并展示 `id`/`text`/`desc`/`bounds`，一键复制 `node.*` 代码。
- [x] **M4-8 [P2] 悬浮控制样式皮肤系统**：提供多套悬浮球与展开条视觉主题、透明度、贴边半隐藏与呼吸运行态指示。
- [x] **M4-9 [P2] 悬浮窗 FPS 与脚本耗时 HUD 浮标**：实时展示帧率、单次找图/OCR 耗时与运行计时。
- [x] **M4-10 [P2] 悬浮窗横竖屏独立位置记忆**（v1.1.67 已上线：新增 `FloatingPositionStore` 独立原子持久化横/竖屏左右贴边与纵向比例及展开态坐标，`FloatingControlService` 接入 `onConfigurationChanged` 旋转实时贴边防遮挡与安全区裁剪，设置页新增「重置停靠位置」对称恢复入口）：自动记忆横竖屏停靠坐标并在旋转时贴边防遮挡。

## M5 脚本管理、编辑器与定时调度
- [x] **M5-1 [P1] 内置轻量级 Lua 代码编辑器**（v1.1.62 已上线：新增 `LuaEditorEngine` 与 `LuaCodeEditor`/`LuaHighlightedCodeViewer` 并接入 `ScriptDetailScreen`，支持暗/亮色语法高亮、同步行号、回车自动缩进、60 步撤销/重做与 MoonClicker API 快捷补全栏）：支持语法高亮、行号、自动缩进、常用 API 快捷补全栏与撤销/重做。
- [x] **M5-2 [P1] 脚本导入前静态语法预检**：通过 `luaL_loadbuffer` 预检语法错误并标注行号，提前拦截坏脚本。（v1.1.64 已交付纯 Kotlin 零依赖 Lua 5.4 词法与递归下降预检器 `LuaSyntaxChecker`，全链路接入 ZIP 导入、URL/订阅同步、MCP `push_and_run_script` 与内置编辑器保存，精确定位 `file:line:col` 并附端到端契约测试）
- [x] **M5-3 [P1] 脚本运行历史与统计看板**：记录每次运行时长、触发方式、退出原因、成功率与历史日志归档。
- [x] **M5-4 [P1] `ScriptScheduler` 定时任务条件增强**（v1.1.56 已上线：支持 `requireCharging`/`requireWifi` 环境条件约束、`maxRetryCount`/`retryDelaySeconds` 失败自动重试与 AlarmManager 唤醒、以及 `notifyOnResult` 系统结果通知，并在详情页 UI 与 MCP `set_script_schedule`/`get_script_schedule` 三端对齐）：支持充电/Wi-Fi 条件约束、失败自动重试次数与执行结果通知。
- [x] **M5-5 [P2] 脚本分组标签、置顶收藏与关键词搜索**（v1.1.65 已上线：新增 `ScriptOrganizationStore` 原子持久化 `script_organization.json`，支持置顶收藏对称切换、自定义分组标签增删归一化与按名称/描述/ID/标签关键词实时检索，`ScriptsScreen` 接入搜索筛选栏与标签编辑弹窗）：提升 `ScriptsScreen` 多脚本库检索与管理效率。
- [x] **M5-6 [P2] `ScriptSubscriptionManager` 增量更新与回滚**（v1.1.68 已上线：新增 `ScriptVersionSnapshotStore` 实现目录 SHA-256 增量指纹比对与 `main.lua` 行级变更预览，未变更脚本自动跳过覆写，升级前自动归档最多 5 份回滚快照并保留运行期 `.moonclicker_kv.json`，`SubscriptionsDialog` 展示变更日志与一键回滚入口）：支持版本差异比对、更新日志预览与一键回滚。
- [x] **M5-7 [P2] `.mcbackup` 整机脚本与配置一键迁移**（v1.1.66 已上线：新增 `FullBackupArchive` 打包导出/预览/恢复全部脚本、模板图片、脚本私有与全局 KV、分组标签、订阅源与定时任务，导入前强制执行 `SafePath` 防 ZipSlip 与 Lua 5.4 静态语法预检，支持合并跳过与原子覆盖两种模式并在 `ScriptsScreen` 提供一键备份/迁移入口）：打包导出/导入脚本、持久化变量与模板文件。

## M6 AI 推理、OCR 与象棋 UCI 能力
- [x] **M6-1 [P1] `Ocr.cpp` 白名单与置信度增强**（v1.1.169 已上线：C++ `Ocr.h`/`Ocr.cpp`/`LuaBindings.cpp` 支持 `whitelist`/`digits_only`/`min_confidence`/`rotate` 选项与旋转框逆映射；Kotlin 新增 `OcrPostProcessor` 并扩展 `OcrImagePreprocessor` 纯内存 ROI 90°/180°/270° 旋转、Unicode 白名单预设与置信度过滤，接入内置编辑器 `ocr.digits` 快捷补全，附 4 项端到端契约单测；C++ 原生产物待 NDK 环境重编）：支持纯数字/自定义字符白名单、ROI 方向矫正与置信度阈值过滤。
- [x] **M6-2 [P1] OCR / ONNX Runtime 硬件加速自适应**（v1.1.171 已上线：新增 `OcrAcceleratorPolicy` / `OcrExecutionProvider` 与 `DeviceHardwareProfile` 硬件画像决策器，支持 NNAPI/XNNPACK/CPU 自动择优、温控/低内存规避 NNAPI 与线程动态封顶（`<=2`）及终端 CPU 安全回退；扩展 `OcrRuntime`、C++ `OrtLoader`/`Ocr.h`/`Ocr.cpp` 动态 `dlsym` 加载 NNAPI（FP16）/XNNPACK 并捕获异常自动降级 CPU；接入 `AppSettings` 持久化、`OcrManager` 热重载与校准候选线程推荐、`OcrSettingsSection` 设置页后端切换与运行计划展示，附 4 项端到端契约单测）：按需启用 NNAPI / XNNPACK 并动态调节线程数，降低中低端设备识别耗时。
- [ ] **M6-3 [P1] 通用 ONNX 目标检测模块 (`yolo.*`)**：支持脚本自带轻量级 `.onnx` 模型进行棋子/道具/目标实时检测。
- [x] **M6-4 [P1] `PikafishNnueManager` 多镜像源与断点续传校验**（v1.1.59 已上线：新增纯 JVM `ResumableMirrorDownloader`，支持多镜像故障转移、HTTP 206/416 断点续传与对称缓存清理、SHA-256 完整性校验与持久化元数据，并在设置页提供一键校验与期望 SHA-256 配置）：支持镜像故障转移、断点续传与 SHA256 完整性校验。
- [x] **M6-5 [P2] UCI 引擎 `MultiPV` 与动态思考预算**（v1.1.79 已上线：新增 `UciMultiPvSupport` 与 `UciEngineManager` 的 `MultiPV` 多候选走法/评分/WDL 解析、基于剩余时钟/加秒/阶段回合数的动态思考预算分配，以及 `configure` 热切换开局库/残局库/权重与对称卸载路径安全校验，附端到端契约单测）：支持返回多候选走法及评分、动态时间预算与开局库/残局库热切换。

## M7 Workbench 联调、跨架构构建与工程质量
- [x] **M7-1 [P1] Gradle `-Pabi` 动态多 ABI 构建参数**：支持通过 `-Pabi=arm64-v8a` / `-Pabi=x86` / `-Pabi=arm64-v8a,x86` 一键切换构建架构，默认保持 `arm64-v8a`。
- [ ] **M7-2 [P1] `x86_64` 原生 ABI 完整适配**：补齐 `x86_64` 的 `libpikafish.so` 与 OpenCV 5 静态库支持，兼容 64 位 WSA 与现代模拟器。
- [x] **M7-3 [P1] `WorkbenchServer` 局域网扫码配对与 Web 调试面板**：二维码携带 IP + 一次性 Token，支持浏览器实时投屏、取色与 REPL。（v1.1.63 已交付 `QrCodeEncoder` + `WorkbenchAuthStore` 一次性配对令牌 + `WorkbenchWebPanelRoutes` 离线 Web 调试面板 + `GET /displays/{id}/screenshot` + `DeveloperOptionsScreen` 扫码配对卡片与契约测试）
- [x] **M7-4 [P1] `WorkbenchMcpRoutes` MCP 工具集扩展**（远程崩溃日志已于 AUD-C3 闭环；v1.1.58 补齐 `MultiColorVerifier` 与 MCP `verify_multi_color` / `read_script_source` / `push_and_run_script`、审计落盘与 Schema 契约快照）：支持远程拉取崩溃日志、在线验证多点找色、热推并运行脚本。
- [ ] **M7-5 [P1] Native C++ GoogleTest 单元测试套件**：覆盖 `VisionMatcher` 颜色通道/ROI/找色、`HumanTouch` 轨迹边界与 `TextMatch`。

## M8 极致稳定性、保活与安全
- [x] **M8-1 全局未捕获异常崩溃日志持久化**：将 Native/JVM 崩溃堆栈自动落盘至 `files/crash_logs/` 并在关于页支持查看与导出。
- [x] **M8-2 [P0] 前台保活通知与异常自恢复强化**：完善 `ScriptStatusNotifier` 通知栏暂停/继续/急停交互，新增低电量或过热自动保护暂停。
- [x] **M8-3 [P2] Keystore 敏感凭据加密与备份隔离**：使用 Android Keystore 加密 `WorkbenchAuthStore` 与敏感 `data.*` 变量，完善 `data_extraction_rules.xml`。

## M9 免 Shizuku / 免 Root 内置无线 ADB 自举通道
- [x] **M9-1 [P1] 无线 ADB 密钥持久化、mDNS 端口发现与 TLS 配对客户端**（v1.1.138 已上线：`AdbKeyStore`、`AdbMdnsDiscovery`、`AdbPairingProtocol` 含 Ed25519-SHA512 SPAKE2 与 TLSv1.3 `AdbPairingClient` 及回环契约单测）：实现 ADB RSA 密钥对生成与持久化存储、Android 11+ `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp` mDNS 端口自动发现，以及基于 SPAKE2 + TLSv1.3 的 6 位配对码无线调试配对客户端（含纯 JVM 协议契约单测）。
- [x] **M9-2 [P1] 内置无线 ADB 协议客户端与 `app_process` 自举常驻服务**（v1.1.139 已上线：`AdbProtocolClient`、`WirelessAdbBootstrap`、`WirelessAdbServerMain` 与双模式回环契约单测）：实现 ADB TLS/TCP 协议帧（`CNXN`/`AUTH`/`OPEN`/`WRTE`/`CLSE`）收发，通过本机 `adbd`（UID 2000 `shell`）执行 `app_process` 拉起 `MoonClickerService` 并经 Binder 回传 App（摆脱对 Shizuku App 的依赖，不依赖 ADB 长连接，兼容 Android 10 及以下 `tcpip 5555`），补齐对称停止与超时清理。
- [x] **M9-3 [P1] 无线 ADB 通道接入 `WorkMode`、故障切换与三端健康观测**（v1.1.142 已上线：新增 `WorkMode.WIRELESS_ADB` 与 `supportsVirtualDisplay`、`WirelessAdbChannelManager` + `WirelessAdbBinderProvider` 全生命周期连接/死亡监听/对称断开与落盘日志，接入 `ShizukuManager`/`ChannelFailoverController`/`ScriptSession`/`SettingsScreen`/`HealthCheckViewModel`/`KeepAliveHealthChecker`/`SystemHealthService` 与 MCP 健康观测及契约单测）：新增 `WorkMode.WIRELESS_ADB` 通道并接入 `ChannelFailoverController` 心跳探活与故障自动降级/重连，同步在 `KeepAliveHealthChecker`、`SystemHealthService` 与 MCP `get_channel_health` / `recover_channel` 完整透出无线 ADB 配对态与连接态。
- [x] **M9-4 [P1] 通知栏 6 位配对码直填与重启免重配一键引导 UI**（v1.1.147 已上线：`WirelessAdbPairingService` 前台 mDNS + `RemoteInput` 6 位配对码直填与对称停止、`WirelessAdbPairingCoordinator`/`WirelessAdbPairingCodeParser`/`WirelessAdbOemGuideCatalog`、`WirelessAdbChannelManager.pair()`、`WirelessAdbSetupDialog` 接入权限体检页与设置页及契约单测）：在权限体检页与设置页提供「无线 ADB 配对」引导，支持通知栏 `RemoteInput` 直接输入 6 位配对码完成免电脑配对、设备重启后一键免重配重连，并针对小米/HyperOS、OPPO、vivo 展示对应模拟点击安全开关指引。
