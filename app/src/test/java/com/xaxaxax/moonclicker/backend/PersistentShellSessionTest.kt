package com.xaxaxax.moonclicker.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentShellSessionTest {

    @Test
    fun exec_reusesSameShellProcessAcrossCommandsAndPreservesExitCodes() {
        val shell = PersistentShellSession(shellCommand = listOf("/bin/sh"))
        try {
            val (code1, pid1) = shell.exec("echo $$", timeoutMs = 3_000L)
            assertEquals(0, code1)
            assertTrue("pid should be numeric: $pid1", pid1.trim().toIntOrNull() != null)
            assertTrue(shell.isAlive())

            val (code2, pid2) = shell.exec("echo $$", timeoutMs = 3_000L)
            assertEquals(0, code2)
            assertEquals("should reuse the same persistent shell PID", pid1.trim(), pid2.trim())

            val (code3, multi) = shell.exec("printf 'line1\\nline2\\n'", timeoutMs = 3_000L)
            assertEquals(0, code3)
            assertEquals("line1\nline2", multi)

            val (code4, _) = shell.exec("(exit 42)", timeoutMs = 3_000L)
            assertEquals(42, code4)
        } finally {
            shell.close()
        }
        assertFalse(shell.isAlive())
    }

    @Test
    fun exec_timeoutKillsStuckProcessAndAutoRespawnsForNextCommand() {
        val shell = PersistentShellSession(shellCommand = listOf("/bin/sh"))
        try {
            val (c0, pid0) = shell.exec("echo $$", timeoutMs = 3_000L)
            assertEquals(0, c0)

            val (cTimeout, msg) = shell.exec("sleep 5", timeoutMs = 200L)
            assertEquals(-1, cTimeout)
            assertEquals("timeout", msg)
            assertFalse(shell.isAlive())

            // 超时后的下一条命令应自动重建全新 Shell 会话并正常执行
            val (c1, pid1) = shell.exec("echo $$", timeoutMs = 3_000L)
            assertEquals(0, c1)
            assertNotEquals(pid0.trim(), pid1.trim())
            assertTrue(shell.isAlive())
        } finally {
            shell.close()
        }
    }
}
