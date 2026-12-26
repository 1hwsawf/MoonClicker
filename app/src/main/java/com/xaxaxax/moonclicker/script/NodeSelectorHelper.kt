package com.xaxaxax.moonclicker.script

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import timber.log.Timber

/**
 * 与 Lua `node.*` 模块同构的 Kotlin 节点树解析与链式查询器：
 * 供悬浮窗节点拾取器、Workbench 调试工具与单元测试复用，保证查询语义与 Lua 引擎完全一致。
 */
data class UiNodeSnapshot(
    val text: String? = null,
    val desc: String? = null,
    val id: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val x: Int = 0,
    val y: Int = 0,
    val w: Int = 0,
    val h: Int = 0,
    val cx: Int = x + w / 2,
    val cy: Int = y + h / 2,
    val clickable: Boolean = false,
    val enabled: Boolean = true,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val visible: Boolean = true,
    val depth: Int = 0,
    val indexInParent: Int = 1,
    val children: List<UiNodeSnapshot> = emptyList(),
    var parent: UiNodeSnapshot? = null,
) {
    fun clickableParent(): UiNodeSnapshot? {
        var cur: UiNodeSnapshot? = this
        var steps = 0
        while (cur != null && steps < NodeSelectorHelper.MAX_PARSE_DEPTH + 2) {
            if (cur.clickable) return cur
            cur = cur.parent
            steps++
        }
        return null
    }
}

data class NodeQuery(
    val text: String? = null,
    val textContains: String? = null,
    val desc: String? = null,
    val descContains: String? = null,
    val id: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val clickable: Boolean? = null,
    val enabled: Boolean? = null,
    val visible: Boolean? = true,
    val boundsInside: IntArray? = null, // [x, y, w, h]
)

object NodeSelectorHelper {

    internal const val MAX_PARSE_DEPTH = 128
    internal const val MAX_TOTAL_NODES = 10_000

    private val jsonParser = Json { isLenient = true }

    private class ParseBudget(var remaining: Int = MAX_TOTAL_NODES)

    fun parseWindowsJson(json: String): List<UiNodeSnapshot> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        val arr = runCatching { jsonParser.parseToJsonElement(trimmed) as? JsonArray }.getOrElse { err ->
            Timber.w(err, "Failed to parse accessibility windows JSON (length=%d)", trimmed.length)
            return emptyList()
        } ?: return emptyList()
        val budget = ParseBudget()
        val roots = mutableListOf<UiNodeSnapshot>()
        for (element in arr) {
            if (budget.remaining <= 0) break
            val win = element as? JsonObject ?: continue
            val pkg = win.optStringOrNull("package")?.ifEmpty { null }
            val rootObj = win["root"] as? JsonObject ?: continue
            parseNode(rootObj, pkg, parent = null, depth = 0, indexInParent = 1, budget = budget)?.let {
                roots += it
            }
        }
        return roots
    }

    private fun JsonObject.optStringOrNull(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.optInt(key: String, defaultValue: Int): Int {
        val el = this[key] as? JsonPrimitive ?: return defaultValue
        return el.intOrNull ?: defaultValue
    }

    private fun JsonObject.optBoolean(key: String, defaultValue: Boolean): Boolean {
        val el = this[key] as? JsonPrimitive ?: return defaultValue
        return el.booleanOrNull ?: defaultValue
    }

    private fun parseNode(
        obj: JsonObject,
        pkg: String?,
        parent: UiNodeSnapshot?,
        depth: Int,
        indexInParent: Int,
        budget: ParseBudget,
    ): UiNodeSnapshot? {
        if (depth > MAX_PARSE_DEPTH || budget.remaining <= 0) return null
        budget.remaining--
        val x = obj.optInt("x", 0)
        val y = obj.optInt("y", 0)
        val w = obj.optInt("w", 0)
        val h = obj.optInt("h", 0)
        val childrenArr = obj["children"] as? JsonArray
        val childList = mutableListOf<UiNodeSnapshot>()
        val node = UiNodeSnapshot(
            text = obj.optStringOrNull("text"),
            desc = obj.optStringOrNull("desc"),
            id = obj.optStringOrNull("id"),
            className = obj.optStringOrNull("class"),
            packageName = pkg,
            x = x,
            y = y,
            w = w,
            h = h,
            cx = obj.optInt("cx", x + w / 2),
            cy = obj.optInt("cy", y + h / 2),
            clickable = obj.optBoolean("clickable", false),
            enabled = obj.optBoolean("enabled", true),
            checked = obj.optBoolean("checked", false),
            selected = obj.optBoolean("selected", false),
            scrollable = obj.optBoolean("scrollable", false),
            editable = obj.optBoolean("editable", false),
            visible = obj.optBoolean("visible", true),
            depth = depth,
            indexInParent = indexInParent,
            children = childList,
            parent = parent,
        )
        if (childrenArr != null && depth < MAX_PARSE_DEPTH) {
            for (i in childrenArr.indices) {
                if (budget.remaining <= 0) break
                val childObj = childrenArr[i] as? JsonObject ?: continue
                parseNode(
                    obj = childObj,
                    pkg = pkg,
                    parent = node,
                    depth = depth + 1,
                    indexInParent = i + 1,
                    budget = budget,
                )?.let { childList += it }
            }
        }
        return node
    }

    fun matches(node: UiNodeSnapshot, query: NodeQuery): Boolean {
        if (query.text != null && node.text != query.text) return false
        if (query.textContains != null && (node.text == null || !node.text.contains(query.textContains))) return false
        if (query.desc != null && node.desc != query.desc) return false
        if (query.descContains != null && (node.desc == null || !node.desc.contains(query.descContains))) return false
        if (query.id != null) {
            val v = node.id ?: return false
            if (v != query.id && !v.endsWith(":id/${query.id}")) return false
        }
        if (query.className != null) {
            val v = node.className ?: return false
            if (v != query.className && !v.endsWith(".${query.className}")) return false
        }
        if (query.packageName != null && node.packageName != query.packageName) return false
        if (query.clickable != null && node.clickable != query.clickable) return false
        if (query.enabled != null && node.enabled != query.enabled) return false
        if (query.visible != null && node.visible != query.visible) return false
        val bounds = query.boundsInside
        if (bounds != null && bounds.size == 4) {
            val bx = bounds[0].toLong()
            val by = bounds[1].toLong()
            val bw = bounds[2].toLong()
            val bh = bounds[3].toLong()
            if (node.x.toLong() < bx ||
                node.y.toLong() < by ||
                node.x.toLong() + node.w.toLong() > bx + bw ||
                node.y.toLong() + node.h.toLong() > by + bh
            ) {
                return false
            }
        }
        return true
    }

    fun findAll(roots: List<UiNodeSnapshot>, query: NodeQuery): List<UiNodeSnapshot> {
        val out = mutableListOf<UiNodeSnapshot>()
        val stack = ArrayDeque<UiNodeSnapshot>()
        for (i in roots.indices.reversed()) {
            stack.addLast(roots[i])
        }
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_TOTAL_NODES) {
            val n = stack.removeLast()
            visited++
            if (matches(n, query)) out += n
            for (i in n.children.indices.reversed()) {
                stack.addLast(n.children[i])
            }
        }
        return out
    }

    fun findOne(roots: List<UiNodeSnapshot>, query: NodeQuery): UiNodeSnapshot? {
        val stack = ArrayDeque<UiNodeSnapshot>()
        for (i in roots.indices.reversed()) {
            stack.addLast(roots[i])
        }
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_TOTAL_NODES) {
            val n = stack.removeLast()
            visited++
            if (matches(n, query)) return n
            for (i in n.children.indices.reversed()) {
                stack.addLast(n.children[i])
            }
        }
        return null
    }
}
