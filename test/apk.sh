#!/bin/sh
# Is every asset that the app opens in the APK, under that name? Usage: apk.sh <apk>
cd "$(dirname "$0")/.." || exit 1
apk=${1:-app/build/outputs/apk/release/app-release.apk}
r=0
for a in $(grep -rhoE '(assets\.open|asset)\("[^"$]+"' app/src/main/java | cut -d'"' -f2); do
	if unzip -l "$apk" "assets/$a" >/dev/null; then echo "$a: ok"; else echo "$a: MISSING"; r=1; fi
done
exit $r
