package com.xaxaxax.moonclicker.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ColorSyntaxHelperTest {

    @Test
    fun parseHexRgb_supportsHash0xAndBareHex() {
        val a = ColorSyntaxHelper.parseHexRgb("#1A2B3C")
        val b = ColorSyntaxHelper.parseHexRgb("0x1a2b3c")
        val c = ColorSyntaxHelper.parseHexRgb("1A2B3C")
        assertNotNull(a)
        assertEquals(a, b)
        assertEquals(a, c)
        assertEquals(0x1A, a!!.r)
        assertEquals(0x2B, a.g)
        assertEquals(0x3C, a.b)
        assertEquals("#1A2B3C", a.hex)
        assertEquals("0x1A2B3C", a.hex0x)
        assertNull(ColorSyntaxHelper.parseHexRgb("#12345"))
        assertNull(ColorSyntaxHelper.parseHexRgb("0xGGGGGG"))
    }

    @Test
    fun parseColorSpec_parsesBiasFormat() {
        val spec = ColorSyntaxHelper.parseColorSpec("0xFF8800-0x102030")
        assertNotNull(spec)
        assertEquals(ParsedRgb(0xFF, 0x88, 0x00), spec!!.color)
        assertEquals(ParsedRgb(0x10, 0x20, 0x30), spec.bias)
    }

    @Test
    fun parseOffsetString_parsesDamohStyleMultiPointSyntax() {
        val pts = ColorSyntaxHelper.parseOffsetString("10|-5|0xFF0000, -12|20|#00FF00-#101010|18,")
        assertNotNull(pts)
        assertEquals(2, pts!!.size)
        assertEquals(10, pts[0].x)
        assertEquals(-5, pts[0].y)
        assertEquals(ParsedRgb(255, 0, 0), pts[0].spec.color)
        assertNull(pts[0].tolerance)

        assertEquals(-12, pts[1].x)
        assertEquals(20, pts[1].y)
        assertEquals(ParsedRgb(0, 255, 0), pts[1].spec.color)
        assertEquals(ParsedRgb(16, 16, 16), pts[1].spec.bias)
        assertEquals(18, pts[1].tolerance)

        assertNull(ColorSyntaxHelper.parseOffsetString("10|20"))
        assertNull(ColorSyntaxHelper.parseOffsetString("10|20|0xFF0000|300"))
    }

    @Test
    fun diffAndSnippetGeneration_workCorrectly() {
        val red = ParsedRgb(255, 0, 0)
        val nearRed = ParsedRgb(245, 10, 5)
        assertEquals(10, ColorSyntaxHelper.maxChannelDiff(red, nearRed))
        assertEquals(15.0, ColorSyntaxHelper.euclideanDiff(red, nearRed), 1e-6)
        assertEquals(1.0 - 10.0 / 255.0, ColorSyntaxHelper.similarity(red, nearRed), 1e-6)

        val snippet = ColorSyntaxHelper.formatMultiColorLuaSnippet(
            listOf(
                Triple(100, 200, ParsedRgb(0x11, 0x22, 0x33)),
                Triple(112, 195, ParsedRgb(0xAA, 0xBB, 0xCC)),
                Triple(90, 210, ParsedRgb(0xFF, 0x00, 0x55)),
            ),
            tolerance = 12,
        )
        assertEquals(
            "local pt = color.find(\"0x112233\", \"12|-5|0xAABBCC,-10|10|0xFF0055\", { tolerance = 12 })",
            snippet,
        )
    }
}
