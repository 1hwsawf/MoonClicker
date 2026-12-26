package com.xaxaxax.moonclicker.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import timber.log.Timber
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 敏感凭据加密接口（M8-3）：
 * - 密文统一带 `enc:v1:` 前缀（AES-256-GCM，12 字节随机 IV + 128 位认证标签，Base64 编码）。
 * - 对历史明文值保持 100% 向后兼容：解密遇到非 `enc:v1:` 值直接原样返回，下次写入时自动升级为密文。
 */
interface SecretCipher {
    val isHardwareBackedOrActive: Boolean
    fun encrypt(plaintext: String): String
    fun decrypt(storedValue: String): String?
    fun isEncrypted(value: String): Boolean = value.startsWith(KeystoreSecretCipher.PREFIX_V1)
}

/**
 * 基于 AES-256-GCM 的通用加解密器，同时支持 Android Keystore 密钥与 JVM 单元测试密钥。
 */
class AesGcmSecretCipher(
    private val keyProvider: () -> SecretKey,
    private val secureRandom: SecureRandom = SecureRandom(),
) : SecretCipher {

    override val isHardwareBackedOrActive: Boolean = true

    override fun encrypt(plaintext: String): String {
        if (isEncrypted(plaintext)) return plaintext
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = keyProvider()
        // Android Keystore 模式下由 Keystore 自动生成随机 IV；JVM 密钥模式显式生成 12 字节随机 IV。
        val iv: ByteArray
        val ciphertext: ByteArray
        val initWithCustomIv = runCatching {
            val generatedIv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, generatedIv))
            generatedIv
        }.getOrNull()

        if (initWithCustomIv != null) {
            iv = initWithCustomIv
            ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, key)
            iv = cipher.iv
            ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        }

        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return KeystoreSecretCipher.PREFIX_V1 + Base64.getEncoder().encodeToString(combined)
    }

    override fun decrypt(storedValue: String): String? {
        if (!isEncrypted(storedValue)) return storedValue
        val payloadB64 = storedValue.removePrefix(KeystoreSecretCipher.PREFIX_V1)
        return runCatching {
            val combined = Base64.getDecoder().decode(payloadB64)
            // 空明文经 AES-256-GCM 加密后恰好为 12 字节 IV + 16 字节认证标签（28 字节），必须使用严格小于判定
            if (combined.size < GCM_IV_BYTES + GCM_MIN_TAG_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.onFailure {
            Timber.w(it, "AesGcmSecretCipher decrypt failed")
        }.getOrNull()
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_MIN_TAG_BYTES = 16
    }
}

/**
 * 纯 JVM 无 AndroidKeyStore 环境下的安全降级直通实现（仅用于单元测试或极端受限环境）。
 */
object PassThroughSecretCipher : SecretCipher {
    override val isHardwareBackedOrActive: Boolean = false
    override fun encrypt(plaintext: String): String = plaintext
    override fun decrypt(storedValue: String): String? = storedValue
}

/**
 * Android Keystore 主密钥管理工厂。
 */
object KeystoreSecretCipher {
    const val PREFIX_V1 = "enc:v1:"
    const val DEFAULT_ALIAS = "moonclicker_keystore_master_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    private val lock = Any()
    @Volatile
    private var cachedDefault: SecretCipher? = null

    fun defaultCipher(alias: String = DEFAULT_ALIAS): SecretCipher {
        if (alias == DEFAULT_ALIAS) {
            cachedDefault?.let { return it }
            synchronized(lock) {
                cachedDefault?.let { return it }
                val created = createAndroidKeystoreCipher(alias) ?: PassThroughSecretCipher
                cachedDefault = created
                return created
            }
        }
        return createAndroidKeystoreCipher(alias) ?: PassThroughSecretCipher
    }

    /** 供 JVM 单元测试注入真实 AES-256-GCM 密钥。 */
    fun forSecretKey(secretKey: SecretKey): SecretCipher = AesGcmSecretCipher({ secretKey })

    private fun createAndroidKeystoreCipher(alias: String): SecretCipher? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
            ks.load(null)
            // 预先确保主密钥可读/可建，验证当前运行环境支持 AndroidKeyStore。
            getOrCreateKey(alias)
            AesGcmSecretCipher(keyProvider = { getOrCreateKey(alias) })
        }.onFailure {
            Timber.w(it, "KeystoreSecretCipher fallback to pass-through for alias=%s", alias)
        }.getOrNull()
    }

    private fun getOrCreateKey(alias: String): SecretKey = synchronized(lock) {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        keyGenerator.generateKey()
    }
}

/**
 * 敏感 KV 键名检测器：自动识别 `data.*` 中承载凭据/密钥/Token/Cookie 的键名并启用落盘加密。
 */
object SensitiveKeyDetector {
    private val SENSITIVE_PREFIXES = listOf("secret:", "secure:", "cred:", "private:")
    private val SENSITIVE_KEYWORDS = listOf(
        "token",
        "secret",
        "password",
        "passwd",
        "pwd",
        "apikey",
        "api_key",
        "access_key",
        "private_key",
        "cookie",
        "auth",
        "bearer",
        "credential",
        "session_id",
        "sessionid",
        "webhook",
    )

    fun isSensitiveKey(key: String): Boolean {
        val normalized = key.trim().lowercase()
        if (normalized.isEmpty()) return false
        if (SENSITIVE_PREFIXES.any { normalized.startsWith(it) }) return true
        return SENSITIVE_KEYWORDS.any { normalized.contains(it) }
    }
}
