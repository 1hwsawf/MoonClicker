package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ScriptCryptoBridgeTest {

    private val bridge = ScriptCryptoBridge()

    private fun dispatchText(
        action: String,
        arg1: String? = null,
        arg2: String? = null,
        arg3: String? = null,
        arg4: String? = null,
    ): String = String(bridge.dispatch(action, arg1, arg2, arg3, arg4), StandardCharsets.UTF_8)

    @Test
    fun base64StandardAndUrlSafeRoundtrip() {
        val sample = "MoonClicker 自动化🚀+/?="
        val encodedJson = dispatchText("base64_encode", sample)
        assertTrue(encodedJson.contains("\"ok\":true"))
        val encoded = extractStringValue(encodedJson)
        val decodedJson = dispatchText("base64_decode", encoded)
        assertEquals(sample, extractStringValue(decodedJson))

        val urlEncodedJson = dispatchText("base64_encode", "subjects?_d=1&x=>>??", "true")
        val urlEncoded = extractStringValue(urlEncodedJson)
        assertFalse(urlEncoded.contains('+'))
        assertFalse(urlEncoded.contains('/'))
        assertFalse(urlEncoded.contains('='))
        val urlDecoded = extractStringValue(dispatchText("base64_decode", urlEncoded, "true"))
        assertEquals("subjects?_d=1&x=>>??", urlDecoded)
    }

    @Test
    fun base64MalformedInputReturnsStructuredError() {
        val badChar = dispatchText("base64_decode", "abc$")
        assertTrue(badChar.contains("\"ok\":false"))

        val badLength = dispatchText("base64_decode", "a")
        assertTrue(badLength.contains("\"ok\":false"))
    }

    @Test
    fun hexEncodeDecodeSymmetryAndErrorBoundary() {
        val sample = "你好 MoonClicker!"
        val hex = extractStringValue(dispatchText("hex_encode", sample))
        assertEquals(sample, extractStringValue(dispatchText("hex_decode", hex.uppercase())))

        val oddErr = dispatchText("hex_decode", "abc")
        assertTrue(oddErr.contains("\"ok\":false"))

        val invalidErr = dispatchText("hex_decode", "zz")
        assertTrue(invalidErr.contains("\"ok\":false"))
    }

    @Test
    fun urlEncodeDecodeRfc3986RoundtripAndInvalidEscape() {
        val raw = "a b+c/d?k=中文&emoji=🔥~-._"
        val encoded = extractStringValue(dispatchText("url_encode", raw))
        assertTrue(encoded.contains("%20"))
        assertTrue(encoded.contains("%2B"))
        assertTrue(encoded.contains("~-._"))
        assertEquals(raw, extractStringValue(dispatchText("url_decode", encoded)))

        val bad = dispatchText("url_decode", "abc%2")
        assertTrue(bad.contains("\"ok\":false"))
    }

    @Test
    fun digestMatchesRfcTestVectors() {
        assertEquals(
            "900150983cd24fb0d6963f7d28e17f72",
            extractStringValue(dispatchText("md5", "abc")),
        )
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            extractStringValue(dispatchText("sha1", "abc")),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            extractStringValue(dispatchText("sha256", "abc")),
        )
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            extractStringValue(dispatchText("sha512", "abc")),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            extractStringValue(dispatchText("hash", "sha-256", "abc")),
        )
    }

    @Test
    fun hmacMatchesRfcVectorsAndConstantTimeVerify() {
        val key = "key"
        val msg = "The quick brown fox jumps over the lazy dog"
        val expectedSha256 = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"
        val expectedMd5 = "80070713463e7749b90c2dc24911e275"
        val expectedSha1 = "de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9"

        assertEquals(expectedMd5, extractStringValue(dispatchText("hmac_md5", key, msg)))
        assertEquals(expectedSha1, extractStringValue(dispatchText("hmac_sha1", key, msg)))
        assertEquals(expectedSha256, extractStringValue(dispatchText("hmac_sha256", key, msg)))
        assertEquals(expectedSha256, extractStringValue(dispatchText("hmac", "HMAC-SHA256", key, msg)))

        val okVerify = dispatchText("verify_hmac", "sha256", key, msg, expectedSha256.uppercase())
        assertEquals("{\"ok\":true,\"value\":true}", okVerify)

        val badVerify = dispatchText("verify_hmac", "sha256", key, msg, "0".repeat(64))
        assertEquals("{\"ok\":true,\"value\":false}", badVerify)

        assertEquals("{\"ok\":true,\"value\":true}", dispatchText("constant_time_equals", "secret", "secret"))
        assertEquals("{\"ok\":true,\"value\":false}", dispatchText("constant_time_equals", "secret", "Secret"))
    }

    @Test
    fun randomHexUuidAndGuardLimits() {
        val hex = extractStringValue(dispatchText("random_hex", "16"))
        assertEquals(32, hex.length)
        assertTrue(hex.all { it in '0'..'9' || it in 'a'..'f' })

        assertTrue(dispatchText("random_hex", "0").contains("\"ok\":false"))
        assertTrue(dispatchText("random_hex", "2048").contains("\"ok\":false"))

        val uuid = extractStringValue(dispatchText("uuid"))
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(uuid))

        val tightBridge = ScriptCryptoBridge(maxInputBytes = 8)
        val tooLarge = String(tightBridge.dispatch("sha256", "123456789"), StandardCharsets.UTF_8)
        assertTrue(tooLarge.contains("\"ok\":false"))

        assertTrue(dispatchText("unknown_op", "x").contains("\"ok\":false"))
    }

    private fun extractStringValue(json: String): String {
        val prefix = "{\"ok\":true,\"value\":\""
        assertTrue("Expected ok string JSON, got: $json", json.startsWith(prefix) && json.endsWith("\"}"))
        return json.substring(prefix.length, json.length - 2)
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }
}
