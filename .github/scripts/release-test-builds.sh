#!/usr/bin/env bash
# Usage: release-test-builds.sh [both|stable|beta]
# For each channel, the newest test build ("test-<version>" pre-release) becomes the release "<version>".
set -euo pipefail
CHANNEL="${1:-both}"
REPO="${GITHUB_REPOSITORY}"
gh release list --repo "$REPO" --limit 100 --json tagName,createdAt,isPrerelease,isDraft \
  --jq 'map(select(.isDraft | not)) | sort_by(.createdAt) | reverse' > releases.json
released=0
for ch in stable beta; do
  [ "$CHANNEL" = both ] || [ "$CHANNEL" = "$ch" ] || continue
  # a beta's version has a "-" (1.2.0-beta.6+beacon.3); a stable one doesn't (1.1.1+beacon.6)
  if [ "$ch" = beta ]; then sel='contains("-")'; else sel='contains("-") | not'; fi
  TEST=$(jq -r "map(select((.tagName | startswith(\"test-\")) and (.tagName | ltrimstr(\"test-\") | $sel))) | .[0].tagName // empty" releases.json)
  if [ -z "$TEST" ]; then echo "No $ch test build waiting."; continue; fi
  VER="${TEST#test-}"
  TEST_AT=$(jq -r --arg t "$TEST" 'map(select(.tagName == $t)) | .[0].createdAt' releases.json)
  NEWER=$(jq -r --arg at "$TEST_AT" "map(select((.tagName | startswith(\"test-\") | not) and (.tagName | $sel) and .createdAt > \$at)) | .[0].tagName // empty" releases.json)
  if [ -n "$NEWER" ]; then echo "Skipping $TEST: $NEWER is newer and already released."; continue; fi
  if gh release view "$VER" --repo "$REPO" >/dev/null 2>&1; then echo "$VER is already released."; continue; fi
  SHA=$(gh api "repos/$REPO/git/ref/tags/$TEST" --jq '.object.sha')
  if [ "$(gh api "repos/$REPO/git/ref/tags/$TEST" --jq '.object.type')" = "tag" ]; then
    SHA=$(gh api "repos/$REPO/git/tags/$SHA" --jq '.object.sha')
  fi
  rm -rf "dl-$ch" && mkdir "dl-$ch"
  gh release download "$TEST" --repo "$REPO" --dir "dl-$ch" --pattern '*.apk'
  NOTES=$(gh release view "$TEST" --repo "$REPO" --json body --jq '.body' | sed -E 's/^Test build \([A-Za-z]+\), not released to everyone yet\. //')
  gh api "repos/$REPO/git/refs" -f ref="refs/tags/$VER" -f sha="$SHA" >/dev/null 2>&1 \
    || gh api -X PATCH "repos/$REPO/git/refs/tags/$VER" -f sha="$SHA" -F force=true >/dev/null
  if [ "$ch" = beta ]; then args=(--prerelease --latest=false); else args=(--latest); fi
  gh release create "$VER" dl-"$ch"/*.apk --repo "$REPO" --verify-tag --title "Nuvio $VER" --notes "$NOTES" "${args[@]}"
  gh release delete "$TEST" --repo "$REPO" -y --cleanup-tag || true
  echo "Released $ch $VER to everyone."
  echo "### Released $ch $VER to everyone" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
  released=$((released + 1))
done
echo "$released release(s) made."
