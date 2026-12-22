package com.xaxaxax.moonclicker.script

import org.json.JSONArray
import org.json.JSONObject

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
        while (cur != null) {
            if (cur.clickable) return cur
            cur = cur.parent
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

    fun parseWindowsJson(json: String): List<UiNodeSnapshot> {
        val trimmed = json.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        val arr = JSONArray(trimmed)
        val roots = mutableListOf<UiNodeSnapshot>()
        for (i in 0 until arr.length()) {
            val win = arr.optJSONObject(i) ?: continue
            val pkg = win.optString("package", "").ifEmpty { null }
            val rootObj = win.optJSONObject("root") ?: continue
            roots += parseNode(rootObj, pkg, parent = null, depth = 0, indexInParent = 1)
        }
        return roots
    }

    private fun parseNode(
        obj: JSONObject,
        pkg: String?,
        parent: UiNodeSnapshot?,
        depth: Int,
        indexInParent: Int,
    ): UiNodeSnapshot {
        val x = obj.optInt("x", 0)
        val y = obj.optInt("y", 0)
        val w = obj.optInt("w", 0)
        val h = obj.optInt("h", 0)
        val childrenArr = obj.optJSONArray("children")
        val childList = mutableListOf<UiNodeSnapshot>()
        val node = UiNodeSnapshot(
            text = if (obj.has("text") && !obj.isNull("text")) obj.optString("text") else null,
            desc = if (obj.has("desc") && !obj.isNull("desc")) obj.optString("desc") else null,
            id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id") else null,
            className = if (obj.has("class") && !obj.isNull("class")) obj.optString("class") else null,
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
        if (childrenArr != null) {
            for (i in 0 until childrenArr.length()) {
                val childObj = childrenArr.optJSONObject(i) ?: continue
                childList += parseNode(childObj, pkg, parent = node, depth = depth + 1, indexInParent = i + 1)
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
            val bx = bounds[0]
            val by = bounds[1]
            val bw = bounds[2]
            val bh = bounds[3]
            if (node.x < bx || node.y < by || node.x + node.w > bx + bw || node.y + node.h > by + bh) {
                return false
            }
        }
        return true
    }

    fun findAll(roots: List<UiNodeSnapshot>, query: NodeQuery): List<UiNodeSnapshot> {
        val out = mutableListOf<UiNodeSnapshot>()
        fun walk(n: UiNodeSnapshot) {
            if (matches(n, query)) out += n
            n.children.forEach(::walk)
        }
        roots.forEach(::walk)
        return out
    }

    fun findOne(roots: List<UiNodeSnapshot>, query: NodeQuery): UiNodeSnapshot? {
        fun walk(n: UiNodeSnapshot): UiNodeSnapshot? {
            if (matches(n, query)) return n
            for (c in n.children) {
                val hit = walk(c)
                if (hit != null) return hit
            }
            return null
        }
        for (r in roots) {
            val hit = walk(r)
            if (hit != null) return hit
        }
        return null
    }
}
