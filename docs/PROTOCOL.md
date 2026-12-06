# World Autofish Cloud: the mod ↔ backend protocol (version 1)

This is the contract between the Minecraft mod ("device") and the backend. Both sides are built
against this file. The dashboard ↔ backend API is described in `docs/API.md`.

Conventions

- Every time is UTC, milliseconds since the Unix epoch (a JSON number).
- Money and token amounts are **decimal strings** (`"1505246845"`, `"489550000000.5"`), never JSON
  numbers: values reach the trillions and beyond.
- JSON text frames only. Unknown fields are ignored by both sides; unknown message or event types
  are ignored (and logged), never fatal.
- The mod always dials out (HTTPS and WSS). The backend never connects to the mod.

## 1. Pairing (HTTPS)

`POST /api/device/pair` — no authentication, rate limited by IP.

    request   {"code": "K7QM-2XPD", "name": "Gaming PC", "modVersion": "1.15.0"}
    200       {"deviceId": "<uuid>", "token": "<43+ url-safe chars>", "name": "Gaming PC"}
    400/404   {"error": "That pairing code is not valid or has expired."}
    429       {"error": "Too many attempts. Try again later."}

- A pairing code is created in the dashboard, is valid for 10 minutes and works once. Codes are
  8 characters from `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`, shown as `XXXX-XXXX`; the mod may send it
  with or without the dash, in any letter case.
- The token is shown to nobody and returned exactly once. The backend stores only its SHA-256.
  The mod stores it in `config/world_autofish/cloud/world-autofish-cloud.json` and never logs, renders or uploads it.
- Every later request from the mod carries `Authorization: Bearer <token>`.

`POST /api/device/unpair` (Bearer) → `200 {"ok": true}`. Revokes the calling device's token.

`GET /api/health` → `200 {"ok": true, "time": <ms>}` (no authentication).

## 2. The device WebSocket

`GET /ws/device` upgraded to WebSocket, with `Authorization: Bearer <token>`.

Close codes used by the backend:

| code | meaning | what the mod does |
|---|---|---|
| 4401 | token unknown or revoked | stop reconnecting, show "Access revoked", forget the token |
| 4409 | the same device connected again elsewhere | reconnect with normal backoff |
| 1000/1001/1006/other | restart, network trouble | reconnect with backoff |

An HTTP 401 on the upgrade request means the same as 4401.

Reconnect backoff: 1 s, 2 s, 4 s … capped at 60 s, each with ±25 % jitter; reset after a
connection has stayed up for 30 s.

Heartbeat: each side sends `{"t":"ping","ts":<ms>}` when it has sent nothing for 10 s; the other
answers `{"t":"pong","ts":<same ts>,"now":<its own time>}`. A side that has received nothing for
30 s closes the socket and (the mod) reconnects. The backend shows the device as offline as soon
as its socket is gone.

### 2.1 Mod → backend

**hello** — first frame after the socket opens.

    {"t":"hello","protocol":1,"modVersion":"1.15.0","installId":"<uuid>","trackerId":"<uuid>",
     "lastCommandSeq":41,"buffered":12}

`installId` identifies this mod installation's event stream; `trackerId` identifies the profit
tracker's data file (a new one means the lifetime counters started again from zero).

**state** — a full snapshot of what the mod is doing. Sent when something changed (at most once a
second) and at least every 5 s.

    {"t":"state","ts":<ms>,"state":{ ...see section 3... }}

**events** — things that happened, each with a unique id. At most 100 per frame.

    {"t":"events","events":[{"id":"<installId>:<seq>","seq":1234,"ts":<ms>,"type":"chat","data":{...}}]}

`seq` increases by one per event for the life of the installation (it survives restarts). The mod
keeps every event in a file-backed buffer until the backend acknowledges it, and sends unacknowledged
events again after a reconnect, oldest first. The backend stores an event at most once
(unique on device + id) and answers every `events` frame with

    {"t":"ack","seq":<the highest seq of that frame>}

after the whole frame is safely stored. The buffer is bounded (5,000 events / 4 MB): when full,
the oldest `chat` events are dropped first, then the oldest `activity` events; `sample` and
`session` events are dropped last.

Sizes: one event is at most 16 KB of JSON (the mod refuses to buffer a larger one) and the mod
keeps one `events` frame under 256 KB, so the backend must accept text frames of at least 512 KB.
The mod sends one `events` frame at a time and the next one after the `ack`. If a connection ends
while a frame waits for its `ack`, the next frames are smaller (half the events, down to one), and
an event that fails three times on its own is dropped, so one bad event cannot block the stream.

**cmd** — the progress of a command the backend sent.

    {"t":"cmd","id":"<command uuid>","status":"received|executing|completed|failed","message":"Sold 21 fish.","ts":<ms>}

**ping / pong** — see above.

### 2.2 Backend → mod

**welcome** — the answer to `hello`.

    {"t":"welcome","serverTime":<ms>,"deviceId":"<uuid>","deviceName":"Gaming PC","settings":{...section 5...}}

**settings** — sent again whenever a setting that concerns the mod changes.

    {"t":"settings","settings":{...}}

**cmd** — a remote command (section 4).

    {"t":"cmd","id":"<uuid>","seq":42,"type":"sell","args":{},"issuedAt":<ms>,"expiresAt":<ms>}

**ack**, **ping**, **pong** — see above.

## 3. The state snapshot

    {
      "inWorld": true,                  // in a world (connected to a Minecraft server)
      "server": "play.example.net",    // or null
      "player": "Steve",               // or null
      "mod": {
        "enabled": true,                // autofishing switched on (also true while paused or waiting to restart)
        "status": "fishing",           // see the list below
        "detail": "Fishing (Feeding Frenzy)",   // short human text
        "message": "Sold 21 fish. Walking back to your fishing spot.",   // the mod's last message
        "messageAt": <ms>,
        "error": null                   // the reason of the last stop that was not asked for, until fishing runs again
      },
      "island": "Sakura Island",       // or null when unknown
      "islandKind": "shore",           // "shore" | "void" | null
      "inventory": {"used": 23, "total": 36, "free": 13, "fish": 14},
      "session": {                      // null when no fishing session is open
        "id": "<uuid>", "startedAt": <ms>, "durationSec": 9258, "activeSec": 9001, "idleSec": 257,
        "money": "15840000", "tokens": "248500", "fish": 1284, "sold": 3842, "islandSwitches": 4
      },
      "totals": {"money": "981234567890", "tokens": "5123456", "fish": 99123, "sold": 20112,
                 "sessions": 37, "fishingSec": 412345},
      "lastCatchAt": <ms or null>,
      "screenshots": {"auto": true, "intervalSec": 1200, "lastAt": <ms or null>},
      "scoreboard": {                   // what the tracker reads, for the settings page
        "title": "PINK PRISON", "lines": ["Money Made: $15.84M", "Tokens: 248.5K"],
        "moneyLine": "Money Made: $15.84M", "tokenLine": "Tokens: 248.5K",
        "money": "15840000", "tokens": "248500", "source": "scoreboard"
      }
    }

`mod.status` is one of:

| status | meaning |
|---|---|
| `off` | autofishing is switched off |
| `fishing` | casting and reeling |
| `selling` | walking to the vendor or in the vendor's menu |
| `walking` | walking to the fishing spot / finding the water |
| `returning` | walking back to the fishing spot after selling |
| `busy` | another automatic step (multipliers, the chained crate, the math game) |
| `paused` | paused from the dashboard or in game; resume continues |
| `retrying` | stopped because of a problem and about to start again by itself |
| `error` | stopped because of a problem and not starting again by itself |
| `mining` | the mod's coal mining mode |

## 4. Commands

The backend sends a command only while the device is connected; it never queues one for later and
never sends one twice. `expiresAt` is `issuedAt` + 30 s.

The mod:

1. Rejects (status `failed`) a command whose `id` it has already seen, whose `seq` is not greater
   than the highest `seq` it has accepted (kept across restarts), or whose `expiresAt` has passed
   by its clock corrected with the backend's time. This is the replay protection.
   The backend therefore numbers a device's commands above the `lastCommandSeq` of its latest
   `hello`. Pairing starts the numbering again: the mod sets its highest accepted `seq` to 0
   whenever it is paired, so a newly paired device says `"lastCommandSeq":0`.
2. Answers `received` at once (from the network thread).
3. Runs it on the game's client thread, answers `executing`, then `completed` or `failed` with a
   message a person can read. A command that takes time (`sell`, `screenshot`, `return_to_spot`)
   stays `executing` until it is really done. The mod runs one command at a time; a second one that
   arrives meanwhile fails with "Still busy with the previous command." except `stop`, which is
   always accepted.

If the backend has no `received` within 10 s it marks the command failed ("The mod did not
answer."); if the device disconnects, every unfinished command fails ("The connection to the mod
was lost."). An `executing` command with no final status after 5 minutes fails ("Timed out.").

| type | args | does | completed when |
|---|---|---|---|
| `start` | – | switches autofishing on (same as the F8 key from off) | it is running ("Already running." if it was) |
| `stop` | – | switches everything off | it is off ("Already off." if it was) |
| `pause` | – | pauses the session without ending it | paused |
| `resume` | – | continues a paused session | running again |
| `restart` | – | stop, then start again from the island's landing | running again |
| `sell` | – | sells the fish now (same as the F9 key) | the sale is over; the message says how many were sold |
| `return_to_spot` | – | cancels what it is doing and walks back to the fishing spot | fishing again |
| `screenshot` | – | takes and uploads a screenshot now | uploaded; message carries the screenshot id |
| `reset_session` | – | resets the session statistics (lifetime totals stay) | done |
| `set_auto_screenshots` | `{"enabled":true,"intervalSec":1200}` | switches automatic screenshots | done |
| `chat` | `{"text":"hello"}` | sends a chat message through the client's chat system | sent |
| `command` | `{"text":"fishing"}` (no leading slash) | sends a server command through the client | sent |

`chat.text` and `command.text`: 1–256 characters, no line breaks or control characters, no
formatting sign `§` (U+00A7: Minecraft servers disconnect a client that sends it; the backend
answers 400 "Formatting codes (§) cannot be sent."), and a `chat` text must not start with `/`. The backend validates first; the mod validates again.
The mod itself allows at most one chat or command per second (burst of 3).

## 5. Settings the backend gives the mod

    {
      "tokenRate": "1000",              // money per token, a decimal string; for the in-game HUD
      "autoScreenshots": true,
      "screenshotIntervalSec": 1200,    // 60 … 86400
      "forwardChat": true,              // send chat lines to the backend
      "earningsSource": "scoreboard",  // "scoreboard" | "chat"
      "moneyLabel": "",                 // text the money line of the scoreboard contains; "" = find it automatically
      "tokenLabel": ""                  // the same for tokens
    }

The mod keeps the last settings it received in its config file and uses them while offline.

## 6. Events

Every event: `{"id","seq","ts","type","data"}`.

**sample** — the lifetime counters at one moment. Sent every 60 s while a session is open or a
counter changed since the last sample, and at once when a session starts or ends, when the island
changes and when a sale finishes.

    {"trackerId":"<uuid>","money":"981234567890","tokens":"5123456","fish":99123,"sold":20112,
     "fishingSec":412345,"sessionId":"<uuid or null>","status":"fishing","island":"Sakura Island",
     "invUsed":23,"invTotal":36}

The counters only ever grow for one `trackerId`. The backend computes what was earned between two
samples as the difference of their counters (never negative), so a sample that arrives twice or
late cannot be counted twice.

**session** — the whole record of one fishing session; sent at its start, every 60 s while it is
open, and at its end. The latest one (highest `seq`) for a session id wins.

    {"sessionId":"<uuid>","startedAt":<ms>,"endedAt":<ms or null>,"durationSec":9258,"activeSec":9001,
     "idleSec":257,"money":"15840000","tokens":"248500","fish":1284,"sold":3842,"islandSwitches":4,
     "endReason":null}

`endReason` examples: `"Stopped from the dashboard"`, `"Stopped in game"`,
`"Minecraft closed or crashed"` (written at the next start for a session that was left open),
`"Disconnected from the server"`, or the mod's stop message.

**activity** — one line of the activity feed.

    {"kind":"sold","level":"info","text":"Sold 21 fish for $276.97B + 11.04K tokens.","extra":{"count":21}}

`level`: `info` | `warn` | `error`. `kind` is one of: `fishing_started`, `fishing_stopped`,
`paused`, `resumed`, `inventory_full`, `sold`, `island_changed`, `scoreboard_reset`,
`ambiguous_reading`, `error`, `retry`, `mc_connected`, `mc_disconnected`, `screenshot`, `command`,
`settings`, `mod_started`. (The backend adds its own: `device_online`, `device_offline`.)

**chat** — one chat line seen in game.

    {"kind":"player|system|mod","sender":"Steve or null","text":"plain text",
     "spans":[{"text":"[VIP] ","color":"#55ffff","bold":true},{"text":"Steve: hi"}]}

`spans` carries the formatting: `color` (`#rrggbb`), `bold`, `italic`, `underlined`,
`strikethrough`, `obfuscated`; absent means default. `kind` is `player` for signed or
player-attributed chat, `system` for server messages, `mod` for the mod's own messages.

## 7. Screenshots (HTTPS)

`POST /api/device/screenshots` (Bearer). Body: the image bytes, `Content-Type: image/jpeg` (or
`image/png`), at most 3 MB. Headers:

- `X-Screenshot-Id`: a UUID made by the mod (makes a repeated upload harmless).
- `X-Screenshot-Meta`: base64url (no padding) of the UTF-8 JSON

      {"takenAt":<ms>,"reason":"auto|manual","commandId":"<uuid or null>","status":"fishing",
       "island":"Sakura Island","sessionSec":9258,"money":"15840000","tokens":"248500",
       "width":1280,"height":720}

  (`money` / `tokens` are the session's earnings.)

Answers: `200 {"id":"<uuid>"}` (also when that id was stored before), `400`, `401`, `413`.

The mod captures the game's own framebuffer (never the desktop), scales it to at most 1280 pixels
wide, encodes JPEG at quality 0.8 off the game thread, and uploads without blocking the game. It
takes no screenshot while its own settings screen is open.
