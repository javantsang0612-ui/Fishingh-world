// CSV exports. UTF-8 with a byte order mark (so spreadsheet programs read it right), CRLF line
// ends, ISO 8601 UTC timestamps.

import type { FastifyInstance, FastifyReply } from 'fastify';
import type { Ctx } from './context.js';
import { authOf, requireAuth } from './auth.js';
import { resolveDevice } from './devices.js';
import { firstDataAt, series } from './analytics.js';
import { bucketParam, fromParam, NO_DEVICE, queryActivity, querySessions, timeParam } from './read.js';
import { HttpError, isoTime } from './util.js';

const DAY = 86_400_000;

/** The UTF-8 byte order mark. */
const BOM = String.fromCharCode(0xfeff);

type Cell = string | number | null | undefined;

/** One CSV field. Text that a spreadsheet would run as a formula gets a leading apostrophe. */
function cell(v: Cell, text = false): string {
  if (v === null || v === undefined) return '';
  let s = String(v);
  if (text && /^[=+\-@\t\r]/.test(s)) s = `'${s}`;
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

export function toCsv(header: string[], rows: Cell[][], textColumns: number[] = []): string {
  const lines = [header.join(',')];
  for (const row of rows) lines.push(row.map((v, i) => cell(v, textColumns.includes(i))).join(','));
  return BOM + lines.join('\r\n') + '\r\n';
}

function sendCsv(reply: FastifyReply, name: string, now: number, csv: string): FastifyReply {
  const stamp = isoTime(now).slice(0, 10);
  reply.header('Content-Type', 'text/csv; charset=utf-8');
  reply.header('Content-Disposition', `attachment; filename="autofish-${name}-${stamp}.csv"`);
  reply.header('Cache-Control', 'private, no-store');
  return reply.send(csv);
}

/** The calendar date of a time in a zone, as YYYY-MM-DD. */
function localDate(ms: number, tz: string): string {
  try {
    const parts = new Intl.DateTimeFormat('en-CA', { timeZone: tz, year: 'numeric', month: '2-digit', day: '2-digit' })
      .formatToParts(new Date(ms))
      .reduce<Record<string, string>>((acc, p) => ({ ...acc, [p.type]: p.value }), {});
    return `${parts.year}-${parts.month}-${parts.day}`;
  } catch {
    return isoTime(ms).slice(0, 10);
  }
}

export function registerExportRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };
  type Query = Record<string, unknown>;

  app.get('/api/export/series.csv', auth, async (req, reply) => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const to = timeParam(q, 'to', ctx.now());
    const from = await fromParam(ctx, q, device?.id ?? null, to - DAY);
    if (!(to > from)) throw new HttpError(400, 'to must be later than from.');
    const bucket = bucketParam(q, from, to);
    const points = await series(ctx, { deviceId: device?.id ?? NO_DEVICE, from, to, bucket, tz });
    const csv = toCsv(
      ['bucket_start', 'bucket', 'money', 'tokens', 'fish', 'sold', 'fishing_sec', 'active_sec', 'idle_sec', 'sales', 'samples'],
      points.map((p) => [
        isoTime(p.t),
        bucket,
        p.money,
        p.tokens,
        p.fish,
        p.sold,
        p.fishingSec,
        p.activeSec,
        p.idleSec,
        p.sales,
        p.samples,
      ]),
    );
    return sendCsv(reply, 'series', ctx.now(), csv);
  });

  app.get('/api/export/sessions.csv', auth, async (req, reply) => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const { tokenRate } = await ctx.settings.get(userId);
    const { items } = await querySessions(ctx, device?.id ?? NO_DEVICE, q, tokenRate, 50_000, 0);
    const csv = toCsv(
      [
        'session_id',
        'status',
        'started_at',
        'ended_at',
        'duration_sec',
        'active_sec',
        'idle_sec',
        'money',
        'tokens',
        'fish',
        'sold',
        'island_switches',
        'money_per_hour',
        'tokens_per_hour',
        'fish_per_hour',
        'end_reason',
      ],
      items.map((s) => [
        s.id,
        s.status,
        isoTime(s.startedAt),
        s.endedAt === null ? '' : isoTime(s.endedAt),
        s.durationSec,
        s.activeSec,
        s.idleSec,
        s.money,
        s.tokens,
        s.fish,
        s.sold,
        s.islandSwitches,
        s.moneyPerHour,
        s.tokensPerHour,
        s.fishPerHour,
        s.endReason,
      ]),
      [0, 15],
    );
    return sendCsv(reply, 'sessions', ctx.now(), csv);
  });

  app.get('/api/export/activity.csv', auth, async (req, reply) => {
    const q = req.query as Query;
    const device = await resolveDevice(ctx, authOf(req).userId, q.deviceId);
    const rows = device ? (await queryActivity(ctx, device.id, { ...q, before: undefined }, 100_000)).rows : [];
    const csv = toCsv(
      ['time', 'kind', 'level', 'source', 'text'],
      rows.map((r) => [isoTime(Number(r.ts)), r.kind, r.level, r.source, r.text]),
      [1, 4],
    );
    return sendCsv(reply, 'activity', ctx.now(), csv);
  });

  app.get('/api/export/daily.csv', auth, async (req, reply) => {
    const q = req.query as Query;
    const userId = authOf(req).userId;
    const device = await resolveDevice(ctx, userId, q.deviceId);
    const tz = await ctx.settings.timezoneFor(userId, q.tz);
    const id = device?.id ?? NO_DEVICE;
    const to = timeParam(q, 'to', ctx.now() + 1);
    // Without a start: everything since the first stored data.
    const from = timeParam(q, 'from', null) ?? (await firstDataAt(ctx, id)) ?? to - DAY;
    if (!(to > from)) throw new HttpError(400, 'to must be later than from.');
    const points = await series(ctx, { deviceId: id, from, to, bucket: 'day', tz });
    const started = await ctx.db.rows<{ started_at: number }>(
      'SELECT started_at FROM fishing_sessions WHERE device_id = $1 AND started_at >= $2 AND started_at < $3',
      [id, from, to],
    );
    // Sessions per day: each session counts for the day it started in.
    const starts = points.map((p) => p.t);
    const sessionsPerDay = new Array<number>(points.length).fill(0);
    for (const s of started) {
      let i = starts.length - 1;
      while (i > 0 && starts[i]! > Number(s.started_at)) i--;
      if (i >= 0) sessionsPerDay[i]!++;
    }
    const csv = toCsv(
      ['date', 'day_start', 'money', 'tokens', 'fish', 'sold', 'fishing_sec', 'active_sec', 'idle_sec', 'sales', 'sessions'],
      points.map((p, i) => [
        localDate(p.t, tz),
        isoTime(p.t),
        p.money,
        p.tokens,
        p.fish,
        p.sold,
        p.fishingSec,
        p.activeSec,
        p.idleSec,
        p.sales,
        sessionsPerDay[i],
      ]),
    );
    return sendCsv(reply, 'daily', ctx.now(), csv);
  });
}
