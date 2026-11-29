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
