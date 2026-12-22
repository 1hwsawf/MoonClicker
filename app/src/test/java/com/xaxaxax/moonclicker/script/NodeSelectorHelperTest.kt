package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NodeSelectorHelperTest {

    private val sampleRoots: List<UiNodeSnapshot> by lazy {
        val confirmText = UiNodeSnapshot(
            text = "确定开始",
            id = "com.demo.game:id/btn_confirm_label",
            className = "android.widget.TextView",
            packageName = "com.demo.game",
            x = 120,
            y = 520,
            w = 200,
            h = 60,
            clickable = false,
            enabled = true,
            visible = true,
            depth = 2,
            indexInParent = 1,
        )
        val confirmContainer = UiNodeSnapshot(
            desc = "开始对局按钮",
            id = "com.demo.game:id/btn_confirm",
            className = "android.widget.LinearLayout",
            packageName = "com.demo.game",
            x = 100,
            y = 500,
            w = 240,
            h = 100,
            clickable = true,
            enabled = true,
            visible = true,
            depth = 1,
            indexInParent = 1,
            children = listOf(confirmText),
        )
        confirmText.parent = confirmContainer

        val hiddenBtn = UiNodeSnapshot(
            text = "确定开始",
            id = "com.demo.game:id/btn_hidden",
            className = "android.widget.Button",
            packageName = "com.demo.game",
            x = 800,
            y = 900,
            w = 100,
            h = 50,
            clickable = true,
            enabled = true,
            visible = false,
            depth = 1,
            indexInParent = 2,
        )
        val root = UiNodeSnapshot(
            className = "android.widget.FrameLayout",
            packageName = "com.demo.game",
            x = 0,
            y = 0,
            w = 1080,
            h = 2400,
            visible = true,
            depth = 0,
            children = listOf(confirmContainer, hiddenBtn),
        )
        confirmContainer.parent = root
        hiddenBtn.parent = root
        listOf(root)
    }

    @Test
    fun `matches short id and short class name while skipping invisible nodes by default`() {
        val hit = NodeSelectorHelper.findOne(
            sampleRoots,
            NodeQuery(id = "btn_confirm_label", className = "TextView"),
        )
        assertNotNull(hit)
        assertEquals("确定开始", hit!!.text)

        val visibleMatches = NodeSelectorHelper.findAll(
            sampleRoots,
            NodeQuery(text = "确定开始"),
        )
        assertEquals(1, visibleMatches.size)

        val allMatches = NodeSelectorHelper.findAll(
            sampleRoots,
            NodeQuery(text = "确定开始", visible = null),
        )
        assertEquals(2, allMatches.size)
    }

    @Test
    fun `clickableParent resolves nearest clickable ancestor for non-clickable TextView`() {
        val label = NodeSelectorHelper.findOne(
            sampleRoots,
            NodeQuery(textContains = "确定"),
        )
        assertNotNull(label)
        val clickable = label!!.clickableParent()
        assertNotNull(clickable)
        assertEquals("com.demo.game:id/btn_confirm", clickable!!.id)
    }

    @Test
    fun `boundsInside filters nodes strictly within ROI`() {
        val inside = NodeSelectorHelper.findOne(
            sampleRoots,
            NodeQuery(descContains = "对局", boundsInside = intArrayOf(50, 450, 400, 200)),
        )
        assertNotNull(inside)

        val outside = NodeSelectorHelper.findOne(
            sampleRoots,
            NodeQuery(descContains = "对局", boundsInside = intArrayOf(500, 450, 400, 200)),
        )
        assertNull(outside)
    }
}
