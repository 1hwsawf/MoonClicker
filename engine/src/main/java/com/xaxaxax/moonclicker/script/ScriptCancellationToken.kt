package com.xaxaxax.moonclicker.script

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 脚本级统一取消令牌：
 * 在脚本停止（[ScriptEngine.stop]）时先于 Native `luaThread.join()` 触发，
 * 立即中断阻塞中的 HTTP 连接与 UCI 引擎计算，避免主停止流程被长超时网络或搜索卡死。
 */
internal class ScriptCancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val listeners = ConcurrentHashMap.newKeySet<() -> Unit>()

    val isCancelled: Boolean
        get() = cancelled.get()

    /**
     * 注册一个可取消回调；若令牌已经取消，会立即在当前线程执行 [onCancel]。
     * 返回句柄在 `finally` 中调用 `close()` 解除注册，防止引用滞留。
     */
    fun register(onCancel: () -> Unit): AutoCloseable {
        if (cancelled.get()) {
            runCatching { onCancel() }
            return AutoCloseable { }
        }
        listeners.add(onCancel)
        // 双重检查：避免与并发 cancel() 交错漏触发
        if (cancelled.get() && listeners.remove(onCancel)) {
            runCatching { onCancel() }
            return AutoCloseable { }
        }
        return AutoCloseable { listeners.remove(onCancel) }
    }

    /** 触发取消（幂等），依次执行所有已注册的中断回调并隔离单点异常。 */
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val snapshot = listeners.toList()
        listeners.clear()
        for (callback in snapshot) {
            runCatching { callback() }
        }
    }
}
