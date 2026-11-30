package net.isaeff.android.asproxy

import android.util.Log
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder
import org.junit.Assert.*
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disposable Android A1 qualification, before the JSch service starts.
 * The real RC3 SOCKS parser, DNS resolver, ownership registry and relays
 * operate directly on SSHJ channels. The fixture is not a production
 * lifecycle implementation: channel close/confirm can block, and the
 * rejection packet workaround is deliberately local to this test.
 */
internal object SshjDirectSocksQualification {
    private const val LIMIT = 64
    private const val TIMEOUT = 5000
    private val request = ByteArray(4096) { (it * 17 + 3).toByte() }
    private val response = ByteArray(8192) { (it * 31 + 7).toByte() }

    private fun reject(ssh: SSHClient, channel: Channel.Forwarded) {
        // Diagnostic only: the stock 0.41.2 reject API lacks the final
        // language tag (see the independently reproduced JVM failure).
        ssh.transport.write(SSHPacket(Message.CHANNEL_OPEN_FAILURE)
            .putUInt32FromInt(channel.recipient)
            .putUInt32(OpenFailException.Reason.RESOURCE_SHORTAGE.code.toLong())
            .putString("fixture limit")
            .putString(""))
    }

    private class Endpoint(
        private val ssh: SSHClient,
        private val channel: Channel.Forwarded,
        private val failures: AtomicInteger
    ) : Socks5ProxyServer.ClientEndpoint {
        private var confirmed = false
        private var closed = false

        @Synchronized
        override fun prepare(handshakeTimeoutMs: Int) {
            if (closed) throw IOException("endpoint closed before confirmation")
            try {
                channel.confirm()
                confirmed = true
            } catch (e: Exception) {
                failures.incrementAndGet()
                throw e
            }
        }

        // SSH channel reads are governed by the existing absolute scanner,
        // not by a fictitious socket SO_TIMEOUT.
        override fun finishHandshake() = Unit
        override fun getInputStream() = channel.inputStream
        override fun getOutputStream() = channel.outputStream
        override fun shutdownOutput() = channel.outputStream.close()

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            try {
                if (confirmed) channel.close() else reject(ssh, channel)
            } catch (e: Exception) {
                failures.incrementAndGet()
                throw e
            }
        }
    }

    private fun expect(socket: Socket, bytes: ByteArray) {
        val actual = ByteArray(bytes.size)
        DataInputStream(socket.getInputStream()).readFully(actual)
        assertArrayEquals(bytes, actual)
    }

    private fun send(socket: Socket, bytes: ByteArray) {
        socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
    }

    private fun eof(socket: Socket) {
        assertEquals(-1, socket.getInputStream().read())
    }

    private fun open(profile: DirectBootTunnelProfile.Config): Socket {
        val socket = Socket()
        try {
            // A1 emulator only: 10.0.2.2 maps to CI host loopback.
            socket.connect(InetSocketAddress(profile.host, profile.remotePort), TIMEOUT)
            socket.soTimeout = TIMEOUT
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    private fun greet(socket: Socket) {
        send(socket, byteArrayOf(5, 1, 0))
        expect(socket, byteArrayOf(5, 0))
    }

    private fun connect(socket: Socket, port: Int, domain: Boolean) {
        val address = if (domain) {
            val host = "localhost".toByteArray(Charsets.US_ASCII)
            byteArrayOf(3, host.size.toByte()) + host
        } else byteArrayOf(1, 127, 0, 0, 1)
        send(socket, byteArrayOf(5, 1, 0) + address +
            byteArrayOf((port ushr 8).toByte(), port.toByte()))
        val input = DataInputStream(socket.getInputStream())
        assertEquals(5, input.readUnsignedByte())
        assertEquals("CONNECT reply", 0, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        val type = input.readUnsignedByte()
        val length = when (type) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte()
            else -> error("Invalid bound address type")
        }
        input.readFully(ByteArray(length))
        input.readUnsignedShort()
    }

    private fun idle(proxy: Socks5ProxyServer, ssh: SSHClient, ids: Set<Int>, failures: AtomicInteger) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            val snapshot = proxy.snapshot()
            assertTrue(snapshot.invariantHolds())
            assertEquals("Channel adapter failures", 0, failures.get())
            if (snapshot.occupied == 0 && ids.all { ssh.connection.get(it) == null }) {
                assertEquals(LIMIT, snapshot.free)
                assertEquals(0, snapshot.tasks)
                assertEquals(0, snapshot.peers)
                return
            }
            check(System.nanoTime() < deadline) { "Direct SOCKS failed to settle: $snapshot" }
            Thread.sleep(20)
        }
    }

    private fun halfClose(
        profile: DirectBootTunnelProfile.Config,
        target: ServerSocket, clientFirst: Boolean, domain: Boolean
    ) {
        val targetTask = FutureTask<Unit> {
            target.accept().use { peer ->
                peer.soTimeout = TIMEOUT
                if (clientFirst) {
                    expect(peer, request)
                    eof(peer)
                    send(peer, response)
                    peer.shutdownOutput()
                } else {
                    send(peer, response)
                    peer.shutdownOutput()
                    expect(peer, request)
                    eof(peer)
                }
            }
        }
        val thread = Thread(targetTask, "direct-socks-fixture-target").apply {
            isDaemon = true
            start()
        }
        open(profile).use { client ->
            greet(client)
            connect(client, target.localPort, domain)
            if (clientFirst) {
                send(client, request)
                client.shutdownOutput()
                expect(client, response)
                eof(client)
            } else {
                expect(client, response)
                eof(client)
                send(client, request)
                client.shutdownOutput()
            }
        }
        targetTask.get(10, TimeUnit.SECONDS)
        thread.join(1000)
        assertFalse(thread.isAlive)
        Log.i("AAP2-A1", "SSHJ_SOCKS_HALF_CLOSE client_first=$clientFirst domain=$domain verified=true")
    }

    private fun capacity(
        profile: DirectBootTunnelProfile.Config, target: ServerSocket,
        proxy: Socks5ProxyServer, relay: Boolean
    ) {
        val clients = mutableListOf<Socket>()
        val targets = mutableListOf<Socket>()
        try {
            repeat(LIMIT) {
                val client = open(profile)
                clients += client
                greet(client)
                if (relay) {
                    connect(client, target.localPort, false)
                    targets += target.accept().apply { soTimeout = TIMEOUT }
                }
            }
            val snapshot = proxy.snapshot()
            assertTrue(snapshot.invariantHolds())
            assertEquals(0, snapshot.free)
            assertEquals(LIMIT, snapshot.occupied)
            val before = proxy.rejectedConnections
            open(profile).use { extra ->
                try {
                    // EOF or reset is acceptable; timeout or any reply is not.
                    send(extra, byteArrayOf(5, 1, 0))
                    eof(extra)
                } catch (_: SocketException) { }
            }
            assertEquals(before + 1, proxy.rejectedConnections)
            if (relay) {
                clients.zip(targets).forEachIndexed { i, (client, peer) ->
                    val up = byteArrayOf(i.toByte())
                    val down = byteArrayOf((i xor 255).toByte())
                    send(client, up)
                    expect(peer, up)
                    send(peer, down)
                    expect(client, down)
                    client.shutdownOutput()
                    eof(peer)
                    peer.shutdownOutput()
                    eof(client)
                }
            } else {
                // Complete the greeting-only sessions with clean EOF,
                // leaving no pending negotiation reads.
                clients.forEach { it.shutdownOutput(); eof(it) }
            }
            Log.i("AAP2-A1", "SSHJ_SOCKS_CAPACITY relay=$relay held=64 excess=rejected verified=true")
        } finally {
            clients.forEach { it.close() }
            targets.forEach { it.close() }
        }
    }

    fun verify(ssh: SSHClient, profile: DirectBootTunnelProfile.Config) {
        assertEquals("10.0.2.2", profile.host)
        val ids = ConcurrentHashMap.newKeySet<Int>()
        val failures = AtomicInteger()
        val proxy = Socks5ProxyServer(maxConnections = LIMIT, directIngress = true)
        try {
            proxy.start()
            assertTrue("Direct mode must not create a TCP listener",
                runCatching { proxy.boundPort }.isFailure)
            ssh.remotePortForwarder.bind(RemotePortForwarder.Forward("127.0.0.1", profile.remotePort)) { ch ->
                ids.add(ch.id)
                if (!proxy.admitDirect(Endpoint(ssh, ch, failures))) {
                    try { reject(ssh, ch) } catch (e: IOException) {
                        failures.incrementAndGet()
                        throw e
                    }
                }
            }
            ServerSocket(0, 128, InetAddress.getByName("127.0.0.1")).use { target ->
                target.soTimeout = TIMEOUT
                halfClose(profile, target, clientFirst = true, domain = false)
                idle(proxy, ssh, ids, failures)
                halfClose(profile, target, clientFirst = false, domain = true)
                idle(proxy, ssh, ids, failures)
                repeat(2) {
                    capacity(profile, target, proxy, relay = false)
                    idle(proxy, ssh, ids, failures)
                    capacity(profile, target, proxy, relay = true)
                    idle(proxy, ssh, ids, failures)
                }
            }
        } finally {
            proxy.close()
            assertTrue("SOCKS workers did not terminate", proxy.awaitTermination(15, TimeUnit.SECONDS))
        }
        idle(proxy, ssh, ids, failures)
        assertEquals(258L, proxy.snapshot().completed)
        assertEquals(4L, proxy.rejectedConnections)
        Log.i("AAP2-A1", "SSHJ_SOCKS_DIRECT_PASS accepted=258 recovered=64/64")
    }
}
