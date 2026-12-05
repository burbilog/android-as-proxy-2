#!/usr/bin/env bash
# Runs ONLY inside the new Incus container, never on the host.
set -euo pipefail
umask 077
[ "$(id -u)" = 0 ] && [ "$(systemd-detect-virt --container)" = lxc ] &&
  [ "$(stat -c '%u:%a' /etc/aap2-disposable-lab)" = 0:444 ] &&
  [ "$(cat /etc/aap2-disposable-lab)" = aap2-incus-soak-v1 ] ||
  { echo 'Refusing non-lab environment' >&2; exit 2; }
action=$1
api=$2
case "$api" in 30|34) ;; *) exit 2 ;; esac
lab=/var/lib/aap2-lab
export HOME=/root
export ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
image="system-images;android-$api;google_apis;x86_64"
avd="aap2-api$api"
case "$action" in
  prepare)
    [ ! -e "$lab/prepared" ] && [ ! -e /var/lib/aap2 ] || exit 2
    export DEBIAN_FRONTEND=noninteractive
    apt-get update
    apt-get install -y --no-install-recommends openjdk-17-jdk-headless ca-certificates curl unzip \
      sudo openssh-server openssh-client iptables tcpdump python3 procps iproute2 \
      libgl1 libegl1 libgl1-mesa-dri libx11-6 libx11-xcb1 libxcb1 libxcomposite1 \
      libxcursor1 libxi6 libxrandr2 libxtst6 libnss3 libasound2t64 libpulse0 \
      libdbus-1-3 libfontconfig1 libxkbcommon0 libxcb-cursor0 libxdamage1 \
      libxrender1 libxcb-xinerama0 libxkbcommon-x11-0
    # Verify KVM, systemd and isolated iptables access before lengthy downloads.
    test -r /dev/kvm && test -w /dev/kvm
    iptables -S INPUT >/dev/null
    systemctl is-system-running --wait || [ "$(systemctl is-system-running)" = degraded ]
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    zip=$(mktemp)
    curl --fail --location --retry 3 \
      https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip -o "$zip"
    printf '%s  %s\n' 4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583 "$zip" | sha256sum -c -
    unzip -q "$zip" -d "$ANDROID_HOME/cmdline-tools"
    mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm "$zip"
    # Explicit acceptance was required by the host create command.
    # yes receives SIGPIPE when sdkmanager stops reading; check sdkmanager only.
    set +o pipefail
    yes | sdkmanager --licenses
    rc=$?
    set -o pipefail
    [ "$rc" = 0 ]
    sdkmanager 'platform-tools' 'emulator' 'platforms;android-35' 'build-tools;35.0.0' "$image"
    emulator -accel-check > /var/log/aap2-kvm-check.txt 2>&1
    printf 'no\n' | avdmanager create avd --name "$avd" --package "$image" --device pixel_2
    {
      printf 'source_sha=%s\n' "$(cat "$lab/source-sha")"
      date -u
      uname -a
      cat /etc/os-release
      java -version
      emulator -version
      sdkmanager --list_installed || true
      avdmanager list avd || true
    } > /var/log/aap2-environment.txt 2>&1
    touch "$lab/prepared"
    ;;
  run)
    seconds=$3
    case "$seconds" in 1200|10800|86400) ;; *) exit 2 ;; esac
    [ -e "$lab/prepared" ] && [ ! -e "$lab/started" ] || exit 2
    touch "$lab/started"
    finish() {
      rc=$?
      trap - EXIT
      printf 'exit=%s finished_utc=%s\n' "$rc" "$(date -u +%FT%TZ)" > "$lab/result"
      # The tagged container and on-disk evidence remain for diagnosis on failure.
      if [ "$rc" = 0 ]; then adb -s emulator-5554 emu kill >/dev/null 2>&1 || true; fi
      exit "$rc"
    }
    trap finish EXIT
    cd "$lab"
    export AAP2_A1_DISPOSABLE=YES AAP2_SOAK_SECONDS="$seconds" AAP2_TRANSPORT_CHURN_CYCLES=25
    export AAP2_VERSION_CODE=20000 AAP2_VERSION_NAME=2.0.0-ci
    unset GITHUB_ACTIONS ADB_SERVER_SOCKET ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT
    export ANDROID_SERIAL=emulator-5554
    bash -n scripts/ci-a1-android.sh
    bash -n scripts/ci-a1-soak.sh
    sh -n scripts/ci-a1-server.sh
    python3 -m unittest discover -s scripts -p test_rc3_chaos.py
    python3 -m unittest discover -s scripts -p test_transport_churn.py
    chmod +x gradlew
    ./gradlew --no-daemon :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest
    emulator -avd "$avd" -port 5554 -accel on -no-window -no-snapshot \
      -gpu swiftshader_indirect -noaudio -no-boot-anim -memory 2048 \
      > /var/log/aap2-emulator.log 2>&1 &
    emu_pid=$!
    timeout 480 adb wait-for-device
    booted=0
    for i in $(seq 1 240); do
      kill -0 "$emu_pid"
      if [ "$(timeout 5 adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; then booted=1; break; fi
      sleep 2
    done
    [ "$booted" = 1 ]
    [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = "$api" ]
    [ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ]
    adb shell input keyevent 82
    adb shell settings put global window_animation_scale 0
    adb shell settings put global transition_animation_scale 0
    adb shell settings put global animator_duration_scale 0
    bash scripts/ci-a1-android.sh
    ;;
  *) exit 2 ;;
esac
