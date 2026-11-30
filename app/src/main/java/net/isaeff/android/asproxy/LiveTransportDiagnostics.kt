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
        val serviceUptimeMs: Long?, val supervisorUptimeMs: Long?, val current: TransportGeneration.Snapshot?,
        val serviceAttempts: Long, val processAttempts: Long, val service: Totals,
        val process: Totals, val lastRetirement: Retirement?, val retry: Retry?,
        val userDns: BoundedDnsResolver.Snapshot? = null,
        val sshDns: BoundedDnsResolver.Snapshot? = null
    )

    private val lock = Any()
    private var serviceStarted: Pair<Long, Long>? = null
    private var supervisorStarted: Long? = null
    private var active: TransportGeneration? = null
    private var remoteCurrent: TransportGeneration.Snapshot? = null
    private var remoteUserDns: BoundedDnsResolver.Snapshot? = null
    private var remoteSshDns: BoundedDnsResolver.Snapshot? = null
    private var serviceAttempts = 0L
    private var processAttempts = 0L
    private var serviceClosed = Totals()
    private var processClosed = Totals()
    private var lastRetirement: Retirement? = null
    private var retry: Retry? = null

    fun serviceCreated(epoch: Long) = synchronized(lock) {
        serviceStarted = epoch to SystemClock.elapsedRealtime()
    }

    fun serviceDestroyed(epoch: Long) = synchronized(lock) {
        if (serviceStarted?.first == epoch) serviceStarted = null
    }

    fun supervisorStarted() = synchronized(lock) {
        // Diagnostics must not throw into the transport supervisor. Retain
        // an unexpected old owner rather than overwrite its observation.
        if (active != null) return@synchronized
        supervisorStarted = SystemClock.elapsedRealtime()
        serviceAttempts = 0
        serviceClosed = Totals()
        retry = null
    }

    fun started(generation: TransportGeneration) = synchronized(lock) {
        if (active != null || remoteCurrent != null) return@synchronized
        active = generation
        serviceAttempts++
        processAttempts++
        retry = null
    }

    /** Parent-process mirror of the child snapshot received over bounded Messenger IPC. */
    fun remoteStarted() = synchronized(lock) {
        active = null
        remoteCurrent = null
        remoteUserDns = null
        remoteSshDns = null
        serviceAttempts++
        processAttempts++
        retry = null
    }

    fun remoteSnapshot(
        snapshot: TransportGeneration.Snapshot,
        userDns: BoundedDnsResolver.Snapshot?,
        sshDns: BoundedDnsResolver.Snapshot?
    ) = synchronized(lock) {
        remoteCurrent = snapshot
        if (userDns != null) remoteUserDns = userDns
        if (sshDns != null) remoteSshDns = sshDns
    }

    fun remoteRetired(
        snapshot: TransportGeneration.Snapshot?,
        userDns: BoundedDnsResolver.Snapshot?,
        sshDns: BoundedDnsResolver.Snapshot?
    ) = synchronized(lock) {
        val closed = snapshot ?: remoteCurrent
        if (closed != null) {
            serviceClosed = serviceClosed.plus(closed.socks)
            processClosed = processClosed.plus(closed.socks)
            lastRetirement = Retirement(closed.id, closed.reason, closed.stoppedFrom, System.currentTimeMillis())
        }
        remoteCurrent = null
        if (userDns != null) remoteUserDns = userDns
        if (sshDns != null) remoteSshDns = sshDns
    }

    fun retired(generation: TransportGeneration) = synchronized(lock) {
        if (active !== generation) return@synchronized
        val closed = generation.snapshot()
        if (closed.phase != TransportGeneration.Phase.CLOSED) return@synchronized
        serviceClosed = serviceClosed.plus(closed.socks)
        processClosed = processClosed.plus(closed.socks)
        lastRetirement = Retirement(closed.id, closed.reason, closed.stoppedFrom, System.currentTimeMillis())
        active = null
    }

    fun retryScheduled(action: SshFailurePolicy.Action?, delayMs: Long) = synchronized(lock) {
        retry = Retry(action, delayMs, SystemClock.elapsedRealtime())
    }

    fun supervisorStopped() = synchronized(lock) {
        if (active != null) return@synchronized
        supervisorStarted = null
        retry = null
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val current = active?.snapshot() ?: remoteCurrent
        val now = SystemClock.elapsedRealtime()
        Snapshot(serviceStarted?.let { now - it.second }, supervisorStarted?.let { now - it },
            current, serviceAttempts, processAttempts,
            current?.let { serviceClosed.plus(it.socks) } ?: serviceClosed,
            current?.let { processClosed.plus(it.socks) } ?: processClosed,
            lastRetirement, retry, remoteUserDns, remoteSshDns)
    }
}
