package com.xaxaxax.moonclicker.backend

import android.graphics.Bitmap
import timber.log.Timber
import java.util.ArrayDeque

/**
 * 截屏帧缓冲复用池的运行统计快照。
 */
data class FramePoolStats(
    val hits: Long,
    val misses: Long,
    val releases: Long,
    val evictions: Long,
    val pooledCount: Int,
    val pooledBytes: Long,
)

/**
 * 通用有界帧缓冲对象池（纯 JVM 可测），按最大槽位数与最大字节预算执行 LRU 淘汰。
 */
class BoundedFramePool<T : Any>(
    maxEntries: Int = 4,
    maxBytes: Long = 32L * 1024L * 1024L,
    private val byteSizeOf: (T) -> Long,
    private val canReuseFor: (item: T, width: Int, height: Int) -> Boolean,
    private val isReusable: (T) -> Boolean,
    private val disposeItem: (T) -> Unit,
) {
    private data class PooledEntry<T>(val item: T, val bytes: Long)

    private val safeMaxEntries: Int = maxEntries.coerceAtLeast(0)
    private val safeMaxBytes: Long = maxBytes.coerceAtLeast(0L)
    private val lock = Any()
    private val pool = ArrayDeque<PooledEntry<T>>()
    private var pooledBytes: Long = 0L
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var releases: Long = 0L
    private var evictions: Long = 0L

    /** 查找并取出一个满足 [width]x[height] 复用条件的缓冲对象；未命中返回 null。 */
    fun borrow(width: Int, height: Int): T? {
        if (width <= 0 || height <= 0) return null
        synchronized(lock) {
            val iter = pool.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val reusable = runCatching { isReusable(entry.item) }
                    .onFailure { Timber.w(it, "BoundedFramePool isReusable check failed; evicting entry") }
                    .getOrDefault(false)
                if (!reusable) {
                    iter.remove()
                    pooledBytes = (pooledBytes - entry.bytes).coerceAtLeast(0L)
                    continue
                }
                val matches = runCatching { canReuseFor(entry.item, width, height) }
                    .onFailure { Timber.w(it, "BoundedFramePool canReuseFor check failed") }
                    .getOrDefault(false)
                if (matches) {
                    iter.remove()
                    pooledBytes = (pooledBytes - entry.bytes).coerceAtLeast(0L)
                    hits++
                    return entry.item
                }
            }
            misses++
            return null
        }
    }

    /** 归还缓冲对象；若不可复用或超预算则立即释放，避免内存泄漏与 OOM。 */
    fun release(item: T?) {
        if (item == null) return
        val bytes = runCatching { byteSizeOf(item) }
            .onFailure { Timber.w(it, "BoundedFramePool byteSizeOf failed") }
            .getOrDefault(0L)
        var toDispose: MutableList<T>? = null
        synchronized(lock) {
            releases++
            val reusable = runCatching { isReusable(item) }
                .onFailure { Timber.w(it, "BoundedFramePool isReusable failed on release") }
                .getOrDefault(false)
            if (!reusable || bytes <= 0L || bytes > safeMaxBytes || safeMaxEntries <= 0) {
                toDispose = mutableListOf(item)
            } else {
                // 防止同一对象重复入池导致双释放
                if (pool.any { it.item === item }) return
                pool.addLast(PooledEntry(item, bytes))
                pooledBytes += bytes
                while (pool.size > safeMaxEntries || pooledBytes > safeMaxBytes) {
                    val oldest = pool.pollFirst() ?: break
                    pooledBytes = (pooledBytes - oldest.bytes).coerceAtLeast(0L)
                    evictions++
                    if (toDispose == null) toDispose = mutableListOf()
                    toDispose.add(oldest.item)
                }
            }
        }
        toDispose?.forEach { safeDispose(it) }
    }

    /** 立即清空并释放池内全部对象。 */
    fun clear() {
        val drained: List<T>
        synchronized(lock) {
            drained = pool.map { it.item }
            pool.clear()
            pooledBytes = 0L
        }
        drained.forEach { safeDispose(it) }
    }

    private fun safeDispose(item: T) {
        runCatching { disposeItem(item) }
            .onFailure { Timber.w(it, "BoundedFramePool disposeItem failed") }
    }

    fun stats(): FramePoolStats = synchronized(lock) {
        FramePoolStats(
            hits = hits,
            misses = misses,
            releases = releases,
            evictions = evictions,
            pooledCount = pool.size,
            pooledBytes = pooledBytes,
        )
    }
}

/**
 * Android 截屏专用 `ARGB_8888` 可变 [Bitmap] 复用池：
 * 供 `LocalDisplayFramePump`、`RootMoonClickerService`（`inBitmap` 解码）与 `DisplayScreenshot` 复用帧缓冲，
 * 显著降低高频截屏场景下的堆分配与 GC 抖动。
 */
class BitmapFramePool(
    maxEntries: Int = 4,
    maxBytes: Long = 32L * 1024L * 1024L,
) {
    private val delegate = BoundedFramePool<Bitmap>(
        maxEntries = maxEntries,
        maxBytes = maxBytes,
        byteSizeOf = { bmp ->
            runCatching { bmp.allocationByteCount.toLong() }.getOrDefault(0L)
        },
        canReuseFor = { bmp, w, h ->
            !bmp.isRecycled &&
                bmp.isMutable &&
                bmp.config == Bitmap.Config.ARGB_8888 &&
                bmp.width == w &&
                bmp.height == h
        },
        isReusable = { bmp ->
            !bmp.isRecycled && bmp.isMutable && bmp.config == Bitmap.Config.ARGB_8888
        },
        disposeItem = { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        },
    )

    /** 借出精确尺寸的可变 ARGB_8888 Bitmap，未命中时新建。 */
    fun acquire(width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0) { "Bitmap dimensions must be positive: ${width}x${height}" }
        val reused = delegate.borrow(width, height)
        if (reused != null) return reused
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    /** 借出可供 `BitmapFactory.Options.inBitmap` 复用的同尺寸 Bitmap（无匹配返回 null）。 */
    fun acquireForDecode(width: Int, height: Int): Bitmap? = delegate.borrow(width, height)

    /** 归还使用完毕的 Bitmap；不可复用或超预算时自动 recycle。 */
    fun release(bitmap: Bitmap?) = delegate.release(bitmap)

    fun clear() = delegate.clear()

    fun stats(): FramePoolStats = delegate.stats()
}
