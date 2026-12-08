#!/usr/bin/env bash
set -euo pipefail

jar=$1
response=$(mktemp)
trap 'rm -f "$response"' EXIT
status=$(curl --silent --show-error --retry 3 --output "$response" --write-out '%{http_code}' \
    "https://api.modrinth.com/v2/project/mcxboxbroadcast/version/$BUILD_NUMBER")

case "$status" in
    200)
        sha512=$(sha512sum "$jar")
        sha512=${sha512%% *}
        if ! jq -e --arg number "$BUILD_NUMBER" --arg hash "$sha512" \
            '.version_number == $number and any(.files[]; .primary and .hashes.sha512 == $hash)' \
            "$response" >/dev/null; then
            echo "Modrinth build $BUILD_NUMBER exists with a different artifact" >&2
            exit 1
        fi
        echo "Modrinth build $BUILD_NUMBER already contains this artifact"
        ;;
    404)
        ./gradlew -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64 \
            :bootstrap-geyser:modrinth "-PmodrinthJar=$jar"
        ;;
    *)
        echo "Modrinth build lookup failed (HTTP $status)" >&2
        exit 1
        ;;
esac
