/**
 * World Autofish Cloud: types of every REST answer and WebSocket message of the dashboard API,
 * plus the mod <-> backend frames from docs/PROTOCOL.md.
 *
 * Imported by the server and by the website. docs/API.md describes the same things in prose.
 *
 * Conventions
 * - Every time is UTC milliseconds since the Unix epoch (a number).
 * - Money and token amounts are decimal strings ("1505246845", "489550000000.5"), never numbers.
 * - A combined value (money + tokens x tokenRate) is never stored or returned: answers carry the
 *   raw money and tokens plus the current tokenRate.
 */

/** A decimal number as a string, for example "15840000" or "0.5". */
export type Decimal = string;
/** UTC milliseconds since the Unix epoch. */
export type Millis = number;

// ---------------------------------------------------------------------------------------------
// Constants shared by both sides
// ---------------------------------------------------------------------------------------------

export const COMMAND_TYPES = [
  'start',
  'stop',
  'pause',
  'resume',
  'restart',
  'sell',
  'return_to_spot',
  'screenshot',
  'reset_session',
  'set_auto_screenshots',
  'chat',
  'command',
] as const;
export type CommandType = (typeof COMMAND_TYPES)[number];

/** Commands that drive the fishing routine. Only one of them may be unfinished per device (stop is always sent). */
export const CONTROL_COMMAND_TYPES = [
  'start',
  'stop',
  'pause',
  'resume',
  'restart',
  'sell',
  'return_to_spot',
  'reset_session',
] as const;

export const COMMAND_STATUSES = ['pending', 'received', 'executing', 'completed', 'failed'] as const;
export type CommandStatus = (typeof COMMAND_STATUSES)[number];

/** Activity kinds the mod sends. */
export const MOD_ACTIVITY_KINDS = [
  'fishing_started',
  'fishing_stopped',
  'paused',
  'resumed',
  'inventory_full',
  'sold',
  'island_changed',
  'scoreboard_reset',
  'ambiguous_reading',
  'error',
  'retry',
  'mc_connected',
  'mc_disconnected',
  'screenshot',
  'command',
  'settings',
  'mod_started',
] as const;

/** Activity kinds the backend writes itself. */
export const SERVER_ACTIVITY_KINDS = ['device_online', 'device_offline'] as const;

/** Every kind that has a notification switch in the settings. */
export const ACTIVITY_KINDS = [...MOD_ACTIVITY_KINDS, ...SERVER_ACTIVITY_KINDS] as const;
export type ActivityKind = (typeof ACTIVITY_KINDS)[number];

export const ACTIVITY_LEVELS = ['info', 'warn', 'error'] as const;
export type ActivityLevel = (typeof ACTIVITY_LEVELS)[number];

export const CHAT_KINDS = ['player', 'system', 'mod'] as const;
export type ChatKind = (typeof CHAT_KINDS)[number];

export const SERIES_BUCKETS = ['minute', '5min', '15min', 'hour', 'day', 'week', 'month'] as const;
export type SeriesBucket = (typeof SERIES_BUCKETS)[number];

/** Close codes of both WebSocket endpoints. */
export const WS_CLOSE = {
  /** Token (device) or session (dashboard) unknown, revoked or ended. */
  UNAUTHORIZED: 4401,
  /** The same device connected again elsewhere. */
  REPLACED: 4409,
} as const;

/** Header a client without an Origin header must send on state-changing requests. */
export const CSRF_HEADER = { name: 'X-Requested-With', value: 'autofish' } as const;

// ---------------------------------------------------------------------------------------------
// Errors
// ---------------------------------------------------------------------------------------------

/** Body of every answer with a 4xx or 5xx status. */
export interface ApiError {
  error: string;
  /** Present (true) when a dangerous server command needs `confirmed: true`. */
  needsConfirmation?: boolean;
  /** Seconds to wait, on 429 answers. */
  retryAfterSec?: number;
}

export interface OkResponse {
  ok: true;
}

// ---------------------------------------------------------------------------------------------
// The device state snapshot (PROTOCOL.md section 3)
// ---------------------------------------------------------------------------------------------

/** `mod.status` values known today. Unknown future values are passed through as plain strings. */
export type ModStatus =
  | 'off'
  | 'fishing'
  | 'selling'
  | 'walking'
  | 'returning'
  | 'busy'
  | 'paused'
  | 'retrying'
  | 'error'
  | 'mining';

export interface DeviceStateSession {
  id: string;
  startedAt: Millis;
  durationSec: number;
  activeSec: number;
  idleSec: number;
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  islandSwitches: number;
}

export interface DeviceState {
  inWorld: boolean;
  server?: string | null;
  player?: string | null;
  mod: {
    enabled: boolean;
    status: ModStatus | (string & {});
    detail?: string | null;
    message?: string | null;
    messageAt?: Millis | null;
    error?: string | null;
  };
  island?: string | null;
  islandKind?: 'shore' | 'void' | (string & {}) | null;
  inventory?: { used: number; total: number; free: number; fish: number } | null;
  session?: DeviceStateSession | null;
  totals?: {
    money: Decimal;
    tokens: Decimal;
    fish: number;
    sold: number;
    sessions: number;
    fishingSec: number;
  } | null;
  lastCatchAt?: Millis | null;
  screenshots?: { auto: boolean; intervalSec: number; lastAt?: Millis | null } | null;
  scoreboard?: {
    title?: string | null;
    lines?: string[];
    moneyLine?: string | null;
    tokenLine?: string | null;
    money?: Decimal | null;
    tokens?: Decimal | null;
    source?: string | null;
  } | null;
}

// ---------------------------------------------------------------------------------------------
// Auth
// ---------------------------------------------------------------------------------------------

export interface UserInfo {
  username: string;
}

/** GET /api/auth/me */
export interface MeResponse {
  /** True while no owner account exists: show the setup page. */
  setupNeeded: boolean;
  /** Null when not signed in. */
  user: UserInfo | null;
  serverTime: Millis;
}

/** POST /api/auth/setup */
export interface SetupRequest {
  setupToken: string;
  username: string;
  password: string;
}

/** POST /api/auth/login */
export interface LoginRequest {
  username: string;
  password: string;
}

/** Answer of setup and login. The session cookie is set by the same answer. */
export interface LoginResponse {
  user: UserInfo;
}

/** POST /api/auth/password */
export interface ChangePasswordRequest {
  currentPassword: string;
  newPassword: string;
}

// ---------------------------------------------------------------------------------------------
// Devices
// ---------------------------------------------------------------------------------------------

export interface DeviceInfo {
  id: string;
  name: string;
  modVersion: string | null;
  createdAt: Millis;
  lastSeenAt: Millis | null;
  /** True while the device's socket is open. */
  online: boolean;
  revokedAt: Millis | null;
}

/** GET /api/devices */
export interface DevicesResponse {
  devices: DeviceInfo[];
}

/** POST /api/devices/pairing-codes */
export interface PairingCodeResponse {
  /** Shown as XXXX-XXXX. Returned once; only a hash is stored. */
  code: string;
  expiresAt: Millis;
}

/** PATCH /api/devices/:id */
export interface RenameDeviceRequest {
  name: string;
}

export interface DeviceResponse {
  device: DeviceInfo;
}

// ---------------------------------------------------------------------------------------------
// Totals, activity, chat, commands, screenshots
// ---------------------------------------------------------------------------------------------

/** Sums of sample differences over some period. */
export interface Totals {
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  /** Seconds of fishing time counted by the mod's tracker. */
  fishingSec: number;
  /** Number of samples in which the sold counter grew (one per finished sale). */
  sales: number;
}

export interface PeriodTotals extends Totals {
  from: Millis;
  to: Millis;
}

export interface ActivityItem {
  /** Row id, as a string. */
  id: string;
  deviceId: string;
  ts: Millis;
  kind: ActivityKind | (string & {});
  level: ActivityLevel;
  text: string;
  extra: Record<string, unknown> | null;
  /** Who wrote the line: the mod, or the backend itself. */
  source: 'mod' | 'server';
}

export interface ChatSpan {
  text: string;
  /** "#rrggbb" */
  color?: string;
  bold?: boolean;
  italic?: boolean;
  underlined?: boolean;
  strikethrough?: boolean;
  obfuscated?: boolean;
}

export interface ChatItem {
  id: string;
  deviceId: string;
  ts: Millis;
  kind: ChatKind;
  sender: string | null;
  text: string;
  spans: ChatSpan[] | null;
}

/** A page of history, newest first. Pass `nextBefore` as `before` to get the next (older) page. */
export interface Page<T> {
  items: T[];
  /** Null when there is nothing older. */
  nextBefore: string | null;
}

export type ActivityResponse = Page<ActivityItem>;

/** GET /api/chat. With `after`, items are oldest first and `nextAfter` continues forward. */
export interface ChatResponse extends Page<ChatItem> {
  nextAfter: string | null;
}

export interface CommandInfo {
  id: string;
  deviceId: string;
  /** Increases by one per command of a device. */
  seq: number;
  type: CommandType;
  args: Record<string, unknown>;
  status: CommandStatus;
  /** The mod's message, or the backend's reason for a failure. */
  message: string | null;
  createdAt: Millis;
  expiresAt: Millis;
  sentAt: Millis | null;
  receivedAt: Millis | null;
  executingAt: Millis | null;
  finishedAt: Millis | null;
  /** Who sent it and from where. */
  username: string;
  ip: string | null;
  userAgent: string | null;
}

/** POST /api/commands */
export interface CommandRequest {
  type: CommandType;
  /**
   * `{}` or absent for most types.
   * set_auto_screenshots: `{enabled: boolean, intervalSec?: number}` (60..86400; default: the current setting).
   * chat / command: `{text: string}`.
   */
  args?: Record<string, unknown>;
  /** Needed (true) for a server command that matches the dangerous list. */
  confirmed?: boolean;
  deviceId?: string;
}

export interface CommandResponse {
  command: CommandInfo;
}

/** GET /api/commands */
export interface CommandsResponse {
  items: CommandInfo[];
  total: number;
  limit: number;
  offset: number;
}

export interface ScreenshotInfo {
  id: string;
  deviceId: string;
  takenAt: Millis;
  receivedAt: Millis;
  reason: 'auto' | 'manual';
  commandId: string | null;
  /** The mod status when it was taken. */
  status: string | null;
  island: string | null;
  sessionSec: number | null;
  /** The session's earnings when it was taken. */
  money: Decimal | null;
  tokens: Decimal | null;
  width: number | null;
  height: number | null;
  contentType: 'image/jpeg' | 'image/png';
  sizeBytes: number;
  /** Path of the image, for an <img>. Add `?download=1` for a file download. */
  imageUrl: string;
}

export type ScreenshotsResponse = Page<ScreenshotInfo>;

/** GET /api/screenshots/latest */
export interface LatestScreenshotResponse {
  screenshot: ScreenshotInfo | null;
}

// ---------------------------------------------------------------------------------------------
// Settings
// ---------------------------------------------------------------------------------------------

export interface NotificationKindSettings {
  /** Post lines of this kind to the Discord webhook. */
  discord: boolean;
  /** Show a browser notification for lines of this kind (done by the website). */
  browser: boolean;
  /** Minimum seconds between two notifications of this kind. */
  cooldownSec: number;
}

export interface Settings {
  /** Money per token, for the combined value. */
  tokenRate: Decimal;
  autoScreenshots: boolean;
  /** 60..86400 */
  screenshotIntervalSec: number;
  /** 1..365 */
  screenshotRetentionDays: number;
  /** 1..365 */
  chatRetentionDays: number;
  /** 1..3650 */
  activityRetentionDays: number;
  forwardChat: boolean;
  earningsSource: 'scoreboard' | 'chat';
  moneyLabel: string;
  tokenLabel: string;
  /** First words of server commands that may be sent (lower case). */
  allowedCommands: string[];
  allowAnyCommand: boolean;
  /** Command prefixes that need a confirmation (lower case). */
  dangerousCommands: string[];
  /** An IANA zone name, or "browser" to follow the browser. */
  timezone: string;
  notifications: {
    kinds: Record<ActivityKind, NotificationKindSettings>;
    /** The webhook URL is write-only. These two say whether one is stored. */
    discordWebhookSet: boolean;
    /** For example "https://discord.com/api/webhooks/1234567890/****abcd", or null. */
    discordWebhookMasked: string | null;
  };
}

/** PUT /api/settings: any subset of the settings. */
export interface SettingsUpdate {
  tokenRate?: Decimal;
  autoScreenshots?: boolean;
  screenshotIntervalSec?: number;
  screenshotRetentionDays?: number;
  chatRetentionDays?: number;
  activityRetentionDays?: number;
  forwardChat?: boolean;
  earningsSource?: 'scoreboard' | 'chat';
  moneyLabel?: string;
  tokenLabel?: string;
  allowedCommands?: string[];
  allowAnyCommand?: boolean;
  dangerousCommands?: string[];
  timezone?: string;
  notifications?: {
    kinds?: Partial<Record<ActivityKind, Partial<NotificationKindSettings>>>;
    /** A new webhook URL; null or "" removes it; absent leaves it as it is. */
    discordWebhookUrl?: string | null;
  };
}

export interface SettingsResponse {
  settings: Settings;
}

/** The part of the settings the mod receives (PROTOCOL.md section 5). */
export interface ModSettings {
  tokenRate: Decimal;
  autoScreenshots: boolean;
  screenshotIntervalSec: number;
  forwardChat: boolean;
  earningsSource: 'scoreboard' | 'chat';
  moneyLabel: string;
  tokenLabel: string;
}

// ---------------------------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------------------------

/** GET /api/overview, and the `init` message of the dashboard socket. */
export interface Overview {
  serverTime: Millis;
  /** Null while no device is paired. */
  device: DeviceInfo | null;
  /** The device's last state snapshot and when it arrived. Stale when the device is offline. */
  state: DeviceState | null;
  stateAt: Millis | null;
  /** Everything this backend has counted for the device. */
  lifetime: Totals;
  /** From the start of today in the requested time zone until now. */
  today: PeriodTotals;
  /** The last 60 minutes. */
  lastHour: PeriodTotals;
  latestScreenshot: ScreenshotInfo | null;
  /** The 10 newest activity lines, newest first. */
  activity: ActivityItem[];
  /** Commands that are pending, received or executing. */
  commands: CommandInfo[];
  settings: Settings;
  /** The time zone used for "today". */
  tz: string;
}

// ---------------------------------------------------------------------------------------------
// Analytics
// ---------------------------------------------------------------------------------------------

export interface SeriesPoint {
  /** Start of the bucket. */
  t: Millis;
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  fishingSec: number;
  /** Seconds a session was open and active / idle (from the session records). */
  activeSec: number;
  idleSec: number;
  sales: number;
  /** Number of samples that arrived in the bucket (0 = no data). */
  samples: number;
}

/** GET /api/analytics/series */
export interface SeriesResponse {
  deviceId: string | null;
  from: Millis;
  to: Millis;
  bucket: SeriesBucket;
  tz: string;
  tokenRate: Decimal;
  /** Every bucket that overlaps [from, to), oldest first, including empty ones. */
  points: SeriesPoint[];
}

export interface Rates {
  money: Decimal;
  tokens: Decimal;
  fish: Decimal;
}

/** GET /api/analytics/summary */
export interface SummaryResponse {
  deviceId: string | null;
  from: Millis;
  to: Millis;
  tz: string;
  tokenRate: Decimal;
  totals: Totals;
  /** Totals divided by the fishing time. Null when no fishing time was counted. */
  perFishingHour: Rates | null;
  perFishingMinute: Rates | null;
  /** Totals divided by the length of the range (clipped to now). */
  perWallHour: Rates;
  /** Sessions that started in the range. */
  sessions: number;
  avgPerSession: {
    money: Decimal;
    tokens: Decimal;
    fish: Decimal;
    sold: Decimal;
    durationSec: Decimal;
  } | null;
  /** Seconds with a session open and active / idle in the range. */
  activeSec: number;
  idleSec: number;
  islandSwitches: number;
  /** The clock hour with the highest money + tokens x tokenRate. Null without data. */
  bestHour: { t: Millis; money: Decimal; tokens: Decimal; fish: number } | null;
}

/** GET /api/analytics/periods */
export interface PeriodsResponse {
  deviceId: string | null;
  tz: string;
  tokenRate: Decimal;
  today: PeriodTotals;
  yesterday: PeriodTotals;
  thisWeek: PeriodTotals;
  lastWeek: PeriodTotals;
  thisMonth: PeriodTotals;
  lastMonth: PeriodTotals;
  lifetime: PeriodTotals;
  /** The last 30 days, one point per day, oldest first (weeks start on Monday). */
  days: SeriesPoint[];
  /** The last 12 weeks. */
  weeks: SeriesPoint[];
  /** The last 12 months. */
  months: SeriesPoint[];
}

// ---------------------------------------------------------------------------------------------
// Fishing sessions
// ---------------------------------------------------------------------------------------------

export type FishingSessionStatus = 'open' | 'ended' | 'interrupted';

export interface FishingSession {
  id: string;
  deviceId: string;
  /** open: still running. ended: has an end. interrupted: no end, and the device is offline or already in a newer session. */
  status: FishingSessionStatus;
  startedAt: Millis;
  endedAt: Millis | null;
  /** When the mod last reported on it. */
  updatedAt: Millis;
  durationSec: number;
  activeSec: number;
  idleSec: number;
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  islandSwitches: number;
  /** Per hour of the session's duration. Null for a session of zero length. */
  moneyPerHour: Decimal | null;
  tokensPerHour: Decimal | null;
  fishPerHour: Decimal | null;
  endReason: string | null;
}

/** GET /api/sessions */
export interface SessionsResponse {
  items: FishingSession[];
  total: number;
  limit: number;
  offset: number;
  tokenRate: Decimal;
}

/** GET /api/sessions/:id */
export interface SessionDetailResponse {
  session: FishingSession;
  /** The samples of that session, bucketed (bucket chosen automatically). */
  series: SeriesResponse;
}

// ---------------------------------------------------------------------------------------------
// Dashboard WebSocket (/ws/dashboard)
// ---------------------------------------------------------------------------------------------

export interface WsPing {
  t: 'ping';
  ts: Millis;
}
export interface WsPong {
  t: 'pong';
  ts: Millis;
  now: Millis;
}

/** Backend -> dashboard. */
export type DashboardServerMessage =
  | { t: 'init'; overview: Overview }
  | { t: 'state'; deviceId: string; state: DeviceState; stateAt: Millis }
  | { t: 'device'; deviceId: string; device: DeviceInfo }
  | { t: 'activity'; deviceId: string; items: ActivityItem[] }
  | { t: 'chat'; deviceId: string; items: ChatItem[] }
  | { t: 'command'; deviceId: string; command: CommandInfo }
  | { t: 'screenshot'; deviceId: string; action: 'created'; screenshot: ScreenshotInfo }
  | { t: 'screenshot'; deviceId: string; action: 'deleted'; id: string }
  | { t: 'totals'; deviceId: string; lifetime: Totals; today: PeriodTotals; lastHour: PeriodTotals }
  | { t: 'settings'; settings: Settings }
  | WsPing
  | WsPong;

/** Dashboard -> backend. */
export type DashboardClientMessage = WsPing | WsPong;

// ---------------------------------------------------------------------------------------------
// Device protocol frames (PROTOCOL.md)
// ---------------------------------------------------------------------------------------------

export interface DeviceEvent {
  id: string;
  seq: number;
  ts: Millis;
  type: 'sample' | 'session' | 'activity' | 'chat' | (string & {});
  data: Record<string, unknown>;
}

export interface SampleEventData {
  trackerId: string;
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  fishingSec: number;
  sessionId: string | null;
  status?: string | null;
  island?: string | null;
  invUsed?: number | null;
  invTotal?: number | null;
}

export interface SessionEventData {
  sessionId: string;
  startedAt: Millis;
  endedAt: Millis | null;
  durationSec: number;
  activeSec: number;
  idleSec: number;
  money: Decimal;
  tokens: Decimal;
  fish: number;
  sold: number;
  islandSwitches: number;
  endReason: string | null;
}

export interface ActivityEventData {
  kind: string;
  level: ActivityLevel;
  text: string;
  extra?: Record<string, unknown> | null;
}

export interface ChatEventData {
  kind: ChatKind;
  sender: string | null;
  text: string;
  spans?: ChatSpan[] | null;
}

/** Mod -> backend. */
export type DeviceClientFrame =
  | {
      t: 'hello';
      protocol: number;
      modVersion: string;
      installId: string;
      trackerId: string;
      lastCommandSeq: number;
      buffered: number;
    }
  | { t: 'state'; ts: Millis; state: DeviceState }
  | { t: 'events'; events: DeviceEvent[] }
  | { t: 'cmd'; id: string; status: Exclude<CommandStatus, 'pending'>; message?: string | null; ts: Millis }
  | WsPing
  | WsPong;

/** Backend -> mod. */
export type DeviceServerFrame =
  | { t: 'welcome'; serverTime: Millis; deviceId: string; deviceName: string; settings: ModSettings }
  | { t: 'settings'; settings: ModSettings }
  | {
      t: 'cmd';
      id: string;
      seq: number;
      type: CommandType;
      args: Record<string, unknown>;
      issuedAt: Millis;
      expiresAt: Millis;
    }
  | { t: 'ack'; seq: number }
  | WsPing
  | WsPong;

/** POST /api/device/pair */
export interface PairRequest {
  code: string;
  name?: string;
  modVersion?: string;
}
export interface PairResponse {
  deviceId: string;
  token: string;
  name: string;
}

/** The JSON inside the X-Screenshot-Meta header (base64url, no padding). */
export interface ScreenshotMeta {
  takenAt: Millis;
  reason: 'auto' | 'manual';
  commandId?: string | null;
  status?: string | null;
  island?: string | null;
  sessionSec?: number | null;
  money?: Decimal | null;
  tokens?: Decimal | null;
  width?: number | null;
  height?: number | null;
}

/** GET /api/health */
export interface HealthResponse {
  ok: true;
  time: Millis;
}
