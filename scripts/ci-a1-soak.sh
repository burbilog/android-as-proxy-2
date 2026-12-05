#!/usr/bin/env bash
# Sourced only by the disposable A1 E2E harness, with its cleanup trap,
# root adbd, live structured monitor and existing server enrollment.
# No production configuration or app code changes.
soak_now() {
  python3 -c 'import time; print(int(time.monotonic()))'
}

soak_event() {
  printf '%s\t%s\n' "$(( $(soak_now) - SOAK_START ))" "$*" | tee -a "$SOAK_DIR/events.tsv"
}

soak_sample() {
  network_sample "soak_$1" >/dev/null
}

soak_ready() {
  local deadline=$(( $(soak_now) + 120 )) snapshot
  while [ "$(soak_now)" -lt "$deadline" ]; do
    assert_parent_unchanged || return 1
    snapshot=$(network_snapshot) || return 1
    if python3 - "$snapshot" <<'PY'
import json, sys
s = json.loads(sys.argv[1])
sys.exit(not (s.get("phase") == "READY" and s.get("socks_free") == s.get("socks_limit") == 64))
PY
    then
      return 0
    fi
    sleep 1
  done
  echo 'A1 soak: READY/full capacity not restored' >&2
  return 1
}

# Inventory actual Linux thread names. Do not mistake cached idle workers
# for stuck SSH channels, and do not accept a missing /proc read.
soak_threads() {
  local label="$1" pid
  pid=$(process_pid "$PKG.transport") || return 1
  single_pid "$pid" || return 1
  timeout 10 adb shell -T "for f in /proc/$pid/task/*/comm; do cat \"\$f\" || exit 1; done" |
    tr -d '\r' > "$SOAK_DIR/$label.threads.txt" || return 1
  [ -s "$SOAK_DIR/$label.threads.txt" ] || return 1
  [ "$(process_pid "$PKG.transport")" = "$pid" ] || return 1
}

soak_r14() {
  local label="$1" prefix="$SOAK_DIR/$1" ok=1 evidence=0 i
  # One fresh synthetic target/log per batch, so operation IDs cannot
  # collide with earlier observations. Do not restart SSH or the app.
  python3 "$ROOT/scripts/rc3-chaos.py" serve > "$prefix.target.jsonl" 2>&1 &
  CHAOS_PID=$!
  for i in $(seq 1 50); do
    if grep -q '"event": "target_ready"' "$prefix.target.jsonl"; then break; fi
    kill -0 "$CHAOS_PID" || return 1
    sleep 0.1
  done
  grep -q '"event": "target_ready"' "$prefix.target.jsonl" || return 1
  sudo timeout --signal=INT 360 sh -c 'printf "%s\n" "$$" >&2; exec tcpdump "$@"' sh \
    -i lo -nn -tt -S -l -s 96 "tcp and (port $PORT or port 18888)" \
    > "$prefix.tcp.txt" 2> "$prefix.tcp.stderr" &
  R14_TRACE_JOB=$!
  R14_CAPTURE_PID=''
  for i in $(seq 1 50); do
    R14_CAPTURE_PID=$(head -n 1 "$prefix.tcp.stderr" || true)
    if single_pid "$R14_CAPTURE_PID" && grep -q 'listening on lo' "$prefix.tcp.stderr"; then break; fi
    sleep 0.1
  done
  single_pid "$R14_CAPTURE_PID" && grep -q 'listening on lo' "$prefix.tcp.stderr" || return 1
  python3 "$ROOT/scripts/rc3-chaos.py" half-close --port "$PORT" --target 10.0.2.2 \
    --half-close-rounds 20 > "$prefix.client.jsonl" || ok=0
  for i in $(seq 1 50); do
    if python3 - "$prefix.target.jsonl" <<'PY'
import json, sys
from collections import Counter
expected = Counter((0xFFFFFFFE - 2*i, "client_first") for i in range(20))
expected.update((0xFFFFFFFF - 2*i, "target_first") for i in range(20))
with open(sys.argv[1]) as source:
    observed = Counter((r["op"], r["mode"]) for r in map(json.loads, source)
                       if r["event"] == "target_verified")
sys.exit(observed != expected)
PY
    then evidence=1; break; fi
    sleep 0.2
  done
  stop_r14_trace
  if [ "$ok" != 1 ] || [ "$evidence" != 1 ]; then
    adb logcat -d -s AAP2-DIAG:I > "$prefix.android-diag.txt" || true
    fault_evidence
    soak_event "FAIL R14 $label client=$ok target=$evidence"
    return 1
  fi
  kill "$CHAOS_PID"
  wait "$CHAOS_PID" || true
  CHAOS_PID=''
  soak_event "PASS R14 $label pairs=20"
  # The SOCKS executor has 128 bounded workers with a 60-second core
  # idle timeout. Sample the burst, then leave the data plane untouched
  # for 75 seconds before checking the same child and empty registry.
  local settled_pid
  settled_pid=$(process_pid "$PKG.transport")
  single_pid "$settled_pid"
  soak_threads "$label.burst"
  soak_sample "r14_${label}_burst"
  sleep 75
  assert_parent_unchanged
  [ "$(process_pid "$PKG.transport")" = "$settled_pid" ]
  soak_threads "$label.idle"
  soak_sample "r14_${label}_idle"
  python3 - "$SOAK_DIR/$label.idle.threads.txt" "$NETWORK_FILE" <<'PY'
import json, sys
names = open(sys.argv[1]).read().splitlines()
# Linux comm is truncated to 15 characters; numeric worker names retain
# their AAP2-socks- prefix. Listener and scanner are deliberately excluded.
workers = [n for n in names if n.startswith("AAP2-socks-") and n[11:12].isdigit()]
assert not workers, ("SOCKS pool threads did not expire", workers)
with open(sys.argv[2]) as source:
    row = json.loads(list(source)[-1])
assert row["phase"] == "READY" and row["socks_free"] == row["socks_limit"] == 64
assert row["socks_tasks"] == 0 and row["forwarded_sockets"] == 0
PY
  soak_event "PASS idle $label workers=0"
}

soak_kill() {
  local old before after
  old=$(process_pid "$PKG.transport")
  single_pid "$old"
  before=$(network_snapshot)
  adb shell -T "test \"\$(pidof $PKG.transport)\" = \"$old\" && test \"\$(pidof $PKG)\" = \"$PARENT_PID\" && kill -KILL $old"
  await_replacement_payload "$old"
  soak_ready
  after=$(network_snapshot)
  python3 - "$before" "$after" <<'PY'
import json, sys
before, after = map(json.loads, sys.argv[1:])
sys.exit(after["process_attempts"] != before["process_attempts"] + 1)
PY
}

soak_blackhole() {
  local old current deadline
  old=$(process_pid "$PKG.transport")
  single_pid "$old"
  sudo iptables -I INPUT 1 "${BLACKHOLE_RULE[@]}"
  deadline=$(( $(soak_now) + 100 ))
  while [ "$(soak_now)" -lt "$deadline" ]; do
    assert_parent_unchanged
    current=$(process_pid "$PKG.transport")
    if [ -n "$current" ]; then single_pid "$current"; fi
    soak_sample "blackhole_$(soak_now)"
    if [ "$current" != "$old" ]; then break; fi
    sleep 5
  done
  [ "$current" != "$old" ]
  sudo iptables -C INPUT "${BLACKHOLE_RULE[@]}"
  if payload_ok; then echo 'A1 soak: payload succeeded during blackhole' >&2; return 1; fi
  clear_blackhole
  await_replacement_payload "$old"
  soak_ready
}

# Capture both state oracles, plus the full Android dumps on failure.
# Never re-force idle during the required observation interval.
soak_idle_state() {
  local label="$1" deep inactive battery
  deep=$(timeout 10 adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1) || return 1
  inactive=$(timeout 10 adb shell am get-inactive --user 0 "$PKG" | tr -d '\r') || return 1
  battery=$(timeout 10 adb shell dumpsys battery | tr -d '\r' |
    awk '/(AC|USB|Wireless|Dock) powered:/ {print}') || return 1
  printf '%s\t%s\tdeep=%s\tinactive=%s\tpower=%s\n' \
    "$(( $(soak_now) - SOAK_START ))" "$label" "$deep" "$inactive" "$(tr '\n' ';' <<<"$battery")" |
    tee -a "$SOAK_DIR/doze-states.tsv"
  [[ "$deep" == IDLE || "$deep" == IDLE_MAINTENANCE ]] &&
    [[ "$inactive" == *Idle=true* ]] &&
    [ -n "$battery" ] && ! grep -q 'powered: true' <<<"$battery"
}

soak_doze_fail() {
  local reason="$1" prefix="$SOAK_DIR/doze-failure-$(soak_now)"
  soak_event "FAIL doze $reason"
  timeout 15 adb shell dumpsys deviceidle > "$prefix.deviceidle.txt" 2>&1 || true
  timeout 15 adb shell dumpsys battery > "$prefix.battery.txt" 2>&1 || true
  timeout 15 adb shell am get-inactive --user 0 "$PKG" > "$prefix.inactive.txt" 2>&1 || true
  timeout 15 adb shell am get-standby-bucket --user 0 "$PKG" > "$prefix.bucket.txt" 2>&1 || true
  timeout 20 adb shell dumpsys usagestats appstandby > "$prefix.appstandby.txt" 2>&1 || true
  timeout 15 adb logcat -d -s AAP2-DIAG:I > "$prefix.android-diag.txt" 2>&1 || true
  network_sample "soak_doze_failure" > "$prefix.snapshot.json" 2>&1 || true
  fault_evidence
  exit 1
}

soak_doze() {
  local deadline hold_start deep inactive stable_since now
  # Match the order in the original, validated A1 Doze scenario.
  timeout 10 adb shell dumpsys deviceidle force-idle >/dev/null ||
    soak_doze_fail force-idle
  timeout 10 adb shell dumpsys battery unplug >/dev/null ||
    soak_doze_fail battery-unplug
  # App Standby updates and battery broadcasts are asynchronous. On API 34
  # run #444 saw Idle=true followed by Idle=false just 67 ms later, while
  # deep Doze stayed forced and all external power flags were false.
  # Allow the setup to settle before the measurement; never reapply a
  # restriction after the hold has begun.
  sleep 5
  deadline=$(( $(soak_now) + 30 ))
  stable_since=-1
  timeout 10 adb shell am set-inactive --user 0 "$PKG" true >/dev/null ||
    soak_doze_fail set-inactive
  while [ "$(soak_now)" -lt "$deadline" ]; do
    assert_parent_unchanged || soak_doze_fail parent-changed-during-entry
    if soak_idle_state entering; then
      now=$(soak_now)
      if [ "$stable_since" = -1 ]; then stable_since=$now; fi
      if [ "$((now - stable_since))" -ge 5 ]; then break; fi
    else
      stable_since=-1
      # This is fault setup, not recovery and not part of the measured hold.
      # Record every application of the fixture; do not reset Doze itself.
      soak_event 'INFO doze entry retry set-inactive'
      timeout 10 adb shell am set-inactive --user 0 "$PKG" true >/dev/null ||
        soak_doze_fail set-inactive
    fi
    sleep 1
  done
  [ "$stable_since" != -1 ] && [ "$(( $(soak_now) - stable_since ))" -ge 5 ] ||
    soak_doze_fail entry-stability
  soak_idle_state entered || soak_doze_fail entry-state
  hold_start=$(soak_now)
  while [ "$(( $(soak_now) - hold_start ))" -lt 60 ]; do
    sleep 5
    soak_idle_state holding || soak_doze_fail lost-idle-or-standby
    assert_parent_unchanged || soak_doze_fail parent-changed
  done
  soak_idle_state held-60s || soak_doze_fail final-idle-state
  restore_device_idle
  deadline=$(( $(soak_now) + 30 ))
  while [ "$(soak_now)" -lt "$deadline" ]; do
    deep=$(timeout 10 adb shell dumpsys deviceidle get deep | tr -d '\r' | tail -1) ||
      soak_doze_fail read-restored-deep
    inactive=$(timeout 10 adb shell am get-inactive --user 0 "$PKG" | tr -d '\r') ||
      soak_doze_fail read-restored-standby
    if [[ "$deep" != IDLE && "$deep" != IDLE_MAINTENANCE && "$inactive" == *Idle=false* ]]; then break; fi
    sleep 1
  done
  printf '%s\t%s\tdeep=%s\tinactive=%s\n' "$(( $(soak_now) - SOAK_START ))" restored "$deep" "$inactive" |
    tee -a "$SOAK_DIR/doze-states.tsv"
  [[ "$deep" != IDLE && "$deep" != IDLE_MAINTENANCE && "$inactive" == *Idle=false* ]] ||
    soak_doze_fail restore-state
  deadline=$(( $(soak_now) + 120 ))
  while [ "$(soak_now)" -lt "$deadline" ]; do
    assert_parent_unchanged || soak_doze_fail parent-changed-after-idle
    if payload_ok; then
      soak_ready || soak_doze_fail capacity-after-idle
      return 0
    fi
    sleep 1
  done
  soak_doze_fail payload-recovery-timeout
}

run_transport_soak() {
  local started deadline now cycle offset fault label kind before next_sample next_r14
  SOAK_ACTIVE=1
  SOAK_DIR="/tmp/aap2-soak-$SDK_LEVEL"
  mkdir -p "$SOAK_DIR"
  SOAK_START=$(soak_now)
  deadline=$((SOAK_START + SOAK_SECONDS))
  printf 'elapsed_seconds\tevent\n' > "$SOAK_DIR/events.tsv"
  soak_event "START duration=$SOAK_SECONDS parent=$PARENT_PID"
  soak_ready
  payload_ok
  soak_sample baseline
  soak_r14 baseline
  # Deterministic 20-minute cycle. Faults are serial, not concurrent
  # with probes. Scheduled offsets are earliest start times, not claims
  # that a preceding slow recovery cannot delay the next event.
  next_sample=$((SOAK_START + 30))
  next_r14=$((SOAK_START + 120))
  for ((cycle=0; cycle<SOAK_SECONDS/1200; cycle++)); do
    for offset in 60 240 420 600; do
      started=$((SOAK_START + cycle*1200 + offset))
      while [ "$(soak_now)" -lt "$started" ]; do
        now=$(soak_now)
        if [ "$now" -ge "$next_sample" ]; then
          assert_parent_unchanged
          payload_ok
          soak_sample "healthy_${now}"
          next_sample=$((now + 30))
        fi
        if [ "$now" -ge "$next_r14" ]; then
          soak_r14 "periodic_${now}"
          next_r14=$((now + 120))
        fi
        sleep 1
      done
      label="cycle_${cycle}_${offset}"
      soak_ready
      payload_ok
      soak_sample "${label}_before"
      case "$offset" in
        60) fault=SIGKILL ;;
        240) fault=blackhole ;;
        420) fault=doze ;;
        600) fault=airplane ;;
      esac
      soak_event "BEGIN $label $fault"
      case "$fault" in
        SIGKILL) soak_kill ;;
        blackhole) soak_blackhole ;;
        doze) soak_doze ;;
        airplane)
          before=$(network_snapshot)
          kind=$(network_kind "$before")
          [[ "$kind" == wifi || "$kind" == cellular ]]
          run_airplane_outage 30 "soak_$label" "$kind"
          ;;
      esac
      soak_ready
      payload_ok
      soak_sample "${label}_after"
      soak_event "PASS $label $fault"
      soak_r14 "$label"
      next_r14=$(( $(soak_now) + 120 ))
      next_sample=$(( $(soak_now) + 30 ))
    done
    # Preserve a real healthy observation window after the last fault.
    started=$((SOAK_START + (cycle+1)*1200))
    while [ "$(soak_now)" -lt "$started" ]; do
      now=$(soak_now)
      if [ "$now" -ge "$next_sample" ]; then
        assert_parent_unchanged
        payload_ok
        soak_sample "healthy_${now}"
        next_sample=$((now + 30))
      fi
      if [ "$now" -ge "$next_r14" ]; then
        soak_r14 "periodic_${now}"
        next_r14=$((now + 120))
      fi
      sleep 1
    done
  done
  soak_ready
  payload_ok
  soak_sample end
  soak_r14 end
  [ "$(soak_now)" -ge "$deadline" ]
  # A host time series and the separate one-second Android monitor are
  # uploaded by the existing harness. Fail on any missed scheduled fault.
  python3 - "$SOAK_DIR/events.tsv" "$SOAK_SECONDS" "$NETWORK_FILE" <<'PY'
import json, sys
from collections import Counter
events = [line.rstrip().split("\t", 1) for line in open(sys.argv[1])][1:]
duration = int(sys.argv[2])
faults = Counter(event.split()[-1] for _, event in events if event.startswith("PASS cycle_"))
expected = Counter({k: duration // 1200 for k in ("SIGKILL", "blackhole", "doze", "airplane")})
assert faults == expected, (faults, expected)
rows = [r for r in map(json.loads, open(sys.argv[3])) if r["host_label"].startswith("soak_")]
assert rows[0]["host_label"] == "soak_baseline" and rows[-1]["host_label"] == "soak_r14_end_idle"
assert len({r["parent_pid"] for r in rows}) == 1
for role in ("parent", "child"):
    vals = [tuple(map(int, r[role+"_rss_threads_fds"].split(","))) for r in rows
            if r[role+"_rss_threads_fds"] not in ("absent", "gone")]
    assert vals and all(len(v) == 3 and min(v) > 0 for v in vals)
    base, end, high = vals[0], vals[-1], tuple(max(v[i] for v in vals) for i in range(3))
    assert high[2] <= base[2]+24, (role, base, end, high)
    if role == "parent":
        assert high[1] <= base[1]+8, (role, base, end, high)
    else:
        idle = [tuple(map(int, r["child_rss_threads_fds"].split(","))) for r in rows
                if r["host_label"].startswith("soak_r14_") and r["host_label"].endswith("_idle")]
        assert idle and all(v[1] <= base[1]+8 for v in idle), (base, idle)
        print("A1 SOAK child settled thread counts", [v[1] for v in idle])
    print("A1 SOAK", role, "RSS/threads/FD baseline/end/max", base, end, high)
batches = sum(event.startswith("PASS R14 ") for _, event in events)
assert batches >= 2 + sum(expected.values())
assert sum(event.startswith("PASS idle ") for _, event in events) == batches
print("A1 SOAK scheduled faults", dict(faults), "strict R14 connections", batches*40)
PY
  soak_event "PASS duration=$(( $(soak_now) - SOAK_START ))"
  SOAK_ACTIVE=0
}
