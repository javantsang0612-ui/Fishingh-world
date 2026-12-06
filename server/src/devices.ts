// Pairing codes, the device list, device tokens and the lookup of "the device a request means".

import crypto from 'node:crypto';
import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { authOf, requireAuth } from './auth.js';
import { hasControlChars, HttpError, isUuid, randomToken, sha256, tooMany, uuid } from './util.js';
import { RateLimiter } from './security.js';
import type {
  DeviceInfo,
  DeviceResponse,
  DevicesResponse,
  OkResponse,
  PairingCodeResponse,
  PairResponse,
} from '../../shared/api-types.js';

export const PAIRING_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const MAX_OPEN_CODES = 5;
const INVALID_CODE = 'That pairing code is not valid or has expired.';

export interface DeviceRow {
  id: string;
  user_id: string;
  name: string;
  mod_version: string | null;
  created_at: number;
  last_seen_at: number | null;
  revoked_at: number | null;
}

export const DEVICE_COLUMNS = 'id, user_id, name, mod_version, created_at, last_seen_at, revoked_at';

/** The device a request authenticated as (by its Bearer token). */
export interface DeviceAuth {
  id: string;
  userId: string;
  name: string;
}

declare module 'fastify' {
  interface FastifyRequest {
    device: DeviceAuth | null;
  }
}

export function deviceInfo(ctx: Ctx, r: DeviceRow): DeviceInfo {
  const live = ctx.devices.lastSeen(r.id);
  return {
    id: r.id,
    name: r.name,
    modVersion: r.mod_version,
    createdAt: Number(r.created_at),
    lastSeenAt: live ?? (r.last_seen_at === null ? null : Number(r.last_seen_at)),
    online: ctx.devices.isOnline(r.id),
    revokedAt: r.revoked_at === null ? null : Number(r.revoked_at),
  };
}

export async function loadDeviceInfo(ctx: Ctx, deviceId: string): Promise<DeviceInfo | null> {
  const row = await ctx.db.one<DeviceRow>(`SELECT ${DEVICE_COLUMNS} FROM devices WHERE id = $1`, [deviceId]);
  return row ? deviceInfo(ctx, row) : null;
}

/** Tells the dashboards about a device's current name, version and online state. */
export async function broadcastDevice(ctx: Ctx, deviceId: string): Promise<void> {
  const row = await ctx.db.one<DeviceRow>(`SELECT ${DEVICE_COLUMNS} FROM devices WHERE id = $1`, [deviceId]);
  if (row) ctx.dash.broadcast(row.user_id, { t: 'device', deviceId, device: deviceInfo(ctx, row) });
}

/**
 * The device a dashboard request is about. With a deviceId: that device, if it belongs to the user
 * (404 otherwise). Without: the user's most recently seen device that is not revoked, or null when
 * there is none.
 */
export async function resolveDevice(ctx: Ctx, userId: string, deviceId: unknown): Promise<DeviceRow | null> {
  if (deviceId !== undefined && deviceId !== null && deviceId !== '') {
    if (!isUuid(deviceId)) throw new HttpError(400, 'deviceId is not valid.');
    const row = await ctx.db.one<DeviceRow>(`SELECT ${DEVICE_COLUMNS} FROM devices WHERE id = $1 AND user_id = $2`, [
      deviceId,
      userId,
    ]);
    if (!row) throw new HttpError(404, 'Device not found.');
    return row;
  }
  const rows = await ctx.db.rows<DeviceRow>(
    `SELECT ${DEVICE_COLUMNS} FROM devices WHERE user_id = $1 AND revoked_at IS NULL`,
    [userId],
  );
  let best: DeviceRow | null = null;
  let bestSeen = -1;
  for (const r of rows) {
    const seen = ctx.devices.lastSeen(r.id) ?? (r.last_seen_at === null ? 0 : Number(r.last_seen_at));
    // A device that never connected still counts, ordered by when it was paired.
    const score = seen > 0 ? seen : Number(r.created_at) / 1e6;
    if (score > bestSeen) {
      best = r;
      bestSeen = score;
    }
  }
  return best;
}

/** Like resolveDevice, for actions that cannot work without a device. */
export async function requireDevice(ctx: Ctx, userId: string, deviceId: unknown): Promise<DeviceRow> {
  const row = await resolveDevice(ctx, userId, deviceId);
  if (!row) throw new HttpError(404, 'No device is paired yet.');
  return row;
}

export function normalizePairingCode(input: string): string | null {
  const code = input.toUpperCase().replace(/[\s-]/g, '');
  if (code.length !== 8) return null;
  for (const ch of code) if (!PAIRING_ALPHABET.includes(ch)) return null;
  return code;
}

function makePairingCode(): string {
  let out = '';
  // 32 symbols: each random byte maps to one without bias.
  for (const b of crypto.randomBytes(8)) out += PAIRING_ALPHABET[b % 32];
  return out;
}

/** Finds the device of a Bearer token. Null for an unknown or revoked token. */
export async function authenticateDevice(ctx: Ctx, authorization: unknown): Promise<DeviceAuth | null> {
  if (typeof authorization !== 'string') return null;
  const m = /^Bearer\s+([A-Za-z0-9_-]{20,200})$/.exec(authorization.trim());
  if (!m) return null;
  const row = await ctx.db.one<{ id: string; user_id: string; name: string }>(
    'SELECT id, user_id, name FROM devices WHERE token_hash = $1 AND revoked_at IS NULL',
    [sha256(m[1]!)],
  );
  return row ? { id: row.id, userId: row.user_id, name: row.name } : null;
}

/** preValidation for the mod's endpoints. An HTTP 401 means the same as close code 4401. */
export function requireDeviceAuth(ctx: Ctx) {
  return async (req: FastifyRequest): Promise<void> => {
    const device = await authenticateDevice(ctx, req.headers.authorization);
    if (!device) throw new HttpError(401, 'The device token is not valid or was revoked.');
    req.device = device;
  };
}

export function deviceOf(req: FastifyRequest): DeviceAuth {
  if (!req.device) throw new HttpError(401, 'The device token is not valid or was revoked.');
  return req.device;
}

const deviceName = z
  .string()
  .trim()
  .min(1, 'The name must not be empty.')
  .max(64, 'The name can have at most 64 characters.')
  .refine((s) => !hasControlChars(s), 'The name must not contain line breaks or control characters.');

const pairSchema = z.object({
  code: z.string().min(1).max(32),
  name: z.string().max(200).optional(),
  modVersion: z.string().max(40).optional(),
});
const renameSchema = z.object({ name: deviceName });
const idParams = z.object({ id: z.string().refine(isUuid, 'The id is not valid.') });

export async function revokeDevice(ctx: Ctx, deviceId: string): Promise<void> {
  // First in memory: from now on nothing the device sends is handled, and a socket whose token
  // check ran just before the update is refused when it is accepted.
  ctx.devices.revoke(deviceId);
  try {
    await ctx.db.query('UPDATE devices SET revoked_at = COALESCE(revoked_at, $2) WHERE id = $1', [deviceId, ctx.now()]);
  } catch (err) {
    ctx.devices.unrevoke(deviceId);
    throw err;
  }
  // The socket goes at once; the mod reads 4401 as "stop reconnecting and forget the token".
  ctx.devices.kick(deviceId, 4401, 'Access revoked');
}

export function registerDeviceRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };
  const pairLimiter = new RateLimiter(ctx.limits.pairPerMin, 60_000);
  const sweeper = setInterval(() => pairLimiter.sweep(ctx.now()), 60_000);
  sweeper.unref();
  app.addHook('onClose', async () => clearInterval(sweeper));

  // ---- dashboard side ------------------------------------------------------------------

  app.post('/api/devices/pairing-codes', auth, async (req): Promise<PairingCodeResponse> => {
    const userId = authOf(req).userId;
    const wait = pairLimiter.take(`codes:${req.ip}`, ctx.now());
    if (wait > 0) throw tooMany(wait);
    const now = ctx.now();
    const expiresAt = now + ctx.timings.pairingCodeMs;
    const code = makePairingCode();
    await ctx.db.tx(async (c) => {
      await c.query('SELECT pg_advisory_xact_lock(hashtext($1))', [`pairing:${userId}`]);
      // At most 5 open codes: making a sixth ends the oldest one.
      await c.query(
        `UPDATE pairing_codes SET expires_at = $2
          WHERE id IN (
            SELECT id FROM pairing_codes
             WHERE user_id = $1 AND used_at IS NULL AND expires_at > $2
             ORDER BY created_at DESC, id DESC
             OFFSET $3
          )`,
        [userId, now, MAX_OPEN_CODES - 1],
      );
      await c.query(
        'INSERT INTO pairing_codes (id, user_id, code_hash, created_at, expires_at) VALUES ($1, $2, $3, $4, $5)',
        [uuid(), userId, sha256(code), now, expiresAt],
      );
    });
    return { code: `${code.slice(0, 4)}-${code.slice(4)}`, expiresAt };
  });

  app.get('/api/devices', auth, async (req): Promise<DevicesResponse> => {
    const rows = await ctx.db.rows<DeviceRow>(
      `SELECT ${DEVICE_COLUMNS} FROM devices WHERE user_id = $1 ORDER BY created_at DESC`,
      [authOf(req).userId],
    );
    return { devices: rows.map((r) => deviceInfo(ctx, r)) };
  });

  app.patch('/api/devices/:id', auth, async (req): Promise<DeviceResponse> => {
    const { id } = idParams.parse(req.params);
    const body = renameSchema.parse(req.body);
    const row = await ctx.db.one<DeviceRow>(
      `UPDATE devices SET name = $3 WHERE id = $1 AND user_id = $2 RETURNING ${DEVICE_COLUMNS}`,
      [id, authOf(req).userId, body.name],
    );
    if (!row) throw new HttpError(404, 'Device not found.');
    ctx.devices.renamed(id, body.name);
    const device = deviceInfo(ctx, row);
    ctx.dash.broadcast(row.user_id, { t: 'device', deviceId: id, device });
    return { device };
  });

  app.post('/api/devices/:id/revoke', auth, async (req): Promise<DeviceResponse> => {
    const { id } = idParams.parse(req.params);
    const owned = await ctx.db.one('SELECT 1 FROM devices WHERE id = $1 AND user_id = $2', [id, authOf(req).userId]);
    if (!owned) throw new HttpError(404, 'Device not found.');
    await revokeDevice(ctx, id);
    const device = (await loadDeviceInfo(ctx, id))!;
    // The socket's close handler runs later; the answer and the push already say "offline".
    device.online = false;
    ctx.dash.broadcast(authOf(req).userId, { t: 'device', deviceId: id, device });
    return { device };
  });

  // ---- mod side ------------------------------------------------------------------------

  app.post('/api/device/pair', async (req): Promise<PairResponse> => {
    const wait = pairLimiter.take(`pair:${req.ip}`, ctx.now());
    if (wait > 0) throw tooMany(wait);
    const parsed = pairSchema.safeParse(req.body);
    if (!parsed.success) throw new HttpError(400, INVALID_CODE);
    const code = normalizePairingCode(parsed.data.code);
    if (!code) throw new HttpError(400, INVALID_CODE);
    const nameCheck = deviceName.safeParse(parsed.data.name ?? '');
    const name = nameCheck.success ? nameCheck.data : 'Minecraft';
    const modVersion = parsed.data.modVersion?.trim().slice(0, 40) || null;

    const token = randomToken();
    const now = ctx.now();
    const deviceId = uuid();
    const paired = await ctx.db.tx(async (c) => {
      // One statement claims the code, so two requests cannot both use it.
      const claimed = await c.query<{ id: string; user_id: string }>(
        `UPDATE pairing_codes SET used_at = $2
          WHERE code_hash = $1 AND used_at IS NULL AND expires_at > $2
          RETURNING id, user_id`,
        [sha256(code), now],
      );
      const row = claimed.rows[0];
      if (!row) return false;
      await c.query(
        `INSERT INTO devices (id, user_id, name, token_hash, mod_version, created_at)
         VALUES ($1, $2, $3, $4, $5, $6)`,
        [deviceId, row.user_id, name, sha256(token), modVersion, now],
      );
      await c.query('UPDATE pairing_codes SET device_id = $2 WHERE id = $1', [row.id, deviceId]);
      return true;
    });
    if (!paired) throw new HttpError(404, INVALID_CODE);
    ctx.log.info({ deviceId }, 'A device was paired');
    void broadcastDevice(ctx, deviceId).catch((err) => ctx.log.error({ err }, 'Could not announce the new device'));
    return { deviceId, token, name };
  });

  app.post('/api/device/unpair', { preValidation: requireDeviceAuth(ctx) }, async (req): Promise<OkResponse> => {
    const device = deviceOf(req);
    await revokeDevice(ctx, device.id);
    void broadcastDevice(ctx, device.id).catch((err) => ctx.log.error({ err }, 'Could not announce the unpairing'));
    return { ok: true };
  });
}

export async function deleteExpiredPairingCodes(ctx: Ctx): Promise<number> {
  const res = await ctx.db.query('DELETE FROM pairing_codes WHERE expires_at <= $1 OR used_at IS NOT NULL', [ctx.now()]);
  return res.rowCount ?? 0;
}
