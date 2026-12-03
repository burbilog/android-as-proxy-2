package net.isaeff.android.asproxy

import com.jcraft.jsch.SocketFactory
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One physical SSH transport attempt. JSch receives the connected socket
 * through its public API, but the attempt retains cancellation ownership.
 * Closing before connect, during connect, or after handoff seals this factory.
 * No I/O or resolver invocation is performed under the ownership lock.
 */
internal class OwnedSshSocket(
    private val resolver: BoundedDnsResolver,
    private val dnsTimeoutMs: Long = 15_000L,
    private val connectTimeoutMs: Long = 30_000L,
    private val nowNs: () -> Long = TransportClock::elapsedRealtimeNanos,
    private val newSocket: () -> Socket = { Socket() },
    private val beforeConnect: (() -> Unit)? = null,
    private val onTcpConnected: (() -> Unit)? = null
) : SocketFactory, AutoCloseable {
    init { require(dnsTimeoutMs > 0 && connectTimeoutMs > 0) }

    private val lock = Any()
    private val lastInputProgressNs = AtomicLong(-1L)
    private var started = false
    private var closed = false
    private var closeStarted = false
    private var owned: Socket? = null

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** Age of the last successful inbound read, independent of JSch's Session flag. */
    val inputProgressAgeMs: Long?
        get() {
            val last = lastInputProgressNs.get()
            return if (last < 0L) null
            else TimeUnit.NANOSECONDS.toMillis((nowNs() - last).coerceAtLeast(0L))
        }

    private fun requireOpen() {
        if (isClosed) throw SocketException("SSH transport retired")
    }

    override fun createSocket(host: String, port: Int): Socket {
        synchronized(lock) {
            if (closed || started) throw SocketException("SSH transport already used or retired")
            started = true
        }

        // Resolve using a separate process-wide budget. DNS tasks never own
        // this factory or a socket; only the waiting caller checks cancellation.
        val addresses = resolver.resolve(host, dnsTimeoutMs, deadlineClock = nowNs, cancelled = { isClosed })
        requireOpen()
        val deadline = nowNs() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs)
        var last: IOException? = null
        for (address in addresses) {
            requireOpen()
            if (deadline - nowNs() <= 0L) break
            val socket = newSocket()
            val attached = synchronized(lock) {
                if (closed) false else {
                    check(owned == null)
                    owned = socket
                    true
                }
            }
            if (!attached) {
                closeQuietly(socket)
                throw SocketException("SSH transport retired")
            }
            try {
                beforeConnect?.invoke()
                requireOpen()
                val remaining = deadline - nowNs()
                if (remaining <= 0L) throw SocketTimeoutException("SSH TCP deadline expired")
                socket.connect(InetSocketAddress(address, port),
                    TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, 5_000L).toInt())
                requireOpen()
                if (deadline - nowNs() <= 0L)
                    throw SocketTimeoutException("SSH TCP deadline expired")
                lastInputProgressNs.compareAndSet(-1L, nowNs())
                onTcpConnected?.invoke()
                requireOpen()
                return socket
            } catch (e: IOException) {
                last = e
                discard(socket)
                requireOpen()
            } catch (e: RuntimeException) {
                discard(socket)
                throw e
            }
        }
        if (deadline - nowNs() <= 0L)
            throw SocketTimeoutException("SSH TCP deadline expired")
        throw last ?: SocketException("No usable SSH address")
    }

    override fun getInputStream(socket: Socket): InputStream {
        val source = socket.getInputStream()
        return object : FilterInputStream(source) {
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) lastInputProgressNs.set(nowNs())
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = source.read(buffer, offset, length)
                if (count > 0) lastInputProgressNs.set(nowNs())
                return count
            }
        }
    }

    override fun getOutputStream(socket: Socket) = socket.getOutputStream()

    private fun discard(socket: Socket) {
        closeQuietly(socket)
        synchronized(lock) {
            if (owned === socket && socket.isClosed) owned = null
        }
        if (!socket.isClosed) throw SocketException("SSH socket close not confirmed")
    }

    fun seal() = synchronized(lock) { closed = true }

    fun isRetired(): Boolean = synchronized(lock) {
        closeStarted && (owned == null || owned?.isClosed == true)
    }

    override fun close() {
        val socket = synchronized(lock) {
            if (closeStarted) return
            closeStarted = true
            closed = true
            owned
        }
        socket?.let(::closeQuietly)
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: IOException) { }
    }
}
