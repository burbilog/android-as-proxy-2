package net.isaeff.android.asproxy

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal SOCKS5 CONNECT proxy (RFC 1928), intentionally bound to IPv4 loopback.
 *
 * It has no authentication: only the SSH client's local-forwarded connections may reach it.
 * No SOCKS4, BIND, UDP ASSOCIATE, DNS interception or Android-specific dependencies.
 *
 * Each established connection uses two independent, blocking 64 KiB relays. A socket read
 * in one direction never delays the other direction (unlike the old polling SOCKS library).
 */
class Socks5ProxyServer internal constructor(
    private val port: Int = 1080,
    private val maxConnections: Int = 64,
    private val connectTimeoutMs: Int = 15_000,
    private val onConnectionLimit: ((Long) -> Unit)? = null,
    private val halfCloseIdleMs: Long = 180_000L,
    private val readPollMs: Int = 30_000,
    private val handshakeTimeoutMs: Int = 15_000,
    workerExecutor: ExecutorService? = null,
    private val beforeAdmission: (() -> Unit)? = null,
    private val beforePeerConnect: (() -> Unit)? = null,
    private val dnsResolver: BoundedDnsResolver = BoundedDnsResolver.user,
    private val dnsTimeoutMs: Long = 15_000L
) : AutoCloseable {
    init { require(maxConnections > 0); require(dnsTimeoutMs > 0) }

    // All connection ownership, admission and sealing are linearized here.
    // No socket I/O, callbacks or waits while holding this lock.
    private val registryLock = Any()
    private val connections = mutableSetOf<Connection>()
    private var sealed = false
    private var starting = false
    private var shutdownComplete = false
    private val rejectedCounter = AtomicLong()
    val rejectedConnections: Long get() = rejectedCounter.get()

    /** Actual payload bytes sent towards the destination and back to the SOCKS client. */
    private val uplinkCounter = AtomicLong()
    private val downlinkCounter = AtomicLong()
    val bytesToInternet: Long get() = uplinkCounter.get()
    val bytesFromInternet: Long get() = downlinkCounter.get()
    val activeConnections: Int get() = synchronized(registryLock) {
        connections.count { it.relaying }
    }
    internal val admittedConnections: Int get() = synchronized(registryLock) { connections.size }

    private class Connection(val client: Socket) {
        var peer: Socket? = null
        var tasks = 1 // Admission reserves the initial handler before submission.
        var relaying = false
        var closing = false
        var socketsClosed = false
    }
    private val threadNumber = AtomicInteger()
    private val workers = workerExecutor ?: Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "AAP2-socks-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
    }

    @Volatile private var listener: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null

    val boundPort: Int get() = listener?.localPort ?: throw IllegalStateException("Not started")

    fun start() {
        synchronized(registryLock) {
            if (running) return
            check(!sealed && !starting && !workers.isShutdown) { "SOCKS server cannot be started" }
            starting = true
        }
        var socket: ServerSocket? = null
        var published = false
        try {
            val bound = ServerSocket()
            socket = bound
            bound.reuseAddress = true
            bound.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            val thread = Thread({ acceptLoop(bound) }, "AAP2-socks-accept").apply {
                isDaemon = true
            }
            synchronized(registryLock) {
                check(!sealed) { "SOCKS server stopped during start" }
                listener = bound
                running = true
                try {
                    thread.start()
                } catch (e: RuntimeException) {
                    listener = null
                    running = false
                    throw e
                }
                acceptThread = thread
                published = true
            }
        } finally {
            if (!published) try { socket?.close() } catch (_: IOException) { }
            synchronized(registryLock) { starting = false }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            try {
                val client = server.accept()
                var connection: Connection? = null
                var rejected = 0L
                try {
                    beforeAdmission?.invoke()
                    synchronized(registryLock) {
                        if (!sealed) {
                            if (connections.size < maxConnections) {
                                connection = Connection(client).also { connections.add(it) }
                            } else {
                                rejected = rejectedCounter.incrementAndGet()
                            }
                        }
                    }
                } finally {
                    if (connection == null) closeQuietly(client)
                }
                val admitted = connection
                if (admitted == null) {
                    if (rejected != 0L && (rejected == 1L || rejected % 32L == 0L)) {
                        try { onConnectionLimit?.invoke(rejected) }
                        catch (_: RuntimeException) { /* logging cannot break accept */ }
                    }
                    continue
                }
                submitOwned(admitted) { handleClient(admitted) }
            } catch (_: SocketException) {
                if (!running) return
            } catch (_: IOException) {
                if (!running) return
            }
        }
    }

    // execute(), rather than submit(), lets shutdownNow() return our actual
    // queued tasks. A never-started task must settle the same reservation as
    // a running task; interrupting/cancelling it is not proof of completion.
    private inner class OwnedTask(
        private val connection: Connection,
        private val action: () -> Unit
    ) : Runnable {
        private val claimed = AtomicBoolean()

        override fun run() {
            if (!claimed.compareAndSet(false, true)) return
            try {
                if (synchronized(registryLock) { !sealed && !connection.closing }) action()
            } catch (e: Exception) {
                requestClose(connection)
                if (running) java.util.logging.Logger.getLogger("AAP2-SOCKS")
                    .warning("SOCKS worker failed: " + e.javaClass.simpleName)
            } finally {
                finishTask(connection)
            }
        }

        fun discard() {
            if (claimed.compareAndSet(false, true)) {
                requestClose(connection)
                finishTask(connection)
            }
        }
    }

    // The caller already reserved the task under registryLock.
    private fun submitOwned(connection: Connection, action: () -> Unit): Boolean {
        val task = OwnedTask(connection, action)
        return try {
            workers.execute(task)
            true
        } catch (_: RuntimeException) {
            task.discard()
            false
        }
    }

    private fun beginRelay(connection: Connection): Boolean = synchronized(registryLock) {
        if (sealed || connection.closing) return@synchronized false
        connection.relaying = true
        connection.tasks++ // Reserve the response worker before submitting it.
        true
    }

    private fun attachPeer(connection: Connection, peer: Socket): Boolean =
        synchronized(registryLock) {
            if (sealed || connection.closing) return@synchronized false
            check(connection.peer == null)
            connection.peer = peer
            true
        }

    private fun discardPeer(connection: Connection, peer: Socket) {
        closeQuietly(peer)
        synchronized(registryLock) {
            if (connection.peer === peer) connection.peer = null
        }
    }

    private fun finishTask(connection: Connection) {
        val last = synchronized(registryLock) {
            check(connection.tasks > 0)
            connection.tasks--
            finalizeIfComplete(connection)
            connection.tasks == 0
        }
        if (last) requestClose(connection)
    }

    // Only the first closer performs cleanup. The slot stays occupied until
    // both the actual socket-close calls and all task reservations finish.
    private fun requestClose(connection: Connection) {
        val peer = synchronized(registryLock) {
            if (connection.closing) return
            connection.closing = true
            connection.peer
        }
        try {
            closeQuietly(connection.client)
            peer?.let(::closeQuietly)
        } finally {
            synchronized(registryLock) {
                connection.socketsClosed = true
                finalizeIfComplete(connection)
            }
        }
    }

    private fun finalizeIfComplete(connection: Connection) {
        if (connection.tasks == 0 && connection.socketsClosed) {
            check(connections.remove(connection))
        }
    }

    private fun handleClient(connection: Connection) {
        val client = connection.client
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = handshakeTimeoutMs // Handshake only; not a relay idle timeout.
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()

            if (input.readUnsignedByte() != 0x05) return
            val methodCount = input.readUnsignedByte()
            if (methodCount == 0) return
            val methods = ByteArray(methodCount)
            input.readFully(methods)
            if (methods.none { (it.toInt() and 255) == 0x00 }) {
                output.write(byteArrayOf(0x05, 0xff.toByte()))
                output.flush()
                return
            }
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            if (input.readUnsignedByte() != 0x05) return
            val command = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val addressType = input.readUnsignedByte()
            // Numeric SOCKS address types are already resolved. Keep them
            // independent of the process-wide DNS worker budget.
            val literal = when (addressType) {
                0x01 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully))
                0x04 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully))
                else -> null
            }
            val host = when (addressType) {
                0x01, 0x04 -> null
                0x03 -> {
                    val length = input.readUnsignedByte()
                    if (length == 0) {
                        sendFailure(output, 0x08)
                        return
                    }
                    ByteArray(length).also(input::readFully).toString(StandardCharsets.US_ASCII)
                }
                else -> {
                    sendFailure(output, 0x08)
                    return
                }
            }
            val targetPort = input.readUnsignedShort()
            if (command != 0x01) {
                sendFailure(output, 0x07)
                return
            }
            if (targetPort == 0) {
                sendFailure(output, 0x01)
                return
            }

            val peer = try {
                val addresses = if (literal != null) arrayOf(literal)
                    else dnsResolver.resolve(checkNotNull(host), dnsTimeoutMs)
                connectToTarget(connection, addresses, targetPort)
            } catch (e: IOException) {
                sendFailure(output, when (e) {
                    is ConnectException -> 0x05
                    is NoRouteToHostException, is UnknownHostException -> 0x04
                    is SocketTimeoutException -> 0x06
                    else -> 0x01
                })
                return
            }

            val address = peer.localAddress.address
            val type = if (address.size == 4) 0x01 else 0x04
            output.write(byteArrayOf(0x05, 0x00, 0x00, type.toByte()))
            output.write(address)
            output.write((peer.localPort ushr 8) and 255)
            output.write(peer.localPort and 255)
            output.flush()

            // Timeouts only check for a *stalled direction after the other
            // direction reached EOF*. Idle but fully open TCP stays alive.
            client.soTimeout = readPollMs
            peer.soTimeout = readPollMs
            if (!beginRelay(connection)) return
            val uplinkDoneAt = AtomicLong(0L)
            val downlinkDoneAt = AtomicLong(0L)
            if (!submitOwned(connection) {
                    try {
                        copy(peer, client, downlinkCounter, uplinkDoneAt)
                    } finally {
                        downlinkDoneAt.set(System.nanoTime())
                        try { client.shutdownOutput() } catch (_: IOException) { }
                    }
                }) return
            try {
                copy(client, peer, uplinkCounter, downlinkDoneAt)
            } finally {
                uplinkDoneAt.set(System.nanoTime())
                try { peer.shutdownOutput() } catch (_: IOException) { }
            }
        } catch (_: IOException) {
            // Connections may disappear normally at any point during SOCKS negotiation.
        }
    }

    /** Try all resolved addresses within a separate TCP deadline. */
    private fun connectToTarget(connection: Connection, addresses: Array<InetAddress>, port: Int): Socket {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs.toLong())
        var last: IOException? = null
        for (address in addresses) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) break
            val peer = Socket()
            if (!attachPeer(connection, peer)) {
                closeQuietly(peer)
                throw SocketException("SOCKS server stopped")
            }
            try {
                beforePeerConnect?.invoke()
                if (!running) throw SocketException("SOCKS server stopped")
                peer.tcpNoDelay = true
                peer.keepAlive = true
                // Limit an unusable first IPv6 address to 5 seconds.
                peer.connect(InetSocketAddress(address, port),
                    minOf(5000L, remainingMs).coerceAtLeast(1L).toInt())
                return peer
            } catch (e: IOException) {
                last = e
                discardPeer(connection, peer)
                if (!running) throw e
            } catch (e: Exception) {
                // The upstream may not yet have been handed to handleClient().
                discardPeer(connection, peer)
                throw e
            }
        }
        throw last ?: SocketTimeoutException("No usable address before TCP deadline")
    }

    private fun copy(
        source: Socket, destination: Socket, byteCount: AtomicLong,
        oppositeDoneAtNs: AtomicLong
    ) {
        val buffer = ByteArray(64 * 1024)
        var lastProgressNs = System.nanoTime()
        try {
            val input = source.getInputStream()
            val output = destination.getOutputStream()
            while (running) {
                val count = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    val otherFinished = oppositeDoneAtNs.get()
                    if (otherFinished != 0L &&
                        TimeUnit.NANOSECONDS.toMillis(
                            System.nanoTime() - maxOf(lastProgressNs, otherFinished)
                        ) >= halfCloseIdleMs) break
                    continue
                }
                if (count == -1) break
                output.write(buffer, 0, count)
                lastProgressNs = System.nanoTime()
                byteCount.addAndGet(count.toLong())
            }
            output.flush()
        } catch (_: IOException) {
            // Remote closed/reset, or stop() closed sockets.
        }
    }

    private fun sendFailure(output: java.io.OutputStream, code: Int) {
        output.write(byteArrayOf(0x05, code.toByte(), 0, 0x01, 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: IOException) { }
    }

    override fun close() {
        val (server, snapshot) = synchronized(registryLock) {
            if (sealed) return
            sealed = true
            running = false
            val bound = listener
            listener = null
            bound to connections.toList()
        }
        try {
            try { server?.close() } catch (_: IOException) { }
            snapshot.forEach(::requestClose)
            workers.shutdownNow().forEach { task ->
                (task as? OwnedTask)?.discard()
            }
        } finally {
            synchronized(registryLock) { shutdownComplete = true }
        }
    }

    /**
     * Call from a background owner after close(). False means cleanup has
     * not been confirmed; do not interpret it as permission to replace us.
     */
    internal fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
        val deadline = System.nanoTime() + unit.toNanos(timeout)
        val thread = synchronized(registryLock) { acceptThread }
        if (thread != null && thread.isAlive) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return false
            TimeUnit.NANOSECONDS.timedJoin(thread, remaining)
            if (thread.isAlive) return false
        }
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
        if (!workers.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return false
        return synchronized(registryLock) {
            sealed && shutdownComplete && !starting && connections.isEmpty() &&
                acceptThread?.isAlive != true
        }
    }
}
