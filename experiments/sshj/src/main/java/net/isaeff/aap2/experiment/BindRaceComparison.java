package net.isaeff.aap2.experiment;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.common.SSHPacket;
import net.schmizz.sshj.connection.Connection;
import net.schmizz.sshj.connection.ConnectionException;
import net.schmizz.sshj.connection.channel.Channel;
import net.schmizz.sshj.connection.channel.forwarded.ConnectListener;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;
import net.schmizz.sshj.transport.TransportException;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministically opens a forwarded connection after the server has
 * acknowledged tcpip-forward but before bind() registers its listener.
 *
 * The second run pre-registers the fixed Forward before sending the request.
 * This is a JVM/OpenSSH experiment only; it does not modify SSHJ sources.
 */
public final class BindRaceComparison {
    private static final String HOST = "127.0.0.1";
    private static final int TIMEOUT_MS = 5000;
    private static final byte PAYLOAD = 0x5a;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(HOST, port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private static void waitForDisconnect(SSHClient ssh) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (ssh.isConnected() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        check(!ssh.isConnected(), "expected malformed open-failure to disconnect SSH transport");
    }

    private static final class PausedForwarder extends RemotePortForwarder {
        final boolean preRegister;
        final CountDownLatch replyReceived = new CountDownLatch(1);
        final CountDownLatch allowBindReturn = new CountDownLatch(1);

        PausedForwarder(Connection connection, boolean preRegister) {
            super(connection);
            this.preRegister = preRegister;
        }

        @Override
        public Forward bind(Forward forward, ConnectListener listener)
                throws ConnectionException, TransportException {
            if (forward.getPort() == 0) {
                throw new IllegalArgumentException("race fixture requires a fixed port");
            }
            if (preRegister) {
                // Fixed Forward keys are immutable here. Register before the
                // server can accept connections and send CHANNEL_OPEN.
                listeners.put(forward, listener);
            }
            try {
                return super.bind(forward, listener);
            } catch (ConnectionException e) {
                if (preRegister) listeners.remove(forward, listener);
                throw e;
            } catch (TransportException e) {
                if (preRegister) listeners.remove(forward, listener);
                throw e;
            } catch (RuntimeException e) {
                if (preRegister) listeners.remove(forward, listener);
                throw e;
            }
        }

        @Override
        protected SSHPacket req(String request, Forward forward)
                throws ConnectionException, TransportException {
            SSHPacket reply = super.req(request, forward);
            if (PF_REQ.equals(request)) {
                // Pause the caller after REQUEST_SUCCESS has been delivered,
                // but before RemotePortForwarder.bind() executes listeners.put.
                replyReceived.countDown();
                try {
                    if (!allowBindReturn.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("bind race release timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("bind race interrupted", e);
                }
            }
            return reply;
        }

        @Override
        protected void callListener(ConnectListener listener, Channel.Forwarded channel) {
            // Keep the reader callback short: the listener starts its own
            // fixture worker and returns without channel I/O.
            try {
                listener.gotConnect(channel);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static final class EchoListener implements ConnectListener {
        final AtomicInteger callbacks = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final CountDownLatch workerDone = new CountDownLatch(1);
        volatile Thread worker;

        @Override
        public void gotConnect(Channel.Forwarded channel) throws IOException {
            callbacks.incrementAndGet();
            worker = new Thread(() -> {
                try (Channel.Forwarded owned = channel) {
                    owned.confirm();
                    int value = owned.getInputStream().read();
                    if (value < 0) throw new IOException("forwarded payload missing");
                    owned.getOutputStream().write(value);
                    owned.getOutputStream().flush();
                } catch (IOException | RuntimeException e) {
                    failures.incrementAndGet();
                    System.out.println("BIND_RACE_WORKER_FAILURE " + e);
                } finally {
                    workerDone.countDown();
                }
            }, "bind-race-worker");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static SSHClient connectSsh(String user, int sshPort, File fixture) throws IOException {
        SSHClient ssh = new SSHClient();
        ssh.loadKnownHosts(new File(fixture, "known_hosts"));
        ssh.setConnectTimeout(TIMEOUT_MS);
        ssh.setTimeout(TIMEOUT_MS);
        ssh.connect(HOST, sshPort);
        try {
            ssh.authPublickey(user, ssh.loadKeys(new File(fixture, "client").getPath()));
            ssh.getConnection().setTimeoutMs(TIMEOUT_MS);
            return ssh;
        } catch (IOException | RuntimeException e) {
            try { ssh.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static void stockRace(String user, int sshPort, int remotePort, File fixture)
            throws Exception {
        SSHClient ssh = connectSsh(user, sshPort, fixture);
        PausedForwarder forwarder = new PausedForwarder(ssh.getConnection(), false);
        EchoListener listener = new EchoListener();
        ssh.getConnection().attach(forwarder);
        FutureTask<RemotePortForwarder.Forward> bind = new FutureTask<>(
                () -> forwarder.bind(new RemotePortForwarder.Forward(HOST, remotePort), listener));
        Thread binder = new Thread(bind, "bind-race-stock-bind");
        Socket peer = null;
        try {
            binder.start();
            check(forwarder.replyReceived.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    "stock bind did not receive REQUEST_SUCCESS");
            peer = connect(remotePort);
            waitForDisconnect(ssh);
            check(listener.callbacks.get() == 0, "stock listener unexpectedly ran");
            boolean peerClosed;
            try {
                peerClosed = peer.getInputStream().read() == -1;
            } catch (SocketException expectedReset) {
                peerClosed = true;
            }
            check(peerClosed, "stock race did not close forwarded TCP peer");
            forwarder.allowBindReturn.countDown();
            try {
                bind.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (ExecutionException expectedAfterDisconnect) {
                // The expected protocol failure may race with bind() return.
            }
            System.out.println("BIND_RACE_STOCK transport_closed=true callbacks=0");
        } finally {
            forwarder.allowBindReturn.countDown();
            if (peer != null) peer.close();
            try { ssh.close(); } catch (IOException ignored) { }
            binder.join(TIMEOUT_MS);
            check(!binder.isAlive(), "stock bind caller survived cleanup");
        }
    }

    private static void preRegisteredRace(String user, int sshPort, int remotePort, File fixture)
            throws Exception {
        SSHClient ssh = connectSsh(user, sshPort, fixture);
        PausedForwarder forwarder = new PausedForwarder(ssh.getConnection(), true);
        EchoListener listener = new EchoListener();
        ssh.getConnection().attach(forwarder);
        FutureTask<RemotePortForwarder.Forward> bind = new FutureTask<>(
                () -> forwarder.bind(new RemotePortForwarder.Forward(HOST, remotePort), listener));
        Thread binder = new Thread(bind, "bind-race-preregistered-bind");
        Socket peer = null;
        try {
            binder.start();
            check(forwarder.replyReceived.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    "pre-registered bind did not receive REQUEST_SUCCESS");
            peer = connect(remotePort);
            peer.getOutputStream().write(PAYLOAD);
            peer.getOutputStream().flush();
            check(peer.getInputStream().read() == (PAYLOAD & 0xff),
                    "pre-registered listener did not echo payload");
            check(listener.callbacks.get() == 1, "pre-registered listener callback count mismatch");
            check(listener.failures.get() == 0, "pre-registered worker failed");
            check(ssh.isConnected(), "pre-registration did not preserve SSH transport");
            peer.close();
            peer = null;
            check(listener.workerDone.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    "pre-registered channel worker did not retire");
            check(listener.failures.get() == 0, "pre-registered worker failed during retirement");
            forwarder.allowBindReturn.countDown();
            bind.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            System.out.println("BIND_RACE_PREREGISTERED transport_open=true callbacks=1 payload=verified");
        } finally {
            forwarder.allowBindReturn.countDown();
            if (peer != null) peer.close();
            try { ssh.close(); } catch (IOException ignored) { }
            binder.join(TIMEOUT_MS);
            check(!binder.isAlive(), "pre-registered bind caller survived cleanup");
            if (listener.worker != null) {
                listener.worker.join(TIMEOUT_MS);
                check(!listener.worker.isAlive(), "pre-registered channel worker survived cleanup");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("user ssh-port stock-remote-port pre-registered-remote-port fixture");
        }
        String user = args[0];
        int sshPort = Integer.parseInt(args[1]);
        int stockPort = Integer.parseInt(args[2]);
        int preRegisteredPort = Integer.parseInt(args[3]);
        File fixture = new File(args[4]);
        stockRace(user, sshPort, stockPort, fixture);
        preRegisteredRace(user, sshPort, preRegisteredPort, fixture);
        System.out.println("BIND_RACE_SUMMARY stock_reproduced=true pre_registration_recovered=true");
    }
}
