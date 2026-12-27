#!/usr/bin/env bash
set -euo pipefail
cd "${1:?Pass signed artifact directory}"
sha256sum --check SHA256SUMS.txt
for install in first replace; do
    args=()
    if [[ "$install" == replace ]]; then args+=(-r); fi
    adb install "${args[@]}" DayTrace-v0.1.0.apk
    output=$(adb shell am start -W -n io.daytrace.app/.MainActivity)
    echo "$output"
    grep -Fq 'Status: ok' <<< "$output"
    sleep 3
    adb shell pidof io.daytrace.app
    adb shell dumpsys activity activities | grep -E '(topResumedActivity|mResumedActivity|ResumedActivity|mFocusedActivity).*io\.daytrace\.app/'
    adb shell am force-stop io.daytrace.app
done
