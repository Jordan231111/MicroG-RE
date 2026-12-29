#!/usr/bin/env bash
# Writes microg-release.json for a release that was just published and pushes it to the branch.
# MicroG and Morphe patches read this file from raw.githubusercontent.com to check for updates,
# which needs no GitHub API calls and so is never rate limited.
#
# Usage: publish-release-json.sh <version> <release notes file> <apk>...
set -euo pipefail

VERSION="$1"
NOTES_FILE="$2"
shift 2

# This fork retains the original package and signer. Publish the same release to 7.x and 8.x.
RELEASE_JSON="microg-release.json"
BRANCH="${GITHUB_REF_NAME:-$(git rev-parse --abbrev-ref HEAD)}"
REPOSITORY="${GITHUB_REPOSITORY:-Jordan231111/MicroG-RE}"
DOWNLOAD_BASE="https://github.com/${REPOSITORY}/releases/download/${VERSION}"

ASSETS="[]"
for APK in "$@"; do
  NAME=$(basename "$APK")
  SIZE=$(wc -c < "$APK")
  ASSETS=$(jq -c --arg name "$NAME" --arg url "$DOWNLOAD_BASE/$NAME" --argjson size "$SIZE" \
    '. + [{name: $name, download_url: $url, size: $size}]' <<< "$ASSETS")
done

# Never replace either feed with an incomplete or mislabeled set of APKs.
jq -e --arg base "microg-$VERSION" '
  (map(.name) | sort) == (["", "-noicon", "-icon-arm64-v8a", "-icon-armeabi-v7a",
    "-noicon-arm64-v8a", "-noicon-armeabi-v7a"] | map($base + . + ".apk") | sort)
  and all(.[]; .size > 0)
' <<< "$ASSETS" >/dev/null || { echo "Expected all six MicroG RE variants for $VERSION" >&2; exit 1; }

# Same fields as the Morphe Manager app-release.json, plus every APK of the release so each
# MicroG variant can update to the same variant.
jq -n \
  --arg created_at "$(date -u +%Y-%m-%dT%H:%M:%S)" \
  --rawfile description "$NOTES_FILE" \
  --arg download_url "$DOWNLOAD_BASE/microg-$VERSION.apk" \
  --arg version "$VERSION" \
  --argjson assets "$ASSETS" \
  '{created_at: $created_at, description: $description, download_url: $download_url,
    version: $version, assets: $assets}' > "$RELEASE_JSON"
cat "$RELEASE_JSON"

# The file must not reach the branch until the APKs it points at can be downloaded.
for URL in $(jq -r '.assets[].download_url' "$RELEASE_JSON"); do
  for ATTEMPT in $(seq 1 30); do
    if curl -sfIL -o /dev/null "$URL"; then
      break
    fi
    if [ "$ATTEMPT" = 30 ]; then
      echo "::error::$URL is still unavailable"
      exit 1
    fi
    sleep 10
  done
done

cp "$RELEASE_JSON" app-release.json
git add "$RELEASE_JSON" app-release.json
git commit -m "chore: Publish release $VERSION [skip ci]" -- "$RELEASE_JSON" app-release.json

# The version bump was pushed moments ago, so rebase once if the branch moved since.
if ! git push origin "HEAD:refs/heads/$BRANCH"; then
  git pull --rebase origin "$BRANCH"
  git push origin "HEAD:refs/heads/$BRANCH"
fi
