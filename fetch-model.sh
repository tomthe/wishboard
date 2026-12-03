#!/usr/bin/env bash
# [swipe-neural] Download the decoder model bundle named in model.properties, verify its SHA-256 and
# install it into the app's assets (and the test reference into the test resources).
#
#   ./fetch-model.sh              # download from modelUrl
#   ./fetch-model.sh bundle.zip   # use a bundle that is already on disk (still checked)
#
# Needs curl (or wget), sha256sum and unzip. Used by local builds and by the F-Droid build recipe.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
prop() { grep "^$1=" model.properties | cut -d= -f2-; }
URL="$(prop modelUrl)"
SHA="$(prop modelSha256)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
ZIP="$TMP/model.zip"
if [ $# -gt 0 ]; then
    cp "$1" "$ZIP"
elif command -v curl >/dev/null; then
    curl -fsSL -o "$ZIP" "$URL"
else
    wget -q -O "$ZIP" "$URL"
fi
echo "$SHA  $ZIP" | sha256sum -c -
unzip -q "$ZIP" -d "$TMP/m"
ASSETS=app/src/german/assets/swipe_neural  # the German edition bundles the model
TESTRES=app/src/test/resources/swipe_neural
mkdir -p "$ASSETS" "$TESTRES"
cp "$TMP/m/encoder.onnx" "$TMP/m/lm.onnx" "$TMP/m/lexicon.bin" "$TMP/m/tokenizer.txt" "$ASSETS/"
cp "$TMP/m/golden.json" "$TESTRES/"
echo "installed model $(prop modelName) into $ASSETS"
