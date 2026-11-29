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
