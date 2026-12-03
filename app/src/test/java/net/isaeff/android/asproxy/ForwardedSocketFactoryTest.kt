package net.isaeff.android.asproxy

import com.jcraft.jsch.CloseAwareSocket
import java.io.DataInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ForwardedSocketFactoryTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test fun socksRegistryFinalizationClosesItsMatchingForwardedSocket() {
        val proxy = Socks5ProxyServer(port = 0)
        proxy.start()
        val factory = ForwardedSocketFactory(proxy.boundPort)
        proxy.onClientClosed = factory::closePeerPort
        val socket = factory.createSocket("127.0.0.1", proxy.boundPort)
        socket.soTimeout = 5_000
        val closeNotified = CountDownLatch(1)
        (socket as CloseAwareSocket).setCloseListener(Runnable { closeNotified.countDown() })

        try {
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            socket.getOutputStream().flush()
            assertEquals(0x05, socket.getInputStream().read())
            assertEquals(0x00, socket.getInputStream().read())

            proxy.close()
            assertTrue("SOCKS owner close must wake the JSch channel",
                closeNotified.await(5, TimeUnit.SECONDS))
            assertTrue(socket.isClosed)
            assertEquals(0, factory.snapshot().sockets)
        } finally {
            proxy.close()
            factory.seal()
        }
        assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test fun halfCloseTimeoutClosesTheMatchingForwardedSocket() {
        ServerSocket(0, 16, loopback).use { target ->
            val acceptedTarget = AtomicReference<Socket?>()
            val targetAccepted = CountDownLatch(1)
            val targetEof = CountDownLatch(1)
            val releaseTarget = CountDownLatch(1)
            val targetThread = Thread {
                val peer = target.accept()
                acceptedTarget.set(peer)
                targetAccepted.countDown()
                if (peer.getInputStream().read() == -1) targetEof.countDown()
                releaseTarget.await()
            }.apply { isDaemon = true; start() }

            val proxy = Socks5ProxyServer(
                port = 0,
                halfCloseIdleMs = 100L,
                scanIntervalMs = 10L
            )
            proxy.start()
            val factory = ForwardedSocketFactory(proxy.boundPort)
            proxy.onClientClosed = factory::closePeerPort
            val socket = factory.createSocket("127.0.0.1", proxy.boundPort)
            socket.soTimeout = 5_000
            val closeNotified = CountDownLatch(1)
            (socket as CloseAwareSocket).setCloseListener(Runnable { closeNotified.countDown() })

            try {
                val input = DataInputStream(socket.getInputStream())
                socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                socket.getOutputStream().flush()
                assertEquals(0x05, input.readUnsignedByte())
                assertEquals(0x00, input.readUnsignedByte())

                val port = target.localPort
                socket.getOutputStream().write(byteArrayOf(
                    0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1,
                    (port ushr 8).toByte(), port.toByte()
                ))
                socket.getOutputStream().flush()
                val reply = ByteArray(10)
                input.readFully(reply)
                assertEquals(0x05, reply[0].toInt() and 0xff)
                assertEquals(0x00, reply[1].toInt() and 0xff)
                assertTrue(targetAccepted.await(5, TimeUnit.SECONDS))

                // Client-first half-close: target receives EOF but deliberately
                // keeps its output open so the SOCKS idle deadline must abort it.
                socket.shutdownOutput()
                assertTrue("Target did not receive the propagated EOF",
                    targetEof.await(5, TimeUnit.SECONDS))
                assertTrue("Half-close timeout did not retire the paired JSch socket",
                    closeNotified.await(5, TimeUnit.SECONDS))
                assertTrue(socket.isClosed)
                val terminationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (proxy.terminationCount(Socks5ProxyServer.CloseReason.HALF_CLOSE_TIMEOUT) == 0L &&
                    System.nanoTime() - terminationDeadline < 0L) {
                    Thread.sleep(10)
                }
                assertEquals(1L, proxy.terminationCount(Socks5ProxyServer.CloseReason.HALF_CLOSE_TIMEOUT))
            } finally {
                proxy.close()
                factory.close()
                releaseTarget.countDown()
                acceptedTarget.get()?.close()
                targetThread.join(5_000)
            }
            assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun unsupportedSocksMethodReplyDrainsBeforeForwardedSocketRetirement() {
        val proxy = Socks5ProxyServer(port = 0)
        proxy.start()
        val factory = ForwardedSocketFactory(proxy.boundPort)
        proxy.onClientClosed = factory::closePeerPort
        val socket = factory.createSocket("127.0.0.1", proxy.boundPort)
        socket.soTimeout = 5_000

        try {
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x02))
            socket.getOutputStream().flush()
            assertEquals(0x05, socket.getInputStream().read())
            assertEquals(0xff, socket.getInputStream().read())
            // The accepted SOCKS socket has now closed gracefully. The
            // response must be readable before the JSch side is retired.
            assertEquals(-1, socket.getInputStream().read())
            assertFalse("A graceful negotiation close must not abort the owner socket",
                socket.isClosed)
        } finally {
            socket.close()
            proxy.close()
            factory.close()
        }
        assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test fun socksAdmissionRejectionClosesTheMatchingForwardedSocket() {
        val proxy = Socks5ProxyServer(port = 0, maxConnections = 1)
        proxy.start()
        val factory = ForwardedSocketFactory(proxy.boundPort)
        proxy.onClientClosed = factory::closePeerPort
        val first = factory.createSocket("127.0.0.1", proxy.boundPort)
        first.soTimeout = 5_000
        val secondClosed = CountDownLatch(1)

        try {
            first.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            first.getOutputStream().flush()
            assertEquals(0x05, first.getInputStream().read())
            assertEquals(0x00, first.getInputStream().read())

            var second: Socket? = null
            var rejectedDuringConnect = false
            try {
                second = factory.createSocket("127.0.0.1", proxy.boundPort)
            } catch (_: java.net.SocketException) {
                // The accept thread may reject and close the socket before
                // connect() returns. In that case the factory must fail the
                // open rather than return an already-retired socket to JSch.
                rejectedDuringConnect = true
            }
            if (second != null) {
                (second as CloseAwareSocket).setCloseListener(Runnable { secondClosed.countDown() })
                assertTrue("Capacity rejection must retire only the rejected channel",
                    secondClosed.await(5, TimeUnit.SECONDS))
                assertTrue(second.isClosed)
            } else {
                assertTrue("A rejected socket may fail while connect is in flight",
                    rejectedDuringConnect)
            }
            assertFalse(first.isClosed)
            assertEquals("Only the original admitted SOCKS connection remains tracked",
                1, factory.snapshot().sockets)
        } finally {
            proxy.close()
            factory.seal()
        }
        assertTrue(proxy.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test fun peerConnectionCloseClosesOnlyItsTrackedJschSocketAndNotifiesOwner() {
        ServerSocket(0, 16, loopback).use { listener ->
            val accepted = AtomicReference<Socket?>()
            val acceptedLatch = CountDownLatch(1)
            val acceptor = Thread {
                try {
                    accepted.set(listener.accept())
                } finally {
                    acceptedLatch.countDown()
                }
            }.apply { isDaemon = true; start() }

            val factory = ForwardedSocketFactory(listener.localPort)
            val socket = factory.createSocket("127.0.0.1", listener.localPort)
            val closeNotified = CountDownLatch(1)
            (socket as CloseAwareSocket).setCloseListener(Runnable { closeNotified.countDown() })
            val sourcePort = socket.localPort
            assertTrue(sourcePort in 1..65535)
            assertTrue(acceptedLatch.await(5, TimeUnit.SECONDS))

            try {
                factory.closePeerPort(sourcePort + 1)
                assertFalse("A different peer port must not close this socket", socket.isClosed)

                factory.closePeerPort(sourcePort)
                assertTrue("The owning SOCKS connection must close its JSch socket",
                    closeNotified.await(5, TimeUnit.SECONDS))
                assertTrue(socket.isClosed)
                assertEquals(0, factory.snapshot().sockets)
            } finally {
                factory.seal()
                accepted.get()?.close()
                acceptor.join(5000)
            }
            assertTrue(factory.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
