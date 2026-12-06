# Android app-private storage check

This opt-in test checks the storage refusal on an Android 14 (API 34) emulator.
It calls a generated SDK against a synthetic loopback server. It checks that an
app-owned `noBackupFilesDir` is refused before a network request or disk write,
then exercises sign-in, read, and logout using a memory session. A fresh
process with the loopback server removed must still refuse the protected read.

Use a Kotlin CLI build that supports generating offline reads, JDK 27, Gradle
9.8.1, Android SDK Platform 34, and Build Tools 37.0.0. Start a dedicated API 34
emulator. Run the commands from the repository root with those tools on
`PATH`, `ANDROID_HOME` set, and an empty scratch directory available.

```sh
runtime_root="$PWD"
scratch=/absolute/path/to/empty/scratch
serial=emulator-5554
cp -R tests/android-device-store/. "$scratch/"
cd "$scratch"
chik generate
android_jar="$ANDROID_HOME/platforms/android-34/android.jar"
tools="$ANDROID_HOME/build-tools/37.0.0"
gradle --no-daemon "-PruntimeRoot=$runtime_root" "-PandroidJar=$android_jar" androidJars
mkdir dex
java -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 34 --lib "$android_jar" --output dex build/androidJars/*.jar
"$tools/aapt" package -f -M AndroidManifest.xml -I "$android_jar" -F unsigned.apk
(cd dex && zip -q ../unsigned.apk classes*.dex)
"$tools/zipalign" -f 4 unsigned.apk aligned.apk
keytool -genkeypair -alias fixture -keyalg RSA -dname CN=Fixture \
  -keystore fixture.jks -storepass android -keypass android -validity 1
java -jar "$tools/lib/apksigner.jar" sign --ks fixture.jks \
  --ks-pass pass:android --out offline.apk aligned.apk
python3 verify.py "$ANDROID_HOME/platform-tools/adb" "$serial" offline.apk
```

The script installs an instrumentation-only APK and removes it on exit.
Delete the scratch directory after the run. The signing key and credentials
are test fixtures.
