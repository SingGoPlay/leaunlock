#!/bin/bash
# 在 workspace 的 Linux 里手工构建 LSPosed 模块 APK（无需 Android Studio）
set -e
cd "$(dirname "$0")"

SDK=/workspace/sdkbuild
BT=$SDK/android-14
AAPT2="qemu-x86_64-static $BT/aapt2"
ZIPALIGN="qemu-x86_64-static $BT/zipalign"
D8JAR=$BT/lib/d8.jar
APKSIGNER=$BT/lib/apksigner.jar
ANDROID_JAR=$SDK/android-35/android.jar
XPOSED_JAR=$SDK/api-82.jar

rm -rf build && mkdir -p build/classes build/out

echo "== 1) aapt2 compile 资源 =="
$AAPT2 compile --dir app/src/main/res -o build/res.zip

echo "== 2) javac =="
find app/src/main/java -name '*.java' > build/srcs.txt
javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -cp "$XPOSED_JAR" \
      -d build/classes @build/srcs.txt

echo "== 3) d8 -> classes.dex =="
java -cp "$D8JAR" com.android.tools.r8.D8 \
     --release --min-api 24 --lib "$ANDROID_JAR" \
     --output build/out $(find build/classes -name '*.class')

echo "== 4) aapt2 link =="
$AAPT2 link -o build/out/base.apk \
     -I "$ANDROID_JAR" \
     --manifest app/src/main/AndroidManifest.xml \
     -R build/res.zip --auto-add-overlay \
     --min-sdk-version 24 --target-sdk-version 34 \
     --version-code 1 --version-name 1.0

echo "== 5) 打包 classes.dex / assets =="
python3 - <<'PY'
import zipfile, os
base='build/out/base.apk'; out='build/unsigned.apk'
zin=zipfile.ZipFile(base)
zout=zipfile.ZipFile(out,'w',zipfile.ZIP_DEFLATED)
names=set()
for it in zin.infolist():
    zout.writestr(it, zin.read(it.filename)); names.add(it.filename)
zin.close()
if 'classes.dex' not in names:
    zout.write('build/out/classes.dex', 'classes.dex')
if 'assets/xposed_init' not in names:
    zout.write('app/src/main/assets/xposed_init', 'assets/xposed_init')
zout.close()
print('packed ->', out)
PY

echo "== 6) zipalign =="
$ZIPALIGN -f 4 build/unsigned.apk build/aligned.apk

echo "== 7) 签名 =="
if [ ! -f build/ks.jks ]; then
  keytool -genkeypair -keystore build/ks.jks -storepass 123456 -keypass 123456 \
    -alias key0 -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LeaUnlock, OU=dev, O=dev, L=x, ST=x, C=CN" >/dev/null 2>&1
fi
java -jar "$APKSIGNER" sign --ks build/ks.jks --ks-pass pass:123456 --key-pass pass:123456 \
     --v1-signing-enabled true --v2-signing-enabled true \
     --out build/LeaUnlock.apk build/aligned.apk

echo "== DONE =="
ls -la build/LeaUnlock.apk
