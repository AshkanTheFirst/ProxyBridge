package com.proxybridge.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.proxybridge.app.MainActivity
import com.proxybridge.app.R
import com.proxybridge.app.proxy.HttpProxyServer
import com.proxybridge.app.proxy.NetworkUtils
import com.proxybridge.app.proxy.ProxyStats
import com.proxybridge.app.proxy.Socks5ProxyServer
import com.proxybridge.app.proxy.UpstreamConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ProxyState(
    val isRunning: Boolean = false,
    val httpEnabled: Boolean = true,
    val socksEnabled: Boolean = true,
    val httpPort: Int = 8080,
    val socksPort: Int = 1080,
    val upstreamEnabled: Boolean = false,
    val upstreamPort: Int = 10810,
    val hostIp: String = "192.168.43.1",
    val activeConnections: Int = 0,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val errorMessage: String? = null
)

class ProxyForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stats = ProxyStats()

    private var httpServer: HttpProxyServer? = null
    private var socksServer: Socks5ProxyServer? = null
    private var statsJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var currentHostIp: String = "192.168.43.1"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxyAndService()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val httpEnabled = intent.getBooleanExtra(EXTRA_HTTP_ENABLED, true)
                val socksEnabled = intent.getBooleanExtra(EXTRA_SOCKS_ENABLED, true)
                val httpPort = intent.getIntExtra(EXTRA_HTTP_PORT, 8080)
                val socksPort = intent.getIntExtra(EXTRA_SOCKS_PORT, 1080)
                val upstreamEnabled = intent.getBooleanExtra(EXTRA_UPSTREAM_ENABLED, false)
                val upstreamPort = intent.getIntExtra(EXTRA_UPSTREAM_PORT, 10810)
                val hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
                    .ifBlank { NetworkUtils.getLocalIpCandidates().firstOrNull()?.ip ?: "192.168.43.1" }

                startProxyServers(httpEnabled, socksEnabled, httpPort, socksPort, upstreamEnabled, upstreamPort, hostIp)
            }
        }
        return START_STICKY
    }

    private fun startProxyServers(
        httpEnabled: Boolean,
        socksEnabled: Boolean,
        httpPort: Int,
        socksPort: Int,
        upstreamEnabled: Boolean,
        upstreamPort: Int,
        hostIp: String
    ) {
        stopServersOnly()
        stats.reset()
        currentHostIp = hostIp

        if (!httpEnabled && !socksEnabled) {
            emitError("حداقل یکی از سرویس‌های HTTP یا SOCKS5 باید فعال باشد.")
            stopSelf()
            return
        }

        if (httpEnabled && socksEnabled && httpPort == socksPort) {
            emitError("پورت HTTP و SOCKS5 نباید یکسان باشند.")
            stopSelf()
            return
        }

        val upstreamConfig = UpstreamConfig(
            enabled = upstreamEnabled,
            host = "127.0.0.1",
            port = upstreamPort
        )
        val logger: (String) -> Unit = { msg -> Log.i("ProxyBridge", msg) }

        // Enter foreground immediately so Android 8+ never throws ForegroundServiceDidNotStartInTimeException.
        startInForegroundCompat(buildNotification(hostIp, httpEnabled, httpPort, socksEnabled, socksPort, 0, 0L, 0L))

        try {
            if (httpEnabled) {
                val server = HttpProxyServer(
                    port = httpPort,
                    pacHostProvider = { currentHostIp },
                    stats = stats,
                    upstreamConfig = upstreamConfig,
                    onLog = logger
                )
                server.start()
                httpServer = server
            }

            if (socksEnabled) {
                val server = Socks5ProxyServer(
                    port = socksPort,
                    stats = stats,
                    upstreamConfig = upstreamConfig,
                    onLog = logger
                )
                server.start()
                socksServer = server
            }

            acquireLocks()
            logger("Proxy started ip=$hostIp http=$httpEnabled:$httpPort socks=$socksEnabled:$socksPort upstream=$upstreamEnabled:$upstreamPort")

            _state.value = ProxyState(
                isRunning = true,
                httpEnabled = httpEnabled,
                socksEnabled = socksEnabled,
                httpPort = httpServer?.actualPort ?: httpPort,
                socksPort = socksServer?.actualPort ?: socksPort,
                upstreamEnabled = upstreamEnabled,
                upstreamPort = upstreamPort,
                hostIp = hostIp,
                activeConnections = 0,
                bytesSent = 0L,
                bytesReceived = 0L,
                errorMessage = null
            )

            startStatsTicker(httpEnabled, socksEnabled)
        } catch (e: Exception) {
            stopServersOnly()
            releaseLocks()
            val detail = e.localizedMessage ?: "خطای ناشناخته"
            emitError("خطا در راه‌اندازی پروکسی: $detail\n(ممکن است پورت انتخاب‌شده اشغال باشد)")
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun startStatsTicker(httpEnabled: Boolean, socksEnabled: Boolean) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            var tick = 0
            while (isActive) {
                delay(1000L)
                tick++
                val active = stats.activeConnections.get()
                val sent = stats.bytesSent.get()
                val received = stats.bytesReceived.get()
                val httpPort = httpServer?.actualPort ?: _state.value.httpPort
                val socksPort = socksServer?.actualPort ?: _state.value.socksPort

                _state.value = _state.value.copy(
                    isRunning = true,
                    httpEnabled = httpEnabled,
                    socksEnabled = socksEnabled,
                    httpPort = httpPort,
                    socksPort = socksPort,
                    hostIp = currentHostIp,
                    activeConnections = active,
                    bytesSent = sent,
                    bytesReceived = received,
                    errorMessage = null
                )

                if (tick % 2 == 0) {
                    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    manager?.notify(
                        NOTIFICATION_ID,
                        buildNotification(
                            currentHostIp,
                            httpEnabled,
                            httpPort,
                            socksEnabled,
                            socksPort,
                            active,
                            sent,
                            received
                        )
                    )
                }
            }
        }
    }

    private fun stopProxyAndService() {
        stopServersOnly()
        releaseLocks()
        _state.value = _state.value.copy(
            isRunning = false,
            activeConnections = 0
        )
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopServersOnly() {
        statsJob?.cancel()
        statsJob = null
        httpServer?.stop()
        httpServer = null
        socksServer?.stop()
        socksServer = null
    }

    private fun emitError(message: String) {
        _state.value = _state.value.copy(
            isRunning = false,
            activeConnections = 0,
            errorMessage = message
        )
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProxyBridge::ProxyWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
            // Best-effort wake lock.
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "ProxyBridge::WifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
            // Best-effort wifi lock.
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
            // Ignore.
        }
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
            // Ignore.
        }
        wifiLock = null
    }

    private fun startInForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        hostIp: String,
        httpEnabled: Boolean,
        httpPort: Int,
        socksEnabled: Boolean,
        socksPort: Int,
        activeConnections: Int,
        sent: Long,
        received: Long
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val immutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag
        )

        val stopIntent = Intent(this, ProxyForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag
        )

        val portsText = buildList {
            if (httpEnabled) add("HTTP:$httpPort")
            if (socksEnabled) add("SOCKS5:$socksPort")
        }.joinToString(" | ")

        val trafficText = if (sent > 0 || received > 0) {
            " • ↑${ProxyStats.formatBytes(sent)} ↓${ProxyStats.formatBytes(received)}"
        } else {
            ""
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_proxy)
            .setContentTitle("ProxyBridge فعال است ($hostIp)")
            .setContentText("$portsText • اتصال: $activeConnections$trafficText")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPending)
            .addAction(0, getString(R.string.action_stop), stopPending)
            .build()
    }

    override fun onDestroy() {
        stopServersOnly()
        releaseLocks()
        _state.value = _state.value.copy(
            isRunning = false,
            activeConnections = 0
        )
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.proxybridge.app.action.START"
        const val ACTION_STOP = "com.proxybridge.app.action.STOP"

        const val EXTRA_HTTP_ENABLED = "extra_http_enabled"
        const val EXTRA_SOCKS_ENABLED = "extra_socks_enabled"
        const val EXTRA_HTTP_PORT = "extra_http_port"
        const val EXTRA_SOCKS_PORT = "extra_socks_port"
        const val EXTRA_UPSTREAM_ENABLED = "extra_upstream_enabled"
        const val EXTRA_UPSTREAM_PORT = "extra_upstream_port"
        const val EXTRA_HOST_IP = "extra_host_ip"

        private const val CHANNEL_ID = "proxybridge_service_channel"
        private const val NOTIFICATION_ID = 1001

        private val _state = MutableStateFlow(ProxyState())
        val state: StateFlow<ProxyState> = _state.asStateFlow()

        fun clearError() {
            _state.value = _state.value.copy(errorMessage = null)
        }
    }
}
