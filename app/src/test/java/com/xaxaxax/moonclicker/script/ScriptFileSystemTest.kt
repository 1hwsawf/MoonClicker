package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ScriptFileSystemTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun textAndBinaryReadWriteAppendAndDeleteSymmetry() {
        val sandbox = tempFolder.newFolder("script_fs")
        val fs = ScriptFileSystem(scriptDir = sandbox)

        // 文本写入 + 追加 + 读取
        val w1 = fs.dispatch("write_text", "data/notes.txt", "hello\n").decodeToString()
        assertTrue(w1.contains(""""ok":true"""))
        val w2 = fs.dispatch("append_text", "data/notes.txt", "世界").decodeToString()
        assertTrue(w2.contains(""""ok":true"""))
        val r1 = fs.dispatch("read_text", "data/notes.txt").decodeToString()
        assertTrue(r1.contains(""""ok":true"""))
        assertTrue(r1.contains("hello\\n世界"))

        // 二进制全字节段 0x00..0xFF Base64 读写往返
        val allBytes = ByteArray(256) { it.toByte() }
        val encoded = ScriptFileSystem.encodeBase64(allBytes)
        val wb = fs.dispatch("write_bytes", "bin/all.dat", encoded).decodeToString()
        assertTrue(wb.contains(""""ok":true"""))
        assertTrue(wb.contains(""""written":256"""))
        val rb = fs.dispatch("read_bytes", "bin/all.dat").decodeToString()
        assertTrue(rb.contains(""""ok":true"""))
        val b64Match = Regex(""""base64":"([^"]*)"""").find(rb)!!.groupValues[1]
        assertArrayEquals(allBytes, ScriptFileSystem.decodeBase64(b64Match))

        // 重启后新实例仍可读（持久化验证）
        val fs2 = ScriptFileSystem(scriptDir = sandbox)
        val stat = fs2.dispatch("stat", "bin/all.dat").decodeToString()
        assertTrue(stat.contains(""""exists":true"""))
        assertTrue(stat.contains(""""size":256"""))

        // 对称删除
        val delFile = fs2.dispatch("delete", "bin/all.dat").decodeToString()
        assertEquals("""{"ok":true,"deleted":true}""", delFile)
        assertFalse(File(sandbox, "bin/all.dat").exists())
    }

    @Test
    fun dirListCopyRenameAndHashAlgorithms() {
        val sandbox = tempFolder.newFolder("script_fs_dir")
        val fs = ScriptFileSystem(scriptDir = sandbox)

        assertTrue(fs.dispatch("mkdir", "sub/nested").decodeToString().contains(""""ok":true"""))
        fs.dispatch("write_text", "sub/a.txt", "abc")
        fs.dispatch("copy", "sub/a.txt", "sub/b.txt")
        fs.dispatch("rename", "sub/b.txt", "sub/c.txt")

        val listJson = fs.dispatch("list", "sub").decodeToString()
        assertTrue(listJson.contains(""""name":"a.txt""""))
        assertTrue(listJson.contains(""""name":"c.txt""""))
        assertTrue(listJson.contains(""""name":"nested""""))

        // 标准测试向量 "abc" 的 SHA-256 与 MD5
        val sha256 = fs.dispatch("hash", "sub/a.txt", "sha256").decodeToString()
        assertTrue(sha256.contains("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
        val md5 = fs.dispatch("hash", "sub/a.txt", "md5").decodeToString()
        assertTrue(md5.contains("900150983cd24fb0d6963f7d28e17f72"))

        // 递归删除目录
        val delNonRec = fs.dispatch("delete", "sub", "false").decodeToString()
        assertTrue(delNonRec.contains(""""ok":false"""))
        val delRec = fs.dispatch("delete", "sub", "true").decodeToString()
        assertEquals("""{"ok":true,"deleted":true}""", delRec)
        assertFalse(File(sandbox, "sub").exists())
    }

    @Test
    fun zipAndUnzipRoundTripAndBlocksZipSlip() {
        val sandbox = tempFolder.newFolder("script_fs_zip")
        val outside = tempFolder.newFolder("outside_secret")
        val fs = ScriptFileSystem(scriptDir = sandbox)

        fs.dispatch("write_text", "bundle/hello.txt", "moonclicker")
        fs.dispatch("write_text", "bundle/sub/num.txt", "42")

        // 对称打包 + 解压
        val zipped = fs.dispatch("zip", "bundle", "out/bundle.zip").decodeToString()
        assertTrue(zipped.contains(""""ok":true"""))
        assertTrue(zipped.contains(""""count":2"""))

        val unzipped = fs.dispatch("unzip", "out/bundle.zip", "extracted").decodeToString()
        assertTrue(unzipped.contains(""""ok":true"""))
        assertTrue(unzipped.contains(""""count":2"""))
        assertEquals("moonclicker", File(sandbox, "extracted/bundle/hello.txt").readText())
        assertEquals("42", File(sandbox, "extracted/bundle/sub/num.txt").readText())

        // 构造恶意 Zip-Slip 压缩包并验证彻底拦截
        val evilZip = File(sandbox, "evil.zip")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../${outside.name}/pwned.txt"))
            zos.write("hacked".toByteArray())
            zos.closeEntry()
        }
        val evilRes = fs.dispatch("unzip", "evil.zip", "safe_out").decodeToString()
        assertTrue(evilRes.contains(""""ok":false"""))
        assertTrue(evilRes.contains("zip slip blocked"))
        assertFalse(File(outside, "pwned.txt").exists())

        // 取消令牌立即中断解压
        val token = ScriptCancellationToken()
        token.cancel()
        val cancelled = fs.dispatch("unzip", "out/bundle.zip", "cancelled_out", null, token).decodeToString()
        assertTrue(cancelled.contains(""""cancelled":true"""))
    }

    @Test
    fun securityGuards_blockTraversalAbsolutePathsNullBytesAndRootDelete() {
        val sandbox = tempFolder.newFolder("script_fs_sec")
        val fs = ScriptFileSystem(scriptDir = sandbox)

        assertTrue(fs.dispatch("read_text", "../secret.txt").decodeToString().contains("path traversal blocked"))
        assertTrue(fs.dispatch("write_text", "/etc/passwd", "x").decodeToString().contains("absolute path blocked"))
        assertTrue(fs.dispatch("write_text", "a\u0000b.txt", "x").decodeToString().contains("null byte"))
        assertTrue(fs.dispatch("delete", ".").decodeToString().contains(""""ok":false"""))
        assertTrue(fs.dispatch("delete", "").decodeToString().contains(""""ok":false"""))
        assertTrue(sandbox.exists())
    }
}
