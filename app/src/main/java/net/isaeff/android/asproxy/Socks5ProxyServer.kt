package net.isaeff.android.asproxy

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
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
    private val scanIntervalMs: Long = 5_000L,
    private val handshakeTimeoutMs: Int = 15_000,
    workerExecutor: ExecutorService? = null,
    private val beforeAdmission: (() -> Unit)? = null,
    private val beforePeerConnect: (() -> Unit)? = null,
    private val dnsResolver: BoundedDnsResolver = BoundedDnsResolver.user,
    private val dnsTimeoutMs: Long = 15_000L,
    private val writeStallMs: Long = 180_000L,
    private val nowNs: () -> Long = System::nanoTime,
    private val onAcceptFailure: (() -> Unit)? = null,
    // Experimental branch only: retain the TCP entry path unchanged by default.
    private val directIngress: Boolean = false
) : AutoCloseable {
    init {
        require(maxConnections in 1..Int.MAX_VALUE / 2)
        require(dnsTimeoutMs > 0 && connectTimeoutMs > 0 && handshakeTimeoutMs > 0)
        require(scanIntervalMs > 0 && halfCloseIdleMs > 0 && writeStallMs > 0)
    }

    // All connection ownership, admission and sealing are linearized here.
    // No socket I/O, callbacks or waits while holding this lock.
    private val registryLock = Any()
    private val connections = mutableSetOf<Connection>()
    private var sealed = false
    private var closeStarted = false
    private var starting = false
    private var shutdownComplete = false
    private val rejectedCounter = AtomicLong()
    private var acceptedCounter = 0L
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

    internal enum class CloseReason {
        NEGOTIATION_ENDED, HANDSHAKE_TIMEOUT, DNS_FAILED, DNS_TIMEOUT,
        CONNECT_FAILED, CONNECT_TIMEOUT, NORMAL_EOF,
        READ_ERROR, WRITE_ERROR, HALF_CLOSE_ERROR, HALF_CLOSE_TIMEOUT,
        WRITE_STALL, GENERATION_SHUTDOWN, INTERNAL_ERROR, WORKER_REJECTED
    }

    private enum class Phase { HANDSHAKE, RESOLVING, CONNECTING, REPLY, RELAYING }

    private class Direction(now: Long) {
        var writeStartedNs: Long? = null
        var progressNs = now
        var eofNs: Long? = null
    }

    private val terminations = mutableMapOf<CloseReason, Long>()
    internal fun terminationCount(reason: CloseReason): Long = synchronized(registryLock) {
        terminations[reason] ?: 0L
    }

    internal data class Snapshot(
        val limit: Int, val occupied: Int, val free: Int,
        val handshake: Int, val dns: Int, val connect: Int, val reply: Int,
        val relay: Int, val halfClosed: Int, val closing: Int,
        val clients: Int, val peers: Int, val tasks: Int,
        val accepted: Long, val completed: Long, val rejected: Long,
        val oldestMs: Long, val writeAgeMs: Long, val listenerRunning: Boolean,
        val rx: Long, val tx: Long, val terminations: Map<CloseReason, Long>
    ) {
        fun invariantHolds() = occupied in 0..limit && free == limit - occupied &&
            clients in 0..occupied && peers in 0..occupied && tasks in 0..(2 * occupied) &&
            accepted == completed + occupied &&
            handshake + dns + connect + reply + relay + halfClosed + closing == occupied
    }

    internal fun snapshot(): Snapshot = synchronized(registryLock) {
        val now = nowNs()
        fun age(start: Long) = TimeUnit.NANOSECONDS.toMillis((now - start).coerceAtLeast(0L))
        fun count(phase: Phase) = connections.count { !it.closing && it.phase == phase }
        val half = connections.count {
            !it.closing && it.phase == Phase.RELAYING && (it.up.eofNs != null || it.down.eofNs != null)
        }
        Snapshot(maxConnections, connections.size, maxConnections - connections.size,
            count(Phase.HANDSHAKE), count(Phase.RESOLVING), count(Phase.CONNECTING),
            count(Phase.REPLY), count(Phase.RELAYING) - half, half, connections.count { it.closing },
            connections.count { !it.socketsClosed },
            connections.count { !it.socketsClosed && it.peer != null },
            connections.sumOf { it.tasks }, acceptedCounter, terminations.values.sum(),
            rejectedCounter.get(), connections.maxOfOrNull { age(it.acceptedNs) } ?: 0L,
            connections.maxOfOrNull { c ->
                maxOf(c.up.writeStartedNs?.let(::age) ?: 0L, c.down.writeStartedNs?.let(::age) ?: 0L)
            } ?: 0L,
            running && acceptThread?.isAlive == true, bytesFromInternet, bytesToInternet,
            terminations.toMap())
    }

    /** Experimental client endpoint: no fictitious Socket or local TCP hop. */
    internal interface ClientEndpoint : AutoCloseable {
        fun prepare(handshakeTimeoutMs: Int)
        fun finishHandshake()
        fun getInputStream(): InputStream
        fun getOutputStream(): OutputStream
        fun shutdownOutput()
        override fun close()
    }

    private class TcpClient(private val socket: Socket) : ClientEndpoint {
        override fun prepare(handshakeTimeoutMs: Int) {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = handshakeTimeoutMs
        }
        override fun finishHandshake() { socket.soTimeout = 0 }
        override fun getInputStream() = socket.getInputStream()
        override fun getOutputStream() = socket.getOutputStream()
        override fun shutdownOutput() = socket.shutdownOutput()
        override fun close() = socket.close()
    }

    private class Connection(val client: ClientEndpoint, val acceptedNs: Long) {
        var phase = Phase.HANDSHAKE
        var phaseStartedNs = acceptedNs
        val up = Direction(acceptedNs)
        val down = Direction(acceptedNs)
        var reason: CloseReason? = null
        var peer: Socket? = null
        var tasks = 1 // Admission reserves the initial handler before submission.
        var relaying = false
        var closing = false
        var socketsClosed = false
    }
    private val threadNumber = AtomicInteger()
    // At most two owned tasks per registered connection. A bounded queue
    // absorbs the brief handoff after a task returns its registry slot but
    // before the executor's worker is available for its next task.
    private val workerBudget = maxConnections * 2
    private val workers = workerExecutor ?: ThreadPoolExecutor(
        workerBudget, workerBudget, 60L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(workerBudget),
        { runnable -> Thread(runnable, "AAP2-socks-${threadNumber.incrementAndGet()}").apply {
            isDaemon = true
        } }
    ).apply { allowCoreThreadTimeOut(true) }

    @Volatile private var listener: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null
    private var scannerThread: Thread? = null

    val boundPort: Int get() = listener?.localPort ?: throw IllegalStateException("Not started")

    fun start() {
        if (directIngress) {
            synchronized(registryLock) {
                if (running) return
                check(!sealed && !workers.isShutdown)
                val scanner = Thread(::scanLoop, "AAP2-socks-timeouts").apply { isDaemon = true }
                running = true
                try {
                    scanner.start()
                    scannerThread = scanner
                } catch (e: RuntimeException) {
                    running = false
                    throw e
                }
            }
            return
        }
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
            val scanner = Thread(::scanLoop, "AAP2-socks-timeouts").apply { isDaemon = true }
            synchronized(registryLock) {
                check(!sealed) { "SOCKS server stopped during start" }
                listener = bound
                running = true
                try {
                    scanner.start()
                    scannerThread = scanner
                    thread.start()
                } catch (e: RuntimeException) {
                    scanner.interrupt()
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
                                connection = Connection(TcpClient(client), nowNs()).also { connections.add(it) }
                                acceptedCounter++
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
            } catch (_: IOException) {
                val unexpected = synchronized(registryLock) {
                    val failed = !sealed
                    sealed = true
                    running = false
                    failed
                }
                if (unexpected) onAcceptFailure?.invoke()
                return
            }
        }
    }

    /**
     * Experimental channel admission. A true return transfers endpoint ownership
     * even if worker submission fails; false leaves rejection to the caller.
     * prepare (channel confirmation) is run only after reserving the slot.
     * Channel-specific bounded abort/close semantics are a separate gate.
     */
    internal fun admitDirect(client: ClientEndpoint): Boolean {
        check(directIngress)
        var rejected = 0L
        val connection = synchronized(registryLock) {
            if (!running || sealed) null
            else if (connections.size >= maxConnections) {
                rejected = rejectedCounter.incrementAndGet()
                null
            } else Connection(client, nowNs()).also {
                connections.add(it)
                acceptedCounter++
            }
        }
        if (connection == null) {
            if (rejected != 0L && (rejected == 1L || rejected % 32L == 0L)) {
                try { onConnectionLimit?.invoke(rejected) } catch (_: RuntimeException) { }
            }
            return false
        }
        submitOwned(connection) { handleClient(connection) }
        return true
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
                requestClose(connection, CloseReason.INTERNAL_ERROR)
                if (running) java.util.logging.Logger.getLogger("AAP2-SOCKS")
                    .warning("SOCKS worker failed: " + e.javaClass.simpleName)
            } finally {
                finishTask(connection)
            }
        }

        fun discard() {
            if (claimed.compareAndSet(false, true)) {
                requestClose(connection, CloseReason.WORKER_REJECTED)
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
        connection.phase = Phase.RELAYING
        val now = nowNs()
        connection.up.progressNs = now
        connection.down.progressNs = now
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
        val claimed = synchronized(registryLock) {
            check(connection.tasks > 0)
            connection.tasks--
            val close = connection.tasks == 0 && markClosing(connection,
                if (connection.relaying) CloseReason.NORMAL_EOF else CloseReason.NEGOTIATION_ENDED)
            finalizeIfComplete(connection)
            close
        }
        if (claimed) closeOwnedSockets(connection)
    }

    // Only the first closer performs cleanup. The slot stays occupied until
    // both the actual socket-close calls and all task reservations finish.
    private fun requestClose(connection: Connection, reason: CloseReason) {
        val claimed = synchronized(registryLock) { markClosing(connection, reason) }
        if (claimed) closeOwnedSockets(connection)
    }

    // Called only under registryLock. Timeout revalidation and the decision
    // to close are one operation, so a stale observation cannot win later.
    private fun markClosing(connection: Connection, reason: CloseReason): Boolean {
        if (connection.closing) return false
        connection.closing = true
        connection.reason = reason
        return true
    }

    private fun closeOwnedSockets(connection: Connection) {
        val peer = synchronized(registryLock) { connection.peer }
        try {
            if (directIngress) peer?.let(::closeQuietly)
            try { connection.client.close() } catch (_: IOException) { }
            if (!directIngress) peer?.let(::closeQuietly)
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
            val reason = checkNotNull(connection.reason)
            terminations[reason] = (terminations[reason] ?: 0L) + 1
        }
    }

    private fun expired(now: Long, since: Long, budgetMs: Long): Boolean =
        now - since >= TimeUnit.MILLISECONDS.toNanos(budgetMs)

    private fun scanLoop() {
        while (running) {
            try {
                Thread.sleep(scanIntervalMs)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return
            val snapshot = synchronized(registryLock) { connections.toList() }
            for (connection in snapshot) {
                val claimed = synchronized(registryLock) {
                    val reason = timeoutReason(connection, nowNs())
                    reason != null && markClosing(connection, reason)
                }
                if (claimed) closeOwnedSockets(connection)
            }
        }
    }

    private fun timeoutReason(connection: Connection, now: Long): CloseReason? {
        if (connection.closing) return null
        if (connection.phase == Phase.HANDSHAKE &&
            expired(now, connection.acceptedNs, handshakeTimeoutMs.toLong()))
            return CloseReason.HANDSHAKE_TIMEOUT
        if (connection.phase == Phase.CONNECTING &&
            expired(now, connection.phaseStartedNs, connectTimeoutMs.toLong()))
            return CloseReason.CONNECT_TIMEOUT
        for (direction in listOf(connection.up, connection.down)) {
            val started = direction.writeStartedNs
            if (started != null && expired(now, started, writeStallMs))
                return CloseReason.WRITE_STALL
        }
        if (connection.phase == Phase.RELAYING) {
            val upEof = connection.up.eofNs
            val downEof = connection.down.eofNs
            if (upEof != null && downEof == null &&
                expired(now, maxOf(upEof, connection.down.progressNs), halfCloseIdleMs))
                return CloseReason.HALF_CLOSE_TIMEOUT
            if (downEof != null && upEof == null &&
                expired(now, maxOf(downEof, connection.up.progressNs), halfCloseIdleMs))
                return CloseReason.HALF_CLOSE_TIMEOUT
        }
        return null
    }

    private fun enterPhase(connection: Connection, phase: Phase): Boolean {
        val allowed = synchronized(registryLock) {
            if (sealed || connection.closing) return false
            if (connection.phase == Phase.HANDSHAKE &&
                expired(nowNs(), connection.acceptedNs, handshakeTimeoutMs.toLong())) false
            else {
                connection.phase = phase
                connection.phaseStartedNs = nowNs()
                true
            }
        }
        if (!allowed) requestClose(connection, CloseReason.HANDSHAKE_TIMEOUT)
        return allowed
    }

    private fun trackedWrite(
        connection: Connection, direction: Direction,
        failureReason: CloseReason = CloseReason.WRITE_ERROR, action: () -> Unit
    ) {
        synchronized(registryLock) {
            if (sealed || connection.closing) throw SocketException("Connection closing")
            direction.writeStartedNs = nowNs()
        }
        var completed = false
        try {
            action()
            completed = true
        } catch (e: IOException) {
            requestClose(connection, failureReason)
            throw e
        } finally {
            synchronized(registryLock) {
                if (completed) direction.progressNs = nowNs()
                direction.writeStartedNs = null
            }
        }
    }

    private fun handleClient(connection: Connection) {
        val client = connection.client
        try {
            client.prepare(handshakeTimeoutMs)
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()

            if (input.readUnsignedByte() != 0x05) return
            val methodCount = input.readUnsignedByte()
            if (methodCount == 0) return
            val methods = ByteArray(methodCount)
            input.readFully(methods)
            if (methods.none { (it.toInt() and 255) == 0x00 }) {
                trackedWrite(connection, connection.down) {
                    output.write(byteArrayOf(0x05, 0xff.toByte()))
                    output.flush()
                }
                return
            }
            trackedWrite(connection, connection.down) {
                output.write(byteArrayOf(0x05, 0x00))
                output.flush()
            }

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
                        sendFailure(connection, output, 0x08)
                        return
                    }
                    ByteArray(length).also(input::readFully).toString(StandardCharsets.US_ASCII)
                }
                else -> {
                    sendFailure(connection, output, 0x08)
                    return
                }
            }
            val targetPort = input.readUnsignedShort()
            if (command != 0x01) {
                sendFailure(connection, output, 0x07)
                return
            }
            if (targetPort == 0) {
                sendFailure(connection, output, 0x01)
                return
            }

            if (!enterPhase(connection, Phase.RESOLVING)) return
            val peer = try {
                val addresses = if (literal != null) arrayOf(literal)
                    else dnsResolver.resolve(checkNotNull(host), dnsTimeoutMs, deadlineClock = nowNs,
                        cancelled = { synchronized(registryLock) { sealed || connection.closing } })
                if (!enterPhase(connection, Phase.CONNECTING)) return
                connectToTarget(connection, addresses, targetPort)
            } catch (e: IOException) {
                val reason = synchronized(registryLock) {
                    if (connection.phase == Phase.RESOLVING) {
                        if (e is SocketTimeoutException) CloseReason.DNS_TIMEOUT else CloseReason.DNS_FAILED
                    } else {
                        if (e is SocketTimeoutException) CloseReason.CONNECT_TIMEOUT else CloseReason.CONNECT_FAILED
                    }
                }
                if (!enterPhase(connection, Phase.REPLY)) return
                sendFailure(connection, output, when (e) {
                    is ConnectException -> 0x05
                    is NoRouteToHostException, is UnknownHostException -> 0x04
                    is SocketTimeoutException -> 0x06
                    else -> 0x01
                })
                requestClose(connection, reason)
                return
            }

            if (!enterPhase(connection, Phase.REPLY)) return
            val address = peer.localAddress.address
            val type = if (address.size == 4) 0x01 else 0x04
            trackedWrite(connection, connection.down) {
                output.write(byteArrayOf(0x05, 0x00, 0x00, type.toByte()))
                output.write(address)
                output.write((peer.localPort ushr 8) and 255)
                output.write(peer.localPort and 255)
                output.flush()
            }

            // Scanner owns half-close and write deadlines. A fully open
            // idle relay has no read timeout.
            client.finishHandshake()
            peer.soTimeout = 0
            if (!beginRelay(connection)) return
            if (!submitOwned(connection) {
                    copy(connection, TcpClient(peer), client, connection.down, downlinkCounter)
                }) return
            copy(connection, client, TcpClient(peer), connection.up, uplinkCounter)
        } catch (_: SocketTimeoutException) {
            requestClose(connection, CloseReason.HANDSHAKE_TIMEOUT)
        } catch (_: IOException) {
            // A client may disappear during SOCKS negotiation.
            requestClose(connection, CloseReason.NEGOTIATION_ENDED)
        }
    }

    /** Try all resolved addresses within a separate TCP deadline. */
    private fun connectToTarget(connection: Connection, addresses: Array<InetAddress>, port: Int): Socket {
        val deadline = synchronized(registryLock) { connection.phaseStartedNs } +
            TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs.toLong())
        var last: IOException? = null
        for (address in addresses) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - nowNs())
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
                // Recompute after setup, within the absolute phase budget.
                val remaining = deadline - nowNs()
                if (remaining <= 0L) throw SocketTimeoutException("TCP deadline expired")
                peer.connect(InetSocketAddress(address, port),
                    minOf(5000L, TimeUnit.NANOSECONDS.toMillis(remaining)).coerceAtLeast(1L).toInt())
                if (nowNs() - deadline >= 0L) throw SocketTimeoutException("TCP deadline expired")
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
        if (nowNs() - deadline >= 0L) throw SocketTimeoutException("TCP deadline expired")
        throw last ?: SocketTimeoutException("No usable address before TCP deadline")
    }

    private fun copy(
        connection: Connection, source: ClientEndpoint, destination: ClientEndpoint,
        direction: Direction, byteCount: AtomicLong
    ) {
        val buffer = ByteArray(64 * 1024)
        val input = try { source.getInputStream() } catch (_: IOException) {
            requestClose(connection, CloseReason.READ_ERROR)
            return
        }
        val output = try { destination.getOutputStream() } catch (_: IOException) {
            requestClose(connection, CloseReason.WRITE_ERROR)
            return
        }
        while (running) {
            val count = try { input.read(buffer) } catch (_: IOException) {
                requestClose(connection, CloseReason.READ_ERROR)
                return
            }
            if (count < 0) {
                // Only a real EOF propagates a half-close. A reset or write
                // error instead closes both sides and wakes the sibling.
                try {
                    trackedWrite(connection, direction, CloseReason.HALF_CLOSE_ERROR) {
                        destination.shutdownOutput()
                    }
                } catch (_: IOException) {
                    return
                }
                synchronized(registryLock) { direction.eofNs = nowNs() }
                return
            }
            try {
                trackedWrite(connection, direction) {
                    output.write(buffer, 0, count)
                    output.flush()
                    byteCount.addAndGet(count.toLong())
                }
            } catch (_: IOException) {
                return
            }
        }
    }

    private fun sendFailure(connection: Connection, output: java.io.OutputStream, code: Int) {
        trackedWrite(connection, connection.down) {
            output.write(byteArrayOf(0x05, code.toByte(), 0, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
        }
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (_: IOException) { }
    }

    /** Stop admission immediately without doing I/O on a lifecycle callback. */
    internal fun sealAdmission() = synchronized(registryLock) { sealed = true }

    override fun close() {
        val (server, snapshot) = synchronized(registryLock) {
            if (closeStarted) return
            closeStarted = true
            sealed = true
            running = false
            val bound = listener
            listener = null
            bound to connections.filter { markClosing(it, CloseReason.GENERATION_SHUTDOWN) }
        }
        try {
            try { server?.close() } catch (_: IOException) { }
            scannerThread?.interrupt()
            snapshot.forEach(::closeOwnedSockets)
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
        val threads = synchronized(registryLock) { listOfNotNull(acceptThread, scannerThread) }
        for (thread in threads) {
            if (!thread.isAlive) continue
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return false
            TimeUnit.NANOSECONDS.timedJoin(thread, remaining)
            if (thread.isAlive) return false
        }
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
        if (!workers.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return false
        return synchronized(registryLock) {
            sealed && shutdownComplete && !starting && connections.isEmpty() &&
                acceptThread?.isAlive != true && scannerThread?.isAlive != true
        }
    }
}
