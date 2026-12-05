#!/usr/bin/env bash
# Disposable Android emulator -> host loopback OpenSSH S2; no adb reverse.
# This modifies only an ephemeral CI runner, NEVER a real Android device.
set -euo pipefail
umask 077

# Local execution is permitted only in a fresh, explicitly marked Incus lab.
# The root-owned marker is created by the host lifecycle script, never by A1.
aap2_local_lab() {
  [ "$(systemd-detect-virt --container 2>/dev/null)" = lxc ] &&
    [ "$(stat -c '%u:%a' /etc/aap2-disposable-lab 2>/dev/null)" = 0:444 ] &&
    [ "$(cat /etc/aap2-disposable-lab)" = aap2-incus-soak-v1 ]
}
[ "${AAP2_A1_DISPOSABLE:-}" = YES ] &&
  { [ "${GITHUB_ACTIONS:-}" = true ] || aap2_local_lab; } ||
  { echo 'A1 test refuses non-disposable runner' >&2; exit 2; }

ROOT="$PWD"
SERVER="$ROOT/server"
FIXTURE="$ROOT/scripts/ci-a1-server.sh"
PKG=net.isaeff.android.asproxy2
RUNNER="${PKG}.test/androidx.test.runner.AndroidJUnitRunner"
TEST=net.isaeff.android.asproxy.A1EnrollmentIntegrationTest
TRANSPORT_TEST=net.isaeff.android.asproxy.TransportProcessBoundaryTest
STATE=/tmp/aap2-a1-ci
SOAK_SECONDS=${AAP2_SOAK_SECONDS:-0}
case "$SOAK_SECONDS" in
  0|1200|10800) ;;
  86400) aap2_local_lab || { echo '24h soak requires the disposable Incus lab' >&2; exit 2; } ;;
  *) echo "Invalid A1 soak duration: $SOAK_SECONDS" >&2; exit 2 ;;
esac

sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" init
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk >/dev/null
adb install -r app/build/outputs/apk/androidTest/github/debug/app-github-debug-androidTest.apk >/dev/null
# MainActivity requests notification permission on Android 13+. Grant it on
# the disposable CI emulator before the first Activity launch so the system
# permission dialog cannot steal the Compose test's initial window.
SDK_LEVEL=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
NETWORK_FILE="/tmp/aap2-network-transitions-${SDK_LEVEL}.jsonl"
NETWORK_MONITOR_FILE="/tmp/aap2-network-monitor-${SDK_LEVEL}.jsonl"
: > "$NETWORK_FILE"
: > "$NETWORK_MONITOR_FILE"
if [ "$SDK_LEVEL" -ge 33 ]; then
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
fi
# Android emulator 10.0.2.2 reaches runner host loopback across cold boots.
[ "$(adb shell getprop ro.crypto.type | tr -d '\r')" = file ] ||
  { echo 'A1 Direct Boot requires an FBE emulator' >&2; exit 1; }

# Negative test uses an incorrect pinned host key and fake PIN;
# must not create pending enrollment or alter the Direct Boot profile.
run_test() {
  local method="$1"
  local test_class="${2:-$TEST}"
  local timeout_seconds="${3:-180}"
  local output
  output=$(timeout "$timeout_seconds" adb shell am instrument -w \
    -e class "${test_class}#${method}" -e aap2SoakSeconds "$SOAK_SECONDS" "$RUNNER")
  printf '%s\n' "$output"
  grep -q 'OK (1 test)' <<<"$output" || {
    echo "A1 instrumentation FAILED: $method" >&2
    # Structured transport milestones are emitted by the disposable child.
    # Print them on failure for diagnosis; they are not used as a state oracle.
    adb logcat -d -t 3000 -s AAP2-TRANSPORT-P0 >&2 || true
    adb shell ps -A | grep -E "$PKG|transport" >&2 || true
    return 1
  }
}
# Android 13+ displays a runtime notification-permission dialog on first
# MainScreen composition. Grant it in the disposable emulator so the system
# dialog cannot obscure Compose semantics during navigation tests.
SDK_LEVEL=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
if [ "$SDK_LEVEL" -ge 33 ]; then
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
  echo 'A1 CI: POST_NOTIFICATIONS pregranted for Compose UI tests'
fi

ABOUT_OUTPUT=$(timeout 150 adb shell am instrument -w \
  -e class "net.isaeff.android.asproxy.A1AboutUiTest#aboutIsReachableAndCloseReturnsToMainScreen" \
  "$RUNNER")
printf '%s\n' "$ABOUT_OUTPUT"
if ! grep -q 'OK (1 test)' <<<"$ABOUT_OUTPUT"; then
  echo 'A1 beginner About navigation FAILED' >&2
  adb logcat -d -t 2000 -s AndroidRuntime:E ActivityTaskManager:E AAP2:I >&2 || true
  adb shell dumpsys activity activities |
    grep -E 'mResumedActivity|topResumedActivity|ResumedActivity' >&2 || true
  exit 1
fi
echo 'A1 PASS: About, source, support and back navigation before enrollment'
TRUSTED_SHA256=$(sudo ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub -E sha256 | awk '{print $2}')
UI_TEST=net.isaeff.android.asproxy.A1EnrollmentUiTest
UI_OUTPUT=$(timeout 150 adb shell am instrument -w \
  -e class "${UI_TEST}#fingerprintMustBeDisplayedAndExplicitlyVerifiedBeforePinAuth" \
  -e trusted_sha256 "$TRUSTED_SHA256" "$RUNNER")
printf '%s\n' "$UI_OUTPUT"
grep -q 'OK (1 test)' <<< "$UI_OUTPUT" ||
  { echo 'A1 Compose fingerprint gate FAILED' >&2; exit 1; }
echo 'A1 PASS: Compose full host fingerprint and explicit PIN boundary'
BAD_CODE_OUTPUT=$(timeout 60 adb shell am instrument -w \
  -e class "${UI_TEST}#activationChecksumRejectsMistypeBeforeAnyNetworkAttempt" "$RUNNER")
printf '%s\n' "$BAD_CODE_OUTPUT"
grep -q 'OK (1 test)' <<<"$BAD_CODE_OUTPUT" ||
  { echo 'A1 activation checksum validation FAILED' >&2; exit 1; }
echo 'A1 PASS: single-digit activation typo rejected before SSH'
run_test rc3DiagnosticHistoryUsesDeviceProtectedNoBackupStorage
run_test rc3DiagnosticTotalsSurviveGenerationReplacementAndResetOnlyWithSupervisor
run_test rc3ForwardedSocketStreamClosureAndThreadFencing
run_test a1_0_malformedServerJsonRejectedBeforeProvisioning
run_test a1_1_wrongPinnedHostRejectedBeforeAuthenticationOrKeyCreation

# Exercise the real ten-minute TTL cleanup without waiting ten minutes:
# in the disposable fixture only, backdate the new invitation, invoke real
# S2 cleanup, then prove Android cannot enroll using its original PIN.
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" invite
SETUP_USER=$(sudo sed -n 's/^Setup username: //p' "$STATE/invite.txt")
DISPLAY_CODE=$(sudo sed -n 's/^Phone activation code (type digits only): //p' "$STATE/invite.txt")
CODE="${DISPLAY_CODE//-/}"
PIN="${CODE:6:10}"
FINGERPRINT=$(sudo ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub -E sha256 | awk '{print $2}')
[ "${#PIN}" = 10 ] && [ "${#CODE}" = 18 ] && [ -n "$SETUP_USER" ] && [ -n "$FINGERPRINT" ] || exit 1
unset DISPLAY_CODE
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" expire
printf '%s\n%s\n%s\n' "$SETUP_USER" "$PIN" "$FINGERPRINT" |
  adb shell -T "run-as $PKG sh -c 'mkdir -p files && umask 077 && cat > files/a1-ci-expired-invitation && chmod 600 files/a1-ci-expired-invitation'"
unset PIN CODE
run_test a1_1b_expiredPinCannotCreatePendingProfile

# Invitation is created AFTER emulator boots. PIN is kept only in a
# root-owned file and the debug application's temporary test sandbox.
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" invite

SETUP_USER=$(sudo sed -n 's/^Setup username: //p' "$STATE/invite.txt")
DISPLAY_CODE=$(sudo sed -n 's/^Phone activation code (type digits only): //p' "$STATE/invite.txt")
CODE="${DISPLAY_CODE//-/}"
PIN="${CODE:6:10}"
FINGERPRINT=$(sudo ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub -E sha256 | awk '{print $2}')
[ "${#PIN}" = 10 ] && [ "${#CODE}" = 18 ] && [ -n "$SETUP_USER" ] && [ -n "$FINGERPRINT" ] || exit 1
unset DISPLAY_CODE

# No test activation code in adb instrumentation arguments or CI logs.
printf '%s\n%s\n' "$CODE" "$FINGERPRINT" |
  adb shell -T "run-as $PKG sh -c 'mkdir -p files && umask 077 && cat > files/a1-ci-invitation && chmod 600 files/a1-ci-invitation'"
unset PIN CODE

mkdir -p /tmp/aap2-a1-http
printf 'AAP2-A1-E2E-OK\n' > /tmp/aap2-a1-http/index.html
python3 -m http.server 18887 --bind 127.0.0.1 \
  --directory /tmp/aap2-a1-http >/tmp/aap2-a1-http.log 2>&1 &
HTTP_PID=$!

# The disposable SSH listener is the only traffic affected by this rule.
# Install at most once; remove even if a test assertion fails.
BLACKHOLE_RULE=(-i lo -p tcp -m multiport --ports 22224 -m comment --comment aap2-a1-blackhole -j DROP)
clear_blackhole() {
  if sudo iptables -C INPUT "${BLACKHOLE_RULE[@]}" 2>/dev/null; then
    sudo iptables -D INPUT "${BLACKHOLE_RULE[@]}"
  fi
}

restore_device_idle() {
  adb shell dumpsys battery reset >/dev/null 2>&1 || true
  adb shell dumpsys deviceidle unforce >/dev/null 2>&1 || true
  adb shell am set-inactive --user 0 "$PKG" false >/dev/null 2>&1 || true
}

restore_network_state() {
  adb shell cmd connectivity airplane-mode disable >/dev/null 2>&1 || true
  adb shell svc wifi enable >/dev/null 2>&1 || true
  adb shell svc data enable >/dev/null 2>&1 || true
}

stop_r14_trace() {
  if [ -n "${R14_CAPTURE_PID:-}" ]; then
    sudo kill -INT "$R14_CAPTURE_PID" >/dev/null 2>&1 || true
    R14_CAPTURE_PID=''
  elif [ -n "${R14_TRACE_JOB:-}" ]; then
    sudo kill -TERM "$R14_TRACE_JOB" >/dev/null 2>&1 || true
  fi
  if [ -n "${R14_TRACE_JOB:-}" ]; then
    wait "$R14_TRACE_JOB" || true
    R14_TRACE_JOB=''
  fi
}

cleanup() {
  stop_r14_trace
  # Save the continuous monitor before restoring radios or releasing the
  # instrumentation. On failure the emulator is about to be destroyed.
  if [ "${NETWORK_READY:-0}" = 1 ] && [ ! -s "$NETWORK_MONITOR_FILE" ]; then
    timeout 10 adb shell -T "run-as $PKG cat files/a1-ci-network-snapshots.jsonl" \
      > "$NETWORK_MONITOR_FILE" 2>/dev/null || true
  fi
  restore_network_state || true
  restore_device_idle || true
  clear_blackhole || true
  if [ "${FAULT_ADB_ROOT:-0}" = 1 ]; then
    timeout 30 adb unroot >/dev/null 2>&1 || true
  fi
  # Release either instrumentation process on earlier failure.
  adb shell -T "run-as $PKG sh -c 'touch files/a1-ci-ui-verified-go; touch files/a1-ci-ui-release; touch files/a1-ci-release-test; touch files/a1-ci-release-upgrade-test; touch files/a1-ci-release-disconnect-test; touch files/a1-ci-network-monitor-release'" \
    >/dev/null 2>&1 || true
  if [ -n "${WATCH_PID:-}" ]; then kill "$WATCH_PID" >/dev/null 2>&1 || true; fi
  if [ -n "${CHAOS_PID:-}" ]; then kill "$CHAOS_PID" >/dev/null 2>&1 || true; fi
  kill "$HTTP_PID" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# Keep instrumentation alive while the host issues SOCKS/HTTP requests.
# Otherwise Android's JUnit runner can terminate the target app process
# and its foreground service before this script has tested the tunnel.
# The existing invitation first drives a complete positive Compose UI
# enrollment. The temporary PIN remains only in the app-private fixture.
adb shell -T "run-as $PKG mv files/a1-ci-invitation files/a1-ci-ui-invitation"
run_ui_positive() {
  local output
  output=$(timeout 210 adb shell am instrument -w \
    -e class "${UI_TEST}#realComposeVerifiedClickEnrollsAndStartsSocks" "$RUNNER")
  printf '%s\n' "$output"
  grep -q 'OK (1 test)' <<< "$output" ||
    { echo 'A1 complete Compose UI enrollment FAILED' >&2; return 1; }
}
run_ui_positive &
TEST_PID=$!

# Test callback publishes this file ONLY after the public-key SFTP put has
# completed. Kill the disposable setup-account session while it polls status.
# Do not touch the publickey account, any real host, or the emulator service.
wait_app_marker() {
  local marker="$1"
  for i in $(seq 1 240); do
    if adb shell -T "run-as $PKG test -f files/$marker" >/dev/null 2>&1; then
      return 0
    fi
    if ! kill -0 "$TEST_PID" 2>/dev/null; then
      echo "Android instrumentation exited before $marker" >&2
      wait "$TEST_PID" || true
      return 1
    fi
    sleep 0.5
  done
  echo "Android marker not reached: $marker" >&2
  return 1
}
wait_app_marker a1-ci-ui-fingerprint-ready
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES \
  sh "$FIXTURE" "$SERVER" assert-not-uploaded
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES \
  sh "$FIXTURE" "$SERVER" watch-approve >/tmp/aap2-a1-ui-admin.log 2>&1 &
WATCH_PID=$!
adb shell -T "run-as $PKG touch files/a1-ci-ui-verified-go"
wait "$WATCH_PID"
WATCH_PID=
cat /tmp/aap2-a1-ui-admin.log

# The app's own EnrollmentActivity must have started the production foreground
# service. Independently check its assigned SSH -R using real HTTP/SOCKS.
UI_ID=$(sudo cat "$STATE/id")
UI_PORT=$(sudo python3 - "$UI_ID" <<'PY'
import json
from pathlib import Path
import sys
print(json.loads((Path('/var/lib/aap2/state') / sys.argv[1] /
                  'metadata.json').read_text())['remote_port'])
PY
)
SUCCESS=0
for i in $(seq 1 35); do
  BODY=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$UI_PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || { echo 'No real HTTP through Compose-enrolled SOCKS5' >&2; exit 1; }
echo 'A1 PASS: real Compose Verified click -> PIN/SFTP -> approve -> SSH -R -> SOCKS5 HTTP'
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES \
  sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$UI_PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'Compose-enrolled reverse listener survived revoke' >&2
  exit 1
fi
adb shell -T "run-as $PKG touch files/a1-ci-ui-release"
wait "$TEST_PID"

# The original approved profile is still on this disposable emulator after
# server revoke. Exercise MainActivity's support screenshot with REAL user,
# server and both SSH fingerprints before the regression fixture resets it.
DETAILS_TEST=net.isaeff.android.asproxy.A1ConnectionDetailsUiTest
DETAILS_OUTPUT=$(timeout 120 adb shell am instrument -w \
  -e class "${DETAILS_TEST}#approvedIdentityVisibleAndFullDiagnosticsFitOnePhoneScreen" "$RUNNER")
printf '%s\n' "$DETAILS_OUTPUT"
grep -q 'OK (1 test)' <<<"$DETAILS_OUTPUT" ||
  { echo 'A1 one-screen support details UI FAILED' >&2; exit 1; }
echo 'A1 PASS: main screen identifies approved account; one-screen full public diagnostics'

# A real Compose confirmation resets the previously revoked S2 account.
# The next invitation must create a NEW Android Keystore identity, without
# using Android settings, pm clear, or an unguarded test-only preference wipe.
RESET_OUTPUT=$(timeout 120 adb shell am instrument -w \
  -e class "${DETAILS_TEST}#resetRequiresTypedConfirmationAndErasesLocalIdentity" "$RUNNER")
printf '%s\n' "$RESET_OUTPUT"
grep -q 'OK (1 test)' <<<"$RESET_OUTPUT" ||
  { echo 'A1 UI reset confirmation / Keystore teardown FAILED' >&2; exit 1; }
echo 'A1 PASS: 4-digit reset confirmation stopped service, erased enrollment and private SSH key'

# Keep the original interrupted-SFTP/Resume, signed-update and Direct Boot
# regression suite, using another independent disposable S2 invitation.
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES \
  sh "$FIXTURE" "$SERVER" invite
SETUP_USER=$(sudo sed -n 's/^Setup username: //p' "$STATE/invite.txt")
DISPLAY_CODE=$(sudo sed -n 's/^Phone activation code (type digits only): //p' "$STATE/invite.txt")
CODE="${DISPLAY_CODE//-/}"
PIN="${CODE:6:10}"
FINGERPRINT=$(sudo ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub -E sha256 | awk '{print $2}')
[ "${#PIN}" = 10 ] && [ "${#CODE}" = 18 ] && [ -n "$SETUP_USER" ] && [ -n "$FINGERPRINT" ] || exit 1
unset DISPLAY_CODE
printf '%s\n%s\n%s\n' "$SETUP_USER" "$PIN" "$FINGERPRINT" |
  adb shell -T "run-as $PKG sh -c 'umask 077 && cat > files/a1-ci-invitation && chmod 600 files/a1-ci-invitation'"
unset PIN CODE
run_test a1_2_realPinSftpApprovalAndPersistentKeystoreTunnel &
TEST_PID=$!
wait_app_marker a1-ci-key-uploaded
sudo pkill -KILL -u "$SETUP_USER" ||
  { echo 'No disposable SFTP session to interrupt' >&2; exit 1; }
echo 'A1 CI: disconnected disposable setup SSH session after completed key upload'
wait_app_marker a1-ci-awaiting-approval

# Approval is intentionally later than the failed PIN/SFTP session. Android
# has stored only non-secret pending state and must use resume() without PIN.
sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" approve
adb shell -T "run-as $PKG sh -c 'touch files/a1-ci-approval-done'"
echo 'A1 CI: approved existing public key; Android must resume with original identity'

ID=$(sudo cat "$STATE/id")
PORT=$(sudo python3 - "$ID" <<'PY'
import json
from pathlib import Path
import sys
record = Path('/var/lib/aap2/state') / sys.argv[1] / 'metadata.json'
data = json.loads(record.read_text())
print(data['remote_port'])
PY
)

# CI host -> SSH -R -> Android SOCKS5 -> emulator 10.0.2.2 -> CI HTTP.
SUCCESS=0
for i in $(seq 1 30); do
  BODY=$(curl --noproxy '' --silent --show-error --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then
    SUCCESS=1
    break
  fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || {
  echo "No real HTTP over A1 SSH -R/SOCKS5 (port $PORT)" >&2
  echo 'Host direct HTTP:' >&2
  curl --noproxy '' -fsS --max-time 4 http://127.0.0.1:18887/ >&2 || true
  echo 'Android user state:' >&2
  adb shell am get-started-user-state 0 >&2 || true
  echo 'Remote SSH reverse listener:' >&2
  sudo ss -lntp | grep ":$PORT" >&2 || true
  echo 'Detailed proxied curl diagnostic:' >&2
  curl --noproxy '' -v --max-time 6 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ >&2 || true
  exit 1
}
echo "A1 PASS: emulator PIN→SFTP→approve→Keystore→-R→SOCKS5→HTTP"
# The administrator's read-only probe must work through the real SSH -R
# and Android SOCKS listener, independently of the HTTP payload test.
sudo aap2ctl probe "$ID" --timeout 5 --json | python3 -c '
import json, sys
data = json.load(sys.stdin)
assert data["ok"] and data["status"] == "greeting_ok", data
assert data["id"] == sys.argv[1] and data["remote_port"] == int(sys.argv[2]), data
assert data["listener_up"] is True and data["end_to_end_verified"] is False, data
' "$ID" "$PORT"
echo 'A1 PASS: administrator probe through real Android reverse SOCKS'

# Verify a real SOCKS CONNECT and response through the reverse forward.
# The emulator connects back to the same disposable CI OpenSSH endpoint and
# must receive its SSH-2.0 banner; this is not an authentication check.
sudo aap2ctl probe "$ID" --target-host 10.0.2.2 --target-port 22224 \
  --mode ssh-banner --timeout 5 --json | python3 -c '
import json, sys
data = json.load(sys.stdin)
assert data["ok"] and data["status"] == "banner_ok", data
assert data["stage"] == "banner" and data["end_to_end_verified"] is True, data
assert data["target_mode"] == "ssh-banner" and data["target_port"] == 22224, data
' 
echo 'A1 PASS: reverse SOCKS CONNECT and SSH banner data-plane probe'

# Test signed APK update WITHOUT ever uninstalling AAP2.
adb shell -T "run-as $PKG sh -c 'touch files/a1-ci-release-test'"
wait "$TEST_PID"

# Exercise the disposable :transport process after the enrollment test has
# released its instrumentation session. The child must die on STOP and on
# parent Binder death, and read the existing Keystore key without exporting it.
# Capture the child's real importance/PSS while it is still bound by the parent FGS.
# Read fresh test-owned structured measurements immediately, before later
# instrumentation runs can overwrite the finite logcat ring buffer.
adb shell -T "run-as $PKG rm -f files/a1-ci-transport-attach.json files/a1-ci-transport-blocked-worker.json"
run_test measureActiveTransportChildWhileParentForegroundServiceRuns "$TRANSPORT_TEST"
adb shell -T "run-as $PKG cat files/a1-ci-transport-attach.json" > "/tmp/aap2-transport-attach-$SDK_LEVEL.json"
python3 - "/tmp/aap2-transport-attach-$SDK_LEVEL.json" <<'PY'
import json, sys
with open(sys.argv[1]) as f:
    m = json.load(f)
assert m["parent_fgs_active"] is True
assert m["test_attach_bind_ms"] >= 0 and m["child_pid"] > 0 and m["child_pss_kb"] > 0
assert 0 <= m["parent_importance"] <= 125 and 0 <= m["child_importance"] <= 300
print("A1 transport attach measurements:", m)
PY
# The enrolled foreground supervisor already owns :transport. Stop it cleanly
# before standalone lifecycle tests so they do not race or steal its Binder
# ownership; then explicitly reconnect with the same profile and Keystore key.
run_test stopForegroundSupervisorBeforeStandaloneChildLifecycleTests "$TRANSPORT_TEST"
run_test childIsSeparateSameUidProcessAndCanReadExistingKeystoreIdentity "$TRANSPORT_TEST"
run_test childRejectsStaleGenerationAndSecondParentAttachment "$TRANSPORT_TEST"
run_test androidRebindsAfterChildDeathAndParentMustUnbindTheNewInstance "$TRANSPORT_TEST"
run_test repeatedBindUnbindCyclesReleaseEveryChildProcess "$TRANSPORT_TEST"
run_test blockedWorkerDoesNotPreventStopAndEmergencyWatchdog "$TRANSPORT_TEST"
adb shell -T "run-as $PKG cat files/a1-ci-transport-blocked-worker.json" > "/tmp/aap2-transport-blocked-worker-$SDK_LEVEL.json"
python3 - "/tmp/aap2-transport-blocked-worker-$SDK_LEVEL.json" <<'PY'
import json, sys
with open(sys.argv[1]) as f:
    m = json.load(f)
assert m["child_died"] is True and 0 <= m["blocked_worker_stop_to_death_ms"] < 2000
print("A1 blocked worker measurements:", m)
PY
run_test childSelfTerminatesWhenItsParentLifetimeTokenDies "$TRANSPORT_TEST"
run_test resumeForegroundSupervisorAfterStandaloneChildLifecycleTests "$TRANSPORT_TEST"
# Logcat is supplemental evidence, not an acceptance oracle.
adb logcat -d -s AAP2-TRANSPORT-P0 > "/tmp/aap2-transport-boundary-$SDK_LEVEL.log" || true

cp app/build/outputs/apk/github/debug/app-github-debug.apk /tmp/aap2-a1-v20000.apk
AAP2_VERSION_CODE=20001 AAP2_VERSION_NAME=2.0.1-ci-upgrade \
  ./gradlew --no-daemon :app:assembleGithubDebug
V2_APK=app/build/outputs/apk/github/debug/app-github-debug.apk
SIGNER="$ANDROID_HOME/build-tools/35.0.0/apksigner"
[ -x "$SIGNER" ] || { echo 'Android apksigner missing' >&2; exit 1; }
CERT1=$("$SIGNER" verify --print-certs /tmp/aap2-a1-v20000.apk |
  sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
CERT2=$("$SIGNER" verify --print-certs "$V2_APK" |
  sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
[ -n "$CERT1" ] && [ "$CERT1" = "$CERT2" ] ||
  { echo 'A1 APK update certificate changed' >&2; exit 1; }
adb install -r "$V2_APK" | grep -q '^Success$' ||
  { echo 'A1 in-place APK upgrade failed' >&2; exit 1; }
echo 'A1 CI: in-place signed APK update v20000 to v20001, matching certificate'

# The app is killed by package replacement. No instrumentation or UI must
# start the service: MY_PACKAGE_REPLACED must restore the desired tunnel.
# Check actual TCP/SOCKS5/HTTP *before* the test runner launches any app code.
SUCCESS=0
for i in $(seq 1 35); do
  BODY=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || {
  echo 'A1 UPDATE AUTO-RESTORE FAILED: no SOCKS5 before launching Activity or instrumentation' >&2
  adb shell dumpsys package "$PKG" | grep -E 'versionCode|MY_PACKAGE_REPLACED' >&2 || true
  sudo ss -lntp | grep ":$PORT" >&2 || true
  exit 1
}
echo 'A1 PASS: MY_PACKAGE_REPLACED automatically restored live SOCKS5 after install -r'
# No Activity or instrumentation is started to recover this connection.
# The real phone-side supervisor must retire the old generation on server
# disconnect and rebuild it with the same approved identity.
sudo aap2ctl restart "$ID" --confirm --json | python3 -c '
import json, sys
result = json.load(sys.stdin)
assert result["status"] == "signal_sent" and result["old_process_exited"], result
assert result["recovery_verified"] is False, result
print("A1 CI: old SSH process exited after targeted pidfd restart")
'
SUCCESS=0
for i in $(seq 1 40); do
  BODY=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || { echo 'A1 targeted reconnect did not restore SOCKS5 payload' >&2; exit 1; }
sudo aap2ctl probe "$ID" --timeout 5
echo 'A1 PASS: targeted server SSH restart restored Android SOCKS5 greeting and payload without user action'

# Exercise the actual production supervisor without an instrumentation runner
# or Activity. Fault injection belongs only to this disposable CI host.
# PID observations are test evidence, NOT a production process-control API.
process_pid() {
  # A successful empty process listing means absence. An adb failure must
  # remain an error, never masquerade as a confirmed process exit.
  timeout 5 adb shell ps -A -o PID,NAME | tr -d '\r' |
    awk -v name="$1" '$2 == name {print $1}'
}
single_pid() {
  [[ "$1" =~ ^[1-9][0-9]*$ ]]
}
payload_ok() {
  local body
  body=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null) || return 1
  [ "$body" = "AAP2-A1-E2E-OK" ]
}
fault_evidence() {
  adb shell ps -A | grep "$PKG" >&2 || true
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
}
PARENT_PID=$(process_pid "$PKG")
single_pid "$PARENT_PID"
assert_parent_unchanged() {
  local current
  current=$(process_pid "$PKG") || return 1
  [ "$current" = "$PARENT_PID" ] || {
    echo "A1 supervisor process changed: expected $PARENT_PID got $current" >&2
    return 1
  }
}
await_replacement_payload() {
  local old="$1" deadline=$((SECONDS + 120)) current
  while [ "$SECONDS" -lt "$deadline" ]; do
    assert_parent_unchanged || return 1
    current=$(process_pid "$PKG.transport") || return 1
    if single_pid "$current" && [ "$current" != "$old" ] && payload_ok &&
       [ "$(process_pid "$PKG.transport")" = "$current" ]; then
      assert_parent_unchanged || return 1
      echo "A1 recovered payload: parent=$PARENT_PID old_child=$old new_child=$current"
      return 0
    fi
    sleep 1
  done
  return 1
}

read_process_metrics() {
  local pid="$1" output
  # Check the directory read itself, not the exit status of a trailing wc.
  # Empty/denied reads must never be published as zero open descriptors.
  output=$(timeout 5 adb shell -T "p=/proc/$pid; test -r \"\$p/status\" || exit 1; rss=\$(awk '\$1 == \"VmRSS:\" {print \$2}' \"\$p/status\") || exit 1; threads=\$(awk '\$1 == \"Threads:\" {print \$2}' \"\$p/status\") || exit 1; entries=\$(ls -1 \"\$p/fd\") || exit 1; test -n \"\$entries\" || exit 1; fds=\$(printf '%s\n' \"\$entries\" | wc -l); printf '%s,%s,%s\n' \"\$rss\" \"\$threads\" \"\$fds\"") || return 1
  output=$(tr -d '\r ' <<<"$output")
  [[ "$output" =~ ^[1-9][0-9]*,[1-9][0-9]*,[1-9][0-9]*$ ]] || {
    echo "A1 invalid /proc metrics for PID $pid: $output" >&2
    return 1
  }
  printf '%s' "$output"
}

network_snapshot() {
  local output
  output=$(timeout 5 adb shell -T "run-as $PKG cat files/a1-ci-network-snapshot-current.json" |
    tr -d '\r') || return 1
  python3 - "$output" <<'PY' >/dev/null || return 1
import json, sys, time
try:
    item = json.loads(sys.argv[1])
    if abs(time.time() * 1000 - item["wall_ms"]) > 120_000:
        raise ValueError("network monitor snapshot is stale")
except Exception as exc:
    print("A1 invalid/stale structured network snapshot: " + str(exc), file=sys.stderr)
    raise SystemExit(1)
PY
  printf '%s' "$output"
}

network_kind() {
  python3 - "$1" <<'PY'
import json, sys
item = json.loads(sys.argv[1])
for name in ("wifi", "cellular", "ethernet", "vpn"):
    if item.get("transport_" + name):
        print(name)
        raise SystemExit(0)
print("none" if not item.get("network_present") else "other")
PY
}

network_attempts() {
  python3 - "$1" <<'PY'
import json, sys
print(int(json.loads(sys.argv[1])["process_attempts"]))
PY
}

network_generation() {
  python3 - "$1" <<'PY'
import json, sys
value = json.loads(sys.argv[1]).get("generation_id")
print("" if value is None else int(value))
PY
}

network_airplane_mode() {
  python3 - "$1" <<'PY'
import json, sys
print("true" if json.loads(sys.argv[1]).get("airplane_mode") else "false")
PY
}

network_sample() {
  local label="$1" snapshot parent child current_child parent_metrics child_metrics listener ssh_tcp server_processes
  snapshot=$(network_snapshot) || return 1
  parent=$(process_pid "$PKG") || return 1
  single_pid "$parent" || {
    echo "A1 expected one parent process during network test, got '$parent'" >&2
    return 1
  }
  [ "$parent" = "$NETWORK_PARENT_PID" ] || {
    echo "A1 parent process changed during network test: expected $NETWORK_PARENT_PID got $parent" >&2
    return 1
  }
  parent_metrics=$(read_process_metrics "$parent") || return 1
  child=$(process_pid "$PKG.transport") || return 1
  if [ -n "$child" ]; then
    single_pid "$child" || {
      echo "A1 overlapping transport child processes during network test: $child" >&2
      return 1
    }
    if ! child_metrics=$(read_process_metrics "$child"); then
      # Only a genuinely disappearing/replaced child is a missing sample.
      # A read failure against a still-live PID is a diagnostic failure.
      current_child=$(process_pid "$PKG.transport") || return 1
      if [ -n "$current_child" ] && ! single_pid "$current_child"; then
        echo "A1 overlapping transport children during resource read: $current_child" >&2
        return 1
      fi
      if [ "$current_child" = "$child" ]; then
        echo "A1 cannot read resources of live child $child" >&2
        return 1
      fi
      child_metrics=gone
    fi
  else
    child_metrics=absent
  fi
  # Read-only socket inventory on the disposable OpenSSH host. Record the
  # owner of the reverse listener and server-side TCP timers independently
  # of the Android PID; an exited child does not prove its peer has exited.
  listener=$(sudo ss -H -ltnp "sport = :$PORT") || return 1
  ssh_tcp=$(sudo ss -H -tnopi "sport = :22224") || return 1
  server_processes=$(sudo ps -eo pid,ppid,stat,etime,args | grep '[s]shd') || return 1
  python3 - "$snapshot" "$label" "$parent" "$parent_metrics" "$child" "$child_metrics" "$listener" "$ssh_tcp" "$server_processes" >> "$NETWORK_FILE" <<'PY'
import json, sys
item = json.loads(sys.argv[1])
item["host_label"] = sys.argv[2]
item["parent_pid"] = int(sys.argv[3])
item["parent_rss_threads_fds"] = sys.argv[4]
item["child_pid"] = int(sys.argv[5]) if sys.argv[5] else None
item["child_rss_threads_fds"] = sys.argv[6]
item["server_reverse_listener"] = sys.argv[7]
item["server_ssh_tcp"] = sys.argv[8]
item["server_sshd_processes"] = sys.argv[9]
print(json.dumps(item, sort_keys=True, separators=(",", ":")))
PY
  printf '%s' "$snapshot"
}

wait_network_kind() {
  local expected="$1" timeout_seconds="${2:-120}" label="${3:-network_kind}"
  local deadline=$((SECONDS + timeout_seconds)) snapshot kind
  while [ "$SECONDS" -lt "$deadline" ]; do
    snapshot=$(network_snapshot) || return 1
    kind=$(network_kind "$snapshot")
    if [ "$kind" = "$expected" ]; then
      network_sample "$label" >/dev/null || return 1
      return 0
    fi
    sleep 1
  done
  echo "A1 network kind timeout: expected=$expected actual=$kind snapshot=$snapshot" >&2
  return 1
}

# TransportGeneration.id is process-local (normally 1 in a new child).
# Prove retirement using a fresh parent observation and the old child's PID,
# not an ID that is reused by successive transport processes.
wait_network_stopped() {
  local before="$1" old_child="$2" timeout_seconds="$3" label="$4"
  local deadline=$((SECONDS + timeout_seconds)) snapshot current_child
  single_pid "$old_child" || return 1
  while [ "$SECONDS" -lt "$deadline" ]; do
    snapshot=$(network_snapshot) || return 1
    current_child=$(process_pid "$PKG.transport") || return 1
    if [ -n "$current_child" ] && ! single_pid "$current_child"; then
      echo "A1 overlapping children during network retirement: $current_child" >&2
      return 1
    fi
    # STOP is the child's generic retirement reason. Its timestamp must
    # belong to this fault, not an earlier network transition.
    if [ "$current_child" != "$old_child" ] &&
       python3 - "$before" "$snapshot" <<'PY' >/dev/null
import json, sys
before, current = map(json.loads, sys.argv[1:])
retired = current.get("last_retirement_wall_ms")
sys.exit(not (
    retired is not None
    and retired > (before.get("last_retirement_wall_ms") or 0)
    and retired >= before["wall_ms"]
    and current.get("last_retirement_reason") == "STOP"
    and current.get("last_retirement_generation") == before["generation_id"]
    and current["process_attempts"] >= before["process_attempts"]
))
PY
    then
      network_sample "$label" >/dev/null || return 1
      return 0
    fi
    sleep 1
  done
  echo "A1 network loss did not retire the expected child: old_pid=$old_child snapshot=$snapshot" >&2
  return 1
}

wait_payload_after_network() {
  local label="$1" before_attempts="$2" timeout_seconds="${3:-240}"
  local started=$SECONDS deadline=$((SECONDS + timeout_seconds)) snapshot attempts
  local next_sample=$((SECONDS + 5)) next_probe=$((SECONDS + 180)) elapsed
  # Do not actively connect to the remote reverse listener while waiting for
  # OpenSSH ClientAlive to retire a stale session. Each SOCKS probe opens a
  # forwarded-tcpip channel; repeated probes can keep sshd's poll loop active
  # and starve its ClientAlive timeout. Collect passive /proc, ss and Android
  # diagnostics for 180 seconds, then probe at 20-second intervals.
  echo "A1 network recovery: passive observation for 180s before SOCKS payload probes label=$label"
  while [ "$SECONDS" -lt "$deadline" ]; do
    if [ "$SECONDS" -ge "$next_probe" ]; then
      if payload_ok; then
        snapshot=$(network_sample "$label") || return 1
        attempts=$(network_attempts "$snapshot")
        if [ "$attempts" -le "$before_attempts" ]; then
          echo "A1 payload returned without a new transport attempt: before=$before_attempts after=$attempts" >&2
          return 1
        fi
        echo "A1 network payload recovered label=$label recovery_seconds=$((SECONDS - started)) attempts=$before_attempts->$attempts"
        return 0
      fi
      next_probe=$((SECONDS + 20))
    fi
    if [ "$SECONDS" -ge "$next_sample" ]; then
      elapsed=$((SECONDS - started))
      network_sample "${label}_wait_${elapsed}s" >/dev/null || return 1
      next_sample=$((SECONDS + 5))
    fi
    sleep 1
  done
  snapshot=$(network_snapshot 2>/dev/null || printf '{}')
  network_sample "${label}_timeout" >/dev/null 2>&1 || true
  echo "A1 network payload recovery timed out label=$label attempts_before=$before_attempts snapshot=$snapshot" >&2
  sudo ss -H -ltnp "sport = :$PORT" >&2 || true
  sudo ss -H -tnopi "sport = :22224" >&2 || true
  sudo ps -eo pid,ppid,stat,etime,args | grep '[s]shd' >&2 || true
  # Disposable OpenSSH DEBUG3 output shows whether ClientAlive probes were
  # sent, answered, and timed out. It is diagnostic only, never a state oracle.
  sudo journalctl -u ssh --since '5 minutes ago' --no-pager -o cat |
    grep -Ei 'ClientAlive|clientalive|client_alive|keepalive|Timeout, client not responding|Connection closed|Connection reset|remote port forwarding|port forwarding failed|Address already in use|cannot listen|bind failed|packet: type (80|81|82)|Got [0-9]+/[0-9]+ for keepalive' |
    tail -n 100 >&2 || true
  fault_evidence >&2 || true

  if [ "${SOAK_ACTIVE:-0}" = 1 ]; then
    # Preserve the failing state; no manual recovery in the soak.
    return 1
  fi

  # Diagnostic control: explicitly retire ONLY this disposable fixture's
  # approved SSH session through aap2ctl's pidfd-validated restart. This is
  # deliberately after the automatic-recovery deadline and cannot turn the
  # handover test green. It tells us whether freeing the stale server owner
  # lets the Android supervisor's next ordinary retry recover by itself.
  local restart_output restart_deadline restart_attempts
  restart_output=$(sudo /usr/local/sbin/aap2ctl restart "$ID" --confirm --json 2>&1) || {
    echo "A1 DIAGNOSTIC: aap2ctl restart refused/failed: $restart_output" >&2
    return 1
  }
  echo "A1 DIAGNOSTIC: server-side session restart: $restart_output"
  sudo ss -H -ltnp "sport = :$PORT" >&2 || true
  restart_deadline=$((SECONDS + 100))
  while [ "$SECONDS" -lt "$restart_deadline" ]; do
    if payload_ok; then
      snapshot=$(network_sample "${label}_after_server_restart") || return 1
      restart_attempts=$(network_attempts "$snapshot")
      if [ "$restart_attempts" -gt "$before_attempts" ]; then
        echo "A1 DIAGNOSTIC: payload recovered after explicit server-side restart; attempts=$before_attempts->$restart_attempts"
        break
      fi
    fi
    sleep 1
  done
  if [ "$SECONDS" -ge "$restart_deadline" ]; then
    echo "A1 DIAGNOSTIC: payload did not recover within 100s after explicit server-side restart" >&2
  fi
  # Keep the original automatic-recovery failure visible to CI.
  return 1
}

run_airplane_outage() {
  local duration="$1" label="$2" baseline_kind="$3"
  local before before_attempts before_generation before_child snapshot kind airplane
  local deadline remaining chunk elapsed attempts_end attempts_delta
  before=$(network_sample "${label}_before") || return 1
  before_attempts=$(network_attempts "$before")
  before_generation=$(network_generation "$before")
  [ -n "$before_generation" ] || {
    echo "A1 no live transport generation before $label" >&2
    return 1
  }

  before_child=$(process_pid "$PKG.transport") || return 1
  single_pid "$before_child" || return 1
  if ! adb shell cmd connectivity airplane-mode enable >/dev/null; then
    echo "A1 could not enable airplane mode for $label" >&2
    return 1
  fi
  deadline=$((SECONDS + 60))
  while [ "$SECONDS" -lt "$deadline" ]; do
    snapshot=$(network_snapshot) || return 1
    kind=$(network_kind "$snapshot")
    airplane=$(network_airplane_mode "$snapshot")
    if [ "$kind" = none ] && [ "$airplane" = true ]; then break; fi
    sleep 1
  done
  if [ "$kind" != none ] || [ "$airplane" != true ]; then
    echo "A1 airplane mode did not remove the active network for $label: kind=$kind airplane=$airplane snapshot=$snapshot" >&2
    return 1
  fi
  network_sample "${label}_network_lost" >/dev/null || return 1
  wait_network_stopped "$before" "$before_child" 60 "${label}_child_retired" || return 1
  if payload_ok; then
    echo "A1 SOCKS5 payload remained available during airplane-mode outage $label" >&2
    return 1
  fi

  remaining="$duration"
  elapsed=0
  while [ "$remaining" -gt 0 ]; do
    chunk=60
    [ "$remaining" -lt "$chunk" ] && chunk="$remaining"
    sleep "$chunk"
    elapsed=$((elapsed + chunk))
    remaining=$((remaining - chunk))
    snapshot=$(network_snapshot) || return 1
    kind=$(network_kind "$snapshot")
    airplane=$(network_airplane_mode "$snapshot")
    if [ "$kind" != none ] || [ "$airplane" != true ]; then
      echo "A1 network returned during airplane outage $label at ${elapsed}s: kind=$kind airplane=$airplane" >&2
      return 1
    fi
    network_sample "${label}_outage_${elapsed}s" >/dev/null || return 1
    assert_parent_unchanged || return 1
  done

  snapshot=$(network_sample "${label}_outage_end") || return 1
  attempts_end=$(network_attempts "$snapshot")
  attempts_delta=$((attempts_end - before_attempts))
  if [ "$duration" -ge 1800 ] && [ "$attempts_delta" -gt 25 ]; then
    echo "A1 retry loop was not bounded during 30-minute outage: attempts=$attempts_delta" >&2
    return 1
  fi

  if ! adb shell cmd connectivity airplane-mode disable >/dev/null; then
    echo "A1 could not disable airplane mode after $label" >&2
    return 1
  fi
  wait_network_kind "$baseline_kind" 120 "${label}_network_restored" || return 1
  wait_payload_after_network "${label}_payload_restored" "$attempts_end" 240 || return 1
  echo "A1 PASS: airplane outage label=$label duration=${duration}s child_attempts_during_outage=$attempts_delta"
}


capture_thread_inventory() {
  local cycle="$1" role="$2" pid="$3" raw tid name captured=0
  raw=$(timeout 5 adb shell -T "for t in /proc/$pid/task/[0-9]*; do [ -r \"\$t/comm\" ] || continue; tid=\${t##*/}; name=\$(cat \"\$t/comm\" 2>/dev/null); printf '%s|%s\n' \"\$tid\" \"\$name\"; done") || return 1
  raw=$(tr -d '\r' <<<"$raw")
  while IFS='|' read -r tid name; do
    [[ "$tid" =~ ^[0-9]+$ ]] || continue
    printf '%s\t%s\t%s\t%s\t%s\n' "$cycle" "$role" "$pid" "$tid" "$name" >> "$THREADS_FILE"
    captured=$((captured + 1))
  done <<<"$raw"
  [ "$captured" -gt 0 ]
}

capture_proc_memory_snapshot() {
  local cycle="$1" role="$2" pid="$3"
  {
    printf '\n=== cycle=%s process=%s pid=%s proc ===\n' "$cycle" "$role" "$pid"
    timeout 5 adb shell -T "cat /proc/$pid/status" || echo '/proc status unavailable'
    timeout 5 adb shell -T "cat /proc/$pid/smaps_rollup" || echo 'smaps_rollup unavailable'
  } >> "$MEMORY_FILE"
}

capture_dumpsys_meminfo() {
  local cycle="$1" role="$2" pid="$3"
  {
    printf '\n=== cycle=%s process=%s pid=%s dumpsys ===\n' "$cycle" "$role" "$pid"
    timeout 15 adb shell dumpsys meminfo "$pid" || echo 'dumpsys meminfo unavailable'
  } >> "$MEMORY_FILE"
}

sample_transport_resources() {
  local cycle="$1" child="$2" parent_metrics child_metrics
  assert_parent_unchanged || return 1
  parent_metrics=$(read_process_metrics "$PARENT_PID") || return 1
  child_metrics=$(read_process_metrics "$child") || return 1
  [ "$(process_pid "$PKG.transport")" = "$child" ] || return 1
  assert_parent_unchanged || return 1
  printf '%s,%s,%s,%s,%s\n' "$cycle" "$PARENT_PID" \
    "$parent_metrics" "$child" "$child_metrics" >> "$METRICS_FILE"
  capture_thread_inventory "$cycle" parent "$PARENT_PID" || return 1
  capture_thread_inventory "$cycle" child "$child" || return 1
  if (( cycle > 0 && cycle % 25 == 0 )); then
    capture_proc_memory_snapshot "$cycle" parent "$PARENT_PID" || return 1
    capture_proc_memory_snapshot "$cycle" child "$child" || return 1
    if (( cycle == CHURN_CYCLES )); then
      capture_dumpsys_meminfo "$cycle" parent "$PARENT_PID" || return 1
      capture_dumpsys_meminfo "$cycle" child "$child" || return 1
    fi
  fi
}

# API 30 SELinux rejects a run-as shell signalling the app even with the
# same UID. Use root adb ONLY on the disposable, debuggable emulator.
# Do not change SELinux, application privileges, or the production watchdog.
case "$(adb get-serialno)" in
  emulator-[0-9]*) ;;
  *) echo 'Fault injection requires an emulator adb serial' >&2; exit 2 ;;
esac
[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ]
[ "$(adb shell getprop ro.debuggable | tr -d '\r')" = 1 ]
FAULT_ADB_ROOT=1
timeout 30 adb root
timeout 30 adb wait-for-device
[ "$(adb shell id -u | tr -d '\r')" = 0 ]
assert_parent_unchanged
payload_ok

# Measure the main-process watchdog and each fresh executor while exercising
# repeated real process death. VmRSS is observational (shared pages/JIT vary);
# threads and FDs have conservative growth tripwires, not memory-budget claims.
CHURN_CYCLES=${AAP2_TRANSPORT_CHURN_CYCLES:-25}
[[ "$CHURN_CYCLES" =~ ^[0-9]+$ ]] && [ "$CHURN_CYCLES" -ge 1 ] &&
  [ "$CHURN_CYCLES" -le 1000 ] || {
    echo "Invalid AAP2_TRANSPORT_CHURN_CYCLES=$CHURN_CYCLES" >&2
    exit 2
  }
METRICS_FILE="/tmp/aap2-transport-churn-${SDK_LEVEL}.csv"
METRICS_SUMMARY="/tmp/aap2-transport-churn-${SDK_LEVEL}.summary"
THREADS_FILE="/tmp/aap2-transport-churn-${SDK_LEVEL}.threads.tsv"
MEMORY_FILE="/tmp/aap2-transport-churn-${SDK_LEVEL}.memory.txt"
printf 'cycle,parent_pid,parent_rss_kb,parent_threads,parent_fds,child_pid,child_rss_kb,child_threads,child_fds\n' > "$METRICS_FILE"
printf 'cycle\tprocess\tpid\ttid\tcomm\n' > "$THREADS_FILE"
: > "$MEMORY_FILE"
BASE_CHILD=$(process_pid "$PKG.transport")
single_pid "$BASE_CHILD"
payload_ok
# Take the potentially intrusive dumpsys snapshot before the cycle-0 baseline.
# During the run, use only /proc status/smaps_rollup at 25-cycle intervals so
# the memory observer cannot create artificial RSS steps in the time series.
capture_dumpsys_meminfo 0 parent "$PARENT_PID"
capture_dumpsys_meminfo 0 child "$BASE_CHILD"
capture_proc_memory_snapshot 0 parent "$PARENT_PID"
capture_proc_memory_snapshot 0 child "$BASE_CHILD"
sample_transport_resources 0 "$BASE_CHILD" || {
  echo 'A1 could not capture baseline process resources' >&2
  fault_evidence
  exit 1
}

# Kill only the exact current transport child, never the package or parent.
for cycle in $(seq 1 "$CHURN_CYCLES"); do
  OLD_CHILD=$(process_pid "$PKG.transport")
  single_pid "$OLD_CHILD"
  assert_parent_unchanged
  payload_ok
  [ "$OLD_CHILD" != "$PARENT_PID" ]
  if ! adb shell -T "test \"\$(pidof $PKG.transport)\" = \"$OLD_CHILD\" && test \"\$(pidof $PKG)\" = \"$PARENT_PID\" && kill -KILL $OLD_CHILD"; then
    echo "A1 test-only SIGKILL injection failed, cycle=$cycle" >&2
    fault_evidence
    exit 1
  fi
  STARTED=$SECONDS
  if ! await_replacement_payload "$OLD_CHILD"; then
    echo "A1 child crash recovery failed, cycle=$cycle" >&2
    fault_evidence
    exit 1
  fi
  NEW_CHILD=$(process_pid "$PKG.transport")
  single_pid "$NEW_CHILD"
  [ "$NEW_CHILD" != "$OLD_CHILD" ]
  sleep 1
  sample_transport_resources "$cycle" "$NEW_CHILD" || {
    echo "A1 resource sampling failed after replacement cycle=$cycle" >&2
    fault_evidence
    exit 1
  }
  echo "A1 PASS: live transport SIGKILL cycle=$cycle/$CHURN_CYCLES recovery_seconds=$((SECONDS - STARTED))"
done

# Report baseline/end/high-water separately. On the explicit 100-cycle run,
# require the persistent parent RSS trend to plateau after warm-up.
ANALYZER_ARGS=(--expected-cycles "$CHURN_CYCLES" "$METRICS_FILE")
if [ "$CHURN_CYCLES" -ge 100 ]; then
  ANALYZER_ARGS+=(--require-plateau)
fi
if ! python3 "$ROOT/scripts/analyze_transport_churn.py" "${ANALYZER_ARGS[@]}" |
    tee "$METRICS_SUMMARY"; then
  echo 'A1 transport churn resource/trend acceptance failed' >&2
  cat "$METRICS_FILE" >&2
  cat "$THREADS_FILE" >&2
  fault_evidence
  exit 1
fi
echo "A1 PASS: $CHURN_CYCLES child replacements; per-cycle process/thread inventory and non-intrusive memory snapshots captured"
timeout 30 adb unroot
timeout 30 adb wait-for-device
[ "$(adb shell id -u | tr -d '\r')" = 2000 ]
FAULT_ADB_ROOT=0
assert_parent_unchanged
payload_ok

# Drop both directions of the loopback SSH connection without a TCP RST.
# Keep the fault active until the original child is gone, proving it retired
# while the network was still blackholed, not just after connectivity returned.
OLD_CHILD=$(process_pid "$PKG.transport")
single_pid "$OLD_CHILD"
payload_ok
assert_parent_unchanged
sudo iptables -I INPUT 1 "${BLACKHOLE_RULE[@]}"
STARTED=$SECONDS
DEADLINE=$((SECONDS + 100))
RETIRED=0
while [ "$SECONDS" -lt "$DEADLINE" ]; do
  assert_parent_unchanged
  CURRENT_CHILD=$(process_pid "$PKG.transport")
  if [ -z "$CURRENT_CHILD" ] ||
     { single_pid "$CURRENT_CHILD" && [ "$CURRENT_CHILD" != "$OLD_CHILD" ]; }; then
    RETIRED=1
    break
  fi
  sleep 1
done
if [ "$RETIRED" != 1 ] || payload_ok; then
  echo 'A1 blackhole did not retire the original child while SSH was blocked' >&2
  fault_evidence
  exit 1
fi
sudo iptables -C INPUT "${BLACKHOLE_RULE[@]}"
echo "A1 blackhole original child retired in $((SECONDS - STARTED)) seconds"
clear_blackhole
STARTED=$SECONDS
if ! await_replacement_payload "$OLD_CHILD"; then
  echo 'A1 blackhole recovery failed after traffic was restored' >&2
  fault_evidence
  exit 1
fi
echo "A1 PASS: TCP blackhole recovery_seconds=$((SECONDS - STARTED))"
# Controlled synthetic payload service; no public Internet dependency.
python3 "$ROOT/scripts/rc3-chaos.py" serve > /tmp/aap2-rc3-target.jsonl 2>&1 &
CHAOS_PID=$!
for i in $(seq 1 20); do
  grep -q '"event": "target_ready"' /tmp/aap2-rc3-target.jsonl && break
  sleep 0.2
done
grep -q '"event": "target_ready"' /tmp/aap2-rc3-target.jsonl
if ! python3 "$ROOT/scripts/rc3-chaos.py" run --port "$PORT" --target 10.0.2.2 \
    --seed 20261129 --rounds 20 --concurrency 16 --settle 5; then
  echo 'RC3 capacity/workload regression: capture evidence before recovery' >&2
  sudo aap2ctl list --json >&2 || true
  sudo aap2ctl probe "$ID" --json >&2 || true
  sudo ss -lntp | grep ":$PORT" >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 PASS: baseline and recovered 64 greeting/relay capacity after seeded mixed traffic'

# R14 is a release gate. Observe multiple independent connections, not
# retries of a failed operation. A single truncated response fails the gate.
# Capture only TCP header/sequence metadata for the synthetic target and
# local reverse port (no SSH/enrollment traffic and no payload dumps).
R14_ROUNDS=20
R14_PREFIX="/tmp/aap2-r14-$SDK_LEVEL"
sudo timeout --signal=INT 360 sh -c 'printf "%s\n" "$$" >&2; exec tcpdump "$@"' sh \
  -i lo -nn -tt -S -l -s 96 "tcp and (port $PORT or port 18888)" \
  > "$R14_PREFIX.tcp.txt" 2> "$R14_PREFIX.tcp.stderr" &
R14_TRACE_JOB=$!
R14_CAPTURE_PID=''
for i in $(seq 1 50); do
  R14_CAPTURE_PID=$(head -n 1 "$R14_PREFIX.tcp.stderr" || true)
  if single_pid "$R14_CAPTURE_PID" && grep -q 'listening on lo' "$R14_PREFIX.tcp.stderr"; then
    break
  fi
  sleep 0.1
done
if ! single_pid "$R14_CAPTURE_PID" || ! grep -q 'listening on lo' "$R14_PREFIX.tcp.stderr"; then
  echo 'A1 could not start R14 synthetic TCP trace' >&2
  cat "$R14_PREFIX.tcp.stderr" >&2
  exit 1
fi
R14_CLIENT_OK=1
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2 \
    --half-close-rounds "$R14_ROUNDS" | tee "$R14_PREFIX.client.jsonl"; then
  R14_CLIENT_OK=0
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl "$R14_ROUNDS" <<'PY' >/dev/null 2>&1
import json, sys
from collections import Counter
rounds = int(sys.argv[2])
expected = Counter((0xFFFFFFFE - 2 * i, "client_first") for i in range(rounds))
expected.update((0xFFFFFFFF - 2 * i, "target_first") for i in range(rounds))
with open(sys.argv[1]) as source:
    observed = Counter((row['op'], row['mode']) for row in map(json.loads, source)
                       if row['event'] == 'target_verified')
assert observed == expected, (expected, observed)
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
stop_r14_trace
if [ "$R14_CLIENT_OK" != 1 ] || [ "$TARGET_EVIDENCE" != 1 ]; then
  echo "RC3 R14 half-close failed: client_ok=$R14_CLIENT_OK target_evidence=$TARGET_EVIDENCE" >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I > "$R14_PREFIX.android-diag.txt" || true
  tail -100 "$R14_PREFIX.android-diag.txt" >&2 || true
  tail -120 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo "RC3 R14 PASS: $R14_ROUNDS pairs; all client and target observations verified"
kill "$CHAOS_PID"
wait "$CHAOS_PID" || true
CHAOS_PID=



run_test a1_3_inPlaceSignedApkUpgradePreservesKeystoreAndPin &
TEST_PID=$!
SUCCESS=0
for i in $(seq 1 30); do
  BODY=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || { echo 'A1 SOCKS5 failed after signed APK update' >&2; exit 1; }
echo 'A1 PASS: signed in-place APK update kept Keystore, host pin, SSH and SOCKS5'
adb shell -T "run-as $PKG sh -c 'touch files/a1-ci-release-upgrade-test'"
wait "$TEST_PID"

# A fake direct receiver callback exercises the negative guard: a manual
# Disconnect must survive any later MY_PACKAGE_REPLACED broadcast.
# This test explicitly reconnects at the end for the subsequent boot gate.
# The network monitor has its own 70-minute deadline; allow it to finish
# and report a failure before the host-side instrumentation timeout.
# Root adbd is needed only on this disposable, already-validated emulator
# for /proc FD inventory and the later child-only eviction injection. Switch
# before instrumentation starts: restarting adbd during its lifetime would
# disconnect the host command and destroy the evidence.
FAULT_ADB_ROOT=1
timeout 30 adb root
timeout 30 adb wait-for-device
[ "$(adb shell id -u | tr -d '\r')" = 0 ]
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect "$TEST" "$((4500 + SOAK_SECONDS + (SOAK_SECONDS > 0 ? 300 : 0)))" &
TEST_PID=$!
# Wait for the test to actually stop and reconnect the service before curl.
# Without this handshake, the host could curl through the OLD listener
# before the negative test has even run. The RC2 SSH fault/retry tests
# execute in this same instrumented (stopped-service) window.
READY=0
for i in $(seq 1 90); do
  if adb shell -T "run-as $PKG test -f files/a1-ci-manual-reconnect-ready" >/dev/null 2>&1; then
    READY=1
    break
  fi
  sleep 1
done
[ "$READY" = 1 ] || { echo 'A1 manual reconnect never reported ready' >&2; exit 1; }
SUCCESS=0
for i in $(seq 1 25); do
  BODY=$(curl --noproxy '' --silent --max-time 3 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || { echo 'A1 manually reconnected SOCKS5 not usable' >&2; exit 1; }
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'
# Keep the instrumentation test waiting on its release marker while exercising
# Doze. Finishing am instrument first can terminate the app process and FGS.
# Force real Android deep Doze and App Standby while instrumentation is held alive.
# Recovery must happen without launching an Activity or sending a Connect command.
restore_device_idle
doze_fail() {
  echo "$*" >&2
  fault_evidence
  adb shell dumpsys deviceidle >&2 || true
  exit 1
}
DOZE_PARENT=$(process_pid "$PKG") || doze_fail 'A1 could not query the app process before Doze'
DOZE_CHILD=$(process_pid "$PKG.transport") || doze_fail 'A1 could not query the transport child before Doze'
single_pid "$DOZE_PARENT" || doze_fail "A1 app process is absent before Doze (pid='$DOZE_PARENT')"
single_pid "$DOZE_CHILD" || doze_fail "A1 transport child is absent before Doze (pid='$DOZE_CHILD')"
# Instrumentation may have replaced the process used by earlier churn tests.
# Establish a fresh baseline for this Doze phase while its test is held alive.
PARENT_PID="$DOZE_PARENT"
assert_parent_unchanged || doze_fail 'A1 app process changed before entering Doze'
payload_ok || doze_fail 'A1 SOCKS5 payload is unavailable before entering Doze'

if ! adb shell dumpsys deviceidle force-idle >/dev/null; then
  echo 'A1 could not force Android into deep Doze' >&2
  adb shell dumpsys deviceidle >&2 || true
  exit 1
fi
# App Standby is globally paroled while the emulator reports charging.
# Simulate unplugged power before forcing the package inactive, then restore
# the emulator's original battery state in restore_device_idle/EXIT cleanup.
if ! adb shell dumpsys battery unplug >/dev/null; then
  doze_fail 'A1 could not simulate battery unplug before App Standby'
fi
BATTERY_STATE=$(adb shell dumpsys battery | tr -d '\r') ||
  doze_fail 'A1 could not inspect battery state before App Standby'
if grep -Eq '(AC|USB|Wireless) powered: true' <<<"$BATTERY_STATE"; then
  doze_fail 'A1 emulator still reports external power after battery unplug'
fi
if ! adb shell am set-inactive --user 0 "$PKG" true >/dev/null; then
  doze_fail 'A1 could not set the AAP2 package inactive'
fi

DEEP_STATE=''
for i in $(seq 1 20); do
  DEEP_STATE=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
  if [[ "$DEEP_STATE" == IDLE || "$DEEP_STATE" == IDLE_MAINTENANCE ]]; then break; fi
  sleep 1
done
INACTIVE_STATE=''
for i in $(seq 1 20); do
  INACTIVE_STATE=$(adb shell am get-inactive --user 0 "$PKG" | tr -d '\r')
  if [[ "$INACTIVE_STATE" == *Idle=true* ]]; then break; fi
  sleep 1
done
if [[ "$DEEP_STATE" != IDLE && "$DEEP_STATE" != IDLE_MAINTENANCE ]] || [[ "$INACTIVE_STATE" != *Idle=true* ]]; then
  echo "A1 Doze/App Standby state was not applied: deep=$DEEP_STATE inactive=$INACTIVE_STATE" >&2
  adb shell dumpsys deviceidle >&2 || true
  restore_device_idle
  exit 1
fi

# Keep both restrictions active beyond the SSH keepalive interval.
sleep 60
DEEP_AFTER_WAIT=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
INACTIVE_AFTER_WAIT=$(adb shell am get-inactive --user 0 "$PKG" | tr -d '\r')
if [[ "$DEEP_AFTER_WAIT" != IDLE && "$DEEP_AFTER_WAIT" != IDLE_MAINTENANCE ]] || [[ "$INACTIVE_AFTER_WAIT" != *true* ]]; then
  echo "A1 Doze/App Standby did not remain active: deep=$DEEP_AFTER_WAIT inactive=$INACTIVE_AFTER_WAIT" >&2
  adb shell dumpsys deviceidle >&2 || true
  restore_device_idle
  exit 1
fi
assert_parent_unchanged || doze_fail 'A1 app process changed while Doze/App Standby was active'
if payload_ok; then IDLE_PAYLOAD=available; else IDLE_PAYLOAD=unavailable; fi

# Restore Android state and wait for a real SOCKS CONNECT + HTTP payload.
STARTED=$SECONDS
restore_device_idle
RESTORED_DEEP=''
RESTORED_INACTIVE=''
for i in $(seq 1 20); do
  RESTORED_DEEP=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
  RESTORED_INACTIVE=$(adb shell am get-inactive --user 0 "$PKG" | tr -d '\r')
  if [[ "$RESTORED_DEEP" != IDLE && "$RESTORED_DEEP" != IDLE_MAINTENANCE ]] && [[ "$RESTORED_INACTIVE" == *false* ]]; then break; fi
  sleep 1
done
if [[ "$RESTORED_DEEP" == IDLE || "$RESTORED_DEEP" == IDLE_MAINTENANCE ]] || [[ "$RESTORED_INACTIVE" != *false* ]]; then
  echo "A1 could not restore Doze/App Standby state: deep=$RESTORED_DEEP inactive=$RESTORED_INACTIVE" >&2
  adb shell dumpsys deviceidle >&2 || true
  exit 1
fi
SUCCESS=0
DEADLINE=$((SECONDS + 120))
while [ "$SECONDS" -lt "$DEADLINE" ]; do
  assert_parent_unchanged || doze_fail 'A1 app process changed during Doze recovery'
  if payload_ok; then SUCCESS=1; break; fi
  sleep 1
done
[ "$SUCCESS" = 1 ] || {
  echo 'A1 Doze/App Standby recovery FAILED: no SOCKS5 CONNECT + HTTP payload after leaving idle' >&2
  adb shell ps -A | grep "$PKG" >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  adb shell dumpsys deviceidle >&2 || true
  exit 1
}
DOZE_CHILD_AFTER=$(process_pid "$PKG.transport") || doze_fail 'A1 could not query the transport child after Doze'
single_pid "$DOZE_CHILD_AFTER" || doze_fail "A1 transport child is absent after Doze recovery (pid='$DOZE_CHILD_AFTER')"
assert_parent_unchanged || doze_fail 'A1 app process changed after Doze recovery'
echo "A1 PASS: Doze/App Standby recovery_seconds=$((SECONDS - STARTED)) payload_during_idle=$IDLE_PAYLOAD child=$DOZE_CHILD->$DOZE_CHILD_AFTER"

adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"

# The same a1_3b instrumentation method now records structured network
# snapshots; do not finish it or Android may terminate the app/FGS process.
restore_network_state
NETWORK_READY=0
for i in $(seq 1 120); do
  if adb shell -T "run-as $PKG test -f files/a1-ci-network-monitor-ready" >/dev/null 2>&1; then
    NETWORK_READY=1
    break
  fi
  if ! kill -0 "$TEST_PID" 2>/dev/null; then
    echo 'A1 network snapshot monitor exited before readiness' >&2
    exit 1
  fi
  sleep 1
done
[ "$NETWORK_READY" = 1 ] || {
  echo 'A1 network snapshot instrumentation did not become ready' >&2
  exit 1
}

NETWORK_PARENT_PID=$(process_pid "$PKG") || exit 1
single_pid "$NETWORK_PARENT_PID" || {
  echo "A1 expected one parent process before network transitions, got '$NETWORK_PARENT_PID'" >&2
  exit 1
}
PARENT_PID="$NETWORK_PARENT_PID"
BASE_SNAPSHOT=$(network_snapshot) || exit 1
BASE_KIND=$(network_kind "$BASE_SNAPSHOT")
case "$BASE_KIND" in
  wifi|cellular|ethernet|vpn) ;;
  *)
    echo "A1 no usable default network before transition test: $BASE_SNAPSHOT" >&2
    exit 1
    ;;
esac
# Confirm the effective keepalive policy for this exact fixture account.
PROXY_USER=$(sudo python3 - "$ID" <<'PY'
import json, sys
from pathlib import Path
print(json.loads((Path('/var/lib/aap2/state') / sys.argv[1] / 'metadata.json').read_text())['users']['aap2-proxy']['name'])
PY
)
sudo /usr/sbin/sshd -T -C "user=$PROXY_USER,host=localhost,addr=127.0.0.1,laddr=127.0.0.1,lport=22224" |
  grep -E '^(clientaliveinterval|clientalivecountmax|tcpkeepalive) '
payload_ok || {
  echo 'A1 baseline SOCKS5 payload failed before network transitions' >&2
  exit 1
}
BASE_SNAPSHOT=$(network_sample "baseline") || exit 1
BASE_CHILD_PID=$(process_pid "$PKG.transport") || exit 1
single_pid "$BASE_CHILD_PID"
BASE_ATTEMPTS=$(network_attempts "$BASE_SNAPSHOT")
BASE_GENERATION=$(network_generation "$BASE_SNAPSHOT")
[ -n "$BASE_GENERATION" ] || {
  echo 'A1 no live child generation before network transitions' >&2
  exit 1
}
echo "A1 network baseline transport=$BASE_KIND generation=$BASE_GENERATION"

CELLULAR_AVAILABLE=0
if [ "$BASE_KIND" = wifi ]; then
  adb shell svc data enable >/dev/null 2>&1 || true
  if ! adb shell svc wifi disable >/dev/null; then
    echo 'A1 could not disable Wi-Fi for the handover test' >&2
    exit 1
  fi
  NETWORK_KIND=''
  NONE_STREAK=0
  DEADLINE=$((SECONDS + 60))
  while [ "$SECONDS" -lt "$DEADLINE" ]; do
    SNAPSHOT=$(network_snapshot) || exit 1
    NETWORK_KIND=$(network_kind "$SNAPSHOT")
    case "$NETWORK_KIND" in
      cellular|ethernet|vpn|other) break ;;
      none)
        NONE_STREAK=$((NONE_STREAK + 1))
        [ "$NONE_STREAK" -ge 30 ] && break
        ;;
      *) NONE_STREAK=0 ;;
    esac
    sleep 1
  done
  case "$NETWORK_KIND" in
    cellular)
      CELLULAR_AVAILABLE=1
      wait_network_stopped "$BASE_SNAPSHOT" "$BASE_CHILD_PID" 60 "wifi_to_cellular_child_retired" || exit 1
      wait_payload_after_network "wifi_to_cellular_payload" "$BASE_ATTEMPTS" 240 || exit 1
      CELL_SNAPSHOT=$(network_snapshot) || exit 1
      CELL_ATTEMPTS=$(network_attempts "$CELL_SNAPSHOT")
      CELL_CHILD_PID=$(process_pid "$PKG.transport") || exit 1
      single_pid "$CELL_CHILD_PID"
      adb shell svc wifi enable >/dev/null || exit 1
      wait_network_kind wifi 120 "cellular_to_wifi_network" || exit 1
      wait_network_stopped "$CELL_SNAPSHOT" "$CELL_CHILD_PID" 60 "cellular_to_wifi_child_retired" || exit 1
      wait_payload_after_network "cellular_to_wifi_payload" "$CELL_ATTEMPTS" 240 || exit 1
      ;;
    none)
      network_sample "wifi_network_lost_no_cellular" >/dev/null || exit 1
      wait_network_stopped "$BASE_SNAPSHOT" "$BASE_CHILD_PID" 60 "wifi_child_retired_no_cellular" || exit 1
      if payload_ok; then
        echo 'A1 SOCKS5 payload remained available after Wi-Fi loss without cellular fallback' >&2
        exit 1
      fi
      echo 'A1 INFO: emulator has no cellular default network; Wi-Fi loss/recovery tested, cellular handover unsupported'
      adb shell svc wifi enable >/dev/null || exit 1
      wait_network_kind wifi 120 "wifi_network_restored" || exit 1
      wait_payload_after_network "wifi_payload_restored" "$BASE_ATTEMPTS" 240 || exit 1
      ;;
    ethernet|vpn|other)
      echo "A1 UNSUPPORTED: Wi-Fi disable changed the default to $NETWORK_KIND; no genuine Wi-Fi/mobile handover can be claimed"
      network_sample "wifi_toggle_other_transport" >/dev/null || exit 1
      adb shell svc wifi enable >/dev/null || exit 1
      wait_network_kind wifi 120 "wifi_network_restored" || exit 1
      ;;
    *)
      echo "A1 Wi-Fi disable did not change the default network: $NETWORK_KIND" >&2
      exit 1
      ;;
  esac
elif [ "$BASE_KIND" = cellular ]; then
  CELLULAR_AVAILABLE=1
  adb shell svc wifi disable >/dev/null 2>&1 || true
  wait_network_kind cellular 60 "cellular_default_confirmed" || exit 1
else
  echo "A1 UNSUPPORTED: emulator default transport is $BASE_KIND; Wi-Fi/mobile radio handover is unavailable"
fi

if [ "$CELLULAR_AVAILABLE" = 1 ] && [ "$BASE_KIND" = cellular ]; then
  CELL_SNAPSHOT=$(network_snapshot) || exit 1
  CELL_CHILD_PID=$(process_pid "$PKG.transport") || exit 1
  single_pid "$CELL_CHILD_PID"
  CELL_ATTEMPTS=$(network_attempts "$CELL_SNAPSHOT")
  if ! adb shell svc data disable >/dev/null; then
    echo 'A1 could not disable mobile data on the cellular default network' >&2
    exit 1
  fi
  wait_network_kind none 60 "cellular_data_disabled" || exit 1
  wait_network_stopped "$CELL_SNAPSHOT" "$CELL_CHILD_PID" 60 "cellular_child_retired" || exit 1
  if payload_ok; then
    echo 'A1 SOCKS5 payload remained available after mobile data was disabled' >&2
    exit 1
  fi
  adb shell svc data enable >/dev/null || exit 1
  wait_network_kind cellular 120 "cellular_data_restored" || exit 1
  wait_payload_after_network "cellular_payload_restored" "$CELL_ATTEMPTS" 240 || exit 1
  echo 'A1 PASS: cellular data loss and recovery'
elif [ "$CELLULAR_AVAILABLE" = 1 ] && [ "$BASE_KIND" = wifi ]; then
  # The Wi-Fi -> cellular -> Wi-Fi handover above exercised both active paths.
  echo 'A1 PASS: Wi-Fi/cellular default-network handover and return'
else
  echo 'A1 UNSUPPORTED: emulator exposes no validated cellular default path'
fi

restore_network_state
RESTORED_KIND=''
DEADLINE=$((SECONDS + 120))
while [ "$SECONDS" -lt "$DEADLINE" ]; do
  RESTORED_SNAPSHOT=$(network_snapshot) || exit 1
  RESTORED_KIND=$(network_kind "$RESTORED_SNAPSHOT")
  if [[ "$RESTORED_KIND" == wifi || "$RESTORED_KIND" == cellular ||
        "$RESTORED_KIND" == ethernet || "$RESTORED_KIND" == vpn ]] && payload_ok; then
    break
  fi
  sleep 1
done
[[ "$RESTORED_KIND" == wifi || "$RESTORED_KIND" == cellular ||
   "$RESTORED_KIND" == ethernet || "$RESTORED_KIND" == vpn ]] && payload_ok || {
  echo "A1 SOCKS5 payload did not recover after radio-state restoration: kind=$RESTORED_KIND" >&2
  exit 1
}
BASE_KIND="$RESTORED_KIND"
BASE_SNAPSHOT=$(network_sample "network_baseline_restored") || exit 1
BASE_ATTEMPTS=$(network_attempts "$BASE_SNAPSHOT")
BASE_GENERATION=$(network_generation "$BASE_SNAPSHOT")
[ -n "$BASE_GENERATION" ] || exit 1

# Real Android network loss, distinct from the TCP blackhole above. The
# monitor records default-network capabilities, parent/child resource counts,
# process attempts and the parent-owned retry delay throughout each outage.
run_airplane_outage 30 "airplane-30s" "$BASE_KIND" || exit 1
run_airplane_outage 300 "airplane-5m" "$BASE_KIND" || exit 1
run_airplane_outage 1800 "airplane-30m" "$BASE_KIND" || exit 1

# Memory-pressure callback injection and LMK-like child eviction are separate
# fault types. am send-trim-memory does not create real kernel memory pressure;
# SIGKILL of the exact test child does not claim to be a kernel LMK event.
memory_trim() {
  local process="$1" level="$2" result
  if result=$(timeout 15 adb shell am send-trim-memory --user 0 "$process" "$level" 2>&1); then
    if [[ "$result" == *Error:* || "$result" == *Exception* ]]; then
      echo "A1 trim command returned an error: $process $level: $result" >&2
      return 1
    fi
    echo "A1 trim command accepted process=$process level=$level output=$result"
  else
    # Frameworks can refuse obsolete levels or a level already reached.
    # Record only those explicit refusals; transport/ADB errors are failures.
    case "$result" in
      *"Unknown level"*|*"unknown level"*|*"not supported"*|*"not allowed"*|*"not a valid level"*|*"Unable to set trim level"*|*"not possible to lower"*|*"already at"*|*"already set"*)
        echo "A1 trim command refused process=$process level=$level output=$result"
        ;;
      *)
        echo "A1 unexpected trim command failure process=$process level=$level output=$result" >&2
        return 1
        ;;
    esac
  fi
}
network_sample memory_pressure_before >/dev/null || exit 1
for LEVEL in RUNNING_LOW RUNNING_CRITICAL; do
  memory_trim "$PKG" "$LEVEL" || exit 1
  memory_trim "$PKG.transport" "$LEVEL" || exit 1
done
sleep 5
assert_parent_unchanged
payload_ok || { echo 'A1 SOCKS payload failed after trim-memory requests' >&2; fault_evidence; exit 1; }
network_sample memory_pressure_after >/dev/null || exit 1
echo 'A1 PASS: trim-memory requests completed; parent and real SOCKS payload survived (callback delivery recorded separately)'

# Start from a healthy generation, with the unchanged supervisor. Do not
# restart the server or release the instrumentation to achieve recovery.
LMK_BEFORE=$(network_sample lmk_before) || exit 1
LMK_GENERATION=$(network_generation "$LMK_BEFORE")
[ -n "$LMK_GENERATION" ] || exit 1
LMK_OLD=$(process_pid "$PKG.transport")
single_pid "$LMK_OLD"
assert_parent_unchanged
[ "$LMK_OLD" != "$PARENT_PID" ]
payload_ok
if ! adb shell -T "test \"\$(pidof $PKG.transport)\" = \"$LMK_OLD\" && test \"\$(pidof $PKG)\" = \"$PARENT_PID\" && kill -KILL $LMK_OLD"; then
  echo 'A1 LMK-like child-only fault injection failed' >&2
  fault_evidence
  exit 1
fi
LMK_START=$SECONDS
LMK_DEADLINE=$((SECONDS + 120))
LMK_NEW=''
while [ "$SECONDS" -lt "$LMK_DEADLINE" ]; do
  assert_parent_unchanged
  CURRENT_CHILD=$(process_pid "$PKG.transport") || exit 1
  if [ -n "$CURRENT_CHILD" ] && ! single_pid "$CURRENT_CHILD"; then
    echo "A1 overlapping children after LMK-like eviction: $CURRENT_CHILD" >&2
    exit 1
  fi
  LMK_SAMPLE=$(network_sample lmk_recovering) || exit 1
  if single_pid "$CURRENT_CHILD" && [ "$CURRENT_CHILD" != "$LMK_OLD" ] &&
     payload_ok && [ "$(process_pid "$PKG.transport")" = "$CURRENT_CHILD" ]; then
    LMK_NEW="$CURRENT_CHILD"
    break
  fi
  sleep 1
done
[ -n "$LMK_NEW" ] || { echo 'A1 LMK-like recovery failed' >&2; fault_evidence; exit 1; }
LMK_PAYLOAD_SECONDS=$((SECONDS - LMK_START))
# Allow the asynchronous structured heartbeat to catch up to the data plane.
LMK_SETTLED=0
for i in $(seq 1 20); do
  assert_parent_unchanged
  [ "$(process_pid "$PKG.transport")" = "$LMK_NEW" ] || exit 1
  LMK_AFTER=$(network_snapshot) || exit 1
  # A new process can reuse the same local generation ID. The shell has
  # verified the different, stable child PID; the parent counter and fresh
  # retirement distinguish this attempt even when both IDs are 1.
  if python3 - "$LMK_BEFORE" "$LMK_AFTER" <<'PY' >/dev/null
import json, sys
before, after = map(json.loads, sys.argv[1:])
retired = after.get("last_retirement_wall_ms")
sys.exit(not (after.get("phase") == "READY" and after.get("generation_id") is not None
              and after["process_attempts"] == before["process_attempts"] + 1
              and retired is not None
              and retired > (before.get("last_retirement_wall_ms") or 0)
              and retired >= before["wall_ms"]
              and after.get("socks_free") == after.get("socks_limit") == 64))
PY
  then
    LMK_SETTLED=1
    break
  fi
  sleep 1
done
[ "$LMK_SETTLED" = 1 ] || {
  echo "A1 LMK-like attempt/retirement/slot check failed: before=$LMK_BEFORE after=$LMK_AFTER" >&2
  fault_evidence
  exit 1
}
# Observe a stable replacement beyond one base retry interval.
sleep 15
assert_parent_unchanged
[ "$(process_pid "$PKG.transport")" = "$LMK_NEW" ]
payload_ok
network_sample lmk_after >/dev/null || exit 1
echo "A1 PASS: LMK-like SIGKILL child=$LMK_OLD->$LMK_NEW payload_recovery_seconds=$LMK_PAYLOAD_SECONDS"

# Optional unattended soak keeps the same enrollment, parent and monitor.
if [ "$SOAK_SECONDS" -gt 0 ]; then
  source "$ROOT/scripts/ci-a1-soak.sh"
  run_transport_soak
fi

# Release the monitor only after all network and memory-pressure checks pass.
adb shell -T "run-as $PKG touch files/a1-ci-network-monitor-release"
wait "$TEST_PID"
adb shell -T "run-as $PKG cat files/a1-ci-network-snapshots.jsonl" > "$NETWORK_MONITOR_FILE"
python3 - "$NETWORK_MONITOR_FILE" <<'PY'
import json, sys
items = [json.loads(line) for line in open(sys.argv[1], encoding="utf-8") if line.strip()]
delays = [int(item["retry_delay_ms"]) for item in items if item.get("retry_delay_ms") is not None]
if not items:
    raise SystemExit("A1 network monitor produced no structured samples")
if any(delay > 120_000 for delay in delays):
    raise SystemExit("A1 retry delay exceeded the 120-second cap")
if 120_000 not in delays:
    raise SystemExit("A1 30-minute outage did not exercise the 120-second retry cap")
print("A1 PASS: network monitor samples={} max_retry_delay_ms={}".format(len(items), max(delays or [0])))
PY
# Inspect valid resource counts, checkpoint stability and the post-READY
# retry from the same structured history. Never infer callback delivery from
# the shell command or infer kernel LMK behavior from a SIGKILL.
python3 - "$NETWORK_FILE" "$NETWORK_MONITOR_FILE" <<'PY'
import json, sys
def read(path):
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]
rows, monitor = map(read, sys.argv[1:])
# Optional soak has its own active/settled resource gate. This analyzer
# covers only the original network/LMK phase.
rows = [r for r in rows if not r["host_label"].startswith("soak_")]
by_label = {r["host_label"]: r for r in rows}
def metrics(row, role):
    v = row[role + "_rss_threads_fds"]
    if v in ("absent", "gone"):
        return None
    result = tuple(map(int, v.split(",")))
    if len(result) != 3 or min(result) <= 0:
        raise SystemExit("A1 invalid resource count: " + repr(row["host_label"]) + " " + role)
    return result
for role in ("parent", "child"):
    base = metrics(by_label["baseline"], role)
    end = metrics(by_label["lmk_after"], role)
    samples = [m for row in rows if (m := metrics(row, role)) is not None]
    if base is None or end is None or not samples:
        raise SystemExit("A1 missing resource baseline/end for " + role)
    high = tuple(max(m[i] for m in samples) for i in range(3))
    # Same thread/FD high-water tripwires as the existing churn analyzer.
    # RSS is observational over this short network/pressure series.
    if high[1] > base[1] + 8 or high[2] > base[2] + 24:
        raise SystemExit("A1 network resource tripwire: {} base={} max={}".format(role, base, high))
    print("A1 NETWORK RESOURCES {} rss/threads/fds base={} end={} max={}".format(role, base, end, high))
before, after = by_label["lmk_before"], by_label["lmk_after"]
retired = after.get("last_retirement_wall_ms")
if (after["process_attempts"] != before["process_attempts"] + 1
        or after["parent_pid"] != before["parent_pid"]
        or not after["child_pid"] or after["child_pid"] == before["child_pid"]
        or after.get("generation_id") is None or after["phase"] != "READY"
        or retired is None or retired <= (before.get("last_retirement_wall_ms") or 0)
        or retired < before["wall_ms"]
        or after.get("socks_free") != after.get("socks_limit") or after.get("socks_free") != 64):
    raise SystemExit("A1 LMK-like replacement did not remain stable")
retries = [r["retry_delay_ms"] for r in monitor
           if before["elapsed_ms"] <= r["elapsed_ms"] <= after["elapsed_ms"]
           and r.get("retry_delay_ms") is not None]
if not retries or any(d != 5000 for d in retries):
    raise SystemExit("A1 expected base 5-second retry after READY child eviction: " + repr(retries))
trim_before, trim_after = by_label["memory_pressure_before"], by_label["memory_pressure_after"]
print("A1 parent trim callbacks count={}->{} last_level={}".format(
    trim_before["trim_callback_count"], trim_after["trim_callback_count"], trim_after["trim_last_level"]))
print("A1 PASS: network resource tripwires and LMK-like 5-second base retry")
PY

timeout 30 adb unroot
timeout 30 adb wait-for-device
[ "$(adb shell id -u | tr -d '\r')" = 2000 ]
FAULT_ADB_ROOT=0

# A real FBE cold reboot: test no user unlock and no adb reverse repair.
# Clear old process logs so the child-process Direct Boot marker is unambiguous.
adb logcat -c
adb shell locksettings set-pin --user 0 2468
adb reboot
timeout 180 adb wait-for-device
BOOTED=0
for i in $(seq 1 120); do
  if [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; then BOOTED=1; break; fi
  sleep 1
done
[ "$BOOTED" = 1 ] || { echo 'Android cold boot did not finish' >&2; exit 1; }
USER_STATE=$(adb shell am get-started-user-state 0 | tr -d '\r')
[ "$USER_STATE" = RUNNING_LOCKED ] ||
  { echo "User not locked before first unlock: $USER_STATE" >&2; exit 1; }

# The debug receiver is declared in :transport, not the main process.
# It signs with the existing key during LOCKED_BOOT_COMPLETED and never creates one.
TRANSPORT_BOOT=0
for i in $(seq 1 30); do
  LOGS=$(adb logcat -d -s AAP2-TRANSPORT-P0)
  if grep -q 'DIRECT_BOOT_KEYSTORE_FAILED' <<<"$LOGS"; then
    echo 'Transport child cannot use the existing Keystore identity before unlock' >&2
    echo "$LOGS" >&2
    exit 1
  fi
  if grep -q 'DIRECT_BOOT_KEYSTORE_OK' <<<"$LOGS"; then
    TRANSPORT_BOOT=1
    break
  fi
  sleep 1
done
[ "$TRANSPORT_BOOT" = 1 ] || {
  echo 'No transport-process Direct Boot Keystore result before unlock' >&2
  adb logcat -d -s AAP2-TRANSPORT-P0 >&2
  exit 1
}
echo 'A1 PASS: :transport process used the existing Keystore identity before first unlock'

SUCCESS=0
for i in $(seq 1 50); do
  USER_STATE=$(adb shell am get-started-user-state 0 | tr -d '\r')
  [ "$USER_STATE" = RUNNING_LOCKED ] ||
    { echo "User unlocked during Direct Boot test: $USER_STATE" >&2; exit 1; }
  BODY=$(curl --noproxy '' --silent --max-time 4 \
    --proxy "socks5h://127.0.0.1:$PORT" \
    http://10.0.2.2:18887/ 2>/dev/null || true)
  if [ "$BODY" = "AAP2-A1-E2E-OK" ]; then SUCCESS=1; break; fi
  sleep 2
done
[ "$SUCCESS" = 1 ] || { echo 'A1 SOCKS5 failed before first unlock' >&2; exit 1; }
echo 'A1 PASS: cold reboot pre-unlock Keystore SSH -R / SOCKS5 / HTTP'

sudo env GITHUB_ACTIONS="${GITHUB_ACTIONS:-}" AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
