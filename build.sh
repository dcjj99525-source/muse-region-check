#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME=$HOME/workspace/android-toolchain/jdk
export PATH=$JAVA_HOME/bin:$PATH
SDK=$HOME/workspace/android-toolchain/sdk
BT=$SDK/build-tools/34.0.0
JAR=$SDK/platforms/android-34/android.jar
rm -rf build
mkdir -p build/res build/classes build/dex
$BT/aapt2 compile -o build/res res/values/strings.xml res/xml/accessibility_service_config.xml res/drawable/ic_launcher_background.xml res/drawable/ic_launcher_foreground.xml res/mipmap-anydpi-v26/ic_launcher.xml res/mipmap-anydpi-v26/ic_launcher_round.xml
$BT/aapt2 link -o build/app-unsigned.apk --manifest AndroidManifest.xml -I $JAR \
  -A assets \
  --min-sdk-version 26 --target-sdk-version 34 build/res/*.flat
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath $JAR -d build/classes \
  src/com/jj/museregioncheck/*.java
$BT/d8 --lib $JAR --output build/dex build/classes/com/jj/museregioncheck/*.class
(cd build/dex && zip -q -u ../app-unsigned.apk classes.dex)
$BT/zipalign -f -p 4 build/app-unsigned.apk build/app-aligned.apk
$BT/apksigner sign --ks release.keystore --ks-pass file:keystore-password.txt \
  --out build/MuseRegionCheck.apk build/app-aligned.apk
cp build/MuseRegionCheck.apk ~/workspace/your_files/MuseRegionCheck.apk
echo BUILD_OK
