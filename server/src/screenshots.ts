// Screenshots: the mod's upload (PROTOCOL.md section 7) and the gallery endpoints.

import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { authOf, requireAuth } from './auth.js';
import { deviceOf, requireDeviceAuth, resolveDevice } from './devices.js';
import { clampInt, DECIMAL_RE, decOrNull, HttpError, isUuid, numOrNull } from './util.js';
import type {
  LatestScreenshotResponse,
  OkResponse,
  ScreenshotInfo,
  ScreenshotsResponse,
} from '../../shared/api-types.js';

export const MAX_SCREENSHOT_BYTES = 3 * 1024 * 1024;

interface ScreenshotRow {
  id: string;
  device_id: string;
  taken_at: number;
  received_at: number;
  reason: string;
  command_id: string | null;
  status: string | null;
  island: string | null;
  session_sec: number | null;
  money: string | null;
  tokens: string | null;
  width: number | null;
  height: number | null;
  content_type: string;
  size_bytes: number;
  storage: string;
  storage_key: string;
}

const COLUMNS = `s.id, s.device_id, s.taken_at, s.received_at, s.reason, s.command_id, s.status, s.island,
  s.session_sec, s.money, s.tokens, s.width, s.height, s.content_type, s.size_bytes, s.storage, s.storage_key`;

export function screenshotFromRow(r: ScreenshotRow): ScreenshotInfo {
  return {
    id: r.id,
    deviceId: r.device_id,
    takenAt: Number(r.taken_at),
    receivedAt: Number(r.received_at),
    reason: r.reason === 'manual' ? 'manual' : 'auto',
    commandId: r.command_id,
    status: r.status,
    island: r.island,
    sessionSec: numOrNull(r.session_sec),
    money: decOrNull(r.money),
    tokens: decOrNull(r.tokens),
    width: r.width,
    height: r.height,
    contentType: r.content_type === 'image/png' ? 'image/png' : 'image/jpeg',
    sizeBytes: Number(r.size_bytes),
    imageUrl: `/api/screenshots/${r.id}/image`,
  };
}

/** The real type of an upload, by its first bytes. */
export function sniffImage(buf: Buffer): 'image/jpeg' | 'image/png' | null {
  if (buf.length >= 4 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return 'image/jpeg';
  const png = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a];
  if (buf.length >= 12 && png.every((b, i) => buf[i] === b)) return 'image/png';
  return null;
}

const decimal = z.string().regex(DECIMAL_RE);
const metaSchema = z.looseObject({
  takenAt: z.number().min(0).max(1e15).transform(Math.trunc),
  reason: z.enum(['auto', 'manual']),
  commandId: z.string().refine(isUuid).nullish(),
  status: z.string().max(32).nullish(),
  island: z.string().max(100).nullish(),
  sessionSec: z.number().int().min(0).max(Number.MAX_SAFE_INTEGER).nullish(),
  money: decimal.nullish(),
  tokens: decimal.nullish(),
  width: z.number().int().min(1).max(20_000).nullish(),
  height: z.number().int().min(1).max(20_000).nullish(),
});

function parseMeta(header: unknown): z.infer<typeof metaSchema> {
  const bad = new HttpError(400, 'The X-Screenshot-Meta header is missing or not valid.');
  if (typeof header !== 'string' || header.length === 0 || header.length > 4000) throw bad;
  if (!/^[A-Za-z0-9_-]+={0,2}$/.test(header)) throw bad;
  let json: unknown;
  try {
    json = JSON.parse(Buffer.from(header, 'base64url').toString('utf8'));
  } catch {
    throw bad;
  }
  const parsed = metaSchema.safeParse(json);
  if (!parsed.success) throw bad;
  return parsed.data;
}

function downloadName(deviceName: string, takenAt: number, contentType: string): string {
  const stamp = new Date(takenAt).toISOString().replace(/\.\d+Z$/, 'Z').replace(/:/g, '-').replace('T', '_');
  const device = deviceName.replace(/[^A-Za-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40);
  const ext = contentType === 'image/png' ? 'png' : 'jpg';
  return `autofish_${device ? device + '_' : ''}${stamp}.${ext}`;
}

/** Deletes screenshots (bytes first, then the row) and tells the dashboards. Returns how many went. */
async function removeScreenshots(ctx: Ctx, rows: (ScreenshotRow & { user_id: string })[]): Promise<number> {
  let n = 0;
  for (const r of rows) {
    const driver = ctx.screenshots.driver(r.storage);
    try {
      if (driver) await driver.delete(r.storage_key);
      else ctx.log.warn({ screenshotId: r.id, storage: r.storage }, 'Storage of a screenshot is not configured; only its row is deleted');
    } catch (err) {
      // Keep the row, so a later run can try again.
      ctx.log.error({ err, screenshotId: r.id }, 'Could not delete the bytes of a screenshot');
      continue;
    }
    await ctx.db.query('DELETE FROM screenshots WHERE id = $1', [r.id]);
    ctx.dash.broadcast(r.user_id, { t: 'screenshot', deviceId: r.device_id, action: 'deleted', id: r.id });
    n++;
  }
  return n;
}

/** Retention: deletes a user's screenshots taken before the cutoff. */
export async function deleteScreenshotsBefore(ctx: Ctx, userId: string, cutoff: number): Promise<number> {
  const rows = await ctx.db.rows<ScreenshotRow & { user_id: string }>(
    `SELECT ${COLUMNS}, d.user_id FROM screenshots s JOIN devices d ON d.id = s.device_id
      WHERE d.user_id = $1 AND s.taken_at < $2 ORDER BY s.taken_at LIMIT 5000`,
    [userId, cutoff],
  );
  return removeScreenshots(ctx, rows);
}

export async function latestScreenshot(ctx: Ctx, deviceId: string): Promise<ScreenshotInfo | null> {
  const row = await ctx.db.one<ScreenshotRow>(
    `SELECT ${COLUMNS} FROM screenshots s WHERE s.device_id = $1 ORDER BY s.taken_at DESC, s.id DESC LIMIT 1`,
    [deviceId],
  );
  return row ? screenshotFromRow(row) : null;
}

export function registerScreenshotRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };
  const idParams = z.object({ id: z.string().refine(isUuid, 'The id is not valid.') });

  // ---- the mod's upload ------------------------------------------------------------------
  // Its own scope: here every body is read as raw bytes, whatever the Content-Type says.
  void app.register(async (scope) => {
    scope.removeAllContentTypeParsers();
    scope.addContentTypeParser('*', { parseAs: 'buffer', bodyLimit: MAX_SCREENSHOT_BYTES }, (_req, body, done) =>
      done(null, body),
    );

    scope.post(
      '/api/device/screenshots',
      // onRequest: the token is checked before any byte of the body is read.
      { onRequest: requireDeviceAuth(ctx), bodyLimit: MAX_SCREENSHOT_BYTES },
      async (req): Promise<{ id: string }> => {
        const device = deviceOf(req);
        const declared = String(req.headers['content-type'] ?? '').split(';')[0]!.trim().toLowerCase();
        if (declared !== 'image/jpeg' && declared !== 'image/png') {
          throw new HttpError(400, 'Content-Type must be image/jpeg or image/png.');
        }
        const rawId = req.headers['x-screenshot-id'];
        if (!isUuid(rawId)) throw new HttpError(400, 'The X-Screenshot-Id header is missing or not a UUID.');
        const id = rawId.toLowerCase();
        const meta = parseMeta(req.headers['x-screenshot-meta']);
        const body = req.body;
        if (!Buffer.isBuffer(body) || body.length === 0) throw new HttpError(400, 'The upload is empty.');
        if (body.length > MAX_SCREENSHOT_BYTES) throw new HttpError(413, 'The image is larger than 3 MB.');
        const contentType = sniffImage(body);
        if (!contentType) throw new HttpError(400, 'The upload is not a JPEG or PNG image.');

        const existing = await ctx.db.one<{ device_id: string }>('SELECT device_id FROM screenshots WHERE id = $1', [id]);
        if (existing) {
          // A repeated upload is harmless: the first one counts.
          if (existing.device_id === device.id) return { id };
          throw new HttpError(400, 'That screenshot id is already in use.');
        }

        const driver = ctx.screenshots.current;
        const key = `screenshots/${device.id}/${id}.${contentType === 'image/png' ? 'png' : 'jpg'}`;
        await driver.put(key, body, contentType);
        let row: ScreenshotRow | undefined;
        try {
          row = (
            await ctx.db.query<ScreenshotRow>(
              `INSERT INTO screenshots AS s (id, device_id, taken_at, received_at, reason, command_id, status, island,
                                        session_sec, money, tokens, width, height, content_type, size_bytes,
                                        storage, storage_key)
               VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10::numeric, $11::numeric, $12, $13, $14, $15, $16, $17)
               ON CONFLICT (id) DO NOTHING
               RETURNING ${COLUMNS}`,
              [
                id,
                device.id,
                meta.takenAt,
                ctx.now(),
                meta.reason,
                meta.commandId ?? null,
                meta.status ?? null,
                meta.island ?? null,
                meta.sessionSec ?? null,
                meta.money ?? null,
                meta.tokens ?? null,
                meta.width ?? null,
                meta.height ?? null,
                contentType,
                body.length,
                driver.kind,
                key,
              ],
            )
          ).rows[0];
        } catch (err) {
          await driver.delete(key).catch(() => undefined);
          throw err;
        }
        if (row) {
          ctx.dash.broadcast(device.userId, {
            t: 'screenshot',
            deviceId: device.id,
            action: 'created',
            screenshot: screenshotFromRow(row),
          });
        }
        return { id };
      },
    );
  });

  // ---- the gallery -----------------------------------------------------------------------

  app.get('/api/screenshots', auth, async (req): Promise<ScreenshotsResponse> => {
    const q = req.query as Record<string, unknown>;
    const device = await resolveDevice(ctx, authOf(req).userId, q.deviceId);
    if (!device) return { items: [], nextBefore: null };
    const limit = clampInt(q.limit, 50, 1, 200);
    const where = ['s.device_id = $1'];
    const params: unknown[] = [device.id];
    const time = (name: string, op: string) => {
      const v = q[name];
      if (v === undefined || v === '') return;
      if (typeof v !== 'string' || !/^\d{1,16}$/.test(v)) throw new HttpError(400, `${name} must be a time in milliseconds.`);
      params.push(Number(v));
      where.push(`s.taken_at ${op} $${params.length}`);
    };
    time('from', '>=');
    time('to', '<');
    if (typeof q.before === 'string' && q.before !== '') {
      const m = /^(\d{1,16})(?:_([0-9a-fA-F-]{36}))?$/.exec(q.before);
      if (!m) throw new HttpError(400, 'before is not valid.');
      if (m[2]) {
        params.push(Number(m[1]), m[2]);
        where.push(`(s.taken_at, s.id) < ($${params.length - 1}, $${params.length}::uuid)`);
      } else {
        params.push(Number(m[1]));
        where.push(`s.taken_at < $${params.length}`);
      }
    }
    params.push(limit + 1);
    const rows = await ctx.db.rows<ScreenshotRow>(
      `SELECT ${COLUMNS} FROM screenshots s WHERE ${where.join(' AND ')}
        ORDER BY s.taken_at DESC, s.id DESC LIMIT $${params.length}`,
      params,
    );
    const page = rows.slice(0, limit);
    const last = page[page.length - 1];
    return {
      items: page.map(screenshotFromRow),
      nextBefore: rows.length > limit && last ? `${last.taken_at}_${last.id}` : null,
    };
  });

  app.get('/api/screenshots/latest', auth, async (req): Promise<LatestScreenshotResponse> => {
    const q = req.query as Record<string, unknown>;
    const device = await resolveDevice(ctx, authOf(req).userId, q.deviceId);
    return { screenshot: device ? await latestScreenshot(ctx, device.id) : null };
  });

  app.get('/api/screenshots/:id/image', auth, async (req, reply) => {
    const { id } = idParams.parse(req.params);
    // The join on the owner is the access check: someone else's id is simply not found.
    const row = await ctx.db.one<ScreenshotRow & { device_name: string }>(
      `SELECT ${COLUMNS}, d.name AS device_name FROM screenshots s JOIN devices d ON d.id = s.device_id
        WHERE s.id = $1 AND d.user_id = $2`,
      [id, authOf(req).userId],
    );
    if (!row) throw new HttpError(404, 'Screenshot not found.');
    const driver = ctx.screenshots.driver(row.storage);
    const data = driver ? await driver.get(row.storage_key) : null;
    if (!data) throw new HttpError(404, 'The image of this screenshot is no longer stored.');
    reply.header('Content-Type', row.content_type);
    reply.header('Content-Length', data.length);
    reply.header('Cache-Control', 'private, max-age=3600');
    const q = req.query as Record<string, unknown>;
    if (q.download === '1' || q.download === 'true') {
      reply.header(
        'Content-Disposition',
        `attachment; filename="${downloadName(row.device_name, Number(row.taken_at), row.content_type)}"`,
      );
    }
    return reply.send(data);
  });

  app.delete('/api/screenshots/:id', auth, async (req): Promise<OkResponse> => {
    const { id } = idParams.parse(req.params);
    const rows = await ctx.db.rows<ScreenshotRow & { user_id: string }>(
      `SELECT ${COLUMNS}, d.user_id FROM screenshots s JOIN devices d ON d.id = s.device_id
        WHERE s.id = $1 AND d.user_id = $2`,
      [id, authOf(req).userId],
    );
    if (rows.length === 0) throw new HttpError(404, 'Screenshot not found.');
    const removed = await removeScreenshots(ctx, rows);
    if (removed === 0) throw new HttpError(502, 'The image could not be deleted from the storage. Try again.');
    return { ok: true };
  });
}
