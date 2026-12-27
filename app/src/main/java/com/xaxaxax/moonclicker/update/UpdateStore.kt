package com.xaxaxax.moonclicker.update

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber

/** 檢查與下載的紀錄。不是使用者偏好，不放 `AppSettings`。 */
interface UpdateStore {
    var lastCheckedAtMs: Long
    var skippedVersion: String?
    /** 最近一次成功檢查找到的新版；沒有新版時為 `null`。 */
    var lastAvailable: AvailableUpdate?
    var download: DownloadRecord?
}

/** 一次 `DownloadManager` 下載。[verified] 表示雜湊已比對通過。 */
@Serializable
data class DownloadRecord(
    val id: Long,
    val version: Version,
    val fileName: String,
    val sha256: String?,
    val pageUrl: String,
    val verified: Boolean = false,
)

internal object UpdateStoreCodec {
    const val MAX_STORED_JSON_CHARS = 1024 * 1024
    val json = Json { ignoreUnknownKeys = true }

    inline fun <reified T> decodeOrNull(raw: String?, key: String): T? {
        if (raw.isNullOrBlank()) return null
        if (raw.length > MAX_STORED_JSON_CHARS) {
            Timber.w("UpdateStore ignored oversized payload for key=%s (%d chars)", key, raw.length)
            return null
        }
        return runCatching { json.decodeFromString<T>(raw) }
            .onFailure { Timber.w(it, "UpdateStore failed to decode key=%s", key) }
            .getOrNull()
    }

    inline fun <reified T> encodeOrNull(value: T?, key: String): String? {
        if (value == null) return null
        val encoded = runCatching { json.encodeToString(value) }
            .onFailure { Timber.w(it, "UpdateStore failed to encode key=%s", key) }
            .getOrNull()
            ?: return null
        if (encoded.length > MAX_STORED_JSON_CHARS) {
            Timber.w("UpdateStore refused oversized payload for key=%s (%d chars)", key, encoded.length)
            return null
        }
        return encoded
    }
}

internal class PrefsUpdateStore(context: Context) : UpdateStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var lastCheckedAtMs: Long
        get() = runCatching { prefs.getLong(KEY_LAST_CHECKED_AT, 0L).coerceAtLeast(0L) }
            .onFailure { Timber.w(it, "UpdateStore failed to read lastCheckedAtMs") }
            .getOrDefault(0L)
        set(value) = prefs.edit { putLong(KEY_LAST_CHECKED_AT, value.coerceAtLeast(0L)) }

    override var skippedVersion: String?
        get() = runCatching { prefs.getString(KEY_SKIPPED_VERSION, null) }
            .onFailure { Timber.w(it, "UpdateStore failed to read skippedVersion") }
            .getOrNull()
        set(value) = prefs.edit {
            if (value == null) remove(KEY_SKIPPED_VERSION) else putString(KEY_SKIPPED_VERSION, value)
        }

    override var lastAvailable: AvailableUpdate?
        get() = decode(KEY_LAST_AVAILABLE)
        set(value) = encode(KEY_LAST_AVAILABLE, value)

    override var download: DownloadRecord?
        get() = decode(KEY_DOWNLOAD)
        set(value) = encode(KEY_DOWNLOAD, value)

    /** 格式對不上（舊版 App 存的）或體積超限就記錄告警並當作沒有。 */
    private inline fun <reified T> decode(key: String): T? {
        val raw = runCatching { prefs.getString(key, null) }
            .onFailure { Timber.w(it, "UpdateStore failed to read key=%s", key) }
            .getOrNull()
        return UpdateStoreCodec.decodeOrNull(raw, key)
    }

    private inline fun <reified T> encode(key: String, value: T?) {
        val encoded = UpdateStoreCodec.encodeOrNull(value, key)
        prefs.edit {
            if (encoded == null) remove(key) else putString(key, encoded)
        }
    }

    private companion object {
        const val PREFS_NAME = "update_check"
        const val KEY_LAST_CHECKED_AT = "last_checked_at"
        const val KEY_SKIPPED_VERSION = "skipped_version"
        const val KEY_LAST_AVAILABLE = "last_available"
        const val KEY_DOWNLOAD = "download"
    }
}
