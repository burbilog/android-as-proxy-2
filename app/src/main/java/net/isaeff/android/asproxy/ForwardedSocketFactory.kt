package net.isaeff.android.asproxy

import com.jcraft.jsch.CloseAwareSocket
import com.jcraft.jsch.SocketFactory
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Session-local factory for JSch reverse-forward channels. A retired
 * channel cannot connect to the next listener on the same loopback port.
 *
 * Reserve creation before allocation, register before connect, and keep
 * sockets until actual close. The registry includes in-flight connects,
 * not just successfully forwarded SOCKS connections.
 */
internal class ForwardedSocketFactory(
    private val port: Int,
    private val capacity: Int = 128,
    private val connectTimeoutMs: Int = 5_000,
    private val beforeConnect: (() -> Unit)? = null
) : SocketFactory, AutoCloseable {
    init {
        require(port in 1..65535)
        require(capacity > 0 && connectTimeoutMs > 0)
    }

    private val lock = Any()
    private val sockets = mutableSetOf<TrackedSocket>()
    private val socketsByLocalPort = mutableMapOf<Int, TrackedSocket>()
    private var creating = 0
    private var allocating = 0
    private var sealed = false
    private val terminated = CountDownLatch(1)

    data class Snapshot(val sockets: Int, val creating: Int, val sealed: Boolean)
    fun snapshot() = synchronized(lock) { Snapshot(sockets.size, creating, sealed) }

    private inner class TrackedSocket : Socket(), CloseAwareSocket {
        private val registeredLocalPort = AtomicInteger(-1)
        private var closeListener: Runnable? = null

        fun rememberLocalPort(port: Int) {
            check(port in 1..65535)
            check(registeredLocalPort.compareAndSet(-1, port))
        }

        override fun setCloseListener(listener: Runnable) {
            val invokeNow = synchronized(this) {
                if (isClosed) true else {
                    closeListener = listener
                    false
                }
            }
            if (invokeNow) listener.run()
        }

        // The accepted SOCKS socket can retire this channel independently of
        // SSH EOF. Notify the JSch reader only after the local socket is closed.
        override fun close() {
            var callback: Runnable? = null
            synchronized(this) {
                try {
                    super.close()
                } finally {
                    if (isClosed) {
                        val localPort = registeredLocalPort.getAndSet(-1)
                        synchronized(lock) {
                            sockets.remove(this)
                            if (localPort > 0 && socketsByLocalPort[localPort] === this)
                                socketsByLocalPort.remove(localPort)
                            checkTermination()
                        }
                        callback = closeListener
                        closeListener = null
                    }
                }
            }
            callback?.run()
        }
    }

    private fun checkTermination() {
        if (sealed && creating == 0 && sockets.isEmpty()) terminated.countDown()
    }

    override fun createSocket(host: String, port: Int): Socket {
        if (host != "127.0.0.1" || port != this.port)
            throw SocketException("Unexpected reverse-forward destination")
        synchronized(lock) {
            if (sealed || sockets.size + allocating >= capacity)
                throw SocketException("Forwarded socket factory retired or full")
            creating++
            allocating++
        }
        var socket: TrackedSocket? = null
        var registered = false
        try {
            val next = TrackedSocket()
            socket = next
            synchronized(lock) {
                if (sealed) throw SocketException("Forwarded socket factory retired")
                sockets.add(next)
                registered = true
                allocating--
            }
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            // Bind and register the source port before connect(): the SOCKS
            // accept loop may reject/close the connection before connect()
            // returns, and that close must still find this tracked socket.
            next.bind(InetSocketAddress(loopback, 0))
            val localPort = next.localPort
            synchronized(lock) {
                if (sealed) throw SocketException("Forwarded socket factory retired")
                if (localPort !in 1..65535 || socketsByLocalPort.containsKey(localPort))
                    throw SocketException("Invalid or duplicate forwarded socket source port")
                next.rememberLocalPort(localPort)
                socketsByLocalPort[localPort] = next
            }
            beforeConnect?.invoke()
            next.connect(InetSocketAddress(loopback, port), connectTimeoutMs)
            synchronized(lock) {
                if (sealed || next.isClosed)
                    throw SocketException("Forwarded socket factory retired during connect")
            }
            return next
        } catch (e: Exception) {
            socket?.let(::closeQuietly)
            throw e
        } finally {
            synchronized(lock) {
                if (!registered) allocating--
                creating--
                checkTermination()
            }
        }
    }

    override fun getInputStream(socket: Socket) = socket.getInputStream()
    override fun getOutputStream(socket: Socket) = socket.getOutputStream()

    /**
     * Called when the SOCKS listener closes an accepted socket. Its peer port
     * is the local ephemeral port of the JSch-owned socket.
     */
    fun closePeerPort(remotePort: Int) {
        val socket = synchronized(lock) { socketsByLocalPort[remotePort] }
        socket?.let(::closeQuietly)
    }

    /** Safe to call from a cancellation signal: no socket I/O. */
    fun seal() = synchronized(lock) {
        sealed = true
        checkTermination()
    }

    override fun close() {
        val snapshot = synchronized(lock) {
            sealed = true
            checkTermination()
            sockets.toList()
        }
        snapshot.forEach(::closeQuietly)
    }

    fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean =
        terminated.await(timeout, unit)

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: IOException) {
            // A failed close remains tracked; never claim full retirement.
        }
    }
}
