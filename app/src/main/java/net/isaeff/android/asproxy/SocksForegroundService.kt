package net.isaeff.android.asproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch

/**
 * One foreground service owns one SSH supervisor; that supervisor owns generation-local listeners.
 * Retry runs *inside* this foreground service. No alarms, broadcasts containing secrets,
 * or background-start attempts after connectivity loss.
 */
class SocksForegroundService : Service() {
    companion object {
        const val ACTION_START = "net.isaeff.android.asproxy.action.START_SERVICE"
        const val ACTION_STOP = "net.isaeff.android.asproxy.action.STOP_SERVICE"
        const val ACTION_RESET = "net.isaeff.android.asproxy.action.RESET_ENROLLMENT"
        const val ACTION_BOOT = "net.isaeff.android.asproxy.action.AUTO_CONNECT_ON_BOOT"
        const val ACTION_RESTORE = "net.isaeff.android.asproxy.action.AUTO_RESTORE_AFTER_UPDATE"
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "AAP2ProxyChannel"
        private const val STOP_TIMEOUT_MS = 15_000L
        // Android service lifecycle callbacks run on the main thread.
        private var serviceEpoch = 0L
        private val completionScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var keystoreTunnelManager: KeystoreSshTunnelManager? = null
    private var stopJob: Job? = null
    private var stopStartId = 0
    private var resetPending = false
    private var pendingConnect = false
    private var stopTimedOut = false
    private var disableFailed = false
    private var epoch = 0L
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        epoch = ++serviceEpoch
        LiveTransportDiagnostics.serviceCreated(epoch)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "AAP 2 proxy", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESET || intent?.action == ACTION_STOP) {
            requestStop(startId, intent?.action == ACTION_RESET)
            return START_NOT_STICKY
        }

        if (keystoreTunnelManager != null && stopJob == null) return START_STICKY

        // A startForegroundService() request must be promoted promptly even
        // when the stored profile is absent/corrupt or desired_running is false.
        // STOP/RESET are handled above and do not request a new foreground start.
        try {
            startForeground(NOTIFICATION_ID, createNotification())
        } catch (e: Exception) {
            Log.e("AAP2", "BOOT_FOREGROUND_FAILED " + e.javaClass.simpleName)
            ConnectionIssueStore.report(this, ConnectionIssueStore.Reason.SERVICE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Read only device-protected data until the user has unlocked once.
        val bootProfile = try {
            DirectBootTunnelProfile.load(this)
        } catch (e: Exception) {
            Log.e("AAP2", "BOOT_PROFILE_INVALID " + e.javaClass.simpleName)
            ConnectionIssueStore.report(this, ConnectionIssueStore.Reason.SERVICE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (bootProfile != null) {
            val bootOrRestart = intent == null ||
                intent.action == ACTION_BOOT || intent.action == ACTION_RESTORE
            if (bootOrRestart && !DirectBootTunnelProfile.wantsConnection(this)) {
                stopSelf()
                return START_NOT_STICKY
            }
            // RESET is exclusive: a concurrent Connect cannot re-enable
            // desired_running while credential deletion is pending.
            if (stopJob != null && resetPending) {
                stopStartId = startId
                return START_NOT_STICKY
            }
            if (!bootOrRestart) DirectBootTunnelProfile.setDesiredRunning(this, true)
            if (stopJob != null) {
                pendingConnect = true
                stopStartId = startId
                return START_STICKY
            }
            return startKeystoreTunnel(bootProfile)
        }

        // AAP2 deliberately has no password/TOFU fallback. In particular a
        // stale desired_running flag or legacy credentials must never launch
        // an unaudited SSH connection after boot or an APK update.
        AAPLog.append("No verified enrollment profile; refusing SSH startup")
        stopSelf()
        return START_NOT_STICKY
    }

    private fun startKeystoreTunnel(profile: DirectBootTunnelProfile.Config): Int {
        try {
            val app = applicationContext
            val manager = KeystoreSshTunnelManager(app, profile,
                Aap2Ports.LOCAL_SOCKS5, shouldRun = {
                    DirectBootTunnelProfile.wantsConnection(app)
                })
            // Queue durable issue work on the service lifecycle thread,
            // outside the transport publication/registry locks. A retired
            // manager cannot overwrite the replacement's durable status.
            manager.onProblem = { reason ->
                serviceScope.launch {
                    if (!destroyed && keystoreTunnelManager === manager && stopJob == null)
                        ConnectionIssueStore.report(this@SocksForegroundService, reason)
                }
            }
            manager.onHealthy = {
                serviceScope.launch {
                    if (!destroyed && keystoreTunnelManager === manager && stopJob == null)
                        ConnectionIssueStore.clear(this@SocksForegroundService)
                }
            }
            keystoreTunnelManager = manager
            ConnectionStateHolder.setState(ConnectionState.CONNECTING)
            ConnectionStateHolder.setTrafficBytes(0, 0)
            DiagnosticEvents.event(DiagnosticEvents.Code.SERVICE_START)
            manager.start()
            Log.i("AAP2-P0", "BOOT_TUNNEL_STARTED port=" + profile.remotePort)
            return START_STICKY
        } catch (e: Exception) {
            Log.e("AAP2", "BOOT_TUNNEL_FAILED " + e.javaClass.simpleName)
            ConnectionIssueStore.report(this, ConnectionIssueStore.Reason.SERVICE)
            keystoreTunnelManager?.destroy()
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun requestStop(startId: Int, reset: Boolean) {
        stopStartId = startId
        pendingConnect = false
        var disabled = false
        try {
            // Persist intent before any transport cancellation or deletion.
            if (DirectBootTunnelProfile.hasProfile(this))
                DirectBootTunnelProfile.setDesiredRunning(this, false)
            disabled = true
            disableFailed = false
        } catch (e: Exception) {
            if (reset) EnrollmentReset.failed()
            ConnectionIssueStore.report(this, ConnectionIssueStore.Reason.SERVICE)
            disableFailed = true
            // Still stop the current transport; never delete credentials
            // when durable disable failed.
            resetPending = false
        }
        if (reset) {
            if (stopTimedOut) EnrollmentReset.failed()
            else if (disabled) resetPending = true
        }
        val retirement = keystoreTunnelManager?.destroy()
        ConnectionStateHolder.setState(ConnectionState.DISCONNECTING)
        if (stopJob != null) return
        stopTimedOut = false
        val work = serviceScope.launch(start = CoroutineStart.LAZY) {
            val complete = withTimeoutOrNull(STOP_TIMEOUT_MS) {
                retirement?.join()
                KeystoreSshTunnelManager.withIdleTransport { }
                true
            } == true
            if (!complete) {
                stopTimedOut = true
                ConnectionIssueStore.report(this@SocksForegroundService,
                    ConnectionIssueStore.Reason.CLEANUP_STUCK)
                if (resetPending) {
                    resetPending = false
                    EnrollmentReset.failed()
                }
                // Retain the same retirement. No repeated cancellation
                // workers and no key deletion after a timed-out RESET.
                retirement?.join()
                KeystoreSshTunnelManager.withIdleTransport { }
            }
            keystoreTunnelManager = null
            if (resetPending) {
                try {
                    KeystoreSshTunnelManager.withIdleTransport {
                        check(!DirectBootTunnelProfile.wantsConnection(this@SocksForegroundService))
                        EnrollmentReset.clearLocalCredentials(this@SocksForegroundService)
                    }
                    EnrollmentReset.succeeded()
                    AAPLog.append("Local enrollment reset; old server access requires admin revoke")
                } catch (e: Exception) {
                    EnrollmentReset.failed()
                    Log.e("AAP2-A1", "LOCAL_RESET_FAILED " + e.javaClass.simpleName)
                }
            }
            resetPending = false
            stopTimedOut = false
            stopJob = null
            if (!disableFailed) ConnectionIssueStore.clear(this@SocksForegroundService)
            ConnectionStateHolder.setTrafficBytes(0, 0)
            if (pendingConnect && DirectBootTunnelProfile.wantsConnection(this@SocksForegroundService)) {
                pendingConnect = false
                val profile = runCatching {
                    DirectBootTunnelProfile.load(this@SocksForegroundService)
                }.getOrNull()
                if (profile != null) {
                    startKeystoreTunnel(profile)
                    return@launch
                }
            }
            pendingConnect = false
            ConnectionStateHolder.setState(ConnectionState.DISCONNECTED)
            stopSelfResult(stopStartId)
        }
        stopJob = work
        work.start()
    }

    private fun createNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, SocksForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("AAP 2")
            .setContentText("SSH SOCKS5 tunnel")
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    override fun onDestroy() {
        LiveTransportDiagnostics.serviceDestroyed(epoch)
        destroyed = true
        val retirement = keystoreTunnelManager?.destroy()
        keystoreTunnelManager = null
        if (resetPending) EnrollmentReset.failed()
        serviceScope.cancel()
        // A replacement service may already be requested. Keep retirement
        // owned by the supervisor and fence old UI publication by epoch.
        val retiredEpoch = epoch
        if (retirement != null || stopJob != null) {
            ConnectionStateHolder.setState(ConnectionState.DISCONNECTING)
            completionScope.launch {
                retirement?.join()
                KeystoreSshTunnelManager.withIdleTransport { }
                if (serviceEpoch == retiredEpoch) {
                    ConnectionStateHolder.setState(ConnectionState.DISCONNECTED)
                    ConnectionStateHolder.setTrafficBytes(0, 0)
                }
            }
        } else if (serviceEpoch == retiredEpoch) {
            ConnectionStateHolder.setState(ConnectionState.DISCONNECTED)
            ConnectionStateHolder.setTrafficBytes(0, 0)
        }
        DiagnosticEvents.event(DiagnosticEvents.Code.SERVICE_STOP)
        AAPLog.append("AAP2 proxy stopped")
        super.onDestroy()
    }
}
