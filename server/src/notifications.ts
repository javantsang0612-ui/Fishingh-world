// Discord webhook notifications for activity lines.
//
// Posting happens after ingest, through a small queue with one worker. A failure is one log line:
// nothing here throws into the caller, and nothing is retried.

import type { Ctx } from './context.js';
import { HttpError, isoTime } from './util.js';
import { ACTIVITY_KINDS, type ActivityItem, type ActivityKind } from '../../shared/api-types.js';

const QUEUE_MAX = 20;
/** Lines older than this (buffered while the mod was offline) are history, not news. */
const STALE_MS = 10 * 60_000;

const COLORS: Record<string, number> = { info: 0x10b981, warn: 0xf59e0b, error: 0xef4444 };

interface Job {
  url: string;
  body: string;
  kind: string;
}

function isKnownKind(kind: string): kind is ActivityKind {
  return (ACTIVITY_KINDS as readonly string[]).includes(kind);
}

export class Notifier {
  private readonly queue: Job[] = [];
  private working = false;
  private stopped = false;
  /** When the last notification of a kind was accepted, per user. */
  private readonly lastSent = new Map<string, number>();

  constructor(private readonly ctx: Ctx) {}

  private payload(text: string, level: string, deviceName: string, ts: number): string {
    return JSON.stringify({
      username: 'World Autofish',
      allowed_mentions: { parse: [] },
      embeds: [
        {
          description: text.slice(0, 1800),
          color: COLORS[level] ?? COLORS.info,
          footer: { text: deviceName.slice(0, 100) },
          timestamp: isoTime(ts),
        },
      ],
    });
  }

  /**
   * Called for every new activity line. Decides by the settings and the cooldown whether the
   * line goes to Discord. Never throws.
   */
  async onActivity(userId: string, deviceName: string, item: ActivityItem): Promise<void> {
    try {
      if (this.stopped || !isKnownKind(item.kind)) return;
      const now = this.ctx.now();
      if (now - item.ts > STALE_MS) return;
      const settings = await this.ctx.settings.get(userId);
      const kind = settings.notifications.kinds[item.kind];
      if (!kind?.discord) return;
      const url = await this.ctx.settings.webhook(userId);
      if (!url) return;
      const key = `${userId}:${item.kind}`;
      const last = this.lastSent.get(key);
      if (last !== undefined && now - last < kind.cooldownSec * 1000) return;
      if (this.queue.length >= QUEUE_MAX) {
        this.ctx.log.warn({ kind: item.kind }, 'Discord queue is full; a notification was dropped');
        return;
      }
      this.lastSent.set(key, now);
      this.queue.push({ url, body: this.payload(item.text, item.level, deviceName, item.ts), kind: item.kind });
      void this.work();
    } catch (err) {
      this.ctx.log.error({ err }, 'Could not queue a Discord notification');
    }
  }

  private async post(job: Job): Promise<{ ok: boolean; status: number | null }> {
    try {
      const res = await this.ctx.fetchImpl(job.url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: job.body,
        redirect: 'error',
        signal: AbortSignal.timeout(this.ctx.timings.discordTimeoutMs),
      });
      // Free the connection; the body is not needed.
      await res.arrayBuffer().catch(() => undefined);
      return { ok: res.ok, status: res.status };
    } catch (err) {
      // The URL is a secret and some errors quote it: log the error name only.
      this.ctx.log.warn({ kind: job.kind, reason: (err as Error).name }, 'Discord webhook request failed');
      return { ok: false, status: null };
    }
  }

  private async work(): Promise<void> {
    if (this.working) return;
    this.working = true;
    try {
      while (this.queue.length > 0 && !this.stopped) {
        const job = this.queue.shift()!;
        const res = await this.post(job);
        if (!res.ok && res.status !== null) {
          this.ctx.log.warn({ kind: job.kind, status: res.status }, 'Discord webhook answered with an error');
        }
        if (this.queue.length > 0) await new Promise((r) => setTimeout(r, this.ctx.timings.discordGapMs));
      }
    } finally {
      this.working = false;
    }
  }

  /** Sends one test message now and reports the outcome to the caller. */
  async sendTest(userId: string): Promise<void> {
    const url = await this.ctx.settings.webhook(userId);
    if (!url) throw new HttpError(400, 'No Discord webhook is stored yet. Save one in the settings first.');
    const res = await this.post({
      url,
      kind: 'test',
      body: this.payload('Test message from World Autofish. Notifications work.', 'info', 'World Autofish', this.ctx.now()),
    });
    if (res.ok) return;
    if (res.status === null) throw new HttpError(502, 'Discord could not be reached.');
    if (res.status === 404 || res.status === 401) {
      throw new HttpError(502, 'Discord does not know this webhook (it was probably deleted).');
    }
    throw new HttpError(502, `Discord answered with status ${res.status}.`);
  }

  /** Waits until the queue is empty. For tests and shutdown. */
  async idle(): Promise<void> {
    while (this.working || this.queue.length > 0) await new Promise((r) => setTimeout(r, 10));
  }

  stop(): void {
    this.stopped = true;
    this.queue.length = 0;
  }
}
