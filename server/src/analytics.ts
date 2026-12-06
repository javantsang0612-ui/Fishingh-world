// Historical figures. Every one of them is a SUM over the differences stored with the samples
// (money, tokens, fish, sold, fishing time) or with the session events (active and idle time).
//
// Bucket boundaries follow a time zone: PostgreSQL converts each time to the zone's wall clock,
// truncates there and converts back, so days, weeks and months start at local midnight, also
// across daylight-saving changes.

import type { Ctx } from './context.js';
import { dec, HttpError, num } from './util.js';
import {
  SERIES_BUCKETS,
  type PeriodTotals,
  type SeriesBucket,
  type SeriesPoint,
  type Totals,
} from '../../shared/api-types.js';

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/** Nominal length of each bucket. */
export const BUCKET_MS: Record<SeriesBucket, number> = {
  minute: MINUTE,
  '5min': 5 * MINUTE,
  '15min': 15 * MINUTE,
  hour: HOUR,
  day: DAY,
  week: 7 * DAY,
  month: 30 * DAY,
};

export const MAX_POINTS = 5000;

/** `expr` (a timestamptz) as milliseconds. */
function ms(expr: string): string {
  return `round(extract(epoch from ${expr}) * 1000)::bigint`;
}

/**
 * SQL for the start (ms) of the bucket that contains the time in `col` (ms), in the zone `tz`
 * (a parameter reference such as "$5").
 */
export function bucketSql(col: string, bucket: SeriesBucket, tz: string): string {
  const local = `(to_timestamp(${col} / 1000.0) AT TIME ZONE ${tz})`;
  switch (bucket) {
    case 'minute':
    case '5min':
    case '15min':
    case 'hour':
      // Position inside the bucket by the local wall clock, subtracted from the real time:
      // each real hour stays its own bucket, also when clocks are set back.
      return `(${col} - mod(${ms(local)}, ${BUCKET_MS[bucket]}::bigint))`;
    case 'day':
    case 'week':
    case 'month':
      return ms(`(date_trunc('${bucket}', ${local}) AT TIME ZONE ${tz})`);
  }
}

/** The smallest bucket that gives at most 200 points. */
export function pickBucket(from: number, to: number): SeriesBucket {
  const span = Math.max(1, to - from);
  for (const b of SERIES_BUCKETS) {
    if (span / BUCKET_MS[b] <= 200) return b;
  }
  return 'month';
}

export function emptyTotals(): Totals {
  return { money: '0', tokens: '0', fish: 0, sold: 0, fishingSec: 0, sales: 0 };
}

/** Sums of the sample differences of a device in [from, to). Null bounds are open. */
export async function sumRange(ctx: Ctx, deviceId: string, from: number | null, to: number | null): Promise<Totals> {
  const where = ['device_id = $1'];
  const params: unknown[] = [deviceId];
  if (from !== null) {
    params.push(from);
    where.push(`ts >= $${params.length}`);
  }
  if (to !== null) {
    params.push(to);
    where.push(`ts < $${params.length}`);
  }
  const r = await ctx.db.one(
    `SELECT COALESCE(SUM(d_money), 0) AS money, COALESCE(SUM(d_tokens), 0) AS tokens,
            COALESCE(SUM(d_fish), 0) AS fish, COALESCE(SUM(d_sold), 0) AS sold,
            COALESCE(SUM(d_fishing_sec), 0) AS fishing_sec,
            COUNT(*) FILTER (WHERE d_sold > 0) AS sales
       FROM samples WHERE ${where.join(' AND ')}`,
    params,
  );
  return {
    money: dec(r!.money),
    tokens: dec(r!.tokens),
    fish: num(r!.fish),
    sold: num(r!.sold),
    fishingSec: num(r!.fishing_sec),
    sales: num(r!.sales),
  };
}

export async function periodTotals(ctx: Ctx, deviceId: string, from: number, to: number): Promise<PeriodTotals> {
  return { ...(await sumRange(ctx, deviceId, from, to)), from, to };
}

export interface SeriesQuery {
  deviceId: string;
  from: number;
  to: number;
  bucket: SeriesBucket;
  tz: string;
  /** Only the samples and session events of this fishing session. */
  sessionId?: string;
}

/** One point per bucket that overlaps [from, to), oldest first, empty buckets included. */
export async function series(ctx: Ctx, q: SeriesQuery): Promise<SeriesPoint[]> {
  if (!(q.to > q.from)) throw new HttpError(400, 'to must be later than from.');
  if ((q.to - q.from) / BUCKET_MS[q.bucket] > MAX_POINTS) {
    throw new HttpError(400, 'That range has too many points for this bucket. Choose a larger bucket or a shorter range.');
  }
  // Half a bucket per step, and the range's last moment: no bucket is skipped, not even a day
  // shortened by a clock change or one the range ends partway through.
  const step = Math.max(1, Math.floor(BUCKET_MS[q.bucket] / 2));
  const params: unknown[] = [q.deviceId, q.from, q.to, step, q.tz];
  let sessionFilter = '';
  if (q.sessionId !== undefined) {
    params.push(q.sessionId);
    sessionFilter = ` AND session_id = $${params.length}`;
  }
  const rows = await ctx.db.rows(
    `WITH grid AS (
       SELECT DISTINCT ${bucketSql('g', q.bucket, '$5')} AS b
         FROM (SELECT generate_series($2::bigint, $3::bigint - 1, $4::bigint) AS g
               UNION ALL SELECT $3::bigint - 1) AS steps
     ),
     s AS (
       SELECT ${bucketSql('ts', q.bucket, '$5')} AS b,
              SUM(d_money) AS money, SUM(d_tokens) AS tokens, SUM(d_fish) AS fish, SUM(d_sold) AS sold,
              SUM(d_fishing_sec) AS fishing_sec,
              COUNT(*) FILTER (WHERE d_sold > 0) AS sales, COUNT(*) AS samples
         FROM samples
        WHERE device_id = $1 AND ts >= $2 AND ts < $3${sessionFilter}
        GROUP BY 1
     ),
     t AS (
       SELECT ${bucketSql('ts', q.bucket, '$5')} AS b,
              SUM(d_active_sec) AS active_sec, SUM(d_idle_sec) AS idle_sec
         FROM session_ticks
        WHERE device_id = $1 AND ts >= $2 AND ts < $3${sessionFilter}
        GROUP BY 1
     )
     SELECT grid.b, s.money, s.tokens, s.fish, s.sold, s.fishing_sec, s.sales, s.samples,
            t.active_sec, t.idle_sec
       FROM grid LEFT JOIN s USING (b) LEFT JOIN t USING (b)
      ORDER BY grid.b`,
    params,
  );
  return rows.map((r) => ({
    t: Number(r.b),
    money: dec(r.money),
    tokens: dec(r.tokens),
    fish: num(r.fish),
    sold: num(r.sold),
    fishingSec: num(r.fishing_sec),
    activeSec: num(r.active_sec),
    idleSec: num(r.idle_sec),
    sales: num(r.sales),
    samples: num(r.samples),
  }));
}

export interface Boundaries {
  today: number;
  yesterday: number;
  week: number;
  lastWeek: number;
  month: number;
  lastMonth: number;
  days30: number;
  weeks12: number;
  months12: number;
}

/** Starts of the calendar periods around `now` in the zone `tz` (weeks start on Monday). */
export async function boundaries(ctx: Ctx, now: number, tz: string): Promise<Boundaries> {
  const at = (expr: string) => ms(`((${expr}) AT TIME ZONE $2)`);
  const r = await ctx.db.one(
    `WITH n AS (SELECT (to_timestamp($1::bigint / 1000.0) AT TIME ZONE $2) AS loc)
     SELECT ${at(`date_trunc('day', loc)`)} AS today,
            ${at(`date_trunc('day', loc) - interval '1 day'`)} AS yesterday,
            ${at(`date_trunc('week', loc)`)} AS week,
            ${at(`date_trunc('week', loc) - interval '7 days'`)} AS last_week,
            ${at(`date_trunc('month', loc)`)} AS month,
            ${at(`date_trunc('month', loc) - interval '1 month'`)} AS last_month,
            ${at(`date_trunc('day', loc) - interval '29 days'`)} AS days30,
            ${at(`date_trunc('week', loc) - interval '77 days'`)} AS weeks12,
            ${at(`date_trunc('month', loc) - interval '11 months'`)} AS months12
       FROM n`,
    [now, tz],
  );
  return {
    today: Number(r!.today),
    yesterday: Number(r!.yesterday),
    week: Number(r!.week),
    lastWeek: Number(r!.last_week),
    month: Number(r!.month),
    lastMonth: Number(r!.last_month),
    days30: Number(r!.days30),
    weeks12: Number(r!.weeks12),
    months12: Number(r!.months12),
  };
}

/** Start of the local day that contains `now`. */
export async function startOfToday(ctx: Ctx, now: number, tz: string): Promise<number> {
  const r = await ctx.db.one(
    `SELECT ${ms(`(date_trunc('day', to_timestamp($1::bigint / 1000.0) AT TIME ZONE $2) AT TIME ZONE $2)`)} AS today`,
    [now, tz],
  );
  return Number(r!.today);
}

export interface SummaryNumbers {
  totals: Totals;
  perFishingHour: { money: string; tokens: string; fish: string } | null;
  perFishingMinute: { money: string; tokens: string; fish: string } | null;
  perWallHour: { money: string; tokens: string; fish: string };
  sessions: number;
  avgPerSession: { money: string; tokens: string; fish: string; sold: string; durationSec: string } | null;
  activeSec: number;
  idleSec: number;
  islandSwitches: number;
  bestHour: { t: number; money: string; tokens: string; fish: number } | null;
}

export async function summary(
  ctx: Ctx,
  deviceId: string,
  from: number,
  to: number,
  tz: string,
  tokenRate: string,
): Promise<SummaryNumbers> {
  if (!(to > from)) throw new HttpError(400, 'to must be later than from.');
  const wallMs = Math.max(0, Math.min(to, ctx.now()) - from);
  const range = [deviceId, from, to];

  const [sums, ticks, sess, best] = await Promise.all([
    ctx.db.one(
      `WITH x AS (
         SELECT COALESCE(SUM(d_money), 0) AS money, COALESCE(SUM(d_tokens), 0) AS tokens,
                COALESCE(SUM(d_fish), 0) AS fish, COALESCE(SUM(d_sold), 0) AS sold,
                COALESCE(SUM(d_fishing_sec), 0) AS fs, COUNT(*) FILTER (WHERE d_sold > 0) AS sales
           FROM samples WHERE device_id = $1 AND ts >= $2 AND ts < $3
       )
       SELECT x.*,
              CASE WHEN fs > 0 THEN round(money * 3600 / fs, 4) END AS money_fh,
              CASE WHEN fs > 0 THEN round(tokens * 3600 / fs, 4) END AS tokens_fh,
              CASE WHEN fs > 0 THEN round(fish * 3600 / fs, 4) END AS fish_fh,
              CASE WHEN fs > 0 THEN round(money * 60 / fs, 4) END AS money_fm,
              CASE WHEN fs > 0 THEN round(tokens * 60 / fs, 4) END AS tokens_fm,
              CASE WHEN fs > 0 THEN round(fish * 60 / fs, 4) END AS fish_fm,
              CASE WHEN $4::numeric > 0 THEN round(money * 3600000 / $4::numeric, 4) ELSE 0 END AS money_wh,
              CASE WHEN $4::numeric > 0 THEN round(tokens * 3600000 / $4::numeric, 4) ELSE 0 END AS tokens_wh,
              CASE WHEN $4::numeric > 0 THEN round(fish * 3600000 / $4::numeric, 4) ELSE 0 END AS fish_wh
         FROM x`,
      [...range, wallMs],
    ),
    ctx.db.one(
      `SELECT COALESCE(SUM(d_active_sec), 0) AS active_sec, COALESCE(SUM(d_idle_sec), 0) AS idle_sec,
              COALESCE(SUM(d_island_switches), 0) AS switches
         FROM session_ticks WHERE device_id = $1 AND ts >= $2 AND ts < $3`,
      range,
    ),
    ctx.db.one(
      `SELECT COUNT(*) AS n, round(AVG(money), 4) AS money, round(AVG(tokens), 4) AS tokens,
              round(AVG(fish), 4) AS fish, round(AVG(sold), 4) AS sold, round(AVG(duration_sec), 2) AS duration_sec
         FROM fishing_sessions WHERE device_id = $1 AND started_at >= $2 AND started_at < $3`,
      range,
    ),
    ctx.db.one(
      `SELECT ${bucketSql('ts', 'hour', '$4')} AS b,
              SUM(d_money) AS money, SUM(d_tokens) AS tokens, SUM(d_fish) AS fish
         FROM samples WHERE device_id = $1 AND ts >= $2 AND ts < $3
        GROUP BY 1
       HAVING SUM(d_money) > 0 OR SUM(d_tokens) > 0 OR SUM(d_fish) > 0
        ORDER BY SUM(d_money) + SUM(d_tokens) * $5::numeric DESC, SUM(d_fish) DESC, 1 ASC
        LIMIT 1`,
      [...range, tz, tokenRate],
    ),
  ]);

  const s = sums!;
  const hasFishing = num(s.fs) > 0;
  const sessions = num(sess!.n);
  return {
    totals: {
      money: dec(s.money),
      tokens: dec(s.tokens),
      fish: num(s.fish),
      sold: num(s.sold),
      fishingSec: num(s.fs),
      sales: num(s.sales),
    },
    perFishingHour: hasFishing ? { money: dec(s.money_fh), tokens: dec(s.tokens_fh), fish: dec(s.fish_fh) } : null,
    perFishingMinute: hasFishing ? { money: dec(s.money_fm), tokens: dec(s.tokens_fm), fish: dec(s.fish_fm) } : null,
    perWallHour: { money: dec(s.money_wh), tokens: dec(s.tokens_wh), fish: dec(s.fish_wh) },
    sessions,
    avgPerSession:
      sessions > 0
        ? {
            money: dec(sess!.money),
            tokens: dec(sess!.tokens),
            fish: dec(sess!.fish),
            sold: dec(sess!.sold),
            durationSec: dec(sess!.duration_sec),
          }
        : null,
    activeSec: num(ticks!.active_sec),
    idleSec: num(ticks!.idle_sec),
    islandSwitches: num(ticks!.switches),
    bestHour: best ? { t: Number(best.b), money: dec(best.money), tokens: dec(best.tokens), fish: num(best.fish) } : null,
  };
}

/** The time of the device's first stored sample or session event, or null without data. */
export async function firstDataAt(ctx: Ctx, deviceId: string): Promise<number | null> {
  const r = await ctx.db.one(
    `SELECT LEAST((SELECT MIN(ts) FROM samples WHERE device_id = $1),
                  (SELECT MIN(ts) FROM session_ticks WHERE device_id = $1)) AS first`,
    [deviceId],
  );
  return r?.first === null || r?.first === undefined ? null : Number(r.first);
}
