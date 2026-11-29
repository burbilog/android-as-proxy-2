package net.isaeff.android.asproxy

import com.jcraft.jsch.Session
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One SSH attempt, including a partially started attempt. The blocking
 * supervisor owns Session calls. An independent watchdog seals admission and
 * aborts sockets even while that supervisor is inside a blocking JSch call.
 */
internal class TransportGeneration(
    localPort: Int,
    private val nowNs: () -> Long,
    private val onCleanupStuck: (Long) -> Unit,
    private val scanMs: Long = 250L,
    private val cleanupMs: Long = 15_000L
) {
    enum class Phase { STARTING, SSH_ESTABLISHMENT, FORWARDING, READY, STOPPING, CLEANUP_STUCK, CLOSED }
    enum class StopReason { NETWORK, ACCEPT_FAILED, DEADLINE, SSH_LOST, STOP, ATTEMPT_ENDED }

    val id = sequence.incrementAndGet()
    private val lock = Any()
    private var phase = Phase.STARTING
    private var deadlineNs: Long? = null
    private var stoppedNs: Long? = null
    private var reason: StopReason? = null
    private var forwarded: ForwardedSocketFactory? = null
    private val stopSignal = CountDownLatch(1)
    private val closeStarted = CountDownLatch(1)
    private val retired = CountDownLatch(1)
    private var abortThreads: List<Thread> = emptyList()
    val threads = SshGenerationThreads()
    val proxy = Socks5ProxyServer(localPort,
        onConnectionLimit = { rejected -> AAPLog.append("SOCKS connection limit reached: rejected " + rejected) },
        nowNs = nowNs, onAcceptFailure = { requestStop(StopReason.ACCEPT_FAILED) })
    val transport = OwnedSshSocket(BoundedDnsResolver.ssh, nowNs = nowNs,
        onTcpConnected = {
            if (!enterPhase(Phase.SSH_ESTABLISHMENT, 30_000L))
                throw java.net.SocketException("SSH generation retired")
        })

    val stopReason: StopReason? get() = synchronized(lock) { reason }
    val currentPhase: Phase get() = synchronized(lock) { phase }

    private val watchdog = Thread(::watch, "AAP2-generation-$id-watchdog").apply { isDaemon = true }

    fun startWatchdog() { watchdog.start() }

    fun enterPhase(next: Phase, budgetMs: Long? = null): Boolean = synchronized(lock) {
        if (!checkLiveDeadline()) return@synchronized false
        phase = next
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
            ForwardedSocketFactory(proxy.boundPort).also { forwarded = it }
        }
    }

    fun requestStop(why: StopReason): Boolean = synchronized(lock) {
        seal(why)
    }

    private fun seal(why: StopReason): Boolean {
        if (reason != null) return false
        reason = why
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
        while (!stopSignal.await(scanMs, TimeUnit.MILLISECONDS)) {
            synchronized(lock) {
                val deadline = deadlineNs
                if (deadline != null && nowNs() - deadline >= 0L) seal(StopReason.DEADLINE)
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
                try { onCleanupStuck(id) } catch (_: RuntimeException) { }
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
