package com.xaxaxax.moonclicker.adb

import android.os.IBinder
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.script.PersistentLogStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.ServerSocket
import kotlin.concurrent.thread

class WirelessAdbHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun adbKeyStore_sanitizesLabel_rejectsOversizedFile_andValidatesAuthToken() {
        assertEquals(AdbKeyStore.DEFAULT_KEY_LABEL, AdbKeyStore.sanitizeKeyLabel(" \r\n\t\u0000 "))
        assertEquals("moon@dev", AdbKeyStore.sanitizeKeyLabel("moon\r\n@dev \u0007"))
        assertEquals(AdbKeyStore.MAX_KEY_LABEL_LENGTH, AdbKeyStore.sanitizeKeyLabel("a".repeat(300)).length)

        val ksFile = tempFolder.newFile("oversized.p12")
        // Write > 1MB garbage file to simulate corrupted/bloated keystore
        ksFile.outputStream().use { out ->
            val chunk = ByteArray(64 * 1024) { 0x5A }
            repeat(18) { out.write(chunk) }
        }
        assertTrue(ksFile.length() > AdbKeyStore.MAX_KEYSTORE_FILE_BYTES)

        val store = AdbKeyStore(ksFile, keyLabel = "bad\nlabel test")
        val material = store.getOrCreate()
        assertTrue(material.adbPublicKeyLine.endsWith(" badlabeltest"))
        assertTrue(ksFile.length() in 1L..AdbKeyStore.MAX_KEYSTORE_FILE_BYTES)

        try {
            material.signAdbAuthToken(ByteArray(0))
            fail("Expected empty auth token to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            material.signAdbAuthToken(ByteArray(AdbKeyMaterial.MAX_AUTH_TOKEN_BYTES + 1) { 1 })
            fail("Expected oversized auth token to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertEquals(256, material.signAdbAuthToken(ByteArray(20) { 0x11 }).size)
    }

    @Test
    fun adbProtocolClient_rejectsControlChars_capsHandshake_andIgnoresUnrelatedEarlyClse() {
        val ks = AdbKeyStore(tempFolder.newFile("proto.p12"))
        val material = ks.getOrCreate()

        AdbProtocolClient(material).use { client ->
            try {
                client.connect("127.0.0.1\r\n", 5555, useTls = false)
                fail("Expected control-char host to be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Regression test: unrelated A_CLSE(0, 999) before A_OKAY must NOT close our stream
        val server = ServerSocket(0)
        val serverThread = thread(start = true) {
            server.use { ss ->
                ss.accept().use { sock ->
                    val inp = sock.inputStream
                    val out = sock.outputStream
                    val cnxn = AdbMessage.readFrom(inp)
                    assertEquals(AdbMessage.A_CNXN, cnxn.command)
                    out.write(AdbMessage(AdbMessage.A_CNXN, AdbMessage.A_VERSION, 4096, "device::test\u0000".toByteArray()).encode())
                    out.flush()

                    val open = AdbMessage.readFrom(inp)
                    assertEquals(AdbMessage.A_OPEN, open.command)
                    val clientLocalId = open.arg0

                    // Unrelated A_CLSE with arg0=0 and arg1=999 while remoteId is still 0
                    out.write(AdbMessage(AdbMessage.A_CLSE, 0, 999).encode())
                    // Real stream response
                    out.write(AdbMessage(AdbMessage.A_OKAY, 42, clientLocalId).encode())
                    out.write(AdbMessage(AdbMessage.A_WRTE, 42, clientLocalId, "hello-world".toByteArray()).encode())
                    out.flush()
                    // Read client A_OKAY
                    val ack = AdbMessage.readFrom(inp)
                    assertEquals(AdbMessage.A_OKAY, ack.command)
                    out.write(AdbMessage(AdbMessage.A_CLSE, 42, clientLocalId).encode())
                    out.flush()
                }
            }
        }

        AdbProtocolClient(material, connectTimeoutMs = 3_000, readTimeoutMs = 3_000).use { client ->
            val banner = client.connect("127.0.0.1", server.localPort, useTls = false)
            assertEquals("device::test", banner)
            // Duplicate connect while already connected must fail
            try {
                client.connect("127.0.0.1", server.localPort, useTls = false)
                fail("Expected duplicate connect to throw IOException")
            } catch (_: IOException) {
                // expected
            }
            // Oversized shell command must fail fast
            try {
                client.execShell("x".repeat(AdbProtocolClient.MAX_SHELL_COMMAND_BYTES + 10))
                fail("Expected oversized shell command to be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            val result = client.execShell("echo hello")
            assertEquals("hello-world", result.output)
            assertFalse(result.truncated)
        }
        serverThread.join(3_000)
    }

    @Test
    fun adbPairingProtocol_enforcesSpakeSingleUse_andValidatesPacketAndHost() {
        val spake = Ed25519Spake2(Spake2Role.CLIENT)
        val firstMsg = spake.generateMessage("123456".toByteArray())
        assertEquals(32, firstMsg.size)
        try {
            spake.generateMessage("123456".toByteArray())
            fail("Expected second generateMessage call to fail")
        } catch (_: IllegalStateException) {
            // expected
        }

        val serverSpake = Ed25519Spake2(Spake2Role.SERVER)
        val serverMsg = serverSpake.generateMessage("123456".toByteArray())
        val shared = spake.processMessage(serverMsg)
        assertEquals(64, shared.size)
        try {
            spake.processMessage(serverMsg)
            fail("Expected second processMessage call to fail")
        } catch (_: IllegalStateException) {
            // expected
        }

        // Control-char host rejected by AdbPairingClient
        val ks = AdbKeyStore(tempFolder.newFile("pair.p12"))
        val pairClient = AdbPairingClient(ks)
        val failed = pairClient.pair("127.0.0.1\n", 37000, "123456")
        assertTrue(failed is AdbPairingResult.Failed)

        // Malformed SPAKE2 packet size (not 32 bytes) rejected before full handshake
        val badHeader = PairingPacketHeader(
            version = PairingPacketHeader.CURRENT_VERSION,
            type = PairingPacketHeader.TYPE_SPAKE2_MSG,
            payloadSize = 10,
        ).encode()
        val inp = ByteArrayInputStream(badHeader + ByteArray(10))
        val out = ByteArrayOutputStream()
        try {
            AdbPairingClient.executePairingHandshake(
                input = inp,
                output = out,
                passwordBytes = "123456".toByteArray(),
                localPubKeyBytes = "pk\u0000".toByteArray(),
            )
            fail("Expected non-32-byte SPAKE2_MSG payload to throw IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("32"))
        }
    }

    @Test
    fun binderReceiver_clearsTokenOnTimeout_andBootstrapperValidatesHost() = runBlocking {
        val receiver = WirelessAdbBinderReceiver()
        val token = WirelessAdbCommands.generateHandshakeToken()
        receiver.beginHandshake(token)

        // Timeout should invalidate the pending token so late delivery is rejected
        val timedOut = receiver.awaitBinder(timeoutMs = 100L)
        assertNull(timedOut)
        assertFalse(receiver.deliverBinder(token, fakeBinder()))

        val ks = AdbKeyStore(tempFolder.newFile("boot.p12"))
        val bootstrapper = WirelessAdbBootstrapper(ks)
        val badBoot = bootstrapper.connectAndBootstrap(
            host = "127.0.0.1\r\n",
            port = 5555,
            useTls = true,
            apkPath = "/data/app/base.apk",
            appPackage = "com.xaxaxax.moonclicker",
            token = token,
        )
        assertTrue(badBoot is WirelessAdbBootstrapResult.Failed)
        assertTrue(bootstrapper.stopRemoteServer("bad host", 5555, useTls = true).isFailure)
    }

    @Test
    fun channelManager_rejectsInvalidHost_andRecoversStateOnCancellation() = runBlocking {
        val ks = AdbKeyStore(tempFolder.newFile("chan.p12"))
        ks.getOrCreate()
        val manager = WirelessAdbChannelManager(ks)

        val bad = manager.connect(
            apkPath = "/data/app/base.apk",
            appPackage = "com.xaxaxax.moonclicker",
            host = "127.0.0.1\n",
            port = 5555,
        )
        assertTrue(bad is WirelessAdbBootstrapResult.Failed)
        assertEquals(WirelessAdbConnectionStatus.PAIRED_DISCONNECTED, manager.statusFlow.value.status)

        // Start a silent server that never responds so connect() blocks and gets cancelled
        ServerSocket(0).use { silentServer ->
            val job = launch {
                manager.connect(
                    apkPath = "/data/app/base.apk",
                    appPackage = "com.xaxaxax.moonclicker",
                    host = "127.0.0.1",
                    port = silentServer.localPort,
                    useTls = false,
                    binderTimeoutMs = 5_000L,
                )
            }
            // Wait briefly for CONNECTING transition then cancel
            val deadline = System.currentTimeMillis() + 2_000L
            while (manager.statusFlow.value.status != WirelessAdbConnectionStatus.CONNECTING &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(10)
            }
            job.cancel()
            job.join()
            assertEquals(WirelessAdbConnectionStatus.PAIRED_DISCONNECTED, manager.statusFlow.value.status)
        }
    }

    @Test
    fun mdnsRegistry_andPairingCoordinator_enforceCapsPruneAndCancellationRecovery() = runBlocking {
        var nowMs = 1_000L
        val registry = AdbMdnsEndpointRegistry(
            localAddressesProvider = { setOf("127.0.0.1") },
            clockMs = { nowMs },
        )

        // Control chars & whitespace rejected
        assertFalse(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "svc\n", "127.0.0.1", 37000))
        assertFalse(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "svc", "127.0.0.1 evil", 37000))

        // Cap at MAX_TRACKED_ENDPOINTS
        for (i in 1..(AdbMdnsEndpointRegistry.MAX_TRACKED_ENDPOINTS + 10)) {
            nowMs += 10L
            assertTrue(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "svc-$i", "127.0.0.1", 30000 + i))
        }
        assertEquals(AdbMdnsEndpointRegistry.MAX_TRACKED_ENDPOINTS, registry.snapshot().size)

        // Prune stale endpoints
        nowMs += 60_000L
        assertEquals(0, registry.pruneStale(0L))
        val pruned = registry.pruneStale(30_000L)
        assertEquals(AdbMdnsEndpointRegistry.MAX_TRACKED_ENDPOINTS, pruned)
        assertTrue(registry.snapshot().isEmpty())
        assertNull(registry.pairingEndpoint.value)

        // PairingCoordinator reverts phase on CancellationException
        registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "pair-1", "127.0.0.1", 37111)
        val started = CompletableDeferred<Unit>()
        val coordinator = WirelessAdbPairingCoordinator(
            endpointRegistry = registry,
            pairAction = { _, _, _ ->
                started.complete(Unit)
                CompletableDeferred<AdbPairingResult>().await()
            },
            connectAction = { _, _ -> WirelessAdbBootstrapResult.Failed("unused") },
        )
        coordinator.onServiceStarted()
        assertEquals(WirelessAdbPairingPhase.PAIRING_READY, coordinator.uiState.value.phase)

        val pairJob = launch {
            try {
                coordinator.submitPairingCode("123456", hostOverride = "bad\nhost")
            } catch (_: CancellationException) {
                // expected
            }
        }
        started.await()
        assertEquals(WirelessAdbPairingPhase.PAIRING_IN_PROGRESS, coordinator.uiState.value.phase)
        assertEquals("127.0.0.1", coordinator.uiState.value.pairingHost)
        pairJob.cancel()
        pairJob.join()

        assertNotNull(coordinator.uiState.value)
        assertEquals(WirelessAdbPairingPhase.PAIRING_READY, coordinator.uiState.value.phase)
    }

    @Test
    fun pairingCoordinator_serializesConcurrentOperations_andIsolatesProviderAndLogFailures() = runBlocking {
        val registry = AdbMdnsEndpointRegistry(localAddressesProvider = { setOf("127.0.0.1") })
        registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "pair-1", "127.0.0.1", 37111)
        registry.onServiceResolved(AdbMdnsServiceKind.CONNECT, "conn-1", "127.0.0.1", 38222)

        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val pairEntered = CompletableDeferred<Unit>()
        val releasePair = CompletableDeferred<Unit>()

        val failingLogStore = mockk<PersistentLogStore>()
        every { failingLogStore.appendSystem(any(), any(), any(), any()) } throws RuntimeException("disk full")

        val coordinator = WirelessAdbPairingCoordinator(
            endpointRegistry = registry,
            pairAction = { host, port, _ ->
                val active = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, ::maxOf)
                pairEntered.complete(Unit)
                releasePair.await()
                inFlight.decrementAndGet()
                AdbPairingResult.Success(host, port, "peer-1", "fp-1")
            },
            connectAction = { _, _ ->
                val active = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, ::maxOf)
                delay(20)
                inFlight.decrementAndGet()
                WirelessAdbBootstrapResult.Success("device::ok", 2000, 1234, "ok")
            },
            lastEndpointProvider = { throw IllegalStateException("prefs corrupted") },
            persistentLogStore = failingLogStore,
        )

        coordinator.onServiceStarted()
        val pairDeferred = async { coordinator.submitPairingCode("123456") }
        pairEntered.await()
        val reconnectDeferred = async { coordinator.reconnect() }
        delay(30)
        releasePair.complete(Unit)

        val pairState = pairDeferred.await()
        val reconnectState = reconnectDeferred.await()
        assertEquals(1, maxConcurrent.get())
        assertEquals(WirelessAdbPairingPhase.CONNECTED, pairState.phase)
        assertEquals(WirelessAdbPairingPhase.CONNECTED, reconnectState.phase)

        // When no connect endpoint is discovered and lastEndpointProvider throws, reconnect degrades cleanly
        registry.clear()
        val degraded = coordinator.reconnect()
        assertEquals(WirelessAdbPairingPhase.FAILED, degraded.phase)
    }

    @Test
    fun adbKeyStore_hasPersistedKey_rejectsEmptyAndOversizedFiles() {
        val missing = java.io.File(tempFolder.root, "missing.p12")
        assertFalse(AdbKeyStore(missing).hasPersistedKey())

        val empty = tempFolder.newFile("empty.p12")
        assertFalse(AdbKeyStore(empty).hasPersistedKey())

        val oversized = tempFolder.newFile("too_big.p12")
        oversized.outputStream().use { out ->
            val chunk = ByteArray(64 * 1024) { 0x33 }
            repeat(18) { out.write(chunk) }
        }
        assertTrue(oversized.length() > AdbKeyStore.MAX_KEYSTORE_FILE_BYTES)
        assertFalse(AdbKeyStore(oversized).hasPersistedKey())

        val valid = java.io.File(tempFolder.root, "valid.p12")
        val ks = AdbKeyStore(valid)
        ks.getOrCreate()
        assertTrue(ks.hasPersistedKey())
    }

    @Test
    fun wirelessAdbCommands_parsePidMarker_rejectsZeroPid_andAcceptsPositivePid() {
        assertNull(WirelessAdbCommands.parsePidMarker("MC_PID=0"))
        assertEquals(4321, WirelessAdbCommands.parsePidMarker("started\nMC_PID=4321\n"))
    }

    @Test
    fun channelManager_attachServiceBinder_sanitizesHostAndPort() {
        val ks = AdbKeyStore(tempFolder.newFile("attach.p12"))
        ks.getOrCreate()
        val manager = WirelessAdbChannelManager(ks)

        val mockService = mockk<IMoonClickerService>(relaxed = true)
        val mockBinder = mockk<IBinder>(relaxed = true)
        every { mockBinder.isBinderAlive } returns true
        every { mockBinder.queryLocalInterface(any()) } returns mockService
        every { mockService.asBinder() } returns mockBinder

        assertTrue(manager.attachServiceBinder(mockBinder, host = "127.0.0.1", port = 37555))
        assertEquals("127.0.0.1", manager.statusFlow.value.lastHost)
        assertEquals(37555, manager.statusFlow.value.lastPort)

        // Malformed host & out-of-range port should preserve prior valid endpoint instead of overwriting
        assertTrue(manager.attachServiceBinder(mockBinder, host = "bad\r\nhost", port = 70000))
        assertEquals("127.0.0.1", manager.statusFlow.value.lastHost)
        assertEquals(37555, manager.statusFlow.value.lastPort)
    }

    private fun fakeBinder(): IBinder = Proxy.newProxyInstance(
        IBinder::class.java.classLoader,
        arrayOf(IBinder::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "isBinderAlive", "pingBinder" -> true
            else -> null
        }
    } as IBinder
}
