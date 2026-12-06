# Requirements (the owner's brief, condensed)

World Autofish is a client-side Fabric mod (Minecraft 26.2) that fishes automatically on a
server with several islands a ship sails between. This project adds a complete online integration:
the mod connects out to a cloud backend, and a private website shows and controls it from anywhere,
including a phone on another network. Nothing may be a mockup: every button, chart and setting
works on real data. No hardcoded statistics, fake charts or placeholder screenshots in production;
development mock data stays strictly separate.

Architecture: Minecraft mod ↔ secure cloud backend ↔ database ↔ website. The mod dials out, so no
home ports are opened. Cheap to run, free tier where practical, costs explained.

## 1. Live dashboard (updates by itself over WebSockets, with reconnect and heartbeat)

Mod status; enabled or not; fishing / selling / walking / returning / idle / paused / error;
Minecraft connection status; island; inventory capacity; total fish caught; total items sold;
total sessions; session duration; total fishing time; time since the last catch; last successful
connection to the mod. Clearly distinguish: the mod stopped, Minecraft disconnected from the
server, the computer (or game) offline. Never show stale data as live: show the last update time
and an offline warning.

## 2. Remote control

Start, stop, pause, resume, restart the routine, sell inventory, return to the fishing location,
request a screenshot now, reset session statistics, switch automatic screenshots on or off. The
controls call the mod's existing functions (no duplicate fishing logic). Every command shows its
status: Pending → Received → Executing → Completed / Failed, with a meaningful error. No duplicate
or conflicting commands; clicking a button many times must not start several routines. When the
mod is not connected, the controls say that commands are unavailable.

## 3. Profit tracking (in the mod, shown in game and on the website)

Primary source: the server's scoreboard (money made, tokens earned). Some scoreboard statistics
reset to zero or drop when the island changes; the tracker must keep a cumulative total across
resets, island switches and Minecraft restarts (earn 1,000,000, island changes and the board shows
0, earn 500,000 → total 1,500,000).

Strip formatting codes; parse commas, decimals and K / M / B / T and larger abbreviations; track
differences between readings; detect resets and island transitions; tell a confirmed reset from
ordinary spending or another decrease (use island-change, connection and other reliable signals,
do not assume every decrease is a reset); no double counting on reconnect; cope with missing
values; ignore invalid or half-updated readings; persist last values and totals; restore after a
restart; never count the starting balance as profit; log an ambiguous update instead of inventing
earnings.

Track money and tokens separately: total, session, per hour, per minute, average per session,
daily, weekly, monthly, lifetime. A token-to-money rate, changeable in the website settings, gives
a combined value = money + tokens × rate; raw tokens stay stored so changing the rate never
corrupts history. Expenses cannot be detected reliably, so the value is labelled "earnings", not
net profit.

## 4. In-game HUD

A separate client-side overlay (the server's scoreboard is not touched): status, session time,
money, tokens, combined value, money/hour, tokens/hour, fish caught, items sold, inventory %,
website connection. Real time; movable; adjustable scale and transparency; toggle key; each
statistic can be switched off; compact and expanded layouts; does not overlap the scoreboard;
position and look are saved. Polished, in keeping with Minecraft's interface.

## 5. Screenshots

Automatic screenshots of the game only (framebuffer API, not the desktop), compressed, uploaded.
Interval 20 minutes by default; choices 1, 5, 10, 15, 20, 30, 60 minutes or a custom value; also
on request from the website. Metadata: date and time, fishing status, location, session duration,
earnings, token earnings. Gallery: latest, history, enlarge, download, delete, filter by date,
request a fresh one. Retention policy, seven days by default, configurable.

## 6. Live chat

A chat page: incoming Minecraft chat in real time, history with scrolling, timestamps, search,
filters, system messages told apart from player messages, colours and formatting kept where
practical. Send a message from the website through the client's normal chat system. A separate
box for permitted commands. Rate limits, length checks, confirmation for possibly destructive
commands. Nothing is ever sent again by itself after a reconnect.

## 7. Analytics

Interactive charts: money, tokens and combined earnings over time; money/hour; tokens/hour; fish
per hour; daily, weekly, monthly earnings; fishing activity over time; active versus idle time;
how often the inventory is sold; past sessions. Ranges: current session, last hour, 6 hours,
24 hours, 7 days, 30 days, all time, custom dates. Hover shows exact values and times. Data lives
in a persistent database. CSV export of statistics and of the session history.

## 8. Session history

A session starts when fishing starts. Recorded: start, end, duration, active time, idle time,
money, tokens, fish, items sold, island switches, average per hour, why it ended. A page to compare
sessions and find the most profitable. Sessions cut short by a crash or disconnect are kept.

## 9. Activity log and notifications

Feed of events: fishing started / stopped, inventory full, sold, island changed, scoreboard reset
detected, Minecraft disconnected, connection restored, routine error, screenshot captured, remote
command executed. Optional browser notifications and Discord webhook notifications; choose which
events notify; cooldowns against repeats.

## 10. Design

A professional monitoring dashboard, not a generic generated site. Dark theme: near-black
background, dark charcoal cards, subtle borders, emerald or cyan accent, clean typography, minimal
gradients, professional graphs, subtle animation, consistent spacing, clear hierarchy, responsive.
Sidebar: Overview, Remote Control, Profit Analytics, Session History, Screenshots, Live Chat,
Activity Logs, Settings. Overview shows at once: connection status, current activity, total
earnings, total tokens, combined earnings, hourly earnings, latest screenshot, earnings chart,
remote control buttons, recent activity, with little scrolling. Phone: comfortable one-handed use,
responsive navigation, readable charts, large enough controls. No marketing sections, oversized
headings, heavy rounding or decoration.

## 11. Security

Private authenticated dashboard; password hashing; unique pairing codes for the mod; revocable
device tokens; authenticated WebSockets; HTTPS/WSS; rate limiting; command validation; server-side
authorization; an audit log of remote commands; replay protection; screenshots only for the signed
in owner; session expiry. The mod has an integration settings screen: enable or disable the online
integration, enter the backend URL, pair, see the connection status, disconnect, revoke access.
Tokens and secrets never appear in screenshots, logs, frontend code or a repository. No arbitrary
code execution, terminal or computer control: only the defined mod functions.

## 12. Reliability and performance

No noticeable FPS cost. Asynchronous networking; thread-safe collection of game state; game
actions only on the game's own thread; reconnect with exponential backoff; heartbeat; local
caching; persistent statistics; offline buffering and later synchronisation without double
counting; unique event ids; batched telemetry; graceful errors. If the backend is down the mod
fishes on as usual. UTC inside; the website shows local time.

## 13. Tests that must exist

Scoreboard increases, resets, island switches, tokens, ordinary decreases, missing values, restart
of Minecraft, duplicate events, backend outage, website disconnect, remote start and stop,
screenshot upload, remote chat, authentication and unauthorized access, accuracy of historical
statistics.

## 14. README

Architecture, dependencies, database setup, environment variables, deployment, compiling the mod,
pairing a device, opening the website, troubleshooting, estimated running costs.
