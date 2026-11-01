#!/usr/bin/env bash
# Builds the Lotus Ledger debug APK and signs it with the local debug key.
# Output: forge-gui-android/target/forge-debug.apk. See lotus-ledger/docs/android.md.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21+9}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export PATH="$JAVA_HOME/bin:$HOME/tools/apache-maven-3.9.11/bin:$PATH"
# The android-maven-plugin's signer reaches into JDK internals.
export MAVEN_OPTS="--add-exports=java.base/sun.security.pkcs=ALL-UNNAMED --add-exports=java.base/sun.security.x509=ALL-UNNAMED --add-exports=java.base/sun.security.util=ALL-UNNAMED"
mvn -B -q -pl forge-gui-android -am -P android-debug -DskipTests -Dcheckstyle.skip -Dandroid.sdk.path="$ANDROID_HOME" package

# The plugin's v1 signature does not verify; re-sign with the SDK's tools.
BT="$ANDROID_HOME/build-tools/35.0.0"
KS="$HOME/.android/debug.keystore"
if [ ! -f "$KS" ]; then
  mkdir -p "$HOME/.android"
  keytool -genkeypair -keystore "$KS" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi
cd forge-gui-android/target
APK=$(ls -t forge-android-*.apk | head -1)
zip -q -d "$APK" 'META-INF/CERT.*' 'META-INF/MANIFEST.MF' || true
"$BT/zipalign" -p -f 4 "$APK" forge-debug-aligned.apk
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out forge-debug.apk forge-debug-aligned.apk 2>/dev/null
"$BT/apksigner" verify forge-debug.apk 2>/dev/null
echo "$(pwd)/forge-debug.apk"
