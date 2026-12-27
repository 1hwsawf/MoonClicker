package com.xaxaxax.moonclicker.core

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import timber.log.Timber
import java.util.Locale

/**
 * Android 13 以下沒有系統級 per-app language，且我們的 Activity 都是 ComponentActivity
 * 沒有 AppCompatActivity 那套 attachBaseContext 相容機制，只能自己包一層 Context。
 */
object AppLocale {
    private const val MAX_TAG_LENGTH = 35

    /** 解析並校驗 BCP-47 語言標籤；空白、含控制字元、過長或無法辨識（空語言/und）時回傳 null，避免污染 JVM 預設 Locale。 */
    internal fun resolveLocaleOrNull(tag: String): Locale? {
        val trimmed = tag.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_TAG_LENGTH) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        val locale = Locale.forLanguageTag(trimmed)
        if (locale.language.isBlank() || locale.language.equals("und", ignoreCase = true)) {
            return null
        }
        return locale
    }

    /** tag 為空字串（跟隨系統）或非法標籤時原樣回傳 base，不做任何事。 */
    fun wrap(base: Context, tag: String): Context {
        if (tag.isBlank()) return base
        val locale = resolveLocaleOrNull(tag)
        if (locale == null) {
            Timber.w("Ignored invalid app locale tag: %s", tag.take(MAX_TAG_LENGTH))
            return base
        }
        return runCatching {
            Locale.setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocales(LocaleList(locale))
            base.createConfigurationContext(config)
        }.onFailure {
            Timber.w(it, "Failed to apply app locale tag=%s", locale.toLanguageTag())
        }.getOrDefault(base)
    }
}
