#!/bin/sh -e
# usage: KOTLINC=... ANDROID_JAR=... ./build-apk.sh  (needs aapt2, dx, zipalign, apksigner)
S=app/src/main; rm -rf out; mkdir out
$KOTLINC $S/java/app/astro/*.kt -cp $ANDROID_JAR -no-jdk -jvm-target 1.8 -Xlambdas=class -Xsam-conversions=class -include-runtime -d out/app.jar
zip -qd out/app.jar 'META-INF/versions/*' module-info.class 2>/dev/null || true
dalvik-exchange --dex --min-sdk-version=26 --output=out/classes.dex out/app.jar
sed 's/<manifest /<manifest package="app.astro" /' $S/AndroidManifest.xml > out/AndroidManifest.xml
aapt2 link -I $ANDROID_JAR --manifest out/AndroidManifest.xml --min-sdk-version 26 --target-sdk-version 34 --version-code 14 --version-name 1.4 -o out/u.apk
(cd out && zip -q u.apk classes.dex)
zipalign -f 4 out/u.apk out/a.apk
[ -f debug.jks ] || keytool -genkeypair -keystore debug.jks -storepass android -keypass android -alias d -keyalg RSA -validity 10000 -dname CN=debug 2>/dev/null
apksigner sign --ks debug.jks --ks-pass pass:android --out out/AstroStack.apk out/a.apk
