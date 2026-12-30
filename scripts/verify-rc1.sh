#!/usr/bin/env bash
# One exact signed build, transferred without storing APKs or a keystore in Git.
set -euo pipefail
test "$#" = 2
printf '%s  %s\n' c672ce4f8eb51bee59d1dbe0e1c111794987f88a28a99aaa570361dea4feec7d "$1" | sha256sum -c -
printf '%s  %s\n' 7849af972d790b9f3a465b6bbacdb356a697568ae2329cbb83ad0d19348142c0 "$2" | sha256sum -c -
mkdir dist
zstd -d --patch-from="$1" "$2" -o dist/DayTrace-v0.1.0.apk
printf '%s  %s\n' 352e3aad4179e5bc8b12c62e9da569d4c924b5215c4f5db9bed6e13e64cc2fbc DayTrace-v0.1.0.apk >dist/SHA256SUMS.txt
(cd dist && sha256sum -c SHA256SUMS.txt)
scripts/verify-apk.sh dist/DayTrace-v0.1.0.apk
cp docs/{RELEASE_NOTES,INSTALL,KNOWN_ISSUES}.md dist/
