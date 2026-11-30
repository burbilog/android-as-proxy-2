package net.isaeff.android.asproxy

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job

/** Versioned, bounded Messenger protocol shared by the parent and :transport process. */
internal object TransportIpc {
    const val VERSION = 2

    const val IDENTIFY = 1
    const val ATTACH_PARENT = 2
    const val CHECK_EXISTING_IDENTITY = 3
    const val STOP = 4
    const val TEST_BLOCK_WORKER = 5
    const val START = 6

    const val INFO = 101
    const val PARENT_ATTACHED = 102
    const val IDENTITY_RESULT = 103
    const val STOP_ACCEPTED = 104 // Request accepted; Binder death, not this message, confirms exit.
    const val PARENT_DIED = 105
    const val IDENTITY_CHECK_STARTED = 106
    const val TEST_WORKER_BLOCKED = 107
    const val HEALTH = 108
    const val FORWARD_READY = 109
    const val FAILED = 110
    const val FINAL_SNAPSHOT = 111
    const val EVENT = 112
    const val RETIRING = 113
    const val ERROR = 199

    const val KEY_VERSION = "version"
    const val KEY_GENERATION_ID = "generation_id"
    const val KEY_PROCESS_NAME = "process_name"
    const val KEY_PID = "pid" // Diagnostics only; never a process-control handle.
    const val KEY_UID = "uid"
    const val KEY_REASON = "reason"
    const val KEY_RESULT = "result"
    const val KEY_PUBLIC_KEY_SHA256 = "public_key_sha256"
    const val KEY_ERROR_CODE = "error_code"
    const val KEY_DURATION_MS = "duration_ms"
    const val KEY_PARENT_TOKEN = "parent_token"
    const val KEY_SIGNATURE_SIZE = "signature_size"

    const val KEY_HOST = "host"
    const val KEY_SSH_PORT = "ssh_port"
    const val KEY_USERNAME = "username"
    const val KEY_REMOTE_PORT = "remote_port"
    const val KEY_LOCAL_PORT = "local_port"
    const val KEY_HOST_KEY = "host_key"
    const val KEY_RETRY_ACTION = "retry_action"
    const val KEY_LOADING_IDENTITY = "loading_identity"

    const val KEY_EVENT_CODE = "event_code"
    const val KEY_EVENT_SEVERITY = "event_severity"
    const val KEY_EVENT_KEYS = "event_keys"
    const val KEY_EVENT_VALUES = "event_values"

    const val KEY_SESSION_CONNECTED = "session_connected"
    const val KEY_SNAPSHOT_PRESENT = "snapshot_present"
    const val KEY_SNAPSHOT_ID = "snapshot_id"
    const val KEY_PHASE = "phase"
    const val KEY_STOP_REASON = "stop_reason"
    const val KEY_STOPPED_FROM = "stopped_from"
    const val KEY_AGE_MS = "age_ms"
    const val KEY_SSH_UPTIME_MS = "ssh_uptime_ms"
    const val KEY_LIMIT = "limit"
    const val KEY_OCCUPIED = "occupied"
    const val KEY_FREE = "free"
    const val KEY_HANDSHAKE = "handshake"
    const val KEY_DNS = "dns"
    const val KEY_CONNECT = "connect"
    const val KEY_REPLY = "reply"
    const val KEY_RELAY = "relay"
    const val KEY_HALF_CLOSED = "half_closed"
    const val KEY_CLOSING = "closing"
    const val KEY_CLIENTS = "clients"
    const val KEY_PEERS = "peers"
    const val KEY_TASKS = "tasks"
    const val KEY_ACCEPTED = "accepted"
    const val KEY_COMPLETED = "completed"
    const val KEY_REJECTED = "rejected"
    const val KEY_OLDEST_MS = "oldest_ms"
    const val KEY_WRITE_AGE_MS = "write_age_ms"
    const val KEY_LISTENER = "listener_running"
    const val KEY_RX = "rx"
    const val KEY_TX = "tx"
    const val KEY_SSH_THREADS = "ssh_threads"
    const val KEY_FORWARDED = "forwarded"
    const val KEY_FORWARD_CREATING = "forward_creating"
    const val KEY_TERM_PREFIX = "termination_"

    const val DNS_USER = "user"
    const val DNS_SSH = "ssh"

    const val RESULT_OK = "OK"
    const val RESULT_KEYSTORE_UNAVAILABLE = "KEYSTORE_UNAVAILABLE"
    const val ERROR_BAD_VERSION = "BAD_VERSION"
    const val ERROR_BAD_GENERATION = "BAD_GENERATION"
    const val ERROR_BUSY = "BUSY"
    const val ERROR_BAD_PARENT_TOKEN = "BAD_PARENT_TOKEN"
    const val ERROR_BAD_PROFILE = "BAD_PROFILE"

    fun putSnapshot(
        bundle: Bundle,
        snapshot: TransportGeneration.Snapshot?,
        sessionConnected: Boolean,
        userDns: BoundedDnsResolver.Snapshot?,
        sshDns: BoundedDnsResolver.Snapshot?
    ) {
        bundle.putBoolean(KEY_SESSION_CONNECTED, sessionConnected)
        bundle.putBoolean(KEY_SNAPSHOT_PRESENT, snapshot != null)
        if (snapshot != null) {
            val socks = snapshot.socks
            bundle.putLong(KEY_SNAPSHOT_ID, snapshot.id)
            bundle.putString(KEY_PHASE, snapshot.phase.name)
            bundle.putString(KEY_STOP_REASON, snapshot.reason?.name)
            bundle.putString(KEY_STOPPED_FROM, snapshot.stoppedFrom?.name)
            bundle.putLong(KEY_AGE_MS, snapshot.ageMs)
            snapshot.sshUptimeMs?.let { bundle.putLong(KEY_SSH_UPTIME_MS, it) }
            bundle.putInt(KEY_LIMIT, socks.limit)
            bundle.putInt(KEY_OCCUPIED, socks.occupied)
            bundle.putInt(KEY_FREE, socks.free)
            bundle.putInt(KEY_HANDSHAKE, socks.handshake)
            bundle.putInt(KEY_DNS, socks.dns)
            bundle.putInt(KEY_CONNECT, socks.connect)
            bundle.putInt(KEY_REPLY, socks.reply)
            bundle.putInt(KEY_RELAY, socks.relay)
            bundle.putInt(KEY_HALF_CLOSED, socks.halfClosed)
            bundle.putInt(KEY_CLOSING, socks.closing)
            bundle.putInt(KEY_CLIENTS, socks.clients)
            bundle.putInt(KEY_PEERS, socks.peers)
            bundle.putInt(KEY_TASKS, socks.tasks)
            bundle.putLong(KEY_ACCEPTED, socks.accepted)
            bundle.putLong(KEY_COMPLETED, socks.completed)
            bundle.putLong(KEY_REJECTED, socks.rejected)
            bundle.putLong(KEY_OLDEST_MS, socks.oldestMs)
            bundle.putLong(KEY_WRITE_AGE_MS, socks.writeAgeMs)
            bundle.putBoolean(KEY_LISTENER, socks.listenerRunning)
            bundle.putLong(KEY_RX, socks.rx)
            bundle.putLong(KEY_TX, socks.tx)
            bundle.putInt(KEY_SSH_THREADS, snapshot.sshThreads)
            bundle.putInt(KEY_FORWARDED, snapshot.forwarded)
            bundle.putInt(KEY_FORWARD_CREATING, snapshot.creating)
            for (reason in Socks5ProxyServer.CloseReason.values()) {
                bundle.putLong(KEY_TERM_PREFIX + reason.name, socks.terminations[reason] ?: 0L)
            }
        }
        putDns(bundle, DNS_USER, userDns)
        putDns(bundle, DNS_SSH, sshDns)
    }

    fun readSnapshot(bundle: Bundle): TransportGeneration.Snapshot? {
        if (!bundle.getBoolean(KEY_SNAPSHOT_PRESENT, false)) return null
        val phaseName = bundle.getString(KEY_PHASE) ?: return null
        val phase = runCatching { TransportGeneration.Phase.valueOf(phaseName) }.getOrNull() ?: return null
        val reason = bundle.getString(KEY_STOP_REASON)?.let {
            runCatching { TransportGeneration.StopReason.valueOf(it) }.getOrNull()
        }
        val stoppedFrom = bundle.getString(KEY_STOPPED_FROM)?.let {
            runCatching { TransportGeneration.Phase.valueOf(it) }.getOrNull()
        }
        val terminations = Socks5ProxyServer.CloseReason.values().associateWith {
            bundle.getLong(KEY_TERM_PREFIX + it.name, 0L)
        }
        val socks = Socks5ProxyServer.Snapshot(
            limit = bundle.getInt(KEY_LIMIT),
            occupied = bundle.getInt(KEY_OCCUPIED),
            free = bundle.getInt(KEY_FREE),
            handshake = bundle.getInt(KEY_HANDSHAKE),
            dns = bundle.getInt(KEY_DNS),
            connect = bundle.getInt(KEY_CONNECT),
            reply = bundle.getInt(KEY_REPLY),
            relay = bundle.getInt(KEY_RELAY),
            halfClosed = bundle.getInt(KEY_HALF_CLOSED),
            closing = bundle.getInt(KEY_CLOSING),
            clients = bundle.getInt(KEY_CLIENTS),
            peers = bundle.getInt(KEY_PEERS),
            tasks = bundle.getInt(KEY_TASKS),
            accepted = bundle.getLong(KEY_ACCEPTED),
            completed = bundle.getLong(KEY_COMPLETED),
            rejected = bundle.getLong(KEY_REJECTED),
            oldestMs = bundle.getLong(KEY_OLDEST_MS),
            writeAgeMs = bundle.getLong(KEY_WRITE_AGE_MS),
            listenerRunning = bundle.getBoolean(KEY_LISTENER),
            rx = bundle.getLong(KEY_RX),
            tx = bundle.getLong(KEY_TX),
            terminations = terminations
        )
        if (!socks.invariantHolds()) return null
        return TransportGeneration.Snapshot(
            id = bundle.getLong(KEY_SNAPSHOT_ID),
            phase = phase,
            reason = reason,
            stoppedFrom = stoppedFrom,
            ageMs = bundle.getLong(KEY_AGE_MS),
            sshUptimeMs = if (bundle.containsKey(KEY_SSH_UPTIME_MS))
                bundle.getLong(KEY_SSH_UPTIME_MS) else null,
            socks = socks,
            sshThreads = bundle.getInt(KEY_SSH_THREADS),
            forwarded = bundle.getInt(KEY_FORWARDED),
            creating = bundle.getInt(KEY_FORWARD_CREATING)
        )
    }

    fun readDns(bundle: Bundle, kind: String): BoundedDnsResolver.Snapshot? {
        val prefix = "dns_\${kind}_"
        if (!bundle.containsKey(prefix + "outstanding")) return null
        return BoundedDnsResolver.Snapshot(
            outstanding = bundle.getInt(prefix + "outstanding"),
            detached = bundle.getInt(prefix + "detached"),
            oldestAgeMs = bundle.getLong(prefix + "oldest_ms"),
            failures = bundle.getLong(prefix + "failures"),
            timeouts = bundle.getLong(prefix + "timeouts"),
            rejected = bundle.getLong(prefix + "rejected")
        )
    }

    private fun putDns(bundle: Bundle, kind: String, snapshot: BoundedDnsResolver.Snapshot?) {
        if (snapshot == null) return
        val prefix = "dns_\${kind}_"
        bundle.putInt(prefix + "outstanding", snapshot.outstanding)
        bundle.putInt(prefix + "detached", snapshot.detached)
        bundle.putLong(prefix + "oldest_ms", snapshot.oldestAgeMs)
        bundle.putLong(prefix + "failures", snapshot.failures)
        bundle.putLong(prefix + "timeouts", snapshot.timeouts)
        bundle.putLong(prefix + "rejected", snapshot.rejected)
    }
}

/** One SSH/SOCKS attempt, hosted only in the disposable :transport process. */
class TransportExecutorService : Service() {
    private val retirementRequested = AtomicBoolean(false)
    private val identityCheckStarted = AtomicBoolean(false)
    private val attemptStarted = AtomicBoolean(false)
    private val finishStarted = AtomicBoolean(false)
    private val workerFinished = CountDownLatch(1)
    private val terminationDeadlineElapsedMs = AtomicLong(0)
    private val terminationSignal = CountDownLatch(1)
    private val lifecycleLock = Any()

    private lateinit var ipcThread: HandlerThread
    private lateinit var emergencyWatchdog: Thread
    private lateinit var messenger: Messenger

    @Volatile private var generationId: String? = null
    @Volatile private var parentToken: IBinder? = null
    @Volatile private var parentCallback: Messenger? = null
    @Volatile private var tunnelManager: KeystoreSshTunnelManager? = null
    @Volatile private var tunnelJob: Job? = null
    @Volatile private var heartbeatThread: Thread? = null

    private val parentDeathRecipient = IBinder.DeathRecipient {
        requestRetirement("PARENT_DIED", parentCallback, TransportIpc.PARENT_DIED, 15_000L)
    }

    override fun onCreate() {
        super.onCreate()
        emergencyWatchdog = Thread({
            try { terminationSignal.await() } catch (_: InterruptedException) { }
            while (true) {
                if (workerFinished.count == 0L) {
                    Process.killProcess(Process.myPid())
                    return@Thread
                }
                val deadline = terminationDeadlineElapsedMs.get()
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (deadline == 0L || remaining <= 0L) {
                    Process.killProcess(Process.myPid())
                    return@Thread
                }
                try {
                    workerFinished.await(minOf(remaining, 250L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) { }
            }
        }, "AAP2-transport-emergency-watchdog").apply {
            isDaemon = true
            start()
        }
        ipcThread = HandlerThread("AAP2-transport-ipc").apply { start() }
        messenger = Messenger(Handler(ipcThread.looper) { message ->
            handleMessage(message)
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        requestRetirement("UNEXPECTED_START", null, TransportIpc.STOP_ACCEPTED, 300L)
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        requestRetirement("UNBOUND", parentCallback, TransportIpc.STOP_ACCEPTED, 15_000L)
        return false
    }

    private fun handleMessage(message: Message) {
        val data = message.data ?: Bundle()
        if (data.getInt(TransportIpc.KEY_VERSION, -1) != TransportIpc.VERSION) {
            send(message.replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_VERSION)
            }
            return
        }
        when (message.what) {
            TransportIpc.IDENTIFY -> identify(message.replyTo)
            TransportIpc.ATTACH_PARENT -> attachParent(message)
            TransportIpc.START -> startAttempt(message)
            TransportIpc.CHECK_EXISTING_IDENTITY -> checkExistingIdentity(message)
            TransportIpc.TEST_BLOCK_WORKER -> {
                if (!matchesGeneration(data)) {
                    send(message.replyTo, TransportIpc.ERROR) {
                        putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
                    }
                } else blockTestWorker(message.replyTo)
            }
            TransportIpc.STOP -> {
                if (!matchesGeneration(data)) {
                    send(message.replyTo, TransportIpc.ERROR) {
                        putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
                    }
                } else requestRetirement("STOP_REQUESTED", message.replyTo,
                    TransportIpc.STOP_ACCEPTED, 15_000L)
            }
            else -> send(message.replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, "UNKNOWN_MESSAGE")
            }
        }
    }

    private fun identify(replyTo: Messenger?) {
        send(replyTo, TransportIpc.INFO) {
            putString(TransportIpc.KEY_PROCESS_NAME,
                AndroidProcessIdentity.currentProcessName(this@TransportExecutorService).orEmpty())
            putInt(TransportIpc.KEY_PID, Process.myPid())
            putInt(TransportIpc.KEY_UID, Process.myUid())
        }
    }

    private fun attachParent(message: Message) {
        val data = message.data ?: Bundle()
        val nextGeneration = data.getString(TransportIpc.KEY_GENERATION_ID)
        val callback = message.replyTo
        if (nextGeneration.isNullOrBlank() || nextGeneration.length > 64 ||
            !nextGeneration.matches(Regex("[A-Za-z0-9_-]+"))) {
            send(callback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
            }
            return
        }
        if (callback == null) {
            requestRetirement("PARENT_CALLBACK_MISSING", null, TransportIpc.STOP_ACCEPTED, 300L)
            return
        }
        val token = data.getBinder(TransportIpc.KEY_PARENT_TOKEN)
        if (token == null) {
            send(callback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_PARENT_TOKEN)
            }
            return
        }
        val accepted = synchronized(lifecycleLock) {
            if (retirementRequested.get() || generationId != null || parentToken != null) false
            else {
                generationId = nextGeneration
                parentToken = token
                parentCallback = callback
                true
            }
        }
        if (!accepted) {
            send(callback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BUSY)
            }
            return
        }
        try {
            token.linkToDeath(parentDeathRecipient, 0)
        } catch (_: RemoteException) {
            requestRetirement("PARENT_ALREADY_DEAD", callback, TransportIpc.PARENT_DIED, 300L)
            return
        }
        DiagnosticEvents.setForwarder { code, generation, severity, fields ->
            val keys = ArrayList(fields.map { it.key.name })
            val values = ArrayList(fields.map { it.wireValue() })
            send(parentCallback, TransportIpc.EVENT) {
                putString(TransportIpc.KEY_EVENT_CODE, code.name)
                putString(TransportIpc.KEY_EVENT_SEVERITY, severity.name)
                putStringArrayList(TransportIpc.KEY_EVENT_KEYS, keys)
                putStringArrayList(TransportIpc.KEY_EVENT_VALUES, values)
                generation?.let { putLong(TransportIpc.KEY_SNAPSHOT_ID, it) }
            }
        }
        if (!retirementRequested.get()) {
            send(callback, TransportIpc.PARENT_ATTACHED) {
                putString(TransportIpc.KEY_GENERATION_ID, nextGeneration)
            }
        }
    }

    private fun startAttempt(message: Message) {
        val data = message.data ?: Bundle()
        if (!matchesGeneration(data)) {
            send(message.replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
            }
            return
        }
        if (parentCallback == null || !attemptStarted.compareAndSet(false, true)) {
            send(message.replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BUSY)
            }
            return
        }
        val config = try {
            DirectBootTunnelProfile.Config(
                host = data.getString(TransportIpc.KEY_HOST) ?: error("host"),
                sshPort = data.getInt(TransportIpc.KEY_SSH_PORT),
                username = data.getString(TransportIpc.KEY_USERNAME) ?: error("username"),
                remotePort = data.getInt(TransportIpc.KEY_REMOTE_PORT),
                verifiedHostKey = data.getByteArray(TransportIpc.KEY_HOST_KEY)?.copyOf()
                    ?: error("host key")
            ).also(DirectBootTunnelProfile::validateConfig)
        } catch (_: Exception) {
            send(parentCallback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_PROFILE)
            }
            requestRetirement("BAD_PROFILE", parentCallback, TransportIpc.STOP_ACCEPTED, 300L)
            return
        }
        val localPort = data.getInt(TransportIpc.KEY_LOCAL_PORT, Aap2Ports.LOCAL_SOCKS5)
        if (localPort !in 1024..65535) {
            send(parentCallback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_PROFILE)
            }
            requestRetirement("BAD_LOCAL_PORT", parentCallback, TransportIpc.STOP_ACCEPTED, 300L)
            return
        }
        val manager = KeystoreSshTunnelManager(
            applicationContext, config, localPort, singleAttempt = true, shouldRun = { true }
        )
        manager.onHealthy = { send(parentCallback, TransportIpc.FORWARD_READY) }
        manager.onAttemptFailed = { action, phase, loadingIdentity ->
            send(parentCallback, TransportIpc.FAILED) {
                putString(TransportIpc.KEY_RETRY_ACTION, action.name)
                putString(TransportIpc.KEY_PHASE, phase.name)
                putBoolean(TransportIpc.KEY_LOADING_IDENTITY, loadingIdentity)
            }
        }
        manager.onCleanupStuck = {
            send(parentCallback, TransportIpc.RETIRING) {
                putString(TransportIpc.KEY_REASON, "CLEANUP_STUCK")
            }
            requestRetirement("CLEANUP_STUCK", parentCallback, TransportIpc.RETIRING, 300L)
        }
        tunnelManager = manager
        if (retirementRequested.get()) {
            finishAfter(manager.destroy(), manager)
            return
        }
        startHeartbeat(manager)
        val job = manager.start()
        tunnelJob = job
        if (job == null) {
            requestRetirement("ATTEMPT_NOT_STARTED", parentCallback,
                TransportIpc.STOP_ACCEPTED, 300L)
            return
        }
        job.invokeOnCompletion {
            if (!retirementRequested.get()) {
                requestRetirement("ATTEMPT_FINISHED", parentCallback,
                    TransportIpc.FINAL_SNAPSHOT, 300L)
            } else finishAfter(job, manager)
        }
    }

    private fun startHeartbeat(manager: KeystoreSshTunnelManager) {
        heartbeatThread = Thread({
            while (!retirementRequested.get()) {
                send(parentCallback, TransportIpc.HEALTH) {
                    TransportIpc.putSnapshot(
                        this, manager.snapshot(), manager.isSessionConnected(),
                        BoundedDnsResolver.user.snapshot(), BoundedDnsResolver.ssh.snapshot()
                    )
                }
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    if (retirementRequested.get()) return@Thread
                }
            }
        }, "AAP2-transport-health").apply { isDaemon = true; start() }
    }

    private fun finishAfter(job: Job?, manager: KeystoreSshTunnelManager) {
        if (!finishStarted.compareAndSet(false, true)) return
        val complete = {
            heartbeatThread?.interrupt()
            DiagnosticEvents.setForwarder(null)
            send(parentCallback, TransportIpc.FINAL_SNAPSHOT) {
                TransportIpc.putSnapshot(
                    this, manager.snapshot(), manager.isSessionConnected(),
                    BoundedDnsResolver.user.snapshot(), BoundedDnsResolver.ssh.snapshot()
                )
            }
            workerFinished.countDown()
        }
        if (job == null) complete() else job.invokeOnCompletion { complete() }
    }

    private fun blockTestWorker(replyTo: Messenger?) {
        if (replyTo == null) return
        val debugBuild = applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debugBuild) {
            send(replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, "TEST_ONLY_DISABLED")
            }
            return
        }
        Thread({ CountDownLatch(1).await() }, "AAP2-transport-test-blocked-worker").apply {
            isDaemon = true
            start()
        }
        send(replyTo, TransportIpc.TEST_WORKER_BLOCKED)
    }

    private fun checkExistingIdentity(message: Message) {
        val replyTo = message.replyTo
        if (!matchesGeneration(message.data ?: Bundle())) {
            send(replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
            }
            return
        }
        if (replyTo == null) return
        if (!identityCheckStarted.compareAndSet(false, true)) {
            send(replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BUSY)
            }
            return
        }
        val requestedGeneration = generationId
        send(replyTo, TransportIpc.IDENTITY_CHECK_STARTED) {
            putString(TransportIpc.KEY_GENERATION_ID, requestedGeneration)
        }
        Thread({
            val checkStartedMs = SystemClock.elapsedRealtime()
            val identityResult = try {
                val identity = AndroidKeystoreIdentity.getExisting(this)
                val publicBlob = identity.getPublicKeyBlob()
                val digest = MessageDigest.getInstance("SHA-256").digest(publicBlob)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                val signature = identity.getSignature(
                    "aap2-transport-process-check".toByteArray(Charsets.US_ASCII))
                check(signature.isNotEmpty())
                digest to signature.size
            } catch (_: Exception) {
                null
            }
            if (requestedGeneration == generationId && !retirementRequested.get()) {
                send(replyTo, TransportIpc.IDENTITY_RESULT) {
                    putString(TransportIpc.KEY_RESULT,
                        if (identityResult == null) TransportIpc.RESULT_KEYSTORE_UNAVAILABLE
                        else TransportIpc.RESULT_OK)
                    putLong(TransportIpc.KEY_DURATION_MS,
                        SystemClock.elapsedRealtime() - checkStartedMs)
                    if (identityResult != null) {
                        putString(TransportIpc.KEY_PUBLIC_KEY_SHA256, identityResult.first)
                        putInt(TransportIpc.KEY_SIGNATURE_SIZE, identityResult.second)
                    }
                }
            }
        }, "AAP2-transport-keystore-check").apply { isDaemon = true; start() }
    }

    private fun matchesGeneration(data: Bundle): Boolean {
        val supplied = data.getString(TransportIpc.KEY_GENERATION_ID)
        return synchronized(lifecycleLock) {
            generationId != null && supplied == generationId && !retirementRequested.get()
        }
    }

    private fun send(target: Messenger?, what: Int, fill: Bundle.() -> Unit = {}) {
        if (target == null) return
        val reply = Message.obtain(null, what).apply {
            data = Bundle().apply {
                putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION)
                generationId?.let { putString(TransportIpc.KEY_GENERATION_ID, it) }
                fill()
            }
        }
        try { target.send(reply) } catch (_: RemoteException) {
            // Parent death is handled independently through the lifetime token.
        }
    }

    private fun requestRetirement(
        reason: String,
        replyTo: Messenger?,
        replyWhat: Int,
        graceMs: Long
    ) {
        if (!retirementRequested.compareAndSet(false, true)) return
        val manager = tunnelManager
        terminationDeadlineElapsedMs.set(SystemClock.elapsedRealtime() + graceMs)
        terminationSignal.countDown()
        send(replyTo ?: parentCallback, replyWhat) {
            putString(TransportIpc.KEY_REASON, reason)
            generationId?.let { putString(TransportIpc.KEY_GENERATION_ID, it) }
        }
        if (manager == null) {
            DiagnosticEvents.setForwarder(null)
            send(parentCallback, TransportIpc.FINAL_SNAPSHOT) {
                TransportIpc.putSnapshot(this, null, false,
                    BoundedDnsResolver.user.snapshot(), BoundedDnsResolver.ssh.snapshot())
            }
            workerFinished.countDown()
        } else finishAfter(manager.destroy(), manager)
    }

    override fun onDestroy() {
        if (!retirementRequested.get()) {
            requestRetirement("SERVICE_DESTROYED", parentCallback,
                TransportIpc.STOP_ACCEPTED, 15_000L)
        }
        parentToken?.let { token ->
            runCatching { token.unlinkToDeath(parentDeathRecipient, 0) }
        }
        if (::ipcThread.isInitialized) ipcThread.quitSafely()
        super.onDestroy()
    }
}
