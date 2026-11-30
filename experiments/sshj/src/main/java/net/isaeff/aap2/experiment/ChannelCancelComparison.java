package net.isaeff.aap2.experiment;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.Channel;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Can one stalled channel be cancelled without retiring the transport? */
public final class ChannelCancelComparison {
    private static final String HOST = "127.0.0.1";
    private static final int TIMEOUT = 5000;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Socket open(int port, char mode) throws IOException {
        Socket socket = new Socket();
        try {
            if (mode == 'W') socket.setReceiveBufferSize(4096);
            socket.connect(new InetSocketAddress(HOST, port), TIMEOUT);
            socket.setSoTimeout(TIMEOUT);
            socket.getOutputStream().write(mode);
            socket.getOutputStream().flush();
            check(socket.getInputStream().read() == 'A', "channel not ready");
            return socket;
        } catch (IOException | AssertionError e) {
            socket.close();
            throw e;
        }
    }

    private static void probe(Socket peer, int value) throws IOException {
        peer.getOutputStream().write(value);
        peer.getOutputStream().flush();
        check(peer.getInputStream().read() == value, "existing sibling payload lost");
    }

    private static final class Fixture {
        final Set<Thread> workers = ConcurrentHashMap.newKeySet();
        final Set<Thread> openers = ConcurrentHashMap.newKeySet();
        final Set<Integer> ids = ConcurrentHashMap.newKeySet();
        final AtomicReference<Thread> writer = new AtomicReference<>();
        final AtomicReference<Channel.Forwarded> stalled = new AtomicReference<>();
        final AtomicLong bytes = new AtomicLong();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean aborted = new AtomicBoolean();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger count = new AtomicInteger();

        void accept(Channel.Forwarded channel) throws IOException {
            openers.add(Thread.currentThread());
            if (aborted.get() || count.incrementAndGet() > 3)
                throw new IOException("unexpected fixture channel");
            ids.add(channel.getID());
            Thread worker = new Thread(() -> serve(channel), "single-cancel-worker");
            worker.setDaemon(true);
            workers.add(worker);
            worker.start();
        }

        void serve(Channel.Forwarded channel) {
            boolean writeMode = false;
            try {
                channel.confirm();
                InputStream in = channel.getInputStream();
                OutputStream out = channel.getOutputStream();
                int mode = in.read();
                writeMode = mode == 'W';
                if (!writeMode && mode != 'E') throw new IOException("bad fixture mode");
                if (writeMode) {
                    stalled.set(channel);
                    writer.set(Thread.currentThread());
                }
                out.write('A');
                out.flush();
                if (writeMode) {
                    byte[] block = new byte[64 * 1024];
                    for (int i = 0; i < 1024 && !cancelled.get(); i++) {
                        out.write(block);
                        out.flush();
                        bytes.addAndGet(block.length);
                    }
                    if (!cancelled.get()) throw new IOException("64 MiB without stall");
                } else {
                    int value;
                    while ((value = in.read()) >= 0) {
                        out.write(value);
                        out.flush();
                    }
                    out.close();
                }
            } catch (IOException | RuntimeException e) {
                if (!aborted.get() && !(writeMode && cancelled.get())) {
                    failures.incrementAndGet();
                    System.out.println("SINGLE_CANCEL_UNEXPECTED " + e);
                }
            } finally {
                // A cancelled writer must first release the stream monitor.
                // The separate closer owns CHANNEL_CLOSE, not this worker
                // with its interrupt flag set.
                if (!writeMode || !cancelled.get()) {
                    try { channel.close(); }
                    catch (IOException e) {
                        if (!aborted.get()) failures.incrementAndGet();
                    }
                }
            }
        }
    }

    private static boolean windowWait(Thread t) {
        if (t == null || !t.isAlive()) return false;
        for (StackTraceElement f : t.getStackTrace()) {
            if (f.getClassName().equals("net.schmizz.sshj.connection.channel.Window$Remote")
                    && f.getMethodName().equals("awaitExpansion")) return true;
        }
        return false;
    }

    private static void finish(Socket peer) throws IOException {
        peer.shutdownOutput();
        check(peer.getInputStream().read() == -1, "expected sibling EOF");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !("observe".equals(args[4]) || "escalate".equals(args[4])))
            throw new IllegalArgumentException("user ssh-port remote-port fixture observe|escalate");
        boolean escalate = "escalate".equals(args[4]);
        Set<Thread> baseline = new HashSet<>(Thread.getAllStackTraces().keySet());
        File dir = new File(args[3]);
        int port = Integer.parseInt(args[2]);
        DefaultConfig config = new DefaultConfig();
        config.setTimeoutMs(60000);
        SSHClient ssh = new SSHClient(config);
        TransportAbortComparison.OwnedFactory factory = new TransportAbortComparison.OwnedFactory();
        ssh.setSocketFactory(factory);
        ssh.setConnectTimeout(TIMEOUT);
        ssh.getTransport().setDisconnectListener((reason, message) ->
                System.out.println("SINGLE_CANCEL_DISCONNECT reason=" + reason + " message=" + message));
        Fixture fixture = new Fixture();
        Thread closer = null;
        boolean escalationVerified = false;
        boolean peerDrainRequired = false;
        Set<Thread> library = new HashSet<>();
        try {
            ssh.loadKnownHosts(new File(dir, "known_hosts"));
            ssh.connect(HOST, Integer.parseInt(args[1]));
            ssh.authPublickey(args[0], ssh.loadKeys(new File(dir, "client").getPath()));
            ssh.getRemotePortForwarder().bind(new RemotePortForwarder.Forward(HOST, port), fixture::accept);
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (!baseline.contains(t) && t.getName().contains("sshj-Reader")) library.add(t);
            }
            check(!library.isEmpty(), "no reader captured");
            try (Socket sibling = open(port, 'E'); Socket stopped = open(port, 'W')) {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!windowWait(fixture.writer.get())) {
                    check(System.nanoTime() < end, "no SSH window stall");
                    check(fixture.failures.get() == 0, "pre-cancel worker failed");
                    Thread.sleep(20);
                }
                long bytes = fixture.bytes.get();
                Thread.sleep(250);
                check(fixture.bytes.get() == bytes && windowWait(fixture.writer.get())
                        && fixture.stalled.get().getRemoteWinSize() == 0, "stall not sustained");
                probe(sibling, 17);
                fixture.cancelled.set(true);
                Thread writer = fixture.writer.get();
                writer.interrupt();
                writer.join(3000);
                check(!writer.isAlive(), "cancelled writer did not exit");
                Channel.Forwarded channel = fixture.stalled.get();
                FutureTask<Void> close = new FutureTask<>(() -> { channel.close(); return null; });
                closer = new Thread(close, "single-cancel-close");
                closer.setDaemon(true);
                closer.start();
                // Deliberately do NOT drain or close the stopped TCP peer
                // until channel retirement has been verified.
                try {
                    close.get(5, TimeUnit.SECONDS);
                } catch (TimeoutException timeout) {
                    System.out.println("SINGLE_CANCEL_TIMEOUT channel=" + channel.getID());
                    for (Thread t : Thread.getAllStackTraces().keySet()) {
                        if (!t.isAlive() || !(t == closer || fixture.workers.contains(t)
                                || t.getName().contains("sshj-Reader"))) continue;
                        System.out.println("SINGLE_CANCEL_SURVIVOR " + t.getName() + " " + t.getState());
                        for (StackTraceElement frame : t.getStackTrace())
                            System.out.println("  at " + frame);
                    }
                    if (escalate) {
                        check(ssh.getConnection().get(channel.getID()) == channel,
                                "pending channel no longer registered");
                        check(!close.isDone(), "close no longer pending");
                        probe(sibling, 31);
                        // Do not release the stopped peer or reuse its slot.
                        // Retire the whole transport before opening a new one.
                        fixture.aborted.set(true);
                        factory.socket.close();
                        for (Thread worker : fixture.workers) worker.interrupt();
                        closer.interrupt();
                        Set<Thread> owned = new HashSet<>(library);
                        owned.addAll(fixture.workers);
                        owned.addAll(fixture.openers);
                        owned.add(closer);
                        long retireBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        for (Thread t : owned) {
                            long left = retireBy - System.nanoTime();
                            if (left > 0) t.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                        }
                        for (Thread t : owned) check(!t.isAlive(), "surviving task " + t.getName());
                        for (Integer id : fixture.ids)
                            check(ssh.getConnection().get(id) == null, "old channel still registered");
                        check(fixture.failures.get() == 0, "unexpected worker failure");
                        check(sibling.getInputStream().read() == -1, "old sibling not closed");
                        System.out.println("SINGLE_CANCEL_ESCALATION old_tasks=exited old_channels=0 sibling=closed stopped_peer_not_released=true");
                        escalationVerified = true;
                    } else {
                    // Diagnostic only: test whether a healthy sibling still responds
                    // while close is pending.
                    try {
                        probe(sibling, 31);
                        System.out.println("SINGLE_CANCEL_PENDING sibling=verified");
                    } catch (Exception | AssertionError e) {
                        System.out.println("SINGLE_CANCEL_PENDING sibling=failed " + e);
                    }
                    // Diagnostic only: release the stalled peer after the
                    // timeout to distinguish server drain from a local lock.
                    stopped.close();
                    try {
                        close.get(5, TimeUnit.SECONDS);
                        peerDrainRequired = true;
                        System.out.println("SINGLE_CANCEL_AFTER_PEER_CLOSE closer=returned");
                    } catch (Exception e) {
                        throw new AssertionError("channel close did not return after peer release", e);
                    }
                    }
                }
                if (!escalationVerified) {
                closer.join(1000);
                check(!closer.isAlive(), "channel closer did not exit");
                check(ssh.getConnection().get(channel.getID()) == null, "cancelled channel still registered");
                check(ssh.isConnected() && !factory.socket.isClosed(), "transport lost");
                probe(sibling, 29);
                try (Socket fresh = open(port, 'E')) {
                    probe(fresh, 43);
                    finish(fresh);
                }
                finish(sibling);
                System.out.println("SINGLE_CANCEL_RESULT writer=exited channel=retired old_sibling=verified new_channel=verified transport=connected peer_drain_required=" + peerDrainRequired);
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                boolean live = false;
                for (Thread t : fixture.workers) live |= t.isAlive();
                boolean registered = false;
                for (Integer id : fixture.ids) registered |= ssh.getConnection().get(id) != null;
                if (!live && !registered) break;
                check(System.nanoTime() < deadline, "remaining fixture channels did not retire");
                Thread.sleep(20);
            }
            check(fixture.failures.get() == 0, "worker failures");
            ssh.close();
            Set<Thread> readers = new HashSet<>(library);
            readers.addAll(fixture.openers);
            long readerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (Thread reader : readers) {
                long left = readerDeadline - System.nanoTime();
                if (left > 0) reader.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                check(!reader.isAlive(), "SSHJ reader survived normal close: " + reader.getName());
            }
        } finally {
            fixture.aborted.set(true);
            fixture.cancelled.set(true);
            factory.socket.close();
            for (Thread t : fixture.workers) t.interrupt();
            if (closer != null) closer.interrupt();
        }
        if (escalate && escalationVerified) {
            Fixture replacement = new Fixture();
            try (SSHClient fresh = new SSHClient()) {
                fresh.loadKnownHosts(new File(dir, "known_hosts"));
                fresh.setConnectTimeout(TIMEOUT);
                fresh.connect(HOST, Integer.parseInt(args[1]));
                fresh.authPublickey(args[0], fresh.loadKeys(new File(dir, "client").getPath()));
                fresh.getRemotePortForwarder().bind(new RemotePortForwarder.Forward(HOST, port), replacement::accept);
                try (Socket client = open(port, 'E')) {
                    probe(client, 57);
                    finish(client);
                }
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    boolean live = false;
                    for (Thread t : replacement.workers) live |= t.isAlive();
                    for (Thread t : replacement.openers) live |= t.isAlive();
                    for (Integer id : replacement.ids) live |= fresh.getConnection().get(id) != null;
                    if (!live) break;
                    check(System.nanoTime() < end, "replacement channel survived");
                    Thread.sleep(20);
                }
                check(replacement.failures.get() == 0 && replacement.count.get() == 1, "replacement failure");
            }
            System.out.println("SINGLE_CANCEL_RECOVERY new_generation=verified same_port=true");
        } else if (escalate) {
            System.out.println("SINGLE_CANCEL_RECOVERY escalation_not_needed=true");
        }
    }
}
