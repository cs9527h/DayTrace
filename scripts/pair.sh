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
  log="$RUNNER_TEMP/avd$api.log"
  "$ANDROID_HOME/emulator/emulator" -avd "pair$api" -port "$port" -no-snapshot -no-window \
    -no-boot-anim -noaudio -gpu swiftshader_indirect -no-metrics -cores 2 -memory 2048 \
    -partition-size 2048 >"$log" 2>&1 </dev/null &
  pid=$!
  # Wait for each AVD before starting the next one. Diagnose failures before
  # installing the harness or handing either device any test credentials.
  for attempt in {1..120}; do
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    if [[ $(adb -s "emulator-$port" get-state 2>/dev/null) == device ]]; then break; fi
    sleep 2
  done
  if [[ $(adb -s "emulator-$port" get-state 2>/dev/null) != device ]]; then
    echo "API $api emulator did not connect"
    grep -Ei 'error|fatal|panic|disk space|unknown option' "$log" | tail -20 || true
    exit 1
  fi
done
python3 scripts/pair.py
