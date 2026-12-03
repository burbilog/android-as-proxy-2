package net.isaeff.android.asproxy

import com.jcraft.jsch.JSch
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class TransportGenerationTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun awaitCondition(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue("Condition did not become true", condition())
    }

    @Test fun establishmentWatchdogAbortsRealJschReadBeforeAuthentication() {
        val clock = AtomicLong()
        val gen = TransportGeneration(0, clock::get, {}, scanMs = 20)
        gen.startWatchdog()
        ServerSocket(0, 16, loopback).use { silentSsh ->
            silentSsh.soTimeout = 5000
            val session = JSch().getSession("test", "127.0.0.1", silentSsh.localPort)
            session.setSocketFactory(gen.transport)
            session.setThreadFactory(gen.threads)
            session.setConfig("StrictHostKeyChecking", "yes")
            session.setConfig("PreferredAuthentications", "publickey")
            assertTrue(gen.enterPhase(TransportGeneration.Phase.STARTING, 75_000))
            val failure = AtomicReference<Throwable?>()
            val caller = Thread {
                try {
                    session.connect(30_000)
                    failure.set(AssertionError("Unexpected SSH establishment"))
                } catch (e: Throwable) { failure.set(e) }
            }.apply { isDaemon = true; start() }
            try {
                silentSsh.accept().use {
                    awaitCondition { gen.currentPhase == TransportGeneration.Phase.SSH_ESTABLISHMENT }
                    clock.set(TimeUnit.SECONDS.toNanos(31))
                    caller.join(5000)
                    assertFalse("JSch read did not wake after owned socket abort", caller.isAlive)
                    assertNotNull(failure.get())
                    assertFalse(failure.get() is AssertionError)
                    assertEquals(TransportGeneration.StopReason.DEADLINE, gen.stopReason)
                    assertFalse(gen.publishReady { fail("Late READY") })
                }
            } finally {
                gen.requestStop(TransportGeneration.StopReason.STOP)
                caller.join(5000)
                assertFalse(caller.isAlive)
                gen.retire(session, 11010)
            }
            assertEquals(TransportGeneration.Phase.CLOSED, gen.currentPhase)
        }
    }

    @Test fun phaseTransitionCannotPublishReadyAfterDeadlineBeforeScannerWakes() {
        val clock = AtomicLong()
        val gen = TransportGeneration(0, clock::get, {}, scanMs = 500)
        gen.startWatchdog()
        try {
            assertTrue(gen.enterPhase(TransportGeneration.Phase.FORWARDING, 15_000))
            clock.set(TimeUnit.SECONDS.toNanos(16))
            assertFalse(gen.publishReady { fail("Late forward acknowledgement published READY") })
            assertEquals(TransportGeneration.StopReason.DEADLINE, gen.stopReason)
        } finally {
            gen.retire(null, 11010)
        }
    }

    @Test fun readySessionWithoutInboundProgressIsRetiredAfterGrace() {
        val clock = AtomicLong()
        val gen = TransportGeneration(0, clock::get, {}, scanMs = 10)
        gen.startWatchdog()
        var peer: Socket? = null
        try {
            ServerSocket(0, 16, loopback).use { listener ->
                val client = gen.transport.createSocket("127.0.0.1", listener.localPort)
                peer = listener.accept()
                assertTrue(gen.publishReady { })
                gen.setSessionConnected(true)

                // One inbound byte proves that progress is measured at the
                // SocketFactory stream boundary, not inferred from Session state.
                clock.set(TimeUnit.SECONDS.toNanos(1))
                peer!!.getOutputStream().write(0x42)
                peer!!.getOutputStream().flush()
                assertEquals(0x42, gen.transport.getInputStream(client).read())

                // 59,999 ms since the last successful read is still within grace.
                clock.set(TimeUnit.MILLISECONDS.toNanos(60_999L))
                Thread.sleep(30)
                assertNull(gen.stopReason)

                // Once the 60-second backstop expires, the independent watchdog
                // seals the generation even though Session.isConnected is true.
                clock.set(TimeUnit.MILLISECONDS.toNanos(61_001L))
                awaitCondition {
                    gen.stopReason == TransportGeneration.StopReason.SSH_LOST
                }
            }
        } finally {
            gen.retire(null, 11010)
            peer?.close()
        }
        assertEquals(TransportGeneration.Phase.CLOSED, gen.currentPhase)
    }

    @Test fun cleanupStuckRetainsGenerationUntilActualLibraryThreadExit() {
        val clock = AtomicLong()
        val stuck = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gen = TransportGeneration(0, clock::get, { stuck.countDown() },
            scanMs = 20, cleanupMs = 100)
        gen.startWatchdog()
        val library = gen.threads.newThread {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }.apply { isDaemon = true; start() }
        val completed = AtomicBoolean()
        val retiring = Thread {
            gen.retire(null, 11010)
            completed.set(true)
        }.apply { isDaemon = true }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(gen.requestStop(TransportGeneration.StopReason.STOP))
            retiring.start()
            clock.set(TimeUnit.MILLISECONDS.toNanos(101))
            assertTrue(stuck.await(5, TimeUnit.SECONDS))
            assertEquals(TransportGeneration.Phase.CLEANUP_STUCK, gen.currentPhase)
            assertFalse(completed.get())
            assertFalse(gen.publishReady { fail("Retiring generation published READY") })
        } finally {
            release.countDown()
            library.join(5000)
            if (retiring.state == Thread.State.NEW) retiring.start()
            retiring.join(5000)
        }
        assertFalse(retiring.isAlive)
        assertTrue(completed.get())
        assertEquals(TransportGeneration.Phase.CLOSED, gen.currentPhase)
    }

    @Test fun retirementClosesOwnedProxyAndFencesOldForwardFactoryOnSamePort() {
        val first = TransportGeneration(0, System::nanoTime, {})
        first.startWatchdog()
        val forwarded = first.startProxy()
        val port = first.proxy.boundPort
        val socket = forwarded.createSocket("127.0.0.1", port)
        try {
            socket.soTimeout = 5000
            socket.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertEquals(5, socket.getInputStream().read())
            assertEquals(0, socket.getInputStream().read())
        } finally {
            first.retire(null, 11010)
            socket.close()
        }
        assertEquals(TransportGeneration.Phase.CLOSED, first.currentPhase)
        val closed = first.snapshot()
        assertTrue(closed.socks.invariantHolds())
        assertEquals(1L, closed.socks.accepted)
        assertEquals(1L, closed.socks.completed)
        assertEquals(0, closed.socks.occupied)
        assertEquals(closed.socks.limit, closed.socks.free)
        assertEquals(0, closed.socks.clients)
        assertEquals(0, closed.socks.peers)
        assertEquals(0, closed.socks.tasks)
        assertEquals(0, closed.forwarded)
        assertEquals(0, closed.sshThreads)
        assertFalse(closed.socks.listenerRunning)
        val replacement = TransportGeneration(port, System::nanoTime, {})
        replacement.startWatchdog()
        try {
            val fresh = replacement.startProxy()
            try {
                forwarded.createSocket("127.0.0.1", port).close()
                fail("Retired generation reached replacement listener")
            } catch (_: SocketException) { }
            fresh.createSocket("127.0.0.1", port).use {
                it.soTimeout = 5000
                it.getOutputStream().write(byteArrayOf(5, 1, 0))
                assertEquals(5, it.getInputStream().read())
                assertEquals(0, it.getInputStream().read())
            }
        } finally {
            replacement.retire(null, 11010)
        }
    }
}
