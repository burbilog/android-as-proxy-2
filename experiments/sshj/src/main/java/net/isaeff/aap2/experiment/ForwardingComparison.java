package net.isaeff.aap2.experiment;

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder;
import net.schmizz.sshj.connection.channel.forwarded.SocketForwardingConnectListener;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Stage 1: same real OpenSSH server, same wire protocol and target for
 * each library. No Android, SOCKS layer, custom forwarding listener,
 * production credentials or modified library sources.
 */
public final class ForwardingComparison {
    private static final String HOST = "127.0.0.1";
    private static final int TIMEOUT = 5000;
    private static final byte[] REQUEST = pattern(4096, 17);
    private static final byte[] RESPONSE = pattern(8192, 61);

    private static byte[] pattern(int length, int seed) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) bytes[i] = (byte) (i * 31 + seed);
        return bytes;
    }

    private static void expect(Socket socket, byte[] expected) throws IOException {
        byte[] actual = new byte[expected.length];
        new DataInputStream(socket.getInputStream()).readFully(actual);
        if (!Arrays.equals(expected, actual)) throw new IOException("payload mismatch");
    }

    private static void eof(Socket socket) throws IOException {
        if (socket.getInputStream().read() != -1) throw new IOException("expected directional EOF");
    }

    private static void send(Socket socket, byte[] data) throws IOException {
        socket.getOutputStream().write(data);
        socket.getOutputStream().flush();
    }

    private static boolean runCase(String lib, String mode, ServerSocket listener, int remotePort)
            throws Exception {
        FutureTask<Void> target = new FutureTask<>(() -> {
            try (Socket peer = listener.accept()) {
                peer.setSoTimeout(TIMEOUT);
                if ("target_first".equals(mode)) {
                    send(peer, RESPONSE);
                    peer.shutdownOutput();
                    expect(peer, REQUEST);
                    eof(peer);
                } else {
                    expect(peer, REQUEST);
                    if ("client_first".equals(mode)) eof(peer);
                    send(peer, RESPONSE);
                    if ("client_first".equals(mode)) peer.shutdownOutput();
                }
                System.out.printf("TARGET_VERIFIED lib=%s mode=%s%n", lib, mode);
            }
            return null;
        });
        Thread worker = new Thread(target, "fixture-target");
        worker.setDaemon(true);
        worker.start();

        boolean clientOk = false;
        boolean targetOk = false;
        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress(HOST, remotePort), TIMEOUT);
            client.setSoTimeout(TIMEOUT);
            if ("target_first".equals(mode)) {
                expect(client, RESPONSE);
                eof(client);
                send(client, REQUEST);
                client.shutdownOutput();
            } else {
                send(client, REQUEST);
                if ("client_first".equals(mode)) client.shutdownOutput();
                expect(client, RESPONSE);
                if ("client_first".equals(mode)) eof(client);
            }
            clientOk = true;
        } catch (IOException e) {
            System.out.printf("CLIENT_FAILURE lib=%s mode=%s type=%s message=%s%n",
                    lib, mode, e.getClass().getSimpleName(), e.getMessage());
        }
        try {
            target.get(TIMEOUT + 1000L, TimeUnit.MILLISECONDS);
            targetOk = true;
        } catch (Exception e) {
            System.out.printf("TARGET_FAILURE lib=%s mode=%s type=%s cause=%s%n",
                    lib, mode, e.getClass().getSimpleName(), e.getCause());
        }
        worker.join(1000);
        if (worker.isAlive()) throw new IOException("fixture target did not terminate");
        System.out.printf("RESULT lib=%s mode=%s client=%s target=%s%n",
                lib, mode, clientOk, targetOk);
        return clientOk && targetOk;
    }

    private static boolean exercise(String lib, ServerSocket target, int remotePort) throws Exception {
        if (!runCase(lib, "echo", target, remotePort)) {
            throw new IOException(lib + ": control echo failed; half-close result invalid");
        }
        boolean client = runCase(lib, "client_first", target, remotePort);
        boolean server = runCase(lib, "target_first", target, remotePort);
        System.out.printf("HALF_CLOSE lib=%s client_first=%s target_first=%s%n", lib, client, server);
        return client && server;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException(
                "usage: jsch|sshj user ssh-port remote-port fixture-directory");
        String lib = args[0];
        String user = args[1];
        int sshPort = Integer.parseInt(args[2]);
        int remotePort = Integer.parseInt(args[3]);
        File fixture = new File(args[4]);
        boolean passed;
        try (ServerSocket target = new ServerSocket(0, 16, InetAddress.getByName(HOST))) {
            target.setSoTimeout(TIMEOUT);
            if ("jsch".equals(lib)) {
                JSch jsch = new JSch();
                jsch.setKnownHosts(new File(fixture, "known_hosts").getPath());
                jsch.addIdentity(new File(fixture, "client").getPath());
                Session session = jsch.getSession(user, HOST, sshPort);
                session.setConfig("StrictHostKeyChecking", "yes");
                session.setConfig("PreferredAuthentications", "publickey");
                try {
                    session.connect(TIMEOUT);
                    session.setPortForwardingR(HOST, remotePort, HOST, target.getLocalPort());
                    passed = exercise(lib, target, remotePort);
                } finally {
                    session.disconnect();
                }
            } else if ("sshj".equals(lib)) {
                try (SSHClient ssh = new SSHClient()) {
                    ssh.loadKnownHosts(new File(fixture, "known_hosts"));
                    ssh.setConnectTimeout(TIMEOUT);
                    ssh.setTimeout(TIMEOUT);
                    ssh.connect(HOST, sshPort);
                    ssh.authPublickey(user, ssh.loadKeys(new File(fixture, "client").getPath()));
                    ssh.getRemotePortForwarder().bind(new RemotePortForwarder.Forward(HOST, remotePort),
                            new SocketForwardingConnectListener(new InetSocketAddress(HOST, target.getLocalPort())));
                    passed = exercise(lib, target, remotePort);
                }
            } else {
                throw new IllegalArgumentException("unknown library");
            }
        }
        // Baseline must reproduce at least one failure, while SSHJ must
        // pass both orders. A setup/control error is never an expected failure.
        if ("jsch".equals(lib) ? passed : !passed) {
            throw new AssertionError("unexpected half-close result for " + lib);
        }
    }
}
