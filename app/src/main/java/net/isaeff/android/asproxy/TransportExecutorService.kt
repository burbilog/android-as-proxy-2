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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Versioned, bounded Messenger protocol shared by the parent and :transport process. */
internal object TransportIpc {
    const val VERSION = 1

    const val IDENTIFY = 1
    const val ATTACH_PARENT = 2
    const val CHECK_EXISTING_IDENTITY = 3
    const val STOP = 4
    const val TEST_BLOCK_WORKER = 5

    const val INFO = 101
    const val PARENT_ATTACHED = 102
    const val IDENTITY_RESULT = 103
    const val STOP_ACCEPTED = 104 // Request accepted; Binder death, not this message, confirms exit.
    const val PARENT_DIED = 105
    const val IDENTITY_CHECK_STARTED = 106
    const val TEST_WORKER_BLOCKED = 107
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

    const val RESULT_OK = "OK"
    const val RESULT_KEYSTORE_UNAVAILABLE = "KEYSTORE_UNAVAILABLE"
    const val ERROR_BAD_VERSION = "BAD_VERSION"
    const val ERROR_BAD_GENERATION = "BAD_GENERATION"
    const val ERROR_BUSY = "BUSY"
    const val ERROR_BAD_PARENT_TOKEN = "BAD_PARENT_TOKEN"
}

/**
 * Disposable, bound-only transport process.
 *
 * This first feasibility implementation deliberately has no SSH/SOCKS work.
 * It proves process identity, asynchronous IPC, parent Binder death and
 * child-only process termination before transport ownership is moved here.
 */
class TransportExecutorService : Service() {
    private val retirementRequested = AtomicBoolean(false)
    private val identityCheckStarted = AtomicBoolean(false)
    private val terminationDeadlineElapsedMs = AtomicLong(0)
    private val terminationSignal = CountDownLatch(1)
    private val lifecycleLock = Any()

    private lateinit var ipcThread: HandlerThread
    private lateinit var emergencyWatchdog: Thread
    private lateinit var messenger: Messenger

    @Volatile private var generationId: String? = null
    @Volatile private var parentToken: IBinder? = null
    @Volatile private var parentCallback: Messenger? = null

    private val parentDeathRecipient = IBinder.DeathRecipient {
        requestSelfTermination("PARENT_DIED", parentCallback, TransportIpc.PARENT_DIED)
    }

    override fun onCreate() {
        super.onCreate()
        // Pre-started independently of the IPC and transport workers. It
        // sleeps without polling for the entire healthy lifetime, then owns
        // the bounded hard self-exit deadline after retirement is requested.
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
                if (remaining <= 0) {
                    Process.killProcess(Process.myPid())
                    return@Thread
                }
                try {
                    Thread.sleep(remaining)
                } catch (_: InterruptedException) {
                    // Recheck the elapsed-realtime deadline; never abandon retirement.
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
        // The executor is bound-only. An accidental start must not turn it
        // into an independently sticky service or a second foreground service.
        requestSelfTermination("UNEXPECTED_START", null, TransportIpc.STOP_ACCEPTED)
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        requestSelfTermination("UNBOUND", parentCallback, TransportIpc.STOP_ACCEPTED)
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
                    send(message.replyTo, TransportIpc.ERROR) {
                        putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
                    }
                } else {
                    blockTestWorker(message.replyTo)
                }
            }
            TransportIpc.STOP -> {
                if (!matchesGeneration(data)) {
                    send(message.replyTo, TransportIpc.ERROR) {
                        putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
                    }
                } else {
                    requestSelfTermination("STOP_REQUESTED", message.replyTo, TransportIpc.STOP_ACCEPTED)
                }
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
        if (nextGeneration.isNullOrBlank() ||
            nextGeneration.length > 64 ||
            !nextGeneration.matches(Regex("[A-Za-z0-9_-]+"))) {
            send(callback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_GENERATION)
            }
            return
        }
        if (callback == null) {
            requestSelfTermination("PARENT_CALLBACK_MISSING", null, TransportIpc.STOP_ACCEPTED)
            return
        }
        // Event delivery and parent lifetime are separate Binder capabilities.
        // The callback may be replaced independently; only this token owns us.
        val token = data.getBinder(TransportIpc.KEY_PARENT_TOKEN)
        if (token == null) {
            send(callback, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BAD_PARENT_TOKEN)
            }
            return
        }

        val accepted = synchronized(lifecycleLock) {
            if (retirementRequested.get() || generationId != null || parentToken != null) {
                false
            } else {
                generationId = nextGeneration
                parentToken = token
                parentCallback = callback
                true
            }
        }
        if (!accepted) {
            send(message.replyTo, TransportIpc.ERROR) {
                putString(TransportIpc.KEY_ERROR_CODE, TransportIpc.ERROR_BUSY)
            }
            return
        }

        try {
            token.linkToDeath(parentDeathRecipient, 0)
        } catch (_: RemoteException) {
            requestSelfTermination("PARENT_ALREADY_DEAD", message.replyTo, TransportIpc.PARENT_DIED)
            return
        }

        if (!retirementRequested.get()) {
            send(message.replyTo, TransportIpc.PARENT_ATTACHED) {
                putString(TransportIpc.KEY_GENERATION_ID, nextGeneration)
            }
        }
    }

    /**
     * Debug-only fault injection. The blocked worker is intentionally never
     * released; STOP must still be handled by IPC and the independent watchdog.
     */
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
        Thread({
            CountDownLatch(1).await()
        }, "AAP2-transport-test-blocked-worker").apply {
            isDaemon = true
            start()
        }
        send(replyTo, TransportIpc.TEST_WORKER_BLOCKED)
    }

    private fun checkExistingIdentity(message: Message) {
        // Android recycles the inbound Message as soon as handleMessage returns.
        // Capture its callback before starting asynchronous work; never read
        // message.replyTo (or other Message fields) from the worker thread.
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

        // Keystore provider calls can block. Never run them on the IPC
        // HandlerThread: STOP and parent-death handling must stay responsive.
        val requestedGeneration = generationId
        send(replyTo, TransportIpc.IDENTITY_CHECK_STARTED) {
            putString(TransportIpc.KEY_GENERATION_ID, requestedGeneration)
        }
        Thread({
            // Read-only: never create or replace an Android Keystore identity here.
            val checkStartedMs = SystemClock.elapsedRealtime()
            val identityResult = try {
                val identity = AndroidKeystoreIdentity.getExisting(this)
                val publicBlob = identity.getPublicKeyBlob()
                val digest = MessageDigest.getInstance("SHA-256").digest(publicBlob)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                // Exercise the private-key operation in this process, not just
                // retrieval of the AndroidKeyStore key handle.
                val signature = identity.getSignature(
                    "aap2-transport-process-check".toByteArray(Charsets.US_ASCII)
                )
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
        }, "AAP2-transport-keystore-check").apply {
            isDaemon = true
            start()
        }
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
                fill()
            }
        }
        try {
            target.send(reply)
        } catch (_: RemoteException) {
            // Parent death is handled independently through the death token.
        }
    }

    private fun requestSelfTermination(
        reason: String,
        replyTo: Messenger?,
        replyWhat: Int
    ) {
        if (!retirementRequested.compareAndSet(false, true)) return
        // The watchdog already exists, so retirement does not depend on
        // allocating or scheduling another thread after resources are stuck.
        terminationDeadlineElapsedMs.set(SystemClock.elapsedRealtime() + 300)
        terminationSignal.countDown()
        send(replyTo ?: parentCallback, replyWhat) {
            putString(TransportIpc.KEY_REASON, reason)
            generationId?.let { putString(TransportIpc.KEY_GENERATION_ID, it) }
        }
    }

    override fun onDestroy() {
        // A bound-only service may be destroyed immediately after onUnbind.
        // Keep the prestarted watchdog alive until it kills this process.
        if (!retirementRequested.get()) {
            requestSelfTermination("SERVICE_DESTROYED", parentCallback, TransportIpc.STOP_ACCEPTED)
        }
        parentToken?.let { token ->
            runCatching { token.unlinkToDeath(parentDeathRecipient, 0) }
        }
        if (::ipcThread.isInitialized) ipcThread.quitSafely()
        super.onDestroy()
    }
}
