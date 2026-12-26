package com.xaxaxax.moonclicker.workbench

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import timber.log.Timber

/**
 * 把服務端的 view tree JSON 縮成縮排文字給 MCP 用：每個節點一行，原始 JSON 太佔 token。
 * 看不到的節點連同子樹省略；沒有文字、描述、id，也不能操作的節點只留子節點。
 *
 * ```
 * [application] com.example "Example"
 *   Button "OK" id=ok @540,1200 clickable
 * ```
 */
internal fun compactViewTree(
    json: String,
    maxDepth: Int = MAX_VIEW_TREE_DEPTH,
    maxNodes: Int = MAX_VIEW_TREE_NODES,
    maxOutputChars: Int = MAX_VIEW_TREE_OUTPUT_CHARS,
): String {
    if (json.isBlank()) return ""
    if (json.length > MAX_VIEW_TREE_JSON_CHARS) {
        Timber.w("compactViewTree rejected oversized input: %d chars", json.length)
        return ""
    }
    val windows = runCatching { Json.parseToJsonElement(json) as? JsonArray }
        .onFailure { Timber.w(it, "compactViewTree failed to parse view tree JSON") }
        .getOrNull()
        ?: return ""

    val safeMaxDepth = maxDepth.coerceAtLeast(1)
    val safeMaxNodes = maxNodes.coerceAtLeast(1)
    val safeMaxOutputChars = maxOutputChars.coerceAtLeast(64)

    return buildString {
        var visitedNodes = 0
        var truncated = false
        for (window in windows) {
            if (truncated) break
            val w = window as? JsonObject ?: continue
            append('[').append(w.string("type") ?: "window").append(']')
            w.string("package")?.let { append(' ').append(it) }
            w.string("title")?.let { append(' ').append(quote(it)) }
            append('\n')
            val root = w["root"] as? JsonObject ?: continue

            // 使用显式迭代栈替代深递归，彻底杜绝深嵌套 UI 树触发 StackOverflowError
            val stack = ArrayDeque<Pair<JsonObject, Int>>()
            stack.addLast(root to 1)
            while (stack.isNotEmpty()) {
                val (node, depth) = stack.removeLast()
                if (depth > safeMaxDepth) continue
                if (visitedNodes >= safeMaxNodes || length >= safeMaxOutputChars) {
                    truncated = true
                    break
                }
                visitedNodes++
                if (node.flag("visible") == false) continue
                val text = node.string("text")?.takeIf { it.isNotEmpty() }
                val desc = node.string("desc")?.takeIf { it.isNotEmpty() }
                val id = node.string("id")?.substringAfter(":id/")
                val flags = FLAGS.filter { node.flag(it) == true }
                val shown = text != null || desc != null || id != null || flags.any { it in ACTIONABLE }
                val childDepth = if (shown) depth + 1 else depth
                if (shown) {
                    repeat(depth) { append("  ") }
                    append(node.string("class")?.substringAfterLast('.') ?: "View")
                    text?.let { append(' ').append(quote(it)) }
                    desc?.let { append(" desc=").append(quote(it)) }
                    id?.let { append(" id=").append(it) }
                    append(" @").append(node.int("cx")).append(',').append(node.int("cy"))
                    flags.forEach { append(' ').append(it) }
                    if (node.flag("enabled") == false) append(" disabled")
                    append('\n')
                }
                val children = node["children"] as? JsonArray ?: continue
                for (i in children.lastIndex downTo 0) {
                    val child = children[i] as? JsonObject ?: continue
                    stack.addLast(child to childDepth)
                }
            }
        }
        if (truncated) {
            append("... (truncated)\n")
        }
    }
}

private const val MAX_VIEW_TREE_JSON_CHARS = 4 * 1024 * 1024
private const val MAX_VIEW_TREE_DEPTH = 96
private const val MAX_VIEW_TREE_NODES = 4_000
private const val MAX_VIEW_TREE_OUTPUT_CHARS = 256 * 1024

private val FLAGS = listOf("clickable", "long_clickable", "scrollable", "editable", "checkable", "checked", "selected", "focused")
private val ACTIONABLE = setOf("clickable", "long_clickable", "scrollable", "editable", "checkable")

private fun quote(s: String) = Json.encodeToString(s)

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull ?: 0

private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
