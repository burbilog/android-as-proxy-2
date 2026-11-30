package net.isaeff.aap2.experiment;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.Channel;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;

import java.io.DataInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Real TCP packet loss on a single disposable loopback SSH connection. */
public final class BlackholeRekeyComparison {
    private static final String HOST = "127.0.0.1";
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final int TIMEOUT = 10000;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ProgressSocket extends Socket {
        final AtomicLong received = new AtomicLong();
        final AtomicLong written = new AtomicLong();
        final AtomicLong lastReceive = new AtomicLong(System.nanoTime());
        final AtomicLong writingSince = new AtomicLong();

        void got(int n) {
            if (n > 0) {
                received.addAndGet(n);
                lastReceive.set(System.nanoTime());
            }
        }

        @Override public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override public int read() throws IOException {
                    int n = in.read();
                    if (n >= 0) got(1);
                    return n;
                }
                @Override public int read(byte[] data, int off, int len) throws IOException {
                    int n = in.read(data, off, len);
                    got(n);
                    return n;
                }
            };
        }

        @Override public OutputStream getOutputStream() throws IOException {
            OutputStream delegate = super.getOutputStream();
            return new OutputStream() {
                @Override public void write(int value) throws IOException {
                    write(new byte[]{(byte) value}, 0, 1);
                }
                @Override public void write(byte[] data, int off, int len) throws IOException {
                    writingSince.set(System.nanoTime());
                    try {
                        delegate.write(data, off, len);
                        written.addAndGet(len);
                    } finally {
                        writingSince.set(0);
                    }
                }
                @Override public void flush() throws IOException { delegate.flush(); }
                @Override public void close() throws IOException { delegate.close(); }
            };
        }
    }

    private static final class Handler {
        final Set<Thread> workers = ConcurrentHashMap.newKeySet();
        final Set<Thread> openers = ConcurrentHashMap.newKeySet();
        final Set<Integer> channels = ConcurrentHashMap.newKeySet();
        final AtomicInteger callbacks = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicBoolean aborted = new AtomicBoolean();
        final CountDownLatch writeGate = new CountDownLatch(1);

        void accept(Channel.Forwarded channel) throws IOException {
            openers.add(Thread.currentThread());
            if (callbacks.incrementAndGet() > 2 || aborted.get()) {
                failures.incrementAndGet();
                throw new IOException("unexpected fixture channel");
            }
            channels.add(channel.getID());
            Thread t = new Thread(() -> serve(channel), "blackhole-fixture-channel");
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }

        void serve(Channel.Forwarded channel) {
            try (Channel.Forwarded owned = channel) {
                owned.confirm();
                InputStream in = owned.getInputStream();
                OutputStream out = owned.getOutputStream();
                int mode = in.read();
                out.write('A');
                out.flush();
                if (mode == 'E') {
                    byte[] block = new byte[4096];
                    DataInputStream data = new DataInputStream(in);
                    while (!aborted.get()) {
                        data.readFully(block);
                        out.write(block);
                        out.flush();
                    }
                } else if (mode == 'W') {
                    check(writeGate.await(30, TimeUnit.SECONDS), "writer gate timeout");
                    byte[] block = new byte[64 * 1024];
                    for (int i = 0; i < 1024 && !aborted.get(); i++) {
                        out.write(block);
                        out.flush();
                    }
                    if (!aborted.get()) throw new IOException("64 MiB written without stall");
                } else throw new IOException("unknown mode");
            } catch (Exception e) {
                if (!aborted.get()) {
                    failures.incrementAndGet();
                    System.out.println("BLACKHOLE_UNEXPECTED channel=" + channel.getID()
                            + " open=" + channel.isOpen() + " eof=" + channel.isEOF()
                            + " local_window=" + channel.getLocalWinSize()
                            + " remote_window=" + channel.getRemoteWinSize() + " error=" + e);
                    e.printStackTrace(System.out);
                }
            }
        }
    }

    private static Socket peer(int port, char mode) throws IOException {
        Socket s = new Socket();
        try {
            if (mode == 'W') s.setReceiveBufferSize(4096);
            s.connect(new InetSocketAddress(HOST, port), TIMEOUT);
            s.setSoTimeout(TIMEOUT);
            s.getOutputStream().write(mode);
            s.getOutputStream().flush();
            check(s.getInputStream().read() == 'A', "peer not ready");
            return s;
        } catch (IOException | AssertionError e) {
            s.close();
            throw e;
        }
    }

    private static void exchange(Socket peer, int seed) throws IOException {
        byte[] sent = new byte[4096];
        for (int i = 0; i < sent.length; i++) sent[i] = (byte) (i * 17 + seed);
        peer.getOutputStream().write(sent);
        peer.getOutputStream().flush();
        byte[] actual = new byte[sent.length];
        new DataInputStream(peer.getInputStream()).readFully(actual);
        check(Arrays.equals(sent, actual), "echo corrupted across rekey");
    }

    private static Thread start(FutureTask<?> task, String name) {
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static Set<Thread> captureLibrary(Set<Thread> baseline) {
        Set<Thread> library = new HashSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (baseline.contains(t)) continue;
            for (StackTraceElement frame : t.getStackTrace()) {
                if (frame.getClassName().startsWith("net.schmizz.")) {
                    library.add(t);
                    break;
                }
            }
            if (t.getName().contains("sshj-Reader")) library.add(t);
        }
        return library;
    }

    private static void joinAll(Set<Thread> tasks, long seconds) throws InterruptedException {
        long end = System.nanoTime() + seconds * SECOND;
        for (Thread t : tasks) {
            long remaining = end - System.nanoTime();
            if (remaining > 0) t.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        }
        boolean survivors = false;
        for (Thread t : tasks) {
            if (!t.isAlive()) continue;
            survivors = true;
            System.out.println("BLACKHOLE_SURVIVOR " + t.getName() + " " + t.getState());
            for (StackTraceElement f : t.getStackTrace()) System.out.println("  at " + f);
        }
        check(!survivors, "tasks survived blackhole retirement");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 && !(args.length == 5 && "healthy".equals(args[4])))
            throw new IllegalArgumentException("user ssh-port remote-port fixture [healthy]");
        boolean healthyOnly = args.length == 5;
        int rekeys = healthyOnly ? 50 : 3;
        int exchanges = healthyOnly ? 1024 : 64;
        int rekeyPauseMs = 100;
        int echoPauseMs = 5;
        File dir = new File(args[3]);
        Path ready = dir.toPath().resolve("blackhole-ready");
        Path active = dir.toPath().resolve("blackhole-active");
        Set<Thread> baseline = new HashSet<>(Thread.getAllStackTraces().keySet());
        ProgressSocket physical = new ProgressSocket();
        physical.setSendBufferSize(4096);
        physical.setTcpNoDelay(true);
        DefaultConfig config = new DefaultConfig();
        config.setTimeoutMs(60000);
        SSHClient ssh = new SSHClient(config);
        ssh.setSocketFactory(new TransportAbortComparison.OwnedFactory(physical));
        ssh.setConnectTimeout(TIMEOUT);
        ssh.getTransport().setDisconnectListener((reason, message) ->
                System.out.println("BLACKHOLE_DISCONNECT reason=" + reason + " message=" + message));
        // No socket read timeout: the independent progress observation
        // must trigger before ordinary library timeout. Explicit rekey
        // supplies an outstanding request during the network fault.
        ssh.setTimeout(0);
        Handler handler = new Handler();
        Set<Thread> library = new HashSet<>();
        Set<Thread> tasks = new HashSet<>();
        try {
            ssh.loadKnownHosts(new File(dir, "known_hosts"));
            ssh.connect(HOST, Integer.parseInt(args[1]));
            ssh.authPublickey(args[0], ssh.loadKeys(new File(dir, "client").getPath()));
            ssh.getRemotePortForwarder().bind(new RemotePortForwarder.Forward(HOST,
                    Integer.parseInt(args[2])), handler::accept);
            library.addAll(captureLibrary(baseline));
            check(!library.isEmpty(), "no SSHJ reader captured");
            try (Socket echo = peer(Integer.parseInt(args[2]), 'E');
                 Socket stopped = peer(Integer.parseInt(args[2]), 'W')) {
                exchange(echo, 0);
                FutureTask<Void> healthy = new FutureTask<>(() -> {
                    for (int i = 0; i < rekeys; i++) {
                        ssh.rekey();
                        if (healthyOnly) {
                            System.out.println("REKEY_COMPLETED index=" + (i + 1));
                        } else {
                            System.out.println("REKEY_PREFLIGHT_COMPLETED index=" + (i + 1));
                        }
                        // Pace the blackhole preflight exactly like the
                        // independent healthy stress; back-to-back rekeys
                        // can interfere with the concurrent channel probe.
                        Thread.sleep(rekeyPauseMs);
                    }
                    return null;
                });
                Thread healthyThread = start(healthy, "blackhole-healthy-rekey");
                tasks.add(healthyThread);
                try {
                    for (int i = 1; i <= exchanges; i++) {
                        exchange(echo, i);
                        if (healthyOnly && i % 128 == 0)
                            System.out.println("REKEY_ECHO_PROGRESS exchanges=" + i);
                        if (echoPauseMs > 0) Thread.sleep(echoPauseMs);
                    }
                } catch (IOException | AssertionError e) {
                    System.out.println("REKEY_HEALTHY_FAILURE echo=" + e + " rekey_done=" + healthy.isDone()
                            + " connected=" + ssh.isConnected() + " callbacks=" + handler.callbacks.get()
                            + " failures=" + handler.failures.get());
                    System.out.println("REKEY_TASK_STATE " + healthyThread.getState());
                    for (StackTraceElement frame : healthyThread.getStackTrace())
                        System.out.println("  at " + frame);
                    try { healthy.get(1, TimeUnit.SECONDS); }
                    catch (Exception rekeyError) { rekeyError.printStackTrace(System.out); }
                    throw e;
                }
                healthy.get(healthyOnly ? 45 : 15, TimeUnit.SECONDS);
                healthyThread.join(1000);
                check(!healthyThread.isAlive(), "healthy rekey task survived");
                exchange(echo, exchanges + 1);
                check(handler.failures.get() == 0, "failure in healthy control");
                System.out.println("REKEY_HEALTHY rekeys=" + rekeys + " echo_exchanges=" + (exchanges + 2)
                        + " same_channel_payload=verified");
                if (healthyOnly) {
                    handler.aborted.set(true);
                    physical.close();
                    handler.writeGate.countDown();
                    for (Thread t : handler.workers) t.interrupt();
                    Set<Thread> all = new HashSet<>(library);
                    all.addAll(handler.workers);
                    all.addAll(handler.openers);
                    all.addAll(tasks);
                    joinAll(all, 8);
                    for (Integer id : handler.channels)
                        check(ssh.getConnection().get(id) == null, "stale healthy-control channel");
                    check(handler.failures.get() == 0, "healthy-control worker failure");
                    ssh.close();
                    System.out.println("REKEY_STRESS_RESULT rekeys=" + rekeys + " payload=verified retirement=verified");
                    return;
                }

                // Host script installs exact 4-tuple DROP rules in both
                // directions. Ready/active files contain no credentials.
                Files.write(ready, Integer.toString(physical.getLocalPort()).getBytes(StandardCharsets.US_ASCII));
                long gateEnd = System.nanoTime() + 15 * SECOND;
                while (!Files.exists(active)) {
                    check(System.nanoTime() < gateEnd, "host did not install packet drop");
                    Thread.sleep(20);
                }
                handler.writeGate.countDown();
                long stallEnd = System.nanoTime() + 10 * SECOND;
                while (true) {
                    long since = physical.writingSince.get();
                    if (since != 0 && System.nanoTime() - since >= 250_000_000L) break;
                    check(System.nanoTime() < stallEnd, "no sustained physical write stall");
                    check(handler.failures.get() == 0, "worker failed before watchdog");
                    Thread.sleep(20);
                }
                FutureTask<Void> blocked = new FutureTask<>(() -> {
                    ssh.rekey();
                    return null;
                });
                Thread blockedThread = start(blocked, "blackhole-blocked-rekey");
                tasks.add(blockedThread);
                long observedAt = System.nanoTime();
                long rx = physical.received.get();
                long end = observedAt + 10 * SECOND;
                // Test-only receive-progress watchdog, armed by a proven
                // stalled write and an outstanding rekey request.
                while (System.nanoTime() - Math.max(observedAt, physical.lastReceive.get()) < 3 * SECOND) {
                    check(System.nanoTime() < end, "receive progress did not stop");
                    check(!physical.isClosed() && !blocked.isDone(), "premature transport/rekey completion");
                    Thread.sleep(20);
                }
                check(physical.received.get() == rx, "unexpected incoming bytes during drop");
                check(physical.writingSince.get() != 0, "physical write no longer blocked");
                check(ssh.isConnected() && !blocked.isDone(), "transport no longer in expected stalled state");
                check(handler.failures.get() == 0, "worker failed before watchdog");
                System.out.printf("BLACKHOLE_DETECTED rx_unchanged=true write_blocked=true rekey_pending=true elapsed_ms=%d%n",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - observedAt));
                handler.aborted.set(true);
                physical.close();
                for (Thread t : handler.workers) t.interrupt();
                for (Thread t : tasks) if (t.isAlive()) t.interrupt();
                Set<Thread> all = new HashSet<>(library);
                all.addAll(handler.workers);
                all.addAll(handler.openers);
                all.addAll(tasks);
                joinAll(all, 8);
                check(blocked.isDone(), "rekey task not settled");
                for (Integer id : handler.channels) check(ssh.getConnection().get(id) == null, "stale channel");
                FutureTask<Void> close = new FutureTask<>(() -> { ssh.close(); return null; });
                Thread closer = start(close, "blackhole-close");
                close.get(5, TimeUnit.SECONDS);
                closer.join(1000);
                check(!closer.isAlive(), "close survived");
                System.out.println("BLACKHOLE_RETIREMENT threads=exited channels=0 close=returned");
            }
        } finally {
            handler.aborted.set(true);
            handler.writeGate.countDown();
            physical.close();
            for (Thread t : handler.workers) t.interrupt();
            for (Thread t : tasks) t.interrupt();
        }
    }
}
