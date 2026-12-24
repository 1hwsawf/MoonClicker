package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlBridgeTest {

    private class FakeBackend(
        override val selfPackageName: String = "com.xaxaxax.moonclicker",
    ) : AppControlBackend {
        var foreground: ForegroundAppInfo? = ForegroundAppInfo(
            packageName = "com.tencent.tmgp.sgame",
            activityName = "com.tencent.tmgp.sgame.SGameActivity",
            displayId = 2,
            source = "service_tasks",
        )
        val stoppedPackages = mutableListOf<String>()
        val launchedPackages = mutableListOf<Triple<String, Int, Boolean>>()
        val mutedStates = mutableMapOf<String, Boolean>()
        val apps = mutableListOf(
            InstalledAppInfo(
                packageName = "com.tencent.tmgp.sgame",
                name = "王者荣耀",
                versionName = "9.4.1",
                versionCode = 90401L,
                isSystem = false,
                enabled = true,
                firstInstallTime = 1700000000000L,
                lastUpdateTime = 1710000000000L,
            ),
            InstalledAppInfo(
                packageName = "com.android.settings",
                name = "Settings \"Sys\"",
                versionName = "15",
                versionCode = 35L,
                isSystem = true,
                enabled = true,
            ),
            InstalledAppInfo(
                packageName = "com.example.chess",
                name = "天天象棋",
                versionName = "4.2.0",
                versionCode = 420L,
                isSystem = false,
                enabled = true,
            ),
        )

        override fun queryForegroundApp(displayId: Int): ForegroundAppInfo? = foreground

        override fun forceStopPackage(packageName: String): ForceStopResult {
            stoppedPackages += packageName
            return ForceStopResult(ok = true, method = "am_force_stop")
        }

        override fun listInstalledApps(includeSystem: Boolean): List<InstalledAppInfo> =
            if (includeSystem) apps.toList() else apps.filterNot { it.isSystem }

        override fun getAppInfo(packageName: String): InstalledAppInfo? =
            apps.firstOrNull { it.packageName == packageName }

        override fun launchApp(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean {
            launchedPackages += Triple(packageName, displayId, excludeFromRecents)
            return true
        }

        override fun muteApp(packageName: String, muted: Boolean): Boolean {
            mutedStates[packageName] = muted
            return true
        }
    }

    @Test
    fun current_returnsForegroundPackageAndActivity() {
        val backend = FakeBackend()
        val bridge = AppControlBridge(displayId = 2, backend = backend)

        val json = bridge.dispatch("current").decodeToString()
        assertTrue(json.contains("\"ok\":true"))
        assertTrue(json.contains("\"package\":\"com.tencent.tmgp.sgame\""))
        assertTrue(json.contains("\"activity\":\"com.tencent.tmgp.sgame.SGameActivity\""))
        assertTrue(json.contains("\"displayId\":2"))

        backend.foreground = null
        val errJson = bridge.dispatch("current").decodeToString()
        assertTrue(errJson.contains("\"ok\":false"))
    }

    @Test
    fun forceStop_validatesPackageAndBlocksSelfKillAndInjection() {
        val backend = FakeBackend()
        val bridge = AppControlBridge(displayId = 0, backend = backend)

        val okJson = bridge.dispatch("force_stop", "com.example.chess").decodeToString()
        assertTrue(okJson.contains("\"ok\":true"))
        assertEquals(listOf("com.example.chess"), backend.stoppedPackages)

        val selfErr = bridge.dispatch("force_stop", "com.xaxaxax.moonclicker").decodeToString()
        assertTrue(selfErr.contains("\"ok\":false"))
        assertTrue(selfErr.contains("self package"))

        val injErr = bridge.dispatch("force_stop", "com.example.chess; rm -rf /").decodeToString()
        assertTrue(injErr.contains("\"ok\":false"))
        assertTrue(injErr.contains("invalid package name"))
        assertEquals(1, backend.stoppedPackages.size)
    }

    @Test
    fun installed_and_info_filterSystemAndKeywordSafely() {
        val backend = FakeBackend()
        val bridge = AppControlBridge(displayId = 0, backend = backend)

        val userOnly = bridge.dispatch("installed", "false").decodeToString()
        assertTrue(userOnly.contains("\"count\":2"))
        assertFalse(userOnly.contains("com.android.settings"))

        val withSystem = bridge.dispatch("installed", "true").decodeToString()
        assertTrue(withSystem.contains("\"count\":3"))
        assertTrue(withSystem.contains("Settings \\\"Sys\\\""))

        val searchChess = bridge.dispatch("installed", "false", "象棋").decodeToString()
        assertTrue(searchChess.contains("\"count\":1"))
        assertTrue(searchChess.contains("com.example.chess"))

        val isInstalledTrue = bridge.dispatch("is_installed", "com.example.chess").decodeToString()
        assertTrue(isInstalledTrue.contains("\"installed\":true"))
        val isInstalledFalse = bridge.dispatch("is_installed", "com.not.exist").decodeToString()
        assertTrue(isInstalledFalse.contains("\"installed\":false"))

        val infoOk = bridge.dispatch("info", "com.tencent.tmgp.sgame").decodeToString()
        assertTrue(infoOk.contains("\"versionName\":\"9.4.1\""))
        val infoMissing = bridge.dispatch("info", "com.not.exist").decodeToString()
        assertTrue(infoMissing.contains("\"ok\":false"))
    }

    @Test
    fun launch_mute_and_unknownAction_areSymmetric() {
        val backend = FakeBackend()
        val bridge = AppControlBridge(displayId = 3, backend = backend)

        val launchJson = bridge.dispatch("launch", "com.example.chess", "true").decodeToString()
        assertTrue(launchJson.contains("\"ok\":true"))
        assertEquals(listOf(Triple("com.example.chess", 3, true)), backend.launchedPackages)

        val muteJson = bridge.dispatch("mute", "com.example.chess", "true").decodeToString()
        assertTrue(muteJson.contains("\"muted\":true"))
        val unmuteJson = bridge.dispatch("mute", "com.example.chess", "false").decodeToString()
        assertTrue(unmuteJson.contains("\"muted\":false"))
        assertEquals(false, backend.mutedStates["com.example.chess"])

        val unknown = bridge.dispatch("does_not_exist").decodeToString()
        assertTrue(unknown.contains("\"ok\":false"))
    }

    @Test
    fun parseForegroundComponent_supportsMultipleAndroidDumpsysFormats() {
        val win14 = "  mCurrentFocus=Window{a1b2c3 u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}"
        val parsed14 = AppControlBridge.parseForegroundComponent(win14, displayId = 0)
        assertNotNull(parsed14)
        assertEquals("com.tencent.mm", parsed14?.packageName)
        assertEquals("com.tencent.mm.ui.LauncherUI", parsed14?.activityName)

        val actShort = "  topResumedActivity=ActivityRecord{99 u0 com.example.demo/.MainActivity t12}"
        val parsedShort = AppControlBridge.parseForegroundComponent(actShort, displayId = 1)
        assertNotNull(parsedShort)
        assertEquals("com.example.demo", parsedShort?.packageName)
        assertEquals("com.example.demo.MainActivity", parsedShort?.activityName)
        assertEquals(1, parsedShort?.displayId)

        assertNull(AppControlBridge.parseForegroundComponent("mCurrentFocus=null"))
    }
}
