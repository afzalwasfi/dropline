# Listen Together: chat and song requests (protocol v2)

Everything rides on the PeerJS **data connection** each listener already holds to the host (relayed
listeners also have one; only the audio goes through relays). Messages are plain objects
(PeerJS's default `binary` serialization, BinaryPack, on both the web and Android). Old clients ignore unknown message types and unknown fields,
so a new listener page works against an old host (it just never sees the `chat` / `requests` flags).

## Feature flags (host → listener)

The host adds these fields to every `meta` message (it is re-sent on every change and every 10 s):

| field | meaning |
|---|---|
| `chat: true` | the host understands `chat` |
| `requests: true/false` | the host accepts song requests right now |
| `hostName` | the host's display name |

The listener shows the chat box only when it has seen `chat: true`, and the request box only when `requests` is `true`.

## Listener → host

| message | notes |
|---|---|
| `hello {canRelay, name?}` | `name` is the wished username |
| `rename {name}` | change username |
| `chat {text}` | one line of text |
| `request {q}` | a song **name** (plain text search, never a link) |

## Host → listener

| message | notes |
|---|---|
| `welcome {name}` | the name the host accepted (may differ: trimmed, de-duplicated). Sent after `hello` and after `rename` |
| `chat {id, name, text, ts, host, sys}` | one chat line, broadcast to everyone. `host:true` = sent by the host, `sys:true` = join / leave / request notice |
| `chathist {msgs:[chat…]}` | the last 50 lines, sent to a listener right after its `hello` |
| `reqack {ok, msg}` | answer to a `request`, to the requester only. The web host sends two for an accepted request: first `ok:true` ("Looking for…"), then the result; Android sends only the result |

The relay-tree messages (`assign`, `feed`, `count`, `end`, `playing`, `feedfail`, `children`) are not part of the chat protocol; see `web/party.js` and `PartyMessages.kt`.

## Rules the host enforces (never trust a listener)

* Names: control characters and `<>` removed, whitespace collapsed, 1–20 characters, `Guest-NNNN` if empty.
  A name equal to the host's name or another listener's name gets ` 2`, ` 3`… appended (the web host also treats look-alikes as equal:
  case, spaces, `_ . -`, invisible characters and look-alike Cyrillic / Greek letters are ignored; Android compares ignoring case only).
* Chat text: control characters removed, trimmed, 1–300 characters. At most 1 line per 700 ms per listener (short burst of 3). A `rename` uses the same allowance.
* Requests: 1 per 8 s per listener, query 2–120 characters, at most 15 requests waiting in total. The web host also runs at most 2 searches
  at the same time (`The host is busy…`).
  The query is sent to the host's **search** only: `http(s)://…`, `www.`, `youtu…` links and playlists are refused
  (`reqack ok:false`; Android refuses any text containing `youtu`). On the PC host the search is `/api/resolve?mode=search`
  (`server.py` `resolve(search_only=True)`), which never follows a link even if one slips through. The host downloads the song on its own PC with the same pipeline as any other song.
* A requested song is moved to the front of the "play next" line, in arrival order, and is mixed in using
  whatever vibe the host has set (so in **Auto** it can become a vocal-over-music mashup).
* Web host only: at most 60 listeners at once (more connections are closed), and a repeated `hello` from the same listener within 3 s is ignored.
* Everything shown in a UI is escaped / set as text. Names and chat text are never put into HTML unescaped.
