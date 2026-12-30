#!/usr/bin/env bash
# CI can inspect the release manifest and packaged ABIs without any production secrets.
set -euo pipefail
apk=${1:?Pass unsigned release APK}
tool="${ANDROID_HOME:?}/build-tools/36.0.0/aapt"
bytes=$(stat -c %s "$apk")
(( bytes > 0 && bytes <= 25000000 ))
meta=$("$tool" dump badging "$apk")
grep -F "package: name='io.daytrace.app' versionCode='2' versionName='0.1.1'" <<< "$meta"
grep -Fx "sdkVersion:'26'" <<< "$meta"
grep -Fx "targetSdkVersion:'36'" <<< "$meta"
grep -Fx "native-code: 'arm64-v8a' 'x86_64'" <<< "$meta"
if grep -Eq "application-debuggable|android.permission.(INTERNET|ACCESS_NETWORK_STATE|READ_MEDIA_|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|CAMERA|RECORD_AUDIO|ACCESS_FINE_LOCATION)" <<< "$meta"; then
    echo "Unexpected capability in offline build" >&2
    exit 1
fi
unzip -tq "$apk"
