package net.isaeff.android.asproxy

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BoundedDnsResolverTest {
    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Condition did not become true", condition())
    }

    @Test fun timeoutDoesNotFreeActualResolverBudget() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val resolver = BoundedDnsResolver(1, lookup = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            arrayOf(address)
        })
        try {
            try {
                resolver.resolve("first.invalid", 200)
                fail("Expected DNS timeout")
            } catch (_: SocketTimeoutException) { }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val detached = resolver.snapshot()
            assertEquals(1, detached.outstanding)
            assertEquals(1, detached.detached)
            assertEquals(1L, detached.timeouts)
            repeat(10) {
                try {
                    resolver.resolve("second.invalid", 200)
                    fail("Expected budget exhaustion")
                } catch (_: SocketException) { }
            }
            assertEquals(10L, resolver.snapshot().rejected)
            assertEquals(1, resolver.snapshot().outstanding)
        } finally {
            release.countDown()
        }
        awaitCondition { resolver.snapshot().outstanding == 0 }
        assertEquals(0, resolver.snapshot().detached)
        // Allow the worker to return to the handoff queue after removing
        // the completed request; transient rejection is intentionally safe.
        var resolved = false
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!resolved && System.nanoTime() < deadline) {
            try {
                assertArrayEquals(arrayOf(address), resolver.resolve("third.invalid", 1000))
                resolved = true
            } catch (_: SocketException) { Thread.sleep(10) }
        }
        assertTrue("Resolver did not recover after actual completion", resolved)
    }

    @Test fun interruptedWaiterDetachesWithoutInterruptingResolver() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val resolver = BoundedDnsResolver(1, lookup = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        })
        val caller = Thread {
            try {
                resolver.resolve("blocked.invalid", 15_000)
                failure.set(AssertionError("DNS wait returned normally"))
            } catch (e: Throwable) {
                failure.set(e)
            }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(failure.get() is SocketException)
            assertEquals(1, resolver.snapshot().outstanding)
            assertEquals(1, resolver.snapshot().detached)
        } finally {
            release.countDown()
            caller.interrupt()
        }
        awaitCondition { resolver.snapshot().outstanding == 0 }
        assertEquals(0L, resolver.snapshot().failures)
    }

    @Test fun elapsedDeadlineCanExpireBeforeBlockedResolverReturns() {
        val clock = java.util.concurrent.atomic.AtomicLong()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val userLane = BoundedDnsResolver(1, lookup = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            arrayOf(address)
        })
        val sshLane = BoundedDnsResolver(1, lookup = { arrayOf(address) })
        val error = AtomicReference<Throwable?>()
        val caller = Thread {
            try {
                userLane.resolve("user.invalid", 15_000L, deadlineClock = clock::get)
                error.set(AssertionError("Expected elapsed DNS deadline"))
            } catch (e: Throwable) {
                error.set(e)
            }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Simulate elapsed time advancing across device sleep.
            clock.set(TimeUnit.SECONDS.toNanos(16))
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(error.get() is SocketTimeoutException)
            assertEquals(1, userLane.snapshot().outstanding)
            assertEquals(1, userLane.snapshot().detached)
            // A distinct SSH lane still has capacity while the user lane
            // is exhausted by a non-cooperative platform lookup.
            assertArrayEquals(arrayOf(address), sshLane.resolve("ssh.invalid", 5000))
        } finally {
            release.countDown()
            caller.interrupt()
        }
        awaitCondition { userLane.snapshot().outstanding == 0 }
    }
}
