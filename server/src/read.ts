// Read endpoints of the dashboard: overview, analytics, fishing sessions, activity and chat history.
// All of them need the owner's session and check on the server that the device is the owner's.

import type { FastifyInstance } from 'fastify';
import type { Ctx } from './context.js';
import { authOf, requireAuth } from './auth.js';
import { deviceInfo, resolveDevice, type DeviceRow } from './devices.js';
import {
  ACTIVITY_COLUMNS,
  activityFromRow,
  CHAT_COLUMNS,
  chatFromRow,
  type ActivityRow,
  type ChatRow,
} from './activityLog.js';
import {
  boundaries,
  emptyTotals,
  firstDataAt,
  periodTotals,
  pickBucket,
  series,
  startOfToday,
  summary,
  sumRange,
} from './analytics.js';
import { latestScreenshot } from './screenshots.js';
import { clampInt, dec, decOrNull, HttpError, likeEscape } from './util.js';
import {
  ACTIVITY_LEVELS,
  CHAT_KINDS,
  SERIES_BUCKETS,
  type ActivityItem,
  type ActivityResponse,
  type ChatResponse,
  type DeviceState,
  type FishingSession,
  type Overview,
  type PeriodsResponse,
  type PeriodTotals,
  type SeriesBucket,
  type SeriesResponse,
  type SessionDetailResponse,
  type SessionsResponse,
  type SummaryResponse,
  type Totals,
} from '../../shared/api-types.js';

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

type Query = Record<string, unknown>;

/** A time in milliseconds from the query string, or the default. */
export function timeParam(q: Query, name: string, def: number): number;
export function timeParam(q: Query, name: string, def: null): number | null;
export function timeParam(q: Query, name: string, def: number | null): number | null {
  const v = q[name];
  if (v === undefined || v === '') return def;
  if (typeof v !== 'string' || !/^\d{1,16}$/.test(v)) {
    throw new HttpError(400, `${name} must be a time in milliseconds since 1970 (UTC).`);
  }
  return Number(v);
}

/**
 * The start of a range: a time, or "first" for the first sample the device has (the "all time"
 * range), falling back to `fallback` when it has none yet.
 */
export async function fromParam(ctx: Ctx, q: Query, deviceId: string | null, fallback: number): Promise<number> {
  if (q.from === 'first') {
    const first = deviceId ? await firstDataAt(ctx, deviceId) : null;
    return first ?? fallback;
  }
  return timeParam(q, 'from', fallback);
}

export function listParam(q: Query, name: string, allowed?: readonly string[]): string[] | null {
  const v = q[name];
  if (typeof v !== 'string' || v === '') return null;
  const list = v
    .split(',')
    .map((s) => s.trim())
    .filter((s) => s !== '' && s.length <= 64);
  if (allowed) {
    const bad = list.find((s) => !allowed.includes(s));
    if (bad) throw new HttpError(400, `${name}: "${bad}" is not one of ${allowed.join(', ')}.`);
  }
  return list.length > 0 ? list.slice(0, 50) : null;
}

function searchParam(q: Query): string | null {
  const v = q.q;
  if (typeof v !== 'string') return null;
  const t = v.trim().slice(0, 100);
  return t === '' ? null : t;
}

/** A paging position: "<ts>_<row id>", or just "<ts>". */
function cursorParam(q: Query, name: string): { ts: number; id: number | null } | null {
  const v = q[name];
  if (v === undefined || v === '') return null;
  const m = typeof v === 'string' ? /^(\d{1,16})(?:_(\d{1,18}))?$/.exec(v) : null;
  if (!m) throw new HttpError(400, `${name} is not valid.`);
  return { ts: Number(m[1]), id: m[2] === undefined ? null : Number(m[2]) };
}

export function bucketParam(q: Query, from: number, to: number): SeriesBucket {
  const v = q.bucket;
  if (v === undefined || v === '' || v === 'auto') return pickBucket(from, to);
  if (typeof v !== 'string' || !(SERIES_BUCKETS as readonly string[]).includes(v)) {
    throw new HttpError(400, `bucket must be auto or one of ${SERIES_BUCKETS.join(', ')}.`);
  }
  return v as SeriesBucket;
}

// ---- overview ---------------------------------------------------------------------------------

async function deviceState(
  ctx: Ctx,
  deviceId: string,
): Promise<{ state: DeviceState | null; stateAt: number | null }> {
  const live = ctx.devices.cachedState(deviceId);
  if (live) return live;
  const row = await ctx.db.one<{ state: DeviceState | null; state_at: number | null }>(
    'SELECT state, state_at FROM devices WHERE id = $1',
    [deviceId],
  );
  return { state: row?.state ?? null, stateAt: row?.state_at === null || row?.state_at === undefined ? null : Number(row.state_at) };
}

export async function liveTotals(
  ctx: Ctx,
  deviceId: string,
  tz: string,
): Promise<{ lifetime: Totals; today: PeriodTotals; lastHour: PeriodTotals }> {
  const now = ctx.now();
  const todayStart = await startOfToday(ctx, now, tz);
  const [lifetime, today, lastHour] = await Promise.all([
    sumRange(ctx, deviceId, null, null),
    periodTotals(ctx, deviceId, todayStart, now),
    periodTotals(ctx, deviceId, now - HOUR, now),
  ]);
  return { lifetime, today, lastHour };
}

export async function recentActivity(ctx: Ctx, deviceId: string, limit: number): Promise<ActivityItem[]> {
  const rows = await ctx.db.rows<ActivityRow>(
    `SELECT ${ACTIVITY_COLUMNS} FROM activity WHERE device_id = $1 ORDER BY ts DESC, id DESC LIMIT $2`,
    [deviceId, limit],
  );
  return rows.map(activityFromRow);
}

/** The content of GET /api/overview and of the dashboard socket's init message. */
export async function buildOverview(ctx: Ctx, userId: string, device: DeviceRow | null, tz: string): Promise<Overview> {
  const settings = await ctx.settings.getPublic(userId);
  const now = ctx.now();
  if (!device) {
    const todayStart = await startOfToday(ctx, now, tz);
    return {
      serverTime: now,
      device: null,
      state: null,
      stateAt: null,
      lifetime: emptyTotals(),
      today: { ...emptyTotals(), from: todayStart, to: now },
      lastHour: { ...emptyTotals(), from: now - HOUR, to: now },
      latestScreenshot: null,
      activity: [],
      commands: [],
      settings,
      tz,
    };
  }
  const [st, totals, shot, activity, commands] = await Promise.all([
    deviceState(ctx, device.id),
    liveTotals(ctx, device.id, tz),
    latestScreenshot(ctx, device.id),
    recentActivity(ctx, device.id, 10),
    ctx.commands.unfinished(device.id),
  ]);
  return {
    serverTime: ctx.now(),
    device: deviceInfo(ctx, device),
    state: st.state,
    stateAt: st.stateAt,
    lifetime: totals.lifetime,
    today: totals.today,
    lastHour: totals.lastHour,
    latestScreenshot: shot,
    activity,
    commands,
    settings,
    tz,
  };
}

// ---- fishing sessions -------------------------------------------------------------------------

interface SessionRow {
  device_id: string;
  session_id: string;
  started_at: number;
  ended_at: number | null;
  updated_at: number;
  duration_sec: number;
  active_sec: number;
  idle_sec: number;
  money: string;
  tokens: string;
  fish: number;
  sold: number;
  island_switches: number;
  end_reason: string | null;
  money_ph: string | null;
  tokens_ph: string | null;
  fish_ph: string | null;
  is_latest: boolean;
}

const PER_HOUR = (col: string) =>
  `CASE WHEN fs.duration_sec > 0 THEN round(fs.${col} * 3600.0 / fs.duration_sec, 2) END`;

const SESSION_SELECT = `
  fs.device_id, fs.session_id, fs.started_at, fs.ended_at, fs.updated_at, fs.duration_sec, fs.active_sec,
  fs.idle_sec, fs.money, fs.tokens, fs.fish, fs.sold, fs.island_switches, fs.end_reason,
  ${PER_HOUR('money')} AS money_ph, ${PER_HOUR('tokens')} AS tokens_ph, ${PER_HOUR('fish')} AS fish_ph,
  (fs.started_at = (SELECT MAX(x.started_at) FROM fishing_sessions x WHERE x.device_id = fs.device_id)) AS is_latest`;

function sessionFromRow(ctx: Ctx, r: SessionRow): FishingSession {
  // Without an end, a session is only "open" while its device is connected and no newer session
  // exists. Otherwise the game closed or lost its connection before the mod could write the end.
  const status =
    r.ended_at !== null ? 'ended' : ctx.devices.isOnline(r.device_id) && r.is_latest ? 'open' : 'interrupted';
  return {
    id: r.session_id,
    deviceId: r.device_id,
    status,
    startedAt: Number(r.started_at),
    endedAt: r.ended_at === null ? null : Number(r.ended_at),
    updatedAt: Number(r.updated_at),
    durationSec: Number(r.duration_sec),
    activeSec: Number(r.active_sec),
    idleSec: Number(r.idle_sec),
    money: dec(r.money),
    tokens: dec(r.tokens),
    fish: Number(r.fish),
    sold: Number(r.sold),
    islandSwitches: Number(r.island_switches),
    moneyPerHour: decOrNull(r.money_ph),
    tokensPerHour: decOrNull(r.tokens_ph),
    fishPerHour: decOrNull(r.fish_ph),
    endReason: r.end_reason,
  };
}

/** Sort keys of GET /api/sessions. `combined` uses the current token rate ($RATE). */
const SESSION_SORT: Record<string, string> = {
  startedAt: 'fs.started_at',
  endedAt: 'fs.ended_at',
  durationSec: 'fs.duration_sec',
  activeSec: 'fs.active_sec',
  idleSec: 'fs.idle_sec',
  money: 'fs.money',
  tokens: 'fs.tokens',
  fish: 'fs.fish',
  sold: 'fs.sold',
  islandSwitches: 'fs.island_switches',
  moneyPerHour: `COALESCE(${PER_HOUR('money')}, 0)`,
  tokensPerHour: `COALESCE(${PER_HOUR('tokens')}, 0)`,
  fishPerHour: `COALESCE(${PER_HOUR('fish')}, 0)`,
  combined: '(fs.money + fs.tokens * $RATE::numeric)',
  combinedPerHour: `COALESCE(CASE WHEN fs.duration_sec > 0 THEN (fs.money + fs.tokens * $RATE::numeric) * 3600.0 / fs.duration_sec END, 0)`,
};

export async function querySessions(
  ctx: Ctx,
  deviceId: string,
  q: Query,
  tokenRate: string,
  limit: number,
  offset: number,
): Promise<{ items: FishingSession[]; total: number }> {
  const from = timeParam(q, 'from', null);
  const to = timeParam(q, 'to', null);
  const sortKey = typeof q.sort === 'string' && q.sort !== '' ? q.sort : 'startedAt';
  const sortSql = SESSION_SORT[sortKey];
  if (!sortSql) throw new HttpError(400, `sort must be one of ${Object.keys(SESSION_SORT).join(', ')}.`);
  if (q.order !== undefined && q.order !== '' && q.order !== 'asc' && q.order !== 'desc') {
    throw new HttpError(400, 'order must be asc or desc.');
  }
  const order = q.order === 'asc' ? 'ASC' : 'DESC';

  const where = ['fs.device_id = $1'];
  const params: unknown[] = [deviceId];
  if (from !== null) {
    params.push(from);
    where.push(`fs.started_at >= $${params.length}`);
  }
  if (to !== null) {
    params.push(to);
    where.push(`fs.started_at < $${params.length}`);
  }
  const cond = where.join(' AND ');
  const total = (await ctx.db.one<{ n: number }>(`SELECT COUNT(*) AS n FROM fishing_sessions fs WHERE ${cond}`, params))!.n;

  const listParams = [...params];
  let sort = sortSql;
  if (sort.includes('$RATE')) {
    listParams.push(tokenRate);
    sort = sort.replaceAll('$RATE', `$${listParams.length}`);
  }
  listParams.push(limit, offset);
  const rows = await ctx.db.rows<SessionRow>(
    `SELECT ${SESSION_SELECT} FROM fishing_sessions fs WHERE ${cond}
      ORDER BY ${sort} ${order} NULLS LAST, fs.started_at DESC, fs.session_id
      LIMIT $${listParams.length - 1} OFFSET $${listParams.length}`,
    listParams,
  );
  return { items: rows.map((r) => sessionFromRow(ctx, r)), total: Number(total) };
}

// ---- activity and chat history ----------------------------------------------------------------

export async function queryActivity(
  ctx: Ctx,
  deviceId: string,
  q: Query,
  limit: number,
): Promise<{ rows: ActivityRow[]; more: boolean }> {
  const where = ['device_id = $1'];
  const params: unknown[] = [deviceId];
  const add = (sql: string, value: unknown) => {
    params.push(value);
    where.push(sql.replace('?', `$${params.length}`));
  };
  const before = cursorParam(q, 'before');
  if (before) {
    if (before.id === null) add('ts < ?', before.ts);
    else {
      params.push(before.ts, before.id);
      where.push(`(ts, id) < ($${params.length - 1}, $${params.length})`);
    }
  }
  const from = timeParam(q, 'from', null);
  const to = timeParam(q, 'to', null);
  if (from !== null) add('ts >= ?', from);
  if (to !== null) add('ts < ?', to);
  const kinds = listParam(q, 'kinds');
  if (kinds) add('kind = ANY(?)', kinds);
  const levels = listParam(q, 'level', ACTIVITY_LEVELS);
  if (levels) add('level = ANY(?)', levels);
  const search = searchParam(q);
  if (search) add('text ILIKE ?', `%${likeEscape(search)}%`);
  params.push(limit + 1);
  const rows = await ctx.db.rows<ActivityRow>(
    `SELECT ${ACTIVITY_COLUMNS} FROM activity WHERE ${where.join(' AND ')}
      ORDER BY ts DESC, id DESC LIMIT $${params.length}`,
    params,
  );
  return { rows: rows.slice(0, limit), more: rows.length > limit };
}

const cursorOf = (r: { ts: number; id: number | string }) => `${r.ts}_${r.id}`;

export function registerReadRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };

  app.get('/api/overview', auth, async (req): Promise<Overview> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    return buildOverview(ctx, userId, device, tz);
  });

  // ---- analytics ------------------------------------------------------------------------

  app.get('/api/analytics/series', auth, async (req): Promise<SeriesResponse> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const to = timeParam(q, 'to', ctx.now());
    const from = await fromParam(ctx, q, device?.id ?? null, to - DAY);
    if (!(to > from)) throw new HttpError(400, 'to must be later than from.');
    const bucket = bucketParam(q, from, to);
    const { tokenRate } = await ctx.settings.get(userId);
    return {
      deviceId: device?.id ?? null,
      from,
      to,
      bucket,
      tz,
      tokenRate,
      points: await series(ctx, { deviceId: device?.id ?? NO_DEVICE, from, to, bucket, tz }),
    };
  });

  app.get('/api/analytics/summary', auth, async (req): Promise<SummaryResponse> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const to = timeParam(q, 'to', ctx.now());
    const from = await fromParam(ctx, q, device?.id ?? null, to - DAY);
    const { tokenRate } = await ctx.settings.get(userId);
    const s = await summary(ctx, device?.id ?? NO_DEVICE, from, to, tz, tokenRate);
    return { deviceId: device?.id ?? null, from, to, tz, tokenRate, ...s };
  });

  app.get('/api/analytics/periods', auth, async (req): Promise<PeriodsResponse> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const { tokenRate } = await ctx.settings.get(userId);
    const now = ctx.now();
    const id = device?.id ?? NO_DEVICE;
    const b = await boundaries(ctx, now, tz);
    const end = now + 1; // "now" itself belongs to the running periods
    const [today, yesterday, thisWeek, lastWeek, thisMonth, lastMonth, lifetimeSums, days, weeks, months] =
      await Promise.all([
        periodTotals(ctx, id, b.today, end),
        periodTotals(ctx, id, b.yesterday, b.today),
        periodTotals(ctx, id, b.week, end),
        periodTotals(ctx, id, b.lastWeek, b.week),
        periodTotals(ctx, id, b.month, end),
        periodTotals(ctx, id, b.lastMonth, b.month),
        sumRange(ctx, id, null, null),
        series(ctx, { deviceId: id, from: b.days30, to: end, bucket: 'day', tz }),
        series(ctx, { deviceId: id, from: b.weeks12, to: end, bucket: 'week', tz }),
        series(ctx, { deviceId: id, from: b.months12, to: end, bucket: 'month', tz }),
      ]);
    return {
      deviceId: device?.id ?? null,
      tz,
      tokenRate,
      today,
      yesterday,
      thisWeek,
      lastWeek,
      thisMonth,
      lastMonth,
      lifetime: { ...lifetimeSums, from: 0, to: end },
      days,
      weeks,
      months,
    };
  });

  // ---- fishing sessions -----------------------------------------------------------------

  app.get('/api/sessions', auth, async (req): Promise<SessionsResponse> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const limit = clampInt(q.limit, 50, 1, 200);
    const offset = clampInt(q.offset, 0, 0, 1_000_000);
    const { tokenRate } = await ctx.settings.get(userId);
    const res = await querySessions(ctx, device?.id ?? NO_DEVICE, q, tokenRate, limit, offset);
    return { ...res, limit, offset, tokenRate };
  });

  app.get('/api/sessions/:id', auth, async (req): Promise<SessionDetailResponse> => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const { id } = req.params as { id: string };
    if (typeof id !== 'string' || id.length < 1 || id.length > 80) throw new HttpError(404, 'Session not found.');
    const params: unknown[] = [id, userId];
    let deviceFilter = '';
    if (typeof q.deviceId === 'string' && q.deviceId !== '') {
      const device = await resolveDevice(ctx, userId, q.deviceId);
      params.push(device!.id);
      deviceFilter = ' AND fs.device_id = $3';
    }
    // The join on the owner is the access check.
    const row = await ctx.db.one<SessionRow>(
      `SELECT ${SESSION_SELECT}
         FROM fishing_sessions fs JOIN devices d ON d.id = fs.device_id
        WHERE fs.session_id = $1 AND d.user_id = $2${deviceFilter}
        ORDER BY fs.started_at DESC LIMIT 1`,
      params,
    );
    if (!row) throw new HttpError(404, 'Session not found.');
    const session = sessionFromRow(ctx, row);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const { tokenRate } = await ctx.settings.get(userId);
    const from = session.startedAt;
    const to = Math.max(session.endedAt ?? 0, session.updatedAt, session.startedAt) + 1;
    const bucket = bucketParam(q, from, to);
    return {
      session,
      series: {
        deviceId: session.deviceId,
        from,
        to,
        bucket,
        tz,
        tokenRate,
        points: await series(ctx, { deviceId: session.deviceId, from, to, bucket, tz, sessionId: session.id }),
      },
    };
  });

  // ---- activity and chat ----------------------------------------------------------------

  app.get('/api/activity', auth, async (req): Promise<ActivityResponse> => {
    const q = req.query as Query;
    const device = await resolveDevice(ctx, authOf(req).userId, q.deviceId);
    if (!device) return { items: [], nextBefore: null };
    const limit = clampInt(q.limit, 50, 1, 200);
    const { rows, more } = await queryActivity(ctx, device.id, q, limit);
    const last = rows[rows.length - 1];
    return { items: rows.map(activityFromRow), nextBefore: more && last ? cursorOf(last) : null };
  });

  app.get('/api/chat', auth, async (req): Promise<ChatResponse> => {
    const q = req.query as Query;
    const device = await resolveDevice(ctx, authOf(req).userId, q.deviceId);
    if (!device) return { items: [], nextBefore: null, nextAfter: null };
    const limit = clampInt(q.limit, 100, 1, 500);
    const before = cursorParam(q, 'before');
    const after = cursorParam(q, 'after');
    if (before && after) throw new HttpError(400, 'Use before or after, not both.');

    const where = ['device_id = $1'];
    const params: unknown[] = [device.id];
    const add = (sql: string, value: unknown) => {
      params.push(value);
      where.push(sql.replace('?', `$${params.length}`));
    };
    const cursor = before ?? after;
    if (cursor) {
      const op = before ? '<' : '>';
      if (cursor.id === null) add(`ts ${op} ?`, cursor.ts);
      else {
        params.push(cursor.ts, cursor.id);
        where.push(`(ts, id) ${op} ($${params.length - 1}, $${params.length})`);
      }
    }
    const kinds = listParam(q, 'kind', CHAT_KINDS);
    if (kinds) add('kind = ANY(?)', kinds);
    const search = searchParam(q);
    if (search) {
      params.push(`%${likeEscape(search)}%`);
      where.push(`(text ILIKE $${params.length} OR sender ILIKE $${params.length})`);
    }
    params.push(limit + 1);
    const dir = after ? 'ASC' : 'DESC';
    const rows = await ctx.db.rows<ChatRow>(
      `SELECT ${CHAT_COLUMNS} FROM chat_messages WHERE ${where.join(' AND ')}
        ORDER BY ts ${dir}, id ${dir} LIMIT $${params.length}`,
      params,
    );
    const page = rows.slice(0, limit);
    const more = rows.length > limit;
    const first = page[0];
    const last = page[page.length - 1];
    if (after) {
      // Oldest first; continue forward from the newest line of this page.
      return { items: page.map(chatFromRow), nextBefore: null, nextAfter: last ? cursorOf(last) : null };
    }
    return {
      items: page.map(chatFromRow),
      nextBefore: more && last ? cursorOf(last) : null,
      nextAfter: first ? cursorOf(first) : null,
    };
  });
}

/** Stands in for "no device paired yet": every query finds nothing. */
export const NO_DEVICE = '00000000-0000-0000-0000-000000000000';
