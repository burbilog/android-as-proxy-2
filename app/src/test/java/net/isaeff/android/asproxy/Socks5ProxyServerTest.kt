package net.isaeff.android.asproxy

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

class Socks5ProxyServerTest {
    private val proxies = mutableListOf<Socks5ProxyServer>()

    @After fun tearDown() {
        proxies.forEach { it.close() }
    }

    private fun startProxy(): Socks5ProxyServer =
        Socks5ProxyServer(port = 0).also { it.start(); proxies.add(it) }

    private fun connect(proxy: Socks5ProxyServer, host: String, port: Int, domain: Boolean): Socket =
        connect(Socket("127.0.0.1", proxy.boundPort), host, port, domain)

    private fun connect(client: Socket, host: String, port: Int, domain: Boolean): Socket {
        client.soTimeout = 10_000
        val out = client.getOutputStream()
        val input = DataInputStream(client.getInputStream())
        out.write(byteArrayOf(5, 1, 0))
        out.flush()
        assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also { input.readFully(it) })
        val target = if (domain) {
            val bytes = host.toByteArray(Charsets.US_ASCII)
            byteArrayOf(5, 1, 0, 3, bytes.size.toByte()) + bytes
        } else {
            val raw = InetAddress.getByName(host).address
            byteArrayOf(5, 1, 0, if (raw.size == 16) 4 else 1) + raw
        }
        out.write(target + byteArrayOf((port ushr 8).toByte(), port.toByte()))
        out.flush()
        val response = ByteArray(4).also { input.readFully(it) }
        assertEquals("SOCKS CONNECT failed with code ${response[1]}", 0, response[1].toInt())
        val addressLength = when (response[3].toInt()) {
            1 -> 4
            4 -> 16
            else -> error("unexpected address type")
        }
        input.readFully(ByteArray(addressLength + 2))
        return client
    }

    private fun directClient(proxy: Socks5ProxyServer): Socket {
        val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val remote = Socket("127.0.0.1", listener.localPort)
        val local = listener.accept()
        listener.close()
        val endpoint = object : Socks5ProxyServer.ClientEndpoint {
            override fun prepare(handshakeTimeoutMs: Int) {
                local.tcpNoDelay = true
                local.keepAlive = true
                local.soTimeout = handshakeTimeoutMs
            }
            override fun finishHandshake() { local.soTimeout = 0 }
            override fun getInputStream() = local.getInputStream()
            override fun getOutputStream() = local.getOutputStream()
            override fun shutdownOutput() = local.shutdownOutput()
            override fun close() = local.close()
        }
        if (!proxy.admitDirect(endpoint)) {
            remote.close()
            endpoint.close()
            throw AssertionError("Direct endpoint was rejected")
        }
        return remote
    }

    private fun readFully(socket: Socket, size: Int): ByteArray =
        ByteArray(size).also { DataInputStream(socket.getInputStream()).readFully(it) }

    private fun assertEof(socket: Socket) {
        assertEquals(-1, socket.getInputStream().read())
    }

    @Test fun domainConnectAndLargeFullDuplexTransfer() {
        val echoServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            echoServer.use { listener ->
                listener.accept().use { peer ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = peer.getInputStream().read(buf)
                        if (n < 0) break
                        peer.getOutputStream().write(buf, 0, n)
                    }
                    peer.shutdownOutput()
                }
            }
        }.apply { start() }

        val payload = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val proxy = startProxy()
        connect(proxy, "localhost", echoServer.localPort, true).use { proxyClient ->
            val sender = Thread {
                proxyClient.getOutputStream().write(payload)
                proxyClient.shutdownOutput()
            }.apply { start() }
            val received = proxyClient.getInputStream().readBytes()
            sender.join(10_000)
            assertFalse("upload thread hung", sender.isAlive)
            assertArrayEquals(payload, received)
        }
        echoThread.join(10_000)
        assertFalse("echo server hung", echoThread.isAlive)
        assertEquals(payload.size.toLong(), proxy.bytesToInternet)
        assertEquals(payload.size.toLong(), proxy.bytesFromInternet)
    }

    @Test fun directChannelIngressPreservesHalfCloseAndSharesLocalListenerCapacity() {
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1)
            .also { it.start(); proxies.add(it) }
        val request = ByteArray(4096) { (it * 17 + 3).toByte() }
        val response = ByteArray(8192) { (it * 31 + 7).toByte() }

        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            val clientFirst = directClient(proxy)
            try {
                awaitCondition { proxy.admittedConnections == 1 }
                Socket("127.0.0.1", proxy.boundPort).use { excess ->
                    excess.soTimeout = 2_000
                    excess.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertEof(excess)
                }
                awaitCondition { proxy.rejectedConnections == 1L }

                val targetTask = FutureTask<Unit> {
                    target.accept().use { peer ->
                        peer.soTimeout = 5_000
                        assertArrayEquals(request, readFully(peer, request.size))
                        assertEof(peer)
                        peer.getOutputStream().write(response)
                        peer.getOutputStream().flush()
                        peer.shutdownOutput()
                    }
                }
                Thread(targetTask, "direct-half-close-client-first").start()
                connect(clientFirst, "127.0.0.1", target.localPort, domain = false)
                clientFirst.getOutputStream().write(request)
                clientFirst.getOutputStream().flush()
                clientFirst.shutdownOutput()
                assertArrayEquals(response, readFully(clientFirst, response.size))
                assertEof(clientFirst)
                targetTask.get(5, TimeUnit.SECONDS)
            } finally {
                clientFirst.close()
            }
            awaitCondition { proxy.admittedConnections == 0 }

            val targetFirst = directClient(proxy)
            try {
                val targetTask = FutureTask<Unit> {
                    target.accept().use { peer ->
                        peer.soTimeout = 5_000
                        peer.getOutputStream().write(response)
                        peer.getOutputStream().flush()
                        peer.shutdownOutput()
                        assertArrayEquals(request, readFully(peer, request.size))
                        assertEof(peer)
                    }
                }
                Thread(targetTask, "direct-half-close-target-first").start()
                connect(targetFirst, "127.0.0.1", target.localPort, domain = false)
                assertArrayEquals(response, readFully(targetFirst, response.size))
                assertEof(targetFirst)
                targetFirst.getOutputStream().write(request)
                targetFirst.getOutputStream().flush()
                targetFirst.shutdownOutput()
                targetTask.get(5, TimeUnit.SECONDS)
            } finally {
                targetFirst.close()
            }
        }
        awaitCondition { proxy.admittedConnections == 0 }

        // The stable Android-local TCP SOCKS endpoint remains available and
        // consumes the same admission budget as forwarded SSH channels.
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            val echoTask = FutureTask<Unit> {
                target.accept().use { peer ->
                    peer.soTimeout = 5_000
                    val payload = byteArrayOf(1, 2, 3, 4)
                    assertArrayEquals(payload, readFully(peer, payload.size))
                    assertEof(peer)
                    peer.getOutputStream().write(payload)
                    peer.shutdownOutput()
                }
            }
            Thread(echoTask, "local-socks-half-close").start()
            connect(proxy, "127.0.0.1", target.localPort, domain = false).use { local ->
                val payload = byteArrayOf(1, 2, 3, 4)
                local.getOutputStream().write(payload)
                local.shutdownOutput()
                assertArrayEquals(payload, readFully(local, payload.size))
                assertEof(local)
            }
            echoTask.get(5, TimeUnit.SECONDS)
        }
        assertEquals(0, proxy.snapshot().directClients)
        assertTrue(proxy.snapshot().invariantHolds())
    }

    @Test fun incompleteSocksHandshakeTimesOutAndReleasesSlot() {
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            handshakeTimeoutMs = 200).also { it.start(); proxies.add(it) }
        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 2_000
            client.getOutputStream().write(byteArrayOf(5, 1))
            assertEquals(-1, client.getInputStream().read())
        }
        // Socket EOF and registry finalization can occur a few instructions apart.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var reused = false
        while (!reused && System.nanoTime() < deadline) {
            try {
                Socket("127.0.0.1", proxy.boundPort).use { client ->
                    client.soTimeout = 500
                    client.getOutputStream().write(byteArrayOf(5, 1, 2))
                    if (client.getInputStream().read() == 5) {
                        assertEquals(255, client.getInputStream().read())
                        reused = true
                    }
                }
            } catch (_: java.io.IOException) { }
            if (!reused) Thread.sleep(10)
        }
        assertTrue("Incomplete handshake must free its connection slot", reused)
    }

    @Test fun ipv6LiteralConnectWhenLoopbackSupported() {
        val address = InetAddress.getByName("::1")
        val echoServer = try {
            ServerSocket(0, 16, address)
        } catch (e: java.io.IOException) {
            org.junit.Assume.assumeNoException(e)
            return
        }
        echoServer.use { listener ->
            listener.soTimeout = 5_000
            val echoThread = Thread {
                listener.accept().use { peer ->
                    peer.soTimeout = 5_000
                    val data = ByteArray(4)
                    DataInputStream(peer.getInputStream()).readFully(data)
                    peer.getOutputStream().write(data)
                }
            }.apply { isDaemon = true; start() }
            val proxy = startProxy()
            connect(proxy, "::1", listener.localPort, domain = false).use { client ->
                client.getOutputStream().write(byteArrayOf(1, 2, 3, 4))
                assertArrayEquals(byteArrayOf(1, 2, 3, 4),
                    ByteArray(4).also { DataInputStream(client.getInputStream()).readFully(it) })
            }
            echoThread.join(5_000)
            assertFalse(echoThread.isAlive)
        }
    }

    @Test fun rejectsUnsupportedCommands() {
        val proxy = startProxy()
        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 5_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
            // UDP ASSOCIATE is unsupported and must not create any listener.
            output.write(byteArrayOf(5, 3, 0, 1, 127, 0, 0, 1, 0, 53))
            output.flush()
            val reply = ByteArray(10).also(input::readFully)
            assertEquals(5, reply[0].toInt())
            assertEquals(7, reply[1].toInt())
        }
    }

    @Test fun rejectsUnknownAuthenticationMethod() {
        val proxy = startProxy()
        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(byteArrayOf(5, 1, 2))
            val response = ByteArray(2).also { DataInputStream(client.getInputStream()).readFully(it) }
            assertArrayEquals(byteArrayOf(5, 0xff.toByte()), response)
        }
    }

    @Test fun stalledResponseAfterRequestEofReleasesConnectionSlot() {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val peerThread = Thread {
            server.use { listener ->
                listener.accept().use { peer ->
                    // Read the client's clean half-close, then deliberately
                    // stall the reply without any bytes until proxy times out.
                    while (peer.getInputStream().read() >= 0) { }
                    Thread.sleep(2_000)
                }
            }
        }.apply { isDaemon = true; start() }
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            halfCloseIdleMs = 300L, scanIntervalMs = 50L).also {
                it.start(); proxies.add(it)
            }
        connect(proxy, "127.0.0.1", server.localPort, domain = false).use { client ->
            client.shutdownOutput()
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < limit && proxy.admittedConnections > 0) Thread.sleep(25)
            assertEquals("Stalled half-closed stream must free SOCKS slot", 0, proxy.admittedConnections)
        }
        peerThread.join(4_000)
        assertFalse(peerThread.isAlive)
    }

    @Test fun overCapacityConnectionsAreCountedAndDoNotCrashAcceptLoop() {
        val warnings = mutableListOf<Long>()
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            onConnectionLimit = { synchronized(warnings) { warnings.add(it) } })
            .also { it.start(); proxies.add(it) }
        Socket("127.0.0.1", proxy.boundPort).use { first ->
            // Hold the only registry slot in the 15-second SOCKS handshake.
            first.soTimeout = 2_000
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < limit && proxy.admittedConnections != 1) Thread.sleep(10)
            assertEquals(1, proxy.admittedConnections)
            Socket("127.0.0.1", proxy.boundPort).use { second ->
                second.soTimeout = 2_000
                val byte = second.getInputStream().read()
                assertEquals("Over-capacity connection must be closed", -1, byte)
            }
            assertEquals(1L, proxy.rejectedConnections)
            awaitCondition { synchronized(warnings) { warnings.toList() == listOf(1L) } }
        }
    }

    @Test fun rejectedResponsePumpDoesNotEscapeWorkerOrLeakConnection() {
        val submissions = AtomicInteger()
        val firstWorkerDone = CountDownLatch(1)
        val uncaught = LinkedBlockingQueue<Throwable>()
        // The first execute accepts the client; the second is the response
        // pump's submit. Reject it deterministically, as shutdownNow() can.
        val executor = object : ThreadPoolExecutor(
            0, Int.MAX_VALUE, 60L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
            { task -> Thread(task, "AAP2-test-socks").apply {
                isDaemon = true
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
                    uncaught.offer(e)
                }
            } }
        ) {
            override fun execute(command: Runnable) {
                if (submissions.incrementAndGet() == 2)
                    throw RejectedExecutionException("simulated concurrent shutdown")
                super.execute(command)
            }
            override fun afterExecute(r: Runnable, t: Throwable?) {
                super.afterExecute(r, t)
                firstWorkerDone.countDown()
            }
        }
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                workerExecutor = executor).also { it.start(); proxies.add(it) }
            try {
                connect(proxy, "127.0.0.1", listener.localPort, false).use { client ->
                    listener.accept().use { peer ->
                        peer.soTimeout = 5_000
                        assertEquals(-1, client.getInputStream().read())
                        assertEquals(-1, peer.getInputStream().read())
                    }
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (proxy.activeConnections != 0 && System.nanoTime() < deadline)
                    Thread.sleep(10)
                assertEquals(0, proxy.activeConnections)
                assertTrue(firstWorkerDone.await(5, TimeUnit.SECONDS))
                // The worker's finally must have returned the registry slot.
                Socket("127.0.0.1", proxy.boundPort).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertArrayEquals(byteArrayOf(5, 0),
                        ByteArray(2).also(DataInputStream(client.getInputStream())::readFully))
                }
            } finally {
                proxy.close()
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            }
            assertNull("Worker exception must not reach Android's uncaught handler",
                uncaught.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(0, proxy.activeConnections)
        }
    }

    @Test fun closeDuringActiveTransferClosesBothSides() {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { listener ->
            val proxy = startProxy()
            listener.soTimeout = 5_000
            connect(proxy, "127.0.0.1", listener.localPort, false).use { client ->
                listener.accept().use { peer ->
                    peer.soTimeout = 5_000
                    client.getOutputStream().write(42)
                    assertEquals(42, peer.getInputStream().read())
                    proxy.close()
                    assertEquals(-1, client.getInputStream().read())
                    assertEquals(-1, peer.getInputStream().read())
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (proxy.activeConnections != 0 && System.nanoTime() < deadline)
                        Thread.sleep(10)
                    assertEquals(0, proxy.activeConnections)
                }
            }
        }
    }

    @Test fun multipleConnectionsDoNotShareAThroughputCap() {
        val echoServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newFixedThreadPool(8)
        try {
            val serverJob = executor.submit {
                repeat(4) {
                    val peer = echoServer.accept()
                    executor.execute {
                        peer.use {
                            val buffer = ByteArray(16384)
                            while (true) {
                                val len = it.getInputStream().read(buffer)
                                if (len == -1) break
                                it.getOutputStream().write(buffer, 0, len)
                            }
                            it.shutdownOutput()
                        }
                    }
                }
            }
            val proxy = startProxy()
            val futures = (0 until 4).map { idx ->
                executor.submit<Boolean> {
                    val bytes = ByteArray(128 * 1024) { (it + idx).toByte() }
                    connect(proxy, "127.0.0.1", echoServer.localPort, false).use { client ->
                        val sender = Thread {
                            client.getOutputStream().write(bytes)
                            client.shutdownOutput()
                        }.apply { start() }
                        val echoed = client.getInputStream().readBytes()
                        sender.join(5000)
                        !sender.isAlive && bytes.contentEquals(echoed)
                    }
                }
            }
            for (future in futures) assertTrue(future.get(15, TimeUnit.SECONDS))
            serverJob.get(5, TimeUnit.SECONDS)
        } finally {
            echoServer.close()
            executor.shutdownNow()
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Condition did not become true", condition())
    }

    // Simulate a worker that does not immediately respond to interruption.
    // Still bounded so a failing assertion cannot leave a test thread forever.
    private fun awaitGate(gate: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (gate.count != 0L) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) error("Test gate timed out")
            try {
                if (!gate.await(remaining, TimeUnit.NANOSECONDS)) error("Test gate timed out")
            } catch (_: InterruptedException) { }
        }
    }

    @Test fun shutdownBetweenAcceptAndAdmissionCannotOrphanClient() {
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            beforeAdmission = {
                accepted.countDown()
                awaitGate(release)
            }).also { it.start(); proxies.add(it) }

        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 5_000
            try {
                assertTrue(accepted.await(5, TimeUnit.SECONDS))
                proxy.close()
                assertEquals(0, proxy.admittedConnections)
                assertFalse("Accepted socket still belongs to accept loop",
                    proxy.awaitTermination(50, TimeUnit.MILLISECONDS))
            } finally {
                release.countDown()
            }
            assertEquals(-1, client.getInputStream().read())
            assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(0, proxy.admittedConnections)
            assertEquals(0L, proxy.rejectedConnections)
        }
    }

    @Test fun shutdownAfterPeerRegistrationPreventsLateConnectAndRetainsSlot() {
        val registered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                beforePeerConnect = {
                    registered.countDown()
                    awaitGate(release)
                }).also { it.start(); proxies.add(it) }
            Socket("127.0.0.1", proxy.boundPort).use { client ->
                client.soTimeout = 5_000
                try {
                    client.getOutputStream().write(byteArrayOf(5, 1, 0))
                    val input = DataInputStream(client.getInputStream())
                    assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
                    client.getOutputStream().write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1,
                        (target.localPort ushr 8).toByte(), target.localPort.toByte()))
                    assertTrue(registered.await(5, TimeUnit.SECONDS))
                    proxy.close()
                    assertEquals(-1, input.read())
                    assertEquals("Worker has not exited yet", 1, proxy.admittedConnections)
                    assertFalse(proxy.awaitTermination(50, TimeUnit.MILLISECONDS))
                } finally {
                    release.countDown()
                }
                assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
                assertEquals(0, proxy.admittedConnections)
                target.soTimeout = 200
                try {
                    target.accept().close()
                    fail("Shutdown allowed a late target connection")
                } catch (_: java.net.SocketTimeoutException) { }
            }
        }
    }

    @Test fun shutdownAccountsForQueuedHandlerThatNeverStarts() {
        val occupied = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
        )
        executor.execute {
            occupied.countDown()
            awaitGate(release)
        }
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            workerExecutor = executor).also { it.start(); proxies.add(it) }
        try {
            assertTrue(occupied.await(5, TimeUnit.SECONDS))
            Socket("127.0.0.1", proxy.boundPort).use { client ->
                client.soTimeout = 5_000
                awaitCondition { executor.queue.size == 1 && proxy.admittedConnections == 1 }
                proxy.close()
                assertEquals(-1, client.getInputStream().read())
                assertEquals(0, proxy.admittedConnections)
                assertFalse("Executor still has a running task",
                    proxy.awaitTermination(50, TimeUnit.MILLISECONDS))
            }
        } finally {
            release.countDown()
            proxy.close()
        }
        assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test fun slotStaysOccupiedUntilLastRelayTaskActuallyExits() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        val executor = object : ThreadPoolExecutor(
            0, 2, 60L, TimeUnit.SECONDS, SynchronousQueue<Runnable>()
        ) {
            override fun beforeExecute(t: Thread, r: Runnable) {
                super.beforeExecute(t, r)
                if (runs.incrementAndGet() == 2) {
                    entered.countDown()
                    awaitGate(release)
                }
            }
        }
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5_000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                workerExecutor = executor).also { it.start(); proxies.add(it) }
            try {
                connect(proxy, "127.0.0.1", target.localPort, false).use { client ->
                    target.accept().use { peer ->
                        peer.soTimeout = 5_000
                        assertTrue(entered.await(5, TimeUnit.SECONDS))
                        client.shutdownOutput()
                        assertEquals(-1, peer.getInputStream().read())
                        proxy.close()
                        proxy.close() // Repeated close must not release the slot twice.
                        assertEquals(-1, client.getInputStream().read())
                        assertEquals(1, proxy.admittedConnections)
                        assertFalse(proxy.awaitTermination(50, TimeUnit.MILLISECONDS))
                    }
                }
            } finally {
                release.countDown()
                proxy.close()
            }
            assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(0, proxy.admittedConnections)
            assertEquals(0, proxy.activeConnections)
        }
    }

    @Test fun blockedDnsDoesNotSurviveAsConnectionOrPreventLiteralConnect() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resolver = BoundedDnsResolver(1, lookup = {
            entered.countDown()
            awaitGate(release)
            arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        })
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5000
            val old = Socks5ProxyServer(port = 0, maxConnections = 1,
                dnsResolver = resolver).also { it.start(); proxies.add(it) }
            try {
                Socket("127.0.0.1", old.boundPort).use { client ->
                    client.soTimeout = 5000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 0))
                    assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
                    val host = "blocked.invalid".toByteArray(Charsets.US_ASCII)
                    output.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host +
                        byteArrayOf((target.localPort ushr 8).toByte(), target.localPort.toByte()))
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    old.close()
                    assertEquals(-1, input.read())
                    assertTrue(old.awaitTermination(5, TimeUnit.SECONDS))
                    assertEquals(0, old.admittedConnections)
                    assertEquals(1, resolver.snapshot().detached)
                }
                val replacement = Socks5ProxyServer(port = 0, maxConnections = 1,
                    dnsResolver = resolver).also { it.start(); proxies.add(it) }
                // A replacement generation shares the same exhausted DNS lane.
                // Literal addresses must nevertheless be usable.
                connect(replacement, "127.0.0.1", target.localPort, false).use { client ->
                    target.accept().use { peer ->
                        peer.soTimeout = 5000
                        client.getOutputStream().write(42)
                        assertEquals(42, peer.getInputStream().read())
                    }
                }
                replacement.close()
                assertTrue(replacement.awaitTermination(5, TimeUnit.SECONDS))
                assertEquals(1, resolver.snapshot().outstanding)
            } finally {
                release.countDown()
                old.close()
            }
            awaitCondition { resolver.snapshot().outstanding == 0 }
            // A detached lookup must not create a late destination connection.
            target.soTimeout = 200
            try {
                target.accept().close()
                fail("Late DNS result initiated a connection")
            } catch (_: java.net.SocketTimeoutException) { }
        }
    }

    @Test fun absoluteHandshakeDeadlineCannotBeExtendedByTrickleInput() {
        val clock = java.util.concurrent.atomic.AtomicLong(0)
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
            handshakeTimeoutMs = 15_000, scanIntervalMs = 20,
            nowNs = clock::get).also { it.start(); proxies.add(it) }
        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 5000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also(input::readFully))
            clock.set(TimeUnit.SECONDS.toNanos(10))
            output.write(5) // Beginning of CONNECT request; still incomplete.
            clock.set(TimeUnit.SECONDS.toNanos(16))
            assertEquals(-1, input.read())
            awaitCondition { proxy.admittedConnections == 0 }
            assertEquals(1L, proxy.terminationCount(Socks5ProxyServer.CloseReason.HANDSHAKE_TIMEOUT))
        }
    }

    @Test fun fullyOpenIdleRelaySurvivesElapsedClockJump() {
        val clock = java.util.concurrent.atomic.AtomicLong(0)
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                scanIntervalMs = 20, halfCloseIdleMs = 300,
                nowNs = clock::get).also { it.start(); proxies.add(it) }
            connect(proxy, "127.0.0.1", target.localPort, false).use { client ->
                target.accept().use { peer ->
                    peer.soTimeout = 5000
                    awaitCondition { proxy.activeConnections == 1 }
                    // No write can be in flight after delivery of the CONNECT reply.
                    clock.set(TimeUnit.HOURS.toNanos(12))
                    Thread.sleep(100)
                    client.getOutputStream().write(42)
                    assertEquals(42, peer.getInputStream().read())
                    peer.getOutputStream().write(17)
                    assertEquals(17, client.getInputStream().read())
                }
            }
        }
    }

    @Test fun peerResetClosesSiblingWithoutWaitingForHalfCloseDeadline() {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                halfCloseIdleMs = 180_000L, scanIntervalMs = 50)
                .also { it.start(); proxies.add(it) }
            connect(proxy, "127.0.0.1", target.localPort, false).use { client ->
                target.accept().use { peer ->
                    peer.soTimeout = 5000
                    client.getOutputStream().write(1)
                    assertEquals(1, peer.getInputStream().read())
                    peer.setSoLinger(true, 0)
                }
                try {
                    assertEquals(-1, client.getInputStream().read())
                } catch (e: java.net.SocketException) {
                    // A reset rather than EOF is also valid after aborting.
                }
                awaitCondition { proxy.admittedConnections == 0 }
                assertEquals(1L, proxy.terminationCount(Socks5ProxyServer.CloseReason.READ_ERROR) +
                    proxy.terminationCount(Socks5ProxyServer.CloseReason.WRITE_ERROR))
            }
        }
    }

    @Test fun realBlockedWriteIsClosedAndSlotReturns() {
        ServerSocket().use { target ->
            target.receiveBufferSize = 4096
            target.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            target.soTimeout = 5000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 1,
                writeStallMs = 500, scanIntervalMs = 25)
                .also { it.start(); proxies.add(it) }
            connect(proxy, "127.0.0.1", target.localPort, false).use { client ->
                target.accept().use { peer ->
                    // Do not read or half-close. Fill real TCP buffers; the
                    // scanner must close a blocked write, not merely an idle read.
                    peer.receiveBufferSize = 4096
                    val sender = Thread {
                        try {
                            val buffer = ByteArray(64 * 1024)
                            repeat(1024) { client.getOutputStream().write(buffer) }
                        } catch (_: java.io.IOException) { }
                    }.apply { isDaemon = true; start() }
                    try {
                        awaitCondition { proxy.admittedConnections == 0 }
                        assertEquals(1L, proxy.terminationCount(Socks5ProxyServer.CloseReason.WRITE_STALL))
                    } finally {
                        client.close()
                        sender.join(5000)
                    }
                    assertFalse("Sender still blocked", sender.isAlive)
                }
            }
            proxy.close()
            assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun fullCapacityRelayAndRepeatedWorkerHandoff() {
        ServerSocket(0, 128, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5000
            val proxy = Socks5ProxyServer(port = 0, maxConnections = 64)
                .also { it.start(); proxies.add(it) }
            repeat(3) {
                val clients = mutableListOf<Socket>()
                val peers = mutableListOf<Socket>()
                try {
                    repeat(64) {
                        clients.add(connect(proxy, "127.0.0.1", target.localPort, false))
                        peers.add(target.accept().apply { soTimeout = 5000 })
                    }
                    assertEquals(64, proxy.admittedConnections)
                    for (index in clients.indices) {
                        clients[index].getOutputStream().write(index)
                        peers[index].getOutputStream().write(index)
                    }
                    for (index in clients.indices) {
                        assertEquals(index, peers[index].getInputStream().read())
                        assertEquals(index, clients[index].getInputStream().read())
                        clients[index].shutdownOutput()
                        peers[index].shutdownOutput()
                    }
                } finally {
                    clients.forEach { it.close() }
                    peers.forEach { it.close() }
                }
                awaitCondition { proxy.admittedConnections == 0 }
            }
            assertEquals(0L, proxy.rejectedConnections)
            assertEquals(0L, proxy.terminationCount(Socks5ProxyServer.CloseReason.WORKER_REJECTED))
            proxy.close()
            assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun unexpectedAcceptFailureSignalsSupervisorAndDoesNotSpin() {
        val reported = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val proxy = Socks5ProxyServer(port = 0, beforeAdmission = {
            throw java.io.IOException("fixture accept failure")
        }, onAcceptFailure = {
            calls.incrementAndGet()
            reported.countDown()
        }).also { it.start(); proxies.add(it) }
        Socket("127.0.0.1", proxy.boundPort).use { client ->
            client.soTimeout = 5000
            assertTrue(reported.await(5, TimeUnit.SECONDS))
            assertEquals(-1, client.getInputStream().read())
        }
        assertEquals(1, calls.get())
        assertEquals(0, proxy.admittedConnections)
        proxy.close()
        assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
    }
}
