#!/usr/bin/env bash
# Boots a Magisk-rooted Android 17 AVD and runs the core:component-controller
# privileged root device tests against it.
#
# Usage: run-rooted-api37-tests.sh <avd-name> <patched-ramdisk.img>

set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 <avd-name> <patched-ramdisk.img>" >&2
  exit 2
fi

AVD_NAME="$1"
PATCHED_RAMDISK="$(realpath "$2")"
TEST_PKG="com.merxury.blocker.core.controller.test"
EMU_LOG="${RUNNER_TEMP:-/tmp}/emulator-api37.log"

export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"

EMU_PID=""
EMU_VERIFIED=0

# Returns once process $1 has exited, or fails after $2 seconds.
wait_for_exit() {
  local pid="$1" seconds="$2"
  for _ in $(seq 1 "$seconds"); do
    kill -0 "$pid" 2>/dev/null || return 0
    sleep 1
  done
  return 1
}

# Stops the emulator. It can hang while it shuts down, so each step has a time limit and an
# emulator that is still running at the end is killed outright instead of holding the job.
cleanup() {
  if [ -z "$EMU_PID" ] || ! kill -0 "$EMU_PID" 2>/dev/null; then
    return 0
  fi
  if [ "$EMU_VERIFIED" -eq 1 ] && [ -n "${ANDROID_SERIAL:-}" ]; then
    timeout 10 adb -s "$ANDROID_SERIAL" emu kill >/dev/null 2>&1 || true
    wait_for_exit "$EMU_PID" 20 && return 0
  fi
  kill "$EMU_PID" >/dev/null 2>&1 || true
  wait_for_exit "$EMU_PID" 10 && return 0
  echo "Emulator $EMU_PID did not stop, killing it" >&2
  kill -9 "$EMU_PID" >/dev/null 2>&1 || true
}
trap cleanup EXIT

find_free_emulator_port() {
  local devices port
  devices="$(adb devices 2>/dev/null || true)"
  for port in $(seq 5554 2 5584); do
    if grep -q "^emulator-${port}[[:space:]]" <<< "$devices"; then
      continue
    fi
    if python3 - "$port" <<'PY'
import socket, sys
port = int(sys.argv[1])
for p in (port, port + 1):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        if s.connect_ex(("127.0.0.1", p)) == 0:
            raise SystemExit(1)
PY
    then
      echo "$port"
      return 0
    fi
  done
  return 1
}

wait_for_emulator_state() {
  local timeout_secs="${1:-120}"
  local elapsed=0
  while [ "$elapsed" -lt "$timeout_secs" ]; do
    if ! kill -0 "$EMU_PID" 2>/dev/null; then
      echo "Emulator process $EMU_PID exited early:" >&2
      cat "$EMU_LOG" >&2
      return 1
    fi
    if [ "$(timeout 10 adb -s "$ANDROID_SERIAL" get-state 2>/dev/null | tr -d '\r')" = "device" ]; then
      return 0
    fi
    sleep 2
    elapsed=$((elapsed + 2))
  done
  echo "Timed out waiting for $ANDROID_SERIAL to enter device state" >&2
  return 1
}

# Restarts adbd with `adb root` or `adb unroot` until it runs as the expected uid. adbd restarts
# while it answers, so the command can report a closed connection, or never return, whether or
# not the switch went through. The uid adbd runs as afterwards is what counts.
switch_adbd() {
  local command="$1" expected_uid="$2" attempt uid=""
  for attempt in 1 2 3; do
    timeout 30 adb -s "$ANDROID_SERIAL" "$command" ||
      echo "adb $command (attempt $attempt) did not answer cleanly, checking the uid" >&2
    sleep 2
    wait_for_emulator_state 60
    uid="$(timeout 10 adb -s "$ANDROID_SERIAL" shell id -u 2>/dev/null | tr -d '\r' || true)"
    if [ "$uid" = "$expected_uid" ]; then
      return 0
    fi
  done
  echo "adbd runs as uid '$uid' after adb $command, expected $expected_uid" >&2
  return 1
}

# Assemble the instrumentation APK before booting so we can pre-install and grant Magisk policy.
./gradlew :core:component-controller:assembleDebugAndroidTest --daemon

TEST_APK="$(find core/component-controller/build/outputs/apk/androidTest/debug -name '*.apk' -type f | head -n 1)"
if [ -z "$TEST_APK" ]; then
  echo "Could not find component-controller androidTest APK" >&2
  exit 1
fi

EMU_PORT="$(find_free_emulator_port)" || {
  echo "No free Android emulator port available in 5554..5584" >&2
  exit 1
}
export ANDROID_SERIAL="emulator-${EMU_PORT}"

"$ANDROID_HOME/emulator/emulator" \
  -avd "$AVD_NAME" \
  -port "$EMU_PORT" \
  -ramdisk "$PATCHED_RAMDISK" \
  -no-window \
  -no-audio \
  -no-boot-anim \
  -camera-back none \
  -gpu swiftshader_indirect \
  -feature -GLDMA \
  -feature -GLDMA2 \
  -memory 4096 \
  -no-snapshot-load \
  -no-snapshot-save \
  >"$EMU_LOG" 2>&1 &
EMU_PID=$!

echo "Waiting for $ANDROID_SERIAL (pid=$EMU_PID, avd=$AVD_NAME) to boot..."
wait_for_emulator_state 120

RUNNING_AVD="$(adb -s "$ANDROID_SERIAL" emu avd name 2>/dev/null | head -n 1 | tr -d '\r')"
if [ "$RUNNING_AVD" != "$AVD_NAME" ]; then
  echo "Expected AVD '$AVD_NAME' on $ANDROID_SERIAL, but found '$RUNNING_AVD'" >&2
  exit 1
fi
EMU_VERIFIED=1

BOOTED=0
for _ in $(seq 1 90); do
  if ! kill -0 "$EMU_PID" 2>/dev/null; then
    echo "Emulator exited early:" >&2
    cat "$EMU_LOG" >&2
    exit 1
  fi
  if [ "$(adb -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    BOOTED=1
    break
  fi
  sleep 2
done
if [ "$BOOTED" -ne 1 ]; then
  echo "Timed out waiting for emulator boot:" >&2
  tail -n 100 "$EMU_LOG" >&2
  exit 1
fi

# Briefly elevate adbd to verify Magisk, create the secondary profile, and seed Magisk policy.
switch_adbd root 0

echo "Magisk version: $(adb -s "$ANDROID_SERIAL" shell /debug_ramdisk/magisk -v | tr -d '\r')"
adb -s "$ANDROID_SERIAL" shell settings put global window_animation_scale 0
adb -s "$ANDROID_SERIAL" shell settings put global transition_animation_scale 0
adb -s "$ANDROID_SERIAL" shell settings put global animator_duration_scale 0

adb -s "$ANDROID_SERIAL" install -r "$TEST_APK"

OTHER_USER="$(adb -s "$ANDROID_SERIAL" shell pm create-user --profileOf 0 --managed TestWork | sed -n 's/.*id \([0-9]*\).*/\1/p')"
if [ -z "$OTHER_USER" ]; then
  echo "Failed to create secondary profile" >&2
  exit 1
fi
adb -s "$ANDROID_SERIAL" shell am start-user -w "$OTHER_USER"
adb -s "$ANDROID_SERIAL" shell pm install-existing --user "$OTHER_USER" "$TEST_PKG"

TEST_UID="$(adb -s "$ANDROID_SERIAL" shell stat -c %u "/data/data/$TEST_PKG" | tr -d '\r')"
echo "Granting Magisk root policy to $TEST_PKG (uid=$TEST_UID), otherUser=$OTHER_USER"
adb -s "$ANDROID_SERIAL" shell "/debug_ramdisk/magisk --sqlite \"REPLACE INTO policies (uid, policy, until, logging, notification) VALUES ($TEST_UID, 2, 0, 1, 0);\""

# Drop adbd back to shell (uid 2000) so UiAutomation shell assertions match real devices.
switch_adbd unroot 2000

TEST_CLASSES="com.merxury.blocker.core.privileged.PrivilegedChannelDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.IfwStoreDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.WakeWriteDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.WakeFirewallDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.UserWakeFirewallDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.WakeChannelCallsDeviceTest"

./gradlew :core:component-controller:connectedDebugAndroidTest --daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$TEST_CLASSES" \
  -Pandroid.testInstrumentationRunnerArguments.privilegedRootTest=true \
  -Pandroid.testInstrumentationRunnerArguments.ifwStoreTest=root \
  "-Pandroid.testInstrumentationRunnerArguments.otherUser=$OTHER_USER" \
  -Pandroid.testInstrumentationRunnerArguments.wakeFirewallTest=root \
  -Pandroid.testInstrumentationRunnerArguments.wakeWrites=root \
  -Pandroid.testInstrumentationRunnerArguments.wakeChannelTest=root \
  -Pandroid.testInstrumentationRunnerArguments.rootVia=su
