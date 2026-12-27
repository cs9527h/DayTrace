#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${ANDROID_HOME:?}" "${KEYSTORE_B64:?}" "${KEY_ALIAS:?}" "${KS_PASSWORD:?}" "${KEY_PASSWORD:?}"
: "${CERT_SHA256:?Expected certificate digest from the owner offline copy is required}"
[[ $CERT_SHA256 =~ ^[0-9a-fA-F]{64}$ ]]
input=${1:?Pass unsigned APK path}
out=${2:?Pass empty output directory}
tools="$ANDROID_HOME/build-tools/36.0.0"
mkdir -p "$out"
[[ -z $(ls -A "$out") ]]
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/daytrace.XXXXXXXX")
cleanup() {
  find "$work" -maxdepth 1 -type f -delete
  rmdir "$work"
}
trap cleanup EXIT
printf '%s' "$KEYSTORE_B64" | base64 --decode > "$work/signing.p12"
unset KEYSTORE_B64
apk=DayTrace-v0.1.0.apk
"$tools/zipalign" -P 16 -f 4 "$input" "$work/aligned.apk"
"$tools/apksigner" sign --ks "$work/signing.p12" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KS_PASSWORD --key-pass env:KEY_PASSWORD --v4-signing-enabled false \
  --out "$work/$apk" "$work/aligned.apk"
unset KS_PASSWORD KEY_PASSWORD
"$tools/zipalign" -P 16 -c 4 "$work/$apk"
"$tools/apksigner" verify --min-sdk-version 26 --verbose --print-certs "$work/$apk" > "$work/verify.txt"
grep -Fx "Signer #1 certificate SHA-256 digest: ${CERT_SHA256,,}" "$work/verify.txt"
grep -Fx 'Verified using v2 scheme (APK Signature Scheme v2): true' "$work/verify.txt"
"$tools/aapt" dump badging "$work/$apk" > "$work/badging"
grep -F "package: name='io.daytrace.app' versionCode='1' versionName='0.1.0'" "$work/badging"
grep -Fx "sdkVersion:'26'" "$work/badging"
grep -Fx "targetSdkVersion:'36'" "$work/badging"
if grep -Eq "application-debuggable|android.permission.INTERNET" "$work/badging"; then
  echo 'Unexpected manifest change in offline release' >&2
  exit 1
fi
bytes=$(stat -c %s "$work/$apk")
echo "$bytes bytes"
((bytes > 0 && bytes <= 25000000))
cp "$work/$apk" "$out/$apk"
(cd "$out" && sha256sum "$apk" > SHA256SUMS.txt && sha256sum --check SHA256SUMS.txt)
