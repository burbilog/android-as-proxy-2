# AAP2 local patch for mwiede/JSch 2.28.8

**Status:** Narrow compatibility patch passed earlier GitHub CI on Android API 30 and API 34, but an intermittent client-first R14 truncation was observed in [run 46875606885](https://github.com/burbilog/android-as-proxy-2/actions/runs/46875606885) on API 34 (2880 of 4096 bytes before EOF). Root cause is not yet established. R14, physical-device and soak acceptance remain open; this is not a release claim.

## Why this patch exists

The real Android-to-OpenSSH reverse-forward test in CI reproduced a directional TCP EOF defect on a fresh executor process. This is not a stale-session or accumulated-resource failure.

Observed on 2026-12-01 at AAP2 commit `0510272f9a9272f3298b65e9b7a70359d1abdf54`, GitHub Actions run [46539079299](https://github.com/burbilog/android-as-proxy-2/actions/runs/46539079299):

- Client-first half-close failed on API 30 and API 34: the client received EOF instead of the expected 4096-byte response.
- The controlled target logged `target_verified` for client-first on both APIs. It had received the complete request, observed EOF, and sent the response. The response was lost after the target, in the reverse-forward path.
- Target-first failed on API 30 with `Transport endpoint is not connected`; it passed on API 34, demonstrating a timing-dependent premature channel close.

Source inspection of the pinned 2.28.8 implementation confirms two relevant behaviors:

1. `Channel.eof_remote()` calls `IO.out_close()`; `IO.out_close()` calls `OutputStream.close()`. For a forwarded TCP socket this closes the socket, not just the output direction.
2. `ChannelForwardedTCPIP.run()` sends channel EOF when its local socket input reaches EOF, then immediately calls `disconnect()`. SSH channel EOF is directional: the channel remains open so data can still flow in the opposite direction.

The same paths remain in the upstream `master` source checked during this investigation. A targeted search did not surface an existing upstream fix for this behavior. A broad library migration or general JSch fork is not justified.

## Scope of the AAP2 patch

Only the `ChannelForwardedTCPIP` class is replaced. The rest of the pinned JSch 2.28.8 artifact is retained unchanged.

- On remote SSH EOF, use `Socket.shutdownOutput()` for forwarded TCP sockets, preserving their input direction. Daemon channels without a socket retain the upstream `io.out_close()` behavior.
- After local EOF, AAP2 `CloseAwareSocket` channels remain alive for the opposite direction until remote EOF or explicit socket-owner closure, with a monotonic 180-second idle timeout as a final backstop. Incoming SSH channel payload refreshes this timer, so a long-running transfer is not cut off merely because the half-closed connection is older than 180 seconds. The SOCKS relay has the same half-close idle budget and normally wakes the reader by closing its owned socket first. Other socket-factory implementations retain the upstream immediate local-EOF teardown.
- Add the optional `CloseAwareSocket` callback. AAP2's tracked forwarded socket implements it.
- For forced timeout/error/shutdown paths, `Socks5ProxyServer` notifies `ForwardedSocketFactory` using the accepted socket's remote source port. The matching JSch socket is closed and the waiting channel reader is woken. This prevents a timed-out half-closed channel from outliving the SOCKS registry entry.
- Do **not** abort the JSch socket on graceful SOCKS outcomes (`NORMAL_EOF`, `NEGOTIATION_ENDED`, `DNS_FAILED`, or `CONNECT_FAILED`). The SOCKS response and FIN must drain through the JSch reader first. An unconditional owner-close callback discarded the valid `05 FF` unsupported-authentication response in the seeded workload; this was reproduced in API 30 CI and is now covered by a dedicated regression test.
- A socket rejected before SOCKS admission is closed immediately and its JSch-side connect is failed; no SOCKS response exists to preserve.
- A monotonic 180-second idle bound prevents a JSch channel from waiting forever if a peer never sends the opposite EOF and no SOCKS timeout callback remains to wake it. Each successfully delivered incoming SSH payload refreshes the bound, so active long transfers are not cut off.
- During generation retirement, closing the forwarded socket factory also wakes all affected channel readers.

This does not change SSH algorithms, authentication, host-key verification, enrollment, forwarding permissions, server configuration or the selected SSH library.

## Build integration

`app/src/jschPatch/java` contains the replacement class and the small optional socket callback interface. Gradle:

1. resolves the pinned `com.github.mwiede:jsch:2.28.8` artifact without transitive dependencies;
2. compiles the replacement class against that artifact;
3. creates a runtime JAR from the original artifact, excluding only `ChannelForwardedTCPIP*.class` and signature files, then adds the compiled replacement.

The original version remains pinned in `gradle/libs.versions.toml`. No downloaded binary fork is checked into the repository.

## Required validation

The strict CI R14 test must pass on both API 30 and API 34:

- client-first: the target receives the full request after EOF, returns the full response, and the client receives it before EOF;
- target-first: the client receives target EOF, sends its remaining payload, and the target verifies the complete payload;
- forced SOCKS timeout/shutdown closes the matching JSch forwarded socket, while graceful protocol replies (including unsupported authentication method) drain before closure;
- local-first EOF waits for the opposite EOF only up to a monotonic 180-second idle backstop, refreshed by reverse-direction SSH payload;
- existing 25-cycle process churn, resource high-water checks, blackhole recovery, 64-slot capacity, Direct Boot and update tests remain green.

Validation passed at AAP2 commit `a23f5cc13cca4ed2fa87086ab81b4ec591d35334`: [A1 E2E run 46595934105](https://github.com/burbilog/android-as-proxy-2/actions/runs/46595934105) passed on both API 30 and API 34. Both client-first and target-first half-close passed, including target-side payload verification. The Android build and unit tests passed in [run 46595934002](https://github.com/burbilog/android-as-proxy-2/actions/runs/46595934002), which executed the patched JAR packaging tasks.

This is emulator evidence only. Physical TC21 / Cruise2 testing, the explicit 100-cycle workflow-dispatch run, and the multi-hour/24-hour soak remain separate gates.

## Intermittent R14 failure — 2026-12-02

At `adf92f8`, API 34 passed the seeded mixed workload and capacity gate; the subsequent client-first half-close returned 2880 of 4096 response bytes, while the target logged request verification, send and shutdown. The opposite direction passed. The API 30 job failed before emulator boot in Gradle dependency resolution. Do not infer that the local patch caused the truncation merely because it was present, or dismiss the failure as emulator noise without evidence. The R14 CI gate now runs 20 independent pairs and retains synthetic TCP metadata and per-case diagnostics. The production patch is unchanged pending localization of the loss.

### Follow-up on the intermittent failure

[Run 46938028338](https://github.com/burbilog/android-as-proxy-2/actions/runs/46938028338) on `7278b73` passed all 20 strict client-first/target-first pairs on each of API 30 and API 34 (80 connections total), with matching target verification and zero kernel drops in the host TCP captures. Neither job completed the full suite because of a later unrelated LMK test assertion that treated a process-local generation ID as globally unique. The earlier R14 truncation remains unexplained; this is positive repeated-test evidence, not a proven fix. Retain strict R14 in subsequent runs and during soak.
