package net.isaeff.android.asproxy

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Explicit safe event vocabulary. No arbitrary text, hostnames or exceptions. */
internal object DiagnosticEvents {
    enum class Code {
        APP_START, SERVICE_START, SERVICE_STOP, GENERATION_START, GENERATION_STOP,
        GENERATION_CLOSED, GENERATION_SHUTDOWN_TIMEOUT, SSH_CONNECT_START,
        SSH_CONNECTED, SSH_FORWARD_READY, SSH_DISCONNECTED, SSH_CONNECT_FAILED,
        SSH_FORWARD_FAILED, SSH_RETRY_SCHEDULED, NETWORK_CHANGED, NETWORK_LOST,
        SOCKS_LISTENER_STARTED, SOCKS_LISTENER_FAILED, SOCKS_LIMIT_REACHED,
        SOCKS_LIMIT_RECOVERED, HANDSHAKE_TIMEOUT, DNS_TIMEOUT, CONNECT_TIMEOUT,
        HALF_CLOSE_TIMEOUT, WRITE_STALL, RESOURCE_INVARIANT_FAILED, TRANSPORT_SNAPSHOT
    }
    enum class Severity { INFO, WARN, ERROR }
    enum class Failure { JSCH, IO, SECURITY, ILLEGAL_STATE, OTHER }

    // All field names and symbolic values are defined by the caller's typed
    // APIs. Arbitrary user input, raw messages and traffic data are forbidden.
    enum class Key {
        PHASE, STOP_REASON, RETRY_ACTION, FAILURE, RETRY_MS, DURATION_MS,
        LIMIT, OCCUPIED, FREE, HANDSHAKE, DNS, CONNECT, REPLY, RELAY, HALF_CLOSED,
        CLOSING, CLIENTS, PEERS, TASKS, ACCEPTED, COMPLETED, REJECTED,
        RX, TX, OLDEST_MS, WRITE_AGE_MS, LISTENER, SSH_THREADS, FORWARDED,
        FORWARD_CREATING, USER_DNS, USER_DNS_DETACHED, USER_DNS_AGE_MS,
        USER_DNS_FAILURES, USER_DNS_TIMEOUTS, USER_DNS_REJECTED,
        SSH_DNS, SSH_DNS_DETACHED, SSH_DNS_AGE_MS, SSH_DNS_FAILURES,
        SSH_DNS_TIMEOUTS, SSH_DNS_REJECTED, DROPPED, WRITER_FAILURES,
        GENERATION_AGE_MS, SSH_UPTIME_MS, SSH_INPUT_AGE_MS, STOPPED_FROM, COUNT,
        TERM_NEGOTIATION_ENDED, TERM_HANDSHAKE_TIMEOUT, TERM_DNS_FAILED, TERM_DNS_TIMEOUT,
        TERM_CONNECT_FAILED, TERM_CONNECT_TIMEOUT, TERM_NORMAL_EOF, TERM_READ_ERROR,
        TERM_WRITE_ERROR, TERM_HALF_CLOSE_ERROR, TERM_HALF_CLOSE_TIMEOUT, TERM_WRITE_STALL,
        TERM_GENERATION_SHUTDOWN, TERM_INTERNAL_ERROR, TERM_WORKER_REJECTED
    }
    data class Field private constructor(val key: Key, val value: String) {
        internal fun wireValue(): String = value
        companion object {
            fun number(key: Key, value: Number) = Field(key, value.toString())
            fun flag(key: Key, value: Boolean) = Field(key, value.toString())
            fun symbol(key: Key, value: Enum<*>) = Field(key, value.name)
            internal fun fromWire(keyName: String, value: String): Field? {
                if (value.length > 64 || value.any { it.isISOControl() }) return null
                val key = runCatching { Key.valueOf(keyName) }.getOrNull() ?: return null
                return Field(key, value)
            }
        }
    }

    private data class State(val history: DiagnosticHistory, val run: String, val startedMs: Long)
    @Volatile private var state: State? = null
    @Volatile private var forwarder: ((Code, Long?, Severity, List<Field>) -> Unit)? = null

    /** The :transport process forwards typed events; it never opens the history writer. */
    fun setForwarder(value: ((Code, Long?, Severity, List<Field>) -> Unit)?) {
        forwarder = value
    }

    @Synchronized
    fun initialize(context: Context) {
        if (state != null) return
        val app = context.applicationContext
        val history = DiagnosticHistory(directory = {
            File(app.createDeviceProtectedStorageContext().noBackupFilesDir, "diagnostics-v1")
        })
        try {
            history.start()
            state = State(history, UUID.randomUUID().toString(), SystemClock.elapsedRealtime())
            event(Code.APP_START)
        } catch (_: RuntimeException) {
            // Diagnostics must not block Direct Boot or startup.
        }
    }

    fun event(code: Code, generation: Long? = null, severity: Severity = Severity.INFO,
              vararg fields: Field) {
        // The child process has no history writer. Forward typed events to the
        // parent, which remains the single diagnostics disk writer.
        val current = state
        if (current == null) {
            try { forwarder?.invoke(code, generation, severity, fields.toList()) }
            catch (_: RuntimeException) { }
            return
        }
        val elapsed = SystemClock.elapsedRealtime()
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val line = buildString {
            append(stamp).append(" elapsed_ms=").append(elapsed)
            append(" run=").append(current.run)
            if (generation != null) append(" gen=").append(generation)
            append(" ").append(severity.name).append(" ").append(code.name)
            for (field in fields) {
                append(" ").append(field.key.name.lowercase(Locale.US)).append("=").append(field.value)
            }
        }
        current.history.offer(line)
        try {
            Log.println(if (severity == Severity.INFO) Log.INFO else if (severity == Severity.WARN)
                Log.WARN else Log.ERROR, "AAP2-DIAG", line)
            AAPLog.appendStructured(line)
        } catch (_: RuntimeException) { /* Best-effort UI and Logcat mirrors. */ }
    }

    fun counters(): DiagnosticHistory.Counters? = state?.history?.counters()
    fun readTail(maxBytes: Int = 32 * 1024): String = state?.history?.readTail(maxBytes) ?: ""
    fun processUptimeMs(): Long? = state?.let { SystemClock.elapsedRealtime() - it.startedMs }

    fun classifyFailure(error: Exception): Failure = when (error) {
        is com.jcraft.jsch.JSchException -> Failure.JSCH
        is java.io.IOException -> Failure.IO
        is SecurityException -> Failure.SECURITY
        is IllegalStateException -> Failure.ILLEGAL_STATE
        else -> Failure.OTHER
    }
}

class Aap2Application : Application() {
    override fun onCreate() {
        super.onCreate()
        // DiagnosticHistory has a single process-local writer. Only the main
        // process initializes it; the future transport child will forward its
        // structured events to the parent instead of opening these files.
        if (AndroidProcessIdentity.isMainProcess(this)) {
            DiagnosticEvents.initialize(this)
        }
    }
}
