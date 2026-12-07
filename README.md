# World Autofish

A client-side Fabric mod for Minecraft 26.2 that fishes on its own on the Pink Prison server and
sells to Captain Pinkfin, plus an optional online dashboard: a small backend with a database and a
website where you can check on the game (a screenshot every 5 minutes), control the mod remotely, track earnings over time,
see screenshots, and read and send chat.

The online part is optional. With no pairing the mod works exactly as before, fully offline.

```
 Minecraft + mod  ──HTTPS / WSS (mod dials out)──►  backend (Node.js)  ◄──HTTPS / WSS──  browser
                                                       │
                                                   PostgreSQL
                                          (screenshots in the database or S3)
```

- **mod/**: the Fabric mod (Java 25). `io.github.worldautofish.cloud` holds the networking, which has
  no Minecraft imports and is unit tested on its own.
- **server/**: the backend. Fastify 5 on Node 22, PostgreSQL, WebSockets for the mod and the dashboard.
- **web/**: the dashboard. React 19, Vite, Tailwind, Recharts. The backend serves the built files,
  so there is one address to open.
- **shared/api-types.ts**: the types both the backend and the website use.
- **docs/PROTOCOL.md**: how the mod and the backend talk. **docs/API.md**: the dashboard's API.

## Contents

1. [What you get](#what-you-get)
2. [Requirements](#requirements)
3. [Run it on your own computer](#run-it-on-your-own-computer)
4. [Put it online](#put-it-online)
5. [Costs](#costs)
6. [Build the mod](#build-the-mod)
7. [Pair the game with the website](#pair-the-game-with-the-website)
8. [Using it](#using-it)
9. [Environment variables](#environment-variables)
10. [Security](#security)
11. [Tests](#tests)
12. [Troubleshooting](#troubleshooting)

## What you get

- **Overview**: status at a glance: website link, game, server, routine, island, inventory, last
  catch. Also earnings today and in the last hour, the latest screenshot, recent activity, and the
  main buttons.
- **Remote Control**: start, stop, pause, resume, sell now, return to the fishing spot, restart the
  routine, take a screenshot, reset session stats, and turn automatic screenshots on or off with
  their interval. Each command shows Pending → Received → Executing → Completed or Failed. A
  command is never run twice, and nothing is re-sent by itself after a reconnect.
- **Profit Analytics**: money and tokens over time from the scoreboard, per hour, per fishing
  minute, active and idle time, fish, sales, and day, week and month totals. Covers any range from
  the current session to all time. Every chart can be shown as a table and exported to CSV.
  Figures are labelled *earnings*, not profit: the mod cannot see what you spend.
- **Session History**: every fishing session with duration, earnings, rates, fish and why it ended.
  Sessions cut short by a crash or a disconnect are kept. Sortable, filterable, exportable.
- **Screenshots**: automatic every 5 minutes by default (1, 5, 10, 15, 20, 30, 60 minutes or any
  custom value). Only the game's own picture is captured, never the desktop. Kept 2 days by
  default, then deleted.
- **Live Chat**: what the game sees in chat, with its colours, searchable. You can send chat lines
  and server commands that are on your allowed list.
- **Activity Logs**: everything that happened, filterable, exportable. Browser notifications and
  Discord webhook notifications per event, each with its own minimum interval.
- **Settings**: token value (for combined earnings), where earnings are read from, screenshot
  interval and retention, chat forwarding, allowed commands, notifications, time zone, paired
  games, password.
- **In-game**: a statistics panel (F10) you can drag, scale and trim, and an online settings
  screen (F12).

Phones work too: the sidebar becomes a bottom bar.

## Requirements

| For | You need |
| --- | --- |
| The mod | Minecraft 26.2 with Fabric Loader 0.19.3 or newer, Fabric API, Java 25 |
| The backend | Node.js 22 or newer, PostgreSQL 14 or newer (16 is what the tests use) |
| Building the website | Node.js 22 or newer (npm comes with it) |
| Docker deployment | Docker with Compose, instead of installing Node.js and PostgreSQL yourself |

## Run it on your own computer

This is the quickest way to try everything. With Docker:

```bash
cp .env.example .env
```

Edit `.env` and set `POSTGRES_PASSWORD` and `SETUP_TOKEN` (any long random text for each), then:

```bash
docker compose up -d --build
```

Open <http://localhost:8080>. The first visit asks for the setup token and creates your account.
After that, the token is no longer accepted.

Without Docker (Node.js 22 and a PostgreSQL database you created):

```bash
cd web && npm ci && npm run build && cd ..
```

```bash
cd server && npm ci && cp .env.example .env
```

Set `DATABASE_URL` and `SETUP_TOKEN` in `server/.env`, then create the tables and start:

```bash
npm run migrate && npm run build && npm start
```

`npm run migrate` is safe to run again; it only applies what is missing. For development,
`npm run dev` in `server/` and `npm run dev` in `web/` give live reload. The Vite dev server
forwards `/api` and `/ws` to port 8080.

### Trying the dashboard without Minecraft

`npm run simulate` in `server/` pretends to be a paired game. It is a development tool only: it
never runs in production and its data goes to whatever backend you point it at, so use a
throwaway database. Create a pairing code on the Settings page, then:

```bash
npm run simulate -- --url http://localhost:8080 --code ABCD-EFGH --fast
```

## Put it online

The mod and your phone both need to reach the backend, so it needs a public HTTPS address. Three
tested shapes:

### A. Render + Neon: free to start

1. Create a free PostgreSQL database at [Neon](https://neon.com). Copy its connection string
   (it ends in `?sslmode=require`).
2. Fork this repository to your GitHub account. In [Render](https://render.com), choose
   **New → Blueprint** and pick the fork. `render.yaml` creates one free web service from the
   `Dockerfile`.
3. When Render asks, paste the Neon connection string into `DATABASE_URL`. Set `PUBLIC_ORIGIN`
   to the address Render gives the service, e.g. `https://world-autofish.onrender.com`.
   Render generates `SETUP_TOKEN`; read it in the service's **Environment** tab.
4. Open the address and create your account with that token.

The container creates its tables on every start (`migrate`, then the server), so there is
nothing else to run. Read the limits under [Costs](#costs) before relying on this around the clock.

Render's own free PostgreSQL is not used on purpose: it is deleted after 30 days.

### B. One small server with Docker Compose: cheapest for 24/7

On any Linux VPS (Hetzner, Oracle Cloud's free tier, a Raspberry Pi at home with a tunnel…):

```bash
git clone <your fork> world-autofish && cd world-autofish && cp .env.example .env
```

Set `POSTGRES_PASSWORD`, `SETUP_TOKEN` and `PUBLIC_ORIGIN` in `.env`, then:

```bash
docker compose up -d --build
```

The app listens on `127.0.0.1:8080` only. Put an HTTPS reverse proxy in front of it. With
[Caddy](https://caddyserver.com) that is a two-line `Caddyfile`, and Caddy fetches the
certificate itself:

```
fish.example.com {
    reverse_proxy 127.0.0.1:8080
}
```

A Cloudflare Tunnel works as well if you would rather not open ports. Back up the database
with `docker compose exec db pg_dump -U autofish autofish > backup.sql`.

### C. Render paid

The same blueprint with `plan: starter` and a Render PostgreSQL instance: no cold starts and
no database limits to watch, at about $13 a month (see below).

### Updating

Pull the new version and rebuild (`docker compose up -d --build`, or push to the fork on
Render). Migrations run by themselves at start-up; your data stays.

## Costs

What one person fishing around the clock needs: one small always-on web service and a small
database. The mod sends a state update once a minute and the database grows by roughly
**5–20 MB a month** for statistics, chat and activity (chat is kept 7 days, activity 90 days,
both changeable). Screenshots are the biggest item: one every 5 minutes is 288 a day; at
roughly 100–300 KB each and 2 days' retention that is about **60–170 MB** held at any time.
A shorter interval or longer retention scales this linearly. Above a few hundred MB, put
screenshots in S3-compatible storage (`SCREENSHOT_STORAGE=s3`; Cloudflare R2 has 10 GB free).

| Option | Monthly cost | Good for | Catches |
| --- | --- | --- | --- |
| **Render free + Neon free** | $0 | Trying it; a few hours of fishing a day | Render free: 750 instance hours a month (one always-on service just fits), sleeps after 15 minutes with no requests *or WebSocket messages*, then takes about a minute to wake. A connected mod keeps it awake. Neon free: 100 compute-hours a month and 1 GB. The smallest compute (0.25 CU) uses 0.25 an hour, so about **400 hours a month**. Fishing 24/7 needs about 186 compute-hours and runs past the free allowance. |
| **Small VPS + Docker Compose** | about €4–7 (Hetzner's smallest shared plans, 2026 prices; they changed twice this year) | 24/7 fishing, cheapest paid option | You look after the server: updates, backups. |
| **Oracle Cloud Always Free VM** | $0 | 24/7 if you can get a machine | Since August 2026 the free Arm allowance is 2 OCPUs and 12 GB of memory (it was 4 and 24). Capacity is often unavailable, and machines over the limit are disabled. |
| **Render Starter + Render PostgreSQL** | about $13 ($7 web service, 512 MB / 0.5 CPU, plus $6 for Basic-256mb PostgreSQL, plus about $0.30/GB storage) | 24/7 with no server to look after | None for this load. |
| Neon paid (Launch) instead of free | about $20 for 24/7 at 0.25 CU ($0.106 per compute-hour) plus $0.35/GB-month | | Pricier than Render PostgreSQL for an always-busy database. |

Fly.io (shared-cpu-1x with 256 MB, about $2.19 a month) also works for the web service, but it
has no free tier for new accounts and needs a database from elsewhere.

**Recommendation:** start on Render free + Neon free to try it. For around-the-clock fishing,
use a small VPS with Docker Compose (cheapest) or Render Starter + Render PostgreSQL (no upkeep).

Prices were checked in December 2026 and change often. Check the providers' pricing pages:
[Render](https://render.com/pricing), [Neon](https://neon.com/pricing),
[Hetzner](https://www.hetzner.com/cloud), [Oracle Always Free](https://docs.oracle.com/iaas/Content/FreeTier/resourceref.htm),
[Fly.io](https://fly.io/pricing).

## Build the mod

The mod is built from `mod/src` with `mod/build.sh`. It compiles against the Minecraft 26.2,
Fabric Loader and Fabric API jars listed in a class path file, then runs both test suites:

```bash
mod/build.sh <classes output dir> <test output dir>
```

Then package the jar:

```bash
python3 -I mod/package.py 1.15.0 <classes output dir>
```

This writes `world-autofish-fabric-26.2-1.15.0.jar`. Put it in `.minecraft/mods` next to
Fabric API.

## Pair the game with the website

1. On the website, open **Settings → Paired games → Create pairing code**. The code is
   valid for 10 minutes and works once.
2. In Minecraft, press **F12** (Online settings). Enter the website's address (the one shown
   under the code) and press **Save**, then enter the code and press **Pair**. The game is listed
   as *<your player name>'s Minecraft*; rename it on the website if you like.
3. The game appears under Paired games as Online, and the Overview fills in.

The game gets its own key, which you can **Revoke** on the website at any time. Revoking ends
its connection immediately. **Revoke access** in F12 does the same from the game's side. The key
is kept in `.minecraft/config/world_autofish/cloud/world-autofish-cloud.json`; it never appears in logs,
screenshots, chat or the panel. Only a hash of it is stored on the server.

F12 also has a switch that turns the online features off without unpairing, and a
**Disconnect** button that disconnects until the next start of Minecraft. With the switch off,
or with no pairing, the mod makes no network connections at all.

## Using it

### Keys in the game

| Key | Does |
| --- | --- |
| F8 | Turn autofishing on or off |
| F9 | Sell to Captain Pinkfin now |
| F7 | Turn coal mining on or off |
| F10 | Show or hide the statistics panel |
| F12 | Online settings: pairing, connection status, and **Statistics panel…** to move, resize and choose its lines |

All keys can be changed in Minecraft's **Controls** menu under *World Autofish*.

### While it runs

- **Auto-reply.** While autofishing or mining, a private message (`[MSG] Name → You » …`, with
  or without a rank) gets a short "busy fishing" answer with `/r`, and a public line that says
  your name gets one with `/msg`. Answers go out 4–8 seconds later, at most one per person a
  minute and six a minute in all. Switch it in F12.
- **Breaks.** After two hours of fishing it stops for 30 minutes, then goes back with
  `/fishing` and carries on. F8 during a break cancels it. Switch it in F12.
- **Stop after / Stop at.** In F12: stop after a set time (30 min to 12 h), at a clock time, or
  both, whichever comes first. These count the whole run, breaks included, and never start
  anything by themselves.
- **Temporary multipliers.** An x3 temporary multiplier from the inventory is used each time
  fishing starts, and every 30 minutes more are used until the server says the maximum is reached.
- **Junk.** When space runs low, junk goes into `/trash` (moved into the menu, which is then
  closed). Nothing is thrown on the ground or into the water.
- **Coal mining (F7).** Mines visible coal first, digs through stone and cobblestone to buried
  coal, and falls back to stone and cobblestone when there is no coal. An upward server teleport
  (a mine reset) clears its plan and it starts again by itself.

### Earnings

Earnings come from the scoreboard sidebar by default. The mod looks for the money and token
lines and counts every increase. A drop (for example after a server reset) is logged and not
counted as a loss, and a line it cannot read is skipped and logged as unclear. If your
scoreboard labels differ, set them under **Settings → Earnings**, or switch to reading earnings
from chat (`+$…` and `Sold … fish for …` lines). The Settings page shows the scoreboard exactly
as the game sees it, which helps with choosing labels.

Totals are kept on the server and survive restarts of the game, the computer and the server.
If the connection drops, the mod keeps fishing and queues events on disk, then sends them in
order when it reconnects. Nothing is counted twice.

### Remote commands

Only the mod's own functions can be run remotely: the buttons on Remote Control, chat lines,
and server commands whose first word is on your **Allowed commands** list (Settings → Chat and
commands). Commands on the **Need a confirmation** list ask before sending. There is no remote
shell, no file access and no control of the computer outside Minecraft.

## Environment variables

All variables are in `server/.env.example` with explanations. The ones that matter:

| Variable | Default | Meaning |
| --- | --- | --- |
| `DATABASE_URL` | (required) | PostgreSQL connection string |
| `DATABASE_SSL` | `auto` | `auto` (TLS unless the host is local), `require`, `disable` |
| `PUBLIC_ORIGIN` | empty | The site's https:// address. Required once public: other origins are refused |
| `SETUP_TOKEN` | empty | One-time code to create the owner account (at least 8 characters) |
| `TRUST_PROXY` | off | Set to `1` behind one reverse proxy (Render, Caddy, nginx) |
| `PORT` / `HOST` | `8080` / `0.0.0.0` | Where to listen |
| `SESSION_IDLE_DAYS` / `SESSION_MAX_DAYS` | `7` / `30` | Website sign-in lifetime |
| `SCREENSHOT_STORAGE` | `db` | `db` or `s3` (then `S3_BUCKET`, `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `S3_ENDPOINT`, `S3_REGION`) |
| `LOG_LEVEL` | `info` | `fatal` … `trace`, `silent` |
| `WEB_DIST` | `../web/dist` | Built website folder |

## Security

- **Accounts:** one owner account per site, created with the setup token. Passwords are hashed
  with scrypt. Sign-ins are HttpOnly, SameSite=Strict cookies that expire after 7 days unused
  and after 30 days in any case. **Sign out everywhere** ends all of them.
- **Requests:** every state-changing request needs a custom header (CSRF protection) and the
  site's own origin. WebSockets check the origin too.
- **Rate limits:** sign-in, pairing, chat lines and server commands, plus a general limit on
  every request.
- **Devices:** each paired game has its own random key. Only its SHA-256 is stored, and it can
  be revoked. A pairing code lasts 10 minutes and works once.
- **Replays:** every command has an id and an expiry, and the mod remembers the ids it has run,
  so a command is never run twice. Events carry sequence numbers, so a resent batch is not
  counted twice.
- **Audit:** sign-ins, pairings, revocations, every command and every settings change go to the
  activity log with who did them.
- **Secrets** never reach the website's code, logs, screenshots or the repository. `.env` is
  git-ignored. The Discord webhook address is stored on the server and shown only masked.
- Use HTTPS once the site is public. Every hosting option above provides it.

Use the mod only where the server's rules allow automation.

## Tests

| What | Command | Covers |
| --- | --- | --- |
| Backend | `cd server && npm test` | 115 tests against a real PostgreSQL (`TEST_DATABASE_URL`, default `postgres://autofish:autofish@127.0.0.1:5432/autofish_dev`): auth and lockouts, origin checks, pairing and revocation, ingest without double counting, sessions, analytics and time zones, commands, chat, screenshots, CSV, both WebSockets |
| Website | `cd web && npm test` | 28 tests: formatting, decimal maths, time-zone conversion, the live store's reconnects and command merging, chat merging, per-hour scaling |
| Mod | `mod/build.sh <classes dir> <test dir>` | the offline routine tests, 211 checks of the game glue's plain-Java parts, 335 checks of the F7 miner in an offline mine simulator against a frozen copy of the 1.14.3 miner, 62 auto-reply and 45 schedule checks, 559 checks of the cloud package (pairing, queueing, reconnects, replays, earnings parsing, JPEG encoding), and a check that the cloud package imports no game classes |
| Mod ↔ backend, end to end | see the comment at the top of `mod/tests/io/github/worldautofish/cloud/EndToEnd.java` | 187 checks: the mod's real networking code against a running backend: pairing, state, events, resends after lost acks and crashes, offline queueing, commands through every status, screenshot upload, settings push, revocation |

The dashboard's flows (sign-in, commands through every status, chat, screenshots, settings,
CSV, offline display) were also checked in a real browser against the backend and the
simulator, and the Docker image was built and run against a fresh database.

What could not be tested here is the game itself: the in-game panel, the F12 screen, reading
the real scoreboard, taking screenshots and running commands inside Minecraft have only been
compiled and unit-tested, not played.

## Troubleshooting

| Problem | Fix |
| --- | --- |
| The website says *Game offline* | Minecraft is closed, the computer is asleep or offline, or online features are off in F12. F12 shows the connection status and the last error. |
| F12 says *Unauthorized* or *Revoked* | The key was revoked or the site's database was reset. Create a new pairing code and pair again. |
| Pairing says the code is invalid | Codes last 10 minutes and work once. Make a new one. Check that the address in F12 is exactly the one shown under the code (https://…). |
| The first page load takes a minute | Render's free plan was asleep. It stays awake while the game is connected. |
| *Request refused: wrong origin*, or sign-in loops | `PUBLIC_ORIGIN` does not match the address in the browser (check http vs https and `www.`). Behind a proxy, set `TRUST_PROXY=1`. |
| Earnings stay at 0 | Check the scoreboard preview on Settings → Earnings. Set the money and token labels, or switch to chat. Unclear readings are listed in Activity Logs. |
| Combined earnings shows *–* | Set the value of one token under Settings → Earnings. |
| No screenshots | Check the switch on Remote Control. Screenshots are only taken while the game is on the server, and not while the mod's own settings screens are open (it tries again a minute later). |
| No browser notifications | Allow notifications for the site in the browser, then pick events under Settings → Notifications. |
| `DATABASE_URL is not set` at start | Set it in `server/.env` (local) or in the host's environment settings. |
| Database errors on Neon after weeks of 24/7 | The free compute allowance is used up. See [Costs](#costs). |
