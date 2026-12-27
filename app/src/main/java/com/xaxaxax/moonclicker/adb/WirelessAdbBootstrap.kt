package com.xaxaxax.moonclicker.adb

import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

sealed interface WirelessAdbBootstrapResult {
    data class Success(
        val deviceBanner: String,
        val uid: Int,
        val serverPid: Int?,
        val launchOutput: String,
    ) : WirelessAdbBootstrapResult

    data class Failed(val reason: String) : WirelessAdbBootstrapResult
}

/**
 * 无线 ADB 自举命令安全构造器（严格防 Shell 元字符与路径穿越注入）。
 */
object WirelessAdbCommands {
    const val WORK_DIR = "/data/local/tmp/moonclicker"
    const val PID_FILE = "$WORK_DIR/wireless_adb_server.pid"
    const val LOG_FILE = "$WORK_DIR/wireless_adb_server.log"
    const val SERVER_MAIN_CLASS = "com.xaxaxax.moonclicker.adb.WirelessAdbServerMain"
    const val SERVER_NICE_NAME = "moonclicker_adb_server"

    private val SAFE_APK_PATH_REGEX = Regex("^/[A-Za-z0-9_./+\\-~=]+\\.apk$")
    private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9_\\-]{16,128}$")

    fun generateHandshakeToken(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isSafeApkPath(path: String): Boolean {
        if (!SAFE_APK_PATH_REGEX.matches(path)) return false
        return !path.split('/').any { it == ".." }
    }

    fun isSafePackageName(pkg: String): Boolean = SAFE_PACKAGE_REGEX.matches(pkg)

    fun isSafeToken(token: String): Boolean = SAFE_TOKEN_REGEX.matches(token)

    /**
     * 生成通过本机 `adbd`（UID 2000 `shell`）后台拉起 `MoonClickerService` 的 `app_process` 自举命令：
     * - 先对称清理既有旧进程 PID；
     * - 以后台脱壳进程启动 `WirelessAdbServerMain`，不依赖 ADB 长连接。
     */
    fun buildStartCommand(
        apkPath: String,
        appPackage: String,
        token: String,
    ): String {
        require(isSafeApkPath(apkPath)) { "Unsafe APK path for app_process bootstrap: $apkPath" }
        require(isSafePackageName(appPackage)) { "Unsafe package name: $appPackage" }
        require(isSafeToken(token)) { "Unsafe bootstrap token" }

        return buildString {
            append("mkdir -p $WORK_DIR && ")
            append("if [ -f $PID_FILE ]; then kill -TERM \"\$(cat $PID_FILE)\" 2>/dev/null || true; rm -f $PID_FILE; fi; ")
            append("CLASSPATH='$apkPath' nohup app_process /system/bin --nice-name=$SERVER_NICE_NAME ")
            append("$SERVER_MAIN_CLASS $appPackage $token ")
            append(">$LOG_FILE 2>&1 </dev/null & ")
            append("echo \"MC_PID=\$!\"")
        }
    }

    /** 对称停止远端 `app_process` 常驻服务并清理 PID 文件。 */
    fun buildStopCommand(): String =
        "if [ -f $PID_FILE ]; then PID=\$(cat $PID_FILE); kill -TERM \"\$PID\" 2>/dev/null || true; rm -f $PID_FILE; echo \"MC_STOPPED=\$PID\"; else echo \"MC_STOPPED=NONE\"; fi"

    /** 检查远端 `app_process` 常驻服务存活状态。 */
    fun buildStatusCommand(): String =
        "if [ -f $PID_FILE ] && kill -0 \"\$(cat $PID_FILE)\" 2>/dev/null; then echo \"MC_ALIVE=\$(cat $PID_FILE)\"; else echo \"MC_ALIVE=NONE\"; fi"

    fun parseUidFromIdOutput(idOutput: String): Int? =
        Regex("uid=(\\d+)").find(idOutput)?.groupValues?.getOrNull(1)?.toIntOrNull()

    fun parsePidMarker(output: String, marker: String = "MC_PID="): Int? =
        Regex("${Regex.escape(marker)}(\\d+)").find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
}

/**
 * App 侧 Binder 接收器：在自举期间验证恒定时间令牌并安全承接来自 `shell` 进程的 `IMoonClickerService` Binder。
 */
class WirelessAdbBinderReceiver {
    private val lock = Any()
    private val activeToken = AtomicReference<String?>(null)
    private val activeBinder = AtomicReference<IBinder?>(null)
    private var waiter: CompletableDeferred<IBinder?>? = null

    /** 开启一轮新的自举令牌等待。 */
    fun beginHandshake(token: String) {
        require(WirelessAdbCommands.isSafeToken(token)) { "Invalid handshake token" }
        synchronized(lock) {
            waiter?.complete(null)
            activeToken.set(token)
            waiter = CompletableDeferred()
        }
    }

    /** 由 ContentProvider / BroadcastReceiver 入口调用，校验令牌后唤醒等待方。 */
    fun deliverBinder(token: String?, binder: IBinder?): Boolean {
        if (token.isNullOrBlank() || binder == null) return false
        val rejected = synchronized(lock) {
            val expected = activeToken.get() ?: return false
            val matched = MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                token.toByteArray(Charsets.UTF_8),
            )
            if (!matched) {
                true
            } else {
                activeBinder.set(binder)
                waiter?.complete(binder)
                waiter = null
                activeToken.set(null)
                false
            }
        }
        if (rejected) {
            Timber.w("WirelessAdbBinderReceiver rejected mismatched handshake token")
            return false
        }
        return true
    }

    suspend fun awaitBinder(timeoutMs: Long = 8_000L): IBinder? {
        val deferred = synchronized(lock) { waiter } ?: return activeBinder.get()
        var received: IBinder? = null
        try {
            received = withTimeoutOrNull(timeoutMs.coerceIn(100L, MAX_HANDSHAKE_TIMEOUT_MS)) {
                deferred.await()
            }
            return received
        } finally {
            if (received == null) {
                synchronized(lock) {
                    if (waiter === deferred) {
                        waiter = null
                        activeToken.set(null)
                        deferred.complete(null)
                    }
                }
            }
        }
    }

    fun currentBinder(): IBinder? = activeBinder.get()

    /** 对称复位绑定状态与在途等待。 */
    fun reset() {
        synchronized(lock) {
            activeToken.set(null)
            activeBinder.set(null)
            waiter?.complete(null)
            waiter = null
        }
    }

    companion object {
        const val MAX_HANDSHAKE_TIMEOUT_MS = 60_000L
    }
}

/**
 * 无线 ADB 一键自举协调器：连接本机 `adbd`、校验 `shell(2000)`/`root(0)` 权限、拉起/停止 `app_process` 常驻服务。
 */
class WirelessAdbBootstrapper(
    private val keyStore: AdbKeyStore,
    private val clientFactory: (AdbKeyMaterial) -> AdbProtocolClient = { AdbProtocolClient(it) },
) {
    fun connectAndBootstrap(
        host: String,
        port: Int,
        useTls: Boolean,
        apkPath: String,
        appPackage: String,
        token: String,
    ): WirelessAdbBootstrapResult {
        val cleanHost = host.trim()
        if (host.any { it.code < 0x20 } || cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() } || port !in 1..65535) {
            return WirelessAdbBootstrapResult.Failed("无效的无线 ADB 端点：$cleanHost:$port")
        }
        val startCmd = runCatching {
            WirelessAdbCommands.buildStartCommand(apkPath, appPackage, token)
        }.getOrElse {
            return WirelessAdbBootstrapResult.Failed("无效的自举参数：${it.message}")
        }

        val material = runCatching { keyStore.getOrCreate() }
            .onFailure { Timber.w(it, "WirelessAdbBootstrapper keyStore.getOrCreate failed") }
            .getOrElse { return WirelessAdbBootstrapResult.Failed("加载 ADB 密钥失败：${it.message}") }

        return try {
            clientFactory(material).use { client ->
                val banner = client.connect(cleanHost, port, useTls = useTls)
                val idRes = client.execShell("id")
                val uid = WirelessAdbCommands.parseUidFromIdOutput(idRes.output)
                    ?: return WirelessAdbBootstrapResult.Failed("无法识别 ADB 权限 UID：${idRes.output.trim()}")
                if (uid != 2000 && uid != 0) {
                    return WirelessAdbBootstrapResult.Failed("当前 ADB UID=$uid 既非 shell(2000) 也非 root(0)")
                }
                val launchRes = client.execShell(startCmd)
                val pid = WirelessAdbCommands.parsePidMarker(launchRes.output)
                WirelessAdbBootstrapResult.Success(
                    deviceBanner = banner,
                    uid = uid,
                    serverPid = pid,
                    launchOutput = launchRes.output.trim(),
                )
            }
        } catch (t: Throwable) {
            Timber.w(t, "WirelessAdbBootstrapper.connectAndBootstrap(%s:%d) failed", host, port)
            WirelessAdbBootstrapResult.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 对称停止远端 `app_process` 服务。 */
    fun stopRemoteServer(host: String, port: Int, useTls: Boolean): Result<String> {
        val cleanHost = host.trim()
        if (host.any { it.code < 0x20 } || cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() } || port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Invalid wireless ADB endpoint: $cleanHost:$port"))
        }
        val material = runCatching { keyStore.getOrCreate() }
            .onFailure { Timber.w(it, "WirelessAdbBootstrapper keyStore.getOrCreate failed on stop") }
            .getOrElse { return Result.failure(it) }
        return runCatching {
            clientFactory(material).use { client ->
                client.connect(cleanHost, port, useTls = useTls)
                client.execShell(WirelessAdbCommands.buildStopCommand()).output.trim()
            }
        }.onFailure { err ->
            Timber.w(err, "WirelessAdbBootstrapper.stopRemoteServer(%s:%d) failed", host, port)
        }
    }
}
