#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true ]]
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
docker build -t daytrace:pair server
sudo chmod 666 /dev/kvm
adb start-server
for api in 26 36; do
  image="system-images;android-$api;google_apis;x86_64"
  sdkmanager "$image" >/dev/null
  echo no | avdmanager create avd --force --name "pair$api" --package "$image" --device pixel >/dev/null
  port=5554
  if [[ $api = 36 ]]; then port=5556; fi
  emulator -avd "pair$api" -port "$port" -no-snapshot -no-window -no-boot-anim -noaudio -gpu swiftshader_indirect -no-metrics -cores 2 -memory 2048 >"$RUNNER_TEMP/avd$api.log" 2>&1 &
done
for port in 5554 5556; do timeout 240 adb -s emulator-$port wait-for-device; done
python3 scripts/pair.py
