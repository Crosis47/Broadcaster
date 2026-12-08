#!/usr/bin/env bash
set -euo pipefail

state=$1
previous=$2
extension=bootstrap/geyser/build/libs/MCXboxBroadcastExtension.jar
standalone=bootstrap/standalone/build/libs/MCXboxBroadcastStandalone.jar
egg="egg-m-c-xbox-broadcast.json"

case "$state" in
    missing|draft)
        range=HEAD
        if [[ -n "$previous" ]]; then
            range="refs/tags/$previous..HEAD"
        fi
        git log --pretty=format:'* %s (%h)' "$range" > release_notes.md
        if [[ "$state" == missing ]]; then
            gh release create "$BUILD_NUMBER" --verify-tag --draft --title "Build $BUILD_NUMBER (master)" \
                --notes-file release_notes.md
        fi
        expected_draft=true
        ;;
    published) expected_draft=false ;;
    *) echo "Unknown release state: $state" >&2; exit 1 ;;
esac

draft=$(gh release view "$BUILD_NUMBER" --json isDraft --jq .isDraft)
if [[ "$draft" != "$expected_draft" ]]; then
    echo "GitHub release $BUILD_NUMBER changed state. Rerun the release workflow." >&2
    exit 1
fi

if [[ "$draft" == true ]]; then
    if [[ "$state" == draft ]]; then
        gh release edit "$BUILD_NUMBER" --notes-file release_notes.md
    fi
    gh release upload "$BUILD_NUMBER" --clobber "$extension" "$standalone" "$egg"
fi

gh release download "$BUILD_NUMBER" --dir release-assets \
    --pattern "${extension##*/}" --pattern "${standalone##*/}" --pattern "$egg"
unzip -tq "release-assets/${extension##*/}"
unzip -tq "release-assets/${standalone##*/}"
jq -e '.scripts.installation.script | strings | length > 0' "release-assets/$egg" >/dev/null

if [[ "$draft" == true ]]; then
    cmp "$extension" "release-assets/${extension##*/}"
    cmp "$standalone" "release-assets/${standalone##*/}"
    cmp "$egg" "release-assets/$egg"
    gh release edit "$BUILD_NUMBER" --draft=false --latest
else
    gh release view "$BUILD_NUMBER" --json body --jq .body > release_notes.md
fi
