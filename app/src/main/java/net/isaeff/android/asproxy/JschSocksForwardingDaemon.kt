package net.isaeff.android.asproxy

import com.jcraft.jsch.ChannelForwardedTCPIP
import com.jcraft.jsch.ForwardedTCPIPDaemon
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Adapts JSch's reverse-forwarded SSH channel directly to the SOCKS relay.
 *
 * JSch's built-in socket-backed forwarded-tcpip handler disconnects the
 * entire channel when its local socket input reaches EOF. That collapses
 * SSH channel half-close into full close. The daemon API exposes the channel
 * streams directly, so SOCKS EOF can use SSH_MSG_CHANNEL_EOF while the
 * opposite direction remains usable.
 *
 * The unused pipe supplied by JSch is deliberately left open. Its channel
 * pump waits on that pipe and is released by channel.disconnect() when the
 * SOCKS connection is fully retired.
 */
class JschSocksForwardingDaemon : ForwardedTCPIPDaemon {
    private var channel: ChannelForwardedTCPIP? = null
    private var input: InputStream? = null
    private var proxy: Socks5ProxyServer? = null

    override fun setChannel(
        channel: ChannelForwardedTCPIP,
        input: InputStream,
        @Suppress("UNUSED_PARAMETER") output: OutputStream
    ) {
        this.channel = channel
        this.input = input
    }

    override fun setArg(arg: Array<out Any>) {
        proxy = arg.firstOrNull() as? Socks5ProxyServer
            ?: throw IllegalArgumentException("Missing SOCKS proxy for forwarded channel")
    }

    override fun run() {
        val channel = channel ?: return
        val input = input ?: run { channel.disconnect(); return }
        val proxy = proxy ?: run { channel.disconnect(); return }
        val channelOutput = try {
            channel.getOutputStream()
        } catch (_: IOException) {
            channel.disconnect()
            return
        }

        val endpoint = object : Socks5ProxyServer.ClientEndpoint {
            override fun prepare(handshakeTimeoutMs: Int) = Unit
            override fun finishHandshake() = Unit
            override fun getInputStream() = input
            override fun getOutputStream() = channelOutput

            // Closing JSch's channel output stream sends SSH_MSG_CHANNEL_EOF;
            // it does not disconnect the channel or close its input direction.
            override fun shutdownOutput() {
                channelOutput.close()
            }

            override fun close() {
                channel.disconnect()
            }
        }

        try {
            if (!proxy.admitDirect(endpoint)) endpoint.close()
        } catch (_: RuntimeException) {
            endpoint.close()
        }
    }
}
