package com.xaxaxax.moonclicker.ui.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.InputStream
import java.io.OutputStream

/**
 * ViewModel 协程与流式暂存安全工具（AUD-B46）：
 * - 统一禁止吞没 [CancellationException]，避免作用域取消被误判为业务失败；
 * - 保障下拉刷新延迟期间被取消时仍必然复位刷新态，杜绝刷新指示器永久卡死；
 * - 为外部 Uri 拷贝到 cacheDir 提供硬字节上限，防止误选超大文件撑爆应用缓存。
 */
internal inline fun <T> runCatchingNonCancellation(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

internal suspend fun resetRefreshingAfterDelay(delayMs: Long, reset: () -> Unit) {
    try {
        if (delayMs > 0L) {
            delay(delayMs)
        }
    } finally {
        reset()
    }
}

internal fun copyStreamWithLimit(
    src: InputStream,
    dst: OutputStream,
    maxBytes: Long,
): Long {
    require(maxBytes > 0L) { "maxBytes must be positive: $maxBytes" }
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val n = src.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) {
            throw IllegalArgumentException("所选文件体积超过安全上限（${maxBytes / (1024 * 1024)} MB）")
        }
        dst.write(buffer, 0, n)
    }
    return total
}
