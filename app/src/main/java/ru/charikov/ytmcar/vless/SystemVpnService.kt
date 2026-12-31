package ru.charikov.ytmcar.vless

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import hev.htproxy.TProxyService
import ru.charikov.ytmcar.R
import java.io.File

class SystemVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null

    /** Guards [tunInterface], [boundEngineGeneration] and [tunnelStartId] across the main and log threads. */
    private val tunnelLock = Any()

    /** [XrayManager.currentEngineGeneration] of the engine this TUN was opened for. */
    @Volatile
    private var boundEngineGeneration: Long = 0L

    /** startId of the ACTION_START that opened the current TUN. */
    private var tunnelStartId: Int = 0

    @Volatile
    private var latestStartId: Int = 0

    /**
     * R4-F1: the service itself listens for an unexpected death of libxray.so / libawg.so.
     * MainActivity may already be destroyed (its callback cleared), but a foreground
     * VpnService keeps running, so it must close its own 0.0.0.0/0 TUN.
     */
    private val xrayExitListener: () -> Unit = {
        // A delayed exit of an OLD engine must not kill a replacement tunnel opened by a reconnect.
        if (shouldTearDownOnExit(XrayManager.isRunning, XrayManager.currentEngineGeneration(), boundEngineGeneration)) {
        Log.w(TAG, "Native VPN process exited unexpectedly; tearing down system TUN")
        try {
            VpnLogBuffer.append("■ Системный VPN остановлен: процесс VPN завершился неожиданно")
        } catch (_: Throwable) {}
            shutdownService(expectedGeneration = boundEngineGeneration)
        }
    }

    private fun registerXrayExitListener() {
        synchronized(tunnelLock) {
            boundEngineGeneration = XrayManager.currentEngineGeneration()
            XrayManager.addUnexpectedExitListener(xrayExitListener)
        }
        // Close the race where the native child died between the ACTION_START check and registration.
        if (!XrayManager.isRunning) {
            shutdownService(expectedGeneration = boundEngineGeneration)
        }
    }

    private fun unregisterXrayExitListener() {
        XrayManager.removeUnexpectedExitListener(xrayExitListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        synchronized(tunnelLock) {
        // Never (re)open a 0.0.0.0/0 TUN that forwards to 127.0.0.1:10808 unless Xray is alive
        // and this is an explicit ACTION_START. A null intent means an OS sticky restart of an
        // orphaned service (e.g. after process death) -> shut down instead of blackholing traffic.
        if (!shouldStartTunnel(intent?.action, XrayManager.isRunning)) {
            if (intent?.action == ACTION_START) {
                // Started via startForegroundService(): must enter foreground before stopping.
                try { startForeground(NOTIF_ID, buildNotification()) } catch (_: Exception) {}
            }
            shutdownService()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification())
        val started = startTunnel()
        if (!started) {
            shutdownService()
            return START_NOT_STICKY
        }
        // Not sticky: Android must never restart this TUN without XrayManager.
        return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        shutdownService()
        super.onRevoke()
    }

    private fun startTunnel(): Boolean {
        stopTunnel()
        try {
            val builder = Builder()
                .setSession("YTM Car VPN")
                .setMtu(8500)
                .addAddress("10.8.0.2", 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")

            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: Exception) {
                Log.w(TAG, "addDisallowedApplication failed: " + e.message)
            }

            val pfd = builder.establish()
            if (pfd == null) {
                Log.w(TAG, "VpnService.Builder.establish() returned null")
                stopTunnel()
                return false
            }
            tunInterface = pfd

            val yaml = "tunnel:\n  mtu: 8500\nsocks5:\n  port: " + XrayManager.SOCKS_PORT +
                "\n  address: '127.0.0.1'\n  udp: 'udp'\nmisc:\n  task-stack-size: 81920\n" +
                "  connect-timeout: 5000\n  read-write-timeout: 60000\n  log-level: warn\n"
            val cfgFile = File(filesDir, "tproxy.yml")
            cfgFile.writeText(yaml, Charsets.UTF_8)

            val ok = TProxyService.TProxyStartService(cfgFile.absolutePath, pfd.fd)
            if (!ok) {
                Log.e(TAG, "TProxyStartService returned false; closing TUN")
                stopTunnel()
                return false
            }
            isSystemVpnActive = true
            synchronized(tunnelLock) { tunnelStartId = latestStartId }
            registerXrayExitListener()
            Log.i(TAG, "System TUN started: true")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start system VPN", e)
            stopTunnel()
            return false
        }
    }

    /**
     * @param expectedGeneration when non-null (exit-listener path), abort if the TUN was
     * re-bound to another engine generation meanwhile.
     */
    private fun shutdownService(expectedGeneration: Long? = null) {
        synchronized(tunnelLock) {
            if (expectedGeneration != null &&
                (boundEngineGeneration != expectedGeneration ||
                    !shouldTearDownOnExit(XrayManager.isRunning, XrayManager.currentEngineGeneration(), expectedGeneration))
            ) {
                return
            }
            val sid = resolveStopStartId(expectedGeneration, tunnelStartId, latestStartId)
            stopTunnel()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {}
            if (sid != 0) {
                stopSelfResult(sid)
            } else {
                stopSelf()
            }
        }
    }

    private fun stopTunnel() {
        unregisterXrayExitListener()
        isSystemVpnActive = false
        tunnelStartId = 0
        try {
            TProxyService.TProxyStopService()
        } catch (_: Exception) {}
        try {
            tunInterface?.close()
        } catch (_: Exception) {}
        tunInterface = null
    }

    override fun onDestroy() {
        synchronized(tunnelLock) {
            stopTunnel()
        }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VLESS VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setContentTitle("YouTube Music Авто")
            .setContentText("Системный VPN (VLESS / AmneziaWG) активен")
            .setSmallIcon(R.drawable.ic_ios_shield)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "SystemVpnService"
        private const val CHANNEL_ID = "ytm_car_vpn"
        private const val NOTIF_ID = 2001
        const val ACTION_START = "ru.charikov.ytmcar.VPN_START"
        const val ACTION_STOP = "ru.charikov.ytmcar.VPN_STOP"

        /**
         * Pure decision: open the system TUN only for an explicit ACTION_START while Xray is running.
         * Null action (OS restart), ACTION_STOP, unknown actions, or a dead Xray -> do not start.
         */
        fun shouldStartTunnel(action: String?, isXrayRunning: Boolean): Boolean =
            action == ACTION_START && isXrayRunning

        /**
         * Pure decision: when Xray failed to start / reachability probe failed, an active system TUN
         * must be torn down so system traffic is not blackholed into a dead local SOCKS port.
         */
        fun shouldStopTunnelOnXrayFailure(isSystemVpnActive: Boolean): Boolean = isSystemVpnActive

        /**
         * Pure decision: an unexpected-exit notification tears the TUN down only if no engine is
         * running and the engine generation is still the one this TUN was bound to.
         */
        fun shouldTearDownOnExit(isXrayRunning: Boolean, currentGen: Long, boundGen: Long): Boolean =
            !isXrayRunning && currentGen == boundGen

        /**
         * Resolves which startId to pass to stopSelfResult():
         * - Unexpected exit (expectedGeneration != null): use tunnelStartId so a newer queued ACTION_START is not killed.
         * - Explicit stop / revoke / failed start (expectedGeneration == null): use latestStartId so ACTION_STOP actually stops the service.
         */
        fun resolveStopStartId(expectedGeneration: Long?, tunnelStartId: Int, latestStartId: Int): Int =
            if (expectedGeneration != null) {
                if (tunnelStartId != 0) tunnelStartId else latestStartId
            } else {
                latestStartId
            }

        @Volatile
        var isSystemVpnActive: Boolean = false
            private set
    }
}
