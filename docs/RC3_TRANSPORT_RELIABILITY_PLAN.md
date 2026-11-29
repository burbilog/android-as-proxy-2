# AAP2 2.1.0-rc3 — Transport Reliability and Diagnostics

**Status:** Agreed implementation plan (maintainer approval of review decisions D1–D10; not an implementation or release announcement)  
**Original draft:** 2026-11-28  
**Reviewed revision:** 2026-11-29  
**Baseline:** 2.1.0-rc2, versionCode 20902  
**Baseline source:** `cddb7c2d185c1b86540b1812d01b6762b13a534f`  
**Reviewed master:** `30f2c65bd90a1372c9faaefb37cd5b00e6f1fbd7` (merge of PR #40; no file changes relative to the baseline)  
**Proposed candidate:** 2.1.0-rc3, versionCode 20903 (verify availability before candidate preparation)  
**Proposed repository path:** `docs/RC3_TRANSPORT_RELIABILITY_PLAN.md`

This plan supersedes the draft dated 2026-11-28. It incorporates the independent source review and the maintainer's approval of D1–D10. The reviewed source and release status are a dated snapshot, not an assertion about future repository state. Implementation details and provisional numeric budgets must be validated in the relevant PRs. Approval of this plan does not authorize release publication or changes to production infrastructure.

## 1. Release objectives

RC3 is a transport reliability, resource ownership, recovery and diagnostics release. AAP2 must remain suitable for long-term unattended operation on a remotely deployed Android device.

Objectives:

- Eliminate identified architectural paths to accumulated or indefinitely retained SOCKS resources.
- Give each SSH attempt and established tunnel a well-defined resource lifetime; reclaim the associated SOCKS resources when that lifetime ends.
- Correctly distinguish normal EOF from fatal I/O errors, preserve useful TCP half-close behavior, and bound stalled operations.
- Prevent stale work from a previous transport generation from affecting its successor.
- Make resource exhaustion, incomplete cleanup and repeated reconnects observable without parsing logs for control decisions.
- Enable recovery by terminating the device's SSH connection on the server whenever the failure is confined to a recoverable transport generation.
- Preserve enrollment, Android Keystore identity, pinned server identity, desired-running state, Direct Boot and the existing server trust model.
- Avoid material throughput or latency regressions relative to RC2.

Exact reproduction of the Japanese production incident is desirable but is not a prerequisite for correcting defects supported by source review. RC3 must not be described as a proven fix for that incident unless evidence establishes it.

## 2. Investigation baseline and source-review findings

### 2.1. Japanese production incident (reported observation)

After a period of normal operation and several restarts of an intermediate client-side gateway:

- The SSH session and server-side reverse listener remained present.
- Only nine simultaneous held SOCKS5 greetings succeeded; subsequent connections received EOF. Releasing those nine connections and repeating the test produced the same result.
- Terminating the server-side SSH session and allowing automatic reconnect did not restore capacity. Waiting, including a period of approximately one day, did not restore it either.
- A manual Android Disconnect/Connect restored normal operation.
- The supplied Android log did not contain SOCKS connection-limit messages.

**The root cause is unknown.** A leak of 55 semaphore permits is a hypothesis, not an established diagnosis. The absence of limit messages does not establish which layer rejected the connections. Possible causes include SOCKS resource retention, JSch channel handling, interactions between JSch and local TCP sockets, the Android network stack, or a combination. The successful manual restart narrows the investigation but does not isolate a single component.

### 2.2. External-server RC2 tests (reported observation)

Ordinary connection cycles succeeded. During mass TCP reset tests, temporary failures followed 85 and 90 successful cycles. TCP diagnostics showed approximately 26 seconds without new ACKs, unchanged acknowledged/received byte counters, retransmission timeout growth to 13.3 seconds, and congestion window reduction to one segment. Connectivity recovered without an SSH reconnect.

These observations establish a temporary TCP transport impairment, not its cause. Filtering, DPI or ISP equipment is suspected but unproven. Do not equate these transient failures with the persistent production capacity incident.

### 2.3. Isolated LAN RC2 baseline (reported test results)

The test environment was a Debian 13 Incus VM, OpenSSH 10.0p2, the exact RC2 server source, a Zebra TC21 running Android 11, and a local NAT forwarding path without public Internet transit.

| Test | Reported result |
| --- | --- |
| T1 — initial greeting capacity | 64/64; PASS |
| T2 — ordinary close | 100 cycles; PASS |
| T3 — abortive TCP close (RST) | 300 cycles; PASS |
| Successful greetings in T2/T3 | 25,600 |
| Excess-capacity rejections in T2/T3 | 3,200 |
| Persistent capacity loss in these tests | Not observed |
| Limit logging under saturation | Observed |
| T4 — abort during active transfer | Not yet performed on the LAN baseline |

These tests exercise greeting admission and cleanup, not all CONNECT, DNS, active relay, backpressure or SSH channel behavior. Preserve the baseline and perform the targeted RC2 T4 investigation in Section 13 before or alongside the first implementation PR. Do not spend an unbounded amount of time attempting to reproduce the production incident.

### 2.4. Separate Android power-management observation

The TC21 reportedly lost network connectivity while Dozing and automatically reconnected after the screen was unlocked. Investigate and test this separately from the capacity incident and the external TCP impairment.

### 2.5. Findings from static review of RC2

The following are source-confirmed behavior or identified race windows; none establishes the root cause of the production incident. References are to the reviewed commit, not future line numbers.

| Finding | Source and observation |
| --- | --- |
| F-01 | `SocksForegroundService.kt:132–145` and `KeystoreSshTunnelManager.kt:96–209`: SOCKS lifetime spans independent SSH reconnects. |
| F-02 | `Socks5ProxyServer.kt:274–303`: `copy()` absorbs I/O exceptions; callers cannot distinguish fatal errors from EOF. |
| F-03 | `Socks5ProxyServer.kt:208–230`: unbounded `responsePump.get()` can retain a handler and its slot; `write()` has no read-timeout protection. |
| F-04 | `Socks5ProxyServer.kt:85–120, 315–324`: admission/registration and shutdown are not one synchronized operation; shutdown does not confirm worker or accept-thread termination. |
| F-05 | `SocksForegroundService.kt:193–210` and `KeystoreSshTunnelManager.kt:214–232`: synchronous SSH disconnect on Android lifecycle callbacks can delay SOCKS cleanup and block the main thread. ANR has not been demonstrated. |
| F-06 | `KeystoreSshTunnelManager.kt:45–69`: network callbacks directly disconnect a mutable current session; separate volatile reads do not make generation identity and readiness atomic. |
| F-07 | `Socks5ProxyServer.kt:85–127`: unexpected accept failures can repeat without an explicit transport failure signal. |
| F-08 | `Socks5ProxyServer.kt:55–57`: cached worker pool relies on indirect admission bounds rather than an explicit worker budget. |
| F-09 | `SocksForegroundService.kt:159–170, 193–204`: a cancelled traffic monitor can race with state reset. |
| F-10 (RC3 review) | `Socks5ProxyServer.kt:244–271`: DNS precedes the TCP connect deadline; handshake read timeout is not a total negotiation deadline. This ID is local to this review, not a reference to earlier release-review finding IDs. |

JSch-specific findings and limitations are in Section 5. The review was static; builds, tests and physical experiments were not run as part of that review.

## 3. Scope and compatibility invariants

The primary implementation areas are `Socks5ProxyServer.kt`, `KeystoreSshTunnelManager.kt`, `SocksForegroundService.kt`, `AAPLog.kt`, connection state/Details/Show log, and small supporting classes required for explicit ownership, cancellation or diagnostics. Extend existing tests and maintain narrowly scoped lab scripts and recovery documentation.

Preserve:

- Application ID `net.isaeff.android.asproxy2`, existing release certificate, both GitHub and F-Droid flavors, minSdk 24 and the current supported SDK configuration (reviewed: compileSdk/targetSdk 35).
- The existing enrollment/approval protocol, persisted profile format, Keystore alias and P-256 identity, strict host-key pinning and pinned host-key algorithm negotiation. No password or TOFU fallback and no silent identity generation or replacement.
- Direct Boot, foreground service (`specialUse`), boot/update restoration, `desired_running` semantics and explicit Disconnect/Reset behavior.
- OpenSSH, assigned device-specific reverse port, loopback-only server listener, restricted accounts and existing server state format. No arbitrary shell or remote execution.
- Phone-side SOCKS listener on IPv4 loopback and the established local port 11080; the authorized operator's ability to reach Android localhost, LAN and Internet TCP services; no new SOCKS authentication or private-address filter.
- The 64-connection admission limit, current relay buffers unless measurements justify a change, sequential IPv4/IPv6 fallback and fully open long-lived idle TCP connections.

Out of scope: changing SSH library or transport, dependency-update bundles, NIO frameworks/Netty, VPNService, SOCKS UDP ASSOCIATE, new management protocols, HTTP APIs, databases, daemons, cloud telemetry, blanket power-management exemptions, automatic process killing, increasing connection limits to hide leaks, or unrelated UI/server rewrites.

The reviewed source used `com.github.mwiede:jsch:2.28.8`. Retain it for this work unless separate evidence and maintainer approval justify a change. Keep unrelated Dependabot work and enrollment repair issues separate.

## 4. Transport generation and lifecycle

### 4.1. Ownership model

Use the existing SSH manager as the logical transport supervisor, or rename it if this improves clarity. Do not introduce a new service, generic event framework or a large hierarchy of abstractions.

```text
Foreground service (Android lifecycle, user intent, notification)
    Transport supervisor (single lifecycle owner, retry policy)
        Transport generation N (one attempt or established tunnel)
            SSH session + owned transport socket
            Local SOCKS listener + reverse-forward registration
            Connection registry + bounded workers
            Generation state and counters
    Process-wide bounded DNS facilities
    Process-wide diagnostics and lifecycle exclusion
```

A generation is created **before** any blocking SSH attempt, so failed and partially initialized attempts are also cleaned up. It owns every generation-specific resource created for that attempt, including any local forwarded sockets explicitly tracked through JSch's public APIs. The listener must be ready before the server can forward user connections to it. The precise start order may be optimized to avoid opening an idle listener unnecessarily, provided all partial-start failures are cleaned up.

Use a unique process/run identifier and monotonically allocated generation identifiers within that process. In addition to a generation token, guard service/supervisor lifetime so callbacks from a destroyed service instance cannot act on a replacement service.

Suggested lifecycle: `STARTING`, `READY`, `STOPPING`, `CLOSED`; `CLEANUP_STUCK` denotes incomplete teardown, not successful closure. `READY` means the local listener is running, SSH authentication completed and reverse forwarding was acknowledged; it does not prove end-to-end availability.

### 4.2. Single lifecycle authority

Only the supervisor decides to create or retire a generation, schedule a retry, and publish authoritative transport state. Android callbacks, SOCKS workers and timer checks report events; they do not start independent reconnect loops. A cancellation signal must be able to reach the generation even when the supervisor's current operation is blocking. Single ownership is not a requirement to perform all blocking calls on a single thread.

Admission, generation sealing and state publication must have explicit synchronization/linearization points. Do not hold lifecycle or registry locks across socket I/O, DNS, JSch operations, waits/joins, logging or UI callbacks. A cancelled attempt must revalidate its generation and current desired state before installing a forward, publishing READY, reporting/clearing an issue, or updating traffic statistics. Check-and-publish must be serialized with retirement; a check followed by an unguarded write is insufficient.

### 4.3. Stop sequence and bounded cleanup

1. Seal the generation and disable new admission/socket creation and stale state publication.
2. Close the SOCKS listener and request closure of all registered connection sockets. Independently close the owned physical SSH transport socket, including sockets in connection setup, without waiting for JSch's internal teardown. Closing one class of socket must not be held up by a blocked JSch disconnect.
3. Invoke JSch disconnect/cleanup off the Android main thread. Coordinate explicit cancellation with the attempt's `finally` cleanup; do not assume concurrent calls to library teardown are harmless.
4. Wake/cancel applicable workers and waits. Confirm accept-loop exit, completion of owned connection tasks, executor termination and release of tracked sockets. Identify or fence late JSch work as described in Section 5. Detached process-wide DNS operations are accounted for separately.
5. Record a final resource snapshot. Declare `CLOSED` only when the required quiescence conditions are satisfied. Otherwise record `GENERATION_SHUTDOWN_TIMEOUT` and `CLEANUP_STUCK` with retained resource counts and the blocked stage.

`shutdownNow()`, `Future.cancel(true)`, `Job.cancel()`, a returned `Session.disconnect()`, and `isConnected == false` are not individually proof of complete quiescence. Do not discard handles to unfinished cleanup. Use bounded waits off the main thread, not unbounded joins under locks.

### 4.4. Non-overlap and recovery policy (D6)

At most one live or retiring SSH generation is allowed in the process. Do not start another while the previous generation can still create SSH connections, register a reverse forward or reach the replacement SOCKS listener. This exclusion must survive rapid Disconnect/Connect, service destruction/recreation and late callbacks.

If cleanup exceeds its deadline, keep the transport visibly unavailable, retain the retirement state, and continue bounded rechecks of the existing cleanup. Once quiescence is confirmed, retry if and only if the desired-running state permits it. Do not spawn repeated cleanup tasks or replace a blocked executor with another one. STOP prevents retries; RESET cannot delete credentials while teardown remains incomplete. A subsequent Connect may be pending until the old transport is safely retired.

The only planned exception to full task completion is detached, globally bounded DNS work that no longer owns generation resources or can affect the transport. See Section 7.

An indefinitely non-cooperative library or system operation can prevent autonomous recovery under this policy. Java/Kotlin cannot safely force arbitrary threads to terminate. This limitation is explicit; do not promise both unconditional recovery and strictly bounded resources in that case. If tests establish an unacceptable stuck-cleanup mode, bring evidence and a separate recovery proposal to the maintainer. Do not add process termination or a restart daemon in RC3 by default.

## 5. JSch transport cancellation and forwarded-channel isolation

### 5.1. Why explicit ownership is required (D2)

Review of the pinned JSch version showed that `Session.disconnect()` disconnects channels and removes forwarding before closing the underlying socket. `Session._write()` performs transport writes under an internal lock. This creates a potential teardown blockage when a write or a channel operation is stalled. `Session.disconnect()` also returns early before the session's `isConnected` flag is set.

Use the public `Session.setSocketFactory(SocketFactory)` API to give the generation ownership of the physical SSH TCP socket. Register an unconnected socket before a blocking connect; reject registration if the generation is sealed. Implement the TCP connect budget explicitly in the factory (the callback does not receive the `Session.connect()` timeout). Resolve SSH hostnames through the separately bounded path in Section 7. Preserve the configured SSH hostname, port, pinned key and verification policy; selecting an IP address for the TCP connect must not change host identity.

A cancellation controller must be able to close this socket during TCP connect, handshake, authentication, forward registration, data transfer or rekey. Avoid custom stream/proxy layers and keep JSch's normal cryptographic and authentication machinery intact. The controller must not rely on acquiring JSch's internal locks to close the socket.

### 5.2. Establishment and forwarding deadlines

`Session.connect(30_000)` does not impose a single end-to-end deadline on DNS, TCP connect, key exchange and authentication. `setPortForwardingR()` can also block during a write before its reply wait, and its internal wait is not fully interruptible.

Track SSH DNS, TCP connect, SSH establishment and reverse-forward registration as distinct phases where the application can actually observe the boundary. Use an independent elapsed-time deadline and owned-socket cancellation, not just coroutine timeout around blocking Java code. Do not claim precise internal SSH phase attribution if JSch exposes no reliable public signal.

Verify cancellation against real OpenSSH during pre-authentication, userauth, forwarding setup and rekey. Retain existing late-cancellation and interrupted-userauth regression coverage.

### 5.3. Late forwarded channels and port 11080

A stale JSch channel worker that connects to `127.0.0.1:11080` after a replacement listener starts could otherwise enter the new generation. A generation ID in the SOCKS registry cannot distinguish that TCP connection.

Preserve the fixed local port. Before permitting a new listener on it, establish that old-generation work cannot connect to it. Prefer proven quiescence. If JSch's public lifecycle APIs cannot establish this property, use the public `setPortForwardingR(..., SocketFactory)` overload with a generation-aware forwarded-socket factory: register sockets before connect, reject creation for sealed generations, close tracked sockets on retirement, and reject/close late completions. The registration and sealing protocol must cover the race between factory entry and actual connect. Do not rely on a token check alone while allowing an untracked old connect to proceed.

The implementation review of JSch 2.28.8 also found the public `Session.setThreadFactory(ThreadFactory)` API. The SSH session reader and reverse-forward channel workers use this factory. Track actual started threads, fence thread starts after retirement (including threads allocated before the fence), and wait for their termination off the main thread. This supplements the forwarded-socket fence; it is not a substitute for completion of the application-owned blocking attempt and teardown calls. The initial forwarded-socket registry cap of 128 is provisional and independent of the unchanged 64 SOCKS admission slots. Validate capacity recovery under real SSH traffic before release.

Use public APIs and tests to establish the required quiescence/fencing guarantees. No reflection or private channel-pool inspection in production. If application-visible cleanup cannot safely establish non-overlap, stop and review this design before enabling generation recreation; do not silently relax D6. Do not change the local port policy without a separately agreed decision.

### 5.4. JSch limits and half-close

The application SOCKS limit does not by itself bound every JSch-internal channel, task or socket. Measure those resources under saturation, late channels and repeated reconnect. Expose reliable public counters if available; otherwise mark internal counts unavailable. Treat abnormal accumulation as a release-blocking investigation, not a reason to increase the limit.

The pinned `ChannelForwardedTCPIP.run()` sends EOF on local input EOF and then calls `disconnect()`. Its interaction with the remaining data direction must be tested through a real reverse forward. Local SOCKS JVM tests alone cannot establish SSH end-to-end half-close correctness. If a library limitation is demonstrated, document it and agree a narrow remedy before claiming the end-to-end acceptance gate is met; do not assume replacing JSch is required.

Reviewed upstream sources: [Session.java](https://github.com/mwiede/jsch/blob/jsch-2.28.8/src/main/java/com/jcraft/jsch/Session.java), [ChannelForwardedTCPIP.java](https://github.com/mwiede/jsch/blob/jsch-2.28.8/src/main/java/com/jcraft/jsch/ChannelForwardedTCPIP.java).

## 6. SOCKS connection ownership and relay

### 6.1. Registry-based admission (D3)

Replace the separate semaphore and socket set as the primary ownership model with one small, synchronized connection registry. The registry is the source of truth for the 64 admission slots.

Under a short registry lock, atomically reject admission if sealed or at capacity, or register the accepted connection. A rejected or otherwise unregistered client is closed by the accepting thread. Admission/registration, shutdown sealing and worker submission failure must leave no orphan socket or slot. Join/confirm accept-loop exit before declaring closure so even transient unregistered accepted sockets are accounted for.

`occupied = registered connections`; `available = 64 - occupied`. A connection occupies its slot throughout handshake, DNS wait, TCP connect, relay, half-close and unfinished cleanup. Do not add a second independently mutable permit count. Maintain cumulative acceptance, rejection and termination counters separately.

### 6.2. Connection owner

Each accepted connection has one owner for client socket, currently active destination socket (including unconnected sockets), its worker tasks, state, monotonic timings and terminal reason. Register every destination socket before its blocking connect; a failed address attempt must close its socket before trying another. Coordinate socket attachment with closing so no socket can be added after sealing without immediate disposal.

Use a compact set of states: `HANDSHAKE`, `RESOLVING`, `CONNECTING`, `RELAYING`, `HALF_CLOSED`, `CLOSING`, `CLOSED`. Use per-direction EOF/completion markers where necessary; do not create a general-purpose state-machine framework.

Separate idempotent `requestClose(reason)` from connection completion. A close request prevents new operations and closes both sockets, but does not release the slot. Finalization occurs once, only after socket cleanup and all owned tasks have actually completed or been definitively accounted for as never started. A cancelled future that still runs is not complete. Reserve task ownership before submission and settle it on rejection; do not let the first worker finalize while the second is being submitted. Handle simultaneous terminal errors without double finalization or double accounting. Do not perform blocking I/O under the registry lock.

### 6.3. Independent relay workers (D4)

Retain independent blocking full-duplex relay directions and existing 64 KiB buffers. The initial handshake/CONNECT worker may become one relay direction and submit the other. Remove `responsePump.get()` and any equivalent dependency where a worker waits for a sibling task to finish.

The last completed owned task finalizes the connection. For a real EOF, propagate a TCP half-close with `shutdownOutput()` on the corresponding destination and allow the opposite direction to continue. When both directions finish, close the connection. A fatal read/write/half-close error, timeout or generation shutdown requests closure of both sockets to wake both workers. Preserve the first meaningful terminal reason; do not overwrite it with incidental exceptions produced by intentional closure. Do not infer TCP reset from ambiguous exception text.

If starting the second pump fails, close the connection and settle the unstarted task's ownership. Prevent uncaught worker exceptions from crashing the process for ordinary recoverable connection failures.

### 6.4. Explicit resource bounds

| Resource | Initial bound |
| --- | --- |
| Registered SOCKS connections | 64 |
| Registered client sockets | At most one per registered connection |
| Registered destination sockets | At most one per registered connection at a time |
| SOCKS worker threads | At most 128 |
| Accept loops | One per generation |
| SOCKS timeout scanners | One per generation |
| User DNS workers | 8 process-wide (provisional; Section 7) |
| SSH hostname resolution | Separate bounded lane (initially one outstanding operation) |
| SSH attempts/generations | One, including retiring work |
| Persistent-log writers | One per process |

These are application-managed budgets, not a claim about the total Android/JSch thread or FD count. Transient accept/submit/close states must be tracked or explicitly explained in invariant checks.

A bounded `ThreadPoolExecutor` with direct handoff (`SynchronousQueue`) is a candidate, not a mandated class. Avoid unbounded work queues, caller-runs policies that block accept/control threads, and a fixed 64-thread pool with nested response-pump submission. At 64 connections, both directions must be able to execute without waiting on exhausted worker capacity. Handle transient rejection at the boundary between task completion and executor availability without leaking resources; establish 64-connection capacity under stress rather than assuming it from arithmetic. Ensure queued or never-started tasks cannot retain unaccounted registry entries during shutdown.

Unexpected accept-loop termination or a persistent accept error must be reported to the supervisor as a local transport failure. Do not spin on repeated exceptions. Routine saturation is not a transport failure.

## 7. DNS, deadlines and stalled operations

### 7.1. Initial timing policy

Use monotonic elapsed time for duration calculations. On Android, prefer `SystemClock.elapsedRealtime()` for uptime and deadlines that include deep sleep. On resume, expired unfinished operations may be reclaimed; a fully open idle connection must not be closed merely because the device slept. Use an injectable monotonic clock in deterministic tests. Wall-clock or timezone changes must not affect deadlines.

The following values are initial engineering budgets, not user-facing settings or measured guarantees:

| Operation | Initial budget |
| --- | --- |
| Complete SOCKS greeting and request negotiation (before DNS/CONNECT) | 15 s |
| SOCKS DNS resolution, including admission/wait | 15 s |
| TCP destination connect, across all addresses | 15 s |
| TCP connect per address | At most 5 s, within remaining budget |
| SSH hostname resolution | Bounded separately; initial 15 s |
| SSH TCP connect | Initial 30 s total |
| SSH establishment after TCP connect | Initial 30 s absolute deadline |
| Reverse-forward registration | Separate bounded deadline; choose and validate in the SSH PR (initial 15 s) |
| SSH keepalive | Existing 15 s interval, count 2 |
| Half-close without progress | 180 s |
| Unreturned socket write | 180 s |
| SOCKS timeout scanner | 5 s |
| Generation shutdown confirmation | Explicit finite budget, to be validated in PR 3 (initial 15 s after cancellation request) |
| Network retry backoff | Existing 5–120 s |
| Host identity/local/authentication throttling | Existing hourly policy; Section 8 |

A scanner-based 15-second SOCKS deadline may be enforced on the next scan (normally within an additional five seconds while the scanner and OS are scheduled). This is not a hard real-time guarantee. No timeout should silently cover unrelated phases or be restarted by trickle input. Exclude DNS/CONNECT from the negotiation budget, with their own separate limits. A stalled SOCKS reply write must also be covered by the write-stall policy or a suitable phase deadline. Failure replies are best-effort and must not prevent cleanup.

### 7.2. Bounded DNS (D5)

Retain Android-side `InetAddress.getAllByName()` as the first implementation. Handle numeric IPv4 and IPv6 SOCKS address types without unnecessary name resolution. Preserve existing IPv4/IPv6 fallback, localhost/LAN access and Android resolver semantics, including the platform's network and Private DNS configuration.

Run potentially blocking user DNS resolution in a **process-wide** bounded facility, initially eight workers with no unbounded queue. Bound admission and any pending queue; if saturated, reject or wait only within the request's remaining DNS budget. Do not spawn replacement workers for blocked resolver calls. Measure real outstanding operations, including operations whose callers have already timed out.

A connection may stop waiting for DNS on timeout or retirement and subsequently release its slot, even if the resolver call cannot be interrupted, provided:

- The resolver task owns only request/result data, not a client or destination socket, relay worker, generation lifecycle authority or other connection resource.
- The result can no longer attach resources, initiate a connect or publish transport state after cancellation, timeout or generation retirement.
- The actual resolver task continues to count against the global budget until it really exits (not merely until its future is marked cancelled).

Track current, detached and oldest outstanding DNS operations; use aggregate diagnostic counters for DNS failure, timeout and admission exhaustion. Avoid retaining connection or generation objects through unnecessary resolver callbacks. A fully exhausted user DNS facility must not prevent numeric-address connections or SSH recovery.

Keep SSH hostname resolution in a separate process-wide bounded lane. If that lane itself becomes permanently blocked, report the limitation and avoid spawning repeated resolver tasks. Do not allow a timed-out lookup to initiate a later SSH attempt. If the platform resolver cannot be made sufficiently reliable by bounding it, evaluate `android.net.DnsResolver` with `CancellationSignal` for API 29+, retaining a bounded fallback for API 24–28. This is a contingent follow-up, not two mandatory resolver implementations for RC3. Verify local names, address-family behavior and resolver compatibility before changing the implementation.

A disconnected SOCKS client may not be immediately detectable while its handler is awaiting DNS. The required behavior is bounded cleanup after the DNS budget or earlier detection, not an extra polling thread per client. Generation cancellation must wake the waiting handler independently of the underlying resolver's cooperation.

### 7.3. Write-stall and half-close detection

Use one lightweight periodic scanner for all registered SOCKS connections of the generation. It observes phase timestamps, per-direction write start times and successful transfer times. Do not block it on relay completion, JSch teardown, DNS, log I/O or a held registry lock. Take a bounded snapshot of candidate connections, revalidate their state before requesting timeout closure, and make closure idempotent. A stale timeout observation must not close an already progressing or unrelated connection. Ensure one problematic close cannot prevent all timeout/recovery checks from running indefinitely.

Set a per-direction write marker immediately before a potentially blocking write and clear it on return/exit. Update completed-byte counters and progress timestamps on successful transfer. A write exceeding the budget is classified as `WRITE_STALL`; close both sockets. Java blocking streams do not expose intermediate progress within a single write, so the metric is the age of an **unreturned write call**, not proof that no TCP bytes have moved. Include blocking flushes where relevant.

On true EOF in one direction, propagate the half-close and keep the other direction alive while successful progress continues. Measure its idle age from the later of half-close onset and its last successful transfer. If the remaining direction exceeds the half-close budget, request full closure, even when blocked inside a write. Never impose a short overall idle timeout on connections whose two directions remain open.

Retain TCP keepalive as appropriate. The scanner and cancellation path must not depend on the availability of a SOCKS worker or a JSch channel. Validate real socket wakeup behavior on both target Android models; do not equate a timeout request with confirmed task termination.

## 8. Reconnect, health and retry policy

### 8.1. Preserve existing SSH security behavior

Retain `SshFailurePolicy`, including the explicit pinned-repository rejection signal, the existing classification of JSch authentication failures, and the non-secret durable problem status. No authentication may proceed on an unverified host key. No automatic re-pinning, enrollment, password fallback or identity regeneration is allowed.

The retry sequence and backoff belong to the supervisor across generations:

- Ordinary network failures use existing bounded exponential backoff; a genuine network availability event may wake that delay.
- Host-key rejection and recoverable local/Keystore errors retain hourly retry.
- Because JSch can report interrupted userauth as an ambiguous authentication failure, retain the first normal-backoff retry and throttle the second consecutive authentication failure hourly. Successful establishment or a non-authentication failure resets the sequence in accordance with the existing policy.
- Network-change events must not bypass hourly throttling. Explicit STOP/RESET must seal the old manager before clearing its persistent issue state.

Classify new internal transport failures explicitly; do not accidentally categorize every local exception as a network retry or every JSch exception as an authentication error. Confirm the retry classification in regression tests.

### 8.2. Network events

Connectivity callbacks publish non-blocking notifications and the current default-network identity or epoch. The supervisor reacts to actual changes, not duplicate callbacks for the same network. Ignore stale loss events for a network that is no longer current. Revalidate network and generation state before publishing READY; a network transition during SSH establishment must not be lost just because forwarding was not yet ready.

On loss or actual change of the default network, cancel or retire the affected attempt/generation and reconnect when appropriate. Network restoration wakes ordinary backoff. Retain timer-based retry if callbacks are unavailable. Do not bind the entire Android process to a selected network; any socket-level binding must be justified and tested without changing enrollment or updater behavior.

### 8.3. Availability levels

Distinguish the following layers:

| Layer | Meaning |
| --- | --- |
| Service running | Android foreground service is alive |
| SSH connected | Session reports established |
| Forward ready | Reverse-forward registration acknowledged |
| SOCKS listener running | Local accept loop is alive |
| SOCKS greeting succeeds | Server-side probe reached negotiation |
| SOCKS CONNECT succeeds | Chosen destination was connected |
| Payload transfer succeeds | Application data actually passed end-to-end |

The normal UI may retain CONNECTED for the forward-ready state, but Details and documentation must not imply that it proves the last three layers. Report accept-loop failure to the supervisor. A local loopback self-check, if justified, is not a reverse-tunnel check; no continuous external website polling is required.

Keepalive and `Session.isConnected()` cannot prove the health of forwarded channels. Do not automatically restart due to lack of user traffic, a single destination/DNS failure, normal saturation or a brief delay. A reliably identified internal transport failure may trigger bounded reconnect, subject to cleanup and rate limits. Server-initiated termination of the device's SSH session must exercise the same full generation retirement path as other transport failures.

## 9. Android lifecycle, Direct Boot and enrollment preservation

Retain the existing `SocksForegroundService`, `BootCompletedReceiver`, `DirectBootTunnelProfile`, `AndroidKeystoreIdentity`, `ConnectionIssueStore` and explicit reset semantics. No migration of credential/device-protected profile storage, Keystore alias, key format, enrollment schema or manifest service type is planned.

### 9.1. Non-blocking service lifecycle (D7)

`onStartCommand()`, `onDestroy()` and connectivity callbacks must not execute potentially blocking SSH operations, worker joins, or diagnostic disk I/O. Promote a requested foreground start promptly, including invalid-profile cases as required by the existing implementation. Move transport teardown and waits to the appropriate bounded background execution path. Preserve cancellation, durable desired-state ordering and existing UI semantics; do not rely on a service-scoped coroutine that will be cancelled before required cleanup has run.

Explicit Disconnect persists `desired_running=false` before transport retirement, prevents further retries, and clears the old problem status only after old publication authority is sealed. A new Connect cannot bypass retirement. Serialize user intent and service start/stop completion (including rapid STOP/START and delayed `stopSelf` handling) so an older stop cannot stop a newer requested connection. If persistence fails, do not report a durable Disconnect/Reset success that did not occur.

Unexpected service destruction must seal old work and clean up resources without changing the persisted user intent merely because the service is being destroyed. A process-wide lifecycle exclusion mechanism must prevent a replacement service from starting an overlapping transport. Keep actual Android restart behavior subject to platform restrictions.

### 9.2. Reset enrollment ordering

Reset remains an explicit, separately confirmed destructive action; it is not routine recovery. Preserve the existing random-code confirmation and local-only reset scope.

Required sequence: persist `desired_running=false`; seal retries and old state publication; retire the transport and confirm required quiescence; clear pending enrollment and delete only the existing AAP2 Keystore identity using the existing reset path; clear the profile; report success only after all required steps succeed. If retirement remains incomplete, report a reset failure and leave automatic reconnect disabled; do not delete the identity or claim success merely because a cleanup timeout elapsed. Prevent a new Connect/enrollment operation from racing with an in-progress Reset. Local reset must not revoke server enrollment.

### 9.3. Direct Boot and updates

All boot-critical operations and persistent diagnostics used before first unlock must be accessible using the appropriate device-protected context. Do not introduce credential-encrypted dependencies into the boot path. Prefer device-protected `noBackupFilesDir` for the new diagnostic files; retain backup and device-transfer exclusions and test the merged manifest for both flavors. Avoid unguarded newer Android APIs: the app supports API 24. Use an API-compatible timestamp formatter (e.g. `SimpleDateFormat` in UTC), not a new dependency solely for formatting.

Preserve auto-start after `LOCKED_BOOT_COMPLETED`, `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` when a valid profile explicitly requests a running connection. Explicit Disconnect must survive reboot and update. Verify signed in-place upgrade and actual connectivity before first unlock. Direct Boot and foreground service do not guarantee immunity to force-stop, OEM process termination or unavailable pre-unlock Wi-Fi.

## 10. Diagnostics and persistent history (D9)

Diagnostics are a release requirement, not an optional polish stage. Add minimal structured state, generation IDs and resource hooks in the same PRs that introduce the underlying functionality. Later consolidate persistent logging and UI.

### 10.1. Events and timestamps

Use a small structured, non-secret event API rather than persisting every existing free-form `AAPLog.append(String)` call. Every relevant event should carry a UTC ISO 8601 wall timestamp with milliseconds, monotonic elapsed time, process/run ID, generation ID where applicable, severity, stable event code and safe typed fields. Report device local time/timezone separately for operator correlation.

Make essential transport events available in Show log, Logcat and the bounded persistent history. Audit current call sites for sensitive information before adding them to the persistent event stream. Do not duplicate all Logcat output, or emit a disk record for every successful SOCKS connection. Rate-limit repeated events while preserving cumulative counts and significant transitions.

Required observable event categories (individual codes may be combined if their distinctions remain unambiguous):

| Category | Codes / distinctions |
| --- | --- |
| Lifecycle | `APP_START`, `SERVICE_START`, `SERVICE_STOP`, `GENERATION_START`, `GENERATION_STOP`, `GENERATION_CLOSED`, `GENERATION_SHUTDOWN_TIMEOUT` |
| SSH | `SSH_CONNECT_START`, `SSH_CONNECTED`, `SSH_FORWARD_READY`, `SSH_DISCONNECTED`, `SSH_CONNECT_FAILED`, `SSH_FORWARD_FAILED`, `SSH_RETRY_SCHEDULED` |
| Network | `NETWORK_CHANGED`, `NETWORK_LOST` |
| SOCKS listener and admission | `SOCKS_LISTENER_STARTED`, `SOCKS_LISTENER_FAILED`, `SOCKS_LIMIT_REACHED`, `SOCKS_LIMIT_RECOVERED` |
| Timeouts | `HANDSHAKE_TIMEOUT`, `DNS_TIMEOUT`, `CONNECT_TIMEOUT`, `HALF_CLOSE_TIMEOUT`, `WRITE_STALL` |
| Resource/accounting | `RESOURCE_INVARIANT_FAILED`, `TRANSPORT_SNAPSHOT`, dropped diagnostic records / writer failures |

Record SSH failure class, classified reason, reliably known stage, elapsed duration, retry decision and next retry interval. For ambiguous failures report the known information rather than inventing a precise cause. Do not persist raw exception messages or stack traces without a deliberate redaction/allowlist policy. Existing narrowly scoped exception classification in `SshFailurePolicy` is not a license to parse diagnostic logs for decisions.

### 10.2. Resource snapshots

Maintain separate current-generation, process/service-lifetime cumulative and historical metrics. Preserve service-lifetime traffic totals across generation replacement if that is the existing UI contract; do not silently reset them at every SSH reconnect. Define all counter reset boundaries explicitly.

A coherent snapshot must include, where applicable:

- App version, process/service uptime, generation ID and age, SSH uptime, library version, session and forward readiness, local accept-loop status, last known transport event, reconnect count/time/reason and last retry decision.
- Configured limit, registered/occupied and available slots; counts in handshake, DNS wait, connect, relay, half-close and closing states; tracked client and destination sockets; active/owned workers and relay directions.
- Process-wide outstanding DNS operations (including detached operations and the SSH resolution lane), oldest outstanding DNS age, old/retiring generation resources, cleanup status, oldest connection and pending-write age.
- Cumulative accepted, rejected, completed and failed connections, byte totals and aggregated termination/timeout counts; dropped diagnostic records.
- Available power/network observations: power connected, default network and type, screen interactive, device idle and battery-optimization exemption status, without treating any one indicator as proof of an outage.

Termination categories should distinguish `NORMAL_EOF`, `PEER_RESET` when reliably known, `READ_ERROR`, `WRITE_ERROR`, `HANDSHAKE_TIMEOUT`, `DNS_FAILURE`, `DNS_TIMEOUT`, DNS admission exhaustion, `CONNECT_FAILURE`, `CONNECT_TIMEOUT`, `HALF_CLOSE_TIMEOUT`, `WRITE_STALL`, `GENERATION_SHUTDOWN`, user disconnect and `INTERNAL_ERROR` (or a suitably broad unknown category). Keep counts on a single defined accounting boundary per connection. Public JSch channel counters may be reported if reliable; mark unavailable metrics explicitly, not as zero.

Compute registry-derived values under a short lock or from an internally consistent snapshot. Do not treat unrelated reads of atomics as one atomic observation. Useful invariants include:

```text
registered_connections <= configured_limit
available_slots = configured_limit - registered_connections
tracked_client_sockets <= registered_connections
tracked_destination_sockets <= registered_connections
owned_relay_tasks <= 2 * registered_connections
```

Define and account for accepted-but-not-admitted sockets, task submission and closing transitions. A `CLOSED` generation requires a stopped accept loop, empty registry, no owned connection sockets/tasks, terminated owned executors and the required SSH quiescence/fencing. The process-wide detached DNS exception is explicit, not hidden by a new generation's zero counts. Registry removal alone is not proof of kernel FD closure; verify actual resources in integration tests.

Snapshot on generation start/readiness/retirement/closure, timeout or invariant violation, saturation onset/recovery and periodically (initially every 15 minutes; approximately every 60 seconds during prolonged failure/saturation). Rate-limit repeat records. Example (illustrative, not measured):

```text
2026-11-28T03:59:31.417Z elapsed_ms=86400000 run=example gen=17
TRANSPORT_SNAPSHOT ssh=connected forward=ready listener=running
slots=9/64 free=55 handshake=0 dns=0 connect=0 relay=7 half_closed=2 closing=0
client_sockets=9 destination_sockets=9 owned_workers=16
outstanding_dns=0 detached_dns=0 retiring_generations=0
accepted=49281 completed=49272 rejected=182 oldest_s=7200
server_probe=not_measured
```

A local snapshot cannot establish the server-side greeting capacity. If observed external capacity differs from registry availability, investigate the other transport layers instead of inferring a missing permit.

### 10.3. Bounded persistent log

The current in-memory `AAPLog` retains up to 1,000 lines and loses them on process exit. Retain a small bounded in-memory ring for the UI and add simple rotating files in app-private device-protected, non-backup storage. Initial disk budget: two files of 512 KiB each (approximately 1 MiB total, including record-size accounting). Bound individual record size and ensure rotation cannot cause sustained unbounded growth.

One process-wide writer consumes a bounded queue; producers never block on disk or queue capacity. Define a drop policy and account for dropped records. Handle full disk, unwritable files, rotation errors and partial records without stopping the proxy or spinning on repeated write failures. Do not create replacement writer threads for a blocked one. Batch writes as appropriate; no per-event `fsync`. Document the possible loss of unwritten records during a crash or power loss. Preserve history through reconnect, process restart and normal in-place APK update.

Coalesce UI notifications rather than posting one main-thread update per event; do not re-read the entire disk log on every update. Read history and assemble diagnostics off the main thread. No database, extra service or third-party logging dependency is needed.

Initial implementation: one process-lifetime daemon writer, 256 queued records plus a batch of at most 32, drop newest when full, 4 KiB UTF-8 record limit, two 512 KiB files (`events.log` and `events.previous.log`) under device-protected `noBackupFilesDir/diagnostics-v1`. On I/O failure the writer counts the unwritten batch as dropped and backs off five seconds before continuing; a blocked writer is not replaced. Crash-truncated records are omitted/truncated before append. No fsync per event; a crash may lose queued records. The structured API admits only enumerated fields and numbers/booleans, not raw exception or destination strings. The legacy in-memory log is not persisted. Live UI updates are coalesced to at most one pending callback per 250 ms. Registry snapshot socket counts represent tracked ownership, not OS file descriptor counts; byte totals, DNS lanes and JSch thread/socket counts are separate observations, not one kernel-level atomic measurement. Full current Details, lifetime aggregates and bounded Copy diagnostics are a separate integration step. A real pre-unlock history and signed upgrade preservation check remains part of the acceptance gate.

### 10.4. Privacy

Never record enrollment PINs, activation codes, passwords, private keys, payloads, HTTP requests, visited URLs, SOCKS destination DNS names or IP addresses, or other user traffic contents. Use safe enumerated event fields and bounded descriptions; redact infrastructure identity and other sensitive data from exportable diagnostics where not needed. Do not automatically upload logs or add external telemetry. Apply the existing backup/device-transfer exclusion policy. Audit both flavors and failure paths, including exception formatting and diagnostics generated during enrollment/reset. Preserve the existing trust boundary.

## 11. User-facing diagnostics

Keep the main Connect/Disconnect interface simple. Enhance existing Details and Show log rather than redesigning the UI. Details should display version, service/SSH uptime, generation, reconnect count and last reason/time, occupied/free slots, relay/half-close counts, closing/stalled operations, outstanding DNS and rejections. Show a clear distinction between forward-ready and verified end-to-end connectivity. Make cleanup-stuck state understandable without implying that a new connection is already active.

Show log retains recent events with full timestamps and access to retained history. Provide a compact **Copy diagnostics** report containing app/Android version, model, time/timezone, transport state, resource snapshot, aggregate failure counters, recent reconnects and a bounded log tail. The operator should not need to assemble multiple screenshots or use ADB to collect this report. Limit report size conservatively for Android clipboard/IPC and receiving applications; do not send the full 1 MiB history as one IPC string.

UI implementation: preserve the existing one-screen enrollment identity view and full public fingerprints; a Diagnostics action opens a separately scrollable transport view refreshed every two seconds while visible. The read-only observation tracks the actual service lifetime separately from the supervisor's process-gated lifetime. Supervisor totals reset when a new supervisor acquires the gate; process totals survive supervisor and generation replacement until process exit. The most recent retirement remains visible and a retiring generation remains observable even if its service is destroyed. Show log offers live in-memory text and manually loaded retained structured history, paged in bounded 24 Ki-character displays. Copy diagnostics reads a fresh resource report and up to 24 KiB of structured history off the main thread, limited to 48 KiB UTF-8; the legacy free-form log and enrollment identity/profile values are excluded. The old raw-text Share action is replaced with this bounded copy action. Network transport types and power indicators are sampled without probing the network, and end-to-end availability is explicitly not measured. No remote upload, new permission or file provider is added.

Full file export through the Android Share Sheet is secondary and may be deferred if it expands scope. If implemented, use a narrowly scoped file/content URI with temporary read permission, not a broad FileProvider path or a change to updater permissions. Ensure compatibility with both distribution flavors. Do not require a Google account, email or messenger installation for basic recovery or diagnosis. Maintain the ability to inspect the report locally.

## 12. Server-side diagnostics and recovery (D8)

Keep the current OpenSSH/systemd/Python standard-library architecture and state format. Do not modify the enrollment protocol or add a server daemon or independent management protocol.

### 12.1. Read-only probe

A small documented standard-library Python probe is sufficient for RC3. It accepts an explicitly identified allocated loopback port (or safely resolves an approved device through existing CLI data), connects to `127.0.0.1`, and performs a SOCKS5 no-auth greeting within a total deadline. Distinguish TCP refusal/timeout/error, greeting EOF/timeout, invalid response and successful greeting. Passive listener absence is a separate observation; do not mislabel a TCP error as a proven missing listener. A greeting EOF under saturation does not prove transport failure.

Provide optional test-only CONNECT and payload checks against a controlled destination for end-to-end tests. Do not probe arbitrary public targets by default. `aap2ctl probe ID` is optional if the documented script is adequate. No continuous production polling or automatic restart follows from a single probe result.

### 12.2. Administrator-triggered reconnect

Document and validate a procedure on disposable Debian/OpenSSH test infrastructure to identify and terminate only the existing SSH connection of an approved device. Use current root-owned enrollment metadata, exact dedicated username/identity and live process/connection information. Revalidate ownership and PID identity immediately before any signal, and fail closed if ambiguous. Do not use a generic username-prefix kill, kill every SSH process, reuse account-revocation helpers indiscriminately, change authorized_keys, revoke an enrollment, or restart global sshd. A bare PID lookup followed by a signal is not a race-free automated implementation.

The procedure must cover the Debian 13 process layout and document compatibility limits for Debian 12. For a future automated `aap2ctl restart ID`, require a PID-reuse-safe mechanism (e.g. validated pidfd where supported), dedicated-account validation, refusal on ambiguity, and isolation tests showing no impact on ordinary SSH users or other AAP2 devices. This command is not a mandatory RC3 deliverable. Prefer the simpler documented recovery path if it is sufficient.

The implementation takes the narrow listener-owner route: `aap2ctl restart ID` is inspection only; `--confirm` validates the current approved account, unique UID and port, exact kernel listener inode and real OpenSSH session executable, then sends one SIGTERM through a revalidated pidfd. No listener or ambiguous ownership means refusal. This does not solve a session with no reverse listener; no username-wide fallback is provided. The disposable server fixture exercises two approved devices and an ordinary SSH login; the Android E2E fixture exercises recovery after a targeted server disconnect. Debian 12 compatibility is not claimed without a separate run. See `server/INSTALL.md` for operation and limitations.

Successful signal delivery is not successful recovery. Confirm the old connection ended, a new reverse listener appeared and the expected greeting/CONNECT/data probes pass. On the laboratory device, confirm a new generation and full available capacity after existing traffic is released. Do not claim that this procedure can recover a permanently stuck process or OS-level failure.

### 12.3. Remote diagnostic limits

Server probes and administrative SSH termination do not expose internal Android counters when no diagnostic channel is available. RC3 deliberately combines server-side checks independent of a working SOCKS endpoint, a safe reconnect procedure and a persistent local Android report. It does not provide remote retrieval of that report over a failed tunnel. Reconsider a separate management protocol only if field evidence justifies it, under a separate reviewed proposal.

## 13. Deterministic and end-to-end regression testing

Extend existing JVM tests, Android instrumentation, A1 real-SSH integration and server Python tests. Add focused tests in each implementation PR, before fixes where practical. Use barriers/latches, fake clocks and controlled I/O to force race windows instead of relying solely on long sleeps. Test actual socket behavior separately from mocked cancellation.

### 13.1. Targeted RC2 T4 (D10)

Before or alongside PR 1, run a bounded active-transfer investigation on the exact RC2 LAN setup. Reuse the existing T1–T3 baseline and inspect the available active-transfer RST script before relying on it. The local copy of that script is not yet confirmed.

Exercise abrupt client and destination disconnects during active upload/download, a peer that stops reading while the other direction terminates, and resulting half-close/backpressure. Observe whether all 64 slots return after the expected cleanup interval. If persistent degradation appears, collect the server listener, SSH/TCP state, available greetings, available relay capacity, Android process/thread/FD observations where accessible and existing logs before recovery. Then compare ordinary waiting, terminating only the test SSH connection and full app Disconnect/Connect.

Capture a deterministic regression case if possible. A failed reproduction does not block implementation of source-supported improvements. Do not use production devices or private infrastructure in checked-in test fixtures.

### 13.2. Required deterministic regression cases

| ID | Scenario | Required property |
| --- | --- | --- |
| R1 | Shutdown between accept and register | No orphan client or registry slot; accept loop exits |
| R2 | Shutdown between destination creation and TCP connect | Registered socket is cancelled/closed; no late attach |
| R3 | Simultaneous relay failures, repeated close | Single finalization, no duplicate accounting |
| R4 | Second relay task submission fails or never starts | Other direction closes; both task reservations settled |
| R5 | Real blocking write / unresponsive reader | Deadline requests closure; both sockets and workers terminate; slot returns |
| R6 | Non-cooperative DNS across reconnects | Process-wide budget holds; detached work accurately counted |
| R7 | DNS result after timeout/retirement | No late TCP connection, state publication or resource retention |
| R8 | Actual network change during SSH authentication | Old attempt cannot publish READY |
| R9 | STOP during TCP connect or authentication | No late reconnect or stale problem publication |
| R10 | STOP during reverse-forward registration | No late READY or surviving unauthorized attempt |
| R11 | Rapid Disconnect/Connect, service recreation | No overlapping SSH generations or stale traffic/status |
| R12 | Blackhole or non-cooperative SSH cleanup | Owned socket closes; lifecycle/UI remains responsive; no unbounded retry or resource growth |
| R13 | Old forwarded-channel creation races with new listener | Old channel cannot enter the new generation at port 11080 |
| R14 | Half-close through real OpenSSH/JSch | Remaining data direction behaves correctly; no truncation |
| R15 | Reset during connection/cleanup | No credential deletion until required retirement; failure is non-destructive |
| R16 | Consecutive auth failures across generations | Existing one normal retry then hourly policy is preserved |
| R17 | Log queue saturation, writer/rotation/disk failure | No unbounded memory/disk growth or transport interruption |
| R18 | Wall-clock/timezone change | Monotonic deadlines and durations unaffected |
| R19 | Trickle handshake, invalid handshake, early disconnect | Absolute negotiation bound and slot recovery |
| R20 | Client disconnect during DNS or TCP connect | Bounded cleanup, no stale result usage |
| R21 | Saturation, ordinary close and repeated worker handoff | Admission stays at 64; no starvation/deadlock; capacity returns |
| R22 | Unexpected accept failure | Supervisor receives failure; no busy-loop or false READY |
| R23 | Network duplicate/lost/available events during retry | Correct network epoch handling; security backoff not bypassed |
| R24 | SSH rekey, partial connect and late cancellation | Correct pin/auth, no deadlock or surviving old attempt |
| R25 | Signed update, Direct Boot and explicit STOP | Existing identity/profile/desired state preserved; no unintended reconnect |

Extend existing malformed SOCKS protocol, timeout, connection failure, independent relay and worker-rejection tests rather than discarding them. Include a fully idle connection beyond the half-close/write budgets, both half-close directions (including EOF followed by useful data in the opposite direction), read error, write error, failure of `shutdownOutput()`, shutdown with active relays, address fallback and the distinction between logical timeout and real worker exit.

### 13.3. Protocol and security regressions

Retain SOCKS5 IPv4, IPv6 (when supported by the test environment), domain-name CONNECT, Android-side DNS, sequential address fallback, correct reply codes, localhost/LAN access, public-destination access in appropriate controlled tests, large payload integrity and simultaneous bidirectional transfer. Do not require external sites for deterministic LAN tests.

Retain pinned host-key and algorithm verification, wrong-key rejection before authentication, missing Keystore key without regeneration, rejected authentication and the existing RC2 interrupted-userauth/late-cancellation integration tests. Verify reverse port is allocated correctly and loopback-only. Both flavors must retain intended permission, backup and updater behavior. Any test of real server account mutation belongs to a disposable server, not existing production infrastructure.

### 13.4. Physical LAN and transport tests

Use the established Debian 13 Incus VM and local TCP/HTTP echo targets. Primary device: Zebra TC21 (Android 11); second device: Seuic Cruise2 (Android 14). Keep private LAN addresses, enrollment IDs, credentials and production identifiers out of the public plan.

| Test | Workload |
| --- | --- |
| T1 | Greeting capacity and active relay capacity |
| T2 | At least the RC2 baseline of 100 ordinary-close cycles |
| T3 | At least the RC2 baseline of 300 RST cycles |
| T4 | Abort during active transfer |
| T5 | Slow reader / peer no longer reading, in both directions |
| T6 | Controlled SSH transport loss, including blackhole and actual network switch |
| T7 | Repeated full generation retirement/recreation, including partial setup failures |
| T8 | Repeat critical tests on the second Android model |

Greeting capacity means 64 simultaneous held successful greetings. Relay capacity means 64 simultaneous successful CONNECTs with verified payload transfer; excess demand must not crash or leak. Perform both after repeated reconnects and after stress cleanup. Allow the defined completion/timeout window after traffic stops before declaring a leak; distinguish intentional still-open connections from retained resources. Compare actual thread/FD/PSS observations with baseline and application diagnostics; document limitations of measurements on release-signed Android builds. No increasing trend from completed work or retired generations is acceptable. Measure JSch resources separately where the platform permits observation.

## 14. Randomized chaos and long-duration acceptance

### 14.1. Workload generator

Add a small Python standard-library test generator with bounded concurrency, controlled targets, a recorded seed and structured JSONL events. Avoid a general fault-injection DSL or new dependencies. Mix:

- Short/long TCP connections, incomplete or trickle greetings, malformed requests, greeting without CONNECT, CONNECT failures and DNS delays/failures where controllable.
- Normal uploads/downloads, full duplex, large payloads with integrity checks, idle sockets and bursts at/over the 64-slot limit.
- Normal close, half-close in either direction, abortive TCP RST, closure during negotiation/CONNECT/transfer, slow sender/reader, stopped reader and variable delays.
- Controlled loss of network/SSH and termination of the identified test device's session, with repeated reconnects.

Record seed, configuration, selected operation parameters/IDs, actual operation ordering and relative timestamps, failures, transport status, Android snapshot if available and residual capacities. Replaying a seed reproduces choices, not necessarily OS scheduling or concurrent races. Preserve a minimal reproducible deterministic case when one can be extracted. The harness must not silently reset a degraded transport before evidence is captured.

Initial checked-in harness: `scripts/rc3-chaos.py` (see [RC3 lab procedure](RC3_LAB_TESTING.md)). It runs synthetic traffic against an explicit private IPv4 target, with a bounded 96-handler target and up to 64 client workers, seeded choices generated before scheduling, JSONL events, integrity-checked echo/idle traffic, malformed/incomplete negotiation, greeting-only close/RST and confirmed partial-upload/download resets. Baseline and post-workload capacity checks hold 64 greetings and 64 active CONNECT relays separately and check rejection of the 65th greeting. CI runs 320 mixed operations after a real targeted reconnect. This is a smoke test, not the physical T2/T3 baseline or duration acceptance. The tool does not automatically restart the device, run arbitrary destinations or reproduce all T1–T8 scenarios.

R14 is an independent acceptance gate. Source inspection of pinned JSch 2.28.8 shows `ChannelForwardedTCPIP.run()` sends EOF and then disconnects on local EOF, while `Channel.eof_remote()` calls `IO.out_close()` (normal socket stream close can close both TCP directions). These are concrete risks to full half-close even with correct SOCKS relay semantics. The real SSH CI fixture runs both directions and checks client-side data and target-side evidence. The observation may emit a warning rather than failing unrelated CI; the recorded R14 result must be reviewed separately and a failure is not acceptance. No library replacement, reflection or dependency fork is introduced by this test PR. If confirmed, resolve the incompatibility or agree a revised requirement explicitly before candidate readiness.

Recorded result: PR #53 Android E2E passed 320 mixed operations and recovered both 64-slot capacities, but failed R14 in both directions. See the [lab evidence and proposed dependency follow-up](RC3_LAB_TESTING.md#confirmed-emulator-result-and-unresolved-r14-gate). R14 is open; do not infer candidate readiness from green CI. Additional repeated reconnect tests do not waive this gate.

### 14.2. Failure evidence and recovery

On persistent degradation, observe the reverse listener and SSH/TCP state; perform a bounded greeting probe; record greeting and relay capacities after the expected cleanup interval; collect Android resource snapshots, logs and retiring-generation information. Document the state before invoking recovery if operationally possible.

Then test, in order, ordinary waiting, server-side termination of the specific SSH session, and full Android Disconnect/Connect if necessary. Record actual recovery outcome at each boundary, including whether a new generation was created. Do not label transient transport failures, expected saturation or intentional test interruptions as permanent leaks. Do not destroy a reproducible failure state unnecessarily.

### 14.3. Acceptance durations and power management

Initial test targets: 15–30 minute smoke run; at least two hours of mixed automated load; 24-hour unattended soak; several days of field-like use before stable publication. These are proposed minimum observation windows, not proof of months-long reliability.

Separate transport stress (controlled stable LAN, screen kept awake if necessary) from unattended/power-management acceptance (normal screen timeout, screen off, ordinary device settings). Restore and verify temporary Android power/screen settings after stress tests according to the lab handoff. Test Wi-Fi loss/restoration, sleep/wake, reboot, charging state and OEM behavior on both physical models. Preserve the optional battery-settings shortcut; no mandatory exemption, permanent WifiLock/WakeLock or always-on screen. If Doze causes outages, report measured recovery separately from SOCKS resource defects. An awake 24-hour stress run does not satisfy the unattended gate.

## 15. Real browser workload

After deterministic and mixed LAN testing, exercise an actual browser through the test proxy. Include many tabs, simultaneous site requests, HTTP keepalive, HTTP/2 over SOCKS, long-lived WebSockets, audio/video streaming, idle periods, abrupt browser exit, client gateway restart, client sleep/wake and temporary network delays. Prefer controlled local test services first and ordinary field-like usage second. No requirement to reproduce private production browsing history. Record layer-specific failures and recovery behavior, not merely whether the browser eventually loaded a page.

## 16. Performance and resource acceptance

Compare RC2 and RC3 on the same LAN path, physical device, target service and comparable workload/settings. Record single-stream and parallel throughput, greeting and CONNECT latency, CPU usage, PSS, thread/FD counts, resource reclamation time and reconnect time. Include saturation, steady idle and repeated reconnect observations. Record baseline and candidate version/source, test parameters and sample sizes. Separate induced outages from spontaneous failures.

Keep relay buffers, SSH window settings and other throughput tuning unchanged unless measurements show a reason to change them. Investigate material regressions before candidate publication; set any quantitative acceptance tolerances in the test PR based on observed baseline variability rather than inventing performance promises. No workaround that increases limits to conceal leakage is acceptable.

## 17. Implementation order and PR boundaries (D1)

Every change must have its own review and applicable tests. The final chaos-testing stage is not the first test of earlier work. Keep commits, source comments, documentation and PR descriptions in English.

| PR | Scope and required gate |
| --- | --- |
| PR 0 — Reviewed plan | Documentation-only PR with this agreed plan, no private infrastructure data, no implementation or release changes. |
| PR 1 — SOCKS connection ownership | Registry admission, socket ownership, task accounting, idempotent close, shutdown synchronization and termination verification. Deterministic resource/race tests. Keep SSH lifecycle unchanged. |
| PR 2 — Relay termination and deadlines | Independent worker completion without `Future.get()`, true EOF vs fatal errors, half-close/write deadlines, global bounded DNS, absolute negotiation deadline, bounded workers/scanner. Regression tests including saturation and active-transfer failures. |
| PR 3 — SSH cancellation and generations | Owned SSH socket, single supervisor, generation and process-wide exclusion, late-channel fencing, network handling, asynchronous teardown, STOP/RESET ordering, retry policy and generation-aware state. Real-SSH tests for cancellation, rekey, forwarding, stale work and half-close. Enable per-attempt SOCKS replacement only after cleanup prerequisites are proven. |
| PR 4 — Persistent diagnostics | Consolidate event API, coherent snapshots, bounded rotating log, Details/Show log/Copy diagnostics, privacy and fault tests. Minimal diagnostic hooks already exist in earlier PRs. |
| PR 5 — End-to-end regression and chaos | Checked-in reproducible LAN workload and results format, T1–T8, server probe and documented recovery, field-like acceptance procedure. Optional CLI only if justified. |
| PR 6 — Candidate preparation | Final review, relevant CI results, release notes, version metadata, local release-signed build and physical gates; separate publication decision. |

Split or combine adjacent PRs if necessary to keep each intermediate state safe and reviewable. In particular, PR 1 may introduce task-accounting hooks without enabling the new relay behavior until PR 2; it must not claim that existing unbounded waits have already been fixed. Do not introduce temporary unsafe behavior to satisfy a PR boundary. If an implementation detail invalidates an agreed invariant, stop and bring the evidence to review rather than silently expanding scope.

## 18. Release gates and version policy

Read current `AGENTS.md`, `README.md`, `docs/RELEASE_POLICY.md`, `docs/CODE_REVIEW_DECISIONS_2026-11.md`, `docs/A1_LOCAL_MAKE.md`, `docs/P0_RELEASE_SIGNING.md`, `docs/FDROID.md` and `server/INSTALL.md` before the applicable work. Recheck current master, PRs, relevant CI workflows, release notes, releases and tags. The review dated 2026-11-29 confirmed GitHub Latest `v2.0.6`, most recent returned published RC `v2.1.0-rc1` and RC2 source metadata `20902`; exact tag queries for RC2/RC3 returned 404, but the complete tag inventory was not obtained. Do not infer publication or version availability from source metadata alone.

### 18.1. Ready for physical candidate testing

Required implementation and automated evidence:

- Existing enrollment, identity, host pin, backup policy and Direct Boot behavior are preserved by design and applicable automated checks.
- The 64-slot registry, real worker completion, bounded DNS, deadlines and teardown are covered by deterministic and applicable integration tests; no unbounded generation overlap or false CLOSED state.
- Stalled I/O in one SOCKS connection is reclaimed without blocking unrelated connections; normal half-close and fully open idle connections remain supported, including verified reverse-forward semantics.
- STOP/RESET, delayed callbacks, actual network transitions and security retries are correctly serialized and tested.
- Diagnostic timestamps, counters, retained-resource reporting and bounded journal are reliable under expected failures; persistent/exportable data contains no secrets or traffic history.
- Both build flavors pass applicable required checks; all unavailable or failing CI checks are explicitly investigated and documented.

### 18.2. Before public RC3 publication

Follow the repository's current Makefile and release scripts. Proposed metadata is `versionName=2.1.0-rc3`, `versionCode=20903`; verify actual published APK codes, tag availability, local archive provenance and signing continuity before committing release metadata. Do not reuse an existing version/tag or overwrite a candidate archive. The maintainer builds and signs locally using the original key; CI debug APKs and disposable local builds must not be used as public candidates or inadvertently installed on enrolled devices.

Run applicable CI, inspect the signed candidate's exact source/manifest/package/version/certificate/hash, perform the required physical tests on spare devices, document known limitations and test outcomes, and obtain explicit publication authorization. At minimum, verify local RC2-to-RC3 signed in-place upgrade, existing enrollment/key and desired-state preservation, actual SSH/SOCKS recovery, capacity and active relay, network interruption and reboot behavior. Test the essential Direct Boot path before first unlock on both physical devices where practicable; record any unavailable test rather than marking it passed. RC3 is published only as a GitHub Pre-release, never Latest. Verify publication by exact tag and asset bytes according to the release policy.

### 18.3. Stable publication is a separate decision

The repository's stable gates remain authoritative. In addition to the RC2 upgrade path, test a signed in-place upgrade from the previous published stable (reviewed snapshot: `v2.0.6`) on an appropriate spare device, without uninstall, data clearing or forced downgrade. Test desired-running true and false, existing identity continuity, approval/forward port and real connectivity. Complete relevant unattended and field-like acceptance and document limitations; do not promote an unverified build merely to enable the ordinary updater. The stable cycle's reserved code is 21000, subject to current release checks. GitHub and F-Droid publication remain independent; both source flavors retain their agreed behavior and signer compatibility must not be assumed across distributors.

## 19. Deployment and operational boundaries

Use the following sequence, subject to separate release authorization:

1. Local Zebra TC21 on LAN with signed in-place upgrade and deterministic checks.
2. Local Seuic Cruise2 on LAN with critical regression and upgrade checks.
3. Mixed workload, repeated reconnect and long-duration LAN tests.
4. Controlled network failures, screen-off and Direct Boot acceptance.
5. External **test** server and field-like use on an accessible spare device.
6. Review evidence, known limitations and recovery procedures.
7. Only after a separate maintainer decision consider any Japanese production device update.

Do not touch the production tunnel, reset its enrollment, delete application data, uninstall, revoke the server registration or request a new enrollment as part of RC3 testing. Keep lab and production infrastructure separate. No mandatory Google account or other third-party service. Do not plan on a normal Android downgrade restoring a failed candidate: a lower versionCode may be rejected, and destructive downgrade is unacceptable. Plan a corrected build with a higher versionCode as necessary, preserving signer and existing enrollment.

## 20. Expected result and explicit limitations

RC3 should improve containment and diagnosability even if the original incident cannot be reproduced:

- Recoverable SSH loss retires the associated SOCKS state rather than carrying it into the next attempt. Resource ownership is explicit; timed-out but still-running work remains bounded and observable.
- Connection failures are localized wherever possible; normal idle connections remain usable, and genuine fatal errors no longer masquerade as normal EOF.
- Operators can distinguish listener/SSH state, internal slot use, stalled writes, detached DNS, retiring resources and actual external probe outcomes. The bounded log survives process restart and allows later investigation of rare incidents.
- Server-side reconnect can restore a recoverable generation without a nontechnical user operating the phone. It cannot guarantee recovery from an indefinitely stuck cleanup, a permanently exhausted system resolver or OS/vendor restrictions.

Do not call the Japanese incident fixed until the corresponding evidence exists. Do not claim that a returned disconnect, a healthy local snapshot, a passing greeting or a finite soak run proves all layers of availability or indefinite future reliability. If JSch end-to-end half-close, shutdown quiescence, late-channel exclusion or another mandatory gate cannot be established, document the blocker and obtain a reviewed design decision before candidate acceptance.

## Appendix A. Approved review decisions

All ten decisions were accepted by the maintainer on 2026-11-29, without additional comments.

| ID | Agreed decision | Normative location |
| --- | --- | --- |
| D1 | Correct SOCKS ownership and cleanup before enabling transport generations | Sections 4, 6, 17 |
| D2 | Own the physical SSH TCP socket using JSch's public socket factory | Section 5 |
| D3 | Replace separate semaphore accounting with registry-based admission | Section 6 |
| D4 | Remove `responsePump.get()`; finalize only after independent workers exit | Section 6 |
| D5 | Globally bound resolver work; retain the platform resolver initially | Section 7 |
| D6 | No overlapping SSH generations; explicitly handle stuck cleanup | Sections 4, 5 |
| D7 | Asynchronous teardown with correct STOP/RESET/Connect ordering | Section 9 |
| D8 | Limit mandatory server work to probe and safe documented recovery | Section 12 |
| D9 | Simplify persistent diagnostics and prioritize compact copyable reports | Sections 10, 11 |
| D10 | Run a targeted active-transfer T4 investigation on RC2 | Section 13 |

## Appendix B. Source references and review status

- [Reviewed AAP2 master](https://github.com/burbilog/android-as-proxy-2/tree/30f2c65bd90a1372c9faaefb37cd5b00e6f1fbd7) and [RC2 comparison](https://github.com/burbilog/android-as-proxy-2/compare/cddb7c2d185c1b86540b1812d01b6762b13a534f...30f2c65bd90a1372c9faaefb37cd5b00e6f1fbd7).
- [PR #40](https://github.com/burbilog/android-as-proxy-2/pull/40) — RC2 reliability changes; [PR #30](https://github.com/burbilog/android-as-proxy-2/pull/30) — check remaining overlap before unrelated maintenance work.
- [November code-review decisions](CODE_REVIEW_DECISIONS_2026-11.md), [release policy](RELEASE_POLICY.md), [local build/release workflow](A1_LOCAL_MAKE.md), [Direct Boot notes](P0_DIRECT_BOOT.md), [server installation](../server/INSTALL.md).
- Pinned JSch upstream sources linked in Section 5; Android [Direct Boot](https://developer.android.com/privacy-and-security/direct-boot), [`DnsResolver`](https://developer.android.com/reference/android/net/DnsResolver), and [`SystemClock`](https://developer.android.com/reference/android/os/SystemClock) API references.
- Investigation baseline: maintainer-supplied Development Handoff and RC3 draft dated 2026-11-28. Field/lab observations are reported results, not newly executed tests. Private lab configuration stays in the local handoff.

Static review covered the main Android transport, lifecycle, identity/profile and relevant JSch code; server CLI and CI review were not exhaustive. No new tests, builds, physical checks or publication were performed to produce this plan. Revalidate source state and relevant supporting documentation at the start of each PR. This file is a plan for future reviewed implementation, not evidence that any proposed behavior already exists.
