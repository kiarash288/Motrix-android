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
# Android 17 fills the usual size when it starts for the first time, and then restarts again and again.
sed -i '/^disk.dataPartition.size/d' "$work/motrix.avd/config.ini"
echo 'disk.dataPartition.size=12G' >> "$work/motrix.avd/config.ini"
graphics=()
if [ "${api%.*}" -ge 37 ]; then
  # Its display server crashes when it looks for the colours behind the
  # navigation bar, unless the emulator lets it read pictures directly.
  graphics=(-feature GLDirectMem,HasSharedSlotsHostMemoryAllocator)
  sed -i '/^hw.mainKeys/d' "$work/motrix.avd/config.ini"
  echo 'hw.mainKeys=yes' >> "$work/motrix.avd/config.ini"
fi
emulator -avd motrix -no-window -no-audio -no-boot-anim -no-snapshot -gpu software "${graphics[@]}" -memory 4096 > "$work/log" 2>&1 &
emulator=$!
trap 'kill $emulator 2> /dev/null || tail -40 "$work/log"; wait $emulator || true; rm -rf "$work"' EXIT

report() {
  grep -iE 'gpu|render|vulkan|feature' "$work/log" | head -20 || true
  tail -20 "$work/log"
  df -h "$work" | tail -1
  timeout 20 adb shell df -h /data || true
  timeout 20 adb logcat -d -b crash -t 150 || true
  timeout 20 adb logcat -d -b system,main -t 50 '*:E' || true
}
booted() {
  for _ in {1..150}; do
    if [ "$(timeout 10 adb shell getprop sys.boot_completed 2> /dev/null)" = 1 ] &&
      timeout 10 adb shell pm path android > /dev/null 2>&1; then
      echo "Android runs after $SECONDS s"
      return
    fi
    kill -0 $emulator 2> /dev/null || break
    sleep 2
  done
  report
  return 1
}
booted
grep -m1 version "$work/log" || true

# The x86_64 programs still make system calls that phones never had and that
# Android refuses to apps. Starts Android again without that filter, but with
# SELinux on. runtime/test/e2e.mjs tries the programs for phones with the filter.
become() { # root|unroot <user id>
  until [ "$(timeout 10 adb shell id -u 2> /dev/null)" = "$2" ]; do
    timeout 20 adb "$1" || true # adb loses the connection now and then after a start
    sleep 2
  done
}
become root 0
adb shell 'setenforce 0; stop; setprop sys.boot_completed 0; start'
booted
adb shell setenforce 1
become unroot 2000
booted

# Android 16 sometimes stays on mobile data, where other devices cannot reach a phone.
if [ "${api%.*}" -ge 30 ]; then
  for _ in {1..12}; do
    [[ $(adb shell ip -4 addr show wlan0 2> /dev/null) == *inet* ]] && break
    adb shell su 0 cmd wifi connect-network AndroidWifi open || true
    sleep 5
  done
  booted
fi

# Every start after the second one means that Android crashed.
echo "Android started $(adb shell getprop sys.system_server.start_count) times, $(adb shell df -h /data | tail -1 | awk '{ print $4 }') free"
timeout 900 node "$(dirname "$0")/device.mjs" "$apk" ${shots:+"$shots"} && exit
[ "${api%.*}" -lt 37 ] || report
exit 1
