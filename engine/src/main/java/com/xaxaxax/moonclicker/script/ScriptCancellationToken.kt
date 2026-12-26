package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 脚本级统一取消令牌：
 * 在脚本停止（[ScriptEngine.stop]）时先于 Native `luaThread.join()` 触发，
 * 立即中断阻塞中的 HTTP 连接与 UCI 引擎计算，避免主停止流程被长超时网络或搜索卡死。
 */
class ScriptCancellationToken {
    private class ListenerNode(val callback: () -> Unit)

    private val cancelled = AtomicBoolean(false)
    private val listeners = ConcurrentHashMap.newKeySet<ListenerNode>()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun activeListenerCount(): Int = listeners.size

    /**
     * 注册一个可取消回调；若令牌已经取消，会立即在当前线程执行 [onCancel]。
     * 每次注册使用独立节点身份，避免相同方法引用重复注册时互相覆盖或提前注销。
     * 返回句柄在 `finally` 中调用 `close()` 解除注册，防止引用滞留。
     */
    fun register(onCancel: () -> Unit): AutoCloseable {
        if (cancelled.get()) {
            invokeSafely(onCancel)
            return AutoCloseable { }
        }
        val node = ListenerNode(onCancel)
        listeners.add(node)
        // 双重检查：避免与并发 cancel() 交错漏触发
        if (cancelled.get() && listeners.remove(node)) {
            invokeSafely(onCancel)
            return AutoCloseable { }
        }
        return AutoCloseable { listeners.remove(node) }
    }

    /** 触发取消（幂等），依次执行所有已注册的中断回调并隔离单点异常。 */
    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val snapshot = listeners.toList()
        listeners.clear()
        for (node in snapshot) {
            invokeSafely(node.callback)
        }
    }

    private fun invokeSafely(callback: () -> Unit) {
        runCatching { callback() }
            .onFailure { Timber.w(it, "ScriptCancellationToken callback failed") }
    }
}
