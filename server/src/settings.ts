// The owner's settings: defaults, validation, storage and the /api/settings routes.

import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { authOf, requireAuth } from './auth.js';
import { hasControlChars, HttpError } from './util.js';
import {
  ACTIVITY_KINDS,
  type ActivityKind,
  type ModSettings,
  type NotificationKindSettings,
  type OkResponse,
  type Settings,
  type SettingsResponse,
} from '../../shared/api-types.js';

/** What is stored in user_settings.data: the settings without the webhook fields. */
export interface StoredSettings extends Omit<Settings, 'notifications'> {
  notifications: { kinds: Record<ActivityKind, NotificationKindSettings> };
}

export const DEFAULT_ALLOWED_COMMANDS = [
  'fishing',
  'spawn',
  'bal',
  'balance',
  'baltop',
  'tokens',
  'multi',
  'sell',
  'autosell',
  'warp',
  'kit',
  'vote',
  'msg',
  'r',
  'help',
];

export const DEFAULT_DANGEROUS_COMMANDS = [
  'pay',
  'give',
  'drop',
  'clear',
  'delete',
  'del',
  'disband',
  'reset',
  'sellall',
  'sell all',
  'ah sell',
  'trade',
  'withdraw',
  'unclaim',
  'coinflip',
  'cf',
  'bet',
  'gamble',
  'gang leave',
  'gang disband',
  'plot delete',
  'plot clear',
];

/** Kinds that notify by default (once a webhook is stored / the browser permission is given). */
const NOTIFY_BY_DEFAULT: ActivityKind[] = ['error', 'mc_disconnected', 'fishing_stopped', 'device_offline'];

export function defaultSettings(): StoredSettings {
  const kinds = {} as Record<ActivityKind, NotificationKindSettings>;
  for (const kind of ACTIVITY_KINDS) {
    const on = NOTIFY_BY_DEFAULT.includes(kind);
    kinds[kind] = { discord: on, browser: on, cooldownSec: 300 };
  }
  return {
    tokenRate: '0',
    autoScreenshots: true,
    screenshotIntervalSec: 1200,
    screenshotRetentionDays: 7,
    chatRetentionDays: 7,
    activityRetentionDays: 90,
    forwardChat: true,
    earningsSource: 'scoreboard',
    moneyLabel: '',
    tokenLabel: '',
    allowedCommands: [...DEFAULT_ALLOWED_COMMANDS],
    allowAnyCommand: false,
    dangerousCommands: [...DEFAULT_DANGEROUS_COMMANDS],
    timezone: 'browser',
    notifications: { kinds },
  };
}

const label = z
  .string()
  .max(64, 'A label can have at most 64 characters.')
  .refine((s) => !hasControlChars(s), 'A label must not contain line breaks or control characters.');

const allowedWord = z
  .string()
  .transform((s) => s.trim().toLowerCase().replace(/^\/+/, ''))
  .pipe(
    z
      .string()
      .regex(/^[a-z0-9_:.\-]{1,32}$/, 'An allowed command is one word of 1 to 32 letters, digits, "_", "-", ":" or ".".'),
  );

const dangerousPrefix = z
  .string()
  .transform((s) => s.trim().toLowerCase().replace(/^\/+/, '').replace(/\s+/g, ' '))
  .pipe(
    z
      .string()
      .min(1, 'A dangerous command must not be empty.')
      .max(64, 'A dangerous command can have at most 64 characters.')
      .refine((s) => !hasControlChars(s), 'A dangerous command must not contain control characters.'),
  );

const kindPatch = z
  .strictObject({
    discord: z.boolean(),
    browser: z.boolean(),
    cooldownSec: z.number().int().min(0).max(86_400),
  })
  .partial();

const settingsPatchSchema = z
  .strictObject({
    tokenRate: z.string().regex(/^\d{1,20}(\.\d{1,10})?$/, 'tokenRate must be a decimal number such as "1000" or "0.5".'),
    autoScreenshots: z.boolean(),
    screenshotIntervalSec: z.number().int().min(60).max(86_400),
    screenshotRetentionDays: z.number().int().min(1).max(365),
    chatRetentionDays: z.number().int().min(1).max(365),
    activityRetentionDays: z.number().int().min(1).max(3650),
    forwardChat: z.boolean(),
    earningsSource: z.enum(['scoreboard', 'chat']),
    moneyLabel: label,
    tokenLabel: label,
    allowedCommands: z.array(allowedWord).max(200),
    allowAnyCommand: z.boolean(),
    dangerousCommands: z.array(dangerousPrefix).max(200),
    timezone: z.string().min(1).max(64),
    notifications: z
      .strictObject({
        kinds: z.partialRecord(z.enum(ACTIVITY_KINDS), kindPatch),
        discordWebhookUrl: z.string().max(300).nullable(),
      })
      .partial(),
  })
  .partial();

export type SettingsPatch = z.infer<typeof settingsPatchSchema>;

const DISCORD_HOSTS = new Set([
  'discord.com',
  'discordapp.com',
  'ptb.discord.com',
  'canary.discord.com',
  'ptb.discordapp.com',
  'canary.discordapp.com',
]);

/**
 * Accepts only https://discord.com/api/webhooks/<id>/<token> (also discordapp.com and the ptb and
 * canary hosts). Returns the URL in a fixed form, without query or fragment.
 */
export function parseDiscordWebhook(input: string): string {
  const bad = new HttpError(
    400,
    'That is not a Discord webhook URL. It must look like https://discord.com/api/webhooks/<id>/<token>.',
  );
  let u: URL;
  try {
    u = new URL(input.trim());
  } catch {
    throw bad;
  }
  if (u.protocol !== 'https:' || u.username || u.password || u.port) throw bad;
  if (!DISCORD_HOSTS.has(u.hostname.toLowerCase())) throw bad;
  const m = /^\/api(?:\/v\d{1,2})?\/webhooks\/(\d{5,25})\/([A-Za-z0-9_-]{20,200})\/?$/.exec(u.pathname);
  if (!m) throw bad;
  return `https://${u.hostname.toLowerCase()}/api/webhooks/${m[1]}/${m[2]}`;
}

export function maskDiscordWebhook(url: string): string {
  const m = /^(https:\/\/[^/]+\/api\/webhooks\/\d+)\/(.+)$/.exec(url);
  if (!m) return '****';
  return `${m[1]}/****${m[2]!.slice(-4)}`;
}

function unique(list: string[]): string[] {
  return [...new Set(list)];
}

function mergeStored(base: StoredSettings, saved: unknown): StoredSettings {
  // Stored data was validated when it was written; keys added since then take their defaults.
  if (!saved || typeof saved !== 'object') return base;
  const s = saved as Partial<StoredSettings>;
  const out: StoredSettings = { ...base, ...s, notifications: { kinds: { ...base.notifications.kinds } } };
  const savedKinds = s.notifications?.kinds ?? {};
  for (const kind of ACTIVITY_KINDS) {
    const k = (savedKinds as Partial<Record<ActivityKind, Partial<NotificationKindSettings>>>)[kind];
    if (k) out.notifications.kinds[kind] = { ...base.notifications.kinds[kind], ...k };
  }
  return out;
}

export function modSettingsOf(s: StoredSettings): ModSettings {
  return {
    tokenRate: s.tokenRate,
    autoScreenshots: s.autoScreenshots,
    screenshotIntervalSec: s.screenshotIntervalSec,
    forwardChat: s.forwardChat,
    earningsSource: s.earningsSource,
    moneyLabel: s.moneyLabel,
    tokenLabel: s.tokenLabel,
  };
}

interface Entry {
  settings: StoredSettings;
  webhook: string | null;
}

export class SettingsService {
  private readonly cache = new Map<string, Entry>();
  private readonly tzCache = new Map<string, string | null>();

  constructor(private readonly ctx: Ctx) {}

  /** Makes the settings row of a new user. */
  async ensure(userId: string): Promise<void> {
    await this.ctx.db.query(
      `INSERT INTO user_settings (user_id, data, updated_at) VALUES ($1, $2::jsonb, $3)
       ON CONFLICT (user_id) DO NOTHING`,
      [userId, JSON.stringify(defaultSettings()), this.ctx.now()],
    );
  }

  private async entry(userId: string): Promise<Entry> {
    const hit = this.cache.get(userId);
    if (hit) return hit;
    const row = await this.ctx.db.one<{ data: unknown; discord_webhook_url: string | null }>(
      'SELECT data, discord_webhook_url FROM user_settings WHERE user_id = $1',
      [userId],
    );
    const entry: Entry = {
      settings: mergeStored(defaultSettings(), row?.data),
      webhook: row?.discord_webhook_url ?? null,
    };
    this.cache.set(userId, entry);
    return entry;
  }

  async get(userId: string): Promise<StoredSettings> {
    return (await this.entry(userId)).settings;
  }

  /** The Discord webhook URL. A secret: never log or return it. */
  async webhook(userId: string): Promise<string | null> {
    return (await this.entry(userId)).webhook;
  }

  async getPublic(userId: string): Promise<Settings> {
    const e = await this.entry(userId);
    return {
      ...e.settings,
      notifications: {
        kinds: e.settings.notifications.kinds,
        discordWebhookSet: e.webhook !== null,
        discordWebhookMasked: e.webhook ? maskDiscordWebhook(e.webhook) : null,
      },
    };
  }

  async modSettings(userId: string): Promise<ModSettings> {
    return modSettingsOf(await this.get(userId));
  }

  /**
   * The name of a time zone as PostgreSQL knows it, or null when it does not exist.
   * PostgreSQL does the bucketing, so its list decides.
   */
  async resolveTimezone(name: string): Promise<string | null> {
    if (name.length > 64 || !/^[A-Za-z0-9_+\-/]+$/.test(name)) return null;
    const key = name.toLowerCase();
    if (this.tzCache.has(key)) return this.tzCache.get(key)!;
    const row = await this.ctx.db.one<{ name: string }>(
      'SELECT name FROM pg_timezone_names WHERE lower(name) = $1 ORDER BY name LIMIT 1',
      [key],
    );
    const resolved = row?.name ?? null;
    if (this.tzCache.size < 2000) this.tzCache.set(key, resolved);
    return resolved;
  }

  /** The zone for bucket boundaries: the query parameter, else the setting, else UTC. */
  async timezoneFor(userId: string, requested: unknown): Promise<string> {
    if (typeof requested === 'string' && requested !== '') {
      const tz = await this.resolveTimezone(requested);
      if (!tz) throw new HttpError(400, `Unknown time zone "${requested.slice(0, 64)}". Use an IANA name such as Europe/Berlin.`);
      return tz;
    }
    const s = await this.get(userId);
    if (s.timezone !== 'browser') {
      const tz = await this.resolveTimezone(s.timezone);
      if (tz) return tz;
    }
    return 'UTC';
  }

  /** Validates and stores a change. Pushes it to the dashboards and, when it concerns the mod, to the devices. */
  async update(userId: string, patchInput: unknown): Promise<Settings> {
    const patch = settingsPatchSchema.parse(patchInput);
    const current = await this.entry(userId);
    const next: StoredSettings = {
      ...current.settings,
      notifications: { kinds: { ...current.settings.notifications.kinds } },
    };

    const { notifications, timezone, allowedCommands, dangerousCommands, ...simple } = patch;
    Object.assign(next, Object.fromEntries(Object.entries(simple).filter(([, v]) => v !== undefined)));
    if (allowedCommands) next.allowedCommands = unique(allowedCommands);
    if (dangerousCommands) next.dangerousCommands = unique(dangerousCommands);
    if (timezone !== undefined) {
      if (timezone === 'browser') {
        next.timezone = 'browser';
      } else {
        const tz = await this.resolveTimezone(timezone);
        if (!tz) throw new HttpError(400, `Unknown time zone "${timezone}". Use an IANA name such as Europe/Berlin, or "browser".`);
        next.timezone = tz;
      }
    }
    if (notifications?.kinds) {
      for (const kind of ACTIVITY_KINDS) {
        const k = notifications.kinds[kind];
        if (k) {
          const merged = { ...next.notifications.kinds[kind] };
          if (k.discord !== undefined) merged.discord = k.discord;
          if (k.browser !== undefined) merged.browser = k.browser;
          if (k.cooldownSec !== undefined) merged.cooldownSec = k.cooldownSec;
          next.notifications.kinds[kind] = merged;
        }
      }
    }
    let webhook = current.webhook;
    if (notifications && notifications.discordWebhookUrl !== undefined) {
      const given = notifications.discordWebhookUrl;
      webhook = given === null || given.trim() === '' ? null : parseDiscordWebhook(given);
    }

    await this.ctx.db.query(
      `INSERT INTO user_settings (user_id, data, discord_webhook_url, updated_at) VALUES ($1, $2::jsonb, $3, $4)
       ON CONFLICT (user_id) DO UPDATE
         SET data = EXCLUDED.data, discord_webhook_url = EXCLUDED.discord_webhook_url, updated_at = EXCLUDED.updated_at`,
      [userId, JSON.stringify(next), webhook, this.ctx.now()],
    );
    const before = JSON.stringify(modSettingsOf(current.settings));
    this.cache.set(userId, { settings: next, webhook });

    const pub = await this.getPublic(userId);
    this.ctx.dash.broadcast(userId, { t: 'settings', settings: pub });
    const modNow = modSettingsOf(next);
    if (JSON.stringify(modNow) !== before) {
      this.ctx.devices.sendToUser(userId, { t: 'settings', settings: modNow });
    }
    return pub;
  }
}

export function registerSettingsRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };

  app.get('/api/settings', auth, async (req): Promise<SettingsResponse> => {
    return { settings: await ctx.settings.getPublic(authOf(req).userId) };
  });

  app.put('/api/settings', auth, async (req): Promise<SettingsResponse> => {
    return { settings: await ctx.settings.update(authOf(req).userId, req.body) };
  });

  app.post('/api/settings/discord-test', auth, async (req): Promise<OkResponse> => {
    await ctx.notifier.sendTest(authOf(req).userId);
    return { ok: true };
  });
}
