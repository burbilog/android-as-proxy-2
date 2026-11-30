#!/usr/bin/env bash
# This fixture runs ONLY in a disposable hosted GitHub runner.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${AAP2_DISPOSABLE_SSHJ_TEST:-}" == YES ]]
[[ "${RUNNER_TEMP:-}" == /* && -d "$RUNNER_TEMP" ]]
cd "$(dirname "$0")"
tmp=$(mktemp -d "$RUNNER_TEMP/aap2-sshj.XXXXXXXX")
cleanup() {
  if [[ -f "$tmp/sshd.pid" ]]; then
    sudo kill "$(cat "$tmp/sshd.pid")" || true
  fi
  rm -rf -- "$tmp"
}
trap cleanup EXIT
user=$(id -un)
[[ "$user" != root ]]
# Refuse rather than interfere with a pre-existing service.
python3 - <<'PY'
import socket
for port in (21122, 21123, 21124, 21125, 21126, 21127, 21128):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", port))
PY
ssh-keygen -q -t ecdsa -b 256 -N '' -f "$tmp/host"
ssh-keygen -q -t ecdsa -b 256 -m PEM -N '' -f "$tmp/client"
printf '[127.0.0.1]:21122 %s\n' "$(cat "$tmp/host.pub")" > "$tmp/known_hosts"
printf 'restrict,port-forwarding,permitlisten="127.0.0.1:21123",permitlisten="127.0.0.1:21124",permitlisten="127.0.0.1:21125",permitlisten="127.0.0.1:21126",permitlisten="127.0.0.1:21127",permitlisten="127.0.0.1:21128" %s\n' \
  "$(cat "$tmp/client.pub")" > "$tmp/authorized_keys"
chmod 600 "$tmp/authorized_keys"
cat > "$tmp/sshd_config" <<EOF
Port 21122
ListenAddress 127.0.0.1
HostKey $tmp/host
PidFile $tmp/sshd.pid
AuthorizedKeysFile $tmp/authorized_keys
AllowUsers $user
PermitRootLogin no
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
AuthenticationMethods publickey
UsePAM yes
AllowTcpForwarding remote
PermitListen 127.0.0.1:21123 127.0.0.1:21124 127.0.0.1:21125 127.0.0.1:21126 127.0.0.1:21127 127.0.0.1:21128
PermitOpen none
GatewayPorts no
AllowAgentForwarding no
X11Forwarding no
PermitTTY no
MaxSessions 0
LogLevel VERBOSE
EOF
sudo install -d -m 0755 /run/sshd
sudo /usr/sbin/sshd -t -f "$tmp/sshd_config"
sudo /usr/sbin/sshd -f "$tmp/sshd_config" -E "$tmp/sshd.log"
cp="target/classes:$(cat classpath.txt)"
rc=0
for spec in jsch:21123 sshj:21124; do
  lib=${spec%%:*}
  port=${spec##*:}
  if timeout 90s java -cp "$cp" net.isaeff.aap2.experiment.ForwardingComparison \
      "$lib" "$user" 21122 "$port" "$tmp"; then
    echo "QUALIFICATION_STAGE1 lib=$lib status=expected"
  else
    echo "QUALIFICATION_STAGE1 lib=$lib status=failed"
    rc=1
  fi
done
# Preserve the known stock failure as a narrow negative control, not a
# successful qualification gate. Require the actual OpenSSH diagnostic.
before=$(sudo wc -l "$tmp/sshd.log" | awk '{print $1}')
stock_rc=0
timeout 90s java -cp "$cp" net.isaeff.aap2.experiment.DirectChannelComparison \
    "$user" 21122 21124 "$tmp" stock || stock_rc=$?
if (( stock_rc != 0 && stock_rc != 124 )) &&
   sudo tail -n "+$((before + 1))" "$tmp/sshd.log" | grep -F 'Invalid open failure message'; then
  echo "QUALIFICATION_DIRECT_STOCK status=known_protocol_failure"
else
  echo "QUALIFICATION_DIRECT_STOCK status=unexpected_result exit=$stock_rc"
  rc=1
fi
# Independent diagnostic control, no changes to library binary. This is
# not approval to use the low-level packet workaround in production.
if timeout 180s java -cp "$cp" net.isaeff.aap2.experiment.DirectChannelComparison \
    "$user" 21122 21124 "$tmp" explicit; then
  echo "QUALIFICATION_DIRECT_EXPLICIT status=passed"
else
  echo "QUALIFICATION_DIRECT_EXPLICIT status=failed"
  rc=1
fi
# Compare dispatch on the existing SSH reader, without per-open threads.
# This still uses the diagnostic compliant rejection packet.
if timeout 180s java -cp "$cp" net.isaeff.aap2.experiment.DirectChannelComparison \
    "$user" 21122 21124 "$tmp" inline; then
  echo "QUALIFICATION_INLINE_OPENER status=passed"
else
  echo "QUALIFICATION_INLINE_OPENER status=failed"
  rc=1
fi
# Deterministically open a forwarded channel after REQUEST_SUCCESS but
# before bind() returns. The stock path must reproduce the race and malformed
# rejection; fixed-port pre-registration must keep the channel usable.
bind_before=$(sudo wc -l "$tmp/sshd.log" | awk '{print $1}')
if timeout 60s java -cp "$cp" net.isaeff.aap2.experiment.BindRaceComparison \
    "$user" 21122 21125 21126 "$tmp"; then
  if sudo tail -n "+$((bind_before + 1))" "$tmp/sshd.log" | grep -F 'Invalid open failure message'; then
    echo "QUALIFICATION_BIND_RACE status=reproduced_and_pre_registered"
  else
    echo "QUALIFICATION_BIND_RACE status=missing_stock_diagnostic"
    rc=1
  fi
else
  echo "QUALIFICATION_BIND_RACE status=failed"
  rc=1
fi
# Separate process: use only stock channel confirmation and physical
# socket ownership; no custom rejection packet is involved.
if timeout 180s java -cp "$cp" net.isaeff.aap2.experiment.TransportAbortComparison \
    "$user" 21122 21124 "$tmp"; then
  echo "QUALIFICATION_ABORT status=passed"
else
  echo "QUALIFICATION_ABORT status=failed"
  rc=1
fi
# Cancel one stalled channel on a healthy transport without draining
# its peer or dropping an already established sibling.
if timeout 60s java -cp "$cp" net.isaeff.aap2.experiment.ChannelCancelComparison \
    "$user" 21122 21124 "$tmp" observe; then
  echo "QUALIFICATION_SINGLE_CANCEL status=observed"
else
  echo "QUALIFICATION_SINGLE_CANCEL status=failed"
  rc=1
fi
# Keep the independent cancellation gate above strict. Separately test
# bounded whole-generation escalation and a fresh authenticated forward.
if timeout 60s java -cp "$cp" net.isaeff.aap2.experiment.ChannelCancelComparison \
    "$user" 21122 21124 "$tmp" escalate; then
  echo "QUALIFICATION_CANCEL_ESCALATION status=passed"
else
  echo "QUALIFICATION_CANCEL_ESCALATION status=failed"
  rc=1
fi
# Repeat healthy rekey under sustained payload traffic, independently
# of the packet-drop fixture. Any failure remains a failed gate.
for cycle in 1 2 3; do
  port=$((21124 + cycle))
  if timeout 90s java -cp "$cp" net.isaeff.aap2.experiment.BlackholeRekeyComparison \
      "$user" 21122 "$port" "$tmp" healthy; then
    echo "QUALIFICATION_REKEY_STRESS cycle=$cycle status=passed"
  else
    echo "QUALIFICATION_REKEY_STRESS cycle=$cycle status=failed"
    rc=1
  fi
done
# Last test: the temporary packet-drop rules are removed by its EXIT trap.
if bash run-blackhole.sh "$cp" "$user" "$tmp" 21128; then
  echo "QUALIFICATION_BLACKHOLE status=passed"
else
  echo "QUALIFICATION_BLACKHOLE status=failed"
  rc=1
fi
if (( rc != 0 )); then
  sudo tail -n 100 "$tmp/sshd.log" || true
fi
exit "$rc"
