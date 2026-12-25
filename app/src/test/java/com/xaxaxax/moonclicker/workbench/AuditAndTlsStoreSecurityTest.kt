package com.xaxaxax.moonclicker.workbench

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * AUD-B16 契约测试：覆盖 McpAuditStore 扩展敏感参数脱敏、损坏 JSONL 行容错降级、
 * 对称清理遗留 .tmp，以及 WorkbenchTlsCertificateStore 对称 clearCertificate 与残留 .tmp 回收。
 */
class AuditAndTlsStoreSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `mcpAuditStore redacts extended sensitive keys and degrades safely on corrupt lines`() {
        val auditDir = tmp.newFolder("mcp_audit_sec")
        val auditFile = File(auditDir, McpAuditStore.AUDIT_FILE_NAME)
        val store = McpAuditStore.forDirectory(auditDir)

        val rec = store.record(
            tool = "set_script_variable",
            args = buildJsonObject {
                put("scriptId", "demo")
                put("api_key", "sk-secret-123")
                put("bearer", "tok-abc")
                put("private_key", "-----BEGIN KEY-----")
                put("cookie", "sid=xyz")
                put("passphrase", "hunter2")
            },
            success = true,
            durationMs = 12L,
            nowMs = 1_000L,
        )

        assertFalse(rec.argsSummary.contains("sk-secret-123"))
        assertFalse(rec.argsSummary.contains("tok-abc"))
        assertFalse(rec.argsSummary.contains("BEGIN KEY"))
        assertFalse(rec.argsSummary.contains("sid=xyz"))
        assertFalse(rec.argsSummary.contains("hunter2"))
        assertTrue(rec.argsSummary.contains("api_key=<redacted:"))
        assertTrue(rec.argsSummary.contains("bearer=<redacted:"))
        assertTrue(rec.argsSummary.contains("scriptId=demo"))

        // 注入损坏 JSONL 行，验证 readRecent 容错跳过不崩溃
        auditFile.appendText("{corrupted-json-line\n", Charsets.UTF_8)
        val recent = store.readRecent(limit = 10)
        assertEquals(1, recent.size)
        assertEquals("set_script_variable", recent.first().tool)

        // clear() 应同步清理主文件与残留 .tmp
        val tmpFile = File(auditDir, "${McpAuditStore.AUDIT_FILE_NAME}.tmp").apply { writeText("partial") }
        assertTrue(tmpFile.exists())
        assertTrue(store.clear())
        assertFalse(auditFile.exists())
        assertFalse(tmpFile.exists())

        // cleanupOrphanTemps 精准清理遗留 .tmp
        val orphan = File(auditDir, "leftover.tmp").apply { writeText("tmp") }
        assertEquals(1, store.cleanupOrphanTemps())
        assertFalse(orphan.exists())
    }

    @Test
    fun `tlsCertificateStore cleans orphan tmp and supports symmetric clearCertificate`() {
        val tlsDir = tmp.newFolder("tls_sec")
        val p12File = File(tlsDir, "workbench_tls.p12")
        val tmpFile = File(tlsDir, "workbench_tls.p12.tmp").apply { writeText("interrupted-key") }
        val store = WorkbenchTlsCertificateStore(p12File)

        // getOrCreate 应自动清理遗留 .tmp 并生成有效证书
        val mat1 = store.getOrCreate("192.168.1.10")
        assertFalse(tmpFile.exists())
        assertTrue(p12File.isFile)

        // 再次调用复用相同指纹
        val mat1Reuse = store.getOrCreate("192.168.1.10")
        assertEquals(mat1.sha256Fingerprint, mat1Reuse.sha256Fingerprint)

        // clearCertificate 对称删除主文件与残留 .tmp
        val extraTmp = File(tlsDir, "workbench_tls.p12.tmp").apply { writeText("leftover") }
        assertTrue(store.clearCertificate())
        assertFalse(p12File.exists())
        assertFalse(extraTmp.exists())
        assertFalse(store.clearCertificate())

        // 清空后重新生成应得到新指纹
        val mat2 = store.getOrCreate("192.168.1.10")
        assertNotEquals(mat1.sha256Fingerprint, mat2.sha256Fingerprint)
    }
}
