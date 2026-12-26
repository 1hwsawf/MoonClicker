package com.xaxaxax.moonclicker.service

import android.app.AppOpsManager
import android.app.AppOpsManagerHidden
import android.app.AppOpsManagerHidden.opToDefaultMode
import android.app.AppOpsManagerHidden.strOpToOp
import android.content.pm.PackageManager
import com.xaxaxax.moonclicker.uci.UciJson
import com.xaxaxax.moonclicker.uci.UciJson.optInt
import com.xaxaxax.moonclicker.uci.UciJson.optString
import timber.log.Timber
import java.io.File

/**
 * 靜音狀態持久化倉庫（純 Kotlin JSON 編解碼，JVM 可測）。
 *
 * 保持與既有 `[{"package":"...","op":"...","mode":0}]` 紀錄格式 100% 相容，並提供：
 * - 有界讀取（[MAX_RECORD_FILE_BYTES] 防損壞大檔 OOM）與單條畸形紀錄容錯；
 * - 原子 `.tmp -> recordFile` 落盤與失敗 `.tmp` 清理；
 * - 對稱 [cleanupOrphanTemps] 清理遺留暫存檔。
 */
class AppMutingRecordStore(
    private val recordFile: File,
    private val maxRecordFileBytes: Long = MAX_RECORD_FILE_BYTES,
) {
    private val tempFile: File
        get() = File(recordFile.path + ".tmp")

    fun read(): MutableMap<String, Map<String, Int>> {
        val result = mutableMapOf<String, MutableMap<String, Int>>()
        if (!recordFile.exists()) return mutableMapOf()
        val limit = maxRecordFileBytes.coerceAtLeast(1L)
        if (recordFile.length() > limit) {
            Timber.w("AppMutingRecordStore: skipping oversized record at %s (%d bytes > %d)", recordFile, recordFile.length(), limit)
            return mutableMapOf()
        }
        return try {
            val raw = recordFile.readText(Charsets.UTF_8)
            val entries = UciJson.parseArray(raw)
            for (item in entries) {
                @Suppress("UNCHECKED_CAST")
                val obj = item as? Map<String, Any?> ?: continue
                val pkg = obj.optString("package").trim()
                val op = obj.optString("op").trim()
                val rawMode = obj["mode"]
                val mode = when (rawMode) {
                    is Number -> rawMode.toInt()
                    is String -> rawMode.toIntOrNull()
                    else -> null
                }
                if (pkg.isEmpty() || op.isEmpty() || mode == null) {
                    Timber.w("AppMutingRecordStore: skipping malformed entry in %s", recordFile)
                    continue
                }
                result.getOrPut(pkg) { linkedMapOf() }[op] = mode
            }
            result.mapValuesTo(mutableMapOf()) { it.value.toMap() }
        } catch (t: Throwable) {
            Timber.w(t, "Unreadable muted-app record at %s; discarding it", recordFile)
            mutableMapOf()
        }
    }

    fun write(originals: Map<String, Map<String, Int>>) {
        val temp = tempFile
        if (originals.isEmpty()) {
            if (recordFile.exists() && !recordFile.delete()) {
                Timber.w("AppMutingRecordStore: failed to delete empty record %s", recordFile)
            }
            cleanupOrphanTemps()
            return
        }
        val entries = buildList {
            originals.forEach { (packageName, modes) ->
                modes.forEach { (op, mode) ->
                    add(UciJson.obj("package" to packageName, "op" to op, "mode" to mode))
                }
            }
        }
        recordFile.parentFile?.mkdirs()
        try {
            temp.writeText(UciJson.encode(entries), Charsets.UTF_8)
            if (!temp.renameTo(recordFile)) {
                throw IllegalStateException("Cannot write $recordFile")
            }
        } catch (t: Throwable) {
            runCatching { if (temp.exists()) temp.delete() }
                .onFailure { Timber.w(it, "AppMutingRecordStore: failed to remove temp %s", temp) }
            throw t
        }
    }

    fun cleanupOrphanTemps(): Int {
        val temp = tempFile
        if (temp.exists() && temp.isFile) {
            return if (runCatching { temp.delete() }.getOrDefault(false)) 1 else 0
        }
        return 0
    }

    companion object {
        const val MAX_RECORD_FILE_BYTES: Long = 1024L * 1024L
    }
}

/**
 * 以 appops 靜音單一 app：`PLAY_AUDIO` 不讓它出聲，`TAKE_AUDIO_FOCUS` 不讓它打斷別的 app 的媒體。
 *
 * 靜音狀態屬於這個行程而不是腳本：腳本結束仍維持，直到 [setMuted] 解除或 [restoreAll]（行程停止）。
 * appops 是系統設定、活得比行程久，所以每次改動前都先把原本的 mode 寫進 [recordFile]；行程沒走到
 * [restoreAll] 就結束時，下一個行程建構這個物件時照紀錄還原。
 *
 * 原本的 mode 取 package 層（`getOpsForPackage`）而不是 `checkOp*`：後者回的是 uid 層蓋過後的
 * 有效值，而 `setMode` 寫的是 package 層，拿有效值還原會寫錯層。
 */
internal class AppMuting(
    private val packageManager: PackageManager,
    private val appOps: AppOpsManagerHidden,
    recordFile: File,
) {
    private val recordStore = AppMutingRecordStore(recordFile)

    /** package → 靜音前各 op 的 package 層 mode。與 [recordStore] 內容一致。 */
    private val originals = mutableMapOf<String, Map<String, Int>>()

    init {
        recordStore.cleanupOrphanTemps()
        restoreRecorded()
    }

    @Synchronized
    fun mutedPackages(): Set<String> = originals.keys.toSet()

    /**
     * package 未安裝時回 false；appops 呼叫或紀錄檔寫入失敗時拋例外（見 [toBinderException]）。
     * 已靜音再靜音、未靜音就解除都是 no-op：重記原本的 mode 會讀到我們自己寫的值，之後就還原不回去。
     */
    @Synchronized
    fun setMuted(packageName: String, muted: Boolean): Boolean {
        val uid = try {
            packageManager.getPackageUid(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            Timber.w("setMuted: package '$packageName' is not installed")
            return false
        }
        try {
            if (muted) mute(packageName, uid) else unmute(packageName, uid)
        } catch (t: Throwable) {
            Timber.w(t, "Unable to set muted=$muted for package '$packageName'")
            throw t.toBinderException("setAppMuted")
        }
        return true
    }

    /** 還原所有靜音中的 package。還原失敗的保留在紀錄裡，留給下一個行程再試。 */
    @Synchronized
    fun restoreAll() {
        originals.keys.toList().forEach { packageName ->
            try {
                applyModes(packageManager.getPackageUid(packageName, 0), packageName, originals.getValue(packageName))
                originals.remove(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
                originals.remove(packageName)
            } catch (t: Throwable) {
                Timber.w(t, "Unable to restore audio app ops for package '$packageName'")
            }
        }
        runCatching { recordStore.write(originals) }
            .onFailure { Timber.w(it, "Unable to update the muted-app record") }
    }

    private fun mute(packageName: String, uid: Int) {
        if (packageName in originals) return
        originals[packageName] = readModes(uid, packageName)
        // 先寫紀錄再改 mode：崩潰在兩者之間時，寧可下次多還原一次，也不留下沒有紀錄的靜音。
        try {
            recordStore.write(originals)
        } catch (t: Throwable) {
            originals.remove(packageName)
            throw t
        }
        try {
            applyModes(uid, packageName, MUTED_MODES)
        } catch (t: Throwable) {
            runCatching { applyModes(uid, packageName, originals.getValue(packageName)) }
                .onFailure { Timber.w(it, "Unable to roll back audio app ops for package '$packageName'") }
                .onSuccess {
                    originals.remove(packageName)
                    runCatching { recordStore.write(originals) }
                        .onFailure { Timber.w(it, "Unable to update record after mute rollback for '$packageName'") }
                }
            throw t
        }
    }

    private fun unmute(packageName: String, uid: Int) {
        val modes = originals[packageName] ?: return
        applyModes(uid, packageName, modes)
        originals.remove(packageName)
        recordStore.write(originals)
    }

    private fun readModes(uid: Int, packageName: String): Map<String, Int> {
        val codes = MUTED_MODES.keys.associateBy { strOpToOp(it) }
        val entries = appOps.getOpsForPackage(uid, packageName, codes.keys.toIntArray())
            .orEmpty()
            .flatMap { it.ops }
            .associate { it.op to it.mode }
        // package 從沒設過、也沒用過這個 op 時沒有 entry，代表它處於預設值。
        return codes.entries.associate { (code, op) -> op to (entries[code] ?: opToDefaultMode(code)) }
    }

    private fun applyModes(uid: Int, packageName: String, modes: Map<String, Int>) {
        modes.forEach { (op, mode) -> appOps.setMode(strOpToOp(op), uid, packageName, mode) }
    }

    private fun restoreRecorded() {
        val loaded = recordStore.read()
        if (loaded.isEmpty()) {
            // 若檔案存在但損壞或無有效條目，對稱清理殘留檔案
            runCatching { recordStore.write(originals) }
                .onFailure { Timber.w(it, "Unable to clean up unreadable muted-app record") }
            return
        }
        originals.putAll(loaded)
        Timber.d("Restoring audio app ops left by a previous process: ${originals.keys}")
        restoreAll()
    }

    companion object {
        /** 系統的 `OPSTR_*` 是 @hide，但字串本身就是 appops 對外的穩定名稱（`appops set` 用的也是它）。 */
        private const val OPSTR_PLAY_AUDIO = "android:play_audio"
        private const val OPSTR_TAKE_AUDIO_FOCUS = "android:take_audio_focus"

        /** `PLAY_AUDIO` 用 deny（ERRORED）與 `appops set ... deny` 一致；音訊焦點用 ignore，請求直接回 FAILED。 */
        private val MUTED_MODES = mapOf(
            OPSTR_PLAY_AUDIO to AppOpsManager.MODE_ERRORED,
            OPSTR_TAKE_AUDIO_FOCUS to AppOpsManager.MODE_IGNORED,
        )
    }
}
