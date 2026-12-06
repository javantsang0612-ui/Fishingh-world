// The retention job: runs once at startup and then every hour.
//
// Deleted: screenshots, chat and activity older than their settings, expired login sessions and
// pairing codes. Samples and fishing sessions are kept forever.

import type { Ctx } from './context.js';
import { deleteExpiredPairingCodes } from './devices.js';
import { deleteScreenshotsBefore } from './screenshots.js';

const DAY = 86_400_000;

export interface RetentionResult {
  screenshots: number;
  chat: number;
  activity: number;
  sessions: number;
  pairingCodes: number;
}

export async function runRetention(ctx: Ctx): Promise<RetentionResult> {
  const now = ctx.now();
  const result: RetentionResult = { screenshots: 0, chat: 0, activity: 0, sessions: 0, pairingCodes: 0 };
  const users = await ctx.db.rows<{ id: string }>('SELECT id FROM users');
  for (const user of users) {
    const s = await ctx.settings.get(user.id);
    result.screenshots += await deleteScreenshotsBefore(ctx, user.id, now - s.screenshotRetentionDays * DAY);
    const chat = await ctx.db.query(
      `DELETE FROM chat_messages c USING devices d
        WHERE d.id = c.device_id AND d.user_id = $1 AND c.ts < $2`,
      [user.id, now - s.chatRetentionDays * DAY],
    );
    result.chat += chat.rowCount ?? 0;
    const activity = await ctx.db.query(
      `DELETE FROM activity a USING devices d
        WHERE d.id = a.device_id AND d.user_id = $1 AND a.ts < $2`,
      [user.id, now - s.activityRetentionDays * DAY],
    );
    result.activity += activity.rowCount ?? 0;
  }
  result.sessions = await ctx.auth.deleteExpiredSessions();
  result.pairingCodes = await deleteExpiredPairingCodes(ctx);
  return result;
}

/** Starts the job. Returns a function that stops it. */
export function scheduleRetention(ctx: Ctx): () => void {
  const run = () => {
    runRetention(ctx)
      .then((r) => {
        if (r.screenshots || r.chat || r.activity || r.sessions || r.pairingCodes) {
          ctx.log.info({ ...r }, 'Retention job deleted old data');
        }
      })
      .catch((err) => ctx.log.error({ err }, 'Retention job failed'));
  };
  const first = setTimeout(run, 1000);
  first.unref();
  const timer = setInterval(run, ctx.timings.retentionIntervalMs);
  timer.unref();
  return () => {
    clearTimeout(first);
    clearInterval(timer);
  };
}
