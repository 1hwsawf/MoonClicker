# MoonClicker 质量门禁与完成定义 (AI_QUALITY_GATES)

为彻底杜绝“只能启动不能停止、脚本资源跨端调不到、日志未落盘、编译过但未接线”等半成品问题，**每一轮迭代提交前必须逐项通过以下 4 道硬门禁**，任何一项不通过均不得勾选任务完成或提交。

## 门禁 1：全生命周期对称性检查（Symmetry Gate）
凡涉及控制、任务、会话、资源或后台服务的改动，必须成对交付：
- **启停对称**：有 `Start / Enable / Schedule` 必有 `Stop / Disable / Cancel / Timeout`。
- **增删改查对称**：有 `Create / Write` 必有 `Read / Update / Delete` 与错误反馈。
- **持久化与恢复对称**：有内存运行态必有进程被杀或系统重启后的恢复/清理逻辑。

## 门禁 2：UI / Lua / MCP 三端能力对齐检查（Tri-Surface Parity Gate）
核心能力必须下沉到统一 Repository / Service 层，严禁在 UI 或单一路由中私自拼路径、私存内存状态：
- 脚本图片/模板资源统一通过 `ScriptAssetRepository`（`script://<scriptId>/<path>`）访问。
- 脚本运行日志与系统事件统一通过 `PersistentLogStore` 落盘与查询。
- 定时调度与脚本生命周期控制统一通过 `ScriptScheduler` / `ScriptSession` 收口，并同步评估是否需暴露到 `WorkbenchMcpRoutes`。

## 门禁 3：可观测性与容错底线（Observability & Resilience Gate）
- 关键状态变更（启动、停止、定时触发、超时强停、降级、失败）必须写入 `PersistentLogStore` 或明确日志，禁止静默吞异常（empty catch）。
- 外部输入路径（文件名、脚本 ID、URI）必须经过 `SafePath` 校验，阻止目录穿越。
- 严禁在生产代码中遗留未实现的 `TODO` / `NotImplemented` 占位。

## 门禁 4：端到端契约测试与构建验证（Contract & Build Gate）
- 不允许仅用孤立工具类单测替代接线验证：必须包含覆盖“入口（MCP JSON-RPC / Scheduler / Repository）→ 存储落盘 → 重新加载/边界异常”的契约测试。
- 提交前必须运行 `scripts/verify_gates.sh`（四道自动化门禁：① 治理文档、版本号与 `docs/mcp-schema-snapshot.json` 完整性检查；② 静态代码卫生检查，阻断 `TODO()`/`NotImplementedError`/空 `catch`；③ MCP Schema 契约快照与生命周期对称性/审计白名单对齐测试 `McpSchemaContractTest` 及全量 `:app:testDebugUnitTest`；④ `:app:assembleDebug` 全量编译打包，支持无本地 NDK 时在未改 C++ 场景自动复用预编译产物），全部通过后方可 `git commit`。
- 当有意新增或修改 MCP 工具参数 Schema 时，须通过 `UPDATE_MCP_SNAPSHOT=true ./gradlew :app:testDebugUnitTest --tests "com.xaxaxax.moonclicker.workbench.McpSchemaContractTest"` 更新 `docs/mcp-schema-snapshot.json` 并随代码一并提交。
