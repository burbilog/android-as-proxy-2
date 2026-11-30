# AAP2 — Process-Isolated Transport Supervisor and Remote Reset Plan

**Status:** Proposed implementation plan for maintainer review. This document is a design/implementation plan, not evidence of implementation, test completion, or release readiness.  
**Date:** 2026-11-30  
**Baseline branch:** \`master\`  
**Baseline commit:** \`8526e7afb2db74dcf97315aebde2183fccecf4ec\`  
**Scope:** Android transport process isolation, autonomous recovery, and targeted server-side reset.

## 1. Purpose

AAP2 must recover from a transport that is dead, blackholed, or internally stuck without requiring physical access to the Android device. An administrator must also be able to force a reconnect of one enrolled device from the server.

The preferred recovery model is deliberately simple:

1. A long-lived Android parent service owns the desired-running state and retry policy.
2. A disposable child process owns one complete SSH/SOCKS transport generation.
3. If the child crashes, stops reporting health, or loses confirmed SSH liveness, the parent retires it and starts a clean child.
4. The server administrator can independently terminate the exact SSH session(s) belonging to one device using \`aap2ctl reset ID --confirm\`.
5. The Android parent detects that SSH termination and creates a new transport generation.

The Android recovery path must not depend on the server being reachable. The server reset path must not depend on SOCKS5 or on a command being delivered through the broken SSH tunnel.

## 2. Existing baseline and constraints

At the baseline commit:

- \`SocksForegroundService\` is the Android foreground service and owns \`KeystoreSshTunnelManager\` in the main app process.
- \`KeystoreSshTunnelManager\` owns retry/backoff, network callbacks, SSH connection attempts and transport generations.
- \`TransportGeneration\` owns generation-local SSH threads, sockets, reverse forwarding and the SOCKS server. Its retirement deliberately waits for real resource termination and can remain stuck rather than starting an overlapping generation.
- The current SSH implementation is JSch-based. SSHJ is being evaluated separately. This plan must not decide the SSH-library migration or introduce parallel production transports.
- The Android profile and Keystore identity are designed for Direct Boot. The profile is in device-protected storage; the private key remains in Android Keystore.
- The current server CLI already has \`aap2ctl restart ID\` (inspection only) and \`aap2ctl restart ID --confirm\` (targeted SIGTERM through a validated pidfd). It currently requires the allocated reverse-listener socket to identify the OpenSSH session. It refuses when that listener is absent.
- The permanent OpenSSH account is restricted to public-key authentication and remote forwarding to one device-specific loopback port. Shell, exec, SFTP, local forwarding and session channels are not available to the permanent device account.

Relevant existing documents:

- [RC3 transport reliability plan](RC3_TRANSPORT_RELIABILITY_PLAN.md)
- [AAP2 access model](ACCESS_MODEL.md)
- [November 2026 code-review decisions](CODE_REVIEW_DECISIONS_2026-11.md)
- [Server installation and recovery instructions](../server/INSTALL.md)
- [OpenSSH Match template](../server/sshd-aap2-match.conf)

This proposal extends the current recovery design. It does not silently amend the accepted RC3 scope or claim that the process split is already validated.

## 3. Goals and non-goals

### Goals

- Bound SSH, reverse-forward, SOCKS, worker-thread and socket lifetime to one disposable OS process.
- Keep user intent, retry/backoff policy, notification and durable connection state outside that process.
- Recover from child crash, child hang, SSH blackhole and targeted server-side disconnect.
- Never start a replacement child while the previous child may still own live transport resources.
- Preserve Direct Boot, enrollment, Android Keystore identity, pinned SSH host key, desired-running state and in-place APK updates.
- Provide a server-side reset for exactly one enrolled device, with fail-closed process identification.
- Keep recovery independent of the SOCKS data plane.

### Explicit non-goals

- No new server daemon, inbound port, database, cloud service or external telemetry.
- No command polling through SFTP, shell, SSH exec, reverse forwarding or SOCKS5.
- No command files, custom management protocol or additional SSH channel.
- No global sshd restart, account revocation, key rotation, enrollment reset, app-data clearing or phone reboot.
- No automatic retry of a rejected host key and no relaxation of host-key pinning.
- No blanket kill by username prefix, process title or numeric PID.
- No attempt to make a healthy-looking SSH TCP socket alone prove SOCKS payload availability.

## 4. Proposed Android architecture

### 4.1. Main process: Parent Supervisor

Keep the existing \`SocksForegroundService\` in the default application process. It remains the only foreground service and continues to own the persistent notification.

The parent owns:

- persisted desired-running state and the Direct Boot profile;
- Connect/Disconnect/boot/update intent;
- retry sequence and backoff, including the existing security-failure throttling policy;
- Android default-network observation;
- connection state shown to the UI and durable issue reporting;
- child-process creation, health deadlines, termination and replacement;
- aggregation of structured diagnostics and traffic counters.

The parent must remain responsive if any SSH or SOCKS operation blocks. No blocking SSH, socket, DNS or transport teardown call may execute on the parent main thread.

The existing \`START_STICKY\` behavior remains on the parent service. On process recreation, the parent reads the persisted profile and reconnects only when desired-running is still true. An explicit user Disconnect must remain off across process death and APK replacement.

### 4.2. Separate process: Transport Child

Introduce a non-exported, Direct-Boot-aware bound service in a dedicated app process, for example \`:transport\`.

The parent binds to this service explicitly. The child is not an independent foreground service and must not run a retry loop of its own. It is bound-only / non-sticky: the parent is its lifecycle owner.

One child process represents one transport generation and owns:

- one SSH client/session and its transport socket;
- the reverse-forward registration;
- one SOCKS5 listener and all accepted SOCKS connections;
- all SSH-library threads, SOCKS workers, DNS work and generation-local resources;
- transport-level keepalive and the corresponding acknowledgement timestamps.

A failed connection attempt reports a structured result and exits. A live child stays alive for the lifetime of that SSH/SOCKS generation. The parent applies backoff and creates a new child for the next attempt.

This boundary is intentional: a process exit lets Android/Linux reclaim the old process's sockets, file descriptors, threads and native/library state even when an in-process teardown path is stuck. It is not a substitute for correct ownership and cleanup inside the child; it is the final containment boundary.

### 4.3. IPC contract

Use only local Binder IPC between the two app processes. The service must be non-exported and started/bound explicitly by the parent.

Keep the interface small and typed. Required operations/events:

- Parent to child: start with immutable connection configuration; request graceful stop.
- Child to parent: process/generation identity, phase transitions, structured failure category, transport-ready notification, health snapshot and traffic/resource counters.
- Parent to child: optional network-change notification if the child needs it; otherwise parent retires and replaces the child.

The child obtains the private key directly from Android Keystore using the existing alias. Never serialize or send private key material over IPC. The parent passes only the non-secret profile fields already stored for Direct Boot, including the pinned host key and allocated remote port.

Do not use shared mutable SharedPreferences as an inter-process coordination mechanism. The parent remains the sole writer/owner of desired-running state and durable connection issues. The child receives a validated immutable configuration snapshot.

The child must detect parent death (for example, through a parent-owned Binder death token) and stop itself. The parent must detect child Binder death and treat it as a transport-generation termination. Late callbacks from an old child must be fenced by a monotonically increasing generation ID and ignored.

Avoid synchronous Binder calls on the parent main thread. A blocked or unresponsive child must not block Connect, Disconnect, notification updates or UI state publication.

### 4.4. Child termination and PID safety

The parent needs two distinct recovery paths:

1. **Cooperative stop:** send a stop request, wait a bounded interval for the child to close its SSH session, reverse forward and SOCKS resources, then observe process/Binder termination.
2. **Hard stop:** if the child is unresponsive or cleanup exceeds its deadline, terminate only the verified \`:transport\` process.

Do not implement hard stop as an unchecked PID kill. Before signalling, verify the child is still the same live process: expected application UID, exact dedicated process name, recorded process-start identity where available, and the same child generation/Binder connection. Do not start a replacement until death of the old child is confirmed.

Android does not expose Linux pidfd as a general public application API. The implementation must therefore prove that the available Android process-identity checks and \`Process.killProcess\` semantics are sufficient on the supported devices. If a race could signal a different process, fail closed and revisit the boundary rather than silently weakening the check. Do not use force-stop of the whole package.

A bound-only, non-sticky child and serialized parent ownership are important to this proof: the child must not autonomously restart, and the parent must never intentionally create a second child while the old one is unconfirmed.

### 4.5. Direct Boot and identity continuity

The child service must be declared Direct-Boot-aware and must work before the first unlock after reboot, to the same extent as the current service.

Required invariants:

- Use the existing device-protected profile; do not copy it to credential-protected storage.
- Access the existing Android Keystore alias from the child process; never generate a replacement identity when the alias is missing.
- Keep the pinned host key and algorithm checks unchanged.
- Do not add user-authentication requirements to the Keystore key.
- Preserve the existing desired-running semantics and boot/update restore rules.
- Do not change applicationId, signing identity, enrollment format, server account or reverse port.
- Do not require a new permission, Google account, user interaction or battery-exemption prompt.

Keystore access from a secondary process and before unlock is a feasibility gate, not an assumption. Verify it on Android 11 and Android 14 physical devices.

### 4.6. State and diagnostics ownership

The parent owns user-visible state. The child reports structured events and snapshots; it does not write competing durable connection state.

At minimum, health snapshots should distinguish:

- child process alive / heartbeat age;
- SSH phase and generation age;
- last confirmed SSH keepalive reply (monotonic time);
- reverse-forward registration state;
- SOCKS listener state;
- active SOCKS connections and available slots;
- worker/thread and socket counts where safely observable;
- last structured failure category.

An IPC heartbeat proves only that the child watchdog can run. It does not prove SSH reachability. A TCP socket or \`Session.isConnected\` flag does not prove a keepalive reply. A keepalive reply proves SSH peer responsiveness, not that a new SOCKS CONNECT and payload transfer work.

The SSH-library adapter must expose, or make it possible to derive, the time of a **confirmed reply** to an SSH-level keepalive request. Verify the exact semantics in the selected library's source and tests. Do not treat “keepalive sent” as “keepalive acknowledged”. Keep the existing bounded keepalive policy as a starting point, then choose timeout values from blackhole and latency tests rather than guessing.

Do not parse log text for state decisions. Failure categories and lifecycle transitions must be typed values. Preserve enough local diagnostics to investigate a failed recovery without requiring the SOCKS tunnel to be available.

## 5. Server-side targeted reset

### 5.1. CLI behavior

Add \`aap2ctl reset ID\` as the canonical operator-facing command.

- Default invocation is inspection only and sends no signal.
- \`aap2ctl reset ID --confirm\` explicitly terminates the validated SSH session(s) for that one approved device.
- Keep \`aap2ctl restart\` as a compatibility alias to the same implementation unless repository review establishes that removing it is safe.
- JSON output must distinguish inspection, signal delivery, old-process exit and recovery verification. Signal delivery is not recovery verification.

The command must not change enrollment metadata, authorized_keys, UNIX accounts, UID/GID, allocated ports, sshd configuration, firewall, systemd units or any other device.

### 5.2. Identify sessions even when the reverse listener is absent

The current implementation identifies the OpenSSH session by the inode of the device's allocated loopback reverse listener. That remains the preferred, strongest path when the listener exists.

The missing-listener case needs a separate source-backed investigation. On disposable Debian 13 and Debian 12 OpenSSH installations, determine whether the post-auth OpenSSH process for the dedicated AAP2 proxy UID can be identified unambiguously from:

- the exact root-owned enrollment record and its approved proxy account;
- unique UID ownership (no other managed account or NSS name sharing that UID);
- trusted OpenSSH executable inode(s), not process titles or argv;
- live kernel socket ownership / process file descriptors;
- process start identity and a pidfd opened for that exact process.

Because each permanent proxy UID is dedicated to one enrolled device and cannot obtain shell/exec/session access, a reset may be able to terminate all fully validated OpenSSH transport processes for that exact UID, including stale duplicate sessions. This is acceptable only if tests prove that every candidate is an AAP2 OpenSSH transport for that account and that no unrelated process can be selected. If any candidate is unknown, ownership is ambiguous, or the process layout cannot be proven, refuse the reset.

Do not replace the current listener-inode check with a broad UID-only kill. Do not fall back to \`pkill\`, \`killall\`, process-title matching or a numeric PID signal. Continue to use pidfd and revalidate process identity immediately before signalling. If pidfd support or required procfs information is unavailable, fail closed.

If no active SSH session exists, return a clear \`not_connected\` result. Do not create a queued command or leave a command file for later delivery: the Android parent already owns autonomous retry and will reconnect when its network returns.

### 5.3. Recovery semantics

A successful server reset intentionally interrupts active SOCKS connections for that device. The server sends one targeted SIGTERM to each fully validated session selected by the reset operation. It does not start a new SSH connection.

The Android child observes the SSH disconnect or keepalive deadline, exits, and the parent creates a new child generation if desired-running remains true. A successful reset command must not be described as successful recovery until a new reverse listener and the required SOCKS greeting / controlled payload checks have succeeded.

No server-to-phone command channel is added. In particular, do not add file polling, forced SFTP commands, shell commands, SSH exec, a new server daemon or a second management protocol.

## 6. Recovery state machine

The parent should implement a small explicit lifecycle, not a general-purpose workflow engine:

1. **STOPPED** — desired-running is false; no child exists.
2. **STARTING_CHILD** — parent binds/starts one child with a new generation ID.
3. **CONNECTING** — child is authenticating / establishing SSH.
4. **FORWARDING** — SSH is connected; reverse forward and SOCKS startup are in progress.
5. **READY** — reverse forward is registered and the child reports its SOCKS listener ready.
6. **RETIRING** — parent has requested stop or detected network/health failure; no new child may start.
7. **CHILD_DEAD** — Binder/process death is confirmed; parent may apply retry policy.
8. **BACKOFF** — parent waits according to the existing failure policy before creating the next child.

Rules:

- A generation ID fences every IPC event and UI update.
- Only the parent may transition to a new child generation.
- The parent never equates child process liveness with transport readiness.
- Network changes retire the current child; they do not mutate its generation in place.
- A healthy keepalive acknowledgement resets ordinary network retry backoff as currently intended.
- Host-key rejection, authentication rejection and local Keystore failures retain the existing security throttling behavior. A process restart must not reset the retry sequence.
- Explicit Disconnect persists desired-running=false before requesting child termination and must never be undone by child death or a late callback.
- If child death cannot be confirmed, do not launch an overlapping child. Publish a structured recovery-stuck state and retain diagnostics.

## 7. Implementation phases

### Phase 0 — Feasibility spikes (no production architecture change)

Prove the two hard assumptions before moving the transport:

**Android**
- Start and bind a non-exported Direct-Boot-aware service in \`:transport\`.
- Read the existing Direct Boot profile and use the existing Keystore key from that process, including before first unlock.
- Demonstrate parent death detection, child Binder death detection, child process identity validation and targeted child termination.
- Demonstrate that a blocked SSH/SOCKS worker cannot block the parent.
- Verify that Android does not independently restart the bound-only child.
- Verify behavior after parent process death, child process death, child hang and rapid Connect/Disconnect.
- Confirm that the parent FGS remains the sole foreground service and the child does not create a second notification.

**Server**
- On disposable Debian 13, then separately Debian 12, inspect actual OpenSSH process and socket ownership for: normal reverse listener, missing reverse listener with live SSH transport, multiple simultaneous sessions for one device, two AAP2 devices, and an ordinary admin SSH login.
- Prove the proposed no-listener candidate-selection rule before implementing it.

If either side cannot identify and terminate only the intended process safely, stop and revise the design. Do not paper over a failed proof with a broader kill.

### Phase 1 — Android process boundary

- Add the child bound service and minimal typed IPC.
- Move one complete transport generation into the child.
- Keep parent-owned retry/backoff and desired-running state.
- Keep the current SSH library while the SSHJ evaluation continues; isolate library-specific behavior behind the existing transport boundary rather than adding two production clients.
- Preserve all existing host-key, enrollment and SOCKS access invariants.

### Phase 2 — Parent watchdog and health contract

- Add child heartbeat, process identity and structured health snapshots.
- Add independent deadlines for IPC heartbeat and confirmed SSH keepalive replies.
- Add cooperative stop followed by verified hard child termination.
- Ensure no replacement starts before the old child is confirmed dead.
- Preserve structured diagnostics and expose child/SSH uptime and resource counters through the existing Details/report UI where useful.

### Phase 3 — Server reset command

- Refactor the current targeted \`restart\` implementation into one shared reset operation.
- Add \`aap2ctl reset\` and retain \`restart\` as an alias.
- Add the validated missing-listener identification path only if Phase 0 proves it.
- Keep the dry-run default and explicit \`--confirm\`.
- Update server documentation with exact limits, JSON statuses and Debian compatibility.

### Phase 4 — Failure and soak testing

- Run repeated child start/stop/crash/hard-kill cycles and verify no overlapping generations.
- Exercise SSH connect/authentication, reverse-forward registration, active SOCKS traffic, network loss, blackhole, SSH keepalive timeout and server-side reset.
- Verify that all child-owned sockets, FDs, threads, SSH channels and SOCKS slots return to baseline after child death.
- Test late Binder callbacks, stale generation IDs, duplicate network events, rapid Disconnect/Connect and parent process recreation.
- Verify security backoff survives child restarts.
- Test in-place APK update and reboot with desired-running both true and false.

## 8. Required regression tests and acceptance criteria

### Android JVM / instrumentation

- Parent state-machine tests for every transition, including STOP during child startup and reset during retirement.
- Stale child callbacks cannot publish READY, clear a newer issue or change a newer generation's traffic counters.
- Child crash during SSH authentication, reverse-forward registration and active SOCKS traffic causes parent recovery.
- Child that stops sending IPC heartbeat is terminated without blocking the parent main thread.
- Child that sends IPC heartbeat but receives no SSH keepalive replies is retired after the absolute configured deadline.
- “Keepalive sent” without a reply does not count as healthy.
- A dead child is not restarted by Android independently of the parent.
- Parent death causes the bound child to stop; parent recreation reconnects only if desired-running is true.
- Hard termination never targets the main app process or another package process.
- Android Keystore identity is reused, never regenerated, from the child process and before first unlock.
- Explicit Disconnect remains off through process death, reboot and APK update.
- Existing host-key mismatch and authentication retry policies remain unchanged.

### Server Python / disposable OpenSSH tests

- \`reset ID\` is inspection-only; \`reset ID --confirm\` affects only the selected device.
- Listener-present behavior preserves the current pidfd safety checks.
- Listener-absent behavior selects only proven OpenSSH transport process(es) for the exact dedicated UID.
- No session returns \`not_connected\`; ambiguous or unsupported process layouts fail closed.
- Two AAP2 devices and an ordinary SSH user remain unaffected.
- Multiple sessions for one device are handled according to the validated dedicated-UID rule.
- PID exit/reuse races cannot retarget a signal.
- Debian 13 and Debian 12 results are reported separately; do not claim Debian 12 support without an actual run.

### Physical and end-to-end acceptance

Use the available physical devices:

- Zebra TC21, Android 11.
- Seuic Cruise2, Android 14.

Required scenarios include Direct Boot before unlock, Wi-Fi loss/restore, mobile/Wi-Fi transition, server-side reset, SSH blackhole, child hard-kill, parent process recreation and repeated reconnect cycles. During active SOCKS traffic, verify the documented interruption behavior and successful new-generation recovery.

For repeated failure cycles, verify that available SOCKS capacity returns to its original value, and that child process/thread/FD counts do not grow monotonically. A successful SSH handshake or SOCKS greeting alone is not sufficient: include controlled CONNECT and payload transfer.

Do not disturb an enrolled production phone to perform destructive tests. Use disposable server accounts, test devices and controlled destinations.

## 9. Security and compatibility invariants

- Strict pinned SSH host-key verification remains mandatory on every new child generation.
- The Android private key never leaves Android Keystore.
- The child service is non-exported; IPC accepts only typed AAP2 lifecycle operations.
- No arbitrary command, shell, file path or destination can be supplied over IPC.
- The server remains stock OpenSSH plus Python standard library and systemd.
- The permanent SSH account remains restricted to its allocated loopback reverse port.
- The server reset uses root-owned metadata, unique managed identity, trusted executable identity and pidfd; ambiguity means refusal.
- No server-side state, key, account or enrollment is deleted by reset.
- No new permission, external telemetry, cloud dependency or mandatory user interaction is introduced.
- The same APK package ID, signing certificate, enrollment, Keystore alias and persisted profile remain upgrade-compatible.

## 10. Risks and explicit decision gates

1. **Android process termination:** public Android APIs do not provide a general pidfd equivalent. Prove that child identity checks plus targeted same-UID process termination are safe on API 30 and API 34. If not, do not claim hard process isolation is reliable.
2. **Direct Boot Keystore access:** a secondary process may behave differently from the current main process. Prove it on physical devices before migration.
3. **Service lifecycle / OEM behavior:** a bound-only child must not outlive its parent or restart independently. Test on both target OEM devices.
4. **SSH keepalive semantics:** verify actual request/reply behavior for the ultimately selected SSH library. Do not infer health from a connected socket or a sent keepalive.
5. **OpenSSH without listener:** do not implement the fallback until process/socket ownership is demonstrated on both supported Debian layouts.
6. **Migration complexity:** the process split touches service lifecycle, state publication, diagnostics and tests. If Phase 0 shows that the boundary cannot be made safe with a small implementation, reconsider whether improved in-process watchdog/transport teardown is sufficient.

## 11. Completion definition

This plan is complete only when:

- the parent/child lifecycle and process identity rules are implemented and reviewed;
- server reset safely handles listener-present and the proven listener-absent case, or explicitly documents that the latter is unsupported;
- automated Android and server regression tests pass;
- physical Android 11 and Android 14 tests pass for the affected behavior;
- repeated crash/reset cycles return resource counts and SOCKS capacity to baseline;
- documentation clearly distinguishes signal delivery, SSH recovery, SOCKS greeting and end-to-end payload verification.

No merge, release, production reset, server configuration change or enrollment mutation is authorized by this plan alone.
