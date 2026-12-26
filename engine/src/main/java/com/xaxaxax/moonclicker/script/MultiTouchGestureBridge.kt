package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.IMoonClickerService
import timber.log.Timber
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 面向 Lua `input.pinch` / `input.rotate` / `input.multi_touch` 的多点触控手势编排器（M2-7）：
 *
 * - 复用底层 [IMoonClickerService.multiTouchSwipe]（兼容 Shizuku / Root / 无障碍通道）。
 * - **双指缩放 (`pinch`)** 与 **双指旋转 (`rotate`)**：使用 Smoothstep S 型平滑插值生成对称双指轨迹并并发注入。
 * - **多指并发轨迹 (`multi_touch`)**：支持最多 10 指同时/错峰（`delayMs`）注入，支持 `keep=true` 保持按压。
 * - **全生命周期对称**：所有按住态与在途手势指针统一登记在 [heldPointers]，支持 `release` / `release_all` / [close] 及 [ScriptCancellationToken] 毫秒级中断释放，杜绝幽灵触点残留。
 */
class MultiTouchGestureBridge(
    private val service: IMoonClickerService,
    private val displayId: Int,
    private val sleepFn: (Long, ScriptCancellationToken?) -> Boolean = ::interruptibleSleep,
) : AutoCloseable {

    data class FingerStroke(
        val pointerId: Int,
        val points: IntArray,
        val durationMs: Long,
        val delayMs: Long = 0L,
        val keep: Boolean = false,
    )

    private val heldPointers = ConcurrentHashMap<Int, Pair<Int, Int>>()

    fun dispatch(
        action: String,
        payloadJson: String? = null,
        cancellationToken: ScriptCancellationToken? = null,
    ): ByteArray {
        val normalized = action.trim().lowercase(Locale.ROOT)
        return try {
            when (normalized) {
                "pinch" -> handlePinch(payloadJson, cancellationToken)
                "rotate" -> handleRotate(payloadJson, cancellationToken)
                "multi_touch", "multitouch" -> handleMultiTouch(payloadJson, cancellationToken)
                "release" -> {
                    val map = parseFlatMap(payloadJson)
                    val pointerId = map["id"]?.toIntOrNull()
                        ?: map["pointerId"]?.toIntOrNull()
                        ?: return errorJson("input.release 缺少合法的 pointerId")
                    val released = releasePointer(pointerId)
                    okJson("{\"pointerId\":$pointerId,\"released\":$released}")
                }
                "release_all" -> {
                    val count = releaseAllHeld()
                    okJson("{\"releasedCount\":$count}")
                }
                "active_pointers" -> {
                    val ids = heldPointers.keys.sorted().joinToString(",")
                    okJson("{\"count\":${heldPointers.size},\"pointerIds\":[$ids]}")
                }
                else -> errorJson("未知的多点触控操作：$action")
            }
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "multiTouch.$normalized invalid argument")
            errorJson(e.message ?: "参数非法")
        } catch (e: Exception) {
            Timber.w(e, "multiTouch.$normalized failed")
            errorJson("多点触控执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun close() {
        releaseAllHeld()
    }

    fun releasePointer(pointerId: Int): Boolean {
        val last = heldPointers.remove(pointerId) ?: return false
        runCatching {
            service.multiTouchSwipe(pointerId, displayId, intArrayOf(last.first, last.second), 0L, false)
        }.onFailure { Timber.w(it, "releasePointer($pointerId) failed") }
        return true
    }

    fun releaseAllHeld(): Int {
        val keys = heldPointers.keys.toList()
        var released = 0
        for (id in keys) {
            if (releasePointer(id)) released++
        }
        return released
    }

    private fun handlePinch(payloadJson: String?, cancellationToken: ScriptCancellationToken?): ByteArray {
        val params = parseFlatMap(payloadJson)
        val cx = params["cx"]?.toDoubleOrNull() ?: params["x"]?.toDoubleOrNull()
            ?: return errorJson("pinch 缺少中心点 cx")
        val cy = params["cy"]?.toDoubleOrNull() ?: params["y"]?.toDoubleOrNull()
            ?: return errorJson("pinch 缺少中心点 cy")
        if (!cx.isFinite() || !cy.isFinite()) {
            return errorJson("pinch 中心点坐标必须为有限数值")
        }
        val startRadius = params["startRadius"]?.toDoubleOrNull() ?: params["fromRadius"]?.toDoubleOrNull()
            ?: return errorJson("pinch 缺少 startRadius")
        val endRadius = params["endRadius"]?.toDoubleOrNull() ?: params["toRadius"]?.toDoubleOrNull()
            ?: return errorJson("pinch 缺少 endRadius")
        if (!startRadius.isFinite() || !endRadius.isFinite() || startRadius < 0.0 || endRadius < 0.0) {
            return errorJson("pinch 半径不能为负数且必须为有限数值")
        }
        val durationMs = (params["durationMs"]?.toLongOrNull() ?: DEFAULT_DURATION_MS).coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        val angleDeg = params["angleDeg"]?.toDoubleOrNull() ?: 45.0
        if (!angleDeg.isFinite()) {
            return errorJson("pinch 角度必须为有限数值")
        }
        val steps = (params["steps"]?.toIntOrNull() ?: DEFAULT_STEPS).coerceIn(2, MAX_STEPS)

        val (fingerA, fingerB) = buildPinchTrajectories(cx, cy, startRadius, endRadius, angleDeg, steps)
        val strokes = listOf(
            FingerStroke(pointerId = PINCH_POINTER_A, points = fingerA, durationMs = durationMs),
            FingerStroke(pointerId = PINCH_POINTER_B, points = fingerB, durationMs = durationMs),
        )
        val completed = executeStrokes(strokes, cancellationToken)
        return okJson("{\"gesture\":\"pinch\",\"fingers\":2,\"durationMs\":$durationMs,\"steps\":$steps,\"cancelled\":${!completed}}")
    }

    private fun handleRotate(payloadJson: String?, cancellationToken: ScriptCancellationToken?): ByteArray {
        val params = parseFlatMap(payloadJson)
        val cx = params["cx"]?.toDoubleOrNull() ?: params["x"]?.toDoubleOrNull()
            ?: return errorJson("rotate 缺少中心点 cx")
        val cy = params["cy"]?.toDoubleOrNull() ?: params["y"]?.toDoubleOrNull()
            ?: return errorJson("rotate 缺少中心点 cy")
        if (!cx.isFinite() || !cy.isFinite()) {
            return errorJson("rotate 中心点坐标必须为有限数值")
        }
        val radius = params["radius"]?.toDoubleOrNull() ?: return errorJson("rotate 缺少 radius")
        if (!radius.isFinite() || radius <= 0.0) return errorJson("rotate 半径必须大于 0 且为有限数值")
        val startAngleDeg = params["startAngleDeg"]?.toDoubleOrNull() ?: 0.0
        val deltaAngleDeg = params["deltaAngleDeg"]?.toDoubleOrNull() ?: 90.0
        if (!startAngleDeg.isFinite() || !deltaAngleDeg.isFinite()) {
            return errorJson("rotate 角度必须为有限数值")
        }
        val durationMs = (params["durationMs"]?.toLongOrNull() ?: DEFAULT_DURATION_MS).coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        val steps = (params["steps"]?.toIntOrNull() ?: DEFAULT_STEPS).coerceIn(2, MAX_STEPS)

        val (fingerA, fingerB) = buildRotateTrajectories(cx, cy, radius, startAngleDeg, deltaAngleDeg, steps)
        val strokes = listOf(
            FingerStroke(pointerId = PINCH_POINTER_A, points = fingerA, durationMs = durationMs),
            FingerStroke(pointerId = PINCH_POINTER_B, points = fingerB, durationMs = durationMs),
        )
        val completed = executeStrokes(strokes, cancellationToken)
        return okJson("{\"gesture\":\"rotate\",\"fingers\":2,\"durationMs\":$durationMs,\"steps\":$steps,\"cancelled\":${!completed}}")
    }

    private fun handleMultiTouch(payloadJson: String?, cancellationToken: ScriptCancellationToken?): ByteArray {
        val strokes = parseMultiTouchStrokes(payloadJson)
        if (strokes.isEmpty()) return errorJson("multi_touch 至少需要 1 条触控轨迹")
        if (strokes.size > MAX_FINGERS) return errorJson("multi_touch 最多支持 $MAX_FINGERS 指并发")

        val completed = executeStrokes(strokes, cancellationToken)
        val maxEndMs = strokes.maxOf { it.delayMs + it.durationMs }
        return okJson("{\"gesture\":\"multi_touch\",\"fingers\":${strokes.size},\"durationMs\":$maxEndMs,\"cancelled\":${!completed}}")
    }

    private fun releaseTransientPointers(
        transientPointers: List<Pair<Int, Pair<Int, Int>>>,
        reason: String,
    ) {
        for ((pid, pos) in transientPointers) {
            runCatching {
                service.multiTouchSwipe(pid, displayId, intArrayOf(pos.first, pos.second), 0L, false)
            }.onFailure { Timber.w(it, "$reason pointer $pid failed") }
        }
    }

    private fun executeStrokes(
        strokes: List<FingerStroke>,
        cancellationToken: ScriptCancellationToken?,
    ): Boolean {
        if (cancellationToken?.isCancelled == true) return false

        val sorted = strokes.sortedBy { it.delayMs }
        val transientPointers = ArrayList<Pair<Int, Pair<Int, Int>>>(sorted.size)
        var elapsedMs = 0L
        var maxFinishMs = 0L

        try {
            for (stroke in sorted) {
                if (cancellationToken?.isCancelled == true) {
                    releaseTransientPointers(transientPointers, "abort release")
                    return false
                }
                val waitBefore = stroke.delayMs - elapsedMs
                if (waitBefore > 0L) {
                    if (!sleepFn(waitBefore, cancellationToken)) {
                        releaseTransientPointers(transientPointers, "abort release")
                        return false
                    }
                    elapsedMs = stroke.delayMs
                }
                val endX = stroke.points[stroke.points.size - 2]
                val endY = stroke.points[stroke.points.size - 1]
                service.multiTouchSwipe(stroke.pointerId, displayId, stroke.points, stroke.durationMs, stroke.keep)
                if (stroke.keep) {
                    heldPointers[stroke.pointerId] = endX to endY
                } else {
                    transientPointers += stroke.pointerId to (endX to endY)
                }
                val finishAt = stroke.delayMs + stroke.durationMs
                if (finishAt > maxFinishMs) maxFinishMs = finishAt
            }

            val remaining = maxFinishMs - elapsedMs
            if (remaining > 0L) {
                if (!sleepFn(remaining, cancellationToken)) {
                    // 脚本中途被取消时主动抬起所有在途指针，防止残留按压状态
                    releaseTransientPointers(transientPointers, "abort release")
                    return false
                }
            }
            return true
        } catch (e: Exception) {
            releaseTransientPointers(transientPointers, "error cleanup")
            throw e
        }
    }

    private fun okJson(dataObjectJson: String): ByteArray =
        "{\"ok\":true,\"data\":$dataObjectJson}".toByteArray(StandardCharsets.UTF_8)

    private fun errorJson(message: String): ByteArray =
        "{\"ok\":false,\"error\":${ScriptCryptoBridge.escapeJson(message)}}".toByteArray(StandardCharsets.UTF_8)

    companion object {
        const val MAX_FINGERS = 10
        const val MAX_POINTS_PER_STROKE = 256
        const val MIN_DURATION_MS = 50L
        const val DEFAULT_DURATION_MS = 350L
        const val MAX_DURATION_MS = 30_000L
        const val MAX_DELAY_MS = 10_000L
        const val DEFAULT_STEPS = 12
        const val MAX_STEPS = 64
        const val PINCH_POINTER_A = 100
        const val PINCH_POINTER_B = 101

        internal fun smoothstep(t: Double): Double {
            val c = t.coerceIn(0.0, 1.0)
            return c * c * (3.0 - 2.0 * c)
        }

        internal fun buildPinchTrajectories(
            cx: Double,
            cy: Double,
            startRadius: Double,
            endRadius: Double,
            angleDeg: Double,
            steps: Int,
        ): Pair<IntArray, IntArray> {
            val rad = angleDeg * PI / 180.0
            val dx = cos(rad)
            val dy = sin(rad)
            val a = IntArray(steps * 2)
            val b = IntArray(steps * 2)
            for (i in 0 until steps) {
                val u = if (steps <= 1) 1.0 else smoothstep(i.toDouble() / (steps - 1))
                val r = startRadius + (endRadius - startRadius) * u
                a[i * 2] = (cx + dx * r).roundToInt().coerceAtLeast(0)
                a[i * 2 + 1] = (cy + dy * r).roundToInt().coerceAtLeast(0)
                b[i * 2] = (cx - dx * r).roundToInt().coerceAtLeast(0)
                b[i * 2 + 1] = (cy - dy * r).roundToInt().coerceAtLeast(0)
            }
            return a to b
        }

        internal fun buildRotateTrajectories(
            cx: Double,
            cy: Double,
            radius: Double,
            startAngleDeg: Double,
            deltaAngleDeg: Double,
            steps: Int,
        ): Pair<IntArray, IntArray> {
            val a = IntArray(steps * 2)
            val b = IntArray(steps * 2)
            for (i in 0 until steps) {
                val u = if (steps <= 1) 1.0 else smoothstep(i.toDouble() / (steps - 1))
                val rad = (startAngleDeg + deltaAngleDeg * u) * PI / 180.0
                val ox = cos(rad) * radius
                val oy = sin(rad) * radius
                a[i * 2] = (cx + ox).roundToInt().coerceAtLeast(0)
                a[i * 2 + 1] = (cy + oy).roundToInt().coerceAtLeast(0)
                b[i * 2] = (cx - ox).roundToInt().coerceAtLeast(0)
                b[i * 2 + 1] = (cy - oy).roundToInt().coerceAtLeast(0)
            }
            return a to b
        }

        internal fun parseMultiTouchStrokes(json: String?): List<FingerStroke> {
            if (json.isNullOrBlank()) throw IllegalArgumentException("multi_touch 缺少轨迹 JSON")
            val trimmed = json.trim()
            if (!trimmed.startsWith('[') || !trimmed.endsWith(']')) {
                throw IllegalArgumentException("multi_touch 参数必须为 JSON 数组")
            }
            val objects = splitTopLevelObjects(trimmed.substring(1, trimmed.length - 1))
            val strokes = ArrayList<FingerStroke>(objects.size)
            objects.forEachIndexed { idx, objStr ->
                val map = parseFlatMap(objStr)
                val pointerId = map["id"]?.toIntOrNull()
                    ?: map["pointerId"]?.toIntOrNull()
                    ?: (200 + idx)
                val durationMs = (map["durationMs"]?.toLongOrNull() ?: DEFAULT_DURATION_MS).coerceIn(0L, MAX_DURATION_MS)
                val delayMs = (map["delayMs"]?.toLongOrNull() ?: 0L).coerceIn(0L, MAX_DELAY_MS)
                val keep = map["keep"]?.equals("true", ignoreCase = true) == true
                val pointsRaw = extractPointsArray(objStr)
                    ?: throw IllegalArgumentException("第 ${idx + 1} 条轨迹缺少 points 数组")
                if (pointsRaw.size < 2 || pointsRaw.size % 2 != 0) {
                    throw IllegalArgumentException("第 ${idx + 1} 条轨迹坐标点格式非法")
                }
                val pts = if (pointsRaw.size == 2) {
                    intArrayOf(pointsRaw[0], pointsRaw[1], pointsRaw[0], pointsRaw[1])
                } else {
                    pointsRaw
                }
                strokes += FingerStroke(
                    pointerId = pointerId,
                    points = pts,
                    durationMs = durationMs,
                    delayMs = delayMs,
                    keep = keep,
                )
            }
            return strokes
        }

        private fun splitTopLevelObjects(inner: String): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var inStr = false
            var escaped = false
            var start = -1
            for (i in inner.indices) {
                val ch = inner[i]
                if (inStr) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inStr = false
                    continue
                }
                when (ch) {
                    '"' -> inStr = true
                    '{' -> {
                        if (depth == 0) start = i
                        depth++
                    }
                    '}' -> {
                        depth--
                        if (depth == 0 && start >= 0) {
                            out += inner.substring(start, i + 1)
                            start = -1
                        }
                    }
                }
            }
            return out
        }

        private fun extractPointsArray(objJson: String): IntArray? {
            val keyIdx = objJson.indexOf("\"points\"")
            if (keyIdx < 0) return null
            val openBracket = objJson.indexOf('[', keyIdx)
            if (openBracket < 0) return null
            var depth = 0
            var endBracket = -1
            for (i in openBracket until objJson.length) {
                when (objJson[i]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            endBracket = i
                            break
                        }
                    }
                }
            }
            if (endBracket < 0) return null
            val body = objJson.substring(openBracket + 1, endBracket)
            val maxCoords = MAX_POINTS_PER_STROKE * 2
            val nums = ArrayList<Int>()
            for (match in Regex("-?\\d+(?:\\.\\d+)?").findAll(body)) {
                if (nums.size >= maxCoords) {
                    throw IllegalArgumentException("单条轨迹最多支持 $MAX_POINTS_PER_STROKE 个坐标点")
                }
                val value = match.value.toDoubleOrNull()
                if (value == null || !value.isFinite()) {
                    throw IllegalArgumentException("points 包含非有限坐标数值")
                }
                nums += value.roundToInt().coerceAtLeast(0)
            }
            return if (nums.isEmpty()) null else nums.toIntArray()
        }

        private fun parseFlatMap(json: String?): Map<String, String> {
            if (json.isNullOrBlank()) return emptyMap()
            val trimmed = json.trim()
            if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return emptyMap()
            val result = LinkedHashMap<String, String>()
            var i = 1
            val n = trimmed.length - 1
            while (i < n) {
                while (i < n && (trimmed[i].isWhitespace() || trimmed[i] == ',')) i++
                if (i >= n || trimmed[i] != '"') break
                val keyEnd = trimmed.indexOf('"', i + 1)
                if (keyEnd < 0 || keyEnd >= n) break
                val key = trimmed.substring(i + 1, keyEnd)
                i = keyEnd + 1
                while (i < n && trimmed[i].isWhitespace()) i++
                if (i >= n || trimmed[i] != ':') break
                i++
                while (i < n && trimmed[i].isWhitespace()) i++
                if (i >= n) break
                when (trimmed[i]) {
                    '"' -> {
                        val valEnd = trimmed.indexOf('"', i + 1)
                        if (valEnd < 0 || valEnd > n) break
                        result[key] = trimmed.substring(i + 1, valEnd)
                        i = valEnd + 1
                    }
                    '[', '{' -> {
                        val openCh = trimmed[i]
                        val closeCh = if (openCh == '[') ']' else '}'
                        var depth = 0
                        val start = i
                        while (i < n) {
                            if (trimmed[i] == openCh) depth++
                            else if (trimmed[i] == closeCh) {
                                depth--
                                if (depth == 0) {
                                    i++
                                    break
                                }
                            }
                            i++
                        }
                        result[key] = trimmed.substring(start, i)
                    }
                    else -> {
                        val start = i
                        while (i < n && trimmed[i] != ',' && trimmed[i] != '}') i++
                        result[key] = trimmed.substring(start, i).trim()
                    }
                }
            }
            return result
        }

        private fun interruptibleSleep(durationMs: Long, token: ScriptCancellationToken?): Boolean {
            if (durationMs <= 0L) return token?.isCancelled != true
            if (token == null) {
                return try {
                    Thread.sleep(durationMs)
                    true
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
            }
            if (token.isCancelled) return false
            val latch = CountDownLatch(1)
            val reg = token.register { latch.countDown() }
            return try {
                val cancelled = latch.await(durationMs, TimeUnit.MILLISECONDS)
                !cancelled && !token.isCancelled
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } finally {
                reg.close()
            }
        }
    }
}
