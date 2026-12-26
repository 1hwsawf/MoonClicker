package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.TemplateRoi
import java.io.File
import java.io.IOException
import timber.log.Timber

/**
 * `POST /scripts/{id}/vision-test` 用的 scratch 腳本：把一次性的 `vision.find` 迴圈材質化成
 * `main.lua`，讓既有的 `ScriptSession`/`ScriptEngine` 執行路徑直接吃，不用另開一條執行路徑
 * （見 WorkbenchServer.kt `/scripts/{id}/run` 旁的說明）。
 *
 * 資料夾名以 "." 開頭，讓 [ScriptStore.scan] 略過，不會出現在使用者的腳本列表裡。
 */
object VisionTestScript {
    const val FOLDER_NAME = ".__vision_test__"
    const val MIN_INTERVAL_MS = 50L
    const val MAX_INTERVAL_MS = 60_000L
    const val DEFAULT_THRESHOLD = 0.85
    private const val UNIQUE_ID = "vision-test"

    /**
     * 在 [scriptsRoot] 底下建立（或覆寫）scratch 腳本資料夾，寫入用 [imagePath]/[roi]/
     * [threshold]/[intervalMs] 產生的 `main.lua`，回傳可以直接拿去 `startOnDisplay` 的
     * [Script]。
     */
    fun materialize(
        scriptsRoot: File,
        imagePath: String,
        roi: TemplateRoi,
        threshold: Double,
        intervalMs: Long,
    ): Script {
        val dir = File(scriptsRoot, FOLDER_NAME).apply { mkdirs() }
        writeTextAtomically(File(dir, Script.MAIN_FILE), luaSource(imagePath, roi, threshold, intervalMs))
        return Script(
            id = dir.name,
            dir = dir,
            name = "Vision Test",
            description = "",
            display = null,
            uniqueId = UNIQUE_ID,
        )
    }

    /** 對稱清理臨時 vision-test 目錄，返回是否實際移除或原本就不存在。 */
    fun cleanup(scriptsRoot: File): Boolean {
        val dir = File(scriptsRoot, FOLDER_NAME)
        if (!dir.exists()) return true
        val deleted = dir.deleteRecursively()
        if (!deleted) {
            Timber.w("VisionTestScript: failed to cleanup scratch dir %s", dir.path)
        }
        return deleted
    }

    fun sanitizeThreshold(threshold: Double): Double =
        if (threshold.isFinite()) threshold.coerceIn(0.0, 1.0) else DEFAULT_THRESHOLD

    fun sanitizeIntervalMs(intervalMs: Long): Long =
        intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    /** 轉義雙引號、反斜線與全部 ASCII 控制字元（含換行符），阻斷跨行 Lua 程式碼注入。 */
    fun escapeLuaLiteral(raw: String): String = buildString(raw.length) {
        for (c in raw) {
            when {
                c == '\\' || c == '"' -> append('\\').append(c)
                c.code < 0x20 -> append('\\').append(c.code.toString().padStart(3, '0'))
                else -> append(c)
            }
        }
    }

    private fun luaSource(imagePath: String, roi: TemplateRoi, threshold: Double, intervalMs: Long): String {
        val safeThreshold = sanitizeThreshold(threshold)
        val safeInterval = sanitizeIntervalMs(intervalMs)
        val safePath = escapeLuaLiteral(imagePath)
        return """
            data.set("visionTest", { started = true })
            while true do
              local hit = vision.find({
                image = "$safePath",
                roi = { x = ${roi.x}, y = ${roi.y}, w = ${roi.w}, h = ${roi.h} },
                threshold = $safeThreshold,
              })
              if hit then
                data.set("visionTest", { hit = true, confidence = hit.confidence, cx = hit.cx, cy = hit.cy, x = hit.x, y = hit.y, w = hit.w, h = hit.h })
              else
                data.set("visionTest", { hit = false })
              end
              sleep($safeInterval)
            end
        """.trimIndent()
    }

    private fun writeTextAtomically(target: File, content: String) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.path}")
        parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                if (target.exists() && !target.delete()) {
                    Timber.w("VisionTestScript: failed to delete old %s before replace", target.name)
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    if (!tmp.delete()) {
                        Timber.w("VisionTestScript: failed to remove tmp after fallback copy: %s", tmp.name)
                    }
                }
            }
        } catch (e: IOException) {
            if (tmp.exists() && !tmp.delete()) {
                Timber.w("VisionTestScript: failed to clean leftover tmp file: %s", tmp.name)
            }
            throw e
        }
    }
}
