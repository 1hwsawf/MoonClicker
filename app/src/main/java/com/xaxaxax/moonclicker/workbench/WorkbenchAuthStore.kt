package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import com.xaxaxax.moonclicker.security.SecretCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

sealed interface PairResult {
    data class Success(val token: String) : PairResult
    data object PairingModeInactive : PairResult
    data object InvalidPin : PairResult
    data class LockedOut(val retryAfterSeconds: Int) : PairResult
}

@Singleton
class WorkbenchAuthStore internal constructor(
    private val context: Context,
    private val secretCipher: SecretCipher,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val nowNs: () -> Long = System::nanoTime,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        context = context,
        secretCipher = KeystoreSecretCipher.defaultCipher(),
    )

    private val prefs: SharedPreferences =
        context.getSharedPreferences("workbench_auth", Context.MODE_PRIVATE)

    private val lock = Any()
    private val secureRandom = SecureRandom()

    private val _isPairingActive = MutableStateFlow(false)
    val isPairingActive: StateFlow<Boolean> = _isPairingActive.asStateFlow()

    private val _pairingPin = MutableStateFlow<String?>(null)
    val pairingPin: StateFlow<String?> = _pairingPin.asStateFlow()

    private val _oneTimePairingToken = MutableStateFlow<String?>(null)
    /** 二维码扫码配对使用的一次性临时令牌，与 [pairingPin] 共享 5 分钟有效期并在首次成功配对后立即失效。 */
    val oneTimePairingToken: StateFlow<String?> = _oneTimePairingToken.asStateFlow()

    private val _pairingExpiryMs = MutableStateFlow(0L)
    val pairingExpiryMs: StateFlow<Long> = _pairingExpiryMs.asStateFlow()

    private val _bruteForceProtectionEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_BRUTE_FORCE_PROTECTION, true)
    )
    val bruteForceProtectionEnabled: StateFlow<Boolean> = _bruteForceProtectionEnabled.asStateFlow()

    private val _authorizedTokens = MutableStateFlow(loadTokens())
    val authorizedTokens: StateFlow<Set<String>> = _authorizedTokens.asStateFlow()

    /**
     * 這台裝置上這份安裝的穩定識別，VS Code 拿它對應本機的腳本資料夾。位址會隨 DHCP 變動、
     * mDNS 名稱只是型號，都不能拿來判斷「是不是同一台」；認錯裝置會讓同步把另一台的腳本當成
     * 被刪除。清除 App 資料或重裝時會換新，這時本機資料夾要重新選擇。
     */
    val instanceId: String by lazy {
        prefs.getString(KEY_INSTANCE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_INSTANCE_ID, it).apply()
        }
    }

    private var failedAttempts = 0
    private var pairingExpiryNs = 0L
    private var hasPairingExpiry = false
    private var lockoutUntilNs = 0L
    private var hasLockout = false

    fun startPairingMode(): String = synchronized(lock) {
        val pin = String.format(Locale.US, "%06d", secureRandom.nextInt(1_000_000))
        val oneTime = generateRandomHex(ONE_TIME_TOKEN_BYTES)
        val expiry = nowMs() + PAIRING_TIMEOUT_MS
        pairingExpiryNs = nowNs() + PAIRING_TIMEOUT_MS * NANOS_PER_MS
        hasPairingExpiry = true
        _pairingPin.value = pin
        _oneTimePairingToken.value = oneTime
        _pairingExpiryMs.value = expiry
        _isPairingActive.value = true
        failedAttempts = 0
        pin
    }

    fun stopPairingMode() = synchronized(lock) {
        stopPairingModeLocked()
    }

    private fun stopPairingModeLocked() {
        _isPairingActive.value = false
        _pairingPin.value = null
        _oneTimePairingToken.value = null
        _pairingExpiryMs.value = 0L
        pairingExpiryNs = 0L
        hasPairingExpiry = false
    }

    fun checkAndExpirePairingMode(): Boolean = synchronized(lock) {
        checkAndExpirePairingModeLocked(nowNs())
    }

    private fun checkAndExpirePairingModeLocked(currentNs: Long): Boolean {
        if (_isPairingActive.value && hasPairingExpiry && currentNs - pairingExpiryNs > 0L) {
            stopPairingModeLocked()
        }
        return _isPairingActive.value
    }

    /**
     * 构造供扫码配对的局域网 Web 调试面板 URL（携带一次性令牌 `ot`）。
     * 未开启配对模式或地址非法/为空时返回 null。
     */
    fun buildPairingUrl(address: String?): String? {
        val cleanAddr = sanitizePairingHostPort(address) ?: return null
        if (!checkAndExpirePairingMode()) return null
        val ot = _oneTimePairingToken.value ?: return null
        return "http://$cleanAddr/web?ot=$ot"
    }

    fun pairWithPin(pin: String): PairResult = synchronized(lock) {
        verifyPairingSecretLocked(
            provided = pin,
            expected = _pairingPin.value,
        )
    }

    /**
     * 校验扫码带来的一次性配对令牌并换发持久化 Bearer Token；成功后立即关闭配对模式使一次性令牌失效。
     */
    fun pairWithOneTimeToken(oneTimeToken: String): PairResult = synchronized(lock) {
        verifyPairingSecretLocked(
            provided = oneTimeToken.trim(),
            expected = _oneTimePairingToken.value,
        )
    }

    private fun verifyPairingSecretLocked(provided: String, expected: String?): PairResult {
        val currentNs = nowNs()
        if (_bruteForceProtectionEnabled.value && hasLockout) {
            val remainingNs = lockoutUntilNs - currentNs
            if (remainingNs > 0L) {
                val retryAfterSec = (remainingNs / NANOS_PER_SEC).toInt().coerceAtLeast(1)
                return PairResult.LockedOut(retryAfterSec)
            }
            hasLockout = false
            lockoutUntilNs = 0L
        }

        if (!checkAndExpirePairingModeLocked(currentNs)) {
            return PairResult.PairingModeInactive
        }

        val matches = expected != null &&
            provided.isNotEmpty() &&
            MessageDigest.isEqual(provided.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

        if (!matches) {
            if (_bruteForceProtectionEnabled.value) {
                failedAttempts++
                if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
                    lockoutUntilNs = currentNs + LOCKOUT_DURATION_MS * NANOS_PER_MS
                    hasLockout = true
                    stopPairingModeLocked()
                    return PairResult.LockedOut((LOCKOUT_DURATION_MS / 1000).toInt())
                }
            }
            return PairResult.InvalidPin
        }

        val newToken = generateRandomHex(BEARER_TOKEN_BYTES)
        addTokenLocked(newToken)
        stopPairingModeLocked()
        return PairResult.Success(newToken)
    }

    fun isValidToken(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        val providedBytes = token.toByteArray(Charsets.UTF_8)
        var matched = false
        for (authorized in _authorizedTokens.value) {
            if (MessageDigest.isEqual(providedBytes, authorized.toByteArray(Charsets.UTF_8))) {
                matched = true
            }
        }
        return matched
    }

    fun setBruteForceProtectionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BRUTE_FORCE_PROTECTION, enabled).apply()
        _bruteForceProtectionEnabled.value = enabled
    }

    fun revokeToken(token: String): Boolean = synchronized(lock) {
        val updated = _authorizedTokens.value.toMutableSet()
        val removed = updated.remove(token)
        if (removed) {
            saveTokensLocked(updated)
        }
        removed
    }

    fun revokeAllTokens() = synchronized(lock) {
        saveTokensLocked(emptySet())
    }

    private fun generateRandomHex(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun addTokenLocked(token: String) {
        val updated = LinkedHashSet(_authorizedTokens.value)
        updated.add(token)
        while (updated.size > MAX_AUTHORIZED_TOKENS) {
            val first = updated.firstOrNull() ?: break
            updated.remove(first)
        }
        saveTokensLocked(updated)
    }

    private fun loadTokens(): Set<String> {
        val rawSet = prefs.getStringSet(KEY_AUTHORIZED_TOKENS, null) ?: return emptySet()
        val decrypted = LinkedHashSet<String>(rawSet.size)
        var needsMigration = false
        for (raw in rawSet) {
            if (raw.isBlank()) continue
            if (secretCipher.isEncrypted(raw)) {
                val plain = secretCipher.decrypt(raw)
                if (!plain.isNullOrBlank()) {
                    decrypted.add(plain)
                } else {
                    Timber.w("Skipping unreadable encrypted workbench token entry")
                    needsMigration = true
                }
            } else {
                decrypted.add(raw)
                if (secretCipher.isHardwareBackedOrActive) {
                    needsMigration = true
                }
            }
        }
        if (needsMigration) {
            persistTokensLocked(decrypted)
        }
        return decrypted
    }

    private fun saveTokensLocked(tokens: Set<String>) {
        persistTokensLocked(tokens)
        _authorizedTokens.value = tokens
    }

    private fun persistTokensLocked(tokens: Set<String>) {
        val encoded = if (secretCipher.isHardwareBackedOrActive) {
            tokens.map { secretCipher.encrypt(it) }.toSet()
        } else {
            tokens
        }
        prefs.edit().putStringSet(KEY_AUTHORIZED_TOKENS, encoded).apply()
    }

    companion object {
        private const val KEY_BRUTE_FORCE_PROTECTION = "brute_force_protection"
        private const val KEY_AUTHORIZED_TOKENS = "authorized_tokens"
        private const val KEY_INSTANCE_ID = "instance_id"
        private const val PAIRING_TIMEOUT_MS = 5 * 60 * 1000L // 5 minutes
        private const val MAX_FAILED_ATTEMPTS = 3
        private const val LOCKOUT_DURATION_MS = 60 * 1000L // 60 seconds
        private const val ONE_TIME_TOKEN_BYTES = 12
        private const val BEARER_TOKEN_BYTES = 32
        private const val NANOS_PER_MS = 1_000_000L
        private const val NANOS_PER_SEC = 1_000_000_000L
        internal const val MAX_AUTHORIZED_TOKENS = 128

        internal fun sanitizePairingHostPort(address: String?): String? {
            val clean = address?.trim().orEmpty()
            if (clean.isEmpty()) return null
            if (clean.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
            if (clean.any { it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }) return null
            return clean
        }
    }
}
