#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true ]]
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
mkdir -p paired-evidence
./gradlew --stop
trap 'adb devices; tail -n 24 "$RUNNER_TEMP"/avd*.log || true' ERR
sudo chmod 666 /dev/kvm
export ANDROID_AVD_HOME="$HOME/.android/avd"
mkdir -p "$ANDROID_AVD_HOME"
adb start-server
for api in 26 36; do
  image="system-images;android-$api;google_apis;x86_64"
  sdkmanager "$image" >/dev/null
  echo no | avdmanager create avd --force --name "pair$api" --package "$image" --device pixel --path "$HOME/.android/avd/pair$api.avd" >/dev/null
  port=5554
  if [[ $api = 36 ]]; then port=5556; fi
  "$ANDROID_HOME/emulator/emulator" -avd "pair$api" -port "$port" -no-snapshot -no-window -no-boot-anim -no-audio -gpu swiftshader_indirect -camera-back none -camera-front none -memory 2048 >"$RUNNER_TEMP/avd$api.log" 2>&1 &
  pid=$!
  for i in {1..120}; do
    kill -0 "$pid"
    if adb devices | grep -q "emulator-$port.*device"; then break; fi
    sleep 2
  done
  timeout 30 adb -s "emulator-$port" wait-for-device
done
for port in 5554 5556; do timeout 240 adb -s emulator-$port wait-for-device; done
python3 scripts/pair.py
