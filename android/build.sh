#!/usr/bin/env bash
# Builds the PureAlarm APK with the plain Android tools (no Gradle):
#   aapt (resources + the web app from ../site) -> javac -> d8 or dx (dex) -> zipalign -> apksigner
#
#   VERSION=1.0.0 VERSION_CODE=1 android/build.sh
#
# With an Android SDK (ANDROID_HOME): uses its newest build-tools and platform.
# Without one, name the tools, e.g. on Ubuntu (apt install aapt dalvik-exchange zipalign apksigner):
#   ANDROID_JAR=/path/android.jar AAPT=aapt DX=dalvik-exchange ZIPALIGN=zipalign APKSIGNER=apksigner android/build.sh
# Signing: KEYSTORE / KEYSTORE_PASSWORD / KEY_ALIAS, default android/purealarm.keystore.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK" ] && [ -d "$SDK/build-tools" ]; then
  BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
  : "${ANDROID_JAR:=$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)/android.jar}"
  : "${AAPT:=$BT/aapt}" "${ZIPALIGN:=$BT/zipalign}" "${APKSIGNER:=$BT/apksigner}"
  [ -x "$BT/d8" ] && : "${D8:=$BT/d8}"
fi
: "${ANDROID_JAR:?ANDROID_JAR oder ANDROID_HOME fehlt}" "${AAPT:?}" "${ZIPALIGN:?}" "${APKSIGNER:?}"
VERSION="${VERSION:-1.0.0}"
VERSION_CODE="${VERSION_CODE:-1}"
KEYSTORE="${KEYSTORE:-purealarm.keystore}"
KEYSTORE_PASSWORD="${KEYSTORE_PASSWORD:-purealarm}"
KEY_ALIAS="${KEY_ALIAS:-purealarm}"
echo "PureAlarm $VERSION ($VERSION_CODE) gegen $ANDROID_JAR"

rm -rf build && mkdir -p build/gen/io/github/purealarm build/classes build/dex build/assets/site
cp -R ../site/. build/assets/site/
rm -rf build/assets/site/data build/assets/site/sw.js
cat > build/gen/io/github/purealarm/Config.java <<JAVA
package io.github.purealarm;
final class Config {
    static final String VERSION = "$VERSION";
    private Config() { }
}
JAVA

# targetSdk 34: Android 15 would otherwise draw the app under the status bar
"$AAPT" package -f -M AndroidManifest.xml -S res -A build/assets -I "$ANDROID_JAR" -J build/gen \
  --min-sdk-version 24 --target-sdk-version 34 --version-code "$VERSION_CODE" --version-name "$VERSION" \
  -F build/unsigned.apk

javac -encoding UTF-8 -source 8 -target 8 -nowarn -Xlint:-options \
  -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" -d build/classes \
  $(find src build/gen -name '*.java')

if [ -n "${D8:-}" ]; then
  "$D8" --release --min-api 24 --lib "$ANDROID_JAR" --output build/dex $(find build/classes -name '*.class')
else
  "${DX:?D8 oder DX fehlt}" --dex --min-sdk-version=24 --output=build/dex/classes.dex build/classes
fi
(cd build/dex && zip -q -u ../unsigned.apk classes.dex)
"$ZIPALIGN" -f -p 4 build/unsigned.apk build/aligned.apk
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASSWORD" --ks-key-alias "$KEY_ALIAS" \
  --min-sdk-version 24 --out "build/PureAlarm-$VERSION.apk" build/aligned.apk
"$APKSIGNER" verify --min-sdk-version 24 "build/PureAlarm-$VERSION.apk"
ls -la "build/PureAlarm-$VERSION.apk"
