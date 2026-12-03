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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Versioned, bounded Messenger protocol shared by the parent and :transport process. */
internal object TransportIpc {
    const val VERSION = 2

    const val IDENTIFY = 1
    const val ATTACH_PARENT = 2
    const val CHECK_EXISTING_IDENTITY = 3
    const val STOP = 4
    const val TEST_BLOCK_WORKER = 5
    const val START = 6
    const val SNAPSHOT = 7

    const val INFO = 101
    const val PARENT_ATTACHED = 102
    const val IDENTITY_RESULT = 103
    const val STOP_ACCEPTED = 104 // Request accepted; Binder death, not this message, confirms exit.
    const val PARENT_DIED = 105
    const val IDENTITY_CHECK_STARTED = 106
    const val TEST_WORKER_BLOCKED = 107
    const val BOUND = 108
    const val STARTING = 109
    const val SSH_CONNECTED = 110
    const val FORWARD_READY = 111
    const val HEALTH = 112
    const val FAILED = 113
    const val FINAL_SNAPSHOT = 114
    const val EVENT = 115
    const val ERROR = 199

    const val KEY_VERSION = "version"
    const val KEY_GENERATION_ID = "generation_id"
    const val KEY_PARENT_INSTANCE_ID = "parent_instance_id"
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
    const val KEY_HOST_KEY = "host_key"
    const val KEY_LOCAL_PORT = "local_port"
    const val KEY_RETRY_ACTION = "retry_action"
    const val KEY_PHASE = "phase"
    const val KEY_LOADING_IDENTITY = "loading_identity"
    const val KEY_EVENT_CODE = "event_code"
    const val KEY_EVENT_SEVERITY = "event_severity"
    const val KEY_EVENT_KEYS = "event_keys"
    const val KEY_EVENT_VALUES = "event_values"
    const val KEY_EVENT_GENERATION = "event_generation"
    const val KEY_TRANSPORT_GENERATION = "transport_generation"
    const val KEY_TERMINATIONS = "terminations"
    const val DNS_USER = "user"
    const val DNS_SSH = "ssh"
    const val KEY_CONNECTED = "connected"
    const val KEY_AGE_MS = "age_ms"
    const val KEY_SSH_UPTIME_MS = "ssh_uptime_ms"
    const val KEY_SSH_INPUT_AGE_MS = "ssh_input_age_ms"
    const val KEY_SOCKS_LIMIT = "socks_limit"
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
    const val KEY_RX = "rx"
    const val KEY_TX = "tx"
    const val KEY_OLDEST_MS = "oldest_ms"
    const val KEY_WRITE_AGE_MS = "write_age_ms"
    const val KEY_LISTENER = "listener"
    const val KEY_SSH_THREADS = "ssh_threads"
    const val KEY_FORWARDED = "forwarded"
    const val KEY_FORWARD_CREATING = "forward_creating"
    const val KEY_USER_DNS_OUTSTANDING = "user_dns_outstanding"
    const val KEY_USER_DNS_DETACHED = "user_dns_detached"
    const val KEY_USER_DNS_AGE_MS = "user_dns_age_ms"
    const val KEY_USER_DNS_FAILURES = "user_dns_failures"
    const val KEY_USER_DNS_TIMEOUTS = "user_dns_timeouts"
    const val KEY_USER_DNS_REJECTED = "user_dns_rejected"
    const val KEY_SSH_DNS_OUTSTANDING = "ssh_dns_outstanding"
    const val KEY_SSH_DNS_DETACHED = "ssh_dns_detached"
    const val KEY_SSH_DNS_AGE_MS = "ssh_dns_age_ms"
    const val KEY_SSH_DNS_FAILURES = "ssh_dns_failures"
    const val KEY_SSH_DNS_TIMEOUTS = "ssh_dns_timeouts"
    const val KEY_SSH_DNS_REJECTED = "ssh_dns_rejected"

    const val RESULT_OK = "OK"
    const val RESULT_KEYSTORE_UNAVAILABLE = "KEYSTORE_UNAVAILABLE"
    const val ERROR_BAD_VERSION = "BAD_VERSION"
    const val ERROR_BAD_GENERATION = "BAD_GENERATION"
    const val ERROR_BUSY = "BUSY"
    const val ERROR_BAD_PARENT_TOKEN = "BAD_PARENT_TOKEN"
    const val ERROR_BAD_PARENT_INSTANCE = "BAD_PARENT_INSTANCE"
    const val ERROR_BAD_PROFILE = "BAD_PROFILE"

    /** Decode only the fixed, numeric snapshot schema emitted by this package. */
    fun readSnapshot(data: Bundle): TransportGeneration.Snapshot? {
        val generation = data.getLong(KEY_TRANSPORT_GENERATION, -1L)
        val phase = runCatching {
            TransportGeneration.Phase.valueOf(data.getString(KEY_PHASE) ?: "")
        }.getOrNull() ?: return null
        if (generation < 0L) return null
        val reason = data.getString(KEY_REASON)?.let {
            runCatching { TransportGeneration.StopReason.valueOf(it) }.getOrNull()
        }
        val stoppedFrom = data.getString("stopped_from")?.let {
            runCatching { TransportGeneration.Phase.valueOf(it) }.getOrNull()
        }
        val closeCounts = data.getLongArray(KEY_TERMINATIONS)
        val reasons = Socks5ProxyServer.CloseReason.values()
        val terminations = reasons.mapIndexed { index, value ->
            value to (closeCounts?.getOrNull(index) ?: 0L)
        }.toMap()
        val socks = Socks5ProxyServer.Snapshot(
            limit = data.getInt(KEY_SOCKS_LIMIT, 0),
            occupied = data.getInt(KEY_OCCUPIED, 0),
            free = data.getInt(KEY_FREE, 0),
            handshake = data.getInt(KEY_HANDSHAKE, 0),
            dns = data.getInt(KEY_DNS, 0),
            connect = data.getInt(KEY_CONNECT, 0),
            reply = data.getInt(KEY_REPLY, 0),
            relay = data.getInt(KEY_RELAY, 0),
            halfClosed = data.getInt(KEY_HALF_CLOSED, 0),
            closing = data.getInt(KEY_CLOSING, 0),
            clients = data.getInt(KEY_CLIENTS, 0),
            peers = data.getInt(KEY_PEERS, 0),
            tasks = data.getInt(KEY_TASKS, 0),
            accepted = data.getLong(KEY_ACCEPTED, 0L),
            completed = data.getLong(KEY_COMPLETED, 0L),
            rejected = data.getLong(KEY_REJECTED, 0L),
            oldestMs = data.getLong(KEY_OLDEST_MS, 0L),
            writeAgeMs = data.getLong(KEY_WRITE_AGE_MS, 0L),
            listenerRunning = data.getBoolean(KEY_LISTENER, false),
            rx = data.getLong(KEY_RX, 0L),
            tx = data.getLong(KEY_TX, 0L),
            terminations = terminations
        )
        return TransportGeneration.Snapshot(
            id = generation,
            phase = phase,
            reason = reason,
            stoppedFrom = stoppedFrom,
            ageMs = data.getLong(KEY_AGE_MS, 0L),
            sshUptimeMs = if (data.containsKey(KEY_SSH_UPTIME_MS))
                data.getLong(KEY_SSH_UPTIME_MS) else null,
            sshInputProgressAgeMs = if (data.containsKey(KEY_SSH_INPUT_AGE_MS))
                data.getLong(KEY_SSH_INPUT_AGE_MS) else null,
            socks = socks,
            sshThreads = data.getInt(KEY_SSH_THREADS, 0),
            forwarded = data.getInt(KEY_FORWARDED, 0),
            creating = data.getInt(KEY_FORWARD_CREATING, 0)
        )
    }

    fun readDns(data: Bundle, lane: String): BoundedDnsResolver.Snapshot? {
        val keys = when (lane) {
            DNS_USER -> arrayOf(
                KEY_USER_DNS_OUTSTANDING, KEY_USER_DNS_DETACHED, KEY_USER_DNS_AGE_MS,
                KEY_USER_DNS_FAILURES, KEY_USER_DNS_TIMEOUTS, KEY_USER_DNS_REJECTED
            )
            DNS_SSH -> arrayOf(
                KEY_SSH_DNS_OUTSTANDING, KEY_SSH_DNS_DETACHED, KEY_SSH_DNS_AGE_MS,
                KEY_SSH_DNS_FAILURES, KEY_SSH_DNS_TIMEOUTS, KEY_SSH_DNS_REJECTED
            )
            else -> return null
        }
        if (!data.containsKey(keys[0])) return null
        return BoundedDnsResolver.Snapshot(
            outstanding = data.getInt(keys[0], 0),
            detached = data.getInt(keys[1], 0),
            oldestAgeMs = data.getLong(keys[2], 0L),
            failures = data.getLong(keys[3], 0L),
            timeouts = data.getLong(keys[4], 0L),
            rejected = data.getLong(keys[5], 0L)
        )
    }
}

/**
 * One-shot SSH/SOCKS executor in :transport.
 *
 * The main process owns retry, desired-running and durable state. This process
 * owns one complete JSch/SSH/SOCKS attempt and always retires itself afterwards.
 */
class TransportExecutorService : Service() {
    private val retirementRequested = AtomicBoolean(false)
    private val retirementFinished = AtomicBoolean(false)
    private val identityCheckStarted = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val terminationDeadlineElapsedMs = AtomicLong(0)
    private val terminationSignal = CountDownLatch(1)
    private val lifecycleLock = Any()
    private val executorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var ipcThread: HandlerThread
    private lateinit var emergencyWatchdog: Thread
    private lateinit var messenger: Messenger

    @Volatile private var generationId: String? = null
    @Volatile private var parentInstanceId: String? = null
    @Volatile private var parentToken: IBinder? = null
    @Volatile private var parentCallback: Messenger? = null
    @Volatile private var tunnelManager: KeystoreSshTunnelManager? = null
    @Volatile private var managerJob: Job? = null
    @Volatile private var healthJob: Job? = null

    private val parentDeathRecipient = IBinder.DeathRecipient {
        beginRetirement("PARENT_DIED", parentCallback, TransportIpc.PARENT_DIED)
    }

    override fun onCreate() {
        super.onCreate()
        // Created before any SSH/Keystore worker. It is independent of both
        // the IPC thread and the executor's potentially blocked cleanup.
        emergencyWatchdog = Thread({
            var signalled = false
            while (!signalled) {
                try {
                    terminationSignal.await()
                    signalled = true
                } catch (_: InterruptedException) {
                    // An interrupt before retirement must not disable the watchdog.
                }
            }
            while (true) {
                val deadline = terminationDeadlineElapsedMs.get()
                if (deadline == 0L) return@Thread
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) {
                    Process.killProcess(Process.myPid())
                    return@Thread
                }
                try {
                    Thread.sleep(remaining)
                } catch (_: InterruptedException) {
                    // A graceful completion may shorten the deadline.
                }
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
        // Bound-only service: an accidental start must never create a second FGS.
        beginRetirement("UNEXPECTED_START", null, TransportIpc.STOP_ACCEPTED)
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        beginRetirement("UNBOUND", parentCallback, TransportIpc.STOP_ACCEPTED)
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
            TransportIpc.CHECK_EXISTING_IDENTITY -> checkExistingIdentity(message)
            TransportIpc.TEST_BLOCK_WORKER -> {
                if (!matchesGeneration(data)) {
                    sendError(message.replyTo, TransportIpc.ERROR_BAD_GENERATION)
                } else blockTestWorker(message.replyTo)
            }
            TransportIpc.START -> {
                if (!matchesGeneration(data)) sendError(message.replyTo, TransportIpc.ERROR_BAD_GENERATION)
                else startExecutor(data, message.replyTo)
            }
            TransportIpc.SNAPSHOT -> {
                if (!matchesGeneration(data)) sendError(message.replyTo, TransportIpc.ERROR_BAD_GENERATION)
                else sendHealth(TransportIpc.HEALTH)
            }
            TransportIpc.STOP -> {
                if (!matchesGeneration(data)) sendError(message.replyTo, TransportIpc.ERROR_BAD_GENERATION)
                else beginRetirement("STOP_REQUESTED", message.replyTo, TransportIpc.STOP_ACCEPTED)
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
        val nextParentInstance = data.getString(TransportIpc.KEY_PARENT_INSTANCE_ID)
        val callback = message.replyTo
        if (nextGeneration.isNullOrBlank() || nextGeneration.length > 64 ||
            !nextGeneration.matches(Regex("[A-Za-z0-9_-]+"))) {
            sendError(callback, TransportIpc.ERROR_BAD_GENERATION)
            return
        }
        if (nextParentInstance.isNullOrBlank() || nextParentInstance.length > 64 ||
            !nextParentInstance.matches(Regex("[A-Za-z0-9_-]+"))) {
            sendError(callback, TransportIpc.ERROR_BAD_PARENT_INSTANCE)
            return
        }
        if (callback == null) {
            beginRetirement("PARENT_CALLBACK_MISSING", null, TransportIpc.STOP_ACCEPTED)
            return
        }
        val token = data.getBinder(TransportIpc.KEY_PARENT_TOKEN)
        if (token == null) {
            sendError(callback, TransportIpc.ERROR_BAD_PARENT_TOKEN)
            return
        }

        val accepted = synchronized(lifecycleLock) {
            if (retirementRequested.get() || generationId != null || parentToken != null) false
            else {
                generationId = nextGeneration
                parentInstanceId = nextParentInstance
                parentToken = token
                parentCallback = callback
                true
            }
        }
        if (!accepted) {
            sendError(callback, TransportIpc.ERROR_BUSY)
            return
        }

        try {
            token.linkToDeath(parentDeathRecipient, 0)
        } catch (_: RemoteException) {
            beginRetirement("PARENT_ALREADY_DEAD", callback, TransportIpc.PARENT_DIED)
            return
        }
        if (!retirementRequested.get()) {
            send(callback, TransportIpc.PARENT_ATTACHED) {
                putString(TransportIpc.KEY_GENERATION_ID, nextGeneration)
            }
        }
    }

    private fun startExecutor(data: Bundle, replyTo: Messenger?) {
        if (replyTo == null || replyTo != parentCallback ||
            parentToken == null || retirementRequested.get() ||
            !started.compareAndSet(false, true)) {
            sendError(replyTo, TransportIpc.ERROR_BUSY)
            return
        }

        val profile = try {
            val hostKey = data.getByteArray(TransportIpc.KEY_HOST_KEY)
                ?: throw IllegalArgumentException()
            val config = DirectBootTunnelProfile.Config(
                host = data.getString(TransportIpc.KEY_HOST) ?: throw IllegalArgumentException(),
                sshPort = data.getInt(TransportIpc.KEY_SSH_PORT, -1),
                username = data.getString(TransportIpc.KEY_USERNAME) ?: throw IllegalArgumentException(),
                remotePort = data.getInt(TransportIpc.KEY_REMOTE_PORT, -1),
                verifiedHostKey = hostKey.copyOf()
            )
            DirectBootTunnelProfile.validateConfig(config)
            require(data.getInt(TransportIpc.KEY_LOCAL_PORT, -1) == Aap2Ports.LOCAL_SOCKS5)
            config
        } catch (_: Exception) {
            started.set(false)
            sendError(replyTo, TransportIpc.ERROR_BAD_PROFILE)
            beginRetirement("BAD_PROFILE", replyTo, TransportIpc.STOP_ACCEPTED)
            return
        }

        send(replyTo, TransportIpc.STARTING)
        DiagnosticEvents.setForwarder { code, generation, severity, fields ->
            send(parentCallback, TransportIpc.EVENT) {
                putString(TransportIpc.KEY_EVENT_CODE, code.name)
                putString(TransportIpc.KEY_EVENT_SEVERITY, severity.name)
                if (generation != null) putLong(TransportIpc.KEY_EVENT_GENERATION, generation)
                putStringArrayList(TransportIpc.KEY_EVENT_KEYS,
                    ArrayList(fields.map { it.key.name }))
                putStringArrayList(TransportIpc.KEY_EVENT_VALUES,
                    ArrayList(fields.map { it.wireValue() }))
            }
        }

        val manager = KeystoreSshTunnelManager(
            context = this,
            profile = profile,
            localPort = Aap2Ports.LOCAL_SOCKS5,
            singleAttempt = true,
            shouldRun = { !retirementRequested.get() }
        )
        val published = synchronized(lifecycleLock) {
            if (retirementRequested.get()) false
            else {
                tunnelManager = manager
                true
            }
        }
        if (!published) {
            finishRetirement("START_CANCELLED_BEFORE_MANAGER")
            return
        }
        manager.onHealthy = {
            send(parentCallback, TransportIpc.FORWARD_READY)
        }
        manager.onAttemptFailed = { action, phase, loadingIdentity ->
            send(parentCallback, TransportIpc.FAILED) {
                putString(TransportIpc.KEY_RETRY_ACTION, action.name)
                putString(TransportIpc.KEY_PHASE, phase.name)
                putBoolean(TransportIpc.KEY_LOADING_IDENTITY, loadingIdentity)
            }
        }
        manager.onCleanupStuck = {
            // Preserve the last resource snapshot before the independent
            // watchdog forces process death.
            sendHealth(TransportIpc.FINAL_SNAPSHOT)
            finishRetirement("CLEANUP_STUCK")
        }

        val job = manager.start()
        if (job == null) {
            beginRetirement("EXECUTOR_START_REJECTED", replyTo, TransportIpc.STOP_ACCEPTED)
            // No manager Job exists to deliver the normal completion callback.
            finishRetirement("EXECUTOR_START_REJECTED")
            return
        }
        synchronized(lifecycleLock) { managerJob = job }
        healthJob = executorScope.launch {
            while (isActive && !retirementRequested.get() && !job.isCompleted) {
                delay(5_000L)
                if (!retirementRequested.get() && !job.isCompleted) sendHealth(TransportIpc.HEALTH)
            }
        }
        job.invokeOnCompletion {
            healthJob?.cancel()
            sendHealth(TransportIpc.FINAL_SNAPSHOT)
            finishRetirement("ATTEMPT_FINISHED")
        }
    }

    private fun sendHealth(what: Int) {
        val manager = tunnelManager
        val snapshot = manager?.snapshot()
        send(parentCallback, what) {
            putBoolean(TransportIpc.KEY_CONNECTED, manager?.isSessionConnected() == true)
            if (snapshot == null) {
                putString(TransportIpc.KEY_PHASE, "STARTING")
                return@send
            }
            val socks = snapshot.socks
            putLong(TransportIpc.KEY_TRANSPORT_GENERATION, snapshot.id)
            putString(TransportIpc.KEY_PHASE, snapshot.phase.name)
            putLong(TransportIpc.KEY_AGE_MS, snapshot.ageMs)
            snapshot.sshUptimeMs?.let { putLong(TransportIpc.KEY_SSH_UPTIME_MS, it) }
            snapshot.sshInputProgressAgeMs?.let {
                putLong(TransportIpc.KEY_SSH_INPUT_AGE_MS, it)
            }
            putInt(TransportIpc.KEY_SOCKS_LIMIT, socks.limit)
            putInt(TransportIpc.KEY_OCCUPIED, socks.occupied)
            putInt(TransportIpc.KEY_FREE, socks.free)
            putInt(TransportIpc.KEY_HANDSHAKE, socks.handshake)
            putInt(TransportIpc.KEY_DNS, socks.dns)
            putInt(TransportIpc.KEY_CONNECT, socks.connect)
            putInt(TransportIpc.KEY_REPLY, socks.reply)
            putInt(TransportIpc.KEY_RELAY, socks.relay)
            putInt(TransportIpc.KEY_HALF_CLOSED, socks.halfClosed)
            putInt(TransportIpc.KEY_CLOSING, socks.closing)
            putInt(TransportIpc.KEY_CLIENTS, socks.clients)
            putInt(TransportIpc.KEY_PEERS, socks.peers)
            putInt(TransportIpc.KEY_TASKS, socks.tasks)
            putLong(TransportIpc.KEY_ACCEPTED, socks.accepted)
            putLong(TransportIpc.KEY_COMPLETED, socks.completed)
            putLong(TransportIpc.KEY_REJECTED, socks.rejected)
            putLong(TransportIpc.KEY_RX, socks.rx)
            putLong(TransportIpc.KEY_TX, socks.tx)
            putLongArray(TransportIpc.KEY_TERMINATIONS,
                Socks5ProxyServer.CloseReason.values().map { socks.terminations[it] ?: 0L }.toLongArray())
            putLong(TransportIpc.KEY_OLDEST_MS, socks.oldestMs)
            putLong(TransportIpc.KEY_WRITE_AGE_MS, socks.writeAgeMs)
            putBoolean(TransportIpc.KEY_LISTENER, socks.listenerRunning)
            putInt(TransportIpc.KEY_SSH_THREADS, snapshot.sshThreads)
            putInt(TransportIpc.KEY_FORWARDED, snapshot.forwarded)
            putInt(TransportIpc.KEY_FORWARD_CREATING, snapshot.creating)
            val userDns = BoundedDnsResolver.user.snapshot()
            val sshDns = BoundedDnsResolver.ssh.snapshot()
            putInt(TransportIpc.KEY_USER_DNS_OUTSTANDING, userDns.outstanding)
            putInt(TransportIpc.KEY_USER_DNS_DETACHED, userDns.detached)
            putLong(TransportIpc.KEY_USER_DNS_AGE_MS, userDns.oldestAgeMs)
            putLong(TransportIpc.KEY_USER_DNS_FAILURES, userDns.failures)
            putLong(TransportIpc.KEY_USER_DNS_TIMEOUTS, userDns.timeouts)
            putLong(TransportIpc.KEY_USER_DNS_REJECTED, userDns.rejected)
            putInt(TransportIpc.KEY_SSH_DNS_OUTSTANDING, sshDns.outstanding)
            putInt(TransportIpc.KEY_SSH_DNS_DETACHED, sshDns.detached)
            putLong(TransportIpc.KEY_SSH_DNS_AGE_MS, sshDns.oldestAgeMs)
            putLong(TransportIpc.KEY_SSH_DNS_FAILURES, sshDns.failures)
            putLong(TransportIpc.KEY_SSH_DNS_TIMEOUTS, sshDns.timeouts)
            putLong(TransportIpc.KEY_SSH_DNS_REJECTED, sshDns.rejected)
            snapshot.reason?.let { putString(TransportIpc.KEY_REASON, it.name) }
            snapshot.stoppedFrom?.let { putString("stopped_from", it.name) }
        }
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
        Thread({ CountDownLatch(1).await() }, "AAP2-transport-test-blocked-worker")
            .apply { isDaemon = true; start() }
        send(replyTo, TransportIpc.TEST_WORKER_BLOCKED)
    }

    private fun checkExistingIdentity(message: Message) {
        val replyTo = message.replyTo
        if (!matchesGeneration(message.data ?: Bundle())) {
            sendError(replyTo, TransportIpc.ERROR_BAD_GENERATION)
            return
        }
        if (replyTo == null) return
        if (!identityCheckStarted.compareAndSet(false, true)) {
            sendError(replyTo, TransportIpc.ERROR_BUSY)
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
        val suppliedParent = data.getString(TransportIpc.KEY_PARENT_INSTANCE_ID)
        return synchronized(lifecycleLock) {
            generationId != null && supplied == generationId &&
                parentInstanceId != null && suppliedParent == parentInstanceId &&
                !retirementRequested.get()
        }
    }

    private fun sendError(target: Messenger?, code: String) {
        send(target, TransportIpc.ERROR) { putString(TransportIpc.KEY_ERROR_CODE, code) }
    }

    private fun send(target: Messenger?, what: Int, fill: Bundle.() -> Unit = {}) {
        if (target == null) return
        val reply = Message.obtain(null, what).apply {
            data = Bundle().apply {
                putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION)
                generationId?.let { putString(TransportIpc.KEY_GENERATION_ID, it) }
                parentInstanceId?.let { putString(TransportIpc.KEY_PARENT_INSTANCE_ID, it) }
                fill()
            }
        }
        try {
            target.send(reply)
        } catch (_: RemoteException) {
            // Parent lifetime is independently monitored through the Binder token.
        }
    }

    private fun beginRetirement(reason: String, replyTo: Messenger?, replyWhat: Int) {
        val target = synchronized(lifecycleLock) {
            if (!retirementRequested.compareAndSet(false, true)) return
            // Allow the manager's existing 15s bounded resource retirement to run.
            terminationDeadlineElapsedMs.set(SystemClock.elapsedRealtime() + 20_000L)
            terminationSignal.countDown()
            tunnelManager to managerJob
        }
        send(replyTo ?: parentCallback, replyWhat) { putString(TransportIpc.KEY_REASON, reason) }
        val manager = target.first
        val job = target.second
        if (manager == null) {
            finishRetirement(reason)
        } else {
            manager.destroy()
            // A null Job means startExecutor may be between manager.start()
            // and publishing the Job. It owns resolution of that race; the
            // emergency deadline remains the final backstop if it never does.
            if (job?.isCompleted == true) finishRetirement(reason)
        }
    }

    private fun finishRetirement(reason: String) {
        if (!retirementFinished.compareAndSet(false, true)) return
        retirementRequested.set(true)
        healthJob?.cancel()
        DiagnosticEvents.setForwarder(null)
        parentToken?.let { token -> runCatching { token.unlinkToDeath(parentDeathRecipient, 0) } }
        // The process must exit even if onDestroy or another worker is stuck.
        terminationDeadlineElapsedMs.set(SystemClock.elapsedRealtime() + 300L)
        terminationSignal.countDown()
        if (::emergencyWatchdog.isInitialized) emergencyWatchdog.interrupt()
        executorScope.cancel()
    }

    override fun onDestroy() {
        if (!retirementRequested.get()) {
            beginRetirement("SERVICE_DESTROYED", parentCallback, TransportIpc.STOP_ACCEPTED)
        }
        if (::ipcThread.isInitialized) ipcThread.quitSafely()
        super.onDestroy()
    }
}
