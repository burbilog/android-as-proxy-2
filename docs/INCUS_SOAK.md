# Disposable Incus emulator soak on marduk

This runs the same real A1 / OpenSSH / SOCKS E2E harness as CI, with no
physical Android device. It uses one disposable, unprivileged Ubuntu 24.04
container per API, its own systemd, OpenSSH, ADB, debug signing key and SDK.
The container receives only the host's /dev/kvm device, no host filesystem
mounts or USB devices. The fixture intentionally replaces **guest** sshd
configuration and creates guest accounts. Do not run the fixture directly
on marduk or aap2-test.

## Prerequisites

Local Incus on x86-64, accessible /dev/kvm, a managed network with Internet
access and a storage pool with sufficient free space (allow 30–40 GiB per
instance). Each container is limited to four CPUs and 8 GiB RAM. Running
both concurrently requires adequate host capacity. The SDK download is
pinned and SHA-256 checked; the emulator and system image are downloaded
from the official SDK repository, with installed revisions visible in the
guest. Review the Android SDK license at https://developer.android.com/studio#terms
before explicitly accepting it. No production signing keys are needed.

From the desired repository checkout, list available pools/networks:

    incus storage list
    incus network list

Use the actual local pool and managed network names (examples below use
default and incusbr0; they are not assumed to exist):

    AAP2_ACCEPT_ANDROID_LICENSES=YES bash scripts/incus-soak.sh create 30 default incusbr0
    bash scripts/incus-soak.sh start 30 smoke
    bash scripts/incus-soak.sh status 30
    bash scripts/incus-soak.sh logs 30

Create archives the exact tracked Git HEAD and records its SHA in the guest;
uncommitted working-tree changes and host secrets are not copied.
Start uses a guest systemd unit; closing the host terminal does not cancel
it. Ctrl-C in `logs` stops only the tail. A successful smoke includes the
normal A1 E2E and then 20 minutes of soak. The instance is single-use.

After a successful run, teardown automatically exports a timestamped
evidence archive and then deletes only the tagged instance:

    bash scripts/incus-soak.sh teardown 30 ~/aap2-soak-results

Use `collect` separately after the soak unit has exited when you want a
diagnostic archive but want to keep the instance (especially after a failure).
It refuses to archive a live run, avoiding inconsistent copies of growing logs.
Do not teardown a failed run until its evidence has been reviewed. If deliberately aborting a live
test, stop the guest unit first:

    incus exec local:aap2-soak-api30 -- systemctl stop aap2-soak
    bash scripts/incus-soak.sh collect 30 ~/aap2-soak-results

An aborted run is not a pass.

After both local smoke runs pass, create a fresh instance for the longer
runs. Run three hours first, then create another fresh instance for 24 hours:

    AAP2_ACCEPT_ANDROID_LICENSES=YES bash scripts/incus-soak.sh create 30 default incusbr0
    bash scripts/incus-soak.sh start 30 three-hours
    # After reviewing and tearing down the successful three-hour run:
    AAP2_ACCEPT_ANDROID_LICENSES=YES bash scripts/incus-soak.sh create 30 default incusbr0
    bash scripts/incus-soak.sh start 30 24h

Repeat the same sequence with API 34. Do not run both containers concurrently
unless the host has enough spare CPU, RAM and storage; sequential execution is
the conservative default. The 24-hour clock covers the soak itself, not SDK setup,
build, normal E2E or final Direct Boot/revoke. No splitting into fresh
emulators. Keep marduk awake and Incus running. The archive includes
structured resource history, per-batch R14 traces, emulator/harness logs
and source SHA, but not guest SSH private keys, enrollment state or SDK
credentials. Treat diagnostics as local test data, not public logs.

## Status

GitHub-hosted emulator smoke run [#445](https://github.com/burbilog/android-as-proxy-2/actions/runs/47222140374) passed on API 30 and API 34, including the 20-minute soak, four fault types, strict R14, resource return, Direct Boot and revoke. This validates the current A1 harness, not Incus.

The local Incus path remains pending validation on marduk. First run a 20-minute
local smoke on each API. Only after both pass should the three-hour and then
24-hour unattended runs begin. KVM access, emulator boot, guest iptables and
the A1 suite must actually pass before claiming a successful local soak. If
the unprivileged container cannot provide the necessary kernel features,
stop and diagnose rather than enabling privileged mode or weakening host
security.

The harness supports 86400 seconds only inside the root-owned marked Incus
container. The Android instrumentation watchdog and host timeout both include
the full 24-hour duration plus bounded cleanup margin. No GitHub-hosted job
or physical device is used by this local path.
