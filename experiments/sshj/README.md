# SSHJ qualification experiment

This branch is **not** a migration of AAP2 and must not be installed
on an enrolled production device. It starts at
`00a1f5338b2b71cf00e74d8ee5e2e8fb566b54a6`. The main Android
dependency, app ID, key alias, pin, profile, server and release
metadata are unchanged. No third-party source patch is authorized.

## Gates

| Stage | Required evidence |
|---|---|
| 1 | Identical JVM echo, client-first and target-first EOF cases through a disposable real OpenSSH server, comparing pinned JSch 2.28.8 and SSHJ 0.41.2. Require both client and target payload verification. An ordinary echo failure invalidates the half-close comparison. |
| 2 | Android 11 and 14 compatibility, API 24 floor assessment, use existing non-exportable P-256 Keystore key through public API, strict pinned host rejection before auth, no key regeneration or export. Enrollment SFTP and Direct Boot must remain possible. |
| 3 | Public API adapter with bounded socket/channel ownership, actual thread/task retirement, cancellation during DNS/TCP/KEX/auth/forward registration, no overlapping generations or stale admission, repeated STOP/RESET and secure retry policy. |
| 4 | Same R14 test through Android SOCKS, 64/64 greeting and relay capacity, T1–T4, repeated reconnect, slow/stopped readers in both directions, blackhole while writing, rekey and idle sessions. Record resource counts and recovery timing. |
| 5 | Compare code complexity, dependencies, security update path, APK footprint, CPU/PSS/FD/thread usage, throughput and latency on equivalent fixtures. Review default forwarding monitor and channel-open thread ownership; evaluate public ConnectListener adapter if needed, without modifying library internals. |
| 6 | Only after passing automatic gates and maintainer approval: signed in-place lab upgrade preserving identity/profile/pin, physical TC21/Cruise2 Direct Boot, power management, network switches, process recovery and unattended soak. |

Stage 1 uses the stock SSHJ SocketForwardingConnectListener. It is
an independent direct TCP forward test, not the Android R14 gate.
The comparison is runnable only on a disposable hosted CI runner,
with generated fixture keys and a separate loopback-only sshd.
A passing stage does not establish reliability of subsequent stages.
The JSch baseline is expected to fail at least one half-close order;
a different baseline is evidence to investigate, not proof of migration.

Other candidates: ConnectBot cbssh (Kotlin, newer library used by
ConnectBot; inspect API stability, forwarding and Keystore first),
Apache MINA SSHD (default NIO2 EOF and Android support concerns),
native libssh/libssh2 (JNI/ABI/Keystore maintenance burden).
SSHJ is first to qualify; no alternative is selected by source review
alone. Stop and report a failed mandatory gate rather than weaken it.
