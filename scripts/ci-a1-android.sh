#!/usr/bin/env bash
# Disposable Android emulator -> host loopback OpenSSH S2; no adb reverse.
# This modifies only an ephemeral CI runner, NEVER a real Android device.
set -euo pipefail
umask 077

[ "${GITHUB_ACTIONS:-}" = true ] && [ "${AAP2_A1_DISPOSABLE:-}" = YES ] ||
  { echo 'A1 test refuses non-disposable runner' >&2; exit 2; }

ROOT="$PWD"
SERVER="$ROOT/server"
FIXTURE="$ROOT/scripts/ci-a1-server.sh"
PKG=net.isaeff.android.asproxy2
RUNNER="${PKG}.test/androidx.test.runner.AndroidJUnitRunner"
TEST=net.isaeff.android.asproxy.A1EnrollmentIntegrationTest
TRANSPORT_TEST=net.isaeff.android.asproxy.TransportProcessBoundaryTest
STATE=/tmp/aap2-a1-ci

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" init
adb install -r app/build/outputs/apk/github/debug/app-github-debug.apk >/dev/null
adb install -r app/build/outputs/apk/androidTest/github/debug/app-github-debug-androidTest.apk >/dev/null
# MainActivity requests notification permission on Android 13+. Grant it on
# the disposable CI emulator before the first Activity launch so the system
# permission dialog cannot steal the Compose test's initial window.
SDK_LEVEL=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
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
  local output
  output=$(timeout 180 adb shell am instrument -w \
    -e class "${test_class}#${method}" "$RUNNER")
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
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" invite
SETUP_USER=$(sudo sed -n 's/^Setup username: //p' "$STATE/invite.txt")
DISPLAY_CODE=$(sudo sed -n 's/^Phone activation code (type digits only): //p' "$STATE/invite.txt")
CODE="${DISPLAY_CODE//-/}"
PIN="${CODE:6:10}"
FINGERPRINT=$(sudo ssh-keygen -lf /etc/ssh/ssh_host_ecdsa_key.pub -E sha256 | awk '{print $2}')
[ "${#PIN}" = 10 ] && [ "${#CODE}" = 18 ] && [ -n "$SETUP_USER" ] && [ -n "$FINGERPRINT" ] || exit 1
unset DISPLAY_CODE
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" expire
printf '%s\n%s\n%s\n' "$SETUP_USER" "$PIN" "$FINGERPRINT" |
  adb shell -T "run-as $PKG sh -c 'mkdir -p files && umask 077 && cat > files/a1-ci-expired-invitation && chmod 600 files/a1-ci-expired-invitation'"
unset PIN CODE
run_test a1_1b_expiredPinCannotCreatePendingProfile

# Invitation is created AFTER emulator boots. PIN is kept only in a
# root-owned file and the debug application's temporary test sandbox.
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" invite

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

# Always restore forced Doze and App Standby state, including early failures.
restore_device_idle() {
  adb shell dumpsys deviceidle unforce >/dev/null 2>&1 || true
  adb shell am set-inactive "$PKG" false >/dev/null 2>&1 || true
}

cleanup() {
  restore_device_idle || true
  clear_blackhole || true
  if [ "${FAULT_ADB_ROOT:-0}" = 1 ]; then
    timeout 30 adb unroot >/dev/null 2>&1 || true
  fi
  # Release either instrumentation process on earlier failure.
  adb shell -T "run-as $PKG sh -c 'touch files/a1-ci-ui-verified-go; touch files/a1-ci-ui-release; touch files/a1-ci-release-test; touch files/a1-ci-release-upgrade-test; touch files/a1-ci-release-disconnect-test'" \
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
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES \
  sh "$FIXTURE" "$SERVER" assert-not-uploaded
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES \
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
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES \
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
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES \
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
sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" approve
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
run_test measureActiveTransportChildWhileParentForegroundServiceRuns "$TRANSPORT_TEST"
# The enrolled foreground supervisor already owns :transport. Stop it cleanly
# before standalone lifecycle tests so they do not race or steal its Binder
# ownership; then explicitly reconnect with the same profile and Keystore key.
run_test stopForegroundSupervisorBeforeStandaloneChildLifecycleTests "$TRANSPORT_TEST"
run_test childIsSeparateSameUidProcessAndCanReadExistingKeystoreIdentity "$TRANSPORT_TEST"
run_test childRejectsStaleGenerationAndSecondParentAttachment "$TRANSPORT_TEST"
run_test androidRebindsAfterChildDeathAndParentMustUnbindTheNewInstance "$TRANSPORT_TEST"
run_test repeatedBindUnbindCyclesReleaseEveryChildProcess "$TRANSPORT_TEST"
run_test blockedWorkerDoesNotPreventStopAndEmergencyWatchdog "$TRANSPORT_TEST"
run_test childSelfTerminatesWhenItsParentLifetimeTokenDies "$TRANSPORT_TEST"
run_test resumeForegroundSupervisorAfterStandaloneChildLifecycleTests "$TRANSPORT_TEST"
# Emit process metrics from instrumentation; log text is diagnostic only and
# is never used by CI as a state oracle. Require the measurements to be present
# so a green process-boundary suite cannot silently omit its feasibility data.
TRANSPORT_LOGS=$(adb logcat -d -s AAP2-TRANSPORT-P0)
printf '%s\n' "$TRANSPORT_LOGS"
for marker in 'TEST_ATTACH_BIND_MS=' 'CHILD_PSS_KB=' 'CHILD_IMPORTANCE=' 'BLOCKED_WORKER_STOP_TO_DEATH_MS='; do
  grep -q "$marker" <<<"$TRANSPORT_LOGS" || {
    echo "Missing transport process measurement: $marker" >&2
    exit 1
  }
done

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
  output=$(timeout 5 adb shell -T "p=/proc/$pid; test -r \"\$p/status\" || exit 1; rss=\$(awk '\$1 == \"VmRSS:\" {print \$2}' \"\$p/status\"); threads=\$(awk '\$1 == \"Threads:\" {print \$2}' \"\$p/status\"); fds=\$(ls \"\$p/fd\" 2>/dev/null | wc -l); printf '%s,%s,%s\n' \"\$rss\" \"\$threads\" \"\$fds\"") || return 1
  output=$(tr -d '\r ' <<<"$output")
  [[ "$output" =~ ^[0-9]+,[0-9]+,[0-9]+$ ]] || {
    echo "A1 invalid /proc metrics for PID $pid: $output" >&2
    return 1
  }
  printf '%s' "$output"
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

# Exercise the real foreground supervisor through forced deep Doze and App
# Standby. The emulator state is verified, then restored even on test failure.
# No Activity, instrumentation runner, Connect action or manual app interaction
# is used to recover the tunnel.
restore_device_idle
DOZE_PARENT=$(process_pid "$PKG")
DOZE_CHILD=$(process_pid "$PKG.transport")
single_pid "$DOZE_PARENT"
single_pid "$DOZE_CHILD"
assert_parent_unchanged
payload_ok

if ! adb shell dumpsys deviceidle force-idle; then
  echo 'A1 could not force Android into deep Doze' >&2
  adb shell dumpsys deviceidle >&2 || true
  exit 1
fi
if ! adb shell am set-inactive "$PKG" true; then
  echo 'A1 could not set the AAP2 package inactive' >&2
  adb shell dumpsys deviceidle >&2 || true
  exit 1
fi

DEEP_STATE=''
for i in $(seq 1 20); do
  DEEP_STATE=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
  if [[ "$DEEP_STATE" == IDLE || "$DEEP_STATE" == IDLE_MAINTENANCE ]]; then
    break
  fi
  sleep 1
done
INACTIVE_STATE=$(adb shell am get-inactive "$PKG" | tr -d '\r')
if [[ "$DEEP_STATE" != IDLE && "$DEEP_STATE" != IDLE_MAINTENANCE ]] ||
   ! grep -Eiq '(^|:[[:space:]]*)true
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

# R14 is a release gate: both directional EOF cases must pass through the
# real Android JSch reverse-forward channel and the controlled target.
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2; then
  echo 'RC3 R14 half-close failed; capture evidence before recovery' >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl <<'PY' >/dev/null 2>&1
import json, sys
with open(sys.argv[1]) as source:
    modes = {row['mode'] for row in map(json.loads, source)
             if row['event'] == 'target_verified'}
assert modes == {'client_first', 'target_first'}, modes
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
if [ "$TARGET_EVIDENCE" != 1 ]; then
  echo 'RC3 R14 target-side evidence missing for one or both directions' >&2
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 R14 PASS: both half-close directions verified at client and target'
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
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect &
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
adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"
wait "$TEST_PID"
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'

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

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
 <<<"$INACTIVE_STATE"; then
  echo "A1 Doze/App Standby state was not applied: deep=$DEEP_STATE inactive=$INACTIVE_STATE" >&2
  adb shell dumpsys deviceidle >&2 || true
  restore_device_idle
  exit 1
fi

# Keep both restrictions active beyond the SSH keepalive timeout window.
sleep 60
DEEP_AFTER_WAIT=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
INACTIVE_AFTER_WAIT=$(adb shell am get-inactive "$PKG" | tr -d '\r')
if [[ "$DEEP_AFTER_WAIT" != IDLE && "$DEEP_AFTER_WAIT" != IDLE_MAINTENANCE ]] ||
   ! grep -Eiq '(^|:[[:space:]]*)true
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

# R14 is a release gate: both directional EOF cases must pass through the
# real Android JSch reverse-forward channel and the controlled target.
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2; then
  echo 'RC3 R14 half-close failed; capture evidence before recovery' >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl <<'PY' >/dev/null 2>&1
import json, sys
with open(sys.argv[1]) as source:
    modes = {row['mode'] for row in map(json.loads, source)
             if row['event'] == 'target_verified'}
assert modes == {'client_first', 'target_first'}, modes
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
if [ "$TARGET_EVIDENCE" != 1 ]; then
  echo 'RC3 R14 target-side evidence missing for one or both directions' >&2
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 R14 PASS: both half-close directions verified at client and target'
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
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect &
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
adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"
wait "$TEST_PID"
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'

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

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
 <<<"$INACTIVE_AFTER_WAIT"; then
  echo "A1 Doze/App Standby did not remain active: deep=$DEEP_AFTER_WAIT inactive=$INACTIVE_AFTER_WAIT" >&2
  adb shell dumpsys deviceidle >&2 || true
  restore_device_idle
  exit 1
fi

if payload_ok; then
  IDLE_PAYLOAD=available
else
  IDLE_PAYLOAD=unavailable
fi

# Unforce deep idle and clear App Standby before requiring end-to-end recovery.
STARTED=$SECONDS
restore_device_idle
RESTORED_DEEP=''
RESTORED_INACTIVE=''
for i in $(seq 1 20); do
  RESTORED_DEEP=$(adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1)
  RESTORED_INACTIVE=$(adb shell am get-inactive "$PKG" | tr -d '\r')
  if [[ "$RESTORED_DEEP" != IDLE && "$RESTORED_DEEP" != IDLE_MAINTENANCE ]] &&
     grep -Eiq '(^|:[[:space:]]*)false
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

# R14 is a release gate: both directional EOF cases must pass through the
# real Android JSch reverse-forward channel and the controlled target.
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2; then
  echo 'RC3 R14 half-close failed; capture evidence before recovery' >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl <<'PY' >/dev/null 2>&1
import json, sys
with open(sys.argv[1]) as source:
    modes = {row['mode'] for row in map(json.loads, source)
             if row['event'] == 'target_verified'}
assert modes == {'client_first', 'target_first'}, modes
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
if [ "$TARGET_EVIDENCE" != 1 ]; then
  echo 'RC3 R14 target-side evidence missing for one or both directions' >&2
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 R14 PASS: both half-close directions verified at client and target'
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
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect &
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
adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"
wait "$TEST_PID"
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'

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

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
 <<<"$RESTORED_INACTIVE"; then
    break
  fi
  sleep 1
done
if [[ "$RESTORED_DEEP" == IDLE || "$RESTORED_DEEP" == IDLE_MAINTENANCE ]] ||
   ! grep -Eiq '(^|:[[:space:]]*)false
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

# R14 is a release gate: both directional EOF cases must pass through the
# real Android JSch reverse-forward channel and the controlled target.
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2; then
  echo 'RC3 R14 half-close failed; capture evidence before recovery' >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl <<'PY' >/dev/null 2>&1
import json, sys
with open(sys.argv[1]) as source:
    modes = {row['mode'] for row in map(json.loads, source)
             if row['event'] == 'target_verified'}
assert modes == {'client_first', 'target_first'}, modes
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
if [ "$TARGET_EVIDENCE" != 1 ]; then
  echo 'RC3 R14 target-side evidence missing for one or both directions' >&2
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 R14 PASS: both half-close directions verified at client and target'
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
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect &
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
adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"
wait "$TEST_PID"
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'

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

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
 <<<"$RESTORED_INACTIVE"; then
  echo "A1 could not restore Doze/App Standby state: deep=$RESTORED_DEEP inactive=$RESTORED_INACTIVE" >&2
  adb shell dumpsys deviceidle >&2 || true
  exit 1
fi

SUCCESS=0
DEADLINE=$((SECONDS + 120))
while [ "$SECONDS" -lt "$DEADLINE" ]; do
  assert_parent_unchanged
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
DOZE_CHILD_AFTER=$(process_pid "$PKG.transport")
single_pid "$DOZE_CHILD_AFTER"
assert_parent_unchanged
echo "A1 PASS: Doze/App Standby recovery_seconds=$((SECONDS - STARTED)) payload_during_idle=$IDLE_PAYLOAD child=$DOZE_CHILD->$DOZE_CHILD_AFTER"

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

# R14 is a release gate: both directional EOF cases must pass through the
# real Android JSch reverse-forward channel and the controlled target.
if ! python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2; then
  echo 'RC3 R14 half-close failed; capture evidence before recovery' >&2
  sudo aap2ctl probe "$ID" --json >&2 || true
  adb logcat -d -s AAP2-DIAG:I | tail -100 >&2 || true
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
TARGET_EVIDENCE=0
for i in $(seq 1 50); do
  if python3 - /tmp/aap2-rc3-target.jsonl <<'PY' >/dev/null 2>&1
import json, sys
with open(sys.argv[1]) as source:
    modes = {row['mode'] for row in map(json.loads, source)
             if row['event'] == 'target_verified'}
assert modes == {'client_first', 'target_first'}, modes
PY
  then
    TARGET_EVIDENCE=1
    break
  fi
  sleep 0.2
done
if [ "$TARGET_EVIDENCE" != 1 ]; then
  echo 'RC3 R14 target-side evidence missing for one or both directions' >&2
  tail -80 /tmp/aap2-rc3-target.jsonl >&2
  exit 1
fi
echo 'RC3 R14 PASS: both half-close directions verified at client and target'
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
run_test a1_3b_packageReplaceNeverOverridesExplicitDisconnect &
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
adb shell -T "run-as $PKG touch files/a1-ci-release-disconnect-test"
wait "$TEST_PID"
echo 'A1 PASS: explicit Disconnect suppresses update auto-restart; explicit Connect resumes'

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

sudo env GITHUB_ACTIONS=true AAP2_A1_DISPOSABLE=YES sh "$FIXTURE" "$SERVER" revoke
sleep 2
if curl --noproxy '' --silent --max-time 3 \
   --proxy "socks5h://127.0.0.1:$PORT" \
   http://10.0.2.2:18887/ >/dev/null 2>&1; then
  echo 'A1 ERROR: transport survived server revoke' >&2
  exit 1
fi
echo "A1 PASS: server revoke killed Android reverse SOCKS listener"

# Both instrumentation sessions already finished; revoke tested last.
