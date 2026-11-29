package net.isaeff.android.asproxy

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SshGenerationFencingTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun sealedOldFactoryCannotConnectToReplacementListener() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val first = ServerSocket(0, 16, loopback)
        val port = first.localPort
        val old = ForwardedSocketFactory(port, beforeConnect = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        })
        val thread = Thread {
            try {
                old.createSocket("127.0.0.1", port).close()
                failure.set(AssertionError("Old factory connected"))
            } catch (e: Throwable) { failure.set(e) }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, old.snapshot().creating)
            assertEquals(1, old.snapshot().sockets)
            old.seal()
            old.close()
            assertEquals(0, old.snapshot().sockets)
            assertFalse("Still waiting for in-flight factory call",
                old.awaitTermination(10, TimeUnit.MILLISECONDS))
            first.close()
            ServerSocket().use { replacement ->
                replacement.reuseAddress = true
                replacement.bind(InetSocketAddress(loopback, port))
                replacement.soTimeout = 200
                release.countDown()
                thread.join(5000)
                assertFalse(thread.isAlive)
                assertTrue(failure.get() is SocketException)
                assertTrue(old.awaitTermination(5, TimeUnit.SECONDS))
                try {
                    old.createSocket("127.0.0.1", port).close()
                    fail("Retired factory accepted new work")
                } catch (_: SocketException) { }
                try {
                    replacement.accept().close()
                    fail("Old channel entered new listener")
                } catch (_: SocketTimeoutException) { }
                ForwardedSocketFactory(port).use { fresh ->
                    fresh.createSocket("127.0.0.1", port).use {
                        replacement.accept().close()
                    }
                }
            }
        } finally {
            release.countDown()
            old.close()
            first.close()
            thread.join(5000)
        }
    }

    @Test fun ordinaryStreamCloseReturnsForwardedSocketCapacity() {
        ServerSocket(0, 16, loopback).use { listener ->
            listener.soTimeout = 5000
            val factory = ForwardedSocketFactory(listener.localPort, capacity = 1)
            try {
                repeat(20) {
                    val client = factory.createSocket("127.0.0.1", listener.localPort)
                    listener.accept().use { peer ->
                        peer.soTimeout = 5000
                        assertEquals(1, factory.snapshot().sockets)
                        try {
                            factory.createSocket("127.0.0.1", listener.localPort).close()
                            fail("Factory exceeded its bound")
                        } catch (_: SocketException) { }
                        // JSch closes channel streams, rather than calling
                        // Socket.close() directly.
                        if (it % 2 == 0) client.getInputStream().close()
                        else client.getOutputStream().close()
                        assertTrue(client.isClosed)
                        assertEquals(-1, peer.getInputStream().read())
                        assertEquals(0, factory.snapshot().sockets)
                    }
                }
                val active = factory.createSocket("127.0.0.1", listener.localPort)
                listener.accept().use { peer ->
                    peer.soTimeout = 5000
                    factory.close()
                    assertTrue(active.isClosed)
                    assertEquals(-1, peer.getInputStream().read())
                    assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
                }
            } finally {
                factory.close()
            }
        }
    }

    @Test fun threadCreatedBeforeSealCannotStartAfterSeal() {
        val factory = SshGenerationThreads()
        val ran = CountDownLatch(1)
        val late = factory.newThread { ran.countDown() }
        factory.seal()
        assertTrue(factory.awaitTermination(10, TimeUnit.MILLISECONDS))
        try {
            late.start()
            fail("Preallocated old thread started")
        } catch (_: RejectedExecutionException) { }
        try {
            factory.newThread { ran.countDown() }
            fail("Sealed factory created a new thread")
        } catch (_: RejectedExecutionException) { }
        assertEquals(1L, ran.count)
        assertEquals(0, factory.liveCount())
    }

    @Test fun liveLibraryThreadMustActuallyTerminateBeforeRetirement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factory = SshGenerationThreads()
        val thread = factory.newThread {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            factory.seal()
            assertEquals(1, factory.liveCount())
            assertFalse(factory.awaitTermination(20, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            thread.join(5000)
        }
        assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(0, factory.liveCount())
    }
}
