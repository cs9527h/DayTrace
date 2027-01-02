#!/usr/bin/env bash
# CI can inspect the release manifest and packaged ABIs without any production secrets.
#
# Capability profiles (fail-closed):
#   offline            Offline candidate gate: no INTERNET / ACCESS_NETWORK_STATE.
#   experimental-sync  0.2.0 experimental sync build only: exactly the two
#                      owner-authorized network permissions, nothing else new.
# The profile comes from $2 when given, else from the committed declaration in
# scripts/build-capability-profile, else defaults to offline. An unknown or
# malformed declaration fails the check instead of silently widening it.
# Formal/offline releases must pass "offline" explicitly; scripts/sign.sh and
# scripts/verify-apk.sh remain offline-only gates regardless of this profile.
set -euo pipefail
apk=${1:?Pass unsigned release APK}
script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
profile=${2:-}
if [[ -z $profile && -f $script_dir/build-capability-profile ]]; then
    profile=$(<"$script_dir/build-capability-profile")
    profile=${profile//[[:space:]]/}
fi
profile=${profile:-offline}
case $profile in
    offline|experimental-sync) ;;
    *)
        echo "Unknown capability profile: $profile" >&2
        exit 1
        ;;
esac
tool="${ANDROID_HOME:?}/build-tools/36.0.0/aapt"
bytes=$(stat -c %s "$apk")
(( bytes > 0 && bytes <= 25000000 ))
meta=$("$tool" dump badging "$apk")
grep -F "package: name='io.daytrace.app' versionCode='26' versionName='0.2.15'" <<< "$meta"
grep -Fx "sdkVersion:'26'" <<< "$meta"
grep -Fx "targetSdkVersion:'36'" <<< "$meta"
grep -Fx "native-code: 'arm64-v8a' 'x86_64'" <<< "$meta"
# Sensitive capabilities are forbidden under every profile.
if grep -Eq "application-debuggable|android.permission.(ACCESS_WIFI_STATE|CHANGE_NETWORK_STATE|CHANGE_WIFI_STATE|READ_MEDIA_|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|CAMERA|RECORD_AUDIO|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION)" <<< "$meta"; then
    echo "Unexpected capability in $profile build" >&2
    exit 1
fi
case $profile in
    offline)
        if grep -Eq "android.permission.(INTERNET|ACCESS_NETWORK_STATE)" <<< "$meta"; then
            echo "Unexpected capability in offline build" >&2
            exit 1
        fi
        ;;
    experimental-sync)
        # Allowlist, not a blanket exemption: both authorized permissions must
        # be present exactly once, so a dropped or duplicated declaration is
        # caught instead of passing unnoticed.
        for permission in INTERNET ACCESS_NETWORK_STATE; do
            count=$(grep -Fc "uses-permission: name='android.permission.$permission'" <<< "$meta" || true)
            if [[ $count -ne 1 ]]; then
                echo "Experimental sync build must declare android.permission.$permission exactly once (found $count)" >&2
                exit 1
            fi
        done
        ;;
esac
manifest=$("$tool" dump xmltree "$apk" AndroidManifest.xml)
grep -Eq 'android:usesCleartextTraffic.*0x0$' <<<"$manifest"
if grep -q 'android:networkSecurityConfig' <<<"$manifest"; then
    echo "Unexpected network override" >&2
    exit 1
fi
unzip -tq "$apk"
echo "Capability profile: $profile"
