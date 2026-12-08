# DropLine for Android

This project packages the DropLine web app and its Python server (`../server.py` plus yt-dlp) into a standalone APK.

- **Python:** the server runs inside the app through [Chaquopy](https://chaquo.com/chaquopy/).
- **UI:** the mixer is shown in a full-screen WebView at `http://127.0.0.1:8765/`. If that port is busy, the server uses the next free one.

## Layout

| Path | Purpose |
|---|---|
| `app/build.gradle` | AGP 8.5.2 and Chaquopy 16.1.0 (Python 3.12, `pip install yt-dlp certifi`). |
| `app/src/main/python/dropline_android.py` | Sets `DROPLINE_WEB` and `DROPLINE_CACHE`, then calls `server.start_background()`. |
| `app/src/main/java/com/dropline/autodj/` | `MainActivity` (WebView, splash, file chooser), `DropLineService` (foreground service, wake lock, notification) and `AudioWebView`. |
| `app/build/generated/dropline/python/` | Generated at build time by the `syncDropLineWeb` task from `../server.py` and `../web`. Don't edit it. |

`../server.py` and `../web/` are the only source of truth: edit them, then rebuild. `test.html`, `mixtest.html` and `e2e.html` are left out of the APK.

## Requirements (already set up on this machine)

- **JDK 17:** `C:\Users\FreshUser\android-tools\jdk`
- **Gradle 8.9:** `C:\Users\FreshUser\android-tools\gradle\bin\gradle.bat`
- **Android SDK:** `C:\Users\FreshUser\android-tools\sdk`, with `platforms;android-34`, `build-tools;34.0.0` and `platform-tools`. No NDK is needed.
- **Python 3.12:** `C:\Users\FreshUser\AppData\Local\Programs\Python\Python312\python.exe`. This is Chaquopy's `buildPython`.
- **Internet access for the first build:** the build downloads AGP, Chaquopy and the Python runtime from Maven, and yt-dlp from PyPI.

## Build

Double-click `build-apk.bat`, or run it from a terminal:

```bat
C:\Users\FreshUser\DropLine\android\build-apk.bat
```

It runs these commands:

```bat
set JAVA_HOME=C:\Users\FreshUser\android-tools\jdk
set ANDROID_HOME=C:\Users\FreshUser\android-tools\sdk
cd /d C:\Users\FreshUser\DropLine\android
C:\Users\FreshUser\android-tools\gradle\bin\gradle.bat --no-daemon --console=plain assembleDebug
copy /y app\build\outputs\apk\debug\app-debug.apk C:\Users\FreshUser\DropLine\DropLine.apk
```

The finished APK is `C:\Users\FreshUser\DropLine\DropLine.apk`. It is a debug-signed APK with ABIs `arm64-v8a` and `x86_64`.

## Install

You can install the APK in either of these ways.

**With adb (USB debugging enabled on the phone):**

```bat
C:\Users\FreshUser\android-tools\sdk\platform-tools\adb.exe install -r C:\Users\FreshUser\DropLine\DropLine.apk
```

**Without adb:**

1. Copy `DropLine.apk` to the phone, for example over USB, through cloud storage, or by emailing it to yourself.
2. Open the APK on the phone.
3. Allow "Install unknown apps" for the app you opened it with.

## On the phone

- **First launch:** Python unpacks itself, which takes a few seconds while a splash screen shows.
- **Notifications:** on Android 13 and later, allow them so the "DropLine is mixing" notification appears. Playback keeps working even if you don't.
- **Back:** sends the app to the background and the music keeps playing. To stop, use **Quit** on the notification, or swipe DropLine away from Recents.
- **Debugging:** with the phone connected, `chrome://inspect` on the PC shows the WebView. `adb logcat -s DropLine DropLineService python.stdout python.stderr` shows logs.

## Changing the Chaquopy version

`build.gradle` (the root file) pins `com.chaquo.python` to `16.1.0`. Chaquopy 17.x (for example `17.2.0`) also supports AGP 8.5 and Python 3.12, with the same DSL. If you upgrade, change only that version string.
