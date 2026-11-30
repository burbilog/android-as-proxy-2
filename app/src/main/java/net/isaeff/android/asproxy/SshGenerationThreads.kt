package net.isaeff.android.asproxy

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Tracks the actual Session and channel threads created via JSch's public
 * Session.setThreadFactory API. A Thread allocated but not started before
 * sealing cannot start later. Only the application-owned attempt/teardown
 * caller may confirm that all JSch calls have returned; this factory covers
 * the library-created threads, not the calling coroutine.
 */
internal class SshGenerationThreads(
    private val nowNs: () -> Long = TransportClock::elapsedRealtimeNanos
) : ThreadFactory {
    private val lock = Any()
    private val started = mutableSetOf<Thread>()
    private var sealed = false

    override fun newThread(task: Runnable): Thread = synchronized(lock) {
        if (sealed) throw RejectedExecutionException("SSH generation retired")
        object : Thread(task) {
            override fun start() {
                // Thread.start does not wait for the task to run. Serialize
                // with sealing so a preallocated NEW thread cannot race a
                // successful termination check and start in the next generation.
                synchronized(lock) {
                    if (sealed) throw RejectedExecutionException("SSH generation retired")
                    started.removeAll { !it.isAlive }
                    super.start()
                    started.add(this)
                }
            }
        }
    }

    fun seal() = synchronized(lock) { sealed = true }

    fun liveCount(): Int = synchronized(lock) {
        started.removeAll { !it.isAlive }
        started.size
    }

    /** Call only off tracked threads, after the attempt and disconnect return. */
    fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
        val deadline = nowNs() + unit.toNanos(timeout)
        val snapshot = synchronized(lock) {
            check(sealed) { "Seal SSH thread factory before awaiting termination" }
            started.removeAll { !it.isAlive }
            started.toList()
        }
        for (thread in snapshot) {
            check(thread !== Thread.currentThread()) { "Cannot await own SSH thread" }
            if (!thread.isAlive) continue
            val remaining = deadline - nowNs()
            if (remaining <= 0L) return false
            TimeUnit.NANOSECONDS.timedJoin(thread, remaining)
            if (thread.isAlive) return false
        }
        return liveCount() == 0
    }
}
