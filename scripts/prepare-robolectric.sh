#!/usr/bin/env bash
# Pin the API 34 runtime and the Android 15 resources used by Robolectric 4.15.1.
# Recheck Maven Central's .sha256 files alongside libs.versions.toml upgrades.
set -euo pipefail
group=org/robolectric/android-all-instrumented
root="$HOME/.m2/repository/$group"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

fetch() {
    local version=$1 kind=$2 expected=$3
    local path="$version/android-all-instrumented-$version.$kind"
    if [[ -f "$root/$path" ]]; then
        printf '%s  %s\n' "$expected" "$root/$path" | sha256sum --check -
        return
    fi
    mkdir -p "$root/$version"
    # Central may redirect binary downloads or rate-limit a runner. Never
    # move a redirect body or a partial response into the local repository.
    local host
    for host in repo.maven.apache.org maven-central.storage-download.googleapis.com repo1.maven.org; do
        if curl --proto '=https' --proto-redir '=https' --location --fail --silent --show-error \
            --retry 2 --retry-max-time 90 --max-time 120 --output "$tmp/part" \
            --write-out "$host %{response_code} %{size_download} bytes\n" \
            "https://$host/maven2/$group/$path" &&
            printf '%s  %s\n' "$expected" "$tmp/part" | sha256sum --check -; then
            mv "$tmp/part" "$root/$path"
            return
        fi
    done
    echo "Cannot verify $path" >&2
    return 1
}

fetch 14-robolectric-10818077-i7 pom 66fd972dda30382c94afc84414cdb62bfdd7a43ddd558ccda0f04a92ab9aea1a
fetch 14-robolectric-10818077-i7 jar 3fdac2d463f431c6b8d83b9d0ca739e795de75fffedee648c6761bd4bd864701
fetch 15-robolectric-12650502-i7 pom 240192e23c3804d261947eca9cc7de028fcd6955d7f97ab1a7cd3d1315019e71
fetch 15-robolectric-12650502-i7 jar 33c2d7cc4186d4605269d5d411fa1818972c5b30a9f70bfbbd3d430b076af52f
