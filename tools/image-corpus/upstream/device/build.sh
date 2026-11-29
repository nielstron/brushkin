#!/bin/sh
# Build the test-only APK that invokes Brushkin's installed image importers.
set -eu
out=${1:?Usage: build.sh OUTPUT_DIRECTORY}
mkdir -p "$out"
out=$(cd "$out" && pwd)
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
tools="$sdk/build-tools/${ANDROID_BUILD_TOOLS:-35.0.0}"
api="$sdk/platforms/${ANDROID_PLATFORM:-android-35}/android.jar"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
javac -J-XX:ActiveProcessorCount=1 --release 8 -cp "$api" -d "$temp" FullCorpus.java instrument/FullCorpusInstrumentation.java
mkdir "$temp/dex"
"$tools/d8" --min-api 29 --lib "$api" --thread-count 1 --output "$temp/dex" "$temp/FullCorpus.class" "$temp/test/brushkin/corpus/FullCorpusInstrumentation.class"
"$tools/aapt2" link -o "$temp/dex/base.apk" --manifest instrument/AndroidManifest.xml -I "$api"
(cd "$temp/dex" && zip -q -0 base.apk classes.dex)
"$tools/zipalign" -f 4 "$temp/dex/base.apk" "$temp/aligned.apk"
"$tools/apksigner" sign --ks "${ANDROID_DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out "$out/full-instrumentation.apk" "$temp/aligned.apk"
"$tools/apksigner" verify "$out/full-instrumentation.apk"
echo "Built $out/full-instrumentation.apk"
