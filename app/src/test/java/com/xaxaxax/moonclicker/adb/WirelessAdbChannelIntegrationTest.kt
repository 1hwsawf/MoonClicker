package com.xaxaxax.moonclicker.adb

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.backend.ChannelProbePort
import com.xaxaxax.moonclicker.backend.ChannelRecoveryAction
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.permission.DevicePowerThermalStatus
import com.xaxaxax.moonclicker.permission.HealthFixAction
import com.xaxaxax.moonclicker.permission.HealthSnapshot
import com.xaxaxax.moonclicker.permission.HealthStatus
import com.xaxaxax.moonclicker.permission.SystemHealthEvaluator
import com.xaxaxax.moonclicker.permission.SystemHealthFormatter
import com.xaxaxax.moonclicker.permission.SystemHealthInput
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicInteger

class WirelessAdbChannelIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun workMode_supportsVirtualDisplay_forShizukuAndWirelessAdbOnly() {
        assertTrue(WorkMode.SHIZUKU.supportsVirtualDisplay)
        assertTrue(WorkMode.WIRELESS_ADB.supportsVirtualDisplay)
        assertFalse(WorkMode.ROOT.supportsVirtualDisplay)
        assertFalse(WorkMode.ACCESSIBILITY.supportsVirtualDisplay)
    }

    @Test
    fun wirelessAdbChannelManager_lifecycle_attach_death_and_disconnect() = runBlocking {
        val keyDir = tempFolder.newFolder("adb_keys")
        val logDir = tempFolder.newFolder("logs")
        val keyStore = AdbKeyStore(File(keyDir, "adb_key.p12"))
        val logStore = PersistentLogStore.forDirectory(logDir)
        val diedCount = AtomicInteger(0)

        val manager = WirelessAdbChannelManager(
            keyStore = keyStore,
            persistentLogStore = logStore,
            onBinderDied = { diedCount.incrementAndGet() },
        )

        // 1. Initial unpaired state
        assertEquals(WirelessAdbConnectionStatus.UNPAIRED, manager.statusFlow.value.status)
        assertFalse(manager.statusFlow.value.paired)
        assertFalse(manager.isHealthy())

        // 2. After generating key pair, refresh transitions to PAIRED_DISCONNECTED
        keyStore.getOrCreate()
        val refreshed = manager.refreshPairingStatus()
        assertEquals(WirelessAdbConnectionStatus.PAIRED_DISCONNECTED, refreshed.status)
        assertTrue(refreshed.paired)
        assertFalse(refreshed.connected)

        // 3. Reject dead binder
        val deadBinder = FakeServiceBinder(alive = false)
        assertFalse(manager.attachServiceBinder(deadBinder, host = "127.0.0.1", port = 37211))
        assertFalse(manager.isHealthy())

        // 4. Attach live binder -> CONNECTED + persisted log
        val liveBinder = FakeServiceBinder(alive = true)
        assertTrue(manager.attachServiceBinder(liveBinder, host = "127.0.0.1", port = 37211))
        assertTrue(manager.isHealthy())
        assertEquals(WirelessAdbConnectionStatus.CONNECTED, manager.statusFlow.value.status)
        assertEquals("127.0.0.1", manager.statusFlow.value.lastHost)
        assertEquals(37211, manager.statusFlow.value.lastPort)
        assertNotNull(manager.serviceFlow.value)
        assertTrue(manager.probeDetail().contains("connected"))

        val logsAfterConnect = logStore.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
        assertTrue(logsAfterConnect.any { it.contains("无线 ADB 常驻服务已连接") })

        // 5. Simulate remote process death -> clears binder, triggers callback, logs death
        liveBinder.simulateDeath()
        assertEquals(1, diedCount.get())
        assertFalse(manager.isHealthy())
        assertNull(manager.serviceFlow.value)
        assertEquals(WirelessAdbConnectionStatus.PAIRED_DISCONNECTED, manager.statusFlow.value.status)
        assertNotNull(manager.statusFlow.value.lastError)

        val logsAfterDeath = logStore.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
        assertTrue(logsAfterDeath.any { it.contains("Binder 断开") })

        // 6. Re-attach and symmetric disconnect
        val liveBinder2 = FakeServiceBinder(alive = true)
        assertTrue(manager.attachServiceBinder(liveBinder2, host = "127.0.0.1", port = 37212))
        assertTrue(manager.isHealthy())
        manager.disconnect(stopRemote = false)
        assertFalse(manager.isHealthy())
        assertNull(manager.serviceFlow.value)
        assertEquals(WirelessAdbConnectionStatus.PAIRED_DISCONNECTED, manager.statusFlow.value.status)
        assertTrue(liveBinder2.unlinked)
    }

    @Test
    fun channelFailoverController_wirelessAdb_failover_detail_and_failback() = runBlocking {
        val logDir = tempFolder.newFolder("failover_logs")
        val logStore = PersistentLogStore.forDirectory(logDir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var wirelessHealthy = false
        val a11yHealthy = true
        var activeMode = WorkMode.WIRELESS_ADB

        assertEquals(
            listOf(WorkMode.WIRELESS_ADB, WorkMode.ROOT, WorkMode.ACCESSIBILITY),
            ChannelFailoverController.fallbackOrderFor(WorkMode.SHIZUKU, WorkMode.SHIZUKU),
        )
        assertEquals(
            listOf(WorkMode.SHIZUKU, WorkMode.ROOT, WorkMode.ACCESSIBILITY),
            ChannelFailoverController.fallbackOrderFor(WorkMode.WIRELESS_ADB, WorkMode.WIRELESS_ADB),
        )

        val port = object : ChannelProbePort {
            override fun currentPreferredMode(): WorkMode = WorkMode.WIRELESS_ADB
            override suspend fun isChannelHealthy(mode: WorkMode): Boolean = when (mode) {
                WorkMode.WIRELESS_ADB -> wirelessHealthy
                WorkMode.ACCESSIBILITY -> a11yHealthy
                else -> false
            }
            override suspend fun reconnectChannel(mode: WorkMode): Boolean = isChannelHealthy(mode)
            override suspend fun activateChannel(mode: WorkMode) {
                activeMode = mode
            }
            override fun channelDetail(mode: WorkMode): String? = when (mode) {
                WorkMode.WIRELESS_ADB -> if (wirelessHealthy) "connected(127.0.0.1:41234)" else "paired_disconnected"
                else -> null
            }
        }

        val controller = ChannelFailoverController(scope = scope, port = port, logStore = logStore)

        // Wireless ADB down -> degrades to ACCESSIBILITY and surfaces channelDetail
        val degradedOutcome = controller.probeAndRecover(trigger = "test_failover", allowFailover = true)
        assertEquals(ChannelRecoveryAction.DEGRADED_FAILOVER, degradedOutcome.action)
        assertEquals(WorkMode.ACCESSIBILITY, degradedOutcome.activeMode)
        assertEquals(WorkMode.ACCESSIBILITY, activeMode)
        assertTrue(controller.stateFlow.value.isDegraded)
        assertEquals(
            "paired_disconnected",
            controller.stateFlow.value.channelStates[WorkMode.WIRELESS_ADB]?.detail,
        )

        // Wireless ADB becomes healthy -> fails back to WIRELESS_ADB
        wirelessHealthy = true
        val failbackOutcome = controller.probeAndRecover(trigger = "test_failback", allowFailover = true)
        assertEquals(ChannelRecoveryAction.FAILBACK_RESTORED, failbackOutcome.action)
        assertEquals(WorkMode.WIRELESS_ADB, failbackOutcome.activeMode)
        assertEquals(WorkMode.WIRELESS_ADB, activeMode)
        assertFalse(controller.stateFlow.value.isDegraded)
        assertEquals(
            "connected(127.0.0.1:41234)",
            controller.stateFlow.value.channelStates[WorkMode.WIRELESS_ADB]?.detail,
        )
    }

    @Test
    fun keepAliveAndSystemHealth_reflectAllWirelessAdbStates() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val power = DevicePowerThermalStatus(
            batteryPercent = 85,
            isCharging = true,
            temperatureC = 33.5,
            protectionEnabled = true,
            lowBatteryThresholdPercent = 15,
            overheatThresholdC = 45,
            autoPausedReason = null,
            lastUpdatedAtMs = 1_000L,
        )

        fun evalFor(wireless: WirelessAdbStatusSnapshot) = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = HealthSnapshot(
                    workMode = WorkMode.WIRELESS_ADB,
                    shizukuStatus = ShizukuConnectionStatus.NOT_RUNNING,
                    rootAvailable = false,
                    accessibilityConnected = false,
                    hasOverlayPermission = true,
                    hasNotificationPermission = true,
                    isIgnoringBatteryOptimizations = true,
                    wirelessAdbStatus = wireless,
                ),
                channelHealth = ChannelFailoverController(
                    scope = scope,
                    port = object : ChannelProbePort {
                        override fun currentPreferredMode() = WorkMode.WIRELESS_ADB
                        override suspend fun isChannelHealthy(mode: WorkMode) = wireless.connected
                        override suspend fun reconnectChannel(mode: WorkMode) = wireless.connected
                        override suspend fun activateChannel(mode: WorkMode) = Unit
                    },
                ).stateFlow.value,
                accessibilityState = AccessibilityHealthState.NOT_ENABLED,
                powerThermal = power,
                collectedAtMs = 2_000L,
            ),
        )

        // 1. UNPAIRED -> MISSING + OPEN_WIRELESS_ADB_GUIDE + cannot execute
        val unpaired = evalFor(WirelessAdbStatusSnapshot(status = WirelessAdbConnectionStatus.UNPAIRED, paired = false, connected = false))
        assertFalse(unpaired.canExecuteScripts)
        assertTrue(unpaired.blockingIssues.any { it.contains("尚未配对") })
        val unpairedItem = unpaired.permissionReport.items.first { it.id == "channel_wireless_adb" }
        assertEquals(HealthStatus.MISSING, unpairedItem.status)
        assertEquals(HealthFixAction.OPEN_WIRELESS_ADB_GUIDE, unpairedItem.fixAction)

        // 2. PAIRED_DISCONNECTED -> WARNING + CONNECT_WIRELESS_ADB + cannot execute
        val pairedDisc = evalFor(
            WirelessAdbStatusSnapshot(
                status = WirelessAdbConnectionStatus.PAIRED_DISCONNECTED,
                paired = true,
                connected = false,
                lastHost = "127.0.0.1",
                lastPort = 39999,
            ),
        )
        assertFalse(pairedDisc.canExecuteScripts)
        assertTrue(pairedDisc.blockingIssues.any { it.contains("已配对但未连接") })
        val pairedItem = pairedDisc.permissionReport.items.first { it.id == "channel_wireless_adb" }
        assertEquals(HealthStatus.WARNING, pairedItem.status)
        assertEquals(HealthFixAction.CONNECT_WIRELESS_ADB, pairedItem.fixAction)

        // 3. CONNECTING -> WARNING + no fixAction
        val connecting = evalFor(
            WirelessAdbStatusSnapshot(
                status = WirelessAdbConnectionStatus.CONNECTING,
                paired = true,
                connected = false,
                lastHost = "127.0.0.1",
                lastPort = 39999,
            ),
        )
        assertFalse(connecting.canExecuteScripts)
        val connectingItem = connecting.permissionReport.items.first { it.id == "channel_wireless_adb" }
        assertEquals(HealthStatus.WARNING, connectingItem.status)
        assertNull(connectingItem.fixAction)

        // 4. CONNECTED -> OK + can execute + text & JSON expose wirelessAdb fields
        val connected = evalFor(
            WirelessAdbStatusSnapshot(
                status = WirelessAdbConnectionStatus.CONNECTED,
                paired = true,
                connected = true,
                lastHost = "127.0.0.1",
                lastPort = 39999,
            ),
        )
        assertTrue(connected.canExecuteScripts)
        assertTrue(connected.blockingIssues.isEmpty())
        val connectedItem = connected.permissionReport.items.first { it.id == "channel_wireless_adb" }
        assertEquals(HealthStatus.OK, connectedItem.status)
        assertNull(connectedItem.fixAction)

        val text = SystemHealthFormatter.formatText(connected)
        assertTrue(text.contains("wirelessAdb=CONNECTED"))
        assertTrue(text.contains("paired=true, connected=true"))

        val json = SystemHealthFormatter.toJson(connected)
        val wirelessJson = json["channels"]!!.jsonObject["wirelessAdb"]!!.jsonObject
        assertEquals("CONNECTED", wirelessJson["status"]!!.jsonPrimitive.content)
        assertTrue(wirelessJson["paired"]!!.jsonPrimitive.boolean)
        assertTrue(wirelessJson["connected"]!!.jsonPrimitive.boolean)
        assertEquals("127.0.0.1", wirelessJson["lastHost"]!!.jsonPrimitive.content)
        assertEquals(39999, wirelessJson["lastPort"]!!.jsonPrimitive.int)
    }

    private class FakeServiceBinder(
        @Volatile private var alive: Boolean,
    ) : IBinder {
        private var deathRecipient: IBinder.DeathRecipient? = null
        var unlinked: Boolean = false
            private set

        fun simulateDeath() {
            alive = false
            deathRecipient?.binderDied()
        }

        override fun getInterfaceDescriptor(): String = IMoonClickerService.DESCRIPTOR
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            deathRecipient = recipient
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (deathRecipient === recipient) {
                deathRecipient = null
                unlinked = true
                return true
            }
            return false
        }
    }
}
