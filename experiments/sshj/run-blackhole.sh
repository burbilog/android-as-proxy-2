#!/usr/bin/env bash
# Fault injection ONLY on a single disposable loopback SSH TCP connection.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${AAP2_DISPOSABLE_SSHJ_TEST:-}" == YES ]]
[[ $# == 4 ]]
remote_port=$4
[[ "$remote_port" =~ ^2112[3-8]$ ]]
cp=$1
user=$2
tmp=$3
[[ "$tmp" == "$RUNNER_TEMP"/aap2-sshj.* && -d "$tmp" ]]
command -v iptables >/dev/null
tag="aap2-blackhole-$(basename "$tmp")"
rm -f -- "$tmp/blackhole-ready" "$tmp/blackhole-active"
pid=
out_installed=0
in_installed=0
out_rule=()
in_rule=()
cleanup() {
  local status=$?
  trap - EXIT
  if (( in_installed )); then
    sudo iptables -w 5 -D OUTPUT "${in_rule[@]}" || status=1
  fi
  if (( out_installed )); then
    sudo iptables -w 5 -D OUTPUT "${out_rule[@]}" || status=1
  fi
  if [[ -n "$pid" ]]; then
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
timeout 120s java -cp "$cp" net.isaeff.aap2.experiment.BlackholeRekeyComparison \
    "$user" 21122 "$remote_port" "$tmp" &
pid=$!
for ((i=0; i<600; i++)); do
  [[ -s "$tmp/blackhole-ready" ]] && break
  kill -0 "$pid" 2>/dev/null || { wait "$pid"; exit 1; }
  sleep .1
done
[[ -s "$tmp/blackhole-ready" ]]
client_port=$(cat "$tmp/blackhole-ready")
[[ "$client_port" =~ ^[0-9]{4,5}$ ]]
(( client_port > 1024 && client_port <= 65535 && client_port != 21122 && client_port != remote_port ))
out_rule=(-o lo -p tcp -s 127.0.0.1 -d 127.0.0.1 --sport "$client_port" --dport 21122 -m comment --comment "$tag" -j DROP)
in_rule=(-o lo -p tcp -s 127.0.0.1 -d 127.0.0.1 --sport 21122 --dport "$client_port" -m comment --comment "$tag" -j DROP)
sudo iptables -w 5 -I OUTPUT 1 "${out_rule[@]}"
out_installed=1
sudo iptables -w 5 -I OUTPUT 1 "${in_rule[@]}"
in_installed=1
echo "BLACKHOLE_RULES installed for single fixture 4-tuple"
touch "$tmp/blackhole-active"
rc=0
wait "$pid" || rc=$?
pid=
# Preserve packet counters as evidence before removing only our rules.
sudo iptables -w 5 -L OUTPUT -n -v -x | grep -F "$tag"
exit "$rc"
