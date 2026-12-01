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
cleanup() {
  if [ -n "${ANDROID_SERIAL:-}" ]; then
    adb -s "$ANDROID_SERIAL" emu kill >/dev/null 2>&1 || true
  fi
  if [ -n "$EMU_PID" ] && kill -0 "$EMU_PID" 2>/dev/null; then
    kill "$EMU_PID" >/dev/null 2>&1 || true
    wait "$EMU_PID" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

# Assemble the instrumentation APK before booting so we can pre-install and grant Magisk policy.
./gradlew :core:component-controller:assembleMarketDebugAndroidTest --daemon

TEST_APK="$(find core/component-controller/build/outputs/apk/androidTest/market/debug -name '*.apk' -type f | head -n 1)"
if [ -z "$TEST_APK" ]; then
  echo "Could not find component-controller androidTest APK" >&2
  exit 1
fi

export ANDROID_SERIAL="emulator-5554"

"$ANDROID_HOME/emulator/emulator" \
  -avd "$AVD_NAME" \
  -port 5554 \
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

echo "Waiting for $ANDROID_SERIAL to boot..."
adb -s "$ANDROID_SERIAL" wait-for-device
BOOTED=0
for _ in $(seq 1 90); do
  if [ "$(adb -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    BOOTED=1
    break
  fi
  if ! kill -0 "$EMU_PID" 2>/dev/null; then
    echo "Emulator exited early:" >&2
    cat "$EMU_LOG" >&2
    exit 1
  fi
  sleep 2
done
if [ "$BOOTED" -ne 1 ]; then
  echo "Timed out waiting for emulator boot:" >&2
  tail -n 100 "$EMU_LOG" >&2
  exit 1
fi

# Briefly elevate adbd to verify Magisk, create the secondary profile, and seed Magisk policy.
adb -s "$ANDROID_SERIAL" root
sleep 2
adb -s "$ANDROID_SERIAL" wait-for-device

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
adb -s "$ANDROID_SERIAL" unroot
sleep 2
adb -s "$ANDROID_SERIAL" wait-for-device

TEST_CLASSES="com.merxury.blocker.core.privileged.PrivilegedChannelDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.IfwStoreDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.WakeWriteDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.WakeFirewallDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.wake.UserWakeFirewallDeviceTest"
TEST_CLASSES+=",com.merxury.blocker.core.privileged.WakeChannelCallsDeviceTest"

./gradlew :core:component-controller:connectedMarketDebugAndroidTest --daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$TEST_CLASSES" \
  -Pandroid.testInstrumentationRunnerArguments.privilegedRootTest=true \
  -Pandroid.testInstrumentationRunnerArguments.ifwStoreTest=root \
  "-Pandroid.testInstrumentationRunnerArguments.otherUser=$OTHER_USER" \
  -Pandroid.testInstrumentationRunnerArguments.wakeFirewallTest=root \
  -Pandroid.testInstrumentationRunnerArguments.wakeWrites=root \
  -Pandroid.testInstrumentationRunnerArguments.wakeChannelTest=root \
  -Pandroid.testInstrumentationRunnerArguments.rootVia=su
