package net.isaeff.android.asproxy

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class OwnedSshSocketTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun resolver() = BoundedDnsResolver(1, lookup = { arrayOf(loopback) })

    private fun awaitCondition(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < end) Thread.sleep(10)
        assertTrue("Condition did not become true", condition())
    }

    @Test fun inputProgressAgeTracksSuccessfulInboundReadsOnly() {
        val now = AtomicLong(100_000_000L)
        val factory = OwnedSshSocket(resolver(), nowNs = { now.get() })
        val socket = object : Socket() {
            private val input = java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3))
            override fun getInputStream(): java.io.InputStream = input
        }
        val input = factory.getInputStream(socket)
        assertNull(factory.inputProgressAgeMs)

        assertEquals(1, input.read())
        assertEquals(0L, factory.inputProgressAgeMs)

        now.set(150_000_000L)
        val buffer = ByteArray(1)
        assertEquals(1, input.read(buffer, 0, 1))
        assertEquals(0L, factory.inputProgressAgeMs)

        now.set(200_000_000L)
        assertEquals(3, input.read())
        assertEquals(0L, factory.inputProgressAgeMs)

        now.set(250_000_000L)
        assertEquals(-1, input.read())
        assertEquals(50L, factory.inputProgressAgeMs)
    }

    @Test fun closedBeforeCreationNeverAllocatesSocketOrResolvesName() {
        val allocations = AtomicInteger()
        val lookups = AtomicInteger()
        val factory = OwnedSshSocket(BoundedDnsResolver(1, lookup = {
            lookups.incrementAndGet()
            arrayOf(loopback)
        }), newSocket = {
            allocations.incrementAndGet()
            Socket()
        })
        factory.close()
        factory.close()
        try {
            factory.createSocket("unused.invalid", 22)
            fail("Retired transport cannot connect")
        } catch (_: SocketException) { }
        assertEquals(0, allocations.get())
        assertEquals(0, lookups.get())
    }

    @Test fun closeAfterAttachmentPreventsLateTcpConnect() {
        val attached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val raw = Socket()
        val error = AtomicReference<Throwable?>()
        ServerSocket(0, 16, loopback).use { server ->
            val factory = OwnedSshSocket(resolver(), newSocket = { raw }, beforeConnect = {
                attached.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            })
            val caller = Thread {
                try {
                    factory.createSocket("ssh.invalid", server.localPort)
                    error.set(AssertionError("Retired transport connected"))
                } catch (e: Throwable) { error.set(e) }
            }.apply { isDaemon = true; start() }
            try {
                assertTrue(attached.await(5, TimeUnit.SECONDS))
                factory.close()
                assertTrue(raw.isClosed)
            } finally {
                release.countDown()
                factory.close()
            }
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(error.get() is SocketException)
            server.soTimeout = 200
            try {
                server.accept().close()
                fail("Late SSH TCP connect")
            } catch (_: SocketTimeoutException) { }
        }
    }

    @Test fun closeAfterJschHandoffWakesBlockedSocketRead() {
        ServerSocket(0, 16, loopback).use { server ->
            server.soTimeout = 5000
            val factory = OwnedSshSocket(resolver())
            try {
                val socket = factory.createSocket("ssh.invalid", server.localPort)
                server.accept().use { peer ->
                    peer.soTimeout = 5000
                    val started = CountDownLatch(1)
                    val done = CountDownLatch(1)
                    val result = AtomicReference<Throwable?>()
                    val reader = Thread {
                        started.countDown()
                        try {
                            factory.getInputStream(socket).read()
                            result.set(AssertionError("Expected local socket abort"))
                        } catch (e: Throwable) {
                            result.set(e)
                        } finally {
                            done.countDown()
                        }
                    }.apply { isDaemon = true; start() }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    factory.close()
                    assertTrue(done.await(5, TimeUnit.SECONDS))
                    reader.join(5000)
                    assertFalse(reader.isAlive)
                    assertTrue(result.get() is SocketException)
                    assertTrue(socket.isClosed)
                    assertEquals(-1, peer.getInputStream().read())
                }
            } finally {
                factory.close()
            }
        }
    }

    @Test fun cancelledDnsWaitDoesNotFreeRealBudgetOrAllocateSocket() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allocations = AtomicInteger()
        val error = AtomicReference<Throwable?>()
        val lane = BoundedDnsResolver(1, lookup = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            arrayOf(loopback)
        })
        val factory = OwnedSshSocket(lane, newSocket = {
            allocations.incrementAndGet()
            Socket()
        })
        val caller = Thread {
            try {
                factory.createSocket("ssh.invalid", 22)
                error.set(AssertionError("Retired transport connected"))
            } catch (e: Throwable) { error.set(e) }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            factory.close()
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(error.get() is SocketException)
            assertEquals(1, lane.snapshot().outstanding)
            assertEquals(1, lane.snapshot().detached)
            assertEquals(0, allocations.get())
        } finally {
            release.countDown()
            factory.close()
        }
        awaitCondition { lane.snapshot().outstanding == 0 }
        assertEquals(0, allocations.get())
    }

    @Test fun expiredTcpDeadlineClosesAttachedSocketBeforeConnect() {
        val clock = AtomicLong()
        val raw = Socket()
        val factory = OwnedSshSocket(resolver(), connectTimeoutMs = 30_000,
            nowNs = clock::get, newSocket = { raw }, beforeConnect = {
                clock.set(TimeUnit.SECONDS.toNanos(31))
            })
        ServerSocket(0, 16, loopback).use { server ->
            try {
                factory.createSocket("ssh.invalid", server.localPort)
                fail("Expired TCP attempt must fail")
            } catch (_: SocketTimeoutException) { }
            finally { factory.close() }
            assertTrue(raw.isClosed)
            server.soTimeout = 200
            try {
                server.accept().close()
                fail("Expired SSH attempt connected")
            } catch (_: SocketTimeoutException) { }
        }
    }
}
