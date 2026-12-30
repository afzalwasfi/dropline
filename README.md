<div align="center">

# 🎧 DropLine: Auto DJ

**Drop in MP3s, YouTube links or whole playlists. DropLine mixes them like a club DJ, nonstop, in real time.**

It beatmatches, swaps basslines on the downbeat, mixes harmonically, and drops each song straight into its hook.

[![License: MIT](https://img.shields.io/badge/License-MIT-ff2d95.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Android%20%7C%20any%20browser-19e3ff.svg)](#-download)
[![Latest release](https://img.shields.io/github/v/release/afzalwasfi/dropline?color=b26bff)](https://github.com/afzalwasfi/dropline/releases/latest)
![Engine](https://img.shields.io/badge/engine-Web%20Audio%20%2B%20native%20Kotlin-3dffa8.svg)

<img src="docs/screenshot-mixing.png" alt="DropLine on desktop, mid-blend: two decks with beat-locked waveforms, EQ, the transition steps and the set queue" width="900">

<img src="docs/screenshot-android.png" alt="The native Android app: Now Playing, the set, Listen Together and the set styles" width="900">

</div>

---

## ✨ Features

| | |
|---|---|
| 🎚️ **Real DJ transitions** | Beatmatched blends with bass and vocal swaps on the downbeat (two singers are never on top of each other), high-pass filter sweeps, echo outs, reverb washes and filter drops |
| 🥁 **Beat-locked sync** | Each beat of the incoming track is phase-locked to the outgoing one, with kick alignment measured at 0–9 ms. Works on tempo-drifting live recordings too |
| 🎼 **Harmonic mixing** | Key detection in Camelot notation. Clashing keys get a drum-only blend so there are no sour chords |
| 🔥 **Drops into the hook** | Finds every song's chorus or drop and mixes into it. Hook Party plays 40–50 s of each song, Full Energy plays 30–40 s of only the hottest parts |
| ⏭️ **Skip, smoothly** | Skip moves on within a few seconds, with a quick echo or filter exit or a sped-up blend instead of a hard cut. Not keen on the planned next song? Pick another |
| 🧠 **Smart set order** | Chooses the next song by tempo, key and energy flow, and re-plans when a better match finishes loading |
| 🔀 **Shuffle** | On by default: a different order every set, but only songs that mix well with the one playing. Turn it off to play in the order you added |
| 📺 **YouTube built in** | Paste a video link, a playlist link, or just type a song name |
| 📁 **Local files** | Drag and drop MP3, M4A, WAV, FLAC or OGG files, or whole folders |
| 🔊 **Even loudness** | Per-track LUFS normalisation plus a master limiter |
| 🎲 **Auto vibe** | Let the DJ decide. Every transition is a random surprise: a blend, a drop with an echo, reverb or filter, or a **mashup** with one song's vocal band over another song's bass and drums |
| 🎛️ **Custom vibe** | Set it all yourself: song length, blend length, how often each kind of transition comes up, effects, tempo limits, energy and surprises. Start from any built-in vibe and tweak. [Run from source](#%EF%B8%8F-run-from-source) to use it now; it comes to the Windows app with the next release. Not on Android yet |
| 👥 **Listen Together** | Start a session and share a 6-character code. Up to 60 friends at once hear your live mix in sync from any phone or browser, with nothing to install |
| 💬 **Party chat and song requests** | Everyone in a session picks a username and chats. Listeners type a song name, the host's PC downloads it, and it becomes the next song, mixed in with the host's current vibe |
| 📱 **Native Android app** | Kotlin + Jetpack Compose with its own audio engine: lock-screen and headset controls, keeps playing with the screen off. No WebView |
| 🌙 **Runs unattended** | Every transition is scheduled on the audio clock, so it stays tight in a background tab or with the phone screen off |

## 📥 Download

Get the latest builds from the [**Releases page**](https://github.com/afzalwasfi/dropline/releases/latest).

| Platform | File | Notes |
|---|---|---|
| 🪟 **Windows** | `DropLine-Setup.exe` | Per-user install with Start Menu and Desktop shortcuts. No Python needed |
| 🪟 Windows (portable) | `DropLine.exe` | Run it from anywhere |
| 🤖 **Android** | `DropLine.apk` | Native app for 64-bit phones (Android 8+, arm64). Keeps mixing with the screen off, with media controls on the lock screen |

> **Windows SmartScreen:** the builds aren't code-signed, so click **More info → Run anyway**.
>
> **Android:** allow "Install unknown apps" for your browser or file manager, then open the APK.

## 🚀 Quick start

1. Open DropLine. The Windows app opens in your browser at `http://127.0.0.1:8765`.
2. Add music:
   - **Files:** drop MP3s or folders onto the page.
   - **YouTube:** paste a link or playlist, or type song names (one per line).
3. Press **▶ Start** and walk away. 🎉

| Key | Action |
|---|---|
| `Space` | Pause / resume |
| `N` | **Mix now**: transition at the next phrase |
| `S` | **Skip**: move on to the next song within a few seconds |
| `⤒` on a song | Play this song next |

### Set styles

| Style | Plays | Mixing |
|---|---|---|
| **Hook Party** *(default)* | 40–50 s per song, starting at the hook | Smooth 8-bar blends into every chorus or drop |
| **Full Energy** | 30–40 s per song, only the hottest parts | Fast 4-bar blends, high-energy songs first, peak-time pace |
| **Club Mix** | ~2.5 min per song | Long beatmatched blends |
| **Full Songs** | Whole songs | Each outro blended into the next intro |
| **Auto** | Random, 24–79 s per song | The DJ rolls every transition: normal and long blends, drums-only blends, echo / reverb / filter drops, and vocal-over-music mashups. Any song can come next |
| **Custom** *(not on Android yet)* | You decide, 20 s to 5 min per song or whole songs | You decide, see below |

**How Auto mashups work.** DropLine has no stem separation, so a mashup uses the same three-band DJ isolator as the normal blends: the "vocal" is the middle band (220 Hz to 4 kHz, where the singer sits, along with guitars and synths), and the "music" is the bass and drums plus the highs. *New vocal over the current music* brings in the next song's middle band while the current song's middle band is cut; the bass swaps a few bars later. *Current vocal over the new music* does it the other way round. Mashups only happen when the two songs are in tempo range and in compatible keys, so they never put a vocal over a clashing bed; otherwise Auto picks another kind of transition. It's an EQ trick, not true vocal isolation, so it sounds best on songs with a clear vocal.

### Custom vibe

Click **Custom** and a panel opens under the vibes. The first time, it starts from the vibe you had on. **Start from** loads any built-in vibe's settings, and **Undo** brings yours back. Changes are saved as you make them and apply from the next mix.

| Group | What you can set |
|---|---|
| **Song length** | Shortest and longest time per song, a random length for every song, or whole songs. Where songs come in (the hook, the main beat, or either) and where the set opens |
| **Transitions** | How often each kind comes up: beatmatched blends, drums-only blends, both mashups, and echo, reverb and filter drops |
| **Blending** | Blend length (4 to 32 bars, fixed or varied), fade-out length, how much of the new vocal is heard before the swap, the biggest tempo change allowed, filter sweeps and level matching |
| **Drops & effects** | Build-up length, echo and reverb amount, echo tail after blends |
| **Next song** | Energy (wind down, natural or peak), and how often a surprise song comes next instead of a good match |

Smart order, Shuffle, Harmonic mixing, FX transitions and Never stop work with Custom as they do with every vibe. The basslines never overlap, whatever you set. If two songs can't be mixed the way you asked (their tempos are too far apart, or their keys clash), DropLine picks a transition that works.

## 👥 Listen Together

1. While the mix plays, click **👥 Listen Together**, then **Start a session**.
2. Share the 6-character code, or the link (`https://afzalwasfi.github.io/dropline/listen.html#CODE`).
3. Friends open the link, or type the code in DropLine's **Join a party** tab, and press **Join**.

The host streams the finished mix itself (stereo Opus at 256 kbps) over WebRTC, so everyone hears exactly the same transitions. The host sends straight to the first few listeners. Later listeners are relayed through other listeners, so a big party doesn't overload the host's upload. If a relay leaves, the people behind it reconnect on their own. Now-playing info (title, BPM, key, next track) updates live on every listener's screen.

### Chat and song requests

- **Chat:** once a session is live, the host sees a **Party chat** panel and every listener sees a chat box under the player. Everyone chooses a username (listeners on the join screen, the host in the panel). Names (up to 20 characters) are cleaned and made unique by the host. Messages (up to 300 characters) are rate-limited to 3 at once, then one every 0.7 seconds, and the last 50 are shown to people who join late.
- **Song requests:** listeners type a **song name** (not a link) into *Request a song*. The host's PC searches YouTube, downloads it with the normal pipeline and plays it next, in the order requests arrived, using whatever vibe the host has set. The host can switch requests off with the **Song requests** switch. Requests are 2 to 120 characters. Links and playlists are refused, each listener gets one request every 8 seconds, at most 15 requests can be waiting, and the PC host looks up at most 2 songs at the same time.
- The message format is in [`docs/listen-together-chat.md`](docs/listen-together-chat.md). A new listener page also works against an older host: the chat and request boxes only appear when the host says it supports them.

> Connections are set up through the free public [PeerJS](https://peerjs.com/) server. Audio goes peer-to-peer. Very strict networks (some corporate or school Wi-Fi) can block peer-to-peer connections.

## 🧠 How it works

```
 audio ─▶ analysis worker ─▶ planner ─▶ Web Audio engine (2 decks)
          BPM · beat grid     next song      isolator EQ · filters
          downbeats · bars    exit/entry     echo · reverb · limiter
          sections · hook     transition     per-beat tempo lock
          key · LUFS          type           sample-accurate scheduling
```

<details>
<summary><b>Analysis</b> (runs in a Web Worker, ~3 s per song)</summary>

- **Tempo:** onset autocorrelation with a tempo prior, then a precise DFT tempo estimate (0.01 BPM).
- **Beat grid:**
  - grid matching that is weighted toward the kick drum, so the grid locks to beats and not off-beat hi-hats;
  - sequential drift tracking with a regression re-fit;
  - refinement onto the kick transient (~3 ms).
- **Downbeats:** from harmonic change, energy rises and section-change votes.
- **Structure:** 8-bar phrases, section boundaries from novelty, and the hook found through chroma self-similarity (repetition) combined with energy.
- **Key:** Krumhansl/Temperley profiles in Camelot notation.
- **Loudness:** BS.1770-style gated LUFS, measured on the main sections and per bar, so a quiet intro doesn't make a song too loud.
</details>

<details>
<summary><b>Transitions</b></summary>

- **Beatmatched three-phase EQ blend** (how club DJs mix):
  1. Both decks meet at a halfway tempo (up to 10% apart); the outgoing deck glides there over 8–16 bars.
  2. *Hats in:* the incoming track enters with its bass killed and its mids (where the vocal sits, up to 4 kHz) held right down, under a sweeping high-pass filter.
  3. *Make room:* the outgoing mids and highs ease back a little.
  4. *Bass and vocal swap:* exactly on the downbeat of a phrase the basslines and the mids swap together, so the outgoing vocal is out within half a beat as the new one comes in. Then the outgoing track leaves with an equal-power fade and an echo tail.
  5. Afterwards the new song glides back to its original tempo. Gain riding keeps the loudness level through the whole blend.
- **Drum-only blend:** used when keys clash. Only drums and hats overlap.
- **Echo out, reverb wash or filter fade, then a drop:** used when tempos are more than 8% apart. The next song slams in on the phrase.
- **Half and double time:** tempo matching treats 87 BPM and 174 BPM as compatible.
</details>

## 🛠️ Run from source

**Desktop (any OS with Python 3.9+ and Chrome, Edge or Firefox):**

```bash
pip install yt-dlp
python server.py          # opens http://127.0.0.1:8765
```

On Windows you can also double-click `Start DropLine.bat` (it updates yt-dlp first).

- **Windows installer:** see [`desktop/build-windows.bat`](desktop/) (PyInstaller + IExpress).
- **Android APK:** see [`android/README-android.md`](android/README-android.md) (Kotlin, Jetpack Compose, Media3; Chaquopy embeds yt-dlp for YouTube).

## 📂 Project structure

```
server.py               local server: static app + YouTube resolve/download (yt-dlp)
web/
  analyzer-worker.js    beat / key / structure / loudness analysis
  planner.js            next-song choice, exit & entry points, compatibility
  engine.js             two-deck Web Audio mixer and transition scheduler
  custom.js             Custom vibe panel (its limits and presets are in planner.js)
  app.js                UI, queue, waveforms, visualiser
  party.js              Listen Together: WebRTC host/relay tree (PeerJS), chat and song requests
  chat.js               chat / request rules: names, text limits, rate limits, request checks
  listen.html           listener page (also hosted on GitHub Pages)
desktop/                Windows launcher + installer build
android/
  core/                 pure-Kotlin analyser + mix engine (a port of the web engine, tested against it)
  app/                  native Android app: Compose UI, Media3 playback, MediaCodec decoding,
                        yt-dlp bridge, native Listen Together (WebRTC)
```

## ❓ Troubleshooting

- **YouTube stopped working:** YouTube changes often.
  - Source installs: update yt-dlp with `pip install -U yt-dlp`.
  - Windows app: it fetches the newest yt-dlp automatically.
- **"Sign in to confirm you're not a bot":** YouTube sometimes blocks automated downloads, mostly after many requests in a row. DropLine retries with other clients and skips the song for a while; wait a few minutes, or use local files.
- **No sound:** browsers need one click (Start) before they play audio. Check the volume slider.
- **Friends can't join:** the host must stay online with DropLine open, and both sides need internet access. Codes stop working when the host ends the session.
- **Port already in use:** DropLine picks the next free port and prints it in the console.

## ⚖️ Disclaimer

DropLine is for personal use with music you have the right to play. Downloading content from YouTube may be subject to YouTube's Terms of Service and to copyright law where you live. You are responsible for how you use it.

## 📜 License

[MIT](LICENSE) © 2026 afzalwasfi

Third-party: [PeerJS](https://github.com/peers/peerjs) (MIT, bundled in `web/vendor/`) and [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense).

The Android app also bundles [Chaquopy](https://chaquo.com/chaquopy/) (MIT), [WebRTC](https://webrtc.org/) via [webrtc-sdk/android](https://github.com/webrtc-sdk/android) (BSD), [OkHttp](https://square.github.io/okhttp/) (Apache 2.0), [AndroidX Media3, Compose and Jetpack libraries](https://developer.android.com/jetpack) (Apache 2.0), [Coil](https://coil-kt.github.io/coil/) (Apache 2.0) and the [Plus Jakarta Sans](https://github.com/tokotype/PlusJakartaSans) font (SIL OFL 1.1).
