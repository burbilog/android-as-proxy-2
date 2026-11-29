package net.isaeff.android.asproxy

import android.os.SystemClock

/**
 * Read-only process diagnostics. The SSH supervisor is the only publisher
 * and holds its process-wide gate for the entire lifetime of this ownership.
 * A stopped/destroyed service cannot hide a still-retiring generation.
 * No disk I/O or callbacks while holding this lock.
 */
internal object LiveTransportDiagnostics {
    data class Totals(
        val accepted: Long = 0, val completed: Long = 0, val rejected: Long = 0,
        val rx: Long = 0, val tx: Long = 0,
        val terminations: Map<Socks5ProxyServer.CloseReason, Long> = emptyMap()
    ) {
        fun plus(s: Socks5ProxyServer.Snapshot): Totals = Totals(
            accepted + s.accepted, completed + s.completed, rejected + s.rejected,
            rx + s.rx, tx + s.tx,
            Socks5ProxyServer.CloseReason.values().associateWith {
                (terminations[it] ?: 0L) + (s.terminations[it] ?: 0L)
            })
    }

    data class Retry(val action: SshFailurePolicy.Action?, val delayMs: Long, val atElapsedMs: Long)
    data class Retirement(val generation: Long, val reason: TransportGeneration.StopReason?,
                          val phase: TransportGeneration.Phase?, val atWallMs: Long)
    data class Snapshot(
        val supervisorUptimeMs: Long?, val current: TransportGeneration.Snapshot?,
        val serviceAttempts: Long, val processAttempts: Long, val service: Totals,
        val process: Totals, val lastRetirement: Retirement?, val retry: Retry?
    )

    private val lock = Any()
    private var supervisorStarted: Long? = null
    private var active: TransportGeneration? = null
    private var serviceAttempts = 0L
    private var processAttempts = 0L
    private var serviceClosed = Totals()
    private var processClosed = Totals()
    private var lastRetirement: Retirement? = null
    private var retry: Retry? = null

    fun supervisorStarted() = synchronized(lock) {
        check(active == null)
        supervisorStarted = SystemClock.elapsedRealtime()
        serviceAttempts = 0
        serviceClosed = Totals()
        retry = null
    }

    fun started(generation: TransportGeneration) = synchronized(lock) {
        check(active == null)
        active = generation
        serviceAttempts++
        processAttempts++
        retry = null
    }

    fun retired(generation: TransportGeneration) = synchronized(lock) {
        check(active === generation)
        val closed = generation.snapshot()
        check(closed.phase == TransportGeneration.Phase.CLOSED)
        serviceClosed = serviceClosed.plus(closed.socks)
        processClosed = processClosed.plus(closed.socks)
        lastRetirement = Retirement(closed.id, closed.reason, closed.stoppedFrom, System.currentTimeMillis())
        active = null
    }

    fun retryScheduled(action: SshFailurePolicy.Action?, delayMs: Long) = synchronized(lock) {
        retry = Retry(action, delayMs, SystemClock.elapsedRealtime())
    }

    fun supervisorStopped() = synchronized(lock) {
        check(active == null)
        supervisorStarted = null
        retry = null
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val current = active?.snapshot()
        Snapshot(supervisorStarted?.let { SystemClock.elapsedRealtime() - it },
            current, serviceAttempts, processAttempts,
            current?.let { serviceClosed.plus(it.socks) } ?: serviceClosed,
            current?.let { processClosed.plus(it.socks) } ?: processClosed,
            lastRetirement, retry)
    }
}
