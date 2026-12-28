#!/usr/bin/env bash
# Offline acceptance of the signed v0.1.0 artifact. Update deliberately for the next version.
set -euo pipefail
apk=${1:?Expected signed candidate APK}
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
cert=fd92fda4bcea233677ab8b9efe2debe4634ef43f8e9c0cd8ddbf390c3d303ef9
bytes=$(stat -c %s "$apk")
echo "$bytes bytes"
((bytes > 0 && bytes <= 25000000))
sha256sum "$apk"
"$tools/zipalign" -P 16 -c 4 "$apk"
verified=$("$tools/apksigner" verify --min-sdk-version 26 --verbose --print-certs "$apk")
echo "$verified"
grep -Fxq 'Verified using v2 scheme (APK Signature Scheme v2): true' <<<"$verified"
grep -Fxq 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$verified"
grep -Fxq "Signer #1 certificate SHA-256 digest: $cert" <<<"$verified"
grep -Fxq 'Number of signers: 1' <<<"$verified"
info=$("$tools/aapt" dump badging "$apk")
grep -F "package: name='io.daytrace.app' versionCode='1' versionName='0.1.0'" <<<"$info"
grep -Fx "sdkVersion:'26'" <<<"$info"
grep -Fx "targetSdkVersion:'36'" <<<"$info"
grep -F "launchable-activity: name='io.daytrace.app.MainActivity'" <<<"$info"
if grep -Eq 'application-debuggable|android.permission.(INTERNET|ACCESS_NETWORK_STATE|READ_MEDIA_|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|CAMERA|RECORD_AUDIO|ACCESS_FINE_LOCATION)' <<<"$info"; then
    echo 'Unexpected offline build flags or permissions' >&2
    exit 1
fi
"$tools/aapt" dump permissions "$apk"
python3 - "$apk" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    assert z.testzip() is None
    libs = [path for path in z.namelist() if path.startswith("lib/")]
    print(*libs, sep="\n")
    abis = {path.split("/")[1] for path in libs}
    if abis != {"arm64-v8a", "x86_64"}:
        raise SystemExit("Unexpected native ABI set")
    if any(p.lower().endswith((".p12", ".key", ".keystore", ".jks")) for p in z.namelist()):
        raise SystemExit("Signing material found in package")
    assert {"assets/libraries.txt", "classes.dex", "AndroidManifest.xml"}.issubset(z.namelist())
PY
