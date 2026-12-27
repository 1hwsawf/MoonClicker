package com.xaxaxax.moonclicker.script

import java.io.File

/**
 * 把一段「使用者可控」的相對路徑安全地解到 [root] 底下的 [File]，擋掉逃出 [root] 的
 * entry（`..`、絕對路徑等）——跟 [ScriptArchive] 匯入 zip 時擋 zip slip 是同一套防禦，
 * 抽出來給單檔案 API 共用，不要兩邊各寫一份。
 */
object SafePath {
    fun resolve(root: File, relativePath: String): File? {
        if (relativePath.any { it.code < 0x20 }) return null
        val target = File(root, relativePath)
        val rootCanonical = runCatching { root.canonicalPath }.getOrNull() ?: return null
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return null
        val rootPrefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else rootCanonical + File.separator
        if (targetCanonical != rootCanonical && !targetCanonical.startsWith(rootPrefix)) {
            return null
        }
        return target
    }

    /**
     * 严格校验 [target] 规范路径位于 [root] 目录**内部**（不包含 [root] 自身，且穿透符号链接后不可逃逸）。
     * 用于单文件写/删/重命名/目录遍历场景，避免 `.` 或越界符号链接误伤脚本根目录。
     */
    fun isStrictlyInside(root: File, target: File): Boolean {
        val rootCanonical = runCatching { root.canonicalPath }.getOrNull() ?: return false
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return false
        val rootPrefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else rootCanonical + File.separator
        return targetCanonical.startsWith(rootPrefix)
    }
}
