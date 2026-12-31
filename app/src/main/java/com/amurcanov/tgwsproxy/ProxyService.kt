package com.amurcanov.tgwsproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration.Companion.milliseconds
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

class ProxyService : Service() {

    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private var profileJob: Job? = null
    @Volatile private var profile = BackgroundProfile()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetwork: Network? = null
    private var lastAvailable: Boolean? = null
    private var wakeStartedAt = 0L
    private var wakeTotalMs = 0L
    private var lastHealthCheckMs = 0L
    private var lastRecoveryMs = 0L
    private var lastCheckpointMs = 0L
    @Volatile private var destroyed = false
    @Volatile private var startInProgress = false
    private var recoveryLoadJob: Job? = null
    private var foregroundActive = false

    @Synchronized private fun syncNetwork() {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val available = manager.activeNetworkInfo?.isConnected == true
        val network = if (Build.VERSION.SDK_INT >= 23) manager.activeNetwork else null
        val changed = lastNetwork != network || lastAvailable != available
        lastNetwork = network
        lastAvailable = available
        if (changed) {
            try { NativeProxy.setNetworkState(available, true) }
            catch (e: Throwable) { Log.w(TAG, "Network state unavailable", e) }
            val caps = if (Build.VERSION.SDK_INT >= 23) manager.getNetworkCapabilities(network) else null
            val transport = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "vpn"
                else -> "unknown"
            }
            LifecycleDiagnostics.event(this, "network_changed available=$available transport=$transport validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}")
            Log.i(TAG, "Network changed: available=$available")
        }
    }
    private fun observeNetwork() {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = syncNetwork()
            override fun onLost(network: Network) = syncNetwork()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = syncNetwork()
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) manager.registerDefaultNetworkCallback(callback)
            else manager.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
            networkCallback = callback
            syncNetwork()
        } catch (e: Exception) { Log.w(TAG, "Network monitoring unavailable", e) }
    }
    private var statsJob: Job? = null
    private var restartJob: Job? = null
    private var lastNotificationContent: String = ""
    private var lastNotificationAtMs: Long = 0L
    private var notificationStartedAtMs: Long = 0L
    @Volatile private var stopInProgress = false
    @Volatile private var taskRemoved = false
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Saved intent extras for restart on kill / onTaskRemoved
    private var lastBindIp: String = "127.0.0.1"
    private var lastPort: Int = 1443
    private var lastIps: String = ""
    private var lastPoolSize: Int = 4
    private var lastCfEnabled: Boolean = true
    private var lastCfPriority: Boolean = true
    private var lastCfDomain: String = ""
    private var lastSecretKey: String = ""

    companion object {
        const val ACTION_START = "com.amurcanov.tgwsproxy.START"
        const val ACTION_STOP = "com.amurcanov.tgwsproxy.STOP"
        const val ACTION_RESTART = "com.amurcanov.tgwsproxy.RESTART"
        const val EXTRA_BIND_IP = "EXTRA_BIND_IP"
        const val EXTRA_PORT = "EXTRA_PORT"
        const val EXTRA_IPS = "EXTRA_IPS"
        const val EXTRA_POOL_SIZE = "EXTRA_POOL_SIZE"
        const val EXTRA_CFPROXY_ENABLED = "EXTRA_CFPROXY_ENABLED"
        const val EXTRA_CFPROXY_PRIORITY = "EXTRA_CFPROXY_PRIORITY"
        const val EXTRA_CFPROXY_DOMAIN = "EXTRA_CFPROXY_DOMAIN"
        const val EXTRA_SECRET_KEY = "EXTRA_SECRET_KEY"
        const val EXTRA_RECOVERY = "EXTRA_RECOVERY"
        
        private const val NOTIFICATION_ID = 101
        const val CHANNEL_ID = "TG_WS_Proxy_Service_v4"
        private const val TAG = "ProxyService"

        // Wakelock refresh interval (25 min, re-acquire before 30-min timeout)
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60 * 1000
        private const val WAKELOCK_REFRESH_MS = 25L * 60 * 1000

        // Stats/notification update interval
        private const val STATS_UPDATE_MS = 3_000L
        private const val NOTIFICATION_MIN_UPDATE_MS = 3_000L
        private const val NATIVE_STOP_WAIT_MS = 3_000L

        // One owner and lock for the native listener across recreated Service instances.
        private val nativeLifecycleLock = Any()
        private var nativeOwner: ProxyService? = null
        @Volatile private var currentService: ProxyService? = null
        private val _serviceAlive = MutableStateFlow(false)
        val serviceAlive: StateFlow<Boolean> = _serviceAlive
        private val _isStarting = MutableStateFlow(false)
        val isStarting: StateFlow<Boolean> = _isStarting
        private val _activeProxyUrl = MutableStateFlow<String?>(null)
        val activeProxyUrl: StateFlow<String?> = _activeProxyUrl
        fun wakeLockHeld(): Boolean = currentService?.wakeLock?.isHeld == true
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning
        private val _isVerifiedRunning = MutableStateFlow(false)
        val isVerifiedRunning: StateFlow<Boolean> = _isVerifiedRunning
    }

    override fun onCreate() {
        super.onCreate()
        currentService = this
        _serviceAlive.value = true
        LifecycleDiagnostics.event(this, "service_created desired=${LifecycleDiagnostics.wanted(this)}")
        createNotificationChannel()
        observeNetwork()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val replay = (flags and (START_FLAG_REDELIVERY or START_FLAG_RETRY)) != 0
        val command = when (intent?.action) {
            ACTION_START -> "start"
            ACTION_STOP -> "stop"
            ACTION_RESTART -> "restart"
            null -> "system_restore"
            else -> "unknown"
        }
        LifecycleDiagnostics.event(this, "service_command=$command replay=$replay")
        when (intent?.action) {
            ACTION_START -> {
                if (stopInProgress || destroyed) return START_NOT_STICKY
                if (_isRunning.value || startInProgress || recoveryLoadJob?.isActive == true || restartJob?.isActive == true) return START_STICKY
                val recovery = replay || intent.getBooleanExtra(EXTRA_RECOVERY, false)
                if (!promoteToForeground()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (recovery) {
                    if (!LifecycleDiagnostics.reserveRecovery(this, "activity_or_redelivery")) {
                        stopSelf(startId)
                        return START_NOT_STICKY
                    }
                } else {
                    LifecycleDiagnostics.setWanted(this, true, "explicit_start")
                    LogManager.clearLogs()
                }
                applyStartIntent(intent, recovery)
            }
            ACTION_STOP -> {
                LifecycleDiagnostics.setWanted(this, false, "manual_stop")
                UpdateInstaller.clearResume(this)
                stopProxy("manual_stop", clearWanted = false)
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                if (!LifecycleDiagnostics.wanted(this)) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (lastSecretKey.isEmpty()) restoreFromSettings("restart_command", startId)
                else restartProxy("manual_restart")
            }
            null -> restoreFromSettings("system_restart", startId)
            else -> {
                if (!_isRunning.value && !startInProgress) stopSelf(startId)
                return if (_isRunning.value || startInProgress) START_STICKY else START_NOT_STICKY
            }
        }
        return if (LifecycleDiagnostics.wanted(this)) START_STICKY else START_NOT_STICKY
    }

    private fun applyStartIntent(intent: Intent, recovery: Boolean) {
        startProxy(
            intent.getStringExtra(EXTRA_BIND_IP) ?: "127.0.0.1",
            intent.getIntExtra(EXTRA_PORT, 1443),
            intent.getStringExtra(EXTRA_IPS) ?: "",
            intent.getIntExtra(EXTRA_POOL_SIZE, 4),
            intent.getBooleanExtra(EXTRA_CFPROXY_ENABLED, true),
            intent.getBooleanExtra(EXTRA_CFPROXY_PRIORITY, true),
            intent.getStringExtra(EXTRA_CFPROXY_DOMAIN) ?: "",
            intent.getStringExtra(EXTRA_SECRET_KEY) ?: "",
            recovery
        )
    }

    private fun promoteToForeground(): Boolean {
        if (foregroundActive) return true
        notificationStartedAtMs = System.currentTimeMillis()
        lastNotificationContent = getString(R.string.notification_starting)
        lastNotificationAtMs = notificationStartedAtMs
        return try {
            val notification = createNotification(lastNotificationContent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundActive = true
            true
        } catch (e: Exception) {
            LifecycleDiagnostics.event(this, "foreground_promotion_failed type=${e.javaClass.simpleName}")
            false
        }
    }

    private fun restoreFromSettings(source: String, startId: Int) {
        if (destroyed || stopInProgress || _isRunning.value || startInProgress || recoveryLoadJob?.isActive == true) return
        if (!LifecycleDiagnostics.reserveRecovery(this, source)) {
            stopSelf(startId)
            return
        }
        _isStarting.value = true
        if (!promoteToForeground()) {
            _isStarting.value = false
            stopSelf(startId)
            return
        }
        recoveryLoadJob = serviceScope.launch(Dispatchers.Main) {
            try {
                val restored = ProxyController.buildStartIntent(this@ProxyService, recovering = true)
                if (destroyed || stopInProgress || !LifecycleDiagnostics.wanted(this@ProxyService)) return@launch
                if (restored == null) {
                    LifecycleDiagnostics.event(this@ProxyService, "restore_settings_invalid")
                    stopProxy("restore_settings_invalid", clearWanted = true)
                } else applyStartIntent(restored, true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LifecycleDiagnostics.event(this@ProxyService, "restore_settings_failed type=${e.javaClass.simpleName}")
                stopProxy("restore_settings_failed", clearWanted = false)
            }
        }
    }

    private fun isPortAvailable(bindIp: String, port: Int): Boolean {
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName(bindIp), port))
                true
            }
        } catch (_: Exception) {
            // (Если надо, то тут может быть IOException или SecurityException) (IOException добавляет новый import так что "_", по-моему, лучше)
            return false
        }
    }


    private fun startProxy(bindIp: String, port: Int, ips: String, poolSize: Int = 4,
                           cfEnabled: Boolean = true, cfPriority: Boolean = true,
                           cfDomain: String = "", secretKey: String = "", recovering: Boolean = false) {
        if (_isRunning.value || startInProgress || stopInProgress || destroyed) return
        if (!LifecycleDiagnostics.wanted(this)) {
            stopProxy("start_cancelled", clearWanted = false)
            return
        }
        if (!ProxySecret.isValid(secretKey) || port !in 1..65535) {
            LifecycleDiagnostics.event(this, "native_start_rejected invalid_configuration")
            stopProxy("invalid_configuration", clearWanted = true)
            return
        }
        startInProgress = true
        _isStarting.value = true
        _isVerifiedRunning.value = false
        _activeProxyUrl.value = null

        lastBindIp = bindIp
        lastPort = port
        lastIps = ips
        lastPoolSize = poolSize
        lastCfEnabled = cfEnabled
        lastCfPriority = cfPriority
        lastCfDomain = cfDomain
        lastSecretKey = secretKey
        if (!promoteToForeground()) {
            startInProgress = false
            _isStarting.value = false
            stopProxy("foreground_promotion_failed", clearWanted = !recovering)
            return
        }
        LifecycleDiagnostics.event(this, "native_start_requested recovery=$recovering")

        Thread({
            var prefix: String? = null
            try {
                val initial = runBlocking { SettingsStore(this@ProxyService).backgroundProfile.first() }.effective()
                val result = synchronized(nativeLifecycleLock) {
                    if (stopInProgress || destroyed || !LifecycleDiagnostics.wanted(this)) return@Thread
                    if (nativeOwner != null && nativeOwner !== this) {
                        NativeProxy.stopProxy()
                        nativeOwner = null
                        LifecycleDiagnostics.event(this, "orphan_native_cleaned")
                    }
                    if (!isPortAvailable(bindIp, port)) {
                        -3
                    } else {
                        NativeProxy.setPoolCheckSeconds(initial.poolCheck)
                        NativeProxy.setPoolSize(poolSize)
                        NativeProxy.setCfProxyCacheDir(cacheDir.absolutePath)
                        NativeProxy.setCfProxyConfig(cfEnabled, cfPriority, cfDomain)
                        val code = NativeProxy.startProxy(bindIp, port, ips, secretKey, 1)
                        if (code == 0) {
                            nativeOwner = this
                            prefix = NativeProxy.getSecretWithPrefix()
                            if (prefix == null || !ProxySecret.matchesNative(secretKey, prefix!!)) -4 else 0
                        } else code
                    }
                }
                serviceScope.launch(Dispatchers.Main) {
                    if (stopInProgress || destroyed) return@launch
                    startInProgress = false
                    if (result == 0 && LifecycleDiagnostics.wanted(this@ProxyService)) {
                        val encodedHost = android.net.Uri.encode(bindIp)
                        _activeProxyUrl.value = "https://t.me/proxy?server=$encodedHost&port=$port&secret=$prefix"
                        updateRunningState(true)
                        _isVerifiedRunning.value = true
                        _isStarting.value = false
                        LifecycleDiagnostics.markReady(this@ProxyService)
                        updateNotification(getString(if (taskRemoved) R.string.alpha_background_active else R.string.notification_running), force = true)
                        Log.i(TAG, "Proxy ready: listening on port $port")
                    } else if (result != 0) {
                        LifecycleDiagnostics.event(this@ProxyService, "native_start_failed code=$result recovery=$recovering")
                        val message = when (result) {
                            -3 -> getString(R.string.port_is_not_available, port)
                            -4 -> getString(R.string.invalid_proxy_secret)
                            else -> getString(R.string.notification_start_error_code, result)
                        }
                        Toast.makeText(this@ProxyService, message, Toast.LENGTH_SHORT).show()
                        updateNotification(message, force = true)
                        stopProxy("native_start_failed", clearWanted = !recovering || result == -4)
                    } else stopProxy("start_cancelled", clearWanted = false)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to start native proxy: ${e.javaClass.simpleName}")
                serviceScope.launch(Dispatchers.Main) {
                    if (stopInProgress || destroyed) return@launch
                    startInProgress = false
                    LifecycleDiagnostics.event(this@ProxyService, "native_start_exception type=${e.javaClass.simpleName}")
                    stopProxy("native_start_exception", clearWanted = !recovering)
                }
            }
        }, "ProxyStart").apply {
            isDaemon = true
            start()
        }

        // Stats updater. Notification updates are throttled so the system keeps
        // a stable foreground entry instead of constantly reordering it.
        profileJob?.cancel()
        profileJob = serviceScope.launch {
            SettingsStore(this@ProxyService).backgroundProfile.collectLatest { saved ->
                profile = saved.effective()
                LifecycleDiagnostics.event(this@ProxyService, "profile=${profile.mode} stats_s=${profile.stats} pool_s=${profile.poolCheck} wake_requested=${profile.keepAwake}")
                NativeProxy.setPoolCheckSeconds(profile.poolCheck)
                releaseWakeLock()
                if (profile.keepAwake) {
                    acquireWakeLock()
                    while (isActive) {
                        delay(WAKELOCK_REFRESH_MS)
                        refreshWakeLock()
                    }
                }
            }
        }
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive) {
                delay(if (BackgroundRuntime.activityVisible) STATS_UPDATE_MS else profile.stats * 1000L)
                if (_isRunning.value && !stopInProgress) {
                    try {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastHealthCheckMs == 0L || now - lastHealthCheckMs >= 60_000L) {
                            lastHealthCheckMs = now
                            if (lastCheckpointMs == 0L || now - lastCheckpointMs >= 300_000L) {
                                lastCheckpointMs = now
                                LifecycleDiagnostics.checkpoint(this@ProxyService)
                            }
                            if (NativeProxy.health() == 0 && (lastRecoveryMs == 0L || now - lastRecoveryMs >= 120_000L) && !stopInProgress) {
                                lastRecoveryMs = now
                                LifecycleDiagnostics.event(this@ProxyService, "native_health_dead")
                                Log.w("TgWsProxy", "[WARN] Native listener stopped; requesting recovery")
                                serviceScope.launch(Dispatchers.Main) { restartProxy("native_health") }
                                continue
                            }
                        }
                        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        if (Build.VERSION.SDK_INT >= 24 && !manager.areNotificationsEnabled()) continue
                        val rawStats = NativeProxy.getStats() ?: continue
                        val upRaw = extractStat(rawStats, "up=")
                        val downRaw = extractStat(rawStats, "down=")
                        val activeConns = extractStat(rawStats, "active=")
                        
                        val totalBytes = parseHumanBytes(upRaw) + parseHumanBytes(downRaw)
                        val active = activeConns.toIntOrNull() ?: 0
                        val text = getString(R.string.notification_traffic, formatBytes(totalBytes), active)
                        updateNotification(text)
                    } catch (e: Exception) {
                        Log.w(TAG, "Stats update failed", e)
                    }
                }
            }
        }
    }

    private fun updateNotification(content: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force) {
            if (taskRemoved && !BackgroundRuntime.activityVisible) return
            if (BackgroundRuntime.activityVisible) taskRemoved = false
            if (content == lastNotificationContent) return
            if (lastNotificationAtMs != 0L && now - lastNotificationAtMs < profile.notification * 1000L) return
        }

        lastNotificationContent = content
        lastNotificationAtMs = now
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(NOTIFICATION_ID, createNotification(content))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification", e)
        }
    }

    private fun restartProxy(source: String) {
        if (stopInProgress || destroyed || startInProgress || restartJob?.isActive == true) return
        if (!LifecycleDiagnostics.wanted(this) || lastPort <= 0 || !ProxySecret.isValid(lastSecretKey)) {
            LifecycleDiagnostics.event(this, "restart_rejected source=$source")
            return
        }
        if (source == "native_health" && !LifecycleDiagnostics.reserveRecovery(this, source)) {
            stopProxy("recovery_limit", clearWanted = false)
            return
        }

        restartJob = serviceScope.launch(Dispatchers.Main) {
            LifecycleDiagnostics.event(this@ProxyService, "restart_begin source=$source")
            _isStarting.value = true
            updateNotification(getString(R.string.notification_restarting), force = true)
            profileJob?.cancel()
            profileJob = null
            statsJob?.cancel()
            statsJob = null
            withContext(Dispatchers.IO) { LifecycleDiagnostics.checkpoint(this@ProxyService) }
            val stopped = requestNativeStop("restart")
            releaseWakeLock()
            updateRunningState(false)
            delay(350.milliseconds)
            if (stopInProgress || destroyed || !LifecycleDiagnostics.wanted(this@ProxyService)) return@launch
            if (!stopped) {
                stopProxy("restart_stop_timeout", clearWanted = false)
                return@launch
            }
            startProxy(lastBindIp, lastPort, lastIps, lastPoolSize, lastCfEnabled, lastCfPriority,
                lastCfDomain, lastSecretKey, recovering = true)
        }
    }

    private fun extractStat(stats: String, key: String): String {
        val idx = stats.indexOf(key)
        if (idx == -1) return "0B"
        val start = idx + key.length
        val end = stats.indexOf(" ", start)
        return if (end == -1) stats.substring(start) else stats.substring(start, end)
    }
    
    private fun parseHumanBytes(s: String): Double {
        val num = s.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: 0.0
        return when {
            s.endsWith("TB") -> num * 1024.0 * 1024 * 1024 * 1024
            s.endsWith("GB") -> num * 1024.0 * 1024 * 1024
            s.endsWith("MB") -> num * 1024.0 * 1024
            s.endsWith("KB") -> num * 1024.0
            else -> num
        }
    }
    
    private fun formatBytes(bytes: Double): String {
        if (bytes < 1024) return "%.0fB".format(bytes)
        if (bytes < 1024 * 1024) return "%.1fKB".format(bytes / 1024)
        if (bytes < 1024 * 1024 * 1024) return "%.1fMB".format(bytes / (1024 * 1024))
        return "%.2fGB".format(bytes / (1024 * 1024 * 1024))
    }

    private fun stopProxy(reason: String, clearWanted: Boolean) {
        if (clearWanted) LifecycleDiagnostics.setWanted(this, false, reason)
        if (stopInProgress || destroyed) return
        stopInProgress = true
        startInProgress = false
        _isStarting.value = false
        LifecycleDiagnostics.event(this, "service_stop_requested reason=$reason desired=${LifecycleDiagnostics.wanted(this)}")
        recoveryLoadJob?.cancel()
        recoveryLoadJob = null
        restartJob?.cancel()
        restartJob = null
        profileJob?.cancel()
        profileJob = null
        statsJob?.cancel()
        statsJob = null
        serviceScope.launch(Dispatchers.Main) {
            updateNotification(getString(R.string.notification_stopping), force = true)
            withContext(Dispatchers.IO) { LifecycleDiagnostics.checkpoint(this@ProxyService) }
            requestNativeStop(reason)
            releaseWakeLock()
            updateRunningState(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        }
    }

    private fun stopOwnedNative(reason: String): Boolean {
        return try {
            synchronized(nativeLifecycleLock) {
                if (nativeOwner === this) {
                    val code = NativeProxy.stopProxy()
                    nativeOwner = null
                    if (code == 0 || code == -1) LifecycleDiagnostics.markStopped(this, reason)
                    else { LifecycleDiagnostics.event(this, "native_stop_code=$code reason=$reason"); return false }
                }
            }
            true
        } catch (e: Throwable) {
            LifecycleDiagnostics.event(this, "native_stop_failed reason=$reason type=${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun requestNativeStop(reason: String): Boolean {
        val completed = CompletableDeferred<Boolean>()
        Thread({
            completed.complete(stopOwnedNative(reason))
        }, "ProxyStop-$reason").apply {
            isDaemon = true
            start()
        }

        val finished = withTimeoutOrNull(NATIVE_STOP_WAIT_MS.milliseconds) { completed.await() }
        if (finished == null) LifecycleDiagnostics.event(this, "native_stop_timeout reason=$reason")
        return finished == true
    }

    /**
     * Called when the user swipes the app from recents.
     * Without this, the service would be killed on many OEM Androids.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        serviceScope.launch(Dispatchers.Main) {
            val keep = try {
                SettingsStore(this@ProxyService).keepAfterTaskRemoved.first()
            } catch (e: Exception) {
                Log.w(TAG, "Could not read background setting", e)
                false
            }
            if (stopInProgress) return@launch
            LifecycleDiagnostics.event(this@ProxyService, "task_removed keep=$keep")
            if (keep) {
                taskRemoved = true
                if (_isRunning.value) updateNotification(getString(R.string.alpha_background_active), force = true)
                Log.i(TAG, "Task removed: keeping proxy service")
            } else {
                UpdateInstaller.clearResume(this@ProxyService)
                stopProxy("task_removed", clearWanted = true)
            }
        }
    }

    @Synchronized private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TgWsProxy::ServiceWakeLock"
            ).apply {
                // Acquire with timeout. System may ignore indefinite wakelocks.
                acquire(WAKELOCK_TIMEOUT_MS)
            }
            wakeStartedAt = android.os.SystemClock.elapsedRealtime()
            LifecycleDiagnostics.event(this, "wakelock_acquired")
            Log.d(TAG, "WakeLock acquired (${WAKELOCK_TIMEOUT_MS / 60000}min)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }
    }

    /**
     * Periodically refresh wakelock to prevent system from expiring it.
     */
    @Synchronized private fun refreshWakeLock() {
        try {
            releaseWakeLock()
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TgWsProxy::ServiceWakeLock"
            ).apply {
                acquire(WAKELOCK_TIMEOUT_MS)
            }
            wakeStartedAt = android.os.SystemClock.elapsedRealtime()
            Log.d(TAG, "WakeLock refreshed")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh WakeLock", e)
        }
    }

    @Synchronized private fun releaseWakeLock() {
        if (wakeStartedAt != 0L) {
            wakeTotalMs += android.os.SystemClock.elapsedRealtime() - wakeStartedAt
            wakeStartedAt = 0L
            LifecycleDiagnostics.event(this, "wakelock_released total_ms=$wakeTotalMs")
            Log.i("TgWsProxy", "WakeLock total ms=$wakeTotalMs")
        }
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock", e)
        }
        wakeLock = null
    }

    private fun updateRunningState(isRunning: Boolean) {
        _isRunning.value = isRunning
        if (!isRunning) {
            _isVerifiedRunning.value = false
            _activeProxyUrl.value = null
        }
        ProxyTileService.requestSync(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val restartIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPendingIntent = PendingIntent.getService(
            this, 2, restartIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telegram WS Proxy")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openPendingIntent) // Tap notification → open app
            .addAction(android.R.drawable.ic_popup_sync, getString(R.string.notification_restart), restartPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notification_disconnect), stopPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setWhen(notificationStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        LifecycleDiagnostics.event(this, "service_destroyed intentional=$stopInProgress desired=${LifecycleDiagnostics.wanted(this)}")
        destroyed = true
        stopInProgress = true
        startInProgress = false
        recoveryLoadJob?.cancel()
        recoveryLoadJob = null
        if (currentService === this) {
            currentService = null
            _serviceAlive.value = false
            _isStarting.value = false
            updateRunningState(false)
        }
        Thread({
            LifecycleDiagnostics.checkpoint(this)
            stopOwnedNative("service_destroyed")
        }, "ProxyDestroyCleanup").apply { isDaemon = true; start() }
        restartJob?.cancel()
        restartJob = null
        profileJob?.cancel()
        profileJob = null
        statsJob?.cancel()
        statsJob = null
        releaseWakeLock()
        networkCallback?.let { try { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        networkCallback = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}
