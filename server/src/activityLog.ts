// Row mapping for activity and chat lines, and the activity lines the backend writes itself.

import type { Ctx } from './context.js';
import type { Queryable } from './db.js';
import type { ActivityItem, ActivityLevel, ChatItem, ChatKind, ChatSpan } from '../../shared/api-types.js';

export interface ActivityRow {
  id: number | string;
  device_id: string;
  ts: number;
  kind: string;
  level: string;
  text: string;
  extra: Record<string, unknown> | null;
  source: string;
}

export const ACTIVITY_COLUMNS = 'id, device_id, ts, kind, level, text, extra, source';

export function activityFromRow(r: ActivityRow): ActivityItem {
  return {
    id: String(r.id),
    deviceId: r.device_id,
    ts: Number(r.ts),
    kind: r.kind,
    level: r.level as ActivityLevel,
    text: r.text,
    extra: r.extra ?? null,
    source: r.source === 'server' ? 'server' : 'mod',
  };
}

export interface ChatRow {
  id: number | string;
  device_id: string;
  ts: number;
  kind: string;
  sender: string | null;
  text: string;
  spans: ChatSpan[] | null;
}

export const CHAT_COLUMNS = 'id, device_id, ts, kind, sender, text, spans';

export function chatFromRow(r: ChatRow): ChatItem {
  return {
    id: String(r.id),
    deviceId: r.device_id,
    ts: Number(r.ts),
    kind: r.kind as ChatKind,
    sender: r.sender,
    text: r.text,
    spans: r.spans ?? null,
  };
}

export interface DeviceRef {
  id: string;
  userId: string;
  name: string;
}

export interface ServerLine {
  /** Unique per device; a second write with the same uid stores nothing. */
  uid: string;
  kind: string;
  level: ActivityLevel;
  text: string;
  extra?: Record<string, unknown> | null;
  ts?: number;
}

/** Stores one backend-made activity line. Returns null when that uid was stored before. */
export async function insertServerActivity(
  q: Queryable,
  deviceId: string,
  line: ServerLine,
  now: number,
): Promise<ActivityItem | null> {
  const res = await q.query<ActivityRow>(
    `INSERT INTO activity (device_id, uid, seq, ts, kind, level, text, extra, source)
     VALUES ($1, $2, NULL, $3, $4, $5, $6, $7::jsonb, 'server')
     ON CONFLICT (device_id, uid) DO NOTHING
     RETURNING ${ACTIVITY_COLUMNS}`,
    [
      deviceId,
      line.uid,
      line.ts ?? now,
      line.kind,
      line.level,
      line.text.slice(0, 500),
      line.extra ? JSON.stringify(line.extra) : null,
    ],
  );
  return res.rows[0] ? activityFromRow(res.rows[0]) : null;
}

/** Pushes new activity lines to the dashboards and offers them to the notifier. */
export function publishActivity(ctx: Ctx, device: DeviceRef, items: ActivityItem[], notify = true): void {
  if (items.length === 0) return;
  ctx.dash.broadcast(device.userId, { t: 'activity', deviceId: device.id, items });
  if (notify) {
    for (const item of items) void ctx.notifier.onActivity(device.userId, device.name, item);
  }
}

/** Stores a backend-made line, then publishes it. Returns the stored line (null for a repeat). */
export async function writeServerActivity(
  ctx: Ctx,
  device: DeviceRef,
  line: ServerLine,
  notify = true,
): Promise<ActivityItem | null> {
  const item = await insertServerActivity(ctx.db.pool, device.id, line, ctx.now());
  if (item) publishActivity(ctx, device, [item], notify);
  return item;
}
