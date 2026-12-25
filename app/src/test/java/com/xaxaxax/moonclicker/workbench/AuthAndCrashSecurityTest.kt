package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.security.SecretCipher
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * AUD-B15 契约测试：覆盖 WorkbenchAuthStore 并发重放防护、高熵 Bearer Token、
 * 常量时间校验与对称 revokeToken，以及 CrashLogManager 遗留 .tmp 清理与路径穿越拦截。
 */
class AuthAndCrashSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `pairWithOneTimeToken allows strictly one winner under concurrent replay`() {
        val store = newInMemoryAuthStore()
        store.startPairingMode()
        val oneTime = store.oneTimePairingToken.value
        assertNotNull(oneTime)

        val threads = 8
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map {
                pool.submit(
                    Callable {
                        startGate.await()
                        store.pairWithOneTimeToken(oneTime!!)
                    },
                )
            }
            startGate.countDown()
            val results = futures.map { it.get() }

            val successes = results.filterIsInstance<PairResult.Success>()
            assertEquals(1, successes.size)
            val issuedToken = successes.first().token
            // 32 字节 SecureRandom -> 64 位小写十六进制
            assertEquals(64, issuedToken.length)
            assertTrue(issuedToken.all { it in '0'..'9' || it in 'a'..'f' })
            assertTrue(store.isValidToken(issuedToken))
            val tampered = issuedToken.dropLast(1) + if (issuedToken.endsWith('0')) '1' else '0'
            assertFalse(store.isValidToken(tampered))
            assertFalse(store.isValidToken(null))
            assertFalse(store.isValidToken("   "))

            // 对称撤销返回真实是否存在
            assertTrue(store.revokeToken(issuedToken))
            assertFalse(store.revokeToken(issuedToken))
            assertFalse(store.isValidToken(issuedToken))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `crashLogManager deleteCrashLog cleans tmp and rejects path traversal`() {
        val dir = tmp.newFolder("crash_logs_sec")
        val manager = CrashLogManager(dir)

        val logFile = File(dir, "lua_error_20261225_001.log").apply {
            writeText("Kind: LUA_ERROR\nScriptId: demo\nException: boom\n", Charsets.UTF_8)
        }
        val tmpFile = File(dir, "lua_error_20261225_001.log.tmp").apply { writeText("partial") }
        val orphanTmp = File(dir, "orphaned.log.tmp").apply { writeText("orphan") }
        val keepLog = File(dir, "crash_20261225_002.log").apply {
            writeText("Kind: JVM_CRASH\nException: npe\n", Charsets.UTF_8)
        }

        // 路径穿越被拦截
        assertFalse(manager.deleteCrashLog("../outside.log"))
        assertFalse(manager.deleteCrashLog("sub/a.log"))
        assertFalse(manager.deleteCrashLog(""))

        // 单条删除同步清理 .log 和 .log.tmp
        assertTrue(manager.deleteCrashLog(logFile.name))
        assertFalse(logFile.exists())
        assertFalse(tmpFile.exists())

        // cleanupOrphanTemps 精准回收孤儿 .tmp 且保留有效 .log
        assertEquals(1, manager.cleanupOrphanTemps())
        assertFalse(orphanTmp.exists())
        assertTrue(keepLog.exists())
        assertEquals(1, manager.listCrashLogs().size)
    }

    private fun newInMemoryAuthStore(): WorkbenchAuthStore {
        val strings = LinkedHashMap<String, String?>()
        val stringSets = LinkedHashMap<String, MutableSet<String>>()
        val booleans = LinkedHashMap<String, Boolean>()

        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            strings[firstArg()] = secondArg()
            editor
        }
        every { editor.putStringSet(any(), any()) } answers {
            val s = secondArg<Set<String>?>()
            if (s == null) stringSets.remove(firstArg()) else stringSets[firstArg()] = s.toMutableSet()
            editor
        }
        every { editor.putBoolean(any(), any()) } answers {
            booleans[firstArg()] = secondArg()
            editor
        }
        every { editor.apply() } returns Unit

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.getString(any(), any()) } answers { strings[firstArg()] ?: secondArg() }
        every { prefs.getStringSet(any(), any()) } answers { stringSets[firstArg()]?.toSet() ?: secondArg() }
        every { prefs.getBoolean(any(), any()) } answers { booleans[firstArg()] ?: secondArg() }

        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val passthroughCipher = object : SecretCipher {
            override val isHardwareBackedOrActive: Boolean = false
            override fun isEncrypted(value: String): Boolean = false
            override fun encrypt(plaintext: String): String = plaintext
            override fun decrypt(storedValue: String): String = storedValue
        }
        return WorkbenchAuthStore(context, passthroughCipher)
    }
}
