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

## Recorded evidence and candidate order

Stage 1 passed at commit `a26393dcb906f1c6fc8a796a97aea2b27f633c74`
([CI run 46308140893](https://github.com/burbilog/android-as-proxy-2/actions/runs/46308140893)).
Stock SSHJ passed ordinary echo and both EOF orders at client and target.
JSch passed echo and client-first in this direct JVM fixture but failed
target-first (target EOF before request data). This does not contradict
the two failures in the separate Android/SOCKS R14 test. Stage 1 alone
does not establish Android compatibility or bounded cleanup.

Stage 2 initial fixture adds SSHJ only to the instrumentation classpath,
reuses a real approved P-256 Android Keystore key after A1 enrollment,
checks a wrong and correct host pin, then attempts public-key auth with
the existing non-exportable private key handle. The test disables forced
BC registration within its disposable process and restricts negotiation
to a modern P-256/AES-CTR/HMAC-SHA256 suite for this fixture; it is not a
final production algorithm policy. It does not replace enrollment or
exercise SSHJ Direct Boot yet. Await actual Android CI results.

Compare both stock socket forwarding and direct ConnectListener in
subsequent stages. Direct admission must reserve a slot before confirm,
reject excess requests and late channels, preserve directional EOF,
and bound actual library threads and buffers under bursts of 128, 256
and 512 attempts while 64 established connections remain usable.

Maintainer-approved candidate order:
1. Qualify SSHJ without patching upstream.
2. If unsuitable, discuss a narrowly scoped JSch half-close correction
   with upstream before committing to a dependency fork. Prefer an
   accepted upstream release; do not assume review/merge/release dates.
3. Evaluate ConnectBot cbssh maturity and actual compatibility.
4. Native libssh/libssh2 or Go only if justified by evidence.

JSch upstream evidence (reviewed 2026-11-30): external PRs #1108 and
#1145 were merged after approximately two months and one month,
respectively. #1190 and #1178 remain open after more than a month.
Issue #1133 explicitly disclosed LLM-assisted, human-verified analysis;
a contributor provided a fix in #1134, released in 2.28.8. In #1201,
#1190 and #1234 a contributor explicitly requested disclosure of LLM
use and model names. #1234 disclosed model-written changes and remains
open; #1178 explicitly says generated with Claude Code and remains open.
This supports honest disclosure and reproducible tests, but does not
establish that upstream accepts model-authored patches. Ask maintainers
about acceptance and preferred scope before submitting one. No upstream
issue, PR, or fork is created by this experiment.

cbssh is an actively developed Kotlin library (0.6.9 released
2026-11-12); its 0.x version is not by itself evidence of unreliability,
nor does recent activity establish long-term forwarding maturity.
Check actual release history, adopters, API stability, resource limits,
Keystore and reverse forwarding before choosing it.

## Stage 2 and direct-channel results (2026-11-30)

[Android CI 46309467972](https://github.com/burbilog/android-as-proxy-2/actions/runs/46309467972) passed the real A1 enrollment test including SSHJ pin rejection and authentication with the already-approved, non-exportable Android 11 P-256 key. The later foreground service/Direct Boot checks still use JSch. This is an Android compatibility result for the restricted fixture suite, not SSHJ Direct Boot, SFTP, API 24 or production algorithm acceptance.

[Direct channel CI 46309884588](https://github.com/burbilog/android-as-proxy-2/actions/runs/46309884588) passed echo and both EOF orders with the public ConnectListener. Saturation failed: OpenSSH logged `channel_input_open_failure: parse msg/lang: incomplete message`, then disconnected the entire SSH transport with `Invalid open failure message`. The released and current master SSHJ ConnectionImpl.sendOpenFailure omit the final language-tag string required by [RFC 4254 section 5.1](https://datatracker.ietf.org/doc/html/rfc4254#section-5.1). This is a real library defect, not a measured thread limit.

The next diagnostic run repeats a single stock rejection as a negative control and uses an independent connection with an explicit RFC-compliant rejection packet sent through the public Transport API. The latter isolates the missing field without altering the dependency. Its passing result would NOT qualify stock SSHJ, nor authorize a permanent protocol workaround. The 128/256/512 attempt tests and sampled thread peaks remain necessary. Stock SSHJ rejection is an unresolved gate; unexpected negative-control results fail the run. Prefer an upstream correction before production adoption. No external report or patch has been submitted.

[CI 46313035889](https://github.com/burbilog/android-as-proxy-2/actions/runs/46313035889) reproduced the stock rejection defect with one extra channel, and passed the explicit RFC-compliant rejection control: 896/896 excess attempts rejected across bursts of 128, 256 and 512, all 64 held channels verified afterward, then 64/64 capacity recovered. 131 accepted channels and 131 verified handlers, peak callbacks 11, sampled peak opener threads 4 and sampled peak total JVM threads 76. Sampling does not prove a hard opener cap. The stock rejection gate remains failed.

## Physical transport abort experiment

Run three generations against the disposable OpenSSH fixture. Use an owned physical socket allocated before connect via the public SocketFactory. Hold 16 direct channels, including one stopped TCP reader. Require actual SSH remote-window exhaustion (zero window, stack in Window.Remote.awaitExpansion, no byte progress for 250 ms), plus a successful sibling-channel probe. Close the physical socket without calling SSHJ disconnect or interrupting workers. Observe actual thread exit for 3 seconds. If necessary, interrupt only fixture-owned workers and require actual worker, opener and captured library-thread exit within a further 5 seconds, no registered old channels, all old TCP peers EOF/reset, and a returning library close. Reconnect with a new client on the same port only after retirement. Report raw-only and escalated outcomes separately. The fixture uses a 60-second library window timeout to distinguish prompt cancellation from ordinary timeout. It does not use the rejection workaround, implement a production supervisor, inject a real blackhole or establish an absolute bound on all possible library threads. A successful escalated outcome does not establish that socket close alone is sufficient. CI pending.

[CI 46313911109](https://github.com/burbilog/android-as-proxy-2/actions/runs/46313911109) reproduced a sustained zero remote-window writer with a working sibling channel in all three generations. Closing the owned physical socket alone did not retire the captured threads within 3 seconds in any cycle: SSHJ reader BLOCKED, writer in Window.Remote.awaitExpansion, sibling readers WAITING. Interrupting the fixture-owned workers after socket close completed retirement in all three cycles, removed all old channel IDs and closed 48/48 old peers. This is a tested cancellation recipe for this workload, not a proof of arbitrary SSHJ teardown or Android behavior. A production direct adapter must own and cancel its own workers without interrupting shared executors or library threads.

## Real TCP blackhole and rekey experiment

A separate JVM opens a strictly pinned SSH connection using an owned socket with a small send buffer, verifies three explicit rekeys and echo payloads on the same forwarded channel, and holds a second channel ready to write. The disposable CI shell installs temporary IPv4 OUTPUT DROP rules for only the actual loopback SSH 4-tuple in both directions; the EXIT trap removes the exact rules and logs their counters. No existing service or device is targeted. Require a sustained physical socket write stall, no inbound receive progress, and a pending explicit rekey while the connection still reports connected. A test-only 3-second progress observation then closes the physical socket and interrupts owned tasks, checks actual captured thread exit, channel retirement and returning close. No socket read timeout, library timeout 60 seconds. This is deliberately not a general READY-state watchdog or an idle-connection keepalive test; the outstanding rekey and stalled write arm the observation. The healthy control exercises a held channel across rekeys; the fault control must not claim success merely from an exception or elapsed time. CI pending.

[CI 46314731619](https://github.com/burbilog/android-as-proxy-2/actions/runs/46314731619) passed three healthy rekeys on one echo channel, actual bidirectional TCP DROP (nonzero counters), sustained physical write stall and pending rekey with no receive progress. The fixture detected the fault after 3015 ms, closed the owned socket, interrupted owned tasks, verified captured thread exit, empty old channel IDs and returned close. This is not a production timeout, idle keepalive or proof of automatic reconnect after a persistent network fault.

## Android direct SOCKS integration (stacked experiment)

The existing SOCKS parser, resolver, registry, scanner and relay code are reused through a small ClientEndpoint abstraction. The default TCP entry path is retained; the experimental direct entry reserves the same slot before confirmation and does not open a listener. SSHJ remains androidTest-only. Before the normal A1 JSch foreground service starts, use the approved existing Keystore key and pinned SSHJ connection to register the assigned reverse port, reach it from the emulator via 10.0.2.2, and run actual SOCKS5 greeting/CONNECT through to an Android loopback target. Verify numeric and domain-name CONNECT, both half-close orders with data checks at both ends, two rounds each of 64 greeting and 64 payload-verified relay connections, excess rejection, registry invariants and return of all slots, task/peer counts and channel IDs. The test uses the isolated explicit rejection control; stock rejection is still broken. The normal service must subsequently resume the same assigned port with JSch and pass existing A1 regressions. Run existing SOCKS JVM unit tests as well.

Important limitations: this is a healthy-transport functional integration, not the production direct-channel lifecycle. The temporary endpoint serializes confirm/close and can block the scanner on channel close. Existing socket-based cleanup is not adequate for a channel stalled in a library call; do not ship this adapter. The next design must separately cancel owned workers and close physical transport independent of any channel lock, account for failed/partial confirm, verify actual channel retirement before releasing slots, and bound pre-admission opener threads. Direct Boot, enrollment via SSHJ, Android blackhole/rekey and physical devices remain unqualified. No production transport replacement, dependency or release is approved. CI pending.

### Initial Android run and fixture isolation

[CI 46368396447](https://github.com/burbilog/android-as-proxy-2/actions/runs/46368396447) compiled the Android and instrumentation APKs and passed JVM unit tests. The direct SOCKS instrumentation reached its final exact-count assertion with 260 completed connections instead of 258; preceding half-close, capacity, payload, registry and termination assertions had returned. The host shell concurrently performed its regular HTTP check and administrative greeting probe on the same reverse port, with both succeeding before the instrumentation failed. Those probes were not fenced from the temporary SSHJ listener. This explains the observed two additional connections; the original run is not a passing gate or proof of JSch service readiness. The correction publishes a fresh app-side marker only after SSHJ verification/close and the subsequent JSch service reaches CONNECTED. The host waits for that marker before its own HTTP/probe checks. Exact 258 completed and 4 rejected assertions remain unchanged; rerun required. Independent JVM run 46368396525 succeeded.

### Single-channel cancellation isolation

The next JVM test keeps a healthy echo channel open while a second channel reaches sustained zero SSH remote window. Interrupt only the stalled channel's own writer, wait for actual worker exit, and invoke channel.close on a separate non-interrupted task with a five-second observation bound. Do not drain or close the stopped remote TCP peer before confirming channel retirement. Require removal from SSHJ's registry, an unchanged physical transport, payload verification on the existing sibling and a new channel, and actual final worker/channel retirement. A timeout is a failure, not permission to release the slot; cleanup on test failure closes only the disposable transport. This tests one cancellation recipe, not all scanner/relay races or strict bounds for library-owned threads. No raw rejection workaround is used. CI pending.

## Inline opener experiment

SSHJ 0.41.2 RemotePortForwarder.handleOpen constructs a channel and calls the protected AbstractForwardedChannelOpener.callListener, whose stock implementation starts a new Thread per incoming open request. A public Connection.attach(ForwardedChannelOpener) allows registering a RemotePortForwarder subclass before bind, and the protected hook can dispatch inline on the reader without altering the library binary. The new fixture compares that hook with stock dispatch using the existing 64-held-channel and 896 excess-attempt workload. Each callback checks actual reader-thread identity and stack; the admitted path queues a bounded owned worker, while the diagnostic compliant rejection packet is written inline. Require all 1027 callbacks on one reader, peak callback concurrency one, no sampled chanopener threads, both half-close orders and 64/64 recovery. This is not a proof of bounded memory or safe production dispatch: constructing a channel precedes admission, inline rejection can block the sole reader on a transport write or rekey, and stock bind has a reply-to-registration race. Unknown-forward rejection still uses the broken stock API. Test blackhole/rekey with concurrent excess opens and registration fencing before considering the approach; never run blocking confirm, close or destination I/O inline. A failure must not silently drop an open request. No patch, production dependency or external upstream contribution is approved. CI pending.

### First single-channel cancellation result

[CI 46370804836](https://github.com/burbilog/android-as-proxy-2/actions/runs/46370804836) passed the previous direct overload and whole-transport abort tests but failed the single-channel cancellation gate at the five-second FutureTask.get for channel.close, after the writer had exited. The precise cause is not established. AbstractChannel.close waits on an Event backed by a Condition using the same openCloseLock, so the wait releases that lock; do not infer deadlock solely from the surrounding lock scope. The diagnostic repeat captures closer/reader/worker stacks, probes the existing sibling while close is pending, then closes the stopped remote peer and observes whether close returns. The timeout is retained as a measured limitation, not silently waived: the isolated channel remains registered until the stopped peer drains. Observe mode must then verify peer-close releases the channel and that the sibling, fresh channel and transport remain usable. It reports the dependency instead of treating the expected timeout itself as a suite failure. The separate escalation mode must pass without releasing the stopped peer.

### Follow-up evidence and gates

[CI 46371395116](https://github.com/burbilog/android-as-proxy-2/actions/runs/46371395116) passed inline admission (1027 callbacks on one reader, zero sampled chanopener threads), explicit rejection overload, whole-transport abort and packet-loss/rekey. It failed single-channel close again. The closer waited in Promise/Condition, the SSH reader was reading the socket, and the existing sibling exchanged data. Closing the stopped remote TCP peer immediately released the pending close. OpenSSH portable V_9_9_P2 nchan.c (chan_rcvd_oclose, chan_obuf_empty, chan_is_dead) corroborates the remote output-drain explanation; this is not evidence of the previously suspected openCloseLock deadlock. A close-pending channel still owns resources and must not be forgotten or its slot reused prematurely. No server timeout or production policy is changed.

Observe mode records whether close depends on remote peer drain, then verifies cleanup after the peer is released. A separate escalate mode verifies the recovery path without releasing the stopped peer: check the pending channel remains registered and the sibling works, close the physical socket, interrupt and join owned workers and the closer, require no old channels or captured reader/worker survivors, then authenticate and register a fresh forward on the same port and verify payload. This is an explicit generation-wide disruption, not successful isolated close. The five-second close budget is for this fixture, not an adopted production threshold. No production slot is released by this experiment.

The paced rekey stress has now passed three independent JVM processes: 50 explicit rekeys spaced 100 ms apart while 1024 4 KiB echo exchanges run with 5 ms spacing, plus before/after payload checks and retirement. This is not proof of automatic rekey reliability. The separate packet-drop test's previous run failed in its unpaced 3-rekey/64-echo healthy preflight before DROP installation; that was not blackhole evidence. The preflight is now paced identically and remains a strict gate.

### Android fixture recheck

[CI 46370804938](https://github.com/burbilog/android-as-proxy-2/actions/runs/46370804938) passed the direct Android SOCKS fixture (exact 258 completed and 4 rejected assertions precede the foreground-tunnel-ready marker), the subsequent JSch HTTP/probe, signed in-place update and targeted reconnect. The full Android job nevertheless failed later in the pre-existing JSch chaos capacity test: 320 mixed operations passed, baseline capacity and recovered greeting capacity passed, but the final relay-capacity setup took about 20.6 seconds and the 65th greeting was admitted. The synthetic target logs show idle TimeoutError at approximately 50.27 s, before the capacity error at 50.63 s; its fixed 20-second read timeout can close early held relays during slow sequential setup. This supports a fixture expiry explanation rather than proving a registry admission defect. Do not treat the full job as green. The revised harness establishes 64 sockets with a bounded 16-worker pool, checks all held sockets for EOF/unsolicited bytes before and after the extra attempt, and verifies payload again on each held relay after rejection. The target timeout and SOCKS limit are unchanged. Unit tests cover EOF and unsolicited data on held sockets. A full rerun is required; no JSch production behavior is changed.

### Latest qualification rerun (2026-11-30)

[Android CI 46387642257](https://github.com/burbilog/android-as-proxy-2/actions/runs/46387642257) completed successfully. The emulator exercised enrollment, pinned host key, SFTP approval, SSH reverse forwarding, SOCKS5 HTTP, real admin probe, signed in-place APK update preserving Keystore/pin/connection, update suppression after explicit Disconnect, cold reboot before first unlock, and server-side revoke. The RC3 mixed workload completed 320 operations with zero failures and recovered 64/64 greeting and relay capacity; three explicit reconnect cycles each closed all 16 old clients and recovered full capacity. Do not overstate the half-close result: the real-SSH half-close probe emitted a warning and was not a passing gate. Both client-first and target-first probes returned errors (client-first short read; target-first transport not connected); the controlled target later logged client-first payload verification, but this does not prove the client observed the response. The Android workflow was green because this probe is explicitly non-gating. Half-close remains an open reliability issue and needs an isolated, correctly synchronized reproduction before changing relay code.

[JVM CI 46387642181](https://github.com/burbilog/android-as-proxy-2/actions/runs/46387642181) completed successfully. Stage 1 passed for JSch and SSHJ. The stock SSHJ malformed CHANNEL_OPEN_FAILURE remains a known protocol failure against OpenSSH; the explicitly encoded compliant response passes only as a diagnostic control and is not a production workaround. Inline admission passed 512 rejected attempts with 0 sampled opener threads. Three physical transport abort cycles passed. The isolated close observation confirmed that a channel close waits for peer drain while a sibling remains usable; after the peer is closed, close returns and a new channel works on the still-connected transport. Separately, without releasing the stopped peer, whole-generation escalation exited all owned tasks, left zero registered old channels, and a fresh authenticated generation restored payload on the same reverse port.

The paced rekey stress passed three independent JVM processes: 50 explicit rekeys spaced 100 ms apart while 1024 4 KiB echo exchanges run with 5 ms spacing, plus before/after payload checks and retirement. The real packet-drop test also passed: the harness observed unchanged receive progress, a blocked write and pending rekey after 3016 ms, then closed the physical transport and verified all threads exited, channel registry reached zero and close returned. This validates the bounded transport-retirement experiment on this OpenSSH/JVM fixture; it does not validate Android/JSch half-close or authorize production migration to SSHJ.

No production SSH library, transport, server policy, or release decision has changed. PR remains an experiment; the stock rejection protocol and real-SSH half-close warning are unresolved.

## Requalification after blackhole preflight pacing (2026-11-30)

[Android CI 46396412621](https://github.com/burbilog/android-as-proxy-2/actions/runs/46396412621) completed successfully on the disposable Android 11 / API 30 emulator. It exercised the approved existing P-256 Keystore identity with SSHJ, strict host-pin rejection, the direct SSHJ-to-SOCKS fixture (both half-close orders, numeric/domain CONNECT, two rounds of 64 greeting and 64 payload-verified relays, excess rejection and full registry recovery), then started the normal JSch foreground service and passed the A1 HTTP/admin probe, signed in-place update, explicit Disconnect/Connect, cold reboot before first unlock, and server revoke. The existing RC3 workload completed 320 mixed operations and three reconnect cycles with full 64/64 greeting/relay recovery. This is an Android 11 emulator result only: not Android 14, API 24 floor, physical TC21/Cruise2, Direct Boot with SSHJ, or unattended soak.

Do not count the Android job as passing R14. Its non-gating real-JSch half-close observation failed both client checks: client-first returned a short read (0/4096); target-first reported that the transport endpoint was not connected. The controlled target later recorded client-first payload receipt, but the client did not receive the required response. The test therefore does not prove bidirectional half-close through the production JSch transport.

[JVM qualification CI 46396412644](https://github.com/burbilog/android-as-proxy-2/actions/runs/46396412644) passed after correcting the blackhole preflight to pace all explicit rekeys by 100 ms, matching the independent healthy stress. The previous unpaced three-rekey preflight could fail during the healthy echo control before DROP rules were installed; that failure was not blackhole evidence.

The passing JVM run established:
- Real OpenSSH stage 1: SSHJ passed echo and both half-close orders with payload verification at both ends. The current stricter JSch fixture observed client-first failure at the client and target-first failure at the target.
- Stock SSHJ 0.41.2 rejection remains a reproduced protocol failure. The explicit RFC-compliant packet control passed, but is diagnostic only and is not an approved production workaround.
- Inline opener: 1027 callbacks on one SSH reader, peak callback concurrency one, zero sampled `chanopener` threads; 896 excess attempts rejected and all 64 held channels remained usable. Sampling does not prove a hard cap, and inline rejection can block the reader.
- Three physical-transport abort cycles: closing the socket alone did not retire all tasks within the three-second observation; interrupting only fixture-owned workers then retired all old tasks, closed 48/48 old peers and removed all old channels.
- Single-channel cancellation still depends on remote peer output drain. The pending close returned after peer close while the sibling and a new channel remained usable. Separate whole-generation escalation succeeded without releasing the stopped peer: old tasks exited, old channel registry emptied, and a fresh authenticated generation restored the same reverse port.
- Three independent healthy stress processes each completed 50 explicit rekeys with 1024 payload exchanges and verified retirement.
- The real bidirectional TCP DROP test passed: after a proven blocked physical write and pending rekey, receive progress remained unchanged for about 3 seconds; closing the physical socket and interrupting owned tasks retired all captured threads, removed all channels and allowed close to return.

### JSch half-close source finding

The real-OpenSSH failures are consistent with the pinned JSch 2.28.8 source, not merely a SOCKS relay timeout. In `ChannelForwardedTCPIP.run()`, local socket EOF causes JSch to send SSH channel EOF, leave the read loop, and then unconditionally call `disconnect()`; that closes the forwarded channel before the peer's response can complete. In the opposite direction, `Channel.eof_remote()` calls `IO.out_close()`, which closes the forwarded socket's output stream; Java socket stream closure closes the associated socket, so the other TCP direction cannot continue independently. This is a source-level explanation for the observed client-first response loss and target-first request loss. A narrowly scoped JSch correction needs its own regression test and upstream discussion; no patch or fork is included here.

No production SSH library, Android transport, server policy, enrollment state, signing material or release has changed. PR #58 remains a draft experiment; neither the diagnostic rejection packet nor the inline opener is approved for production.


## Deterministic bind registration race

SSHJ's `RemotePortForwarder.bind()` sends and waits for the `tcpip-forward` global request before inserting the fixed `Forward` into its `listeners` map. The transport reader can process a server `forwarded-tcpip` immediately after delivering `REQUEST_SUCCESS`, before the bind caller resumes and registers the listener. The missing-listener path calls `Channel.reject()`, which reaches the already reproduced malformed stock `CHANNEL_OPEN_FAILURE` encoder.

`BindRaceComparison` pauses the bind caller after `REQUEST_SUCCESS` and before the listener insertion, then connects to the newly opened server-side port. It first verifies the stock path loses the SSH transport and closes the forwarded TCP peer. It repeats on a fresh session with a fixed-port subclass that inserts the listener before sending `tcpip-forward`, and requires a payload-verified forwarded channel while the bind caller is still paused.

This is an isolated JVM/OpenSSH fixture. The pre-registration approach is only a candidate adapter technique; no Android production code or SSHJ dependency has changed. CI result pending.
