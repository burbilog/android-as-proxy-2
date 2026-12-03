package net.isaeff.android.asproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import net.isaeff.android.asproxy.DiagnosticEvents.Code
import net.isaeff.android.asproxy.DiagnosticEvents.Field
import net.isaeff.android.asproxy.DiagnosticEvents.Key
import net.isaeff.android.asproxy.DiagnosticEvents.Severity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Direct-Boot-safe SSH supervisor. Each attempt owns a new SOCKS server.
 * The process-wide gate remains held until every generation has retired,
 * including when the Android service that started this loop is destroyed.
 */
internal class KeystoreSshTunnelManager(
    context: Context,
    private val profile: DirectBootTunnelProfile.Config,
    private val localPort: Int,
    private val connectSession: (Session) -> Unit = { it.connect(30_000) },
    private val singleAttempt: Boolean = false,
    private val shouldRun: () -> Boolean = { true }
) {
    private val context = context.applicationContext
    var onProblem: ((ConnectionIssueStore.Reason) -> Unit)? = null
    var onHealthy: (() -> Unit)? = null
    var onAttemptFailed: ((SshFailurePolicy.Action, TransportGeneration.Phase, Boolean) -> Unit)? = null
    var onCleanupStuck: ((Long) -> Unit)? = null

    @Volatile private var currentSession: Session? = null
    @Volatile private var lastSnapshot: TransportGeneration.Snapshot? = null
    fun snapshot(): TransportGeneration.Snapshot? = generation?.snapshot() ?: lastSnapshot
    fun isSessionConnected(): Boolean = currentSession?.isConnected == true

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleLock = Any()
    @Volatile private var destroyed = false
    private var job: Job? = null
    @Volatile private var generation: TransportGeneration? = null
    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
    private val networkAvailable = Channel<Unit>(Channel.CONFLATED)
    private var defaultNetwork: Network? = null
    private var observedNetwork = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val affected = synchronized(lifecycleLock) {
                if (destroyed || defaultNetwork == network) return
                val changed = observedNetwork
                observedNetwork = true
                defaultNetwork = network
                networkAvailable.trySend(Unit)
                if (changed) generation?.also {
                    it.requestStop(TransportGeneration.StopReason.NETWORK)
                } else null
            }
            if (affected != null) DiagnosticEvents.event(Code.NETWORK_CHANGED, affected.id)
        }

        override fun onLost(network: Network) {
            val affected = synchronized(lifecycleLock) {
                if (destroyed || defaultNetwork != network) return
                defaultNetwork = null
                generation?.also { it.requestStop(TransportGeneration.StopReason.NETWORK) }
            }
            DiagnosticEvents.event(Code.NETWORK_LOST, affected?.id, Severity.WARN)
        }
    }

    // State publications and lightweight callback dispatch are serialized
    // with destroy. Service callbacks enqueue work; no JSch, socket I/O
    // or waiting occurs here.
    private fun publishWhileRunning(block: () -> Unit): Boolean =
        synchronized(lifecycleLock) {
            if (destroyed) false else {
                block()
                true
            }
        }

    fun start(): Job? {
        val created = synchronized(lifecycleLock) {
            if (destroyed || job != null) return job
            scope.launch(start = CoroutineStart.LAZY) {
                val waitingSince = SystemClock.elapsedRealtime()
                var reportedWaiting = false
                while (!processGate.tryLock()) {
                    if (!reportedWaiting && SystemClock.elapsedRealtime() - waitingSince >= 15_000L) {
                        reportedWaiting = true
                        if (!singleAttempt) publishWhileRunning {
                            ConnectionStateHolder.setState(ConnectionState.RETRYING)
                            onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                        }
                    }
                    delay(500L)
                }
                try {
                    coroutineContext.ensureActive()
                    if (!singleAttempt) {
                        LiveTransportDiagnostics.supervisorStarted()
                        try { runLoop() } finally { LiveTransportDiagnostics.supervisorStopped() }
                    } else runLoop()
                } finally {
                    processGate.unlock()
                }
            }.also { job = it }
        }
        created.invokeOnCompletion { scope.cancel() }
        created.start()
        return created
    }

    private suspend fun runLoop() {
        if (destroyed || !shouldRun()) return
        var registered = false
        if (!singleAttempt) {
            try {
                connectivityManager?.registerDefaultNetworkCallback(networkCallback)
                registered = connectivityManager != null
            } catch (e: RuntimeException) {
                Log.w("AAP2-P0", "BOOT_NETWORK_CALLBACK_UNAVAILABLE " + e.javaClass.simpleName)
            }
        }

        try {
            var identity: AndroidKeystoreIdentity? = null
            var retryMs = 5_000L
            var totalRx = 0L
            var totalTx = 0L
            val retrySequence = SshFailurePolicy.RetrySequence()
            while (!destroyed && shouldRun()) {
                currentCoroutineContext().ensureActive()
                val gen = TransportGeneration(localPort, SystemClock::elapsedRealtimeNanos,
                    onCleanupStuck = { id ->
                        if (singleAttempt) {
                            DiagnosticEvents.event(Code.GENERATION_SHUTDOWN_TIMEOUT, id, Severity.ERROR)
                            onCleanupStuck?.invoke(id)
                        } else {
                            publishWhileRunning {
                                if (generation?.id == id) {
                                    ConnectionStateHolder.setState(ConnectionState.RETRYING)
                                    onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                                }
                            }
                            AAPLog.append("GENERATION_SHUTDOWN_TIMEOUT id=$id")
                        }
                    })
                gen.startWatchdog()
                if (!singleAttempt) LiveTransportDiagnostics.started(gen)
                var next: Session? = null
                var hourlyRetry = false
                var retryAction: SshFailurePolicy.Action? = null
                var pinned: VerifiedSshHostKey.PinnedClient? = null
                var loadingIdentity = identity == null
                try {
                    if (!publishWhileRunning {
                            networkAvailable.tryReceive()
                            generation = gen
                            if (!singleAttempt) ConnectionStateHolder.setState(ConnectionState.CONNECTING)
                        }) break
                    checkLive(gen, TransportGeneration.Phase.STARTING, 75_000L)
                    val sshIdentity = identity ?: AndroidKeystoreIdentity.getExisting(context)
                        .also { identity = it }
                    loadingIdentity = false
                    pinned = VerifiedSshHostKey.pinnedJschWithCheck(
                        profile.host, profile.sshPort, profile.verifiedHostKey)
                    val jsch = pinned.jsch
                    jsch.addIdentity(sshIdentity, null)
                    val attempt = jsch.getSession(profile.username, profile.host, profile.sshPort)
                    next = attempt
                    currentSession = attempt
                    attempt.setSocketFactory(gen.transport)
                    attempt.setThreadFactory(gen.threads)
                    VerifiedSshHostKey.configurePinnedHostKey(attempt, profile.verifiedHostKey)
                    attempt.setConfig("StrictHostKeyChecking", "yes")
                    attempt.setConfig("PreferredAuthentications", "publickey")
                    attempt.setConfig("NumberOfPasswordPrompts", "0")
                    attempt.setServerAliveInterval(15_000)
                    attempt.setServerAliveCountMax(2)
                    ensureLive(gen)
                    val sshStarted = SystemClock.elapsedRealtime()
                    DiagnosticEvents.event(Code.SSH_CONNECT_START, gen.id)
                    connectSession(attempt)
                    ensureLive(gen)
                    gen.setSessionConnected(attempt.isConnected)
                    DiagnosticEvents.event(Code.SSH_CONNECTED, gen.id, Severity.INFO,
                        Field.number(Key.DURATION_MS, SystemClock.elapsedRealtime() - sshStarted))

                    // Each listener is new and the old generation has been
                    // fully retired before this attempt could begin.
                    checkLive(gen, TransportGeneration.Phase.FORWARDING, 15_000L)
                    val forwarded = gen.startProxy()
                    DiagnosticEvents.event(Code.SOCKS_LISTENER_STARTED, gen.id)
                    ensureLive(gen)
                    attempt.setPortForwardingR("127.0.0.1", profile.remotePort,
                        "127.0.0.1", gen.proxy.boundPort, forwarded)
                    ensureLive(gen)
                    val ready = synchronized(lifecycleLock) {
                        !destroyed && generation === gen && shouldRun() && gen.publishReady {
                            if (!singleAttempt) ConnectionStateHolder.setState(ConnectionState.CONNECTED)
                            onHealthy?.invoke()
                        }
                    }
                    if (!ready) throw JSchException("SSH generation retired")
                    retrySequence.reset()
                    Log.i("AAP2-P0", "BOOT_FORWARD_READY 127.0.0.1:" + profile.remotePort)
                    DiagnosticEvents.event(Code.SSH_FORWARD_READY, gen.id)
                    gen.recordSnapshot()
                    retryMs = 5_000L
                    while (!destroyed && shouldRun()) {
                        delay(1000L)
                        ensureLive(gen)
                        if (!attempt.isConnected) {
                            gen.setSessionConnected(false)
                            gen.requestStop(TransportGeneration.StopReason.SSH_LOST)
                            throw JSchException("SSH connection lost")
                        }
                        gen.setSessionConnected(true)
                        if (!singleAttempt) publishWhileRunning {
                            ConnectionStateHolder.setTrafficBytes(totalRx + gen.proxy.bytesFromInternet,
                                totalTx + gen.proxy.bytesToInternet)
                        }
                    }
                } catch (_: CancellationException) {
                    break
                } catch (e: Exception) {
                    if (destroyed || !currentCoroutineContext().isActive) break
                    // Explicit host rejection always takes precedence. A
                    // network/deadline retirement is a transport failure, not
                    // evidence of server rejection or local key corruption.
                    val rejected = pinned?.hostKeyRejected == true
                    val classified = if (!rejected && gen.stopReason != null)
                        SshFailurePolicy.Action.RETRY_NETWORK
                    else SshFailurePolicy.classify(
                        e.javaClass.simpleName, e.message, e is JSchException, rejected)
                    val action = if (singleAttempt) classified else retrySequence.next(classified)
                    retryAction = action
                    val phase = gen.failurePhase
                    val code = when (phase) {
                        TransportGeneration.Phase.READY -> Code.SSH_DISCONNECTED
                        TransportGeneration.Phase.FORWARDING -> Code.SSH_FORWARD_FAILED
                        else -> Code.SSH_CONNECT_FAILED
                    }
                    DiagnosticEvents.event(code, gen.id, Severity.WARN,
                        Field.symbol(Key.PHASE, phase),
                        Field.symbol(Key.FAILURE, DiagnosticEvents.classifyFailure(e)),
                        Field.symbol(Key.RETRY_ACTION, action),
                        Field.number(Key.DURATION_MS, gen.snapshot().ageMs))
                    if (singleAttempt) {
                        // Retry sequencing and durable issue state belong to the parent process.
                        onAttemptFailed?.invoke(classified, phase, loadingIdentity)
                    } else when (action) {
                        SshFailurePolicy.Action.RETRY_HOST_IDENTITY_HOURLY,
                        SshFailurePolicy.Action.RETRY_LOCAL_HOURLY,
                        SshFailurePolicy.Action.RETRY_AUTH_HOURLY -> {
                            val reason = when (action) {
                                SshFailurePolicy.Action.RETRY_HOST_IDENTITY_HOURLY ->
                                    ConnectionIssueStore.Reason.HOST_KEY
                                SshFailurePolicy.Action.RETRY_LOCAL_HOURLY ->
                                    if (loadingIdentity) ConnectionIssueStore.Reason.KEYSTORE
                                    else ConnectionIssueStore.Reason.SERVICE
                                else -> ConnectionIssueStore.Reason.AUTH
                            }
                            if (action == SshFailurePolicy.Action.RETRY_LOCAL_HOURLY) identity = null
                            if (!publishWhileRunning {
                                    onProblem?.invoke(reason)
                                    ConnectionStateHolder.setState(ConnectionState.RETRYING)
                                }) break
                            Log.w("AAP2-SSH", "SSH problem " + reason.name + "; retrying hourly")
                            hourlyRetry = true
                        }
                        SshFailurePolicy.Action.RETRY_NETWORK ->
                            Log.w("AAP2-SSH", "SSH reconnect after " + e.javaClass.simpleName)
                    }
                } finally {
                    // No suspend/cancellable join here: cancellation cannot
                    // bypass ownership retirement or release the process gate.
                    gen.setSessionConnected(false)
                    gen.requestStop(TransportGeneration.StopReason.ATTEMPT_ENDED)
                    if (!singleAttempt) publishWhileRunning {
                        ConnectionStateHolder.setState(ConnectionState.RETRYING)
                    }
                    gen.retire(next, profile.remotePort)
                    lastSnapshot = gen.snapshot()
                    currentSession = null
                    if (!singleAttempt) LiveTransportDiagnostics.retired(gen)
                    totalRx += gen.proxy.bytesFromInternet
                    totalTx += gen.proxy.bytesToInternet
                    synchronized(lifecycleLock) {
                        if (generation === gen) generation = null
                        if (!singleAttempt && !destroyed)
                            ConnectionStateHolder.setTrafficBytes(totalRx, totalTx)
                    }
                }
                if (singleAttempt || destroyed || !shouldRun()) break
                currentCoroutineContext().ensureActive()
                if (hourlyRetry) {
                    // Network notifications never shorten a security retry.
                    DiagnosticEvents.event(Code.SSH_RETRY_SCHEDULED, gen.id, Severity.WARN,
                        Field.number(Key.RETRY_MS, SshFailurePolicy.HOURLY_RETRY_MS))
                    LiveTransportDiagnostics.retryScheduled(retryAction, SshFailurePolicy.HOURLY_RETRY_MS)
                    delay(SshFailurePolicy.HOURLY_RETRY_MS)
                    continue
                }
                DiagnosticEvents.event(Code.SSH_RETRY_SCHEDULED, gen.id, Severity.INFO,
                    Field.number(Key.RETRY_MS, retryMs))
                LiveTransportDiagnostics.retryScheduled(retryAction, retryMs)
                val wokeOnNetwork = withTimeoutOrNull(retryMs) { networkAvailable.receive() } != null
                if (wokeOnNetwork) {
                    retryMs = 5_000L
                    Log.i("AAP2-P0", "BOOT_RETRY_NETWORK_WAKE")
                } else retryMs = (retryMs * 2).coerceAtMost(120_000L)
            }
        } finally {
            if (registered) try {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            } catch (_: RuntimeException) { }
        }
    }

    private suspend fun ensureLive(gen: TransportGeneration) {
        currentCoroutineContext().ensureActive()
        if (destroyed || !shouldRun() || gen.stopReason != null)
            throw JSchException("SSH generation retired")
    }

    private suspend fun checkLive(gen: TransportGeneration, phase: TransportGeneration.Phase, budget: Long) {
        ensureLive(gen)
        if (!gen.enterPhase(phase, budget)) throw JSchException("SSH generation retired")
    }

    /** Non-blocking cancellation signal; the returned job owns real retirement. */
    fun destroy(): Job? = synchronized(lifecycleLock) {
        destroyed = true
        generation?.requestStop(TransportGeneration.StopReason.STOP)
        job?.also { it.cancel() }
    }

    companion object {
        private val processGate = Mutex()

        /** Run only when no old or current supervisor can use the identity. */
        suspend fun <T> withIdleTransport(block: suspend () -> T): T =
            processGate.withLock { block() }
    }
}
