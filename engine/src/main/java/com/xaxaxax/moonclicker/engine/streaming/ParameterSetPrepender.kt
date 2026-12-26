package com.xaxaxax.moonclicker.engine.streaming

import timber.log.Timber

/**
 * 在每個關鍵影格前補上 SPS/PPS。encoder 只在開頭輸出一次參數集，解碼端中途重設（例如 JMuxer
 * 遇到解碼錯誤）後就再也等不到，畫面會黑到重新連線為止。
 */
class ParameterSetPrepender {
    @Volatile
    private var parameterSets: ByteArray? = null

    /** encoder 的 codec config：`BUFFER_FLAG_CODEC_CONFIG` 的輸出，或 output format 的 csd-0 加 csd-1。 */
    fun onCodecConfig(bytes: ByteArray) {
        if (bytes.isEmpty()) {
            Timber.w("ParameterSetPrepender: ignoring empty codec config")
            return
        }
        if (bytes.size > MAX_CONFIG_BYTES) {
            Timber.w("ParameterSetPrepender: ignoring oversized codec config (%d bytes > %d)", bytes.size, MAX_CONFIG_BYTES)
            return
        }
        parameterSets = bytes.copyOf()
    }

    fun hasParameterSets(): Boolean = parameterSets != null

    /** 對稱清空已快取的 SPS/PPS（編碼器重建或切換解析度時呼叫）。 */
    fun reset() {
        parameterSets = null
    }

    fun frame(bytes: ByteArray, isKeyFrame: Boolean): ByteArray {
        val sets = parameterSets
        if (!isKeyFrame || sets == null) return bytes
        if (startsWithPrefix(bytes, sets)) return bytes
        return sets + bytes
    }

    private fun startsWithPrefix(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    companion object {
        const val MAX_CONFIG_BYTES = 64 * 1024
    }
}
