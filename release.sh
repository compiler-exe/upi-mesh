#!/usr/bin/env bash
# Publish a new version of the Android app to GitHub Releases.
# Phones running the app see "Update available" on their Home screen next time they open it online.
#
#   ./release.sh "What changed"
#
# Needs: gh (logged in), and every release built on THIS laptop (updates must be signed with the same key).
set -euo pipefail
cd "$(dirname "$0")"
MSG="${1:-New version}"

git add -A
git commit -m "$MSG" || echo "(nothing new to commit)"
CODE=$(git rev-list --count HEAD)          # the version number the app is built with

./gradlew :android:assembleDebug --console=plain -q
cp android/build/outputs/apk/debug/android-debug.apk "upi-mesh-$CODE.apk"
git push
gh release create "v0.$CODE" "upi-mesh-$CODE.apk" --title "UPI Mesh v0.$CODE" --notes "$MSG" --latest
rm "upi-mesh-$CODE.apk"
echo "Released v0.$CODE: phones will offer the update when they next open the app online."
