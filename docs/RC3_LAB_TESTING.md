# RC3 laboratory workload and acceptance

This procedure is for disposable CI or spare enrolled lab devices only.
Do not run against production, a remote inaccessible phone or public
destinations. Do not clear data, revoke, uninstall or re-enroll to recover
a test without first recording the failure and obtaining authorization.

## Synthetic target and client

Run on a trusted lab host reachable from the Android device. Bind to its
explicit lab IPv4 address (loopback suffices on the emulator host). Keep
the synthetic service behind the lab firewall; it has no authentication.

```sh
python3 scripts/rc3-chaos.py serve --bind LAB_IPV4 --target-port 18888 > target.jsonl
```

On the SSH relay, use the approved test device's allocated port from
`aap2ctl list`. Replace the placeholders with actual lab values.

```sh
python3 scripts/rc3-chaos.py run --port ALLOCATED_PORT --target LAB_IPV4 \
  --target-port 18888 --seed 20261129 --rounds 20 --concurrency 16 \
  --settle 5 > workload.jsonl
```

Emulator CI uses target 10.0.2.2 with a host-loopback target. All SOCKS
connections originate on the relay loopback. The workload does not issue
external requests, modify the Android device or invoke recovery. The seed
reproduces operation choices, not thread or OS scheduling. The JSONL
contains configuration, operation start/end, measured relative times and
capacity results. Use separate result files for each run and retain the
corresponding target log. Each normal echo checks exact synthetic bytes.
Upload RST waits for a target acknowledgement of the partial upload;
download RST follows at least one received data byte. Neither proves
that the Android peer observed a TCP RST, because SSH terminates TCP.

A run first checks 64 held greetings and 64 held CONNECT relays (with
payload integrity) in separate phases, including 65th greeting rejection.
It repeats both after load. The workload stops after a failing wave, then
records residual capacity without automatically resetting the transport.
A baseline failure stops immediately. The settle delay is configurable;
if capacity is not restored, preserve evidence and allow the defined
cleanup deadline before distinguishing a transient from persistent leak.

## Independent real-SSH half-close (R14)

Use a fresh target log for each half-close run:

```sh
python3 scripts/rc3-chaos.py half-close --port ALLOCATED_PORT \
  --target LAB_IPV4 --target-port 18888 > half-close.jsonl
```

Client-first: send data and TCP FIN, then expect the exact response
after destination EOF. Target-first: receive target data and FIN, then
send additional payload. Verify both `half_close_client` records report
success and the target log contains `target_verified` for both
`client_first` and `target_first`. Client success alone is insufficient
because the OS can accept a write that is never delivered. CI separately
reports this observation; any warning/failure keeps R14 open. JSch's
current forwarded-channel EOF behavior requires investigation if this
fails. No change to the library is included in this harness.

## Confirmed emulator result and unresolved R14 gate

The [PR #53 E2E run](https://github.com/burbilog/android-as-proxy-2/actions/runs/46296963676)
tested head `bf12172b774efbad08400a9a1a766b14e0144d27` with JSch 2.28.8.
Five target fixture tests passed, all 320 seeded operations completed
without errors, and both greeting/relay capacities recovered to 64/64
after the workload (37.174 seconds total). R14 **failed in both directions**:

- Client-first: target verified the request and received EOF; client got
  `short read: 0/4096` instead of the response.
- Target-first: client reported `[Errno 107] Transport endpoint is not connected`;
  no target-first verified payload was recorded.

These are emulator results, not physical-device acceptance. Capacity
recovery is not proof of correct half-close.

The pinned JSch sources support the observed failure:
[`ChannelForwardedTCPIP.run()`](https://github.com/mwiede/jsch/blob/jsch-2.28.8/src/main/java/com/jcraft/jsch/ChannelForwardedTCPIP.java)
sends EOF on local input exhaustion and then unconditionally disconnects.
[`Channel.eof_remote()`](https://github.com/mwiede/jsch/blob/jsch-2.28.8/src/main/java/com/jcraft/jsch/Channel.java)
calls `IO.out_close()`, which closes the ordinary socket output stream
(and therefore the socket). As of the review on 2026-11-30, upstream
Latest was still 2.28.8 and upstream master retained both behaviors.
The SOCKS worker cleanup alone cannot correct them. The failure has not
been separately reproduced on RC2 hardware.

A socket factory wrapper could map remote EOF to output half-shutdown,
but cannot prevent the library's unconditional disconnect on local EOF
or preserve remote EOF delivery in both directions. Do not mask this by
delaying EOF, increasing timeouts or introducing a new protocol.

Preferred follow-up for maintainer approval: a minimal upstream JSch
fix scoped to socket-backed reverse channels, with an independent
OpenSSH reproducer, directional EOF/half-shutdown, terminal cleanup
on fatal error/channel close/session abort, no surviving worker/socket,
and compatibility tests for both EOF orders and concurrent close/rekey.
Avoid changing other channels' stream ownership semantics. Whether
to use a reviewed local build of the existing library while waiting
for upstream or wait for an upstream release is a separate explicit
dependency decision. No library change or upstream publication is
authorized by this test PR. R14 remains a candidate-readiness blocker
unless resolved or the requirement is explicitly revised.

## Repeated generation retirement

The disposable Android CI also exercises three additional targeted
server disconnects with eight held greetings and eight verified active
relays in each cycle. It requires EOF/reset on every old client socket,
successful HTTP through the restored tunnel, and fresh 64/64 greeting
and relay capacity with excess rejection after each reconnect.
The harness stops on failure and captures evidence before any further
restart. This test is not a physical network blackhole or Wi-Fi test.

For a spare lab device, the read-only workload helpers are also usable
independently:

```sh
python3 scripts/rc3-chaos.py hold --port ALLOCATED_PORT --target LAB_IPV4 \
  --concurrency 16 --timeout 15
python3 scripts/rc3-chaos.py capacity --port ALLOCATED_PORT --target LAB_IPV4 --settle 5
```

Run the hold command in one terminal; only after the `held_ready` event
may an administrator deliberately terminate the identified test
connection in another terminal. Hold expects closure within a shared
deadline, not merely successful TCP sends. The capacity command is for
use after old clients close and actual reconnection is verified.
Neither helper invokes a restart.

## Physical acceptance (not executed by this PR)

Record exact source commit, APK version/certificate, Android model and
OS, server version, power settings, network path, seed, operation count,
and timestamps. Use comparable RC2 and RC3 measurements. Keep diagnostic
reports private; do not commit private addresses or enrollment IDs.

| Gate | Required lab work |
| --- | --- |
| T1 | Hold 64 successful greetings, then 64 verified active relays; record excess demand and recovery |
| T2 | At least 100 ordinary-close cycles comparable to RC2 baseline |
| T3 | At least 300 abortive-close cycles comparable to RC2 baseline |
| T4 | Active transfer aborts on client and destination; record reclamation time |
| T5 | Slow/stopped readers in both directions, real blocked writes and half-close |
| T6 | Actual Wi-Fi switch/loss, transport blackhole, gateway restart and recovery |
| T7 | Repeated generation replacement and partial setup failures |
| T8 | Repeat critical scenarios on the second Android model |

The initial CI mixed run is not a substitute for the full T2/T3
capacity cycles, deterministic slow-reader/blackhole tests, rekey,
actual network transition, R14 or physical testing. The generator
currently covers only a subset of T1/T4 and mixed traffic; extend the
fixtures or use controlled manual lab procedures for the rest.

First run a 15–30 minute smoke, then at least two hours of mixed load
and a 24-hour unattended soak. Choose rounds/concurrency based on actual
observed run time; a seed or operation count does not guarantee duration.
Run several days of field-like usage before stable. Do not count
screen-on stress as unattended acceptance. Restore temporary power/screen
settings and verify restoration.

## On degradation

Before recovery, record `aap2ctl list --json`, `aap2ctl probe ID --json`,
the allocated listener and established SSH/TCP observations, workload
and target logs, and Android Copy diagnostics if accessible. Record
actual residual greeting/relay capacity and cleanup timing, along with
available thread/FD/PSS data. Do not infer health from an open listener.

After preserving evidence, compare ordinary waiting, one explicitly
approved targeted `aap2ctl restart ID --confirm` and, if required, Android
Disconnect/Connect. Check a new generation, successful greeting and
payload, and full capacity, not merely successful signal delivery.
Do not repeat restart blindly. See the RC3 plan for the full release
gates and unresolved deterministic cases.
