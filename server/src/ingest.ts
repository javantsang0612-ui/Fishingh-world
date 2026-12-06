// Storing an `events` frame from the mod. PROTOCOL.md sections 2.1 and 6.
//
// Rules
// - The whole frame is stored in one transaction. The caller sends the ack only after it returned.
// - Every table has the event uid unique per device and inserts with ON CONFLICT DO NOTHING, so a
//   frame that arrives twice (resend after a lost ack) stores nothing twice.
// - An event that does not fit the protocol is logged and skipped, and still acknowledged:
//   sending it again would not make it valid.

import type pg from 'pg';
import { z } from 'zod';
import type { Ctx } from './context.js';
import {
  ACTIVITY_COLUMNS,
  activityFromRow,
  CHAT_COLUMNS,
  chatFromRow,
  insertServerActivity,
  publishActivity,
  type ActivityRow,
  type ChatRow,
  type DeviceRef,
} from './activityLog.js';
import { dec, DECIMAL_RE } from './util.js';
import type { ActivityItem, ChatItem } from '../../shared/api-types.js';

/** More than the protocol's 100, so a slightly larger frame is stored rather than resent forever. */
const MAX_EVENTS_PER_FRAME = 1000;
/** An event time further ahead than this is replaced by the arrival time. */
const MAX_CLOCK_AHEAD_MS = 10 * 60_000;

const counter = z.number().int().min(0).max(Number.MAX_SAFE_INTEGER);
const decimal = z.union([
  z.string().regex(DECIMAL_RE),
  // The protocol says strings. A whole number that JSON can carry exactly is taken as well.
  z
    .number()
    .int()
    .min(0)
    .max(Number.MAX_SAFE_INTEGER)
    .transform((n) => String(n)),
]);
const millis = z.number().min(0).max(1e15).transform(Math.trunc);

const baseEvent = z.looseObject({
  id: z.string().min(1).max(128),
  seq: counter,
  ts: z.number(),
  type: z.string().min(1).max(32),
  data: z.record(z.string(), z.unknown()),
});

const sampleData = z.looseObject({
  trackerId: z.string().min(1).max(80),
  money: decimal,
  tokens: decimal,
  fish: counter,
  sold: counter,
  fishingSec: counter,
  sessionId: z.string().min(1).max(80).nullish(),
  status: z.string().max(32).nullish(),
  island: z.string().max(100).nullish(),
  invUsed: z.number().int().min(0).max(100_000).nullish(),
  invTotal: z.number().int().min(0).max(100_000).nullish(),
});

const sessionData = z.looseObject({
  sessionId: z.string().min(1).max(80),
  startedAt: millis,
  endedAt: millis.nullish(),
  durationSec: counter,
  activeSec: counter,
  idleSec: counter,
  money: decimal,
  tokens: decimal,
  fish: counter,
  sold: counter,
  islandSwitches: counter,
  endReason: z.string().max(500).nullish(),
});

const activityData = z.looseObject({
  kind: z.string().regex(/^[a-z0-9_]{1,40}$/),
  level: z.enum(['info', 'warn', 'error']),
  text: z.string().min(1).max(4000),
  extra: z.record(z.string(), z.unknown()).nullish(),
});

const span = z.object({
  text: z.string().max(2000),
  color: z
    .string()
    .regex(/^#[0-9a-fA-F]{6}$/)
    .optional(),
  bold: z.boolean().optional(),
  italic: z.boolean().optional(),
  underlined: z.boolean().optional(),
  strikethrough: z.boolean().optional(),
  obfuscated: z.boolean().optional(),
});

const chatData = z.looseObject({
  kind: z.enum(['player', 'system', 'mod']),
  sender: z.string().max(64).nullish(),
  text: z.string().max(8000),
  spans: z.unknown().optional(),
});
const spansSchema = z.array(span).max(200);

interface Base {
  uid: string;
  installId: string;
  seq: number;
  ts: number;
}

export interface IngestResult {
  /** The highest seq of the frame: what the ack carries. Null for a frame without a usable seq. */
  ackSeq: number | null;
  received: number;
  skipped: number;
  newSamples: number;
  newSessionEvents: number;
  newActivity: ActivityItem[];
  newChat: ChatItem[];
}

/** The installation part of an event id "<installId>:<seq>". */
function installOf(uid: string): string {
  const i = uid.lastIndexOf(':');
  return i > 0 ? uid.slice(0, i) : '';
}

async function storeSample(
  c: pg.PoolClient,
  deviceId: string,
  b: Base,
  d: z.infer<typeof sampleData>,
  now: number,
): Promise<{ stored: boolean; warning: string | null }> {
  const inserted = await c.query<{ id: number }>(
    `INSERT INTO samples (device_id, uid, install_id, seq, ts, received_at, tracker_id, session_id,
                          money, tokens, fish, sold, fishing_sec, status, island, inv_used, inv_total)
     VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9::numeric, $10::numeric, $11, $12, $13, $14, $15, $16, $17)
     ON CONFLICT (device_id, uid) DO NOTHING
     RETURNING id`,
    [
      deviceId,
      b.uid,
      b.installId,
      b.seq,
      b.ts,
      now,
      d.trackerId,
      d.sessionId ?? null,
      d.money,
      d.tokens,
      d.fish,
      d.sold,
      d.fishingSec,
      d.status ?? null,
      d.island ?? null,
      d.invUsed ?? null,
      d.invTotal ?? null,
    ],
  );
  const row = inserted.rows[0];
  if (!row) return { stored: false, warning: null };

  // The neighbours in the same stream: same device, tracker and installation, ordered by seq.
  const stream = [deviceId, d.trackerId, b.installId, b.seq];
  const prev = await c.query<{ id: number }>(
    `SELECT id FROM samples
      WHERE device_id = $1 AND tracker_id = $2 AND install_id = $3 AND seq < $4
      ORDER BY seq DESC LIMIT 1`,
    stream,
  );
  const next = await c.query<{ id: number }>(
    `SELECT id FROM samples
      WHERE device_id = $1 AND tracker_id = $2 AND install_id = $3 AND seq > $4
      ORDER BY seq ASC LIMIT 1`,
    stream,
  );

  // Differences are computed by PostgreSQL in NUMERIC, never in floating point.
  const DIFF = `
    UPDATE samples s
       SET d_money = GREATEST(s.money - p.money, 0),
           d_tokens = GREATEST(s.tokens - p.tokens, 0),
           d_fish = GREATEST(s.fish - p.fish, 0),
           d_sold = GREATEST(s.sold - p.sold, 0),
           d_fishing_sec = GREATEST(s.fishing_sec - p.fishing_sec, 0)
      FROM samples p
     WHERE s.id = $1 AND p.id = $2
 RETURNING (s.money < p.money) AS money_down, p.money AS money_before, s.money AS money_now,
           (s.tokens < p.tokens) AS tokens_down, p.tokens AS tokens_before, s.tokens AS tokens_now,
           (s.fish < p.fish) AS fish_down, p.fish AS fish_before, s.fish AS fish_now,
           (s.sold < p.sold) AS sold_down, p.sold AS sold_before, s.sold AS sold_now,
           (s.fishing_sec < p.fishing_sec) AS sec_down, p.fishing_sec AS sec_before, s.fishing_sec AS sec_now`;

  let warning: string | null = null;
  // Without a previous sample this is the first of its tracker: the differences stay zero,
  // because a starting balance is not earnings.
  if (prev.rows[0]) {
    const r = (await c.query(DIFF, [row.id, prev.rows[0].id])).rows[0];
    if (r) {
      const drops: string[] = [];
      if (r.money_down) drops.push(`money ${dec(r.money_before)} -> ${dec(r.money_now)}`);
      if (r.tokens_down) drops.push(`tokens ${dec(r.tokens_before)} -> ${dec(r.tokens_now)}`);
      if (r.fish_down) drops.push(`fish ${r.fish_before} -> ${r.fish_now}`);
      if (r.sold_down) drops.push(`sold ${r.sold_before} -> ${r.sold_now}`);
      if (r.sec_down) drops.push(`fishing time ${r.sec_before} s -> ${r.sec_now} s`);
      if (drops.length > 0) {
        warning = `A lifetime counter went down within one tracker (${drops.join(', ')}). Nothing was counted for it.`;
      }
    }
  }
  // A sample that arrived late sits between two stored ones: the later one now refers to it.
  if (next.rows[0]) await c.query(DIFF, [next.rows[0].id, row.id]);
  return { stored: true, warning };
}

async function storeSessionEvent(
  c: pg.PoolClient,
  deviceId: string,
  b: Base,
  d: z.infer<typeof sessionData>,
): Promise<boolean> {
  const tick = await c.query<{ id: number }>(
    `INSERT INTO session_ticks (device_id, uid, seq, ts, session_id)
     VALUES ($1, $2, $3, $4, $5)
     ON CONFLICT (device_id, uid) DO NOTHING
     RETURNING id`,
    [deviceId, b.uid, b.seq, b.ts, d.sessionId],
  );
  const tickId = tick.rows[0]?.id;
  if (tickId === undefined) return false;

  const cur = (
    await c.query<{ seq: number; duration_sec: number; active_sec: number; idle_sec: number; island_switches: number }>(
      `SELECT seq, duration_sec, active_sec, idle_sec, island_switches
         FROM fishing_sessions WHERE device_id = $1 AND session_id = $2 FOR UPDATE`,
      [deviceId, d.sessionId],
    )
  ).rows[0];

  const values = [
    deviceId,
    d.sessionId,
    b.seq,
    d.startedAt,
    d.endedAt ?? null,
    d.durationSec,
    d.activeSec,
    d.idleSec,
    d.money,
    d.tokens,
    d.fish,
    d.sold,
    d.islandSwitches,
    d.endReason ?? null,
    b.ts,
  ];
  let delta = { duration: 0, active: 0, idle: 0, switches: 0 };
  if (!cur) {
    await c.query(
      `INSERT INTO fishing_sessions (device_id, session_id, seq, started_at, ended_at, duration_sec, active_sec,
                                     idle_sec, money, tokens, fish, sold, island_switches, end_reason, updated_at)
       VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9::numeric, $10::numeric, $11, $12, $13, $14, $15)`,
      values,
    );
    // A session's own counters start at zero, so everything in its first event belongs to it.
    delta = { duration: d.durationSec, active: d.activeSec, idle: d.idleSec, switches: d.islandSwitches };
  } else if (b.seq > cur.seq) {
    // The event with the highest seq wins.
    await c.query(
      `UPDATE fishing_sessions
          SET seq = $3, started_at = $4, ended_at = $5, duration_sec = $6, active_sec = $7, idle_sec = $8,
              money = $9::numeric, tokens = $10::numeric, fish = $11, sold = $12, island_switches = $13,
              end_reason = $14, updated_at = $15
        WHERE device_id = $1 AND session_id = $2`,
      values,
    );
    delta = {
      duration: Math.max(0, d.durationSec - cur.duration_sec),
      active: Math.max(0, d.activeSec - cur.active_sec),
      idle: Math.max(0, d.idleSec - cur.idle_sec),
      switches: Math.max(0, d.islandSwitches - cur.island_switches),
    };
  }
  // An older event than the stored one changes nothing and adds nothing.
  if (delta.duration || delta.active || delta.idle || delta.switches) {
    await c.query(
      `UPDATE session_ticks
          SET d_duration_sec = $2, d_active_sec = $3, d_idle_sec = $4, d_island_switches = $5
        WHERE id = $1`,
      [tickId, delta.duration, delta.active, delta.idle, delta.switches],
    );
  }
  return true;
}

/**
 * Validates and stores one frame of events for a device, then publishes what was new.
 * Throws when the transaction fails: then nothing was stored and no ack must be sent.
 */
export async function ingestFrame(ctx: Ctx, device: DeviceRef, rawEvents: unknown[]): Promise<IngestResult> {
  const now = ctx.now();
  const result: IngestResult = {
    ackSeq: null,
    received: rawEvents.length,
    skipped: 0,
    newSamples: 0,
    newSessionEvents: 0,
    newActivity: [],
    newChat: [],
  };

  const samples: { b: Base; d: z.infer<typeof sampleData> }[] = [];
  const sessions: { b: Base; d: z.infer<typeof sessionData> }[] = [];
  const activity: { b: Base; d: z.infer<typeof activityData> }[] = [];
  const chat: { b: Base; d: z.infer<typeof chatData>; spans: unknown[] | null }[] = [];

  const skip = (why: string, type?: string) => {
    result.skipped++;
    ctx.log.warn({ deviceId: device.id, type, why }, 'Event skipped');
  };

  for (const raw of rawEvents.slice(0, MAX_EVENTS_PER_FRAME)) {
    // Even an event we cannot use moves the ack forward, when it has a seq.
    const rawSeq = (raw as { seq?: unknown } | null)?.seq;
    if (typeof rawSeq === 'number' && Number.isSafeInteger(rawSeq) && rawSeq >= 0) {
      result.ackSeq = result.ackSeq === null ? rawSeq : Math.max(result.ackSeq, rawSeq);
    }
    const base = baseEvent.safeParse(raw);
    if (!base.success) {
      skip('wrong shape');
      continue;
    }
    const e = base.data;
    let ts = Math.trunc(e.ts);
    if (!Number.isFinite(ts) || ts <= 0 || ts > now + MAX_CLOCK_AHEAD_MS) ts = now;
    const b: Base = { uid: e.id, installId: installOf(e.id), seq: e.seq, ts };
    switch (e.type) {
      case 'sample': {
        const d = sampleData.safeParse(e.data);
        if (d.success) samples.push({ b, d: d.data });
        else skip(`sample: ${d.error.issues[0]?.path.join('.')}`, e.type);
        break;
      }
      case 'session': {
        const d = sessionData.safeParse(e.data);
        if (d.success) sessions.push({ b, d: d.data });
        else skip(`session: ${d.error.issues[0]?.path.join('.')}`, e.type);
        break;
      }
      case 'activity': {
        const d = activityData.safeParse(e.data);
        if (d.success) activity.push({ b, d: d.data });
        else skip(`activity: ${d.error.issues[0]?.path.join('.')}`, e.type);
        break;
      }
      case 'chat': {
        const d = chatData.safeParse(e.data);
        if (d.success) {
          // Formatting that does not fit is dropped; the plain text is kept.
          const spans = spansSchema.safeParse(d.data.spans);
          chat.push({ b, d: d.data, spans: spans.success ? spans.data : null });
        } else skip(`chat: ${d.error.issues[0]?.path.join('.')}`, e.type);
        break;
      }
      default:
        // Unknown event types are ignored, never fatal.
        ctx.log.info({ deviceId: device.id, type: e.type }, 'Unknown event type ignored');
        result.skipped++;
    }
  }
  if (rawEvents.length > MAX_EVENTS_PER_FRAME) {
    ctx.log.warn({ deviceId: device.id, count: rawEvents.length }, 'Events frame is too large; the rest was dropped');
  }

  const bySeq = <T extends { b: Base }>(a: T, z2: T) => a.b.seq - z2.b.seq;
  samples.sort(bySeq);
  sessions.sort(bySeq);

  await ctx.db.tx(async (c) => {
    // One frame at a time per device, also if a second backend process should ever run.
    await c.query('SELECT pg_advisory_xact_lock(hashtext($1))', [`ingest:${device.id}`]);

    for (const { b, d } of samples) {
      const res = await storeSample(c, device.id, b, d, now);
      if (!res.stored) continue;
      result.newSamples++;
      if (res.warning) {
        const item = await insertServerActivity(
          c,
          device.id,
          {
            uid: `srv:sample:${b.uid}`,
            kind: 'ambiguous_reading',
            level: 'warn',
            text: res.warning,
            ts: b.ts,
            extra: { sampleId: b.uid, trackerId: d.trackerId },
          },
          now,
        );
        if (item) result.newActivity.push(item);
      }
    }

    for (const { b, d } of sessions) {
      if (await storeSessionEvent(c, device.id, b, d)) result.newSessionEvents++;
    }

    if (activity.length > 0) {
      const res = await c.query<ActivityRow>(
        `INSERT INTO activity (device_id, uid, seq, ts, kind, level, text, extra, source)
         SELECT $1, u.uid, u.seq, u.ts, u.kind, u.level, u.text, u.extra::jsonb, 'mod'
           FROM unnest($2::text[], $3::bigint[], $4::bigint[], $5::text[], $6::text[], $7::text[], $8::text[])
                AS u(uid, seq, ts, kind, level, text, extra)
         ON CONFLICT (device_id, uid) DO NOTHING
         RETURNING ${ACTIVITY_COLUMNS}`,
        [
          device.id,
          activity.map((a) => a.b.uid),
          activity.map((a) => a.b.seq),
          activity.map((a) => a.b.ts),
          activity.map((a) => a.d.kind),
          activity.map((a) => a.d.level),
          activity.map((a) => a.d.text.slice(0, 500)),
          activity.map((a) => {
            if (!a.d.extra) return null;
            const json = JSON.stringify(a.d.extra);
            return json.length <= 4000 ? json : null;
          }),
        ],
      );
      result.newActivity.push(...res.rows.map(activityFromRow));
    }

    if (chat.length > 0) {
      const res = await c.query<ChatRow>(
        `INSERT INTO chat_messages (device_id, uid, seq, ts, kind, sender, text, spans)
         SELECT $1, u.uid, u.seq, u.ts, u.kind, u.sender, u.text, u.spans::jsonb
           FROM unnest($2::text[], $3::bigint[], $4::bigint[], $5::text[], $6::text[], $7::text[], $8::text[])
                AS u(uid, seq, ts, kind, sender, text, spans)
         ON CONFLICT (device_id, uid) DO NOTHING
         RETURNING ${CHAT_COLUMNS}`,
        [
          device.id,
          chat.map((m) => m.b.uid),
          chat.map((m) => m.b.seq),
          chat.map((m) => m.b.ts),
          chat.map((m) => m.d.kind),
          chat.map((m) => m.d.sender ?? null),
          chat.map((m) => m.d.text.slice(0, 2000)),
          chat.map((m) => (m.spans ? JSON.stringify(m.spans) : null)),
        ],
      );
      result.newChat.push(...res.rows.map(chatFromRow));
    }
  });

  // Committed. Everything below is news for the dashboards and must not fail the frame.
  try {
    const byTime = <T extends { ts: number; id: string }>(a: T, z2: T) => a.ts - z2.ts || Number(a.id) - Number(z2.id);
    result.newActivity.sort(byTime);
    result.newChat.sort(byTime);
    publishActivity(ctx, device, result.newActivity);
    if (result.newChat.length > 0) {
      ctx.dash.broadcast(device.userId, { t: 'chat', deviceId: device.id, items: result.newChat });
    }
    if (result.newSamples > 0 || result.newSessionEvents > 0) ctx.dash.scheduleTotals(device.userId, device.id);
  } catch (err) {
    ctx.log.error({ err, deviceId: device.id }, 'Could not publish new events');
  }
  return result;
}
