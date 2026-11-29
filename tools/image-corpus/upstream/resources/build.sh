#!/bin/sh
set -eu
output=${1:?Usage: build.sh OUTPUT_DIRECTORY}
mkdir -p "$output"
output=$(cd "$output" && pwd)
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
api="$sdk/platforms/${ANDROID_PLATFORM:-android-35}/android.jar"
javac -J-XX:ActiveProcessorCount=1 --release 8 -cp "$api" -d "$temp" ResourceProbe.java
"$sdk/build-tools/${ANDROID_BUILD_TOOLS:-35.0.0}/d8" --min-api 29 --thread-count 1 --lib "$api" "$temp/ResourceProbe.class" --output "$output/resources.jar"
