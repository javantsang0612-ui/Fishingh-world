import type { FastifyBaseLogger } from 'fastify';
import type { Config } from './config.js';
import type { Db } from './db.js';
import type { AuthService } from './auth.js';
import type { SettingsService } from './settings.js';
import type { DeviceHub } from './deviceHub.js';
import type { DashboardHub } from './dashboardHub.js';
import type { CommandService } from './commands.js';
import type { Notifier } from './notifications.js';
import type { ScreenshotStore } from './storage.js';

/** Every wait and interval of the backend. Tests shorten them; production uses the defaults. */
export interface Timings {
  /** No `received` from the mod within this time: the command fails. PROTOCOL.md section 4. */
  commandAckMs: number;
  /** A received or executing command with no final status after this time fails. */
  commandRunMs: number;
  /** expiresAt = issuedAt + this. */
  commandExpiresMs: number;
  /** A side that has sent nothing for this long sends a ping. */
  heartbeatIdleMs: number;
  /** A socket that has delivered nothing for this long is closed. */
  heartbeatDeadMs: number;
  /** device_offline is announced on Discord only after the device stayed away this long. */
  offlineNotifyMs: number;
  /** The newest state snapshot is written to the database at most this often. */
  statePersistMs: number;
  discordTimeoutMs: number;
  /** Pause between two Discord posts. */
  discordGapMs: number;
  retentionIntervalMs: number;
  /** Totals are pushed to dashboards this long after new samples were stored. */
  totalsPushDelayMs: number;
  /**
   * Open dashboards also get fresh totals at every multiple of this (on the clock), so "last 60
   * minutes" moves on and "today" starts over at local midnight when no samples come in.
   */
  totalsRefreshMs: number;
  /** A session's last-used time is written at most this often. */
  sessionTouchMs: number;
  /** How long a pairing code is valid. */
  pairingCodeMs: number;
}

export const DEFAULT_TIMINGS: Timings = {
  commandAckMs: 10_000,
  commandRunMs: 5 * 60_000,
  commandExpiresMs: 30_000,
  heartbeatIdleMs: 10_000,
  heartbeatDeadMs: 30_000,
  offlineNotifyMs: 60_000,
  statePersistMs: 15_000,
  discordTimeoutMs: 5_000,
  discordGapMs: 500,
  retentionIntervalMs: 60 * 60_000,
  totalsPushDelayMs: 500,
  totalsRefreshMs: 60_000,
  sessionTouchMs: 60_000,
  pairingCodeMs: 10 * 60_000,
};

export interface Limits {
  /** Requests per minute and IP on /api and the WebSocket endpoints. */
  generalPerMin: number;
  /** POST requests per minute and IP on /api/auth. */
  authPerMin: number;
  /** Requests per minute and IP on pairing (the mod's pair call and code creation). */
  pairPerMin: number;
  /** Failed logins per IP before delays start. */
  loginFreeAttemptsIp: number;
  /** Failed logins per username before delays start. */
  loginFreeAttemptsUser: number;
  /** The longest delay after repeated failed logins (kept per IP). */
  loginMaxDelayMs: number;
  /**
   * The longest delay per username. Short on purpose: failures from any address count against
   * the name, so a long lock there would let anyone who knows it keep the owner out.
   */
  loginUserMaxDelayMs: number;
  /** Password or setup-code checks that may run at the same time per IP and per username. */
  loginMaxPendingChecks: number;
}

export const DEFAULT_LIMITS: Limits = {
  generalPerMin: 600,
  authPerMin: 30,
  pairPerMin: 10,
  loginFreeAttemptsIp: 5,
  loginFreeAttemptsUser: 10,
  loginMaxDelayMs: 15 * 60_000,
  loginUserMaxDelayMs: 60_000,
  loginMaxPendingChecks: 2,
};

export type Logger = FastifyBaseLogger;

/** Everything the modules share. Built once in app.ts. */
export interface Ctx {
  config: Config;
  db: Db;
  log: Logger;
  now: () => number;
  timings: Timings;
  limits: Limits;
  fetchImpl: typeof fetch;
  auth: AuthService;
  settings: SettingsService;
  devices: DeviceHub;
  dash: DashboardHub;
  commands: CommandService;
  notifier: Notifier;
  screenshots: ScreenshotStore;
  /** Set when the process is stopping: sockets closing now are not device outages. */
  shuttingDown: boolean;
}
