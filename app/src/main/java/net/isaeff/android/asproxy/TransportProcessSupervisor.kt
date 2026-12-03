package net.isaeff.android.asproxy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.HandlerThread
import android.os.Process
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * Main-process owner of one disposable :transport process at a time.
 *
 * This class owns desired-running, network-change handling, retry classification,
 * user-visible state and the process gate. It never creates a JSch Session or
 * owns a SOCKS socket. A new attempt is not started until Binder death for every
 * observed child instance has been confirmed and Android's automatic rebind
 * window has been drained.
 */
internal class TransportProcessSupervisor(
    context: Context,
    private val profile: DirectBootTunnelProfile.Config,
    private val localPort: Int,
    private val shouldRun: () -> Boolean = { true }
) {
    private val context = context.applicationContext
    var onProblem: ((ConnectionIssueStore.Reason) -> Unit)? = null
    var onHealthy: (() -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val parentInstanceId = UUID.randomUUID().toString()
    private val lifecycleLock = Any()
    @Volatile private var destroyed = false
    private var job: Job? = null
    @Volatile private var activeAttempt: ChildAttempt? = null
    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
    private val networkAvailable = Channel<Unit>(Channel.CONFLATED)
    private val destroySignal = Channel<Unit>(Channel.CONFLATED)
    private var defaultNetwork: Network? = null
    private var observedNetwork = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val result = synchronized(lifecycleLock) {
                if (destroyed || defaultNetwork == network) return
                // A null initial default network is not a handover unless an
                // SSH attempt has already started without connectivity.
                val changed = observedNetwork || activeAttempt != null
                observedNetwork = true
                defaultNetwork = network
                networkAvailable.trySend(Unit)
                changed to if (changed) activeAttempt else null
            }
            if (result.first) {
                DiagnosticEvents.event(DiagnosticEvents.Code.NETWORK_CHANGED,
                    generationSequence.get())
            }
            result.second?.requestStop(StopReason.NETWORK)
        }

        override fun onLost(network: Network) {
            val affected = synchronized(lifecycleLock) {
                if (destroyed || defaultNetwork != network) return
                defaultNetwork = null
                activeAttempt
            }
            DiagnosticEvents.event(DiagnosticEvents.Code.NETWORK_LOST,
                generationSequence.get(), DiagnosticEvents.Severity.WARN)
            affected?.requestStop(StopReason.NETWORK)
        }
    }

    fun start(): Job? {
        val created = synchronized(lifecycleLock) {
            if (destroyed || job != null) return job
            scope.launch(start = CoroutineStart.LAZY) {
                val waitingSince = SystemClock.elapsedRealtime()
                var reportedWaiting = false
                while (!processGate.tryLock()) {
                    if (destroyed || !shouldRun()) return@launch
                    if (!reportedWaiting &&
                        SystemClock.elapsedRealtime() - waitingSince >= 15_000L) {
                        reportedWaiting = true
                        ConnectionStateHolder.setState(ConnectionState.RETRYING)
                        onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                    }
                    delay(500L)
                }
                try {
                    coroutineContext.ensureActive()
                    if (destroyed || !shouldRun()) return@launch
                    LiveTransportDiagnostics.supervisorStarted()
                    try {
                        runLoop()
                    } finally {
                        LiveTransportDiagnostics.supervisorStopped()
                    }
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
        try {
            try {
                // Seed the default network before registering. Otherwise a
                // delayed initial onAvailable callback can be mistaken for
                // the first network rather than a real handover.
                synchronized(lifecycleLock) {
                    if (!destroyed) {
                        defaultNetwork = connectivityManager?.activeNetwork
                        observedNetwork = defaultNetwork != null
                    }
                }
                connectivityManager?.registerDefaultNetworkCallback(networkCallback)
                registered = connectivityManager != null
            } catch (_: RuntimeException) {
                // Network callbacks are an optimization; heartbeat and retry
                // still recover if registration is unavailable.
            }

            var retryMs = 5_000L
            val retrySequence = SshFailurePolicy.RetrySequence()
            while (!destroyed && shouldRun()) {
                coroutineContext.ensureActive()
                networkAvailable.tryReceive()
                val number = generationSequence.incrementAndGet()
                val attempt = ChildAttempt(number, UUID.randomUUID().toString()) {
                    // A READY generation ends the previous outage. If this
                    // transport later fails, recovery must start at the base
                    // delay rather than inherit backoff from earlier attempts.
                    retrySequence.reset()
                    retryMs = 5_000L
                    ConnectionStateHolder.setState(ConnectionState.CONNECTED)
                    onHealthy?.invoke()
                }
                synchronized(lifecycleLock) {
                    if (destroyed || !shouldRun()) return
                    activeAttempt = attempt
                }
                ConnectionStateHolder.setState(ConnectionState.CONNECTING)
                ConnectionStateHolder.setTrafficBytes(0, 0)
                DiagnosticEvents.event(DiagnosticEvents.Code.SSH_CONNECT_START, number)

                val outcome = try {
                    attempt.run()
                } finally {
                    synchronized(lifecycleLock) {
                        if (activeAttempt === attempt) activeAttempt = null
                    }
                }

                if (destroyed || !shouldRun()) break
                if (outcome == AttemptOutcome.RECOVERY_STUCK) {
                    ConnectionStateHolder.setState(ConnectionState.RETRYING)
                    onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                    DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_SHUTDOWN_TIMEOUT,
                        number, DiagnosticEvents.Severity.ERROR)
                    // Fail closed. Do not bind a replacement while an old
                    // process may still own sockets or SSH channels.
                    break
                }

                val classified = when (outcome) {
                    is AttemptOutcome.Failed -> outcome.action
                    is AttemptOutcome.Stopped -> SshFailurePolicy.Action.RETRY_NETWORK
                    AttemptOutcome.UNEXPECTED_EXIT, AttemptOutcome.BIND_FAILED,
                    AttemptOutcome.RECOVERY_STUCK -> SshFailurePolicy.Action.RETRY_NETWORK
                }
                val action = retrySequence.next(classified)
                ConnectionStateHolder.setState(ConnectionState.RETRYING)

                when (action) {
                    SshFailurePolicy.Action.RETRY_HOST_IDENTITY_HOURLY -> {
                        onProblem?.invoke(ConnectionIssueStore.Reason.HOST_KEY)
                        scheduleHourlyRetry(number, action)
                        continue
                    }
                    SshFailurePolicy.Action.RETRY_LOCAL_HOURLY -> {
                        val failed = outcome as? AttemptOutcome.Failed
                        onProblem?.invoke(
                            if (failed?.loadingIdentity == true) ConnectionIssueStore.Reason.KEYSTORE
                            else ConnectionIssueStore.Reason.SERVICE
                        )
                        scheduleHourlyRetry(number, action)
                        continue
                    }
                    SshFailurePolicy.Action.RETRY_AUTH_HOURLY -> {
                        onProblem?.invoke(ConnectionIssueStore.Reason.AUTH)
                        scheduleHourlyRetry(number, action)
                        continue
                    }
                    SshFailurePolicy.Action.RETRY_NETWORK -> Unit
                }

                DiagnosticEvents.event(DiagnosticEvents.Code.SSH_RETRY_SCHEDULED, number,
                    DiagnosticEvents.Severity.INFO,
                    DiagnosticEvents.Field.number(DiagnosticEvents.Key.RETRY_MS, retryMs))
                LiveTransportDiagnostics.retryScheduled(action, retryMs)
                val wokeOnNetwork = withTimeoutOrNull(retryMs) {
                    networkAvailable.receive()
                } != null
                if (wokeOnNetwork) retryMs = 5_000L
                else retryMs = (retryMs * 2).coerceAtMost(120_000L)
            }
        } finally {
            if (registered) {
                try { connectivityManager?.unregisterNetworkCallback(networkCallback) }
                catch (_: RuntimeException) { }
            }
        }
    }

    private suspend fun scheduleHourlyRetry(
        generation: Long,
        action: SshFailurePolicy.Action
    ) {
        val retry = SshFailurePolicy.HOURLY_RETRY_MS
        DiagnosticEvents.event(DiagnosticEvents.Code.SSH_RETRY_SCHEDULED, generation,
            DiagnosticEvents.Severity.WARN,
            DiagnosticEvents.Field.number(DiagnosticEvents.Key.RETRY_MS, retry))
        LiveTransportDiagnostics.retryScheduled(action, retry)
        // A network notification must never shorten a security retry, but a
        // user Disconnect/Reset must not wait for the full hour.
        withTimeoutOrNull(retry) { destroySignal.receive() }
    }

    fun destroy(): Job? = synchronized(lifecycleLock) {
        destroyed = true
        activeAttempt?.requestStop(StopReason.USER)
        networkAvailable.trySend(Unit)
        destroySignal.trySend(Unit)
        job
    }

    private enum class StopReason { USER, NETWORK, HEALTH_TIMEOUT, IPC_ERROR, BIND_TIMEOUT }

    private sealed class AttemptOutcome {
        data class Failed(
            val action: SshFailurePolicy.Action,
            val loadingIdentity: Boolean
        ) : AttemptOutcome()
        data class Stopped(val reason: StopReason) : AttemptOutcome()
        data object UNEXPECTED_EXIT : AttemptOutcome()
        data object BIND_FAILED : AttemptOutcome()
        data object RECOVERY_STUCK : AttemptOutcome()
    }

    private sealed class ChildEvent {
        data class Connected(val messenger: Messenger, val binder: IBinder) : ChildEvent()
        data class BinderDied(val binder: IBinder) : ChildEvent()
        data object Disconnected : ChildEvent()
        data object BindingDied : ChildEvent()
        data object NullBinding : ChildEvent()
        data class Message(val what: Int, val data: Bundle) : ChildEvent()
    }

    private sealed class AttemptInput {
        data class Event(val event: ChildEvent) : AttemptInput()
        data class Stop(val reason: StopReason) : AttemptInput()
    }

    private inner class ChildAttempt(
        private val generation: Long,
        private val generationId: String,
        private val onReady: () -> Unit
    ) {
        private val stopReason = AtomicReference<StopReason?>(null)
        private val stopSignal = Channel<StopReason>(Channel.CONFLATED)
        private val parentToken = Binder()

        fun requestStop(reason: StopReason) {
            if (stopReason.compareAndSet(null, reason)) stopSignal.trySend(reason)
        }

        suspend fun run(): AttemptOutcome {
            val events = Channel<ChildEvent>(64)
            val binders = ConcurrentHashMap.newKeySet<IBinder>()
            val bound = AtomicBoolean(false)
            val unbound = AtomicBoolean(false)
            var childMessenger: Messenger? = null
            var childBinder: IBinder? = null
            var attached = false
            var startSent = false
            var stopSent = false
            var waitingForDeath = false
            var deathStartedMs = 0L
            var quietUntilMs = 0L
            val bindDeadlineMs = SystemClock.elapsedRealtime() + 20_000L
            var lastHeartbeatMs = SystemClock.elapsedRealtime()
            var failure: AttemptOutcome.Failed? = null
            var lastSnapshot: TransportGeneration.Snapshot? = null
            var lastSessionConnected: Boolean? = null
            var lastUserDns: BoundedDnsResolver.Snapshot? = null
            var lastSshDns: BoundedDnsResolver.Snapshot? = null
            var remoteStarted = false
            var remoteRetired = false
            var ready = false
            var recoveryStuckReported = false
            var bindRecoveryStuckReported = false

            val callbackThread = HandlerThread(
                "AAP2-transport-parent-ipc", Process.THREAD_PRIORITY_DEFAULT
            ).apply { isDaemon = true; start() }
            val callback = Messenger(Handler(callbackThread.looper) { message ->
                events.trySend(ChildEvent.Message(message.what, Bundle(message.data ?: Bundle())))
                true
            })

            lateinit var connection: ServiceConnection
            fun unbindOnce() {
                if (bound.get() && unbound.compareAndSet(false, true)) {
                    try { context.unbindService(connection) } catch (_: IllegalArgumentException) { }
                }
            }

            connection = object : ServiceConnection {
                // Android invokes these callbacks on the main thread. Keep them
                // to bounded event dispatch; Binder calls and unbind run on IO.
                override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                    events.trySend(ChildEvent.Connected(Messenger(service), service))
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    events.trySend(ChildEvent.Disconnected)
                }

                override fun onBindingDied(name: ComponentName?) {
                    events.trySend(ChildEvent.BindingDied)
                }

                override fun onNullBinding(name: ComponentName?) {
                    events.trySend(ChildEvent.NullBinding)
                }
            }

            bound.set(true)
            val bindOk = try {
                context.bindService(Intent(context, TransportExecutorService::class.java),
                    connection, Context.BIND_AUTO_CREATE)
            } catch (_: RuntimeException) {
                false
            }
            if (!bindOk) {
                bound.set(false)
                callbackThread.quitSafely()
                return AttemptOutcome.BIND_FAILED
            }

            fun sendToChild(what: Int, fill: Bundle.() -> Unit = {}): Boolean {
                val target = childMessenger ?: return false
                val message = Message.obtain(null, what).apply {
                    data = Bundle().apply {
                        putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION)
                        putString(TransportIpc.KEY_GENERATION_ID, generationId)
                        putString(TransportIpc.KEY_PARENT_INSTANCE_ID, parentInstanceId)
                        fill()
                    }
                    replyTo = callback
                }
                return try {
                    target.send(message)
                    true
                } catch (_: RemoteException) {
                    false
                }
            }

            fun beginDeathWait() {
                if (!waitingForDeath) {
                    waitingForDeath = true
                    deathStartedMs = SystemClock.elapsedRealtime()
                }
                unbindOnce()
            }

            fun onReadyOnce() {
                if (!ready && !destroyed && shouldRun() && stopReason.get() == null) {
                    ready = true
                    onReady()
                }
            }

            fun recordSnapshot(data: Bundle) {
                val snapshot = TransportIpc.readSnapshot(data)
                val userDns = TransportIpc.readDns(data, TransportIpc.DNS_USER)
                val sshDns = TransportIpc.readDns(data, TransportIpc.DNS_SSH)
                if (snapshot != null) {
                    lastSnapshot = snapshot
                    LiveTransportDiagnostics.remoteSnapshot(snapshot, userDns, sshDns)
                    ConnectionStateHolder.setTrafficBytes(snapshot.socks.rx, snapshot.socks.tx)
                    if (snapshot.phase == TransportGeneration.Phase.READY) onReadyOnce()
                }
                if (userDns != null) lastUserDns = userDns
                if (sshDns != null) lastSshDns = sshDns
            }

            fun handleChildEvent(
                codeName: String?,
                severityName: String?,
                keyNames: ArrayList<String>?,
                values: ArrayList<String>?
            ) {
                val code = runCatching { DiagnosticEvents.Code.valueOf(codeName ?: "") }.getOrNull()
                    ?: return
                val severity = runCatching {
                    DiagnosticEvents.Severity.valueOf(severityName ?: "")
                }.getOrDefault(DiagnosticEvents.Severity.INFO)
                if (keyNames == null || values == null || keyNames.size != values.size ||
                    keyNames.size > 64) return
                val fields = ArrayList<DiagnosticEvents.Field>(keyNames.size)
                for (index in keyNames.indices) {
                    val field = DiagnosticEvents.Field.fromWire(keyNames[index], values[index])
                        ?: return
                    fields.add(field)
                }
                DiagnosticEvents.event(code, generation, severity, *fields.toTypedArray())
                when (code) {
                    DiagnosticEvents.Code.SSH_FORWARD_READY -> onReadyOnce()
                    DiagnosticEvents.Code.GENERATION_SHUTDOWN_TIMEOUT ->
                        onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                    else -> Unit
                }
            }

            try {
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    val requestedStop = stopReason.get()
                    if (requestedStop != null && !stopSent && attached) {
                        stopSent = true
                        waitingForDeath = true
                        deathStartedMs = now
                        // Attach first even when STOP races with bind. The child
                        // accepts STOP only for the generation owned by this parent.
                        sendToChild(TransportIpc.STOP) {
                            putString(TransportIpc.KEY_REASON, requestedStop.name)
                        }
                        unbindOnce()
                    }

                    if (!waitingForDeath && !startSent && now >= bindDeadlineMs) {
                        requestStop(StopReason.BIND_TIMEOUT)
                    }
                    if (!waitingForDeath && startSent && now - lastHeartbeatMs > 20_000L) {
                        requestStop(StopReason.HEALTH_TIMEOUT)
                    }
                    val latest = lastSnapshot
                    if (!waitingForDeath && startSent && latest?.phase == TransportGeneration.Phase.READY) {
                        val staleInput = latest.sshInputProgressAgeMs
                            ?.let { it >= SSH_INPUT_STALE_MS } == true
                        if (lastSessionConnected == false ||
                            (lastSessionConnected == true && staleInput)) {
                            requestStop(StopReason.HEALTH_TIMEOUT)
                        }
                    }

                    if (requestedStop != null && !attached &&
                        !bindRecoveryStuckReported && now - bindDeadlineMs >= 25_000L) {
                        bindRecoveryStuckReported = true
                        ConnectionStateHolder.setState(ConnectionState.RETRYING)
                        onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                        DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_SHUTDOWN_TIMEOUT,
                            generation, DiagnosticEvents.Severity.ERROR)
                        // Do not unbind and guess: a bind accepted by Android may
                        // still be creating the child. Keep the gate until death
                        // can be observed through Binder.
                    }

                    if (waitingForDeath) {
                        binders.removeIf { !it.isBinderAlive }
                        if (binders.isEmpty()) {
                            if (quietUntilMs == 0L) quietUntilMs = now + 1_500L
                            if (now >= quietUntilMs) {
                                if (remoteStarted && !remoteRetired) {
                                    LiveTransportDiagnostics.remoteRetired(
                                        lastSnapshot, lastUserDns, lastSshDns)
                                    remoteRetired = true
                                }
                                return failure ?: when (stopReason.get()) {
                                    null -> AttemptOutcome.UNEXPECTED_EXIT
                                    else -> AttemptOutcome.Stopped(stopReason.get()!!)
                                }
                            }
                        } else quietUntilMs = 0L
                        if (!recoveryStuckReported && now - deathStartedMs >= 25_000L) {
                            recoveryStuckReported = true
                            ConnectionStateHolder.setState(ConnectionState.RETRYING)
                            onProblem?.invoke(ConnectionIssueStore.Reason.CLEANUP_STUCK)
                            DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_SHUTDOWN_TIMEOUT,
                                generation, DiagnosticEvents.Severity.ERROR)
                            // Fail closed: retain this attempt and the process gate
                            // until Binder death is actually observed. Never overlap
                            // a replacement merely because a timeout elapsed.
                        }
                    }

                    val input = withTimeoutOrNull(5_000L) {
                        select<AttemptInput> {
                            events.onReceive { AttemptInput.Event(it) }
                            stopSignal.onReceive { AttemptInput.Stop(it) }
                        }
                    }
                    if (input == null) continue
                    when (input) {
                        is AttemptInput.Stop -> {
                            // requestStop() has already published the atomic reason.
                            // The next loop iteration sends STOP only after ATTACH_PARENT
                            // has completed; never unbind an unobserved child.
                        }
                        is AttemptInput.Event -> when (val event = input.event) {
                            is ChildEvent.Connected -> {
                                binders.add(event.binder)
                                val recipient = IBinder.DeathRecipient {
                                    events.trySend(ChildEvent.BinderDied(event.binder))
                                }
                                try {
                                    event.binder.linkToDeath(recipient, 0)
                                } catch (_: RemoteException) {
                                    binders.remove(event.binder)
                                    events.trySend(ChildEvent.BinderDied(event.binder))
                                    continue
                                }
                                if (waitingForDeath || unbound.get()) {
                                    unbindOnce()
                                    quietUntilMs = 0L
                                } else if (childBinder == null) {
                                    childBinder = event.binder
                                    childMessenger = event.messenger
                                    val sent = sendToChild(TransportIpc.ATTACH_PARENT) {
                                        putBinder(TransportIpc.KEY_PARENT_TOKEN, parentToken)
                                    }
                                    if (!sent) requestStop(StopReason.IPC_ERROR)
                                } else if (childBinder != event.binder) {
                                    requestStop(StopReason.IPC_ERROR)
                                }
                            }
                            is ChildEvent.BinderDied -> {
                                binders.remove(event.binder)
                                if (childBinder == event.binder) {
                                    childBinder = null
                                    childMessenger = null
                                }
                                beginDeathWait()
                                quietUntilMs = 0L
                            }
                            ChildEvent.Disconnected, ChildEvent.BindingDied -> beginDeathWait()
                            ChildEvent.NullBinding -> {
                                beginDeathWait()
                                if (!remoteStarted) failure = AttemptOutcome.Failed(
                                    SshFailurePolicy.Action.RETRY_NETWORK, true)
                            }
                            is ChildEvent.Message -> {
                                val data = event.data
                                val messageGeneration = data.getString(TransportIpc.KEY_GENERATION_ID)
                                val messageParent = data.getString(TransportIpc.KEY_PARENT_INSTANCE_ID)
                                if (data.getInt(TransportIpc.KEY_VERSION, -1) != TransportIpc.VERSION ||
                                    messageGeneration != generationId ||
                                    messageParent != parentInstanceId) {
                                    failure = AttemptOutcome.Failed(
                                        SshFailurePolicy.Action.RETRY_NETWORK, false)
                                    if (attached) requestStop(StopReason.IPC_ERROR)
                                    else beginDeathWait()
                                    continue
                                }
                                when (event.what) {
                                    TransportIpc.PARENT_ATTACHED -> {
                                        attached = true
                                        if (stopReason.get() == null && !startSent) {
                                            startSent = sendToChild(TransportIpc.START) {
                                                putString(TransportIpc.KEY_HOST, profile.host)
                                                putInt(TransportIpc.KEY_SSH_PORT, profile.sshPort)
                                                putString(TransportIpc.KEY_USERNAME, profile.username)
                                                putInt(TransportIpc.KEY_REMOTE_PORT, profile.remotePort)
                                                putByteArray(TransportIpc.KEY_HOST_KEY,
                                                    profile.verifiedHostKey.copyOf())
                                                putInt(TransportIpc.KEY_LOCAL_PORT, localPort)
                                            }
                                            if (startSent) {
                                                remoteStarted = true
                                                LiveTransportDiagnostics.remoteStarted()
                                                lastHeartbeatMs = SystemClock.elapsedRealtime()
                                            } else requestStop(StopReason.IPC_ERROR)
                                        }
                                    }
                                    TransportIpc.HEALTH -> {
                                        lastHeartbeatMs = SystemClock.elapsedRealtime()
                                        lastSessionConnected = data.getBoolean(TransportIpc.KEY_CONNECTED, false)
                                        recordSnapshot(data)
                                    }
                                    TransportIpc.FORWARD_READY -> onReadyOnce()
                                    TransportIpc.FAILED -> {
                                        val action = runCatching {
                                            SshFailurePolicy.Action.valueOf(
                                                data.getString(TransportIpc.KEY_RETRY_ACTION) ?: "")
                                        }.getOrDefault(SshFailurePolicy.Action.RETRY_NETWORK)
                                        failure = AttemptOutcome.Failed(
                                            action, data.getBoolean(TransportIpc.KEY_LOADING_IDENTITY, false))
                                        if (!destroyed && stopReason.get() == null)
                                            ConnectionStateHolder.setState(ConnectionState.RETRYING)
                                    }
                                    TransportIpc.FINAL_SNAPSHOT -> {
                                        recordSnapshot(data)
                                        if (remoteStarted && !remoteRetired) {
                                            LiveTransportDiagnostics.remoteRetired(
                                                lastSnapshot, lastUserDns, lastSshDns)
                                            remoteRetired = true
                                        }
                                        beginDeathWait()
                                    }
                                    TransportIpc.EVENT -> handleChildEvent(
                                        data.getString(TransportIpc.KEY_EVENT_CODE),
                                        data.getString(TransportIpc.KEY_EVENT_SEVERITY),
                                        data.getStringArrayList(TransportIpc.KEY_EVENT_KEYS),
                                        data.getStringArrayList(TransportIpc.KEY_EVENT_VALUES)
                                    )
                                    TransportIpc.ERROR -> {
                                        failure = AttemptOutcome.Failed(
                                            SshFailurePolicy.Action.RETRY_NETWORK, false)
                                        if (attached) requestStop(StopReason.IPC_ERROR)
                                        else beginDeathWait()
                                    }
                                    TransportIpc.STOP_ACCEPTED -> {
                                        // Acceptance is not evidence of process death.
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                unbindOnce()
                events.close()
                stopSignal.close()
                callbackThread.quitSafely()
            }
        }
    }

    companion object {
        private val processGate = Mutex()
        private val generationSequence = AtomicLong()

        suspend fun <T> withIdleTransport(block: suspend () -> T): T =
            processGate.withLock { block() }
    }
}
