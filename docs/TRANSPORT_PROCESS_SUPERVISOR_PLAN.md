# AAP2 — Process-Isolated SSH Executor and Watchdog Plan

**Status:** Approved strategic direction; implementation plan. This document records the selected architecture and its gates. It is not evidence that code, CI, physical tests or release acceptance have completed.  
**Date:** 2026-11-30  
**Implementation branch:** design/transport-process-supervisor  
**Baseline:** master at 8526e7afb2db74dcf97315aebde2183fccecf4ec  
**SSH implementation:** mwiede/JSch 2.28.8

## 1. Strategic decision

AAP2 will retain **JSch 2.28.8** and move the SSH/SOCKS executor into a disposable Android process supervised by the existing main application process.

This is the chosen production strategy. It supersedes the earlier open-ended comparison of JSch and SSHJ for this work.

- Do not migrate the production transport to SSHJ or CBSSH.
- Do not maintain two production SSH implementations.
- Do not spend the next implementation cycle trying to fix every JSch lifecycle defect in-process.
- Do not fork JSch pre-emptively. A narrow upstream or local JSch patch may be considered only if a reproducible protocol/functional defect remains after process isolation and cannot be safely contained by replacing the executor process.
- Keep existing SSHJ experiment branches as historical experiments. Do not merge them into production or continue the migration investigation as part of this work.

The rationale is operational, not a claim that JSch is intrinsically more reliable than SSHJ. A fresh child process gives AAP2 a recovery boundary outside the SSH library: process exit releases that process's threads, sockets, file descriptors, heap and JSch static state. A watchdog can replace an executor whose in-process cleanup is stuck. This is expected to provide a better reliability/effort trade-off than changing libraries and then still needing a watchdog.

The process boundary does **not** make JSch bugs impossible, and it is not a security sandbox. It contains process-local failure and enables recovery; correct socket ownership, bounded work, structured diagnostics and end-to-end tests remain required.

### Relationship to the RC3 plan

This plan is the selected successor for the transport lifecycle architecture. It supersedes the conflicting in-process-only assumptions in the RC3 plan, including its default prohibition on process termination, **for the transport redesign described here**. The underlying RC3 technical acceptance requirements remain applicable where compatible: strict host-key pinning, SOCKS ownership and limits, bounded DNS, half-close correctness, Direct Boot, diagnostics, and real OpenSSH acceptance must still be preserved and tested inside the new architecture. This document does not by itself assign a release version, authorize a release, or declare RC3 complete; release scope must be reconciled explicitly before candidate preparation.

Reopen the SSH-library decision only if evidence shows one of the following:
1. A required SSH protocol behavior fails on a fresh executor process and cannot be fixed by configuration or a small, reviewable JSch patch.
2. A security issue in the pinned JSch version requires a dependency change.
3. A reproducible defect survives complete executor-process replacement and is demonstrated to be specific to JSch.

A theoretical claim that another library is "more stable" is not sufficient to reopen the decision.

## 2. Baseline and current implementation

The plan is based on the current master commit above, not on an unmerged experiment or test branch.

At this baseline:

- SocksForegroundService is the only foreground service and runs in the default application process.
- KeystoreSshTunnelManager currently combines retry policy, network callbacks, SSH setup, SOCKS lifecycle and generation retirement in that process.
- TransportGeneration, OwnedSshSocket, ForwardedSocketFactory and SshGenerationThreads already provide generation-local resource ownership and cancellation using public JSch APIs.
- JSch is pinned to 2.28.8 in gradle/libs.versions.toml.
- The phone-side SOCKS listener uses the stable local port 11080 and a 64-connection admission limit.
- DirectBootTunnelProfile is stored in device-protected storage. AndroidKeystoreIdentity keeps the permanent private key in Android Keystore.
- The current server CLI already has a greeting-only aap2ctl probe and a targeted aap2ctl restart ID [--confirm]. Restart identifies the OpenSSH process through the allocated reverse-listener socket and pidfd; it refuses when that listener is absent.
- DiagnosticHistory is a single-writer file queue. AAPLog and ConnectionStateHolder are process-local. They must not be independently initialized/written by both processes after the split.

RC3 chaos tooling and lab instructions are present in master. RC3 physical acceptance and the remaining explicitly listed lab gates are separate work; this plan does not declare RC3 complete and must not silently absorb unrelated RC3 changes. Do not cherry-pick the unmerged test/rc3-repeated-reconnect branch without reviewing its diff and keeping its scope separate.

Before implementation, re-read AGENTS.md, docs/RELEASE_POLICY.md, docs/RC3_TRANSPORT_RELIABILITY_PLAN.md and docs/CODE_REVIEW_DECISIONS_2026-11.md. The release policy remains authoritative.

## 3. Architecture

### 3.1. Parent process: Watchdog / Transport Supervisor

Keep SocksForegroundService in the default application process. It remains the only foreground service and owns the persistent notification.

The parent owns:
- persisted desired-running state and the Direct Boot profile;
- Connect, Disconnect, boot and package-update intent;
- retry/backoff and the existing authentication, host-key and Keystore throttling policy;
- Android default-network observation;
- user-visible connection state, durable issue state and app log;
- child binding, generation IDs, heartbeat deadlines, retirement and replacement;
- aggregation of child diagnostics and traffic counters.

The parent must never perform SSH, SOCKS relay, DNS resolution for the SSH transport, or blocking transport teardown. Binder callbacks and service lifecycle callbacks must do only bounded state updates and dispatch work to the supervisor. The parent main thread must remain responsive if the child or JSch blocks.

Retry state belongs to the parent and survives child replacement. A child restart must not reset security backoff.

### 3.2. Child process: SSH / SOCKS Executor

Add one non-exported, Direct-Boot-aware bound service in a dedicated process named, for example, :transport.

The service is:
- bound-only, not independently started by the application;
- non-sticky and not a foreground service;
- not exported;
- in a separate process but the same application UID;
- not declared as an Android isolatedProcess.

One child process owns exactly one connection attempt and, if successful, that one live tunnel generation. It owns:
- one JSch instance/session and its physical SSH TCP socket;
- the reverse-forward registration and forwarded sockets;
- the local SOCKS listener on port 11080;
- the SOCKS connection registry, workers and relay sockets;
- SSH and SOCKS DNS work;
- all JSch threads and process-local library state;
- transport deadlines, resource counters and the child-side emergency watchdog.

The child has no retry loop and does not persist desired-running or user-visible connection state. On a failed attempt, established-session failure, explicit stop or parent death, it reports a bounded structured result, attempts orderly cleanup, and then exits its **own process**. The parent applies backoff and creates the next child only after the previous child process death is confirmed.

One child per attempt is intentional. It prevents JSch static state, stale channels, stuck DNS workers and old threads from accumulating across reconnects.

### 3.3. Process boundary is not a security boundary

Both processes have the same app UID and package permissions. The child can access the same Android Keystore alias and device-protected app data. This is required for identity continuity and Direct Boot.

The child service must be non-exported and accept only the fixed AAP2 lifecycle protocol. Do not add arbitrary command execution, destination selection, file access or a general-purpose RPC interface. Do not pass private key bytes over Binder; the child calls AndroidKeystoreIdentity.getExisting() itself.

No new Android permission, Google account, cloud service, telemetry endpoint, server daemon or inbound network listener is required.

### 3.4. IPC contract

Use Android Messenger over Binder for a small asynchronous protocol. This avoids a new dependency and avoids synchronous remote method calls. Keep the message vocabulary and Bundle fields explicitly typed and versioned.

Use a dedicated HandlerThread for IPC dispatch in each process. A message handler may validate fields, update an atomic lifecycle signal and enqueue work; it must not perform JSch, socket, DNS, file I/O, waits or joins. Do not block Binder pool threads.

Parent-to-child messages:
- START: protocol version, parent-instance ID, generation ID, immutable non-secret tunnel profile, the parent callback Messenger, and a separate parent-owned lifetime Binder token.
- STOP: generation ID and a typed stop reason.
- SNAPSHOT: optional request for one bounded current snapshot; periodic heartbeat remains the normal path.

Child-to-parent messages:
- BOUND / STARTING;
- SSH_CONNECTED and FORWARD_READY as distinct transitions;
- HEALTH: heartbeat age, phase, SSH input-progress age, listener state, SOCKS occupancy/free slots, forwarded socket counts, worker/thread counts where available, byte counters and bounded failure counters;
- FAILED: typed failure category and phase;
- RETIRING / FINAL_SNAPSHOT.

Do not send raw exception messages, hostnames, usernames, keys, passwords, enrollment identifiers or arbitrary log strings in IPC. Use enum-like codes and bounded numeric fields. The parent writes received child events to the single diagnostic history.

Every message carries protocol version, parent-instance ID and generation ID. The parent ignores stale messages. The child accepts only one owner and one generation; it must never adopt a new parent or generation after its original parent has died.

The parent passes a separate lifetime Binder token owned by its process; the child links to that token's death. The callback Messenger is only the event channel. Both objects die with the parent process, but keeping the lifetime token separate makes ownership explicit and independently testable. If the parent process dies, the child begins retirement and self-terminates. A new parent process must not take over the old child.

Do not send network-change notifications to the child. The parent observes actual default-network changes and retires the current child. The next attempt uses the new default network.

### 3.5. Parent and child lifecycle

Parent state machine:

1. STOPPED — desired-running is false; no child is owned.
2. BINDING — parent is binding one child service for a new generation.
3. STARTING — child accepted START and is establishing SSH.
4. FORWARDING — SSH is established; reverse forwarding is being registered.
5. READY — reverse-forward registration was acknowledged and the child reports the SOCKS listener ready.
6. RETIRING — stop/failure/network change/health deadline; no replacement may start.
7. WAIT_CHILD_DEATH — parent has requested stop and is waiting for Binder/process death.
8. BACKOFF — old child death is confirmed; parent waits according to the existing retry policy.
9. RECOVERY_STUCK — child death was not confirmed within the recovery deadline; remain unavailable and do not create an overlapping executor.

Child state machine:

1. NEW — bound but no transport resources allocated.
2. STARTING / CONNECTING / FORWARDING — one connection attempt.
3. READY — one established SSH reverse forward and local SOCKS listener.
4. RETIRING — stop requested, parent death, operation deadline or transport failure.
5. SELF_TERMINATING — final snapshot sent; child is about to kill its own process.

Only the parent chooses a new generation and retry time. The child never reconnects itself. STOP persists desired-running=false in the parent before any IPC or cleanup. Late child messages cannot undo STOP, clear a newer issue or publish READY.

### 3.6. Process death and hard-stop policy

The child must contain a small emergency watchdog thread that is independent of the SSH executor and its blocking calls. It observes atomic stop/deadline signals and uses SystemClock.elapsedRealtimeNanos(). While healthy, the watchdog must park without periodic polling or recurring wakeups; retirement signals it and starts a bounded elapsed-realtime deadline.

Normal retirement:
1. Parent sends STOP asynchronously.
2. Child seals the generation and prevents new socket/channel admission.
3. Child closes the SOCKS listener and owned client/destination sockets, aborts the physical SSH socket independently of JSch teardown, and performs JSch cleanup off the IPC thread.
4. Child waits only within a bounded cleanup budget.
5. On successful cleanup, it sends FINAL_SNAPSHOT and calls Process.killProcess(Process.myPid()).
6. Parent waits for Binder death before starting another child.

Stuck retirement:
- The child emergency watchdog observes that the cleanup deadline has expired and calls Process.killProcess(Process.myPid()) itself.
- The parent never kills the child by PID. It does not use Binder.getCallingPid(), ActivityManager PID scans, process-name matching followed by a numeric kill, or force-stop of the package.
- Binder death is the confirmation that the old child process has exited. onServiceDisconnected alone is not treated as sufficient proof; handle binderDied, onBindingDied and automatic service rebind races explicitly.
- Unbind promptly after child death/disconnection so Android does not keep recreating a bound service for a generation the parent has retired. Android may reconnect an active BIND_AUTO_CREATE binding to a fresh service process after the old child dies. Treat every such Binder as a distinct stale executor: never send START, unbind immediately, and wait for that Binder's death too before creating the next generation. Any late onServiceConnected after retirement is stale, receives no START, and is immediately retired. A death notification for the original Binder alone is not sufficient if a replacement Binder has already been delivered.

If the child process is so completely unresponsive that its own emergency watchdog cannot run, the parent has no safe public pidfd-equivalent with which to force-kill only that process. In this case it must publish RECOVERY_STUCK and refuse to start an overlapping child. This is an explicit platform limitation, not a reason to add an unsafe PID kill. The feasibility spike must measure how often the watchdog can recover from the actual JSch/SOCKS blocking cases we care about.

A Binder token death, child process death, and child service disconnection are related but distinct events. Test the actual Android lifecycle; do not assume that a bound-only service is never recreated while a binding remains active.

### 3.7. Direct Boot, identity and updates

The child service is Direct-Boot-aware. The parent reads the existing device-protected profile and passes a validated immutable snapshot to the child.

Required invariants:
- the permanent private key remains in Android Keystore;
- child uses getExisting(), never getOrCreate();
- missing alias is a hard failure, never a reason to silently generate a new identity;
- pinned host-key bytes, negotiated algorithm pinning and strict host-key verification remain unchanged;
- desired-running remains parent-owned and is persisted before stop/reset;
- profile format, Keystore alias, enrollment protocol, applicationId and signing certificate remain unchanged;
- in-place APK update preserves enrollment and reconnect intent;
- no required unlock, account, permission or new user action is introduced.

Keystore access from :transport before first unlock is a feasibility gate, not an assumption. Test Android 11 and Android 14.

### 3.8. Time and suspend

All Android deadlines, ages, retry scheduling and watchdog comparisons must use SystemClock.elapsedRealtime() / elapsedRealtimeNanos(), which include deep sleep. Audit every use of System.nanoTime(), currentTimeMillis() and Thread.sleep() in transport code.

This does **not** mean watchdog threads execute during deep sleep. No AlarmManager, exact alarm, allowWhileIdle alarm, WakeLock or WifiLock is added. On resume, the parent and child compare elapsed-realtime deadlines and immediately process expired state. The foreground service remains the primary execution owner.

Keep the existing optional battery-optimization settings shortcut. Do not require a battery exemption or make the remote device holder diagnose Doze settings.

### 3.9. SSH liveness and JSch watchdog signals

Keep JSch 2.28.8 and the existing bounded keepalive configuration as the starting point:
- ServerAliveInterval = 15 seconds;
- ServerAliveCountMax = 2.

Do not claim that OpenSSH ClientAliveInterval sends an unconditional packet every 15 seconds. OpenSSH ClientAlive probes are sent after a period without data from the client; they are not a guaranteed periodic heartbeat while traffic continues.

Instrument OwnedSshSocket.getInputStream() with a small FilterInputStream that updates a monotonic last-SSH-input-progress timestamp after successful reads. This is a count of inbound SSH bytes, **not** a confirmed keepalive acknowledgement. Do not parse SSH packet payloads or infer the reply to a particular request.

The child reports separately:
- child IPC heartbeat;
- JSch Session.isConnected state;
- last inbound SSH byte progress age;
- current setup/forwarding phase and its absolute deadline;
- reverse-forward acknowledgement state;
- SOCKS listener and resource snapshot.

JSch's own ServerAliveCountMax behavior remains the primary SSH blackhole detector. The independent child watchdog is a backstop: if the expected JSch timeout window plus measured grace expires, input progress is stale and the session still appears connected or its executor is stuck in a phase, retire the child. Set final thresholds from real blackhole/latency tests, not from the incorrect assumption that every incoming packet is a keepalive reply.

### 3.10. SOCKS and data-plane health

Do not equate any one of these with end-to-end health:
- child process alive;
- IPC heartbeat;
- TCP socket connected;
- Session.isConnected;
- reverse-forward registration acknowledged;
- local SOCKS listener bound;
- SOCKS greeting successful.

The child reports the existing structured SOCKS snapshot: 64-slot limit, occupied/free slots, handshake/DNS/connect/relay/half-close/closing counts, active tasks, accepted/completed/rejected totals, termination reasons, oldest connection age, write-stall age, forwarded socket counts and creation age where available.

Rules:
- Full capacity under legitimate load is SATURATED, not proof of a broken executor. Never kill the child merely because free slots reach zero or a connection is rejected.
- Forwarded sockets may temporarily outnumber registered SOCKS connections during channel creation/admission/close handoff. Do not retire on a raw forwarded > registry comparison. Track age and persistent discrepancy; require evidence and a tested threshold before using it as an automatic failure condition.
- Do not run 64 parallel greetings as a production health check. Full-capacity tests remain laboratory tests.
- A local self-probe may be considered only if it is bounded, low-frequency, does not consume a meaningful share of the 64 slots and has a clear signal beyond the existing listener/registry snapshot. It is not part of the first migration.

The current server aap2ctl probe tests TCP and SOCKS greeting only. Extend it, without adding a new protocol or daemon, so an administrator can optionally test SOCKS CONNECT and a bounded payload/banner exchange to an explicitly selected controlled target. The default probe remains non-mutating and must state exactly what it verified. Use monotonic deadlines and distinguish TCP, greeting, CONNECT and payload stages.

A controlled echo target can verify exact round-trip payload bytes. An SSH-banner target can verify that the phone can establish a new outbound TCP connection and return data. The target is explicit; do not silently assume port 22 or invent a server hostname. This probe is diagnostic and must not automatically reset a device in the first implementation.

The server-side probe is the independent way to detect a reverse-forward/data-plane failure that the child cannot observe from inside the phone. Process isolation alone cannot prove or detect every silent reverse-channel failure. After the probe is reliable and false positives are measured, a systemd oneshot/timer recovery policy may be proposed separately. Do not add automatic server resets in this change.

### 3.11. Server-side targeted restart

Keep the existing aap2ctl restart ID [--confirm] behavior and its current safety boundary:
- inspection-only by default;
- explicit confirmation required to send SIGTERM;
- target only the uniquely validated OpenSSH session owning the selected device's allocated loopback listener;
- use pidfd and revalidate identity;
- do not change enrollment, keys, accounts, UID/GID, ports, sshd configuration or other devices.

If no allocated listener exists, report no_listener/not_connected and fail closed. **Do not** add a UID-wide or process-tree search for sessions without a listener. Do not add a reset alias merely for naming. Do not use pkill, killall, process titles or numeric PID fallback.

The existing restart command is an independent administrative recovery path; it is not a replacement for the Android watchdog and does not prove recovery merely because a signal was sent.

## 4. Implementation phases

### Phase 0 — Freeze decisions and establish measurable baseline

- Record this JSch/process-isolation decision in this plan.
- Keep the production dependency pinned to mwiede/JSch 2.28.8.
- Do not merge SSHJ experiment branches.
- Review current master, RC3 acceptance status, CI workflows and test branch diffs. Keep pending RC3 work separate.
- Capture baseline diagnostics and existing 64-slot/chaos results on disposable infrastructure.
- Inventory every process-global/static object, thread pool, DNS lane, writer, file, socket and Android singleton that currently assumes a single process.

Exit gate: a reviewed list of state/resources that must move to the child and state/resources that must remain parent-only.

### Phase 1 — Server-side end-to-end diagnostic probe

This is a small, independent diagnostic improvement and should precede the Android migration.

- Extend the existing aap2ctl probe; do not create a new daemon or management channel.
- Preserve the default TCP + SOCKS greeting check.
- Add an explicit target mode for SOCKS CONNECT and either exact echo payload or SSH banner verification.
- Apply one total monotonic deadline; bound payload size and read length.
- Report stage, elapsed time, CONNECT result, payload/banner result and end_to_end_verified accurately.
- Add Python unit tests for protocol encoding, partial reads, timeout, EOF, invalid replies, IPv4/IPv6/domain targets and exact payload/banner checks.
- Add disposable OpenSSH + Android integration coverage. The existing rc3-chaos.py harness remains the source for controlled capacity/chaos tests.
- Do not run high-concurrency probes or automatic reset in production.

Exit gate: the tool can distinguish listener/greeting success from a real CONNECT and data exchange, and tests prove that it does not claim end-to-end success after greeting alone.

### Phase 2 — Android process feasibility spike

No transport migration yet. Add the smallest possible :transport bound-service prototype and tests.

Prove:
- service starts in the exact :transport process, is non-exported and Direct-Boot-aware;
- child and parent have the expected same app UID, while remaining separate Linux processes;
- Messenger commands/events are asynchronous and bounded;
- child can link to the parent Binder death token and self-terminate when the parent dies;
- child can self-terminate on STOP and on its own cleanup deadline using Process.killProcess(Process.myPid());
- parent receives Binder death and does not start a replacement before it;
- Android's automatic bound-service rebind behavior is fenced and does not start a stale generation;
- child can call AndroidKeystoreIdentity.getExisting() using the existing alias without exporting key material;
- the child does not create a second foreground notification/service;
- a blocked test worker does not block parent UI/service lifecycle or the child emergency watchdog;
- behavior after parent process death, child process death, child hang, rapid Connect/Disconnect and service recreation is understood.

On Zebra TC21 / Android 11 and Seuic Cruise2 / Android 14, record:
- process name and UID;
- child and parent PSS;
- child oom_adj / process importance while parent FGS is active;
- child startup and self-termination time;
- Binder death and rebind sequence;
- Direct Boot behavior before first unlock;
- Keystore existing-key access.

Do not implement parent-side PID killing. If the self-watchdog cannot terminate the child in the blocking scenarios relevant to JSch/SOCKS, stop and revise the design rather than adding an unsafe PID fallback.

Exit gate: process lifecycle and self-termination are demonstrated on both target devices, and the additional memory/importance cost is acceptable.

#### Phase 2 preliminary evidence — Android 11 CI emulator (2026-11-30)

This is preliminary automated evidence, not the Phase 2 exit gate. It does not replace tests on the Zebra TC21 / Android 11 or Seuic Cruise2 / Android 14.

Successful A1 runs: GitHub Actions run 46458831108 (initial process-boundary suite) and run 46461846988 (child signing, blocked-worker and ten-cycle cleanup), on the process-spike branch.

Verified in that run:
- the transport service starts in a distinct process with the app UID, is non-exported, Direct-Boot-aware and not a foreground service;
- asynchronous Messenger identity check completes using the existing Keystore alias, and the child performs a real signature operation with the existing private key;
- stale generations, a missing parent lifetime token and a second parent attachment are rejected;
- Android rebinds the still-active BIND_AUTO_CREATE connection after child death; the parent unbinds the replacement Binder before a new generation;
- ten repeated bind/unbind cycles each release their child process;
- child exits after STOP, last-binding release, a permanently blocked worker and death of a separate parent lifetime token;
- the parent event callback remains alive when the independent lifetime-token process dies;
- the existing-key Direct Boot probe successfully signs before first user unlock;
- Aap2Application gates DiagnosticEvents.initialize() through AndroidProcessIdentity.isMainProcess(); the child and debug lifetime-token process therefore do not start another DiagnosticHistory writer;
- the complete A1 enrollment / real OpenSSH / reverse SOCKS / update / targeted server restart / pre-unlock / revoke scenario remains green.

One Android 11 emulator observation from run 46457318380:
- bind-to-connected callback: 36 ms;
- child PSS at measurement: 16,837 KB;
- child process importance while the parent FGS was active: 125.

These are single emulator observations, not device acceptance values or a memory budget. Measure both target devices before deciding whether the extra process cost is acceptable.

Separate RC3 gate: the same A1 run completed successfully, but the optional real-SSH half-close test still emitted the existing warning that both half-close directions were not verified. It remains an independent candidate-readiness blocker and is not waived by this process-spike result.

A follow-up CI workflow now runs the full A1 scenario on Android API 30 and API 34 emulators in parallel (run 46464102884). This is emulator coverage only; it does not substitute for physical TC21 / Cruise2 validation.

Still required before Phase 2 exit:
- verify the newly added strict 2-second blocked-worker shutdown bound and capture actual startup / shutdown metrics in CI;
- test on Zebra TC21 / Android 11 and Seuic Cruise2 / Android 14, including PSS, importance, Binder death/rebind timing and Direct Boot;
- confirm on both target devices that no vendor-specific process/application initialization changes the single-writer behavior.

No SSH or SOCKS implementation has been moved into the child. This remains a feasibility spike.
### Phase 3 — Split supervisor from executor

Refactor the current KeystoreSshTunnelManager responsibilities:

Parent TransportSupervisor:
- owns desired-running checks, network callback, retry sequence/backoff, connection issue policy, UI state and child IPC;
- starts one child for one generation;
- waits for child Binder death before applying retry/backoff and creating another child;
- never owns a JSch Session, SOCKS listener, transport socket or DNS worker.

Child TransportExecutor:
- owns one attempt and one complete SSH/SOCKS generation;
- loads the existing Keystore key with getExisting();
- uses the pinned JSch 2.28.8 implementation and existing public SocketFactory / ThreadFactory hooks;
- starts the SOCKS listener and registers the existing reverse forward;
- reports structured state and health snapshots;
- has no retry loop and no durable user-facing state.

Keep SocksForegroundService as the only foreground service. Keep the same applicationId, package, local SOCKS port, 64-slot limit, profile format, enrollment, signing identity and server account.

Move process-local diagnostics deliberately:
- only the parent owns DiagnosticHistory's writer and AAPLog/UI listeners;
- child events and snapshots are forwarded through the typed IPC protocol;
- do not let parent and child write the same events.log/events.previous.log files concurrently;
- ConnectionStateHolder and ConnectionIssueStore are parent-owned;
- child never persists desired-running or clears a durable issue.

The child process is one-shot. On any failed connection attempt or established transport retirement it sends a final structured result and exits; parent owns the next attempt.

Exit gate: existing connect/disconnect, host-key pinning, authentication policy, SOCKS functionality and Direct Boot semantics are preserved with the transport in the child.

### Phase 4 — Independent watchdogs and recovery policy

Parent watchdog:
- checks child heartbeat using elapsed-realtime age;
- checks generation/phase deadlines and the age of the latest child health snapshot;
- serializes network change, user STOP, child failure and retry decisions;
- requests STOP when the child misses its heartbeat deadline;
- waits for Binder death and never overlaps a child;
- publishes RECOVERY_STUCK if death is not confirmed.

Child emergency watchdog:
- runs independently from the JSch/transport executor and IPC handler;
- observes parent Binder death, stop request, setup/forwarding deadline, SSH input-progress deadline and cleanup deadline;
- initiates bounded retirement;
- self-kills the process if orderly cleanup does not complete within the configured grace.

Start with conservative values based on the existing phase budgets and JSch keepalive behavior. Tune only from recorded tests. Do not create a second retry loop in the child.

Preserve existing retry classifications:
- host-key mismatch remains blocked and is retried only according to the existing hourly policy;
- authentication failures retain the current consecutive-failure policy;
- local Keystore failure never regenerates identity;
- network and ordinary transport failures use bounded backoff;
- child process restart does not reset any of these policies.

Exit gate: blackhole, stalled SSH setup, stuck JSch teardown and child crash cause a clean process replacement without blocking the parent or overlapping generations.

#### Phase 3/4 preliminary emulator evidence (2026-11-30)

At commit `8831029d5e4046c46679dec4da57c6855f5e7c1f`, all six CI workflows passed, including
[A1 API 30/34](https://github.com/burbilog/android-as-proxy-2/actions/runs/46487823190)
and [Android build/unit tests](https://github.com/burbilog/android-as-proxy-2/actions/runs/46487822530).
This verifies the process split, real OpenSSH SOCKS payload, targeted server
restart, package replacement, pre-unlock identity use, and isolated lifecycle
tests. The seeded workload restored both 64-greeting and 64-relay capacity.

| Emulator | Child PSS with parent FGS | Child importance | Blocked-worker STOP to death |
| --- | ---: | ---: | ---: |
| API 30 | 20,155 KiB | 125 | 305 ms |
| API 34 | 37,629 KiB | 125 | 306 ms |

These are single measurements taken with test instrumentation and a temporary
additional Binder client; they are not an uncontaminated background importance
measurement, a hard memory budget, or physical-device acceptance. The isolated
blocked-worker test is not equivalent to a blocked JSch teardown on a live tunnel.

The [first live fault-injection run](https://github.com/burbilog/android-as-proxy-2/actions/runs/46526551592)
at `c19d53a677cd3dd5599bd77c732b78c604f07d5c` produced these results:

| Scenario | API 30 | API 34 |
| --- | --- | --- |
| Child SIGKILL, three consecutive recoveries | Injection denied (run-as) | 12, 15, 26 s |
| Original child retired during SSH blackhole | Not reached | 43 s |
| SOCKS payload after lifting blackhole | Not reached | 43 s |
| Both 64-slot capacity checks after faults | Not reached | Passed |
| Same parent PID throughout the fault tests | Not completed | Passed |

The API 30 failure was `kill: Permission denied` in the test injector;
no successful SIGKILL or subsequent blackhole was demonstrated there.
The precise permission-denial mechanism was not established. The revised
fixture uses root adb only on a verified disposable debuggable emulator,
restores ordinary shell adb before the network test, and does not change
SELinux or app privileges. It distinguishes failed adb process queries
from a successfully observed empty process list. This is external test
injection, not a production recovery API or numeric PID fallback.
The revised run remains pending. Real JSch half-close, live stuck teardown,
100+ replacements, and physical acceptance remain independent gates.


### Phase 5 — Regression, chaos and physical acceptance

Automated tests:
- Messenger protocol versioning, malformed messages, stale generation IDs and late callbacks;
- STOP during bind, SSH connect, authentication, reverse-forward registration and READY;
- child self-kill after normal stop, failed attempt, parent Binder death and cleanup timeout;
- child crash / LM kill and Android bound-service rebind;
- parent process death/recreation with desired-running true and false;
- no child retry loop; replacing a child alone does not reset parent-owned retry/security policy, while a confirmed healthy transport resets the existing consecutive-failure and network-backoff state;
- diagnostic writer is single-process; child events reach parent;
- no private key or secret appears in IPC, logs or diagnostics;
- all Android deadlines use elapsed realtime;
- JSch reader blackhole, inbound-progress stall, rekey and reverse-forward setup deadlines;
- SOCKS saturation does not cause false retirement;
- persistent resource discrepancy is measured before any automatic action;
- repeated process replacement returns SOCKS slots, sockets, threads, DNS tasks and file descriptors to baseline.

Use existing RC3 workload fixtures and add cases for:
- SSH reports connected while SOCKS capacity has degraded;
- legitimate 64-connection saturation and recovery without child restart;
- repeated abrupt client disconnects and active transfer aborts;
- blackhole without TCP RST;
- one-way network loss and gateway restart;
- half-close through real OpenSSH reverse forwarding;
- 25 child SIGKILL/replacement cycles on every PR E2E run; 100 cycles on explicit
  workflow dispatch, with per-generation parent/child VmRSS, thread and FD
  measurements retained as CI artifacts. Thread/FD high-water tripwires are
  deliberately conservative; RSS is recorded, not hard-gated until physical
  device baselines establish realistic variance.
- A separate multi-hour/24-hour unattended soak remains outstanding.

Physical tests on both Zebra TC21 / Android 11 and Seuic Cruise2 / Android 14:
- Direct Boot before unlock;
- screen off, unplugged, forced Doze and suspend/resume;
- Wi-Fi loss/restore and Wi-Fi/mobile transition;
- parent death, child death and child watchdog self-kill;
- server-side targeted restart;
- in-place APK update with desired-running true and false;
- memory/PSS, oom_adj, startup time, battery impact and resource counts.

Do not disturb an enrolled production phone. Use disposable test enrollment, server accounts and controlled destinations. Do not clear app data, uninstall, revoke or re-enroll to recover a test before preserving useful diagnostics and obtaining explicit authorization.

Exit gate: repeated failure cycles recover without resource growth; the parent remains responsive; the old child is confirmed dead before replacement; and end-to-end SOCKS CONNECT/payload succeeds after recovery.

#### Phase 5 CI evidence — process churn and R14 pass (2026-12-01)

At commit `a23f5cc13cca4ed2fa87086ab81b4ec591d35334`, all six GitHub Actions workflows passed: [Android build 46595934002](https://github.com/burbilog/android-as-proxy-2/actions/runs/46595934002), [A1 real Android/OpenSSH E2E 46595934105](https://github.com/burbilog/android-as-proxy-2/actions/runs/46595934105), S1 doctor/integration and S2 enrollment/approval-revoke. The Android build executed both `:app:compileJschPatch` and `:app:patchedJschJar`, plus GitHub/F-Droid assembly and unit tests.

Both Android API 30 and API 34 passed the complete A1 scenario, including the strict R14 test. Both half-close directions passed through the actual Android JSch reverse-forward channel, SOCKS5 relay and controlled target:
- client-first: target received the full request after EOF, sent the 4096-byte response, and the remote client received it before EOF;
- target-first: remote client received target EOF, then sent the remaining payload; the target verified the complete payload.
- target-side evidence was required and present for both modes.

| Metric | API 30 | API 34 |
| --- | ---: | ---: |
| Child replacement cycles | 25/25 | 25/25 |
| Recovery per SIGKILL cycle | 12–13 s | 12–13 s |
| Parent threads, baseline → max | 23 → 24 | 23 → 23 |
| Parent FDs, baseline → max | 56 → 56 | 79 → 79 |
| Child threads, baseline → max | 35 → 35 | 34 → 34 |
| Child FDs, baseline → max | 53 → 53 | 75 → 75 |
| Parent RSS, baseline → max | 113,464 → 120,928 KiB | 108,760 → 110,812 KiB |
| Child RSS, baseline → max | 113,072 → 113,176 KiB | 106,188 → 106,964 KiB |

RSS is observational, not a hard budget. Thread and FD high-water tripwires passed on both APIs.

Also passed on both APIs:
- old child retired during a TCP blackhole in 46 seconds; after connectivity returned, SOCKS payload recovered in 11 seconds;
- mixed workload restored all 64 greeting and 64 relay slots;
- signed in-place APK update preserved Keystore identity, pinned host key and live SOCKS;
- explicit Disconnect suppressed update auto-restart; explicit Connect resumed;
- Direct Boot used the existing Keystore identity before first unlock;
- server-side revoke terminated the Android reverse SOCKS listener.

The patch CI exposed and fixed two implementation/test issues before this green run:
- A SOCKS connection rejected at admission may be closed while `Socket.connect()` is still in progress. The factory now detects this race and the test accepts either a thrown connect failure or an already-closed returned socket, while checking registry accounting.
- The first owner-close callback aborted JSch immediately after every SOCKS handler completion, discarding graceful replies such as `05 FF`. The callback is now restricted to forced timeout/error/shutdown paths; normal EOF, negotiation completion and DNS/CONNECT failure replies drain through JSch first. A dedicated regression test covers unsupported-auth response delivery.

The JSch channel wait after local EOF has a monotonic 180-second **idle** bound, refreshed only after reverse-direction channel payload is delivered. This matches the SOCKS half-close idle policy without imposing an absolute duration on long active transfers. See [JSCH_2.28.8_AAP2_PATCH.md](JSCH_2.28.8_AAP2_PATCH.md).

This is emulator evidence, not physical-device acceptance. Still outstanding: the explicit 100-cycle workflow-dispatch run, multi-hour/24-hour unattended soak, and physical TC21 / Cruise2 acceptance. PR #60 remains Draft; no release is authorized by this evidence.

## 5. Security and compatibility invariants

- Strict pinned SSH host-key verification and pinned host-key algorithm remain mandatory on every child generation.
- Android private key never leaves Android Keystore; child uses only the existing alias.
- Child service is non-exported and accepts only the fixed AAP2 IPC protocol.
- Parent is the sole authority for desired-running, retry policy and user-visible durable state.
- No arbitrary command execution, server-to-phone command channel, shell access, new SSH channel or new management protocol.
- Server remains stock OpenSSH, systemd and Python standard library.
- Server reverse SOCKS listener remains bound to 127.0.0.1 on the allocated device port.
- Phone SOCKS listener remains on 127.0.0.1:11080; access to Android localhost, LAN and Internet TCP remains intentional.
- Preserve the 64-connection admission limit. Do not raise limits to mask leaks.
- No new permission, external telemetry, cloud dependency, required account or mandatory battery exemption.
- Preserve applicationId net.isaeff.android.asproxy2, signing certificate, enrollment metadata, profile format, Keystore alias and in-place update compatibility.
- No production reset, account mutation, release publication or destructive operation is authorized by this plan.

## 6. Explicitly rejected or deferred proposals

Rejected:
- production migration to SSHJ or CBSSH as part of this effort;
- parent-side child kill by PID, including Binder.getCallingPid() and ActivityManager process scans;
- process-wide UID kill, force-stop or numeric PID fallback;
- search for OpenSSH sessions when the allocated reverse listener is absent;
- assuming ClientAliveInterval is an unconditional 15-second server heartbeat;
- treating last inbound SSH bytes as proof of a particular keepalive acknowledgement;
- sending SOCKS 05 FF before reading a valid client greeting;
- retiring on free slots == 0 or a raw forwarded-socket count greater than registry occupancy;
- 64 parallel production greeting probes;
- AlarmManager/WakeLock as a way to keep SSH alive through Doze;
- a new server daemon, inbound port, custom management channel or external telemetry.

Deferred pending evidence:
- systemd oneshot/timer that automatically probes and restarts devices;
- a local Android self-probe beyond cheap listener/registry invariants;
- a broad JSch fork or SSH-library migration. A narrow local `ChannelForwardedTCPIP` patch is now evidence-backed and under validation; see [JSCH_2.28.8_AAP2_PATCH.md](JSCH_2.28.8_AAP2_PATCH.md);
- new process-management mechanisms beyond child self-termination and Binder death;
- additional server-side recovery logic beyond the existing targeted restart.

## 7. Known limitations and decision gates

1. **Completely unresponsive child:** Android has no general public pidfd equivalent for an app to safely kill one same-UID sibling process by identity. The child self-watchdog is the recovery mechanism. If it cannot run, the parent fails closed in RECOVERY_STUCK; no unsafe PID kill is added.
2. **Silent reverse-forward degradation:** a child can be alive and receive SSH traffic while the server-side reverse-forward data plane is partially broken. The server-side end-to-end probe is required to diagnose this. Automatic timer-based recovery is a separate decision after false-positive testing.
3. **Doze/suspend:** elapsed-realtime deadlines include sleep, but code does not execute while the CPU is suspended. Recovery occurs after the device resumes; no claim of continuous connectivity during Doze.
4. **Direct Boot Keystore:** access to the existing key from the secondary process before first unlock must be physically demonstrated.
5. **Process importance and memory:** same-UID bound child importance and additional PSS must be measured on both target OEM devices.
6. **Android service recreation:** bound-service automatic rebind behavior must be tested and fenced; do not assume process names alone prevent overlapping or stale service instances.
7. **JSch protocol edge cases:** process replacement contains process-local state but does not fix a reproducible protocol defect. R14 reproduced a directional EOF defect in JSch 2.28.8; the narrow local patch is under CI validation. Real OpenSSH half-close and rekey tests remain mandatory.

## 8. Completion definition

This work is complete only when:
- the JSch 2.28.8 child executor and main-process watchdog are implemented;
- the child self-termination and Binder-death lifecycle is demonstrated on Android 11 and Android 14;
- no replacement executor starts before the previous process death is confirmed;
- parent-owned desired-running, retry/security policy, diagnostics and user state survive child replacement;
- Direct Boot, Keystore identity, pinned host key and in-place APK update remain intact;
- server probe distinguishes greeting from CONNECT/payload verification;
- repeated crash, blackhole, saturation and reconnect cycles return resources to baseline;
- real OpenSSH reverse-forward half-close passes in both directions on API 30 and API 34;
- physical acceptance and CI results are recorded accurately.

No PR merge, APK build publication, release, server configuration change or production device reset is authorized by this plan alone.


## 9. Current reliability work and acceptance matrix (2026-12-01)

This section supersedes earlier summary figures where they differ. The source of truth for the latest emulator evidence is GitHub Actions run [46598809765](https://github.com/burbilog/android-as-proxy-2/actions/runs/46598809765), on commit `33462683d1fa50809af787a5c7e396229d2c8a3c`. All six workflows associated with that commit completed successfully: Android build, A1 API 30/34 E2E, S1 doctor/integration and S2 integration/Debian 13 gates.

### 9.1 Latest confirmed CI evidence

The Android build [46598809761](https://github.com/burbilog/android-as-proxy-2/actions/runs/46598809761) successfully ran `:app:compileJschPatch`, `:app:patchedJschJar`, GitHub/F-Droid APK assembly and both unit-test variants.

The A1 E2E run [46598809765](https://github.com/burbilog/android-as-proxy-2/actions/runs/46598809765) passed on Android API 30 and API 34, including the real OpenSSH reverse-forward/SOCKS data path and R14 half-close in both directions. Target-side evidence was present for client-first and target-first.

| Measurement | API 30 | API 34 |
| --- | ---: | ---: |
| SIGKILL/replacement cycles | 25/25 | 25/25 |
| Recovery after each SIGKILL | 13 s | 13 s |
| Parent RSS, cycle 0 → cycle 25 (CSV VmRSS) | 113,364 → 117,224 KiB | 108,980 → 116,636 KiB |
| Parent RSS high-water (CSV VmRSS) | 119,036 KiB (+5,672 KiB) | 117,960 KiB (+8,980 KiB) |
| Parent RSS OLS slope, cycles 0–25 | +86.0 KiB/cycle | +80.5 KiB/cycle |
| Parent RSS slope, cycles 13–25 | +7.3 KiB/cycle | +48.8 KiB/cycle |
| Parent threads, baseline → high-water → end | 23 → 24 → 23 | 23 → 24 → 24 |
| Parent FDs, baseline → maximum | 56 → 56 | 79 → 79 |
| Child RSS, baseline → end / maximum | 112,356 → 112,516 / 112,940 KiB | 106,364 → 104,852 / 107,152 KiB |
| Child threads, baseline → end / maximum | 34 → 30 / 34 | 35 → 29 / 35 |
| Child FDs, baseline → maximum | 53 → 53 | 75 → 75 |

**Correction to earlier informal summaries:** the apparent +7 MiB RSS increase is not consistently associated with one Android API. In the original 3346268 run it was API 30 (+7.25 MiB high-water) while API 34 was +1.38 MiB; in the newer instrumented 25-cycle run below, API 34 reached +8.77 MiB high-water while API 30 reached +5.54 MiB. The platform attribution is therefore run-dependent and must not be treated as an API-specific defect.

The newer 25-cycle run also exposed a measurement-order problem. Its cycle-0 CSV baseline was sampled **before** the first `dumpsys meminfo` snapshot, while all later cycle samples were taken after it. The post-snapshot `/proc/status` and `smaps_rollup` values differed materially from that pre-snapshot baseline. It is not proven whether `dumpsys` itself, runtime memory bookkeeping, or elapsed warm-up caused the step. Consequently, the 25-cycle VmRSS slopes are diagnostic only and cannot establish a leak or plateau. The harness is being corrected so that the initial `dumpsys meminfo` runs before cycle 0, only non-intrusive `/proc/status` and `smaps_rollup` reads occur during the time series, and the final `dumpsys meminfo` runs after the last sample.

The per-cycle thread inventory identifies the main changes:
- The `AAP2-transport-` Linux thread name is the supervisor's per-attempt parent IPC HandlerThread (Linux comm truncates the longer name). Its TID changes on every replacement and the previous TID is absent at the next sample on both APIs. This thread is not accumulating.
- `Binder:<parent-pid>_<n>` / `binder:<parent-pid>_<n>` entries are Android Binder-pool threads. One additional Binder thread appeared and persisted on API 30; API 34 added one early and another around cycle 15. Binder-pool threads are process-level runtime workers, not per-generation AAP2 HandlerThreads. Their count must still be watched for a plateau over 100 cycles.
- `DefaultDispatch` is the truncated Kotlin coroutine dispatcher worker name. A worker appeared transiently and later exited on API 30; an existing worker exited early on API 34. These are pooled workers, not a monotonically accumulating per-generation thread.

The new thread inventory records every TID/name on every cycle. The 100-cycle run must confirm that Binder-pool growth and parent RSS both settle. Do not label the RSS behavior a confirmed leak or a pass until the corrected time series and memory breakdown are reviewed.

The 3346268 run recorded only per-cycle RSS/thread/FD counts and high-water summaries. Commit `de0e422` added per-cycle parent/child thread TID/name inventories and the RSS trend analyzer; commit `8e4b510` corrected memory-snapshot ordering so `dumpsys meminfo` is outside the per-cycle series. The 100-cycle run `46611339101` was started before that correction and is diagnostic evidence only for RSS plateau; a corrected 100-cycle run is required for acceptance.

Other confirmed results on both APIs:
- the original child retired during TCP blackhole in 45–46 seconds; SOCKS payload recovered 11–12 seconds after connectivity was restored;
- mixed traffic restored all 64 greeting and all 64 relay slots;
- signed in-place APK update preserved Keystore identity, pinned host key and live SOCKS;
- explicit Disconnect suppressed update auto-restart and explicit Connect resumed;
- Direct Boot used the existing Keystore identity before first unlock;
- server-side revoke terminated the Android reverse SOCKS listener;
- both real reverse-forward half-close directions passed with target-side verification.

The original 3346268 artifacts remain available:
- [Original API 30 metrics artifact](https://github.com/burbilog/android-as-proxy-2/actions/runs/46598809765/artifacts/15464245457)
- [Original API 34 metrics artifact](https://github.com/burbilog/android-as-proxy-2/actions/runs/46598809765/artifacts/15462664478)

The new per-cycle thread/memory inventory is from [A1 run 46609245583](https://github.com/burbilog/android-as-proxy-2/actions/runs/46609245583):
- [API 30 inventory artifact](https://github.com/burbilog/android-as-proxy-2/actions/runs/46609245583/artifacts/15467594521)
- [API 34 inventory artifact](https://github.com/burbilog/android-as-proxy-2/actions/runs/46609245583/artifacts/15469261145)

In the new run, `smaps_rollup` parent RSS changed by +964 KiB on API 30 and −612 KiB on API 34 between the two snapshots; `/proc/status` VmRSS changed by +704 KiB and −52 KiB respectively. These endpoint readings do not corroborate the much larger pre-snapshot CSV end values. This is why the corrected harness takes `dumpsys meminfo` before the baseline and after the final sample, not in the middle of the series.

### 9.1.1 Corrected 100-cycle follow-up — run #411

The corrected A1 run [46636211921](https://github.com/burbilog/android-as-proxy-2/actions/runs/46636211921), commit `865ba959a11044dea03294c2a3f0f679968da986`, completed successfully on Android API 30 and API 34. This run used the corrected observer ordering: `dumpsys meminfo` before the cycle-0 baseline and after the final cycle; only `/proc/<pid>/status` and `smaps_rollup` were sampled during the time series. The earlier run [46611339101](https://github.com/burbilog/android-as-proxy-2/actions/runs/46611339101) remains diagnostic only and is not used for this acceptance result.

| Measurement | API 30 | API 34 |
| --- | ---: | ---: |
| SIGKILL/replacement cycles | 100/100 | 100/100 |
| Recovery after each SIGKILL | 13 s | 14 s |
| Parent VmRSS, cycle 0 → 100 | 128,820 → 131,772 KiB | 115,364 → 117,852 KiB |
| Parent VmRSS high-water (per-cycle CSV) | 132,784 KiB | 120,024 KiB |
| Parent VmRSS OLS slope, cycles 0–100 | +26.5 KiB/cycle | +29.8 KiB/cycle |
| Parent VmRSS slope, cycles 51–100 | +12.8 KiB/cycle | +11.7 KiB/cycle |
| Parent RSS mean delta, windows 61–80 → 81–100 | +149 KiB | +220 KiB |
| Parent threads, baseline → end / maximum | 23 → 23 / 24 | 23 → 24 / 24 |
| Parent FDs, baseline → end / maximum | 56 → 56 / 56 | 78 → 78 / 78 |
| Child threads, baseline → end / maximum | 35 → 31 / 35 | 34 → 30 / 34 |
| Child FDs, baseline → end / maximum | 53 → 53 / 53 | 74 → 75 / 75 |

**RSS plateau gate: PASS on both APIs.** The explicit acceptance limits are a last-half parent VmRSS slope no greater than 16 KiB/cycle and a last-20-cycle mean no more than 512 KiB above the preceding 20-cycle mean. Both runs passed both limits. The full-run OLS slopes remain higher because the early warm-up portion is included; the last-half and fixed-window checks are the relevant plateau criteria.

**Parent thread identity findings:**
- The Linux comm name `AAP2-transport-` is the truncated `AAP2-transport-parent-ipc` HandlerThread created once per child attempt by `TransportProcessSupervisor`. Its TID changes on each cycle and is absent from the next cycle's inventory. The supervisor calls `callbackThread.quitSafely()` in the attempt's `finally` block. This thread is transient and is not accumulating.
- `DefaultDispatch` entries are Kotlin coroutine dispatcher workers. Their TIDs are retired and replaced over the run; the pool does not grow monotonically.
- Binder entries (`Binder:<pid>_<n>` / `binder:<pid>_<n>`) are Android Binder-pool workers. API 30 added one persistent Binder worker from cycle 2, while its total parent thread count returned to baseline by cycle 100 as dispatcher workers exited. API 34 added Binder workers at cycles 3 and 67; one earlier `DefaultDispatch` worker exited, leaving a net increase of one thread at cycle 100. This is consistent with bounded framework Binder-pool growth, not one leaked AAP2 callback thread per generation. The total count stayed within 23–24 on both APIs.
- Parent FD counts were constant throughout both runs. Child FD counts were constant on API 30 and increased by one on API 34, with no per-cycle accumulation.

**Residual memory observation — not a confirmed leak:** `smaps_rollup` parent PSS changed from 44,597 to 47,909 KiB on API 30 (+3,312 KiB), and from 43,047 to 49,513 KiB on API 34 (+6,466 KiB). On API 34, `Private_Clean` rose from 356 KiB at cycle 0 to about 6.8 MiB by cycle 25 and then stayed approximately flat; PSS fluctuated rather than increasing monotonically over cycles 50–100. The defined VmRSS plateau gate passes, but the precise mapping-level cause of the higher endpoint PSS is not established. Keep this measurement in the 24-hour soak rather than claiming that all memory-accounting deltas are explained.

Both APIs also passed the post-churn TCP blackhole recovery, restored all 64 SOCKS greeting/relay slots after mixed traffic, both real half-close directions, in-place update, explicit Disconnect/Connect behavior, pre-unlock Direct Boot/Keystore, and server revoke. The original child retired during blackhole in 46 seconds; after connectivity was restored, the new payload path recovered in about 12 seconds.

Per-API raw evidence:
- [API 30 metrics and thread/memory inventory](https://github.com/burbilog/android-as-proxy-2/actions/runs/46636211921/artifacts/15483923984)
- [API 34 metrics and thread/memory inventory](https://github.com/burbilog/android-as-proxy-2/actions/runs/46636211921/artifacts/15485122803)

### 9.2 Approved remaining work — execute in this order

| Step | Work | Status |
| --- | --- | --- |
| 0 | Record the actual 3346268 CI evidence and correct the RSS/API attribution in this plan | PASS — this update |
| 1 | Run 100 SIGKILL/replacement cycles on API 30 and API 34; retain per-cycle parent/child RSS, threads and FDs; identify parent thread IDs/names and whether transient threads exit; calculate RSS trend and plateau | PASS — corrected 100-cycle run #411 (46636211921); both APIs passed the plateau gate; residual PSS observations recorded below |
| 2a | Exercise Doze and App Standby using `dumpsys deviceidle force-idle` and `am set-inactive`; verify automatic recovery after leaving idle without user interaction | PASS — A1 run #424 (`46656380705`), API 30 and 34; both held deep IDLE + App Standby for 60 s and restored real SOCKS5 HTTP payload without UI/Connect in 0–1 s; same child PID |
| 2b | Exercise Wi-Fi/mobile transitions, airplane mode and network outages of 30 seconds, 5 minutes and 30 minutes; measure recovery time and resource return | PASS — full A1 run 46964351364 (`9e2262f`), both APIs; corrected retirement and resource gates passed |
| 2c | Exercise memory pressure with `am send-trim-memory` and a controlled LMK-like child death; verify supervisor recovery, bounded backoff and absence of a rapid restart loop | PASS — full A1 run 46964351364, both APIs; trim callbacks, stable child-only eviction, 5-second base retry and resource gates; not a real kernel LMK |
| 3 | Run a multi-hour unattended soak, targeting 24 hours, with scheduled blackhole, network changes, Doze and SIGKILL plus resource/time-series collection | PARTIAL — 20-minute smoke passed on API 30/34 in #445; three-hour and 24-hour runs NOT RUN |
| 4 | Physically validate Zebra TC21 / Android 11 and Seuic Cruise2 / Android 14, including real Doze, suspend/resume and OEM battery-optimization behavior | NOT RUN |
| 5 | Final reliability review and update of acceptance evidence; keep PR #60 Draft until all applicable gates pass | NOT RUN |

### 9.3 Test requirements and safety boundaries

**100-cycle process churn**
- Capture one row per generation, including baseline and every replacement, with parent/child PID, VmRSS, thread count and FD count.
- Capture parent and child thread IDs and `/proc/<pid>/task/<tid>/comm` names on every cycle. Record first/last-seen cycle so persistent and transient threads can be distinguished.
- Report end-of-run values separately from high-water values. A maximum of 24 threads alone does not prove that 24 remain alive.
- Run `dumpsys meminfo` once before the cycle-0 baseline and once after the final cycle only; it can change runtime memory accounting and must not be interleaved with the RSS time series. At cycles 0/25/50/75/100, capture `/proc/<pid>/status` and `smaps_rollup` only.
- Analyse RSS in fixed windows and by per-cycle slope. The acceptance question is whether growth settles into a plateau after warm-up, not merely whether the final value is below an arbitrary memory cap. The current explicit gate is a last-half parent VmRSS slope no greater than 16 KiB/cycle and a last-20-cycle mean no more than 512 KiB above the preceding 20-cycle mean. Preserve raw CSV, proc snapshots and thread inventories for review.
- Keep the existing thread/FD high-water tripwires; do not increase connection, thread or FD limits to make a test pass.

**Doze and App Standby**
- Enter idle with `dumpsys deviceidle force-idle`, apply App Standby with `am set-inactive <package> true`, and verify actual device-idle/app-standby state using structured `dumpsys` output.
- Leave idle using `dumpsys deviceidle unforce`; clear App Standby using `am set-inactive <package> false`. Always restore device state in a shell trap/finally path, including failed tests.
- Verify recovery of a real SOCKS CONNECT plus payload after the device is allowed to run again. A process or listening socket alone is not a pass.
- Do not claim uninterrupted SSH operation while Android has suspended CPU execution. The required behavior is automatic recovery after execution/network availability returns, without opening the UI or pressing Connect.

**Current Doze/App Standby test implementation**
- The disposable A1 emulator script keeps the a1_3b_packageReplaceNeverOverridesExplicitDisconnect instrumentation method blocked on its host-controlled release marker while the host drives Doze. The instrumentation runner must not exit first: run #416 showed that finishing instrumentation can terminate the target app process and foreground service before the host can test Doze.
- Once the test has explicitly reconnected and the host has verified a real SOCKS5 HTTP payload, the host captures fresh parent/child PIDs and establishes a new parent-PID baseline for this phase. This avoids reusing the pre-instrumentation churn PID.
- Before App Standby, the script runs `dumpsys battery unplug` and verifies that AC/USB/wireless power are all false. Android App Standby is paroled while the device is charging; A1 run #420 showed `mCharging=true` and `am get-inactive` returned `Idle=false` even though deep Doze had reached `IDLE`. The test now simulates unplugged power and restores the emulator's battery state with `dumpsys battery reset` in the normal restore path and EXIT cleanup. See [AOSP AppStandbyController](https://android.googlesource.com/platform/prebuilts/fullsdk/sources/android-31/+/refs/heads/main/com/android/server/usage/AppStandbyController.java).
- The test applies `am set-inactive --user 0 <package> true` and polls `am get-inactive --user 0 <package>` until it reports `Idle=true`; the state change is asynchronous in Android's App Standby controller. It verifies deep IDLE and App Standby, holds both for 60 seconds, and verifies they remain active.
- It then restores battery state, unforces device idle and clears App Standby. A real SOCKS CONNECT plus HTTP payload must succeed within 120 seconds. No Activity is launched and no Connect command is sent during recovery. Parent identity must remain unchanged; child PID is recorded before/after.
- The instrumentation-side release wait is 300 seconds and the host-side test timeout is 360 seconds. The shell EXIT trap restores battery, device-idle and App Standby state even on early failure.

**A1 run #420 — failed attempt and diagnosis**
- API 30 reached deep `IDLE`, but App Standby remained `Idle=false`. The captured `dumpsys deviceidle` state included `mCharging=true`; Android filters App Standby as active while charging. This was a test-environment setup error, not evidence of an AAP2 Doze recovery failure.
- API 34 passed both baseline and post-workload 64-slot capacity checks, but one first-wave synthetic echo operation (op 15) received `Connection reset by peer`; the seeded workload stopped with one failure. The run did not reach Doze. The failure was not reproduced in run #424 using the same seed. To preserve evidence if it recurs, the synthetic workload now records the client operation stage/error type and the target records accepted connections, clean EOFs and close stages. This remains a non-reproduced transient, not a confirmed production defect or a proven harness defect.

**A1 run #424 — Doze/App Standby acceptance**
- Both API 30 and API 34 completed the full A1 E2E job successfully: UI enrollment, update, explicit Disconnect/Connect, 25 child SIGKILL/replacement cycles, TCP blackhole recovery, mixed SOCKS workload, 64-slot capacity restoration, both R14 half-close directions, Doze/App Standby, cold-boot Direct Boot/Keystore, and server revoke.
- The mixed workload reported `failures=0` and `recovered_capacity=true` on both APIs. Both R14 directions were verified at the target, not merely at the client.
- Doze/App Standby passed on both APIs. The test held deep IDLE and `Idle=true` for 60 seconds, then restored real SOCKS5 HTTP payload without UI or Connect. Reported recovery was 0 seconds on API 30 and 1 second on API 34; the child PID was unchanged on both (API 30: 15632→15632; API 34: 15180→15180). `payload_during_idle=available` was an observation, not a required criterion.
- The original SSH child retired during TCP blackhole after 47 seconds on both APIs; after unblocking, payload recovered in 11 seconds on both.
- This PR run used 25 churn cycles, not 100. The separate corrected 100-cycle plateau acceptance remains run #411; these new 25-cycle RSS values are observations only and do not replace that gate.
- Raw artifacts: [API 30 resource metrics](https://github.com/burbilog/android-as-proxy-2/actions/runs/46656380705/artifacts/15493017453) · [API 34 resource metrics](https://github.com/burbilog/android-as-proxy-2/actions/runs/46656380705/artifacts/15493127618).

**A1 run #416 — 25-cycle resource evidence (not a 100-cycle plateau test)**
- API 30: parent RSS 129,236 → 130,156 KiB (high-water 131,980 KiB); parent threads 23 → 23 (max 24); parent FDs 56 → 56. Child threads 35 → 30 and FDs stayed at 53.
- API 34: parent RSS 115,696 → 117,492 KiB (high-water 118,368 KiB); parent threads 23 → 23 (max 24); parent FDs 78 → 78. Child threads 34 → 30 and FDs 74 → 75.
- All 25 child replacements recovered: 12–14 seconds on API 30 and 13–14 seconds on API 34. The blackholed original child retired after 46 seconds; payload recovered 12 seconds after unblocking on API 30 and 11 seconds on API 34.
- These 25-cycle RSS changes are observations only; they do not establish a leak or a plateau. The separate corrected 100-cycle acceptance remains the relevant plateau evidence. Raw evidence: [API 30 artifacts](https://github.com/burbilog/android-as-proxy-2/actions/runs/46647978071/artifacts/15489627701) · [API 34 artifacts](https://github.com/burbilog/android-as-proxy-2/actions/runs/46647978071/artifacts/15488863435).

**Network loss and transitions**
- Exercise available emulator Wi-Fi/mobile paths and airplane-mode transitions, while recording the actual active network/capabilities rather than assuming that a toggle changed the route.
- Exercise controlled complete loss of the SSH path for 30 seconds, 5 minutes and 30 minutes. Distinguish interface/network loss from a TCP blackhole; record which fault was injected.
- Measure time from restored connectivity to successful SOCKS CONNECT/payload. Capture child generations, retry/backoff events and parent/child resource counts. No overlapping children or resource growth is acceptable.
- If the emulator image cannot provide a genuine Wi-Fi/mobile handover, mark that subcase unsupported in emulator evidence; do not label a host-side firewall blackhole as a radio/network handover. Cover the genuine handover on physical devices.

**Network-transition run 46713333348 (commit `1ae6bcb3`)**
- API 30 did not reach the emulator: Gradle dependency resolution received HTTP 429 from Maven Central. This is an infrastructure/build failure, not a network recovery result.
- API 34 passed Wi-Fi → cellular → Wi-Fi, and the 30-second and 5-minute airplane-mode outages, with real SOCKS payload recovery and new attempts. The observed 180–181 second probe times are upper bounds at the first scheduled probe, not measured actual recovery latency; this run deliberately avoided active reverse-listener probes for the first 180 seconds.
- API 34 failed during the 30-minute outage because the instrumentation network monitor's own 45-minute timeout expired (`TimeoutCancellationException: 2700000 ms`), terminating the target process. The full outage/recovery gate is not established.
- The harness now budgets 70 minutes for the monitor, 75 minutes for the host instrumentation command and 100 minutes for the overall job. These are harness lifetimes only; the individual network recovery deadlines and retry/overlap checks are unchanged. A full rerun on both APIs is required.
- [CI run and logs](https://github.com/burbilog/android-as-proxy-2/actions/runs/46713333348).

**Network-transition run 46843223092 (commit `3042a7d`, 2026-12-02)**

All six workflows passed. Both A1 API 30/34 jobs completed the entire real OpenSSH/Android E2E suite, including Wi-Fi → cellular → Wi-Fi and all three airplane-mode outages. Both restored a real SOCKS HTTP payload after every network fault without UI interaction or a manual server restart.

| Measurement | API 30 | API 34 |
| --- | ---: | ---: |
| Child attempts during 30 s / 5 min / 30 min airplane outages | 2 / 5 / 17 | 2 / 5 / 17 |
| Maximum observed retry delay | 120 s | 120 s |
| Network monitor samples | 3,078 | 3,075 |
| First structured READY after Wi-Fi → cellular retirement | 64.2 s | 63.2 s |
| First structured READY after cellular → Wi-Fi network sample | 10.0 s | 11.0 s |
| First structured READY after 30 s / 5 min / 30 min outage network-restored sample | 17.0 / 11.0 / 11.0 s | 16.1 / 11.0 / 11.0 s |
| Parent network-phase RSS baseline → end (KiB) | 163,668 → 162,316 | 142,692 → 144,924 |
| Parent network-phase RSS high-water (KiB) | 186,012 | 148,368 |
| Parent network-phase threads baseline → end / max | 25 → 25 / 26 | 22 → 25 / 25 |
| Child network-phase threads baseline → end / max | 27 → 24 / 29 | 26 → 25 / 28 |

READY timings were derived from the first one-second structured monitor sample with the matching network handle, relative to the specified host snapshot. READY is not an end-to-end payload check. The first active payload probe was intentionally deferred by 180 seconds after each transition; all five recovery checks succeeded on the first scheduled probe (reported 180–181 s). Actual end-to-end recovery latency within this interval is not measured.

All 231 host-side network samples per API retained the same parent PID, no sampled overlapping child processes, and all successful recovery checkpoints reported 64 free SOCKS slots. The maximum one-second monitor sampling gap was about 1.01 s (API 30) / 1.03 s (API 34). Sampled process inventories are not proof that no shorter transient overlap ever occurred.

**Network-phase FD measurement defect:** all parent/child FD counts were zero in the host-side network JSONL despite live processes and sockets. The collector uses `ls /proc/<pid>/fd 2>/dev/null | wc -l` after adbd is unrooted; a failed directory listing can be converted into a false zero by the pipeline. The exact permission error was suppressed, so its cause is not independently proven by these artifacts. Do not use these FD values as resource-return evidence. Correct the collector to distinguish unavailable reads from valid counts and obtain valid per-process FD observations in a subsequent network/soak run; retain the functional PASS independently. The 25-cycle churn phase, which runs with different adb privileges, did record valid unchanged parent FDs (56 on API 30, 78 on API 34). It also passed both R14 half-close directions, all 64 greeting/relay slots after mixed traffic (zero failures), Direct Boot, update and revoke. Its RSS plateau was explicitly NOT_CHECKED; the separate corrected 100-cycle run remains the plateau evidence.

The observed network-phase RSS/thread series are not evidence of unbounded growth, but neither establish long-term resource plateau. The FD measurement and longer soak remain outstanding.

Raw artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/46843223092/artifacts/15589972684) · [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/46843223092/artifacts/15589553928).

**Regression discovered before network/memory validation (2026-12-02)**

A1 run [46875606885](https://github.com/burbilog/android-as-proxy-2/actions/runs/46875606885) on `adf92f8` failed on both APIs for different reasons. API 30 failed in Gradle dependency resolution before emulator boot (multiple existing Maven dependencies could not be resolved). API 34 passed 25 child replacements, blackhole recovery and all 64 slots after mixed traffic, but failed R14 client-first: expected 4096 response bytes, received only 2880 before EOF. Target logged successful request verification, response send and shutdown of its write direction. Target-first passed. The failing point predates the newly added network/FD/LMK phase; neither new gate ran. This is confirmed intermittent data truncation on the tested end-to-end path, not a proven JSch, SOCKS or emulator root cause. Existing passing R14 runs remain historical evidence, not a guarantee of correctness.

The next CI run increases R14 to 20 strict pairs with unique operation IDs, client failure stages and port/timestamp correlation. Host-side TCP sequence/FIN/RST traces and complete synthetic target/client events are retained as artifacts, including on failure. All cases must pass and each must have matching target verification; later successes never erase earlier failures. Host-side packet headers do not alone locate loss inside the emulator. Do not start soak or claim a release gate is green until this anomaly is investigated and FD/LMK validation actually runs. No production transport code changed in this diagnostic follow-up.

**A1 run 46938028338 (commit `7278b73`, 2026-12-02 UTC)**

Both emulator jobs completed the build, 25-cycle churn, blackhole, mixed workload, all 40 strict R14 connections (20 pairs per API), Doze, Wi-Fi/cellular handover, and all three airplane outages. Both reached the new trim/LMK phase. The previously observed intermittent half-close truncation did not recur in these 80 independent connections; the original failure is still unexplained. The TCP trace reported zero kernel capture drops on both APIs.

Raw network artifacts were downloaded and checked, including host-side process samples and the one-second structured monitor:

| Measurement | API 30 | API 34 |
| --- | ---: | ---: |
| Parent PID throughout network phase | 15654 | 15453 |
| Parent RSS base / maximum / last (KiB) | 150220 / 172872 / 152292 | 144348 / 149376 / 147216 |
| Parent threads base / maximum / last | 24 / 26 / 25 | 23 / 28 / 27 |
| Parent FDs base / maximum / last | 65 / 65 / 65 | 87 / 87 / 87 |
| Child threads base / maximum / last | 28 / 29 / 29 | 28 / 28 / 28 |
| Child FDs base / maximum / last | 53 / 53 / 53 | 74 / 75 / 75 |
| Parent trim callbacks before / after | 2 / 4 | 0 / 2 |
| Child PID before / after eviction | 22732 / 23943 | 22840 / 23918 |
| Parent process-attempt counter before / after | 44 / 45 | 45 / 46 |
| First new READY sample since pre-eviction sample | 17.032 s | 17.062 s |
| Retry delay observed during eviction | 5 s | 5 s |
| Free SOCKS slots in final monitor samples | 64 | 64 |

The corrected FD collector yielded positive counts; the observed high-water values meet the existing +8 threads/+24 FD tripwires. The final host resource samples were collected while the replacement was starting, not after the final 15-second stability check (which was skipped by the failed assertion). Parent trim callbacks increased by two on both APIs, last level 15 (RUNNING_CRITICAL); child callback delivery was not instrumented. The real SOCKS payload recovered on a different child PID before the LMK settle loop. The monitor then recorded READY with all slots free for about 18 seconds up to failure, without a further attempt. The final analyzer and Direct Boot/revoke steps did not run in this attempt.

**Confirmed harness defect:** the assertion required a different `TransportGeneration.id`, but this ID comes from a process-local AtomicLong, initialized again when a fresh child starts. Both old and replacement children reported 1. The parent-owned process-attempt counter advanced exactly once. The corrected assertion checks distinct PID, unchanged parent, one new attempt, fresh retirement timestamp, READY and full SOCKS capacity, rather than inequality of process-local IDs. The related network retirement wait now checks a fresh retirement timestamp and disappearance of the old PID instead of accepting an earlier STOP with the same local ID. Retrospective inspection of this run shows a fresh STOP timestamp and no child PID at each of the five network-retirement checkpoints on both APIs. A complete rerun must confirm the corrected gate.

Artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/46938028338/artifacts/15644097393) · [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/46938028338/artifacts/15642429668).

**A1 run #439 ([46964351364](https://github.com/burbilog/android-as-proxy-2/actions/runs/46964351364), commit `9e2262f`, 2026-12-02 UTC)**

All six PR workflows completed successfully. Both API 30/34 A1 jobs ran the full real OpenSSH E2E suite, including the corrected fresh-retirement and LMK-like process-replacement assertions, all network transitions, final resource analyzer, Direct Boot and revoke.

| Measurement | API 30 | API 34 |
| --- | ---: | ---: |
| Parent RSS baseline / end / maximum (KiB) | 157456 / 155092 / 178640 | 143924 / 146992 / 147228 |
| Parent threads baseline / end / maximum | 24 / 26 / 26 | 22 / 25 / 26 |
| Parent FDs baseline / end / maximum | 65 / 65 / 65 | 87 / 87 / 87 |
| Child RSS baseline / end / maximum (KiB) | 118872 / 118020 / 119812 | 107660 / 106328 / 107952 |
| Child threads baseline / end / maximum | 30 / 31 / 31 | 30 / 31 / 31 |
| Child FDs baseline / end / maximum | 53 / 53 / 53 | 74 / 75 / 75 |
| Parent trim callback count | 2 → 4 | 0 → 2 |
| LMK-like old → new child PID | 22903 → 24120 | 22827 → 24010 |
| LMK-like payload recovery | 12 s | 11 s |
| Network monitor samples | 3112 | 3117 |

Both APIs passed the +8 thread / +24 FD high-water gates, the exactly-one new attempt and fresh retirement checks, the final 15-second stability check, 64 free SOCKS slots and the 5-second base retry check. All three airplane outages produced 2 / 5 / 17 attempts respectively, with a maximum retry delay of 120 seconds. All network payload probes passed after the intentionally passive 180-second observation window (180–181 seconds is an upper bound, not exact recovery latency). Trim requests and child-only SIGKILL are distinct fault injections; actual kernel LMK and child trim callback delivery are not demonstrated. The residual parent thread increase is a soak observation to follow, not a proven leak.

Strict R14 passed all 20 pairs per API again: 80 independently verified connections in this run, 160 across the two consecutive expanded R14 runs. The original 2880/4096-byte failure remains unexplained. Do not claim that it is fixed or that an emulator artifact has been established. Keep strict R14 checks and failure evidence in further diagnostic soak work; any recurrence must fail the test and be investigated before release acceptance.

This run used 25 churn cycles; the 100-cycle plateau gate is still the separate run #411. No physical acceptance is claimed.

Artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/46964351364/artifacts/15658197759) · [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/46964351364/artifacts/15657963529).

**Memory pressure and child death**

Implementation follow-up (2026-12-02, CI pending):
- Correct the shared FD sampler: a failed directory listing, empty listing or zero count is an error, not a valid measurement. During the network phase use root adbd only on the previously verified disposable debuggable emulator; switch before instrumentation starts and restore non-root adb before the Direct Boot test. Do not change application permissions or SELinux.
- Reject a failed live-child resource read unless a fresh PID observation confirms that the child has disappeared or been replaced. Apply the existing churn high-water tripwires (+8 threads, +24 FDs) to network/pressure samples, without introducing a short-run RSS acceptance threshold.
- Inject `RUNNING_LOW` and `RUNNING_CRITICAL` trim requests for both processes; log acceptance/refusal and record test-only parent callback count/last level in the structured monitor. A shell request is not proof of callback delivery or actual low memory.
- Separately SIGKILL only the verified current disposable transport child after READY. Require unchanged parent PID, no sampled overlap, new child PID and parent-owned attempt (local generation ID may repeat), real HTTP payload within 120 seconds, all 64 free SOCKS slots, exactly one new attempt, a stable replacement and observed base 5-second retry. This is LMK-like eviction, not a real kernel LMK event.
- The full A1 run #439 validated these changes and closed the previously invalid network-phase FD measurements; see the results above.
- Send trim-memory levels supported by the Android API and record the callback/trim response where observable.
- Separately kill only the exact disposable `:transport` child in the emulator to model process eviction. Label this as LMK-like fault injection, not a genuine kernel LMK event.
- Verify the parent survives, observes Binder death, respects its retry/backoff policy, starts no overlapping generation and restores real SOCKS payload.
- During a prolonged network failure, verify child retries are not a tight loop and that restart frequency is bounded by the parent-owned policy.

**Soak**

Run #441 ([47050382743](https://github.com/burbilog/android-as-proxy-2/actions/runs/47050382743), commit `31ecf0f`): API 30 crashed during the Compose enrollment test in SlotTable disposal (ArrayIndexOutOfBoundsException), before soak. Root cause unconfirmed. API 34 completed all four scheduled faults and 20 minutes of soak, with every R14 batch passing, but failed the child thread high-water assertion (31 baseline, 113 max, 108 final). Raw [API 34 artifact](https://github.com/burbilog/android-as-proxy-2/actions/runs/47050382743/artifacts/15697018981) shows repeated reductions from 106–113 to 27–29 on unchanged child PIDs, with 64 free slots and normally one SSH thread. The SOCKS ThreadPoolExecutor has 128 bounded core workers with 60-second idle timeout. The observed bursts are consistent with cached workers, not evidence of persistent accumulation. The initial soak assertion incorrectly mixed active/idle samples. Follow-up captures Linux comm inventories immediately after each R14 batch and after a 75-second quiet period, requires zero numeric SOCKS workers, no tracked SOCKS tasks/forwarded sockets, all 64 slots and unchanged child PID. The existing +8 thread tripwire applies to settled child and all parent samples; +24 FD tripwire applies throughout. No application limits changed. A full rerun on both APIs is required. The original R14 truncation remains unexplained.

Run #442 ([47067340799](https://github.com/burbilog/android-as-proxy-2/actions/runs/47067340799), commit `985ef7e`): API 30 completed the entire suite, 1303 seconds of soak and 320 strict R14 connections. Parent RSS/threads/FD baseline/end/max: (150452,25,65)/(150724,26,65)/(153068,26,65). Child threads peaked at 112 but all eight post-R14 idle inventories had zero numeric SOCKS workers (total threads 23,23,24,24,23,23,23,23); FD remained 53. Compose crash did not recur. API 34 completed baseline E2E, soak SIGKILL and blackhole, and 120 strict R14 connections. The three Linux inventories showed 86/84/84 numeric SOCKS workers immediately after R14 and zero after 75 seconds on unchanged child PIDs. This confirms pool expiry, not persistent accumulation, in these observed batches. API 34 exited 61 seconds after entering its second forced Doze phase, with no specific assertion logged. Its final 70 one-second structured samples remained READY, 64 free slots, attempt counter 47 and unchanged Wi-Fi handle, no SOCKS tasks or forwarded sockets. This does not prove idle remained forced or prove end-to-end payload during that interval. Exact failure cause is unresolved; the likely failing assertion checked idle/App Standby after the 60-second hold. Follow-up matches the original successful Doze setup order, records deep idle, App Standby and battery power every five seconds, captures full state on failure before cleanup, and verifies restoration before the real payload gate. It does not re-force idle mid-hold or weaken the gate. Artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/47067340799/artifacts/15707635588) and [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/47067340799/artifacts/15706245530).

Run #443 ([47085888435](https://github.com/burbilog/android-as-proxy-2/actions/runs/47085888435), commit `4b67628`): API 30 passed the complete suite for the second consecutive run, 1300 seconds of soak and 320 strict R14 connections. The repeated Doze held deep IDLE and App Standby at every recorded five-second checkpoint with external power false, and returned to ACTIVE/Idle=false before payload success. Parent RSS/threads/FD baseline/end/max: (158020,25,65)/(158080,25,65)/(160520,26,65); child settled counts 23,23,24,24,23,23,23,23, FD 53 throughout. API 34 passed all nine process-boundary instrumentation tests but failed the subsequent shell check for TEST_ATTACH_BIND_MS in the finite logcat buffer. The other measurements were present. No soak or repeated Doze ran on this API. The test writes the marker on its successful path, so the absent line is missing evidence, not proof of a transport failure; logcat eviction is plausible but unproven. Follow-up replaces the log-text gate with fresh structured JSON written by the two measuring instrumentation methods and read immediately after each successful invocation. The existing lifecycle assertions remain, child PSS must be positive, and both JSON files are retained as artifacts. Logcat remains supplemental. API 34 smoke acceptance remains open.

Run #444 ([47100858726](https://github.com/burbilog/android-as-proxy-2/actions/runs/47100858726), commit `3b97ac3`): API 30 passed the entire suite for the third consecutive run (1303 s soak, 320 strict R14 connections, all four faults, settled child threads 23–25 and FD 53). Both APIs successfully exported the new process-boundary JSON; API 34 measured 306 ms Binder attach, 37285 KiB child PSS, parent/child importance 125 and 307 ms blocked-worker stop-to-death. API 34 passed normal A1 network/LMK checks, soak SIGKILL and blackhole, and the first three soak R14 batches with all workers expiring. On entry to the second forced Doze, App Standby changed from Idle=true to Idle=false within 67 ms; deep IDLE and all four external power flags remained unchanged. The failure artifact confirms mForceIdle=true, mState=IDLE, mCharging=false and standby bucket 10 (ACTIVE). The measured 60-second hold had not started. The specific cause of the standby promotion is not established. The fixture now allows five seconds for initial battery/Doze setup, then requires five seconds of observed stable combined state within a bounded 30-second setup period. Reapplying set-inactive is allowed and recorded only during setup. The subsequent 60-second hold remains strict, with no reapplication or retries; any loss fails and retains state, including the appstandby dump. This is a test setup change, not a transport change or proof of a fix. API 34 smoke remains open. Artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/47100858726/artifacts/15726765938), [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/47100858726/artifacts/15721703185).

Run #445 ([47222140374](https://github.com/burbilog/android-as-proxy-2/actions/runs/47222140374), commit `d05acc0`): both API 30 and API 34 passed the complete A1 suite and the configured 1200-second soak. This is the first complete smoke PASS on both APIs after correcting the instrumentation metric source and App Standby setup. Both held deep IDLE + App Standby (`Idle=true`) for the full 60-second measured interval with all external power flags false, then restored to ACTIVE/`Idle=false`. Both passed 25 child SIGKILL/replacement cycles, TCP blackhole recovery (11 s), Wi-Fi/cellular handover, 30 s / 5 min / 30 min airplane outages, Direct Boot Keystore access, update, revoke, and all four scheduled soak faults. Each API passed 320 strict R14 half-close connections (20 client-first + 20 target-first per batch across eight batches), with matching target verification. After every batch, the same child PID remained and all numeric SOCKS worker threads expired after 75 seconds; settled child thread counts were 23–24 (API 30) and 22–23 (API 34), with zero numeric SOCKS workers, zero SOCKS tasks/forwarded sockets and all 64 slots free. Active-burst thread maxima were 112 / 111 and are not treated as leaks. Parent/child FD baseline/end/max: API 30 parent 65/65/65, child 53/53/53; API 34 parent 87/87/87, child 75/74/75. Parent RSS/threads/FD baseline/end/max: API 30 (161956,27,65)/(162544,27,65)/(163528,28,65); API 34 (147352,25,87)/(146004,25,87)/(149464,25,87). Child RSS/threads/FD baseline/end/max: API 30 (124012,32,53)/(125700,23,53)/(132100,112,53); API 34 (106272,31,75)/(107132,23,74)/(112344,111,75). RSS remains observational, not a hard memory budget. Structured process-boundary measurements also passed: Binder attach 1 ms / 86 ms; child PSS 19811 / 37555 KiB; blocked-worker stop-to-death 304 / 312 ms (API 30 / API 34). This closes the 20-minute emulator smoke gate, not the multi-hour/24-hour or physical-device gates. The intermittent earlier 2880/4096-byte R14 truncation remains unexplained; #445 did not reproduce it. Artifacts: [API 30](https://github.com/burbilog/android-as-proxy-2/actions/runs/47222140374/artifacts/15788549396) · [API 34](https://github.com/burbilog/android-as-proxy-2/actions/runs/47222140374/artifacts/15789520542).

The A1 harness now has a 20-minute smoke PASS on both emulator APIs. The same runner supports the optional three-hour CI dispatch, but the 24-hour run is intentionally restricted to the explicitly marked local Incus container. The Incus host/guest lifecycle exports source SHA, toolchain manifest, structured network/resource history, thread inventories, R14 traces, process-boundary JSON and emulator/test logs. The local Incus path must first pass a 20-minute smoke on each API; only then run three-hour and 24-hour tests.

- Use a deterministic, documented fault schedule and monotonic timestamps. Include blackhole, network transitions/loss, Doze/standby and child death at spaced intervals.
- Retain periodic parent/child RSS, thread, FD, process-generation and retry/backoff snapshots, plus end-to-end SOCKS checks.
- Report the tested duration and any gaps honestly. A multi-hour run is useful interim evidence; the 24-hour target remains open until actually completed.
- Do not clear/re-enroll, revoke or otherwise destroy a test state merely to make the soak continue. Preserve diagnostics first.

**Physical acceptance**
- Use disposable enrollment and controlled server/targets; do not disturb an enrolled production phone.
- Record OEM, Android build, battery-optimization state, app standby bucket, Doze state, network type, screen/power state, recovery latency and process/resource metrics.
- Test both stock Android Doze and the vendor's own background/battery restrictions. ADB-forced emulator results do not substitute for this gate.

### 9.4 JSch patch isolation

Keep the workaround limited to the replacement `ChannelForwardedTCPIP` class. Continue compiling it separately against the pinned mwiede/JSch 2.28.8 artifact and packaging it with the remaining untouched upstream classes. Do not turn this into a general JSch fork, modify unrelated upstream classes, or expand the patch to solve unrelated defects.

The patch must remain removable as one isolated unit: when an upstream mwiede/jsch release fixes the same half-close behavior and passes the real R14 regression, remove the replacement source and packaging override and return to the upstream dependency. Do not remove the patch based only on an issue being filed or a fix being merged; require a released upstream artifact and passing AAP2 regression tests. The separate upstream issue is being prepared outside this implementation task and is not assumed to exist or be accepted yet.

No functionality expansion, release, PR merge, production device mutation or server configuration change is authorized by these reliability tests.
