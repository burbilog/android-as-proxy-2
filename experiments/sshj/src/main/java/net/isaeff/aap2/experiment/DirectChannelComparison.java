package net.isaeff.aap2.experiment;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.common.Message;
import net.schmizz.sshj.common.SSHPacket;
import net.schmizz.sshj.transport.Transport;
import net.schmizz.sshj.connection.Connection;
import net.schmizz.sshj.connection.channel.Channel;
import net.schmizz.sshj.connection.channel.OpenFailException;
import net.schmizz.sshj.connection.channel.forwarded.ConnectListener;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM-only direct channel experiment. No local TCP listener on SSHJ side,
 * no SOCKS parser, no Android dependency changes. Admission precedes
 * confirm, but SSHJ itself starts chanopener threads before admission.
 */
public final class DirectChannelComparison {
    private static final String HOST = "127.0.0.1";
    private static final int LIMIT = 64;
    private static final int TIMEOUT = 10000;
    private static final byte[] REQUEST = pattern(4096, 17);
    private static final byte[] RESPONSE = pattern(8192, 61);

    private static byte[] pattern(int length, int seed) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) bytes[i] = (byte) (i * 31 + seed);
        return bytes;
    }

    private static void expect(InputStream in, byte[] expected) throws IOException {
        byte[] actual = new byte[expected.length];
        new DataInputStream(in).readFully(actual);
        if (!Arrays.equals(expected, actual)) throw new IOException("payload mismatch");
    }

    private static void eof(InputStream in) throws IOException {
        if (in.read() != -1) throw new IOException("expected EOF");
    }

    private static void send(OutputStream out, byte[] data) throws IOException {
        out.write(data);
        out.flush();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Socket open(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(HOST, port), TIMEOUT);
            socket.setSoTimeout(TIMEOUT);
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * Experimental use of a protected extension hook, no reflection or
     * patched dependency. This callback executes in the SSH reader.
     * The admitted path ONLY queues an owned worker; rejection writes a
     * packet and may block the reader under transport backpressure.
     * That limitation must be tested separately before production use.
     */
    private static final class InlineOpener extends RemotePortForwarder {
        final AtomicInteger callbacks = new AtomicInteger();
        volatile Thread reader;

        InlineOpener(Connection connection) { super(connection); }

        @Override
        protected void callListener(ConnectListener listener, Channel.Forwarded channel) {
            Thread caller = Thread.currentThread();
            if (reader == null) reader = caller;
            check(reader == caller, "multiple dispatch threads");
            boolean readerStack = false;
            for (StackTraceElement frame : caller.getStackTrace()) {
                if (frame.getClassName().equals("net.schmizz.sshj.transport.Reader")) readerStack = true;
            }
            check(readerStack, "callback not on SSH reader");
            callbacks.incrementAndGet();
            try {
                listener.gotConnect(channel);
            } catch (IOException failure) {
                // Fail the fixture/transport rather than fall back to
                // malformed stock reject or silently drop an open request.
                throw new UncheckedIOException(failure);
            }
        }
    }

    private static final class Handler implements ConnectListener {
        final Transport transport;
        final boolean explicitReject;
        final Semaphore slots = new Semaphore(LIMIT);
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        final AtomicInteger verified = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger callbacks = new AtomicInteger();
        final AtomicInteger peakCallbacks = new AtomicInteger();
        final AtomicInteger peakOpeners = new AtomicInteger();
        final AtomicInteger peakThreads = new AtomicInteger();
        final AtomicBoolean sampling = new AtomicBoolean(true);
        final AtomicBoolean sealed = new AtomicBoolean();
        final ThreadPoolExecutor workers = new ThreadPoolExecutor(LIMIT, LIMIT,
                0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(LIMIT),
                task -> {
                    Thread t = new Thread(task, "fixture-direct-worker");
                    t.setDaemon(true);
                    return t;
                });

        Handler(Transport transport, boolean explicitReject) {
            this.transport = transport;
            this.explicitReject = explicitReject;
        }

        void reject(Channel.Forwarded channel, String reason) throws IOException {
            if (!explicitReject) {
                channel.reject(OpenFailException.Reason.RESOURCE_SHORTAGE, reason);
                return;
            }
            // Diagnostic control only. SSHJ 0.41.2 omits the required
            // language-tag string in ConnectionImpl.sendOpenFailure().
            // Use the public packet/transport API to isolate this one defect.
            // The channel has not been confirmed or attached.
            transport.write(new SSHPacket(Message.CHANNEL_OPEN_FAILURE)
                    .putUInt32FromInt(channel.getRecipient())
                    .putUInt32(OpenFailException.Reason.RESOURCE_SHORTAGE.getCode())
                    .putString(reason)
                    .putString(""));
        }

        void sample() {
            while (sampling.get()) {
                int openers = 0;
                int total = 0;
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    if (t.isAlive()) {
                        total++;
                        if ("chanopener".equals(t.getName())) openers++;
                    }
                }
                peakOpeners.accumulateAndGet(openers, Math::max);
                peakThreads.accumulateAndGet(total, Math::max);
                try { Thread.sleep(5); }
                catch (InterruptedException e) { return; }
            }
        }

        @Override
        public void gotConnect(Channel.Forwarded channel) throws IOException {
            int now = callbacks.incrementAndGet();
            peakCallbacks.accumulateAndGet(now, Math::max);
            try {
                if (sealed.get() || !slots.tryAcquire()) {
                    rejected.incrementAndGet();
                    reject(channel, "fixture limit");
                    return;
                }
                try {
                    // Slot held before open confirmation and worker execution.
                    workers.execute(() -> serve(channel));
                } catch (RuntimeException e) {
                    slots.release();
                    failures.incrementAndGet();
                    reject(channel, "fixture worker unavailable");
                }
            } catch (IOException e) {
                failures.incrementAndGet();
                throw e;
            } finally {
                callbacks.decrementAndGet();
            }
        }

        void serve(Channel.Forwarded channel) {
            try (Channel.Forwarded owned = channel) {
                owned.confirm();
                accepted.incrementAndGet();
                InputStream in = owned.getInputStream();
                OutputStream out = owned.getOutputStream();
                int mode = in.read();
                switch (mode) {
                    case 'E':
                        expect(in, REQUEST);
                        send(out, RESPONSE);
                        break;
                    case 'C':
                        expect(in, REQUEST);
                        eof(in);
                        send(out, RESPONSE);
                        out.close(); // directional SSH EOF, not channel close
                        break;
                    case 'T':
                        send(out, RESPONSE);
                        out.close();
                        expect(in, REQUEST);
                        eof(in);
                        break;
                    case 'H':
                        out.write('A');
                        out.flush();
                        if (in.read() != 'P') throw new IOException("held channel probe missing");
                        out.write('Q');
                        out.flush();
                        eof(in);
                        out.close();
                        break;
                    default:
                        throw new IOException("unknown fixture mode " + mode);
                }
                verified.incrementAndGet();
            } catch (IOException | RuntimeException e) {
                failures.incrementAndGet();
                System.out.println("DIRECT_HANDLER_FAILURE " + e);
            } finally {
                slots.release();
            }
        }

        void awaitIdle() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (slots.availablePermits() != LIMIT || callbacks.get() != 0
                    || workers.getActiveCount() != 0 || !workers.getQueue().isEmpty()) {
                check(System.nanoTime() < deadline, "direct fixture did not settle");
                Thread.sleep(10);
            }
            check(failures.get() == 0, "direct handler failure");
        }
    }

    private static void halfClose(Handler handler, int port, char mode) throws Exception {
        int before = handler.verified.get();
        try (Socket client = open(port)) {
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            out.write(mode);
            out.flush();
            if (mode == 'T') {
                expect(in, RESPONSE);
                eof(in);
                send(out, REQUEST);
                client.shutdownOutput();
            } else {
                send(out, REQUEST);
                if (mode == 'C') client.shutdownOutput();
                expect(in, RESPONSE);
                if (mode == 'C') eof(in);
            }
        }
        handler.awaitIdle();
        check(handler.verified.get() == before + 1, "target verification missing");
        System.out.printf("DIRECT_CASE mode=%s client=true target=true%n", mode);
    }

    private static void saturation(Handler handler, int port) throws Exception {
        List<Socket> held = new ArrayList<>();
        try {
            for (int i = 0; i < LIMIT; i++) {
                Socket socket = open(port);
                held.add(socket);
                socket.getOutputStream().write('H');
                socket.getOutputStream().flush();
                check(socket.getInputStream().read() == 'A', "held channel not admitted");
            }
            check(handler.slots.availablePermits() == 0, "not saturated");
            for (int count : handler.explicitReject ? new int[]{128, 256, 512} : new int[]{1}) {
                int rejectedBefore = handler.rejected.get();
                int acceptedBefore = handler.accepted.get();
                List<Socket> extra = new ArrayList<>();
                try {
                    // Issue all requests before waiting for replies. This
                    // is a connection-attempt burst, not proof of 512
                    // simultaneous library callbacks or accepted channels.
                    for (int i = 0; i < count; i++) {
                        extra.add(open(port));
                    }
                    for (Socket socket : extra) {
                        try {
                            check(socket.getInputStream().read() == -1, "extra channel returned data");
                        } catch (SocketException reset) {
                            // A peer reset is also an expected rejection.
                        }
                    }
                } finally {
                    for (Socket socket : extra) socket.close();
                }
                check(handler.rejected.get() - rejectedBefore == count, "not all attempts rejected by listener");
                check(handler.accepted.get() == acceptedBefore, "extra channel confirmed");
                check(handler.failures.get() == 0, "failure during saturation");
                System.out.printf("DIRECT_BURST attempts=%d rejected=%d held=%d peak_callbacks=%d sampled_peak_openers=%d sampled_peak_threads=%d%n",
                        count, handler.rejected.get() - rejectedBefore, held.size(),
                        handler.peakCallbacks.get(), handler.peakOpeners.get(), handler.peakThreads.get());
            }
            for (Socket socket : held) {
                socket.getOutputStream().write('P');
                socket.getOutputStream().flush();
                check(socket.getInputStream().read() == 'Q', "existing channel lost after burst");
                socket.shutdownOutput();
                eof(socket.getInputStream());
            }
        } finally {
            for (Socket socket : held) socket.close();
        }
        handler.awaitIdle();
        check(handler.verified.get() == LIMIT + 3, "held channel verification incomplete");
        // Re-admit the full 64 slots after all 64 old channels retire.
        List<Socket> second = new ArrayList<>();
        try {
            for (int i = 0; i < LIMIT; i++) {
                Socket socket = open(port);
                second.add(socket);
                socket.getOutputStream().write('H');
                socket.getOutputStream().flush();
                check(socket.getInputStream().read() == 'A', "recovered capacity incomplete");
            }
            for (Socket socket : second) {
                socket.getOutputStream().write('P');
                socket.getOutputStream().flush();
                check(socket.getInputStream().read() == 'Q', "recovered channel payload failure");
                socket.shutdownOutput();
                eof(socket.getInputStream());
            }
        } finally {
            for (Socket socket : second) socket.close();
        }
        handler.awaitIdle();
        check(handler.verified.get() == 2 * LIMIT + 3, "recovered channel verification incomplete");
        System.out.println("DIRECT_CAPACITY recovered=64/64");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !("stock".equals(args[4]) || "explicit".equals(args[4]) || "inline".equals(args[4])))
            throw new IllegalArgumentException("user ssh-port remote-port fixture stock|explicit|inline");
        int sshPort = Integer.parseInt(args[1]);
        int remotePort = Integer.parseInt(args[2]);
        File fixture = new File(args[3]);
        SSHClient ssh = new SSHClient();
        boolean inline = "inline".equals(args[4]);
        Handler handler = new Handler(ssh.getTransport(), !"stock".equals(args[4]));
        InlineOpener opener = inline ? new InlineOpener(ssh.getConnection()) : null;
        Thread sampler = new Thread(handler::sample, "fixture-thread-sampler");
        sampler.setDaemon(true);
        sampler.start();
        try (SSHClient owned = ssh) {
            owned.loadKnownHosts(new File(fixture, "known_hosts"));
            owned.setConnectTimeout(TIMEOUT);
            owned.setTimeout(TIMEOUT);
            owned.connect(HOST, sshPort);
            owned.authPublickey(args[0], owned.loadKeys(new File(fixture, "client").getPath()));
            RemotePortForwarder forwarder;
            if (inline) {
                owned.getConnection().attach(opener);
                forwarder = opener;
            } else {
                forwarder = owned.getRemotePortForwarder();
            }
            forwarder.bind(new RemotePortForwarder.Forward(HOST, remotePort), handler);
            halfClose(handler, remotePort, 'E');
            halfClose(handler, remotePort, 'C');
            halfClose(handler, remotePort, 'T');
            saturation(handler, remotePort);
            handler.sealed.set(true);
            if (inline) {
                check(opener.callbacks.get() == handler.accepted.get() + handler.rejected.get(), "dispatch count mismatch");
                check(handler.peakCallbacks.get() == 1, "callbacks overlap");
                check(handler.peakOpeners.get() == 0, "unexpected chanopener thread");
                System.out.printf("INLINE_OPENER callbacks=%d dispatch_threads=1 chanopener=0%n", opener.callbacks.get());
            }
        } finally {
            handler.sealed.set(true);
            handler.sampling.set(false);
            sampler.join(1000);
            handler.workers.shutdownNow();
            check(handler.workers.awaitTermination(15, TimeUnit.SECONDS), "fixture workers survived");
        }
        check(handler.failures.get() == 0, "handler failures");
        System.out.printf("DIRECT_SUMMARY rejection=%s accepted=%d rejected=%d verified=%d peak_callbacks=%d sampled_peak_openers=%d sampled_peak_threads=%d%n",
                args[4], handler.accepted.get(), handler.rejected.get(), handler.verified.get(),
                handler.peakCallbacks.get(), handler.peakOpeners.get(), handler.peakThreads.get());
    }
}
