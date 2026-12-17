# Listen Together — native (package `com.dropline.autodj.party`)

Interoperable with the web version (`web/party.js`, `web/listen.html`) in both directions.

| File | What |
|---|---|
| `PartyManager.kt` | `PartyApi` implementation: host + listener sessions, `PartyUi` StateFlow, extra `meta: StateFlow<PartyMeta?>` and `setListenVolume()` |
| `RtcPeer.kt` | PeerJS 1.5.4 `Peer` / `MediaConnection` / `DataConnection` on native libwebrtc |
| `PeerJsSocket.kt`, `PeerJsProtocol.kt` | PeerJS cloud signalling (0.peerjs.com, key `peerjs`) — wire format documented in `PeerJsProtocol` |
| `BinaryPack.kt`, `DataCodec.kt` | PeerJS data serializations (default `binary` = BinaryPack, also `json`/`raw`, chunking, close request) |
| `RelayTree.kt` | port of `PartyHost`'s relay tree (MAX_DIRECT 4 / MAX_RELAY 3) + `canRelay` |
| `HiFi.kt` | port of `hiFi(sdp)` (Opus stereo, 256 kbit/s, FEC, VBR) |
| `PartyAudio.kt`, `PcmRing.kt` | libwebrtc factory/ADM; engine PCM -> ring -> WebRTC capture without the microphone |
| `PartyCodes.kt`, `PartyMessages.kt` | codes (`makeCode`/`normCode`), ids (`dropline-live-CODE`), share URL, message shapes |
| `PartyChat.kt` | chat + song-request rules (`PartyChat`) and the host's chat room (`HostChatRoom`) |

Key decisions
- **libwebrtc**: `io.github.webrtc-sdk:android` (LiveKit's maintained build). Its `JavaAudioDeviceModule`
  can run the capture thread with no `AudioRecord` (`setAudioRecordEnabled(false)`) and hands every
  10 ms capture buffer to an `AudioBufferCallback` before WebRTC encodes it. We fill it from the
  engine's output tap and pace the thread ourselves. So the host needs **no RECORD_AUDIO and never
  opens the mic**. (io.getstream:stream-webrtc-android 1.3.10 was checked: its
  `AudioRecordDataCallback` is not wired up, and every capture path there needs a real AudioRecord.)
- **Serialization**: BinaryPack in Kotlin (byte-identical to peerjs-js-binarypack; golden vectors in
  `src/test/resources/party/golden.json` were produced by the real library in Chrome). The web stays on
  the default `binary`, so already-deployed listen.html pages and web hosts work with native peers.
- **Native listeners don't relay** (forwarding a remote track through native libwebrtc's capture path is
  unproven): they send `hello {canRelay:false}`, never send `playing` (so even old web hosts, which
  only choose `ok` nodes, never pick them), and answer any `feed` with `feedfail`. The web host
  (`party.js`) and the native host both skip `canRelay:false` nodes.

## Manual test plan (needs a real device; there is no emulator here)

Prereqs: app installed on a phone with internet; a PC browser; ideally a second phone/browser.
Use `adb logcat -s PartyManager PartyPeer PartyAudio WebRtcAudioRecordExternal` while testing.

1. **Native host -> web listener**
   1. On the phone add 2+ tracks, press Start, then Listen Together -> Start. Expect a 6-char code,
      share link `https://afzalwasfi.github.io/dropline/listen.html#CODE`, status "Live".
   2. Open the link on the PC (or `http://127.0.0.1:8765/listen.html#CODE` from the dev server), tap Join.
      Expect: badge LIVE in a few seconds, the music, title/channel/BPM/key chips, listener count 1 on both sides.
   3. Check it is **stereo** and clean (a hard-panned track, or the `audio` analysers in partytest).
      In chrome://webrtc-internals the inbound audio codec is `opus ... stereo=1` with ~128-256 kbit/s.
   4. Android status bar: **no microphone privacy indicator** while hosting.
   5. Skip / let a transition happen: the listener's title updates (meta is pushed on setMeta and every 10 s).
   6. Lock the phone / background the app for 2 min: listeners keep hearing the mix (needs the platform's
      foreground media service running).
   7. Open 6 browser listeners: the first 4 are fed directly, #5 and #6 via relays
      (logcat / the web listener status says "Joining via another listener…"). Close a relay tab:
      its children reconnect within ~15 s.
   8. Stop the party on the phone: all web listeners show ENDED ("The host ended the session.").
2. **Web host -> native listener**
   1. On the PC open the web app, add tracks, Listen Together -> Start, note the code.
   2. On the phone: Join with the code (also try pasting the full link). Expect status "Joining…" then
      "Live · <title> — <channel> · <bpm> BPM · <key>", music from the **media** stream (volume keys
      control media volume; plays on the loudspeaker/BT, not the earpiece), stereo.
   3. Join with 4 browser listeners first, then the phone: the phone is fed by a relay (works), and when
      more listeners join, the phone is **never** chosen as a relay (`children` stays 0; logcat shows no
      outgoing calls from the phone). With an OLD deployed web host the phone also never becomes a relay
      (it never sends `playing`); if it ever receives `feed` it replies `feedfail` (logcat).
   4. Stop on the web host: the phone shows "The host ended the session." and stops playing.
   5. Wrong code -> "No session with that code (or it has ended)."
3. **Native host -> native listener** (two phones): same as 1, both directions of status.
4. **Robustness**: toggle Wi-Fi <-> mobile data on the host while live (signalling reconnects; status
   "Reconnecting to the session server…" then "Live"); start hosting before pressing Start (status
   "Live — press Start to play music", listeners hear silence, then music once the engine runs);
   leave/join repeatedly (no crash, no leaked audio).

Things only a device can confirm: the no-mic capture path (`AudioBufferCallback` pacing, no RECORD_AUDIO
prompt), stereo Opus at high bitrate in both directions, media-stream playout routing, NAT traversal on
mobile networks (STUN only, same as the web version), background behaviour.

## Chat and song requests

Follows `docs/listen-together-chat.md` (shared with the web version). The pure rules (name / text sanitising, unique names,
rate limits, request validation and the host's chat room) live in `PartyChat.kt` and are covered by `PartyChatTest`.

* **Host** (`PartyManager.HostSession`): `HostChatRoom` handles `hello`/`rename`/`chat`/`request` next to the relay tree, replays the
  last 50 lines (`chathist`), and advertises `chat`, `requests` and `hostName` in every `meta`. A validated request goes to the
  `RequestHandler` that `DropLineControllerImpl` installs: it searches YouTube by name (plain text only), queues the song as the
  next one (`Item.requested`, ahead of the other songs, arrival order) and re-plans the mix once it is analysed.
  Differences from the web host: no listener cap and no `hello` throttle, no limit of 2 searches at once (the 15 limit also counts
  searches in flight, and the controller re-checks it against the requests waiting in the queue), names are compared ignoring case only
  (no look-alike check), any query containing `youtu` is refused, one `reqack` per request (the result), and 100 chat lines are kept in memory.
* **Listener** (`PartyManager.ListenerSession`): says its name in `hello`, shows the chat / request box only when the host's `meta`
  has `chat:true` / `requests:true`, and treats everything it receives as untrusted (re-sanitised, de-duplicated by id).
* UI state is in `PartyUi` (`chat`, `chatAvailable`, `requestsAvailable`, `userName`, `hostName`, `requestStatus`); the screens are
  `ui/listen/ListenTogether.kt` and `ui/listen/ChatUi.kt`.
