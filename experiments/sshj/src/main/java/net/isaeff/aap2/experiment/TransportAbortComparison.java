package net.isaeff.aap2.experiment;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.Channel;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;

import javax.net.SocketFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Isolated real-OpenSSH cancellation experiment. Force a remote SSH
 * channel window to zero with a stopped reader, keep sibling readers
 * blocked, then close only the underlying socket. If necessary,
 * interrupt only fixture-owned workers and verify actual termination.
 */
public final class TransportAbortComparison {
    private static final String HOST = "127.0.0.1";
    private static final int HELD = 16;
    private static final int IO_TIMEOUT = 10000;
    private static final int WINDOW_TIMEOUT = 60000;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static final class OwnedFactory extends SocketFactory {
        final Socket socket;
        OwnedFactory() { this(new Socket()); }
        OwnedFactory(Socket socket) { this.socket = socket; }
        final AtomicBoolean issued = new AtomicBoolean();

        @Override public Socket createSocket() throws IOException {
            if (!issued.compareAndSet(false, true)) throw new IOException("second socket");
            return socket;
        }
        @Override public Socket createSocket(String host, int port) throws IOException {
            throw new IOException("unexpected socket factory overload");
        }
        @Override public Socket createSocket(String host, int port, InetAddress local, int lp) throws IOException {
            throw new IOException("unexpected socket factory overload");
        }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException {
            throw new IOException("unexpected socket factory overload");
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int lp) throws IOException {
            throw new IOException("unexpected socket factory overload");
        }
    }

    private static Socket open(int port, boolean stoppedReader) throws IOException {
        Socket s = new Socket();
        try {
            if (stoppedReader) s.setReceiveBufferSize(4096);
            s.connect(new InetSocketAddress(HOST, port), IO_TIMEOUT);
            s.setSoTimeout(IO_TIMEOUT);
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private static Set<Thread> threads() {
        return new HashSet<>(Thread.getAllStackTraces().keySet());
    }

    private static boolean waitingIn(Thread thread, String className, String method) {
        if (thread == null || !thread.isAlive()) return false;
        for (StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(className) && frame.getMethodName().equals(method)) return true;
        }
        return false;
    }

    private static final class Fixture {
        final AtomicBoolean aborted = new AtomicBoolean();
        final AtomicReference<Thread> writer = new AtomicReference<>();
        final AtomicReference<Channel.Forwarded> writeChannel = new AtomicReference<>();
        final AtomicLong bytes = new AtomicLong();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger callbacks = new AtomicInteger();
        final Set<Thread> workers = ConcurrentHashMap.newKeySet();
        final Set<Thread> openers = ConcurrentHashMap.newKeySet();
        final Set<Integer> channelIds = ConcurrentHashMap.newKeySet();
        final CountDownLatch entered = new CountDownLatch(HELD);

        void accept(Channel.Forwarded channel) throws IOException {
            openers.add(Thread.currentThread());
            callbacks.incrementAndGet();
            // Exactly HELD stress channels and one control channel. No
            // rejection packet or custom transport packet in this test.
            if (callbacks.get() > HELD + 1 || aborted.get()) {
                failures.incrementAndGet();
                throw new IOException("unexpected channel");
            }
            Thread worker = new Thread(() -> serve(channel), "abort-fixture-worker");
            worker.setDaemon(true);
            workers.add(worker);
            channelIds.add(channel.getID());
            worker.start();
        }

        void serve(Channel.Forwarded channel) {
            try (Channel.Forwarded owned = channel) {
                owned.confirm();
                InputStream in = owned.getInputStream();
                OutputStream out = owned.getOutputStream();
                int mode = in.read();
                if (mode == 'E') {
                    out.write('Q');
                    out.flush();
                    return;
                }
                if (mode != 'R' && mode != 'W') throw new IOException("invalid mode");
                out.write('A');
                out.flush();
                if (mode == 'R') {
                    entered.countDown();
                    int value = in.read();
                    if (!aborted.get() || value >= 0) throw new IOException("unexpected read completion");
                } else {
                    writer.set(Thread.currentThread());
                    writeChannel.set(owned);
                    entered.countDown();
                    byte[] block = new byte[64 * 1024];
                    // Hard bound: a failure to reach backpressure cannot
                    // silently turn this into an unbounded traffic source.
                    for (int i = 0; i < 1024 && !aborted.get(); i++) {
                        out.write(block);
                        out.flush();
                        bytes.addAndGet(block.length);
                    }
                    if (!aborted.get()) throw new IOException("writer did not stall within 64 MiB");
                }
            } catch (IOException | RuntimeException e) {
                if (!aborted.get()) {
                    failures.incrementAndGet();
                    System.out.println("ABORT_UNEXPECTED_WORKER_FAILURE " + e);
                }
            }
        }

        boolean workersExited() {
            for (Thread t : workers) if (t.isAlive()) return false;
            for (Thread t : openers) if (t.isAlive()) return false;
            return true;
        }

        boolean awaitExit(Set<Thread> library, long ms) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
            do {
                boolean libraryExited = true;
                for (Thread t : library) if (t.isAlive()) libraryExited = false;
                if (workersExited() && libraryExited) return true;
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            return false;
        }

        void dump(Set<Thread> library) {
            Set<Thread> all = new HashSet<>(library);
            all.addAll(workers);
            all.addAll(openers);
            for (Thread t : all) {
                if (!t.isAlive()) continue;
                System.out.println("ABORT_SURVIVOR " + t.getName() + " " + t.getState());
                for (StackTraceElement frame : t.getStackTrace()) System.out.println("  at " + frame);
            }
        }
    }

    private static void cycle(String user, int sshPort, int remotePort, File dir, int index) throws Exception {
        Set<Thread> before = threads();
        OwnedFactory factory = new OwnedFactory();
        DefaultConfig config = new DefaultConfig();
        config.setTimeoutMs(WINDOW_TIMEOUT);
        SSHClient ssh = new SSHClient(config);
        ssh.setSocketFactory(factory);
        ssh.setConnectTimeout(IO_TIMEOUT);
        Fixture fixture = new Fixture();
        List<Socket> clients = new ArrayList<>();
        Set<Thread> library = new HashSet<>();
        boolean retired = false;
        try {
            ssh.loadKnownHosts(new File(dir, "known_hosts"));
            ssh.connect(HOST, sshPort);
            ssh.authPublickey(user, ssh.loadKeys(new File(dir, "client").getPath()));
            ssh.getConnection().setTimeoutMs(WINDOW_TIMEOUT);
            ssh.getRemotePortForwarder().bind(new RemotePortForwarder.Forward(HOST, remotePort), fixture::accept);
            // Capture actual reader/keepalive threads by identity, before
            // fixture workers or client channels are started.
            for (Thread t : threads()) {
                if (before.contains(t)) continue;
                boolean sshj = false;
                for (StackTraceElement frame : t.getStackTrace()) {
                    if (frame.getClassName().startsWith("net.schmizz.")) sshj = true;
                }
                if (sshj || t.getName().contains("sshj-Reader")) library.add(t);
            }
            check(!library.isEmpty(), "no library thread captured");
            for (int i = 0; i < HELD; i++) {
                Socket client = open(remotePort, i == 0);
                clients.add(client);
                client.getOutputStream().write(i == 0 ? 'W' : 'R');
                client.getOutputStream().flush();
                check(client.getInputStream().read() == 'A', "channel not ready");
            }
            check(fixture.entered.await(IO_TIMEOUT, TimeUnit.MILLISECONDS), "workers not entered");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!waitingIn(fixture.writer.get(), "net.schmizz.sshj.connection.channel.Window$Remote", "awaitExpansion")) {
                check(System.nanoTime() < deadline, "no proven remote window stall");
                check(fixture.failures.get() == 0, "worker failed before abort");
                Thread.sleep(10);
            }
            // Verify sustained blocking, not merely a transient window wait.
            long bytes = fixture.bytes.get();
            Thread.sleep(250);
            check(fixture.bytes.get() == bytes && waitingIn(fixture.writer.get(),
                    "net.schmizz.sshj.connection.channel.Window$Remote", "awaitExpansion"),
                    "writer stall not sustained");
            check(fixture.writeChannel.get().getRemoteWinSize() == 0, "window not exhausted");
            // Other channels must still make progress before abort.
            try (Socket control = open(remotePort, false)) {
                control.getOutputStream().write('E');
                control.getOutputStream().flush();
                check(control.getInputStream().read() == 'Q', "sibling channel stalled");
            }
            check(fixture.failures.get() == 0, "pre-abort failures");
            System.out.printf("ABORT_STALL cycle=%d held=%d bytes=%d remote_window=0 sibling=ok%n", index, HELD, bytes);

            fixture.aborted.set(true);
            long started = System.nanoTime();
            factory.socket.close(); // no SSHJ calls, no worker interrupts
            check(factory.socket.isClosed(), "physical socket not closed");
            boolean raw = fixture.awaitExit(library, 3000);
            System.out.printf("ABORT_RAW cycle=%d retired=%s elapsed_ms=%d%n", index, raw,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (!raw) {
                fixture.dump(library);
                // Escalate only fixture-owned workers, never arbitrary
                // library threads or shared executor workers.
                for (Thread worker : fixture.workers) worker.interrupt();
            }
            check(fixture.awaitExit(library, 5000), "transport/worker threads survived escalation");
            for (Integer id : fixture.channelIds) check(ssh.getConnection().get(id) == null, "channel still registered");
            check(fixture.failures.get() == 0, "unexpected pre-abort failure");
            // Read held TCP peers to EOF/reset. For the stopped reader,
            // drain already-buffered output, but bound time and bytes.
            for (Socket client : clients) {
                byte[] buffer = new byte[64 * 1024];
                long read = 0;
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                client.setSoTimeout(1000);
                try {
                    while (true) {
                        check(System.nanoTime() < end && read <= 64L * 1024 * 1024, "remote peer did not close");
                        int n = client.getInputStream().read(buffer);
                        if (n < 0) break;
                        read += n;
                    }
                } catch (SocketException expectedReset) {
                    // TCP reset also confirms the old peer is unusable.
                }
            }
            // Even library close must return after actual retirement.
            FutureTask<Void> close = new FutureTask<>(() -> { ssh.close(); return null; });
            Thread closer = new Thread(close, "abort-fixture-close");
            closer.setDaemon(true);
            closer.start();
            close.get(5, TimeUnit.SECONDS);
            closer.join(1000);
            check(!closer.isAlive(), "close task survived");
            retired = true;
            System.out.printf("ABORT_RESULT cycle=%d raw_only=%s escalated=%s old_peers_closed=%d channels=0%n",
                    index, raw, !raw, clients.size());
        } finally {
            fixture.aborted.set(true);
            factory.socket.close();
            for (Thread t : fixture.workers) t.interrupt();
            for (Socket s : clients) s.close();
            if (!retired) fixture.dump(library);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("user ssh-port remote-port fixture");
        for (int i = 1; i <= 3; i++) {
            cycle(args[0], Integer.parseInt(args[1]), Integer.parseInt(args[2]), new File(args[3]), i);
        }
        System.out.println("ABORT_SUMMARY cycles=3 actual_retirement=pass");
    }
}
