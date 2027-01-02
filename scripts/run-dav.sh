#!/usr/bin/env bash
# Both temporary Android instances have already installed the paired test APK.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true ]]
umask 077
fixture=$(mktemp -d)
container="paired-dav-$RANDOM-$RANDOM"
cleanup() {
  docker rm -f "$container" >/dev/null 2>&1 || :
  rm -rf -- "$fixture"
}
trap cleanup EXIT
mkdir -p paired-evidence
openssl rand -hex 32 >"$fixture/pass"
printf 'android:%s\n' "$(openssl passwd -apr1 -stdin <"$fixture/pass")" >"$fixture/htpasswd"
chmod 644 "$fixture/htpasswd"
docker run -d --name "$container" -p 127.0.0.1:18789:80 \
  --tmpfs /usr/local/apache2/htdocs:rw,mode=0777 \
  -v "$PWD/tools/ci-webdav-httpd.conf:/usr/local/apache2/conf/httpd.conf:ro" \
  -v "$fixture/htpasswd:/usr/local/apache2/conf/daytrace-dav.htpasswd:ro" \
  httpd:2.4.62
curl --retry 20 --retry-all-errors --retry-delay 1 -sS -o /dev/null http://127.0.0.1:18789/
failed=0
for port in 5554 5556; do
  device=(adb -s "emulator-$port")
  "${device[@]}" reverse tcp:18789 tcp:18789
  "${device[@]}" shell -T 'run-as io.daytrace.app.debug sh -c "mkdir -p files && cat > files/apache-fixture"' <"$fixture/pass"
  "${device[@]}" shell am instrument -w -e class io.daytrace.app.RealStorageTest \
    io.daytrace.app.debug.test/androidx.test.runner.AndroidJUnitRunner >"$fixture/result"
  if grep -Fq 'OK (1 test)' "$fixture/result"; then
    "${device[@]}" exec-out run-as io.daytrace.app.debug cat files/dav-proof > "paired-evidence/dav-$port.txt"
    grep -E '^api=(26|36) .* writer=false$' "paired-evidence/dav-$port.txt"
  else
    grep -E '(Exception|Error|RealStorageTest.kt:)' "$fixture/result" | head -12 || :
    echo "::error title=pair dav $port::$(grep -oE '[A-Za-z.]+(Exception|Error)|RealStorageTest.kt:[0-9]+' "$fixture/result" | head -12 | tr '\n' ' ')" 
    failed=1
  fi
  "${device[@]}" reverse --remove tcp:18789
done
exit "$failed"
