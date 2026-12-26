package com.xaxaxax.moonclicker.engine.state

import com.xaxaxax.moonclicker.uci.UciJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * 一個 [com.xaxaxax.moonclicker.engine.ScriptEngine] 實例的狀態，由 C++ 端推來的 [EngineEventType]
 * 事件（見 ScriptRuntime::pushEvent）經 [com.xaxaxax.moonclicker.script.ScriptHost] 餵進來。
 * UI 觀察這裡，不輪詢引擎是否在跑。
 */
class EngineStateRepository(scriptId: String) {
    private val _state = MutableStateFlow(
        EngineState(runState = EngineRunState.Starting, runningScriptId = scriptId)
    )
    val state: StateFlow<EngineState> = _state.asStateFlow()

    fun onEvent(type: Int, payload: String) {
        when (type) {
            EngineEventType.RUNNING -> _state.update { current ->
                // 終態（Finished / Stopped / Error）不可被遲到的 RUNNING 事件回退。
                if (current.runState.isTerminal()) current
                else current.copy(runState = EngineRunState.Running)
            }
            EngineEventType.FINISHED -> _state.update { it.copy(runState = EngineRunState.Finished) }
            EngineEventType.ERROR -> _state.update {
                val safeError = if (payload.length <= MAX_ERROR_CHARS) payload else payload.take(MAX_ERROR_CHARS)
                it.copy(runState = EngineRunState.Error(safeError))
            }
            EngineEventType.STOPPED -> _state.update { it.copy(runState = EngineRunState.Stopped) }
            EngineEventType.VISION_RESULT -> _state.update {
                it.copy(lastVisionResult = parseVisionResults(payload))
            }

            else -> Timber.w("EngineStateRepository: unknown event type $type")
        }
    }

    private fun EngineRunState.isTerminal(): Boolean =
        this is EngineRunState.Finished || this is EngineRunState.Stopped || this is EngineRunState.Error

    private fun parseVisionResults(payload: String): List<VisionResult> {
        if (payload.isBlank()) return emptyList()
        if (payload.length > MAX_VISION_PAYLOAD_CHARS) {
            Timber.w("EngineStateRepository: skipping oversized vision payload (%d chars)", payload.length)
            return emptyList()
        }
        return try {
            val array = UciJson.parseArray(payload)
            if (array.isEmpty()) return emptyList()
            val count = minOf(array.size, MAX_VISION_RESULTS)
            buildList(count) {
                for (i in 0 until count) {
                    @Suppress("UNCHECKED_CAST")
                    val o = array[i] as? Map<String, Any?> ?: continue
                    val parsed = parseSingleVisionResult(o)
                    if (parsed != null) {
                        add(parsed)
                    } else {
                        Timber.w("EngineStateRepository: skipping malformed vision result at index %d", i)
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "EngineStateRepository: failed to parse vision result payload")
            emptyList()
        }
    }

    private fun parseSingleVisionResult(o: Map<String, Any?>): VisionResult? {
        val name = o["name"] as? String ?: return null
        val found = o["found"] as? Boolean ?: return null
        val x = finiteDouble(o["x"]) ?: return null
        val y = finiteDouble(o["y"]) ?: return null
        val width = finiteDouble(o["width"]) ?: return null
        val height = finiteDouble(o["height"]) ?: return null
        val centerX = finiteDouble(o["cx"]) ?: return null
        val centerY = finiteDouble(o["cy"]) ?: return null
        val confidence = finiteDouble(o["confidence"]) ?: return null
        return VisionResult(
            name = name,
            found = found,
            x = x,
            y = y,
            width = width,
            height = height,
            centerX = centerX,
            centerY = centerY,
            confidence = confidence,
        )
    }

    private fun finiteDouble(value: Any?): Double? {
        val d = when (value) {
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        } ?: return null
        return d.takeIf { it.isFinite() }
    }

    companion object {
        const val MAX_ERROR_CHARS = 16_384
        const val MAX_VISION_PAYLOAD_CHARS = 512 * 1024
        const val MAX_VISION_RESULTS = 512
    }
}

/** Must match the `type` constants ScriptRuntime::pushEvent sends over JNI. */
object EngineEventType {
    const val RUNNING = 0
    const val FINISHED = 1
    const val ERROR = 2
    const val STOPPED = 3
    const val VISION_RESULT = 4
}
