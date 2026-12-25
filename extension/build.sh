#!/bin/bash
# Builds extension/build/firstpick.jar and copies it to extension/firstpick.jar (either path works in Burp). Needs a JDK 17 or newer and curl. Run: bash extension/build.sh
set -euo pipefail
cd "$(dirname "$0")"
V=2026.7
SHA=389b66ea5b11fe8680debc8fdaa7afa91a43b6d4
mkdir -p lib build
[ -f lib/montoya-api.jar ] || curl -sfL -o lib/montoya-api.jar \
  "https://repo1.maven.org/maven2/net/portswigger/burp/extensions/montoya-api/$V/montoya-api-$V.jar"
[ "$(shasum lib/montoya-api.jar | cut -d' ' -f1)" = "$SHA" ] || { echo "montoya-api.jar doesn't match its checksum" >&2; exit 1; }
rm -rf build/classes && mkdir -p build/classes
javac --release 17 -Xlint:all,-serial -cp lib/montoya-api.jar -d build/classes src/triage/*.java
cp ../triage/payload_prompt.txt build/classes/payload_prompt.txt
cp ../triage/refine_prompt.txt build/classes/refine_prompt.txt
cp ../triage/features.json build/classes/features.json
cp ../triage/feature_prompt.txt build/classes/feature_prompt.txt
cp ../triage/feature_label_prompt.txt build/classes/feature_label_prompt.txt
cp res/logo-*.png build/classes/
jar cf build/firstpick.jar -C build/classes .
cp build/firstpick.jar firstpick.jar
echo "Built: $(pwd)/build/firstpick.jar (also copied to $(pwd)/firstpick.jar)"
