package com.xaxaxax.moonclicker.ocr

/**
 * ONNX Runtime OCR 执行后端（Execution Provider）选项。
 *
 * - [AUTO]：按设备 Android 版本、核心数、低内存与温控状态自动在 NNAPI / XNNPACK / CPU 间择优并保留回退链。
 * - [NNAPI]：优先启用 Android Neural Networks API（需 Android 10+ 且 ORT 内置 NNAPI EP），失败自动降级。
 * - [XNNPACK]：启用 ARM NEON / x86 SIMD 优化的 XNNPACK CPU 加速后端，失败自动降级 CPU。
 * - [CPU]：强制使用标准 ORT CPU Execution Provider。
 */
enum class OcrExecutionProvider(
    val id: String,
    val displayName: String,
    val description: String,
    val ortProviderName: String,
) {
    AUTO(
        id = "auto",
        displayName = "自动适配",
        description = "按设备算力与温控在 NNAPI / XNNPACK / CPU 间自动择优",
        ortProviderName = "AUTO",
    ),
    NNAPI(
        id = "nnapi",
        displayName = "NNAPI 硬件加速",
        description = "优先调用 NPU/DSP 加速（Android 10+），不可用时自动回退",
        ortProviderName = "NnapiExecutionProvider",
    ),
    XNNPACK(
        id = "xnnpack",
        displayName = "XNNPACK 加速",
        description = "启用 SIMD 向量化 CPU 推理，兼顾速度与兼容性",
        ortProviderName = "XnnpackExecutionProvider",
    ),
    CPU(
        id = "cpu",
        displayName = "标准 CPU",
        description = "仅使用标准 CPU 执行器，稳定性最高",
        ortProviderName = "CPUExecutionProvider",
    );

    companion object {
        fun fromId(raw: String?): OcrExecutionProvider {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == normalized } ?: AUTO
        }
    }
}

/**
 * 设备硬件与运行态画像，用于纯 JVM 确定性决策（无 Android Framework 强依赖）。
 */
data class DeviceHardwareProfile(
    val cpuCores: Int,
    val sdkInt: Int,
    val isLowRamDevice: Boolean = false,
    val isThermalThrottled: Boolean = false,
    /** ORT `GetAvailableProviders()` 返回的可用 EP 名称集合；为空表示尚未探测（按平台规则推断）。 */
    val availableProviders: Set<String> = emptySet(),
) {
    val safeCpuCores: Int get() = cpuCores.coerceIn(1, OcrAcceleratorPolicy.MAX_THREADS)
}

/**
 * OCR / ONNX Runtime 自适应加速执行计划。
 */
data class OcrAcceleratorPlan(
    val requestedProvider: OcrExecutionProvider,
    val resolvedProvider: OcrExecutionProvider,
    val fallbackChain: List<OcrExecutionProvider>,
    val recommendedThreads: Int,
    val reason: String,
) {
    val summary: String
        get() = "${resolvedProvider.displayName} · ${recommendedThreads}线程"
}

/**
 * M6-2：OCR / ONNX Runtime 硬件加速与线程数自适应决策引擎。
 *
 * 规则：
 * 1. 线程优先级：手动指定 (`manualThreads > 0`) > 实测校准 (`calibratedThreads > 0`) > 硬件画像启发式；
 *    温控限频场景下，非手动模式自动将线程上限压低至 `<= 2`，降低发热与掉频抖动。
 * 2. 后端降级链保证以 [OcrExecutionProvider.CPU] 收尾，任何硬件后端不可用时均可无损回退。
 */
object OcrAcceleratorPolicy {
    const val MIN_THREADS = 1
    const val MAX_THREADS = 16
    const val MIN_NNAPI_SDK_INT = 29

    const val ORT_NNAPI = "NnapiExecutionProvider"
    const val ORT_XNNPACK = "XnnpackExecutionProvider"
    const val ORT_CPU = "CPUExecutionProvider"

    fun resolve(
        requested: OcrExecutionProvider,
        profile: DeviceHardwareProfile,
        manualThreads: Int = 0,
        calibratedThreads: Int = 0,
    ): OcrAcceleratorPlan {
        val cores = profile.safeCpuCores
        val probed = profile.availableProviders.isNotEmpty()
        val hasNnapi = profile.sdkInt >= MIN_NNAPI_SDK_INT &&
            (!probed || ORT_NNAPI in profile.availableProviders)
        val hasXnnpack = !probed || ORT_XNNPACK in profile.availableProviders

        val (resolved, reason) = when (requested) {
            OcrExecutionProvider.CPU -> OcrExecutionProvider.CPU to "用户指定标准 CPU 后端"
            OcrExecutionProvider.XNNPACK -> {
                if (hasXnnpack) {
                    OcrExecutionProvider.XNNPACK to "用户指定 XNNPACK SIMD 后端"
                } else {
                    OcrExecutionProvider.CPU to "当前 ORT 不包含 XNNPACK，已回退标准 CPU"
                }
            }
            OcrExecutionProvider.NNAPI -> {
                when {
                    profile.sdkInt < MIN_NNAPI_SDK_INT -> {
                        val fallback = if (hasXnnpack) OcrExecutionProvider.XNNPACK else OcrExecutionProvider.CPU
                        fallback to "Android 版本低于 10，NNAPI 不可用，已降级 ${fallback.id}"
                    }
                    probed && ORT_NNAPI !in profile.availableProviders -> {
                        val fallback = if (hasXnnpack) OcrExecutionProvider.XNNPACK else OcrExecutionProvider.CPU
                        fallback to "当前 ORT 未内置 NNAPI EP，已降级 ${fallback.id}"
                    }
                    profile.isThermalThrottled -> {
                        val fallback = if (hasXnnpack) OcrExecutionProvider.XNNPACK else OcrExecutionProvider.CPU
                        fallback to "设备处于温控限频状态，已避让 NNAPI 并降级 ${fallback.id}"
                    }
                    else -> OcrExecutionProvider.NNAPI to "用户指定 NNAPI 硬件加速"
                }
            }
            OcrExecutionProvider.AUTO -> {
                when {
                    profile.isThermalThrottled -> {
                        val fallback = if (hasXnnpack) OcrExecutionProvider.XNNPACK else OcrExecutionProvider.CPU
                        fallback to "温控保护生效，自动切换至低功耗 ${fallback.id}"
                    }
                    !profile.isLowRamDevice && profile.sdkInt >= MIN_NNAPI_SDK_INT &&
                        probed && ORT_NNAPI in profile.availableProviders -> {
                        OcrExecutionProvider.NNAPI to "探测到 NNAPI 可用且设备非低内存，自动启用 NNAPI"
                    }
                    hasXnnpack -> {
                        val note = if (profile.isLowRamDevice) {
                            "低内存设备自动避让 NNAPI，启用轻量 XNNPACK"
                        } else {
                            "自动启用 XNNPACK SIMD 加速（兼容中低端与旗舰设备）"
                        }
                        OcrExecutionProvider.XNNPACK to note
                    }
                    else -> OcrExecutionProvider.CPU to "未检测到加速后端，回退标准 CPU"
                }
            }
        }

        val chain = buildFallbackChain(resolved)
        val threads = resolveThreads(
            resolvedProvider = resolved,
            cores = cores,
            isLowRamDevice = profile.isLowRamDevice,
            isThermalThrottled = profile.isThermalThrottled,
            manualThreads = manualThreads,
            calibratedThreads = calibratedThreads,
        )

        return OcrAcceleratorPlan(
            requestedProvider = requested,
            resolvedProvider = resolved,
            fallbackChain = chain,
            recommendedThreads = threads,
            reason = reason,
        )
    }

    /** 构造以 [primary] 为起点、必以 [OcrExecutionProvider.CPU] 结尾的无重复回退链。 */
    fun buildFallbackChain(primary: OcrExecutionProvider): List<OcrExecutionProvider> = when (primary) {
        OcrExecutionProvider.AUTO,
        OcrExecutionProvider.NNAPI -> listOf(
            OcrExecutionProvider.NNAPI,
            OcrExecutionProvider.XNNPACK,
            OcrExecutionProvider.CPU,
        )
        OcrExecutionProvider.XNNPACK -> listOf(
            OcrExecutionProvider.XNNPACK,
            OcrExecutionProvider.CPU,
        )
        OcrExecutionProvider.CPU -> listOf(OcrExecutionProvider.CPU)
    }

    /** 按设备核心数与内存档位动态生成校准候选线程列表，避免低端机盲目拉满大核线程。 */
    fun selectCandidateThreads(profile: DeviceHardwareProfile): List<Int> {
        val cores = profile.safeCpuCores
        val base = when {
            profile.isLowRamDevice || cores <= 4 -> listOf(1, 2)
            cores <= 6 -> listOf(1, 2, 3, 4)
            else -> listOf(1, 2, 4)
        }
        return base.asSequence()
            .filter { it in MIN_THREADS..cores }
            .distinct()
            .toList()
            .ifEmpty { listOf(1) }
    }

    private fun resolveThreads(
        resolvedProvider: OcrExecutionProvider,
        cores: Int,
        isLowRamDevice: Boolean,
        isThermalThrottled: Boolean,
        manualThreads: Int,
        calibratedThreads: Int,
    ): Int {
        if (manualThreads > 0) {
            return manualThreads.coerceIn(MIN_THREADS, MAX_THREADS)
        }
        if (calibratedThreads > 0) {
            val clamped = calibratedThreads.coerceIn(MIN_THREADS, cores)
            return if (isThermalThrottled) minOf(clamped, 2) else clamped
        }
        if (isThermalThrottled) {
            return minOf(2, maxOf(1, cores / 2))
        }
        if (resolvedProvider == OcrExecutionProvider.NNAPI) {
            return minOf(2, cores)
        }
        return when {
            isLowRamDevice || cores <= 4 -> minOf(2, cores)
            cores <= 6 -> minOf(3, cores)
            else -> minOf(4, cores)
        }
    }
}
