#!/bin/bash
# Starts a new emulator and runs device.mjs on it.
#   app/test/emulator.sh <api level> <debug apk> [screenshot folder]
# Needs KVM and the Android SDK (ANDROID_HOME) with its command-line tools.
set -euo pipefail
api=$1 apk=$2 shots=${3:+$3/$1}
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
image="system-images;android-$api;google_apis;x86_64"
sdkmanager --install platform-tools emulator "$image" < <(yes) > /dev/null
echo no | avdmanager create avd --force --name "motrix-$api" --package "$image" --device pixel_6 > /dev/null
emulator -avd "motrix-$api" -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096 > "/tmp/emulator-$api.log" 2>&1 &
emulator=$!
trap 'kill $emulator' EXIT
timeout 300 adb wait-for-device shell 'until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 1; done' || { tail -20 "/tmp/emulator-$api.log"; exit 1; }
timeout 900 node "$(dirname "$0")/device.mjs" "$apk" $shots
