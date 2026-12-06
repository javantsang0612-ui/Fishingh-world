# World Autofish Cloud: the dashboard API

The website talks to the backend through this API. Request and response bodies are typed in
`shared/api-types.ts`; that file is the reference for every field. The mod's side is in
`PROTOCOL.md`.

Conventions

- JSON in and out. Times are UTC milliseconds since the Unix epoch. Money and token amounts are
  decimal strings.
- Authentication is the `autofish_session` cookie (HttpOnly, SameSite=Strict) set at sign-in.
- Every request that changes something (POST, PUT, PATCH, DELETE) needs the header
  `X-Requested-With: autofish` and a same-origin `Origin`. Otherwise it gets 403.
- Errors: `{"error": "<message for people>"}` with 400, 401, 403, 404, 409, 413, 429 or 503.
  A 429 also carries `Retry-After`.
- `deviceId` is optional wherever it appears; without it, the most recently seen paired game is used.
- `tz` (an IANA zone such as `Europe/Berlin`) sets day, week and month boundaries. Without it, the
  zone from the settings is used, or UTC.

## Accounts

| Method and path | Does |
| --- | --- |
| `GET /api/health` | `{"ok": true}`, no authentication. For uptime checks. |
| `GET /api/auth/me` | The signed-in user, or 401. Also says whether the site still needs setting up. |
| `POST /api/auth/setup` | `{setupToken, username, password}`: create the owner account. Only once. |
| `POST /api/auth/login` | `{username, password}`: sign in, sets the cookie. |
| `POST /api/auth/logout` | End this sign-in. |
| `POST /api/auth/logout-all` | End every sign-in of this user. |
| `POST /api/auth/password` | `{currentPassword, newPassword}`. Ends other sign-ins. |

Wrong passwords and setup codes: from the 5th failure of an address on, it waits 1 s, 2 s, 4 s …
up to 15 minutes; from the 10th failure for a username (from any address) on, the same doubling
but at most 60 s, so nobody can keep the owner out for long.
Each attempt counts the moment it arrives, and at most two checks run at once per address and per
username; anything beyond that is answered 429 without being checked. Paths are matched after
percent-decoding, so `/%61pi/...` counts against the same limits and origin rule as `/api/...`.

## Paired games

| Method and path | Does |
| --- | --- |
| `GET /api/devices` | The paired games, online or not, with their last state time. |
| `PATCH /api/devices/:id` | `{name}`: rename. |
| `POST /api/devices/:id/revoke` | Revoke the game's key and close its connection. |
| `POST /api/devices/pairing-codes` | A new pairing code (`XXXX-XXXX`, 10 minutes, one use). |

## Overview, commands, settings

| Method and path | Does |
| --- | --- |
| `GET /api/overview` | Everything the Overview page shows in one response: the game's latest state, totals, today, the last hour, the latest screenshot and recent activity. |
| `GET /api/commands` | Command history. Query: `limit`, `offset`, `deviceId`, `status`, `type`. |
| `POST /api/commands` | `{type, args?, deviceId?, confirmed?}`. The types are in `COMMAND_TYPES`. 503 if the game is offline, 409 if a control command is still unfinished, 429 if too many chat lines. A server command on the confirmation list returns `{needsConfirmation: true}` until sent again with `confirmed: true`. |
| `GET /api/settings` | The user's settings. The Discord webhook is never returned, only a masked hint. |
| `PUT /api/settings` | Change any part of the settings. Settings the mod uses are pushed to it. |
| `POST /api/settings/discord-test` | Post a test message to the stored webhook. |

## History

| Method and path | Query |
| --- | --- |
| `GET /api/activity` | `kinds` (comma separated), `level`, `q` (text search), `from`, `to`, `before` (cursor), `limit` |
| `GET /api/chat` | `kind`, `q`, `before` or `after` (cursor `ts_id`), `limit` (up to 500) |
| `GET /api/sessions` | `sort` (`startedAt`, `endedAt`, `durationSec`, `activeSec`, `idleSec`, `money`, `tokens`, `fish`, `sold`, `islandSwitches`, `moneyPerHour`, `tokensPerHour`, `fishPerHour`, `combined`, `combinedPerHour`), `order` (`asc`/`desc`), `from`, `to`, `limit`, `offset` |
| `GET /api/sessions/:id` | One session with its own time series |
| `GET /api/screenshots` | `before` (cursor), `from`, `to`, `limit` |
| `GET /api/screenshots/latest` | The newest screenshot's details |
| `GET /api/screenshots/:id/image` | The JPEG. `?download=1` makes it a download. |
| `DELETE /api/screenshots/:id` | Delete one screenshot |

## Analytics and export

| Method and path | Query |
| --- | --- |
| `GET /api/analytics/series` | `from` (time, or `first` for the first stored data), `to`, `bucket` (`auto`, `minute`, `5min`, `15min`, `hour`, `day`, `week`, `month`), `tz` |
| `GET /api/analytics/summary` | `from`, `to`: totals, rates per hour and per fishing minute, active and idle time, best hour, sessions |
| `GET /api/analytics/periods` | Today, yesterday, this and last week, this and last month, lifetime |
| `GET /api/export/series.csv` | Same query as `series` |
| `GET /api/export/sessions.csv` | Same query as `sessions` |
| `GET /api/export/daily.csv` | `from`, `to`, `tz`: one row per day |
| `GET /api/export/activity.csv` | Same filters as `activity` |

CSV files are UTF-8 with a byte order mark and CRLF line ends, timestamps in ISO 8601 UTC. Text
cells that a spreadsheet would treat as a formula get a leading apostrophe.

## Live updates: `GET /ws/dashboard`

A WebSocket authenticated by the same cookie and checked against the site's origin. `?tz=` as
above. The server sends `init` (the same data as `/api/overview`), then one message per change:
`state`, `device`, `activity`, `chat`, `command`, `screenshot`, `totals`, `settings`. The types
are in `DashboardServerMessage`. `totals` also come once a minute, on the minute, while the
dashboard is open, so "last 60 minutes" moves on and "today" starts over at local midnight when no
new samples arrive. The client sends `{"type":"ping"}` after 10 seconds of quiet and
treats the link as dead after 30. Close code 4401 means the sign-in has ended: a handshake without
a valid sign-in is accepted and then closed with 4401 at once (a browser cannot read the status of
a refused handshake), while a foreign Origin is still refused with HTTP 403. An unknown `?tz=` falls
back to the account's time zone instead of refusing the socket.
