#!/bin/bash
# 只换 classes.dex 的构建路径（不需要 aapt2 / zipalign / x86 环境）
# 适用于：只改 Java 代码、资源（res/）不变时。
#   资源真要改，还是用 build.sh（需要能跑 x86 版 aapt2）。
set -e
cd "$(dirname "$0")"

SDK=/workspace/sdkbuild
ANDROID_JAR=$SDK/android-35/android.jar
XPOSED_JAR=$SDK/api-82.jar
D8JAR=$SDK/android-14/lib/d8.jar
APKSIGNER=$SDK/android-14/lib/apksigner.jar
KS=$PWD/leaunlock.jks
KSPASS=leaunlock
BASE=$PWD/../ksu/payload/LeaUnlock.apk      # 现有 APK：资源/清单沿用，只替换 dex

[ -f "$ANDROID_JAR" ] || { echo "缺 $ANDROID_JAR"; exit 1; }
[ -f "$BASE" ]        || { echo "缺 $BASE（作为资源底座）"; exit 1; }

rm -rf build && mkdir -p build/classes build/out

echo "== 1) javac =="
find app/src/main/java -name '*.java' > build/srcs.txt
javac -source 8 -target 8 -nowarn -bootclasspath "$ANDROID_JAR" -cp "$XPOSED_JAR" \
      -d build/classes @build/srcs.txt

echo "== 2) d8 =="
java -cp "$D8JAR" com.android.tools.r8.D8 --release --min-api 24 --lib "$ANDROID_JAR" \
     --output build/out $(find build/classes -name '*.class')

echo "== 3) 替换 classes.dex（保留其余条目，去掉旧签名） =="
python3 - <<'PY'
import zipfile
base = '../ksu/payload/LeaUnlock.apk'
out = 'build/LeaUnlock.apk'
dex = open('build/out/classes.dex', 'rb').read()
zin = zipfile.ZipFile(base)
zout = zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED)
n_dex = 0
for it in zin.infolist():
    fn = it.filename
    if fn.upper().startswith('META-INF/') and fn.upper().endswith(('.SF', '.RSA', '.DSA', '.MF')):
        continue
    if fn == 'classes.dex':
        zout.writestr(it, dex); n_dex += 1
    else:
        zout.writestr(it, zin.read(fn))
zout.close()
assert n_dex == 1, 'base APK 里没有 classes.dex'
print('repacked, dex=%d bytes' % len(dex))
PY

echo "== 4) 签名 =="
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias leaunlock -keyalg RSA -keysize 2048 \
          -validity 10000 -storepass "$KSPASS" -keypass "$KSPASS" \
          -dname "CN=LeaUnlock,O=LeaUnlock,C=CN" >/dev/null 2>&1
  echo "新建签名证书: $KS（换签名需先卸载旧 APK）"
fi
java -jar "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KSPASS" --key-pass "pass:$KSPASS" \
     --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
     --min-sdk-version 24 --out build/LeaUnlock-signed.apk build/LeaUnlock.apk
java -jar "$APKSIGNER" verify --print-certs build/LeaUnlock-signed.apk | head -4

cp -f build/LeaUnlock-signed.apk build/LeaUnlock.apk
echo "== DONE =="
ls -la build/LeaUnlock-signed.apk
