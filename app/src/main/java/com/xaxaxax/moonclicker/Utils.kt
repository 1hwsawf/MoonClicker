package com.xaxaxax.moonclicker

import android.content.Context
import android.widget.Toast

/**
 * 更新清單中指定索引處的值；索引越界時安全回傳原清單副本而非拋出越界例外。
 */
fun <T> List<T>.update(index: Int, item: T): List<T> {
    if (index !in indices) return this.toList()
    return slice(0 until index) + item + slice(index + 1 until size)
}

/**
 * 更新清單中指定索引處的值；索引越界時安全回傳原清單副本。
 */
fun <T> List<T>.update(index: Int, transform: (T) -> T): List<T> {
    val item = this.getOrNull(index) ?: return this.toList()
    return slice(0 until index) + transform(item) + slice(index + 1 until size)
}

fun toastNotImplement(context: Context) {
    Toast.makeText(context, "Not implement yet...", Toast.LENGTH_SHORT).show()
}