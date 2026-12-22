package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnicodeTextInputHelperTest {

    private class FakeBackend(
        var a11yResult: Boolean = false,
        var asciiResult: Boolean = true,
        var pasteResult: Boolean = true,
        var clipContent: String? = "old_clip",
    ) : UnicodeTextInputHelper.InputBackend {
        val actions = mutableListOf<String>()

        override fun tryAccessibilitySetText(text: String, clearFirst: Boolean): Boolean {
            actions += "a11y:$text:$clearFirst"
            return a11yResult
        }

        override fun injectAsciiText(text: String): Boolean {
            actions += "ascii:$text"
            return asciiResult
        }

        override fun getClipboard(): String? {
            actions += "get_clip"
            return clipContent
        }

        override fun setClipboard(text: String): Boolean {
            actions += "set_clip:$text"
            clipContent = text
            return true
        }

        override fun sendSelectAllAndDelete(): Boolean {
            actions += "clear"
            return true
        }

        override fun sendPaste(): Boolean {
            actions += "paste"
            return pasteResult
        }

        override fun sendEnter(): Boolean {
            actions += "enter"
            return true
        }

        override fun sleepMs(ms: Long) {
            // no-op in unit tests
        }
    }

    @Test
    fun `isPurePrintableAscii distinguishes ASCII from Chinese and Emoji`() {
        assertTrue(UnicodeTextInputHelper.isPurePrintableAscii("Hello, World!\n\t123"))
        assertFalse(UnicodeTextInputHelper.isPurePrintableAscii("你好世界"))
        assertFalse(UnicodeTextInputHelper.isPurePrintableAscii("hi 🚀"))
    }

    @Test
    fun `mergeTextForSetText respects clearFirst and hint text`() {
        assertEquals(
            "新内容",
            UnicodeTextInputHelper.mergeTextForSetText("旧内容", isShowingHint = false, "新内容", clearFirst = true),
        )
        assertEquals(
            "新内容",
            UnicodeTextInputHelper.mergeTextForSetText("请输入搜索词", isShowingHint = true, "新内容", clearFirst = false),
        )
        assertEquals(
            "旧内容新内容",
            UnicodeTextInputHelper.mergeTextForSetText("旧内容", isShowingHint = false, "新内容", clearFirst = false),
        )
    }

    @Test
    fun `physical display with accessibility uses ACTION_SET_TEXT without touching clipboard`() {
        val backend = FakeBackend(a11yResult = true)
        val ok = UnicodeTextInputHelper.execute(
            text = "象棋对弈🚀",
            displayId = 0,
            clearFirst = false,
            restoreClipboard = true,
            submit = true,
            backend = backend,
            hasAccessibilitySetter = true,
        )
        assertTrue(ok)
        assertEquals(listOf("a11y:象棋对弈🚀:false", "enter"), backend.actions)
        assertEquals("old_clip", backend.clipContent)
    }

    @Test
    fun `accessibility failure falls back to clipboard paste and restores previous clipboard`() {
        val backend = FakeBackend(a11yResult = false, pasteResult = true, clipContent = "prev")
        val ok = UnicodeTextInputHelper.execute(
            text = "中文测试🎉",
            displayId = 0,
            clearFirst = true,
            restoreClipboard = true,
            submit = false,
            backend = backend,
            hasAccessibilitySetter = true,
        )
        assertTrue(ok)
        assertEquals(
            listOf("a11y:中文测试🎉:true", "get_clip", "clear", "set_clip:中文测试🎉", "paste", "set_clip:prev"),
            backend.actions,
        )
        assertEquals("prev", backend.clipContent)
    }

    @Test
    fun `virtual display pure ASCII without clear uses direct key injection`() {
        val backend = FakeBackend(asciiResult = true)
        val ok = UnicodeTextInputHelper.execute(
            text = "moonclicker123",
            displayId = 2,
            clearFirst = false,
            restoreClipboard = true,
            submit = false,
            backend = backend,
            hasAccessibilitySetter = true,
        )
        assertTrue(ok)
        assertEquals(listOf("ascii:moonclicker123"), backend.actions)
    }

    @Test
    fun `virtual display Chinese uses clipboard paste without restoring when disabled`() {
        val backend = FakeBackend(pasteResult = true, clipContent = "old")
        val ok = UnicodeTextInputHelper.execute(
            text = "你好🌙",
            displayId = 2,
            clearFirst = false,
            restoreClipboard = false,
            submit = true,
            backend = backend,
            hasAccessibilitySetter = false,
        )
        assertTrue(ok)
        assertEquals(listOf("set_clip:你好🌙", "paste", "enter"), backend.actions)
        assertEquals("你好🌙", backend.clipContent)
    }
}
