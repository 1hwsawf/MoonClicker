package com.xaxaxax.moonclicker.adb

import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.script.PersistentLogStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbPairingUiAndServiceTest {

    @Test
    fun `WirelessAdbPairingCodeParser parses pure 6-digit code and code-port variants`() {
        assertEquals(ParsedPairingInput("123456", null), WirelessAdbPairingCodeParser.parse("123456"))
        assertEquals(ParsedPairingInput("123456", null), WirelessAdbPairingCodeParser.parse("  123456  "))
        assertEquals(ParsedPairingInput("654321", 37123), WirelessAdbPairingCodeParser.parse("654321:37123"))
        assertEquals(ParsedPairingInput("654321", 37123), WirelessAdbPairingCodeParser.parse("654321：37123"))
        assertEquals(ParsedPairingInput("654321", 37123), WirelessAdbPairingCodeParser.parse("654321 37123"))
        assertEquals(ParsedPairingInput("654321", 37123), WirelessAdbPairingCodeParser.parse("37123:654321"))
        assertEquals(ParsedPairingInput("654321", 37123), WirelessAdbPairingCodeParser.parse("37123 654321"))

        assertNull(WirelessAdbPairingCodeParser.parse(null))
        assertNull(WirelessAdbPairingCodeParser.parse(""))
        assertNull(WirelessAdbPairingCodeParser.parse("12345"))
        assertNull(WirelessAdbPairingCodeParser.parse("1234567"))
        assertNull(WirelessAdbPairingCodeParser.parse("abcdef"))
        assertNull(WirelessAdbPairingCodeParser.parse("123456:0"))
        assertNull(WirelessAdbPairingCodeParser.parse("123456:70000"))
        assertNull(WirelessAdbPairingCodeParser.parse("123456\n"))
    }

    @Test
    fun `WirelessAdbOemGuideCatalog resolves Xiaomi OPPO vivo and generic guides`() {
        val mi = WirelessAdbOemGuideCatalog.forDevice(manufacturer = "Xiaomi", brand = "Redmi")
        assertEquals("xiaomi", mi.id)
        assertTrue(mi.criticalSwitchTitle.contains("USB 调试（安全设置）"))

        val oppo = WirelessAdbOemGuideCatalog.forDevice(manufacturer = "OnePlus", brand = "OnePlus")
        assertEquals("oppo", oppo.id)
        assertTrue(oppo.criticalSwitchTitle.contains("禁止权限监控"))

        val vivo = WirelessAdbOemGuideCatalog.forDevice(manufacturer = "vivo", brand = "iQOO")
        assertEquals("vivo", vivo.id)
        assertTrue(vivo.criticalSwitchTitle.contains("USB 模拟点击"))

        val generic = WirelessAdbOemGuideCatalog.forDevice(manufacturer = "Google", brand = "google")
        assertEquals("generic", generic.id)
        assertEquals(4, WirelessAdbOemGuideCatalog.ALL.size)
    }

    @Test
    fun `WirelessAdbPairingCoordinator handles mDNS discovery, pairing, auto-connect, failure and symmetric stop`() = runBlocking {
        val logDir = Files.createTempDirectory("wireless_adb_pair_logs").toFile()
        try {
            val logStore = PersistentLogStore.forDirectory(logDir)
            val registry = AdbMdnsEndpointRegistry(localAddressesProvider = { setOf("127.0.0.1") })
            var pairedTriple: Triple<String, Int, String>? = null
            var connectedPair: Pair<String, Int>? = null
            var shouldFailPair = false

            val coordinator = WirelessAdbPairingCoordinator(
                endpointRegistry = registry,
                pairAction = { host, port, code ->
                    pairedTriple = Triple(host, port, code)
                    if (shouldFailPair) AdbPairingResult.Failed("wrong code")
                    else AdbPairingResult.Success(host, port, "adb-test", "fp-test")
                },
                connectAction = { host, port ->
                    connectedPair = host to port
                    WirelessAdbBootstrapResult.Success("device::", 2000, 12345, "started")
                },
                lastEndpointProvider = { "127.0.0.1" to 44555 },
                persistentLogStore = logStore,
            )

            coordinator.onServiceStarted()
            assertEquals(WirelessAdbPairingPhase.SEARCHING, coordinator.uiState.value.phase)
            assertTrue(coordinator.uiState.value.isServiceActive)

            // Discover pairing and connect endpoints
            assertTrue(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "pair-svc", "127.0.0.1", 37111))
            assertTrue(registry.onServiceResolved(AdbMdnsServiceKind.CONNECT, "conn-svc", "127.0.0.1", 41222))
            coordinator.refreshEndpoints(serviceActive = true)
            assertEquals(WirelessAdbPairingPhase.PAIRING_READY, coordinator.uiState.value.phase)
            assertEquals(37111, coordinator.uiState.value.pairingPort)
            assertEquals(41222, coordinator.uiState.value.connectPort)

            // Invalid code -> FAILED
            val badState = coordinator.submitPairingCode("abc")
            assertEquals(WirelessAdbPairingPhase.FAILED, badState.phase)

            // Pair failure -> FAILED + logged
            shouldFailPair = true
            val failState = coordinator.submitPairingCode("123456")
            assertEquals(WirelessAdbPairingPhase.FAILED, failState.phase)
            assertEquals(Triple("127.0.0.1", 37111, "123456"), pairedTriple)

            // Pair success -> automatically connects to discovered connect endpoint (41222)
            shouldFailPair = false
            val okState = coordinator.submitPairingCode("654321")
            assertEquals(WirelessAdbPairingPhase.CONNECTED, okState.phase)
            assertEquals(Triple("127.0.0.1", 37111, "654321"), pairedTriple)
            assertEquals("127.0.0.1" to 41222, connectedPair)

            // Symmetric stop clears registry and resets to IDLE
            coordinator.onServiceStopped()
            assertEquals(WirelessAdbPairingPhase.IDLE, coordinator.uiState.value.phase)
            assertFalse(coordinator.uiState.value.isServiceActive)
            assertNull(registry.pairingEndpoint.value)

            // Post-reboot one-tap reconnect falls back to lastEndpointProvider when mDNS empty
            val reconnectState = coordinator.reconnect()
            assertEquals(WirelessAdbPairingPhase.CONNECTED, reconnectState.phase)
            assertEquals("127.0.0.1" to 44555, connectedPair)

            val logs = logStore.readLines(ChannelFailoverController.CHANNEL_LOG_ID, limit = 50).joinToString("\n")
            assertTrue(logs.contains("WIRELESS_ADB_PAIR"))
            assertTrue(logs.contains("无线 ADB 配对成功"))
            assertTrue(logs.contains("无线 ADB 免重配重连成功"))
        } finally {
            logDir.deleteRecursively()
        }
    }

    @Test
    fun `WirelessAdbChannelManager pair validates inputs and logs failure`() = runBlocking {
        val dir = Files.createTempDirectory("wireless_adb_mgr_pair").toFile()
        try {
            val logStore = PersistentLogStore.forDirectory(File(dir, "logs"))
            val keyStore = AdbKeyStore(File(dir, "adb_key.p12"))
            val manager = WirelessAdbChannelManager(keyStore = keyStore, persistentLogStore = logStore)

            val result = manager.pair(host = "127.0.0.1", port = 37000, pairingCode = "bad")
            assertTrue(result is AdbPairingResult.Failed)
            assertNotNull((result as AdbPairingResult.Failed).reason)

            val logs = logStore.readLines(ChannelFailoverController.CHANNEL_LOG_ID, limit = 20).joinToString("\n")
            assertTrue(logs.contains("无线 ADB 密钥配对失败"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
