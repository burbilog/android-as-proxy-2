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
Start uses a transient guest systemd unit; closing the host terminal does
not cancel it. Ctrl-C in logs stops the tail only. A successful smoke
includes the normal A1 E2E and then 20 minutes of soak. The instance is
single-use: collect and recreate before another run.

    bash scripts/incus-soak.sh collect 30 ~/aap2-soak-results
    bash scripts/incus-soak.sh teardown 30 ~/aap2-soak-results

Teardown refuses an active test and exports a timestamped evidence archive
before deleting only the tagged instance. A failed creation or run is
preserved for diagnosis. If aborting a running test deliberately, use
`incus exec local:aap2-soak-api30 -- systemctl stop aap2-soak` and then
collect before teardown. An aborted run is not a pass.

After validating the local smoke, create a new instance for a continuous
three-hour or 24-hour soak:

    AAP2_ACCEPT_ANDROID_LICENSES=YES bash scripts/incus-soak.sh create 30 default incusbr0
    bash scripts/incus-soak.sh start 30 24h

Repeat with API 34. The 24-hour clock covers the soak itself, not SDK setup,
build, normal E2E or final Direct Boot/revoke. No splitting into fresh
emulators. Keep marduk awake and Incus running. The archive includes
structured resource history, per-batch R14 traces, emulator/harness logs
and source SHA, but not guest SSH private keys, enrollment state or SDK
credentials. Treat diagnostics as local test data, not public logs.

## Status

The local Incus path is an implementation pending validation on marduk.
KVM access, emulator boot, guest iptables and the A1 suite must actually
pass before claiming a successful local soak. If the unprivileged container
cannot provide the necessary kernel features, stop and diagnose rather
than enabling privileged mode or weakening host security.
