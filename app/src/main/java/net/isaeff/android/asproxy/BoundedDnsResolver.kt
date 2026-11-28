package net.isaeff.android.asproxy

import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded blocking platform DNS. A caller may abandon a lookup, but a blocked
 * resolver still occupies a real worker until it returns. Tasks own only the
 * hostname and result, never a SOCKS connection or transport generation.
 */
internal class BoundedDnsResolver(
    private val capacity: Int,
    private val lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val nowNs: () -> Long = System::nanoTime
) {
    init { require(capacity > 0) }

    data class Snapshot(
        val outstanding: Int,
        val detached: Int,
        val oldestAgeMs: Long,
        val failures: Long,
        val timeouts: Long,
        val rejected: Long
    )

    private class Request(val host: String, val startedNs: Long) {
        val done = CountDownLatch(1)
        var result: Array<InetAddress>? = null
        var error: Exception? = null
        var detached = false
    }

    private val lock = Any()
    private val pending = mutableSetOf<Request>()
    private var failures = 0L
    private var timeouts = 0L
    private var rejected = 0L
    private val number = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        0, capacity, 60L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        { task -> Thread(task, "AAP2-dns-${number.incrementAndGet()}").apply { isDaemon = true } }
    )

    fun snapshot(): Snapshot = synchronized(lock) {
        val now = nowNs()
        Snapshot(pending.size, pending.count { it.detached },
            pending.maxOfOrNull {
                TimeUnit.NANOSECONDS.toMillis((now - it.startedNs).coerceAtLeast(0L))
            } ?: 0L, failures, timeouts, rejected)
    }

    @Throws(IOException::class)
    fun resolve(host: String, timeoutMs: Long): Array<InetAddress> {
        require(timeoutMs > 0)
        val request = Request(host, nowNs())
        synchronized(lock) {
            if (pending.size >= capacity) {
                rejected++
                throw SocketException("DNS worker budget exhausted")
            }
            pending.add(request)
        }
        try {
            executor.execute { perform(request) }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) {
                pending.remove(request)
                rejected++
            }
            throw SocketException("DNS worker budget exhausted")
        }
        val remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs) - (nowNs() - request.startedNs)
        try {
            if (remaining <= 0L || !request.done.await(remaining, TimeUnit.NANOSECONDS) ||
                nowNs() - request.startedNs >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                synchronized(lock) {
                    timeouts++
                    if (request in pending) request.detached = true
                }
                throw SocketTimeoutException("DNS deadline expired")
            }
        } catch (_: InterruptedException) {
            synchronized(lock) {
                if (request in pending) request.detached = true
            }
            Thread.currentThread().interrupt()
            throw SocketException("DNS wait interrupted")
        }
        request.error?.let {
            if (it is IOException) throw it
            throw IOException("DNS lookup failed", it)
        }
        return request.result ?: throw IOException("DNS lookup returned no result")
    }

    private fun perform(request: Request) {
        try {
            request.result = lookup(request.host)
        } catch (e: Exception) {
            request.error = e
        } finally {
            synchronized(lock) {
                if (request.error != null) failures++
                pending.remove(request)
            }
            request.done.countDown()
        }
    }

    companion object {
        // Shared across services and generations; never replaced on reconnect.
        val user = BoundedDnsResolver(8)
    }
}
