package net.isaeff.android.asproxy

import com.jcraft.jsch.Session
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** JSch keepalive is primary (15s x 2); 30s additional grace is the watchdog backstop. */
internal const val SSH_INPUT_STALE_MS = 60_000L

/**
 * One SSH attempt, including a partially started attempt. The blocking
 * supervisor owns Session calls. An independent watchdog seals admission and
 * aborts sockets even while that supervisor is inside a blocking JSch call.
 */
internal class TransportGeneration(
    localPort: Int,
    private val nowNs: () -> Long = TransportClock::elapsedRealtimeNanos,
    private val onCleanupStuck: (Long) -> Unit,
    private val scanMs: Long = 250L,
    private val cleanupMs: Long = 15_000L
) {
    enum class Phase { STARTING, SSH_ESTABLISHMENT, FORWARDING, READY, STOPPING, CLEANUP_STUCK, CLOSED }
    enum class StopReason { NETWORK, ACCEPT_FAILED, DEADLINE, SSH_LOST, STOP, ATTEMPT_ENDED }

    val id = sequence.incrementAndGet()
    private val createdNs = nowNs()
    private var connectedNs: Long? = null
    @Volatile private var sessionConnected = false
    private val lock = Any()
    private var phase = Phase.STARTING
    private var deadlineNs: Long? = null
    private var stoppedNs: Long? = null
    private var reason: StopReason? = null
    private var stoppedFrom: Phase? = null
    private var forwarded: ForwardedSocketFactory? = null
    private val stopSignal = CountDownLatch(1)
    private val closeStarted = CountDownLatch(1)
    private val retired = CountDownLatch(1)
    private var abortThreads: List<Thread> = emptyList()
    val threads = SshGenerationThreads()
    val proxy = Socks5ProxyServer(localPort,
        nowNs = nowNs, onAcceptFailure = {
            requestStop(StopReason.ACCEPT_FAILED)
            DiagnosticEvents.event(DiagnosticEvents.Code.SOCKS_LISTENER_FAILED, id,
                DiagnosticEvents.Severity.WARN)
        })
    val transport = OwnedSshSocket(BoundedDnsResolver.ssh, nowNs = nowNs,
        onTcpConnected = {
            if (!enterPhase(Phase.SSH_ESTABLISHMENT, 30_000L))
                throw java.net.SocketException("SSH generation retired")
        })

    val stopReason: StopReason? get() = synchronized(lock) { reason }
    val currentPhase: Phase get() = synchronized(lock) { phase }

    fun setSessionConnected(connected: Boolean) {
        sessionConnected = connected
    }
    val failurePhase: Phase get() = synchronized(lock) { stoppedFrom ?: phase }

    private val watchdog = Thread(::watch, "AAP2-generation-$id-watchdog").apply { isDaemon = true }

    fun startWatchdog() {
        watchdog.start()
        DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_START, id)
        recordSnapshot()
    }

    data class Snapshot(
        val id: Long, val phase: Phase, val reason: StopReason?, val stoppedFrom: Phase?,
        val ageMs: Long, val sshUptimeMs: Long?, val sshInputProgressAgeMs: Long?,
        val socks: Socks5ProxyServer.Snapshot,
        val sshThreads: Int, val forwarded: Int, val creating: Int
    )

    fun snapshot(): Snapshot {
        val now = nowNs()
        return synchronized(lock) {
            val forwarding = forwarded?.snapshot()
            Snapshot(id, phase, reason, stoppedFrom, TimeUnit.NANOSECONDS.toMillis((now - createdNs).coerceAtLeast(0)),
                connectedNs?.let { TimeUnit.NANOSECONDS.toMillis(((stoppedNs ?: now) - it).coerceAtLeast(0)) },
                transport.inputProgressAgeMs,
                proxy.snapshot(), threads.liveCount(), forwarding?.sockets ?: 0, forwarding?.creating ?: 0)
        }
    }

    private var lastPeriodicNs = createdNs
    private val lastTimeoutCounts = mutableMapOf<Socks5ProxyServer.CloseReason, Long>()
    private val lastTimeoutReportNs = mutableMapOf<Socks5ProxyServer.CloseReason, Long>()
    private var saturated = false
    private var invariantFailed = false
    private var lastRejected = 0L

    // Only the watchdog samples periodically. A snapshot from the supervisor
    // at a significant transition does not modify the watchdog's counters.
    private fun sample() {
        val state = snapshot()
        val stats = state.socks
        val now = nowNs()
        val full = stats.free == 0
        var transition = false
        if (full != saturated || (stats.rejected > lastRejected && !saturated)) {
            val code = if (full || !saturated)
                DiagnosticEvents.Code.SOCKS_LIMIT_REACHED else DiagnosticEvents.Code.SOCKS_LIMIT_RECOVERED
            DiagnosticEvents.event(code, id, DiagnosticEvents.Severity.INFO,
                DiagnosticEvents.Field.number(DiagnosticEvents.Key.REJECTED, stats.rejected))
            // A brief saturation between samples is still recorded as a
            // reached/recovered pair; never infer current saturation from a
            // cumulative rejection counter.
            if (!full && !saturated)
                DiagnosticEvents.event(DiagnosticEvents.Code.SOCKS_LIMIT_RECOVERED, id)
            transition = true
        }
        saturated = full
        lastRejected = stats.rejected
        for (reason in listOf(Socks5ProxyServer.CloseReason.HANDSHAKE_TIMEOUT,
            Socks5ProxyServer.CloseReason.DNS_TIMEOUT, Socks5ProxyServer.CloseReason.CONNECT_TIMEOUT,
            Socks5ProxyServer.CloseReason.HALF_CLOSE_TIMEOUT, Socks5ProxyServer.CloseReason.WRITE_STALL)) {
            val count = stats.terminations[reason] ?: 0L
            val lastReport = lastTimeoutReportNs[reason]
            if (count > (lastTimeoutCounts[reason] ?: 0L) &&
                (lastReport == null || now - lastReport >= TimeUnit.SECONDS.toNanos(60))) {
                lastTimeoutCounts[reason] = count
                lastTimeoutReportNs[reason] = now
                DiagnosticEvents.event(DiagnosticEvents.Code.valueOf(reason.name), id,
                    DiagnosticEvents.Severity.WARN, DiagnosticEvents.Field.number(DiagnosticEvents.Key.COUNT, count))
                transition = true
            }
        }
        val invalid = !stats.invariantHolds()
        if (invalid && !invariantFailed) {
            DiagnosticEvents.event(DiagnosticEvents.Code.RESOURCE_INVARIANT_FAILED, id,
                DiagnosticEvents.Severity.ERROR)
            transition = true
        }
        invariantFailed = invalid
        val periodMs = if (full || state.phase != Phase.READY || invalid) 60_000L else 900_000L
        if (transition || now - lastPeriodicNs >= TimeUnit.MILLISECONDS.toNanos(periodMs)) {
            recordSnapshot(state)
            lastPeriodicNs = now
        }
    }

    fun recordSnapshot(state: Snapshot = snapshot()) {
        val s = state.socks
        val user = BoundedDnsResolver.user.snapshot()
        val ssh = BoundedDnsResolver.ssh.snapshot()
        val writer = DiagnosticEvents.counters()
        val numbers = listOf<Pair<DiagnosticEvents.Key, Number>>(
            DiagnosticEvents.Key.GENERATION_AGE_MS to state.ageMs,
            DiagnosticEvents.Key.LIMIT to s.limit, DiagnosticEvents.Key.OCCUPIED to s.occupied,
            DiagnosticEvents.Key.FREE to s.free, DiagnosticEvents.Key.HANDSHAKE to s.handshake,
            DiagnosticEvents.Key.DNS to s.dns, DiagnosticEvents.Key.CONNECT to s.connect,
            DiagnosticEvents.Key.REPLY to s.reply, DiagnosticEvents.Key.RELAY to s.relay,
            DiagnosticEvents.Key.HALF_CLOSED to s.halfClosed, DiagnosticEvents.Key.CLOSING to s.closing,
            DiagnosticEvents.Key.CLIENTS to s.clients, DiagnosticEvents.Key.PEERS to s.peers,
            DiagnosticEvents.Key.TASKS to s.tasks, DiagnosticEvents.Key.ACCEPTED to s.accepted,
            DiagnosticEvents.Key.COMPLETED to s.completed, DiagnosticEvents.Key.REJECTED to s.rejected,
            DiagnosticEvents.Key.RX to s.rx, DiagnosticEvents.Key.TX to s.tx,
            DiagnosticEvents.Key.OLDEST_MS to s.oldestMs, DiagnosticEvents.Key.WRITE_AGE_MS to s.writeAgeMs,
            DiagnosticEvents.Key.SSH_THREADS to state.sshThreads, DiagnosticEvents.Key.FORWARDED to state.forwarded,
            DiagnosticEvents.Key.FORWARD_CREATING to state.creating,
            DiagnosticEvents.Key.USER_DNS to user.outstanding, DiagnosticEvents.Key.USER_DNS_DETACHED to user.detached,
            DiagnosticEvents.Key.USER_DNS_AGE_MS to user.oldestAgeMs, DiagnosticEvents.Key.USER_DNS_FAILURES to user.failures,
            DiagnosticEvents.Key.USER_DNS_TIMEOUTS to user.timeouts, DiagnosticEvents.Key.USER_DNS_REJECTED to user.rejected,
            DiagnosticEvents.Key.SSH_DNS to ssh.outstanding, DiagnosticEvents.Key.SSH_DNS_DETACHED to ssh.detached,
            DiagnosticEvents.Key.SSH_DNS_AGE_MS to ssh.oldestAgeMs, DiagnosticEvents.Key.SSH_DNS_FAILURES to ssh.failures,
            DiagnosticEvents.Key.SSH_DNS_TIMEOUTS to ssh.timeouts, DiagnosticEvents.Key.SSH_DNS_REJECTED to ssh.rejected
        ).map { DiagnosticEvents.Field.number(it.first, it.second) }.toMutableList()
        state.sshUptimeMs?.let { numbers.add(DiagnosticEvents.Field.number(DiagnosticEvents.Key.SSH_UPTIME_MS, it)) }
        state.sshInputProgressAgeMs?.let {
            numbers.add(DiagnosticEvents.Field.number(DiagnosticEvents.Key.SSH_INPUT_AGE_MS, it))
        }
        writer?.let {
            numbers.add(DiagnosticEvents.Field.number(DiagnosticEvents.Key.DROPPED, it.dropped))
            numbers.add(DiagnosticEvents.Field.number(DiagnosticEvents.Key.WRITER_FAILURES, it.failures))
        }
        for (reason in Socks5ProxyServer.CloseReason.values()) {
            numbers.add(DiagnosticEvents.Field.number(DiagnosticEvents.Key.valueOf("TERM_" + reason.name),
                s.terminations[reason] ?: 0L))
        }
        numbers.add(DiagnosticEvents.Field.symbol(DiagnosticEvents.Key.PHASE, state.phase))
        state.stoppedFrom?.let { numbers.add(DiagnosticEvents.Field.symbol(DiagnosticEvents.Key.STOPPED_FROM, it)) }
        state.reason?.let { numbers.add(DiagnosticEvents.Field.symbol(DiagnosticEvents.Key.STOP_REASON, it)) }
        numbers.add(DiagnosticEvents.Field.flag(DiagnosticEvents.Key.LISTENER, s.listenerRunning))
        DiagnosticEvents.event(DiagnosticEvents.Code.TRANSPORT_SNAPSHOT, id,
            DiagnosticEvents.Severity.INFO, *numbers.toTypedArray())
    }

    fun enterPhase(next: Phase, budgetMs: Long? = null): Boolean = synchronized(lock) {
        if (!checkLiveDeadline()) return@synchronized false
        phase = next
        if (next == Phase.FORWARDING) connectedNs = nowNs()
        deadlineNs = budgetMs?.let { nowNs() + TimeUnit.MILLISECONDS.toNanos(it) }
        true
    }

    /** Publication and the cancellation fence share this linearization point. */
    fun publishReady(block: () -> Unit): Boolean = synchronized(lock) {
        if (!checkLiveDeadline()) return@synchronized false
        phase = Phase.READY
        deadlineNs = null
        block()
        true
    }

    private fun checkLiveDeadline(): Boolean {
        val deadline = deadlineNs
        if (reason == null && deadline != null && nowNs() - deadline >= 0L)
            seal(StopReason.DEADLINE)
        return reason == null
    }

    fun startProxy(): ForwardedSocketFactory {
        proxy.start()
        return synchronized(lock) {
            check(reason == null) { "SSH generation retired" }
            ForwardedSocketFactory(proxy.boundPort).also {
                // Closing a SOCKS connection must also retire its JSch
                // reverse-forward channel, including after directional EOF.
                proxy.onClientClosed = it::closePeerPort
                forwarded = it
            }
        }
    }

    fun requestStop(why: StopReason): Boolean = synchronized(lock) {
        seal(why)
    }

    private fun seal(why: StopReason): Boolean {
        if (reason != null) return false
        reason = why
        stoppedFrom = phase
        stoppedNs = nowNs()
        phase = Phase.STOPPING
        deadlineNs = null
        // These are non-I/O fences. Actual close is done independently below.
        proxy.sealAdmission()
        transport.seal()
        forwarded?.seal()
        threads.seal()
        stopSignal.countDown()
        return true
    }

    private fun watch() {
        var nextSample = nowNs() + TimeUnit.SECONDS.toNanos(5)
        while (!stopSignal.await(scanMs, TimeUnit.MILLISECONDS)) {
            synchronized(lock) {
                val deadline = deadlineNs
                if (deadline != null && nowNs() - deadline >= 0L) seal(StopReason.DEADLINE)
            }
            if (currentPhase == Phase.READY && sessionConnected) {
                val inputAge = transport.inputProgressAgeMs
                if (inputAge != null && inputAge >= SSH_INPUT_STALE_MS) {
                    DiagnosticEvents.event(DiagnosticEvents.Code.SSH_DISCONNECTED, id,
                        DiagnosticEvents.Severity.WARN,
                        DiagnosticEvents.Field.number(DiagnosticEvents.Key.SSH_INPUT_AGE_MS, inputAge))
                    requestStop(StopReason.SSH_LOST)
                }
            }
            if (nowNs() - nextSample >= 0L) {
                sample()
                nextSample = nowNs() + TimeUnit.SECONDS.toNanos(5)
            }
        }
        val factory = synchronized(lock) { forwarded }
        // No JSch lock is required for either abort. A blocked SOCKS close
        // must not prevent the physical SSH transport from being closed.
        val abort = listOf(
            Thread({ transport.close() }, "AAP2-generation-$id-ssh-abort"),
            Thread({ factory?.close() }, "AAP2-generation-$id-forward-abort"),
            Thread({ proxy.close() }, "AAP2-generation-$id-socks-abort")
        )
        abortThreads = abort
        abort.forEach { it.isDaemon = true; it.start() }
        closeStarted.countDown()
        val stopped = snapshot()
        DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_STOP, id,
            DiagnosticEvents.Severity.INFO,
            DiagnosticEvents.Field.symbol(DiagnosticEvents.Key.STOP_REASON, requireNotNull(stopped.reason)))
        recordSnapshot(stopped)
        var reported = false
        while (!retired.await(scanMs, TimeUnit.MILLISECONDS)) {
            val stuck = synchronized(lock) {
                val start = stoppedNs
                if (start != null && nowNs() - start >= TimeUnit.MILLISECONDS.toNanos(cleanupMs)) {
                    phase = Phase.CLEANUP_STUCK
                    true
                } else false
            }
            if (stuck && !reported) {
                reported = true
                DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_SHUTDOWN_TIMEOUT, id,
                    DiagnosticEvents.Severity.ERROR)
                recordSnapshot()
                try { onCleanupStuck(id) } catch (_: RuntimeException) { }
            }
            if (nowNs() - nextSample >= 0L) {
                sample()
                nextSample = nowNs() + TimeUnit.SECONDS.toNanos(5)
            }
        }
    }

    /**
     * Only the supervisor calls this, after its blocking attempt has returned.
     * Do not return on a timeout: retain the generation and let the watchdog
     * report CLEANUP_STUCK while we recheck the same resources. No new attempt
     * can start until this function returns.
     */
    fun retire(session: Session?, remotePort: Int) {
        requestStop(StopReason.ATTEMPT_ENDED)
        // JSch's global request reply can interrupt its caller. That is not
        // permission to abandon retirement.
        Thread.interrupted()
        retryUntil { closeStarted.await(1, TimeUnit.SECONDS) }
        for (thread in abortThreads) {
            retryUntil {
                thread.join(1000)
                !thread.isAlive
            }
        }
        val factory = synchronized(lock) { forwarded }
        // The reader normally exits and performs JSch's own disconnect on
        // socket abort. Do not race that cleanup with another disconnect.
        // If a library thread fails to exit, retain this generation.
        retryUntil { threads.awaitTermination(1, TimeUnit.SECONDS) }
        var disconnectReturned = session == null
        try {
            session?.disconnect()
            // A forward acknowledgement can race with JSch's internal
            // disconnect and leave a local registration after isConnected=false.
            if (session != null && session.portForwardingR.isNotEmpty())
                session.delPortForwardingR("127.0.0.1", remotePort)
            disconnectReturned = true
        } catch (_: Exception) {
            // Keep the generation if library cleanup cannot be confirmed.
        }
        retryUntil {
            disconnectReturned && (session == null ||
                (!session.isConnected && session.portForwardingR.isEmpty())) &&
                transport.isRetired() && proxy.awaitTermination(1, TimeUnit.SECONDS) &&
                (factory == null || factory.awaitTermination(1, TimeUnit.SECONDS)) &&
                threads.awaitTermination(1, TimeUnit.SECONDS)
        }
        retired.countDown()
        retryUntil {
            watchdog.join(1000)
            !watchdog.isAlive
        }
        synchronized(lock) { phase = Phase.CLOSED }
        DiagnosticEvents.event(DiagnosticEvents.Code.GENERATION_CLOSED, id)
        recordSnapshot()
    }

    private fun retryUntil(check: () -> Boolean) {
        while (true) {
            try {
                if (check()) return
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                // Confirm real completion even when the caller was interrupted.
            } catch (_: Exception) {
                // Do not release ownership on an unverifiable cleanup result.
                try { Thread.sleep(1000) } catch (_: InterruptedException) { }
            }
        }
    }

    private companion object { val sequence = AtomicLong() }
}
