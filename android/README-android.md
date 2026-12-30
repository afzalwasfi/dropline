# DropLine for Android

A native Android app: Kotlin, Jetpack Compose and Media3. There is no WebView and no local web server.

- **`:core`** is a pure-Kotlin module with no Android dependencies. It holds the audio analyser (BPM, beat grid, key, sections, loudness) and the two-deck mix engine. Both are ports of the web app's `analyzer-worker.js`, `planner.js` and `engine.js`, and are tested on the PC against the JavaScript output.
- **`:app`** is the Android app:
  - Compose UI (Now Playing, Set, Add, Vibe, Listen Together).
  - A `MediaSessionService` for the notification, lock screen, headset and Bluetooth buttons, and background playback.
  - MediaCodec decoding, and an `AudioTrack` at the device's native sample rate.
  - Native Listen Together over WebRTC, compatible with the web version.
- **Python** ([Chaquopy](https://chaquo.com/chaquopy/)) is used for one thing only: yt-dlp, to resolve and download YouTube audio.

See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the design.

## Requirements

- JDK 17, Gradle 8.9 and the Android SDK (`platforms;android-34`, `build-tools;34.0.0`). No NDK is needed.
- Python 3.12 on the build machine. Chaquopy uses it to compile the bundled Python. Put its path in `~/.gradle/gradle.properties`: `buildPython=C:/path/to/python.exe`.
- Internet access for the first build. Gradle downloads AGP, Chaquopy, the Python runtime and yt-dlp.

## Build and test

```bat
set JAVA_HOME=<path to JDK 17>
set ANDROID_HOME=<path to the Android SDK>
gradle :core:test               rem analyser + engine tests on the PC
gradle :app:testDebugUnitTest   rem app tests (queue, controller, party protocol, UI screenshots)
gradle :app:assembleRelease -Pminify=true             rem phones (arm64): app\build\outputs\apk\release\app-release.apk
gradle :app:assembleRelease -Pminify=true -Pabis=x86_64 rem the same for the emulator
```

The release build is shrunk and optimised with R8 (keep rules in `app/proguard-rules.pro`) and signed with the
build PC's debug key (`~/.android/debug.keystore`), so it only installs over releases built with that same key. `build-apk.bat` builds it, then copies the APK to
`..\DropLine.apk`. Edit the paths at the top of it for your machine.

- **Screenshot tests** use [Paparazzi](https://github.com/cashapp/paparazzi). To re-record them, run `gradle :app:recordPaparazziDebug`.
- **Fixtures:** the analyser and engine tests read reference audio and analysis from `core/fixtures/`. The folder is git-ignored; export it from `web/fixturetest.html` with the server started as `DROPLINE_DEV=1`. Tests that need it skip themselves when it's missing.

## Install

- **With adb:** run `adb install -r DropLine.apk`.
- **Without adb:** copy the APK to the phone, open it, and allow "Install unknown apps".

## On the phone

- **Background play:** the mix keeps playing with the screen off. It shows a media notification with play/pause and skip.
- **Notifications:** on Android 13 and later, the app asks for notification permission the first time you press Start.
- **First YouTube link:** the first one takes a few seconds longer while Python starts.
- **Listen Together:** uses no microphone. The app streams its own mix output.
- **Logs:** `adb logcat -s DropLine python.stdout python.stderr`.
