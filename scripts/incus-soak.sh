#!/usr/bin/env bash
# Host-only lifecycle for an explicitly disposable local Incus container.
set -euo pipefail
umask 077
die() { echo "$*" >&2; exit 2; }
usage() {
  cat <<'EOF'
Usage:
  bash scripts/incus-soak.sh create API POOL NETWORK
  bash scripts/incus-soak.sh start API {smoke|three-hours|24h}
  bash scripts/incus-soak.sh status API
  bash scripts/incus-soak.sh logs API
  bash scripts/incus-soak.sh collect API DIRECTORY
  bash scripts/incus-soak.sh teardown API DIRECTORY
API: 30 or 34. POOL and NETWORK: existing local Incus storage pool and managed network.
Create requires AAP2_ACCEPT_ANDROID_LICENSES=YES after reviewing Android SDK terms.
Each instance is single-use; teardown collects evidence before deleting it.
EOF
}
[ "$#" -ge 2 ] || { usage; exit 2; }
action=$1
api=$2
shift 2
case "$api" in 30|34) ;; *) die 'API must be 30 or 34' ;; esac
name="aap2-soak-api$api"
target="local:$name"
tag=aap2-incus-soak-v1
root=$(cd -- "$(dirname -- "$0")/.." && pwd)
ic() { incus --project default "$@"; }
guest() { ic exec "$target" --mode=non-interactive -- "$@"; }
owned() {
  [ "$(ic config get "$target" user.aap2.soak)" = "$tag" ] ||
    die "Refusing unmanaged instance $target"
}
collect() {
  local out=$1 tmp
  owned
  active=$(guest systemctl show aap2-soak -p ActiveState --value || true)
  substate=$(guest systemctl show aap2-soak -p SubState --value || true)
  if [ "$active" = activating ] || [ "$active" = deactivating ] ||
     { [ "$active" = active ] && [ "$substate" != exited ] && [ "$substate" != dead ]; }; then
    die "Refusing an inconsistent live snapshot (state=$active/$substate); wait for the soak to finish"
  fi
  mkdir -p -- "$out"
  out=$(cd -- "$out" && pwd)
  tmp=$(mktemp "$out/.${name}.XXXXXX")
  if ! guest bash -c '
    set -e
    shopt -s nullglob
    cd /
    files=(var/log/aap2-soak.log var/log/aap2-emulator.log
      var/log/aap2-environment.txt var/log/aap2-kvm-check.txt
      var/lib/aap2-lab/source-sha var/lib/aap2-lab/result
      tmp/aap2-transport-churn-* tmp/aap2-network-transitions-*.jsonl
      tmp/aap2-network-monitor-*.jsonl tmp/aap2-r14-* tmp/aap2-rc3-target.jsonl
      tmp/aap2-transport-attach-* tmp/aap2-transport-blocked-worker-*
      tmp/aap2-transport-boundary-* tmp/aap2-soak-*)
    existing=()
    for p in "${files[@]}"; do [[ ! -e "$p" ]] || existing+=("$p"); done
    (("${#existing[@]}" > 0))
    tar -czf - "${existing[@]}"
  ' > "$tmp"; then
    rm -f -- "$tmp"
    die 'Collection failed; instance preserved'
  fi
  tar -tzf "$tmp" >/dev/null || { rm -f -- "$tmp"; die 'Invalid evidence archive'; }
  local archive="$out/$name-$(date -u +%Y%m%dT%H%M%S)-$$.tar.gz"
  mv -- "$tmp" "$archive"
  printf 'Evidence: %s\n' "$archive"
}
case "$action" in
  create)
    [ "$#" = 2 ] || die 'create requires API POOL NETWORK'
    [ "${AAP2_ACCEPT_ANDROID_LICENSES:-}" = YES ] ||
      die 'Review https://developer.android.com/studio#terms then set AAP2_ACCEPT_ANDROID_LICENSES=YES'
    [ "$(uname -m)" = x86_64 ] && [ -c /dev/kvm ] || die 'x86_64 host with /dev/kvm required'
    git -C "$root" diff --quiet HEAD -- scripts/incus-soak.sh ||
      die 'Host lifecycle script has local changes; commit or revert them first'
    sha=$(git -C "$root" rev-parse HEAD)
    git -C "$root" show "$sha:scripts/incus-soak.sh" | bash -n
    git -C "$root" show "$sha:scripts/incus-soak-guest.sh" | bash -n
    git -C "$root" show "$sha:scripts/ci-a1-android.sh" | bash -n
    git -C "$root" show "$sha:scripts/ci-a1-soak.sh" | bash -n
    git -C "$root" show "$sha:scripts/ci-a1-server.sh" | sh -n
    [[ "$1" =~ ^[a-zA-Z0-9_.-]+$ && "$2" =~ ^[a-zA-Z0-9_.-]+$ ]] || die 'Invalid local pool/network'
    if ic info "$target" >/dev/null 2>&1; then die "Instance already exists: $target"; fi
    ic storage show "local:$1" >/dev/null
    ic network show "local:$2" >/dev/null
    network_info=$(ic network show "local:$2")
    network_type=$(sed -n 's/^type: //p' <<<"$network_info" | head -n 1)
    network_managed=$(sed -n 's/^managed: //p' <<<"$network_info" | head -n 1)
    [ "$network_type" = bridge ] && [ "$network_managed" = true ] ||
      die "Network must be a managed bridge (type=bridge, managed=true), got: type=$network_type managed=$network_managed"
    # No inherited profiles, bind mounts, USB devices, host ADB or host SSH.
    ic launch images:ubuntu/24.04 "$target" --no-profiles --storage "$1" --network "$2" \
      -c security.privileged=false -c limits.cpu=4 -c limits.memory=8GiB \
      -c "user.aap2.soak=$tag"
    ic config device add "$target" kvm unix-char source=/dev/kvm path=/dev/kvm mode=0660 gid=0
    # All commands below are executed inside the new container.
    guest bash -c 'set -e; test "$(systemd-detect-virt --container)" = lxc; install -d -m 0755 /var/lib/aap2-lab; printf "%s\n" aap2-incus-soak-v1 > /etc/aap2-disposable-lab; chmod 0444 /etc/aap2-disposable-lab'
    git -C "$root" archive --format=tar "$sha" | guest tar -xf - -C /var/lib/aap2-lab
    guest bash -c 'printf "%s\n" "$1" > /var/lib/aap2-lab/source-sha' sh "$sha"
    guest bash /var/lib/aap2-lab/scripts/incus-soak-guest.sh prepare "$api"
    printf 'Prepared %s at %s\n' "$target" "$sha"
    ;;
  start)
    [ "$#" = 1 ] || die 'start requires a duration'
    owned
    case "$1" in smoke) seconds=1200 ;; three-hours) seconds=10800 ;; 24h) seconds=86400 ;; *) die 'Invalid duration' ;; esac
    guest bash -c 'test -f /var/lib/aap2-lab/prepared && test ! -e /var/lib/aap2-lab/started' ||
      die 'Instance not prepared or already used; collect and recreate'
    guest systemd-run --unit=aap2-soak --property=Type=exec --property=RemainAfterExit=yes \
      --property=StandardOutput=append:/var/log/aap2-soak.log \
      --property=StandardError=append:/var/log/aap2-soak.log \
      /bin/bash /var/lib/aap2-lab/scripts/incus-soak-guest.sh run "$api" "$seconds"
    ;;
  status)
    [ "$#" = 0 ] || die 'Unexpected argument'
    owned
    guest bash -c 'systemctl show aap2-soak -p ActiveState -p SubState -p Result -p ExecMainStatus; if test -f /var/lib/aap2-lab/result; then cat /var/lib/aap2-lab/result; fi'
    ;;
  logs)
    [ "$#" = 0 ] || die 'Unexpected argument'
    owned
    guest tail -n 50 -F /var/log/aap2-soak.log
    ;;
  collect)
    [ "$#" = 1 ] || die 'collect requires output directory'
    collect "$1"
    ;;
  teardown)
    [ "$#" = 1 ] || die 'teardown requires output directory'
    owned
    state=$(ic info "$target" | sed -n 's/^Status: //p' | head -n 1)
    case "$state" in
      RUNNING) ;;
      STOPPED) ic start "$target" ;;
      *) die "Unexpected Incus instance state: $state" ;;
    esac
    active=$(guest systemctl show aap2-soak -p ActiveState --value || true)
    substate=$(guest systemctl show aap2-soak -p SubState --value || true)
    case "$active" in
      activating|deactivating)
        die 'Soak is transitioning. Wait for it to finish before teardown.' ;;
      active)
        case "$substate" in
          exited|dead) ;;
          *) die "Soak is still active (substate=$substate). Stop explicitly if aborting." ;;
        esac
        ;;
    esac
    # Final evidence is always exported before the tagged instance is removed.
    collect "$1"
    owned
    state=$(ic info "$target" | sed -n 's/^Status: //p' | head -n 1)
    if [ "$state" = RUNNING ]; then ic stop "$target"; fi
    ic delete "$target"
    ;;
  *) usage; exit 2 ;;
esac
