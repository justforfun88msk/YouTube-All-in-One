package ru.charikov.ytmcar.vless

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

object XrayManager {
    private const val TAG = "XrayManager"
    const val SOCKS_PORT = 10808
    const val HTTP_PORT = 10809

    private val startMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var filesDirRef: File? = null

    @Volatile
    var activeProfile: VlessProfile? = null
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    /**
     * Monotonic generation of the native engine. Incremented every time [start] publishes a
     * new child process as running, so a delayed unexpected-exit notification of an older
     * engine can be recognised as stale after a reconnect started a replacement engine.
     */
    private val engineGeneration = AtomicLong(0L)

    fun currentEngineGeneration(): Long = engineGeneration.get()

    /**
     * Invoked (outside [stateLock]) when the native VPN child exits on its own
     * after [start] has already reported success. Deliberate [stop] does not fire this.
     */
    @Volatile
    var onUnexpectedExit: (() -> Unit)? = null

    /**
     * Independent unexpected-exit listeners (e.g. [SystemVpnService], which outlives
     * MainActivity). Unlike [onUnexpectedExit] these are not cleared when an Activity is
     * destroyed, so the system TUN is torn down even if no UI is alive.
     */
    private val unexpectedExitListeners = CopyOnWriteArraySet<() -> Unit>()

    fun addUnexpectedExitListener(listener: () -> Unit) {
        unexpectedExitListeners.add(listener)
    }

    fun removeUnexpectedExitListener(listener: () -> Unit) {
        unexpectedExitListeners.remove(listener)
    }

    internal fun unexpectedExitListenerCount(): Int = unexpectedExitListeners.size

    @Volatile
    var lastError: String? = null
        private set

    /**
     * HTTP CONNECT proxy (127.0.0.1:10809) ensures OkHttp/ExoPlayer send hostnames
     * directly to Xray / AmneziaWG for remote DNS resolution.
     */
    fun httpProxy(): Proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", HTTP_PORT))

    fun socksProxy(): Proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SOCKS_PORT))

    suspend fun start(context: Context, profile: VlessProfile, modeLabel: String = ""): Result<Long> =
        startMutex.withLock {
            withContext(Dispatchers.IO) {
                filesDirRef = context.filesDir
                stop(silent = true)
                lastError = null
                val engineName = if (profile.isAwg()) "AmneziaWG" else "Xray"
                val modeSuffix = if (modeLabel.isNotBlank()) " · режим: " + modeLabel else ""
                VpnLogBuffer.append("▶ Запуск " + profile.protocolBadge() + ": " + profile.name + " (" + profile.address + ":" + profile.port + ")" + modeSuffix)
                try {
                    val pb = if (profile.isAwg()) {
                        val awgBin = File(context.applicationInfo.nativeLibraryDir, "libawg.so")
                        if (!awgBin.exists()) {
                            val msg = "Не найден нативный модуль libawg.so"
                            lastError = msg
                            VpnLogBuffer.append("✖ " + msg)
                            return@withContext Result.failure(IllegalStateException(msg))
                        }
                        val cfgFile = File(context.filesDir, "awg_active.conf")
                        cfgFile.writeText(profile.rawAwgConfig, Charsets.UTF_8)
                        VpnLogBuffer.append("Запуск libawg.so (конфиг " + profile.rawAwgConfig.length + " байт)")
                        ProcessBuilder(
                            awgBin.absolutePath,
                            "-c", cfgFile.absolutePath,
                            "-http", "127.0.0.1:" + HTTP_PORT,
                            "-socks", "127.0.0.1:" + SOCKS_PORT
                        ).directory(context.filesDir).redirectErrorStream(true)
                    } else {
                        val xrayBin = File(context.applicationInfo.nativeLibraryDir, "libxray.so")
                        if (!xrayBin.exists()) {
                            val msg = "Не найден нативный модуль libxray.so"
                            lastError = msg
                            VpnLogBuffer.append("✖ " + msg)
                            return@withContext Result.failure(IllegalStateException(msg))
                        }
                        val cfgFile = File(context.filesDir, "xray_active.json")
                        val json = VlessParser.generateXrayConfig(profile, SOCKS_PORT, HTTP_PORT)
                        cfgFile.writeText(json, Charsets.UTF_8)
                        VpnLogBuffer.append("Запуск libxray.so (VLESS " + profile.summary() + ")")
                        ProcessBuilder(xrayBin.absolutePath, "run", "-c", cfgFile.absolutePath)
                            .directory(context.filesDir)
                            .redirectErrorStream(true)
                    }
                    val proc = pb.start()
                    synchronized(stateLock) {
                        process = proc
                    }

                    var lastOutputLine: String? = null
                    val logThread = Thread({
                        try {
                            proc.inputStream.bufferedReader().forEachLine { line ->
                                val trimmed = line.trim()
                                if (trimmed.isNotEmpty()) {
                                    val redacted = VpnLogBuffer.redact(trimmed)
                                    Log.d(TAG, redacted)
                                    lastOutputLine = redacted
                                    VpnLogBuffer.append(redacted)
                                }
                            }
                        } catch (_: Exception) {}
                        finally {
                            // stdout EOF usually means the child exited; waitFor also covers a
                            // reader failure while the child is still alive, and returns promptly
                            // when stop() destroys it.
                            try {
                                proc.waitFor()
                            } catch (_: Exception) {}
                            if (!proc.isAlive) {
                                val code = try { proc.exitValue() } catch (_: Exception) { -1 }
                                handleProcessExit(proc, code)
                            }
                        }
                    }, "vpn-proc-log")
                    logThread.start()

                    val t0 = System.currentTimeMillis()
                    var ready = false
                    for (attempt in 0 until 45) {
                        if (!proc.isAlive) {
                            try { logThread.join(250) } catch (_: Exception) {}
                            val code = proc.exitValue()
                            val detail = lastOutputLine?.take(140)
                            val msg = if (!detail.isNullOrBlank()) {
                                engineName + " завершился с кодом " + code + ": " + detail
                            } else {
                                engineName + " завершился с кодом " + code
                            }
                            stop(silent = true)
                            lastError = msg
                            VpnLogBuffer.append("✖ " + msg)
                            return@withContext Result.failure(IllegalStateException(msg))
                        }
                        if (isPortOpen("127.0.0.1", HTTP_PORT) && isPortOpen("127.0.0.1", SOCKS_PORT)) {
                            ready = true
                            break
                        }
                        delay(150)
                    }
                    if (!ready) {
                        stop(silent = true)
                        val msg = "Таймаут запуска локального прокси " + profile.protocolBadge()
                        lastError = msg
                        VpnLogBuffer.append("✖ " + msg)
                        return@withContext Result.failure(IllegalStateException(msg))
                    }
                    synchronized(stateLock) {
                        if (process !== proc) {
                            // stop() was called while waiting for readiness
                            try { proc.destroyForcibly() } catch (_: Exception) {}
                            return@withContext Result.failure(IllegalStateException("Запуск VPN был отменён"))
                        }
                        activeProfile = profile
                        isRunning = true
                        engineGeneration.incrementAndGet()
                    }
                    val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1)
                    VpnLogBuffer.append("✓ Прокси 127.0.0.1:" + HTTP_PORT + " / :" + SOCKS_PORT + " готов (" + ms + " мс)")
                    Result.success(ms)
                } catch (e: Exception) {
                    stop(silent = true)
                    val msg = e.message ?: ("Ошибка запуска " + engineName)
                    lastError = msg
                    VpnLogBuffer.append("✖ " + msg)
                    Result.failure(e)
                }
            }
        }

    fun stop(silent: Boolean = false) {
        val wasRunning: Boolean
        synchronized(stateLock) {
            wasRunning = isRunning || process != null
            isRunning = false
            activeProfile = null
            try {
                process?.destroy()
                process?.destroyForcibly()
            } catch (_: Exception) {}
            process = null
            cleanupActiveConfigFiles(filesDirRef)
        }
        if (!silent && wasRunning) {
            VpnLogBuffer.append("■ VPN остановлен")
        }
    }

    /**
     * Reacts to a native child that is no longer the process we should keep.
     * Only the currently tracked process, and only after a successful start ([isRunning]),
     * is treated as an unexpected exit. A deliberate [stop] clears [process] first, and a
     * newer start replaces it, so a stale [exitedProc] is ignored.
     *
     * Startup failures are left to [start]: if the child dies before readiness, [isRunning]
     * is still false and [process] still points at it, so this method does not clear state
     * or notify. If that death is observed after [process] was replaced, it is ignored.
     */
    internal fun handleProcessExit(exitedProc: Process, exitCode: Int) {
        var notify = false
        var exitedGen = 0L
        synchronized(stateLock) {
            if (process !== exitedProc) return
            if (exitedProc.isAlive) return
            if (!isRunning) {
                // Died before start() marked success. Drop the tracked process so the
                // readiness completion cannot publish a dead child as running.
                // Do not notify: start() reports the startup failure itself.
                process = null
                activeProfile = null
                cleanupActiveConfigFiles(filesDirRef)
                return
            }
            isRunning = false
            process = null
            activeProfile = null
            cleanupActiveConfigFiles(filesDirRef)
            exitedGen = engineGeneration.get()
            notify = true
        }
        if (!notify) return
        VpnLogBuffer.append(VpnLogBuffer.redact("VPN процесс завершился неожиданно (код " + exitCode + ")"))
        // A reconnect may have started a replacement engine between releasing stateLock and
        // delivering this notification. Never report the old engine's death in that case:
        // SystemVpnService would otherwise tear down the NEW tunnel.
        if (!isExitStillCurrent(exitedGen)) return
        // Notify every listener independently: one throwing listener (or a cleared
        // Activity callback) must never prevent the others, e.g. SystemVpnService TUN teardown.
        val legacy = onUnexpectedExit
        if (legacy != null) {
            try {
                legacy.invoke()
            } catch (_: Exception) {
            } catch (_: Throwable) {
            }
        }
        for (listener in unexpectedExitListeners) {
            try {
                listener.invoke()
            } catch (_: Exception) {
            } catch (_: Throwable) {
            }
        }
    }

    /** True only if no engine is running now and the generation is still the one that exited. */
    internal fun isExitStillCurrent(exitedGen: Long): Boolean =
        synchronized(stateLock) { !isRunning && engineGeneration.get() == exitedGen }

    internal fun cleanupActiveConfigFiles(dir: File?) {
        if (dir == null) return
        try { File(dir, "awg_active.conf").delete() } catch (_: Exception) {}
        try { File(dir, "xray_active.json").delete() } catch (_: Exception) {}
    }

    private fun isPortOpen(host: String, port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 200)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
