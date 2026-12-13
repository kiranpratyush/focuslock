#!/usr/bin/env bash
# Builds FocusLock for Android into build/focuslock.apk without Gradle:
# aapt2 + javac + d8 + apksigner from the Android SDK.
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)/android.jar
KEY=${FOCUSLOCK_KEYSTORE:-$HOME/.config/FocusLock/android.keystore}

# Face check (FaceWatcher): the LiteRT runtime and two face models, fetched
# once into vendor/ and checked against these hashes.
# Models: Qualcomm AI Hub MobileFaceNet export (RetinaFace detector +
# MobileFaceNet recognizer), Apache-2.0, huggingface.co/qualcomm/MobileFaceNet
fetch() {   # url sha256 file
  if [[ ! -f vendor/$3 ]] || ! echo "$2  vendor/$3" | sha256sum -c --status; then
    mkdir -p vendor
    curl -fsSL -o "vendor/$3" "$1"
    echo "$2  vendor/$3" | sha256sum -c --status || { echo "checksum mismatch: $3" >&2; rm -f "vendor/$3"; exit 1; }
  fi
}
LITERT=https://dl.google.com/android/maven2/com/google/ai/edge/litert
fetch $LITERT/litert/1.4.2/litert-1.4.2.aar 9b02cdf9db0a698b341b59e75c54ab8221d6304577cc43830d01024caf1fca74 litert.aar
fetch $LITERT/litert-api/1.4.2/litert-api-1.4.2.aar 66c2ba8086bd5cbf89bec2bd81c3de6c1a852312829cd55bc30c9dd26ffa357c litert-api.aar
fetch https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/mobile_facenet/releases/v0.68.0/mobile_facenet-tflite-float.zip \
    110a1469df475c818a2b7f7744676f42160e0925367cb3b1a162460e37f2b0e7 mobile_facenet.zip

rm -rf build && mkdir -p build/classes build/gen build/assets build/dex build/libs build/apk/lib
cp ../lockdown/blocklist.txt ../lockdown/blocklist-mobile.txt ../lockdown/mirror-tlds.txt build/assets/
unzip -q -j -o vendor/mobile_facenet.zip '*/face_detector.tflite' '*/face_recognizer.tflite' -d build/assets/
unzip -q -o -p vendor/litert.aar classes.jar > build/libs/litert.jar
unzip -q -o -p vendor/litert-api.aar classes.jar > build/libs/litert-api.jar
# Phones only (no x86): arm64 and 32-bit arm.
unzip -q -o vendor/litert.aar 'jni/arm64-v8a/*' 'jni/armeabi-v7a/*' -d build/libs/
cp -r build/libs/jni/* build/apk/lib/
LIBS=build/libs/litert.jar:build/libs/litert-api.jar

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -A build/assets \
    --min-sdk-version 29 --target-sdk-version 36 --java build/gen \
    -o build/unsigned.apk build/res.zip
javac -source 11 -target 11 -Xlint:-options -classpath "$JAR:$LIBS" -d build/classes \
    $(find src build/gen -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$JAR" --output build/dex \
    $(find build/classes -name '*.class') build/libs/litert.jar build/libs/litert-api.jar
(cd build/dex && zip -q ../unsigned.apk classes*.dex)
(cd build/apk && zip -q -r ../unsigned.apk lib)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

# One key for every build, so updates install over the old app.
if [[ ! -f $KEY ]]; then
  mkdir -p "$(dirname "$KEY")"
  keytool -genkeypair -keystore "$KEY" -storepass focuslock -keypass focuslock -alias focuslock \
      -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=FocusLock" >/dev/null
fi
"$BT/apksigner" sign --ks "$KEY" --ks-pass pass:focuslock --out build/focuslock.apk build/aligned.apk
echo "Built $(pwd)/build/focuslock.apk"
