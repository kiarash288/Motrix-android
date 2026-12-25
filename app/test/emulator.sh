#!/bin/bash
# Starts a new emulator and runs device.mjs on it.
#   app/test/emulator.sh <api level> <debug apk> [screenshot folder]
# Needs KVM and the Android SDK (ANDROID_HOME) with its command-line tools.
set -euo pipefail
api=$1 apk=$2 shots=${3:-}
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
work=$(mktemp -d)
export ANDROID_AVD_HOME=$work
image="system-images;android-$api;google_apis;x86_64"
sdkmanager --install platform-tools emulator "$image" < <(yes 2> /dev/null) > /dev/null
avdmanager create avd --name motrix --package "$image" --device pixel_6 <<< no > /dev/null
emulator -avd motrix -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096 > "$work/log" 2>&1 &
emulator=$!
trap 'kill $emulator 2> /dev/null; wait $emulator || true; rm -rf "$work"' EXIT

booted() { [ "$(timeout 10 adb shell getprop sys.boot_completed 2> /dev/null)" = 1 ]; }
for _ in {1..150}; do
  booted && break
  kill -0 $emulator 2> /dev/null || break
  sleep 2
done
booted || { tail -20 "$work/log"; exit 1; }
timeout 900 node "$(dirname "$0")/device.mjs" "$apk" ${shots:+"$shots"}
