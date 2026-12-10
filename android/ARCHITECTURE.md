# DropLine for Android — native architecture

The Android app is a **native** app: Kotlin + Jetpack Compose UI, a Kotlin real-time mix engine
rendering straight to `AudioTrack`, a Media3 `MediaSessionService` for background playback /
notification / lock-screen / headset controls. There is **no WebView and no local web server**.
Python (Chaquopy) is used for one thing only: yt-dlp to resolve and download YouTube audio.

The web app (`../web`) is the **reference implementation**. The native engine, planner and
analyser are line-by-line ports of `web/engine.js`, `web/planner.js`, `web/analyzer-worker.js`
(+ preprocessing in `web/analysis.js`). When in doubt, do what the JS does.

## Modules

| Module | What | Tested how |
|---|---|---|
| `:core` (Kotlin/JVM, no Android deps) | models, analyser, planner, mix engine, DSP | JUnit on the PC: `gradle :core:test` |
| `:app` (Android) | UI, playback service, decoding, YouTube, library/queue, Listen Together | `gradle :app:assembleDebug` (+ emulator if available) |

## Packages and owners (one owner per package — don't edit other packages, coordinate instead)

| Package / path | Owner | Contents |
|---|---|---|
| `core/.../model` | **lead** (contract) | `Analysis`, `Track`, `Pcm`, `MixTrack` |
| `core/.../engine/EngineApi.kt` | **lead** (contract) | `MixEngine`, `EngineHooks`, events, snapshots, `Style`, `Settings`, `TrackAnalyzer` |
| `core/.../analysis` | analyser agent | `DropLineAnalyzer : TrackAnalyzer`, `Preprocess` (downmix + resample to 22050 + K-weighting), `Resampler` (shared, high quality), FFT utils |
| `core/.../engine` (rest) | engine agent | `DropLineEngine : MixEngine`, `Planner` (port of planner.js), `Automation` (Web-Audio AudioParam semantics), `Biquad`, `Deck`, echo, reverb, limiter |
| `app/.../state/AppContract.kt` | **lead** (contract) | `AppState`, `QueueItem`, `DropLineController` |
| `app/.../data`, `playback`, `decode`, `youtube`, `audio`, `DropLineApp.kt`, `AndroidManifest.xml`, `app/build.gradle`, `app/src/main/python` | platform agent | queue/library pipeline, `DropLineController` impl, Media3 service, MediaCodec decoding, yt-dlp bridge, AudioTrack output |
| `app/.../ui`, `MainActivity.kt`, `res/` (except launcher icons) | UI agent | Compose screens, theme, visualiser, waveforms |
| `app/.../party`, `web/party.js`, `web/listen.html` | party agent | Listen Together (native host + join, interoperable with the web version) |

## Key decisions

- **Engine clock** = frames rendered / sampleRate. All transitions are scheduled ahead on this
  clock with sample-accurate parameter automation (`Automation` reproduces Web Audio's
  `setValueAtTime / linearRampToValueAtTime / exponentialRampToValueAtTime /
  cancelScheduledValues / cancelAndHoldAtTime`), exactly like the JS engine does on the
  AudioContext clock. The control logic (`tick()`, every ~50 ms) runs on a control thread and
  takes a lock shared with `render()`; `render()` must never block on I/O or allocate per call.
- **Sample rate**: the app opens `AudioTrack` at the device's native output rate
  (`AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE`, usually 48000) and decodes every track to that rate
  (`Pcm`). The analyser always works on 22050 Hz mono (+ K-weighted copy) like the JS one.
- **Tempo** is vinyl-style (playback rate changes pitch), exactly like the web version —
  resampling with cubic (Hermite) interpolation from the piecewise-linear rate timeline.
- **Analysis cache**: `Analysis` JSON (kotlinx.serialization) in `filesDir/analysis/<key>.json`,
  keyed by YouTube id or file uri+size, invalidated by `ANALYSIS_VERSION`.
- **Audio cache**: downloaded YouTube audio in `cacheDir/audio`, pruned to ~1.5 GB.

## Reference fixtures (for the JVM tests)

`core/fixtures/` (git-ignored, exported from the JS implementation with `web/fixturetest.html`,
server started with `DROPLINE_DEV=1`). For each of `levels`, `summer`, `animals`, `genda`, `lover`:

- `<name>.mono22k.f32`, `<name>.kw22k.f32` — little-endian float32, the exact analyser input the JS used
- `<name>.analysis.json` — the JS analyser's output for that input (`wave` is a plain array)
- `<name>.src` — the original downloaded file (webm/opus or m4a)
- `<name>.stereo44k.f32` — (levels, summer, animals) decoded audio, interleaved L/R, 44.1 kHz

Tests find the folder via the system property `dropline.fixtures`.

## Build

```
set JAVA_HOME=C:\Users\FreshUser\android-tools\jdk
set ANDROID_HOME=C:\Users\FreshUser\android-tools\sdk
C:\Users\FreshUser\android-tools\gradle\bin\gradle.bat :core:test        (JVM tests)
C:\Users\FreshUser\android-tools\gradle\bin\gradle.bat :app:assembleDebug
android\build-apk.bat                                                       (builds + copies ..\DropLine.apk)
```

Several agents share this project: Gradle may wait on locks held by another build — that is
normal; don't delete `.gradle/` or `build/` folders other agents may be using.
