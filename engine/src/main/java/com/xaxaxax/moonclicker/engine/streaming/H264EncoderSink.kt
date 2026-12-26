package com.xaxaxax.moonclicker.engine.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.xaxaxax.moonclicker.DisplaySink
import com.xaxaxax.moonclicker.IMoonClickerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import timber.log.Timber
import java.nio.ByteBuffer

/**
 * 纯 JVM 可测的 H.264 编码器参数归一化与安全缓冲拷贝工具：
 * - 拒绝非正数尺寸，偶数向下对齐并钳制到 `[2, 4096]`；
 * - 钳制码率 `[100_000, 50_000_000]` 与帧率 `[1, 120]`；
 * - 通过 `ByteBuffer.duplicate()` 拷贝 CSD/NALU 字节，不破坏原始缓冲 position。
 */
data class H264EncoderConfig(
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val frameRate: Int,
) {
    companion object {
        const val MIN_DIMENSION = 2
        const val MAX_DIMENSION = 4096
        const val MIN_BITRATE = 100_000
        const val MAX_BITRATE = 50_000_000
        const val MIN_FRAME_RATE = 1
        const val MAX_FRAME_RATE = 120

        fun normalize(width: Int, height: Int, bitrate: Int, frameRate: Int): H264EncoderConfig? {
            if (width < MIN_DIMENSION || height < MIN_DIMENSION) return null
            val evenWidth = width.coerceAtMost(MAX_DIMENSION) and 1.inv()
            val evenHeight = height.coerceAtMost(MAX_DIMENSION) and 1.inv()
            if (evenWidth < MIN_DIMENSION || evenHeight < MIN_DIMENSION) return null
            return H264EncoderConfig(
                width = evenWidth,
                height = evenHeight,
                bitrate = bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE),
                frameRate = frameRate.coerceIn(MIN_FRAME_RATE, MAX_FRAME_RATE),
            )
        }

        /** 不修改原 [ByteBuffer] 的 position/limit，安全拷贝剩余字节。 */
        fun copyRemainingBytes(buffer: ByteBuffer): ByteArray {
            val dup = buffer.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            return bytes
        }
    }
}

/**
 * H264EncoderSink acts as a deep module that manages the lifecycle of a Java MediaCodec and
 * bridges it with the MoonClickerService's GlesDistributor via zero-copy Surface passing.
 * It provides a Kotlin Flow of H.264 NALUs (ByteArrays) suitable for streaming over network.
 */
class H264EncoderSink(
    private val service: IMoonClickerService,
    private val displayId: Int,
    private val width: Int,
    private val height: Int,
    private val bitrate: Int = 2_000_000,
    private val frameRate: Int = 30
) {
    val h264Flow: Flow<ByteArray> = callbackFlow {
        val config = H264EncoderConfig.normalize(width, height, bitrate, frameRate)
        if (config == null) {
            Timber.w("H264EncoderSink: invalid dimensions %dx%d for display %d", width, height, displayId)
            close(IllegalArgumentException("Invalid H264 dimensions: ${width}x$height"))
            return@callbackFlow
        }

        var codec: MediaCodec? = null
        var sink: DisplaySink? = null
        var inputSurface: Surface? = null
        var codecStarted = false

        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            // H.264 encoder 普遍不收奇數寬高（例如 Qualcomm OMX 回 ERROR_UNSUPPORTED），向下取偶數；
            // GlesDistributor 會把畫面縮放到 sink surface 的大小，差一像素不影響內容。
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, config.width, config.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // 1 second keyframe interval
                // distributor 只在有新影格時才送：畫面靜止時編碼器收不到影格，新連上的
                // client 只拿得到一張就停了。每 100 ms 重送上一張，讓解碼端持續有畫面與關鍵影格。
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_PREVIOUS_FRAME_AFTER_US)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // 畫面持續變動時顯示器最高 60 fps；位元率是照 frameRate 分配的，多送的影格只會讓
                    // 實際位元率超過設定值。
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, config.frameRate.toFloat())
                }

                // Ultra-low latency tuning (inspired by scrcpy)
                setInteger("max-bframes", 0) // Disable B-frames for real-time
                setInteger("priority", 0)    // Real-time priority
                setInteger("operating-rate", config.frameRate.toShort().toInt())
                // 不支援的 encoder（例如部分 Qualcomm OMX）遇到這個 key 會讓 configure() 直接 BAD_VALUE。
                if (Build.VERSION.SDK_INT >= 30 &&
                    codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                ) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val createdSurface = codec.createInputSurface()
            inputSurface = createdSurface
            codec.start()
            codecStarted = true

            // Register to MoonClickerService (Zero-copy GLES fan-out)
            val attached = DisplaySink(displayId, createdSurface).also { sink = it }.attach(service)
            if (!attached) {
                Timber.e("H264EncoderSink: failed to add surface to display $displayId")
                close(RuntimeException("Failed to add surface"))
                return@callbackFlow
            }

            // Release the surface locally since the native side has a global ref
            inputSurface = null
            runCatching { createdSurface.release() }
                .onFailure { Timber.w(it, "H264EncoderSink: failed to release local inputSurface") }

            val bufferInfo = MediaCodec.BufferInfo()
            val prepender = ParameterSetPrepender()
            // dequeueOutputBuffer is blocking, runs on IO dispatcher
            while (isActive) {
                val outputBufferId = codec.dequeueOutputBuffer(bufferInfo, 10000L)
                if (outputBufferId >= 0) {
                    try {
                        val outputBuffer = codec.getOutputBuffer(outputBufferId)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val bytes = ByteArray(bufferInfo.size)
                            outputBuffer.get(bytes)
                            // 參數集照常送出一次，之後每個關鍵影格再帶著。
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                prepender.onCodecConfig(bytes)
                                trySend(bytes)
                            } else {
                                val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                trySend(prepender.frame(bytes, isKeyFrame))
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputBufferId, false)
                    }
                } else if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFormat = codec.outputFormat
                    Timber.d("H264EncoderSink: output format changed to $newFormat")
                    // 有些 encoder 不把 SPS/PPS 當成獨立的輸出 buffer，只放在 format 裡。
                    val csd = listOfNotNull(newFormat.getByteBuffer("csd-0"), newFormat.getByteBuffer("csd-1"))
                        .map { buffer -> H264EncoderConfig.copyRemainingBytes(buffer) }
                        .filter { it.isNotEmpty() }
                    if (csd.isNotEmpty()) {
                        val csdBytes = csd.reduce { acc, bytes -> acc + bytes }
                        prepender.onCodecConfig(csdBytes)
                        trySend(csdBytes)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.e(e, "H264EncoderSink error")
            // 讓 collector 收到失敗而結束；否則下面的 awaitClose 會永遠等下去，串流端只看到連線卻沒有畫面。
            close(e)
        } finally {
            runCatching { sink?.close() }
                .onFailure { Timber.w(it, "H264EncoderSink: failed to close DisplaySink") }
            runCatching { inputSurface?.release() }
                .onFailure { Timber.w(it, "H264EncoderSink: failed to release inputSurface in finally") }
            if (codecStarted) {
                runCatching { codec?.stop() }
                    .onFailure { Timber.w(it, "H264EncoderSink: failed to stop codec") }
            }
            runCatching { codec?.release() }
                .onFailure { Timber.w(it, "H264EncoderSink: failed to release codec") }
        }
        awaitClose { }
    }.flowOn(Dispatchers.IO)

    private companion object {
        const val REPEAT_PREVIOUS_FRAME_AFTER_US = 100_000L
    }
}
