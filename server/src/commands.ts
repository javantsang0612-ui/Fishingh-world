// Remote commands: validation, conflict rules, sending, status tracking, timeouts and the audit log.
// PROTOCOL.md section 4.
//
// A command is sent exactly once, right after its row is stored, and only while the device is
// connected. Nothing here ever queues a command for later or sends one again.

import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { authOf, requireAuth, type AuthInfo } from './auth.js';
import { requireDevice } from './devices.js';
import { writeServerActivity } from './activityLog.js';
import { ChatLimiter } from './security.js';
import { clampInt, hasControlChars, HttpError, isUuid, tooMany, uuid } from './util.js';
import {
  COMMAND_STATUSES,
  COMMAND_TYPES,
  CONTROL_COMMAND_TYPES,
  type CommandInfo,
  type CommandResponse,
  type CommandsResponse,
  type CommandStatus,
  type CommandType,
} from '../../shared/api-types.js';

export const OFFLINE_MESSAGE = 'The mod is not connected, so commands cannot be sent.';
export const NO_ANSWER_MESSAGE = 'The mod did not answer.';
export const LOST_MESSAGE = 'The connection to the mod was lost.';
export const TIMEOUT_MESSAGE = 'Timed out.';

const UNFINISHED: CommandStatus[] = ['pending', 'received', 'executing'];

const NO_ARG_TYPES = [
  'start',
  'stop',
  'pause',
  'resume',
  'restart',
  'sell',
  'return_to_spot',
  'screenshot',
  'reset_session',
] as const;

const common = { confirmed: z.boolean().optional(), deviceId: z.string().optional() };
const requestSchema = z.discriminatedUnion('type', [
  z.strictObject({ type: z.enum(NO_ARG_TYPES), args: z.strictObject({}).optional(), ...common }),
  z.strictObject({
    type: z.literal('set_auto_screenshots'),
    args: z.strictObject({
      enabled: z.boolean(),
      intervalSec: z.number().int().min(60).max(86_400).optional(),
    }),
    ...common,
  }),
  z.strictObject({ type: z.literal('chat'), args: z.strictObject({ text: z.string() }), ...common }),
  z.strictObject({ type: z.literal('command'), args: z.strictObject({ text: z.string() }), ...common }),
]);

function isControl(type: string): boolean {
  return (CONTROL_COMMAND_TYPES as readonly string[]).includes(type);
}

/** The text rules of PROTOCOL.md section 4. Returns the text to send. */
export function validateText(kind: 'chat' | 'command', raw: string): string {
  const what = kind === 'chat' ? 'The message' : 'The command';
  const text = raw.trim();
  if (hasControlChars(raw)) throw new HttpError(400, `${what} must not contain line breaks or control characters.`);
  // Minecraft servers disconnect a client that sends the formatting sign; the mod refuses it too.
  if (raw.includes('\u00a7')) throw new HttpError(400, 'Formatting codes (\u00a7) cannot be sent.');
  if (text.length < 1) throw new HttpError(400, `${what} is empty.`);
  if (text.length > 256) throw new HttpError(400, `${what} is too long (at most 256 characters).`);
  if (text.startsWith('/')) {
    throw new HttpError(
      400,
      kind === 'chat'
        ? 'A chat message must not start with "/". Use the command box for server commands.'
        : 'Type the command without the leading slash.',
    );
  }
  return text;
}

/** Lower case, single spaces, and without a plugin prefix such as "essentials:" on the first word. */
function normalizeCommand(text: string): { first: string; bare: string; full: string } {
  const full = text.toLowerCase().replace(/\s+/g, ' ').trim();
  const [first = '', ...rest] = full.split(' ');
  const bareFirst = first.includes(':') ? first.slice(first.lastIndexOf(':') + 1) : first;
  return { first, bare: [bareFirst, ...rest].join(' '), full };
}

export function isCommandAllowed(text: string, allowed: string[]): boolean {
  const { first } = normalizeCommand(text);
  return allowed.includes(first);
}

/** True when the command is, or starts with, one of the dangerous entries (whole words). */
export function isCommandDangerous(text: string, dangerous: string[]): boolean {
  const { bare, full } = normalizeCommand(text);
  return dangerous.some((d) => [bare, full].some((c) => c === d || c.startsWith(d + ' ')));
}

interface CommandRow {
  id: string;
  device_id: string;
  user_id: string;
  seq: number;
  type: string;
  args: Record<string, unknown>;
  status: string;
  message: string | null;
  created_at: number;
  expires_at: number;
  sent_at: number | null;
  received_at: number | null;
  executing_at: number | null;
  finished_at: number | null;
  ip: string | null;
  user_agent: string | null;
  username: string;
}

const RETURNING = `commands.*, (SELECT username FROM users WHERE users.id = commands.user_id) AS username`;

function commandFromRow(r: CommandRow): CommandInfo {
  const n = (v: number | null) => (v === null ? null : Number(v));
  return {
    id: r.id,
    deviceId: r.device_id,
    seq: Number(r.seq),
    type: r.type as CommandType,
    args: r.args ?? {},
    status: r.status as CommandStatus,
    message: r.message,
    createdAt: Number(r.created_at),
    expiresAt: Number(r.expires_at),
    sentAt: n(r.sent_at),
    receivedAt: n(r.received_at),
    executingAt: n(r.executing_at),
    finishedAt: n(r.finished_at),
    username: r.username,
    ip: r.ip,
    userAgent: r.user_agent,
  };
}

function describe(type: string, args: Record<string, unknown>): string {
  const text = typeof args.text === 'string' ? args.text.slice(0, 80) : '';
  if (type === 'chat') return `chat "${text}"`;
  if (type === 'command') return `/${text}`;
  if (type === 'set_auto_screenshots') return `automatic screenshots ${args.enabled ? 'on' : 'off'}`;
  return type.replace(/_/g, ' ');
}

interface Live {
  deviceId: string;
  /** The device connection the command went out on. */
  connId: number;
  ackTimer: NodeJS.Timeout | null;
  runTimer: NodeJS.Timeout | null;
}

export class CommandService {
  private readonly live = new Map<string, Live>();
  private readonly chatLimiter = new ChatLimiter();
  private sweeper: NodeJS.Timeout | null = null;

  constructor(private readonly ctx: Ctx) {}

  start(): void {
    this.sweeper = setInterval(() => this.chatLimiter.sweep(this.ctx.now()), 60_000);
    this.sweeper.unref();
  }

  stop(): void {
    if (this.sweeper) clearInterval(this.sweeper);
    for (const l of this.live.values()) this.clearTimers(l);
    this.live.clear();
  }

  private clearTimers(l: Live): void {
    if (l.ackTimer) clearTimeout(l.ackTimer);
    if (l.runTimer) clearTimeout(l.runTimer);
    l.ackTimer = null;
    l.runTimer = null;
  }

  /** Commands left unfinished by a previous run of the backend can never finish: fail them. */
  async failLeftovers(): Promise<void> {
    const rows = await this.ctx.db.rows<CommandRow>(
      `UPDATE commands SET status = 'failed', message = $1, finished_at = $2
        WHERE status = ANY($3) RETURNING ${RETURNING}`,
      [LOST_MESSAGE, this.ctx.now(), UNFINISHED],
    );
    for (const row of rows) await this.afterFinal(row, false);
  }

  async create(auth: AuthInfo, req: FastifyRequest): Promise<CommandInfo> {
    const body = req.body as { type?: unknown } | null;
    if (!body || typeof body !== 'object' || !(COMMAND_TYPES as readonly unknown[]).includes(body.type)) {
      throw new HttpError(400, 'Unknown command type.');
    }
    const parsed = requestSchema.parse(body);
    const settings = await this.ctx.settings.get(auth.userId);

    let args: Record<string, unknown> = {};
    if (parsed.type === 'chat') {
      args = { text: validateText('chat', parsed.args.text) };
    } else if (parsed.type === 'command') {
      const text = validateText('command', parsed.args.text);
      if (!settings.allowAnyCommand && !isCommandAllowed(text, settings.allowedCommands)) {
        const first = text.split(/\s+/)[0]!.slice(0, 40);
        throw new HttpError(
          400,
          `The command "${first}" is not on the list of allowed commands. Add it in the settings, or switch on "allow any command".`,
        );
      }
      if (isCommandDangerous(text, settings.dangerousCommands) && parsed.confirmed !== true) {
        throw new HttpError(400, 'This command can give away or destroy things. Confirm to send it.', {
          needsConfirmation: true,
        });
      }
      args = { text };
    } else if (parsed.type === 'set_auto_screenshots') {
      args = {
        enabled: parsed.args.enabled,
        intervalSec: parsed.args.intervalSec ?? settings.screenshotIntervalSec,
      };
    }

    const device = await requireDevice(this.ctx, auth.userId, parsed.deviceId);
    if (device.revoked_at !== null || !this.ctx.devices.isOnline(device.id)) {
      throw new HttpError(503, OFFLINE_MESSAGE);
    }

    const limited = parsed.type === 'chat' || parsed.type === 'command';
    if (limited) {
      const wait = this.chatLimiter.take(auth.userId, this.ctx.now());
      if (wait > 0) {
        const err = tooMany(wait);
        throw new HttpError(429, 'Too many messages. Wait a moment.', err.extra, err.headers);
      }
    }

    const id = uuid();
    const now = this.ctx.now();
    const expiresAt = now + this.ctx.timings.commandExpiresMs;
    let row: CommandRow;
    try {
      row = await this.ctx.db.tx(async (c) => {
        await c.query('SELECT pg_advisory_xact_lock(hashtext($1))', [`cmd:${device.id}`]);
        const open = (
          await c.query<{ type: string }>('SELECT type FROM commands WHERE device_id = $1 AND status = ANY($2)', [
            device.id,
            UNFINISHED,
          ])
        ).rows;
        // stop is always sent: it must work even when something else hangs.
        if (parsed.type !== 'stop') {
          if (open.some((o) => o.type === parsed.type)) {
            throw new HttpError(
              409,
              parsed.type === 'screenshot'
                ? 'A screenshot is already being taken.'
                : `The same command (${describe(parsed.type, {})}) is still in progress.`,
            );
          }
          const other = open.find((o) => isControl(o.type));
          if (isControl(parsed.type) && other) {
            throw new HttpError(
              409,
              `Another command (${describe(other.type, {})}) is still in progress. Wait for it to finish, or send stop.`,
            );
          }
        }
        const seq = (
          await c.query<{ last_command_seq: number }>(
            'UPDATE devices SET last_command_seq = last_command_seq + 1 WHERE id = $1 RETURNING last_command_seq',
            [device.id],
          )
        ).rows[0]!.last_command_seq;
        const inserted = await c.query<CommandRow>(
          `INSERT INTO commands (id, device_id, user_id, seq, type, args, status, created_at, expires_at, sent_at, ip, user_agent)
           VALUES ($1, $2, $3, $4, $5, $6::jsonb, 'pending', $7, $8, $7, $9, $10)
           RETURNING ${RETURNING}`,
          [
            id,
            device.id,
            auth.userId,
            seq,
            parsed.type,
            JSON.stringify(args),
            now,
            expiresAt,
            req.ip,
            String(req.headers['user-agent'] ?? '').slice(0, 300) || null,
          ],
        );
        return inserted.rows[0]!;
      });
    } catch (err) {
      if (limited) this.chatLimiter.undo(auth.userId);
      throw err;
    }

    const info = commandFromRow(row);
    this.ctx.dash.broadcast(auth.userId, { t: 'command', deviceId: device.id, command: info });

    // The one and only send of this command.
    const connId = this.ctx.devices.connectionId(device.id);
    const sent =
      connId !== null &&
      this.ctx.devices.send(device.id, {
        t: 'cmd',
        id,
        seq: info.seq,
        type: info.type,
        args,
        issuedAt: now,
        expiresAt,
      });
    if (!sent || connId === null) {
      await this.finish(id, 'failed', LOST_MESSAGE, UNFINISHED, true);
      throw new HttpError(503, OFFLINE_MESSAGE);
    }
    const live: Live = { deviceId: device.id, connId, ackTimer: null, runTimer: null };
    live.ackTimer = setTimeout(() => {
      live.ackTimer = null;
      this.finish(id, 'failed', NO_ANSWER_MESSAGE, ['pending']).catch((err) =>
        this.ctx.log.error({ err, commandId: id }, 'Could not time out a command'),
      );
    }, this.ctx.timings.commandAckMs);
    this.live.set(id, live);
    return info;
  }

  private startRunTimer(id: string, live: Live): void {
    if (live.runTimer) clearTimeout(live.runTimer);
    live.runTimer = setTimeout(() => {
      live.runTimer = null;
      this.finish(id, 'failed', TIMEOUT_MESSAGE, UNFINISHED).catch((err) =>
        this.ctx.log.error({ err, commandId: id }, 'Could not time out a command'),
      );
    }, this.ctx.timings.commandRunMs);
  }

  /** A `cmd` frame from the mod: the progress of a command. Statuses only move forward. */
  async onDeviceStatus(
    deviceId: string,
    id: string,
    status: Exclude<CommandStatus, 'pending'>,
    message: string | null,
  ): Promise<void> {
    if (!isUuid(id)) return;
    if (status === 'completed' || status === 'failed') {
      await this.finish(id, status, message, UNFINISHED, false, deviceId, true);
      return;
    }
    const from: CommandStatus[] = status === 'received' ? ['pending'] : ['pending', 'received'];
    const now = this.ctx.now();
    const row = await this.ctx.db.one<CommandRow>(
      `UPDATE commands
          SET status = $3,
              message = COALESCE($4, message),
              received_at = COALESCE(received_at, $5),
              executing_at = CASE WHEN $3 = 'executing' THEN $5 ELSE executing_at END
        WHERE id = $1 AND device_id = $2 AND status = ANY($6)
        RETURNING ${RETURNING}`,
      [id, deviceId, status, message, now, from],
    );
    if (!row) return; // unknown, already further along, or already final
    const live = this.live.get(id);
    if (live) {
      if (live.ackTimer) clearTimeout(live.ackTimer);
      live.ackTimer = null;
      this.startRunTimer(id, live);
    }
    this.ctx.dash.broadcast(row.user_id, { t: 'command', deviceId, command: commandFromRow(row) });
  }

  /**
   * Moves a command to a final status, if it is still in one of the `from` statuses.
   * `neverSent` clears sent_at for a command that could not go out at all.
   */
  private async finish(
    id: string,
    status: 'completed' | 'failed',
    message: string | null,
    from: CommandStatus[],
    neverSent = false,
    deviceId: string | null = null,
    fromDevice = false,
  ): Promise<void> {
    const now = this.ctx.now();
    const row = await this.ctx.db.one<CommandRow>(
      `UPDATE commands
          SET status = $2,
              message = COALESCE($3, message),
              finished_at = $4,
              sent_at = CASE WHEN $6 THEN NULL ELSE sent_at END,
              received_at = CASE WHEN $8 THEN COALESCE(received_at, $4) ELSE received_at END
        WHERE id = $1 AND status = ANY($5) AND ($7::uuid IS NULL OR device_id = $7::uuid)
        RETURNING ${RETURNING}`,
      [id, status, message, now, from, neverSent, deviceId, fromDevice],
    );
    if (!row) return;
    await this.afterFinal(row, true);
  }

  private async afterFinal(row: CommandRow, notify: boolean): Promise<void> {
    const live = this.live.get(row.id);
    if (live) {
      this.clearTimers(live);
      this.live.delete(row.id);
    }
    const info = commandFromRow(row);
    this.ctx.dash.broadcast(row.user_id, { t: 'command', deviceId: row.device_id, command: info });

    try {
      const device = await this.ctx.db.one<{ name: string }>('SELECT name FROM devices WHERE id = $1', [row.device_id]);
      const label = describe(row.type, row.args ?? {});
      const ok = row.status === 'completed';
      const text = ok
        ? `Remote command ${label} completed${row.message ? `: ${row.message}` : '.'}`
        : `Remote command ${label} failed: ${row.message ?? 'no reason given.'}`;
      await writeServerActivity(
        this.ctx,
        { id: row.device_id, userId: row.user_id, name: device?.name ?? 'Device' },
        {
          uid: `srv:cmd:${row.id}`,
          kind: 'command',
          level: ok ? 'info' : 'warn',
          text,
          extra: { commandId: row.id, type: row.type, status: row.status },
        },
        notify,
      );
      // A completed switch of the automatic screenshots is also a change of the settings.
      if (ok && row.type === 'set_auto_screenshots') {
        const args = row.args ?? {};
        await this.ctx.settings.update(row.user_id, {
          autoScreenshots: args.enabled === true,
          ...(typeof args.intervalSec === 'number' ? { screenshotIntervalSec: args.intervalSec } : {}),
        });
      }
    } catch (err) {
      this.ctx.log.error({ err, commandId: row.id }, 'Could not finish the bookkeeping of a command');
    }
  }

  /** The device connection `connId` is gone: every unfinished command sent over it fails. */
  async onDeviceDisconnected(deviceId: string, connId: number): Promise<void> {
    const ids = [...this.live.entries()]
      .filter(([, l]) => l.deviceId === deviceId && l.connId === connId)
      .map(([id]) => id);
    for (const id of ids) await this.finish(id, 'failed', LOST_MESSAGE, UNFINISHED);
  }

  async unfinished(deviceId: string): Promise<CommandInfo[]> {
    const rows = await this.ctx.db.rows<CommandRow>(
      `SELECT ${RETURNING} FROM commands WHERE device_id = $1 AND status = ANY($2) ORDER BY created_at DESC`,
      [deviceId, UNFINISHED],
    );
    return rows.map(commandFromRow);
  }

  /** The audit log, newest first. */
  async list(userId: string, query: Record<string, unknown>): Promise<CommandsResponse> {
    const limit = clampInt(query.limit, 50, 1, 200);
    const offset = clampInt(query.offset, 0, 0, 1_000_000);
    const where: string[] = ['d.user_id = $1'];
    const params: unknown[] = [userId];
    if (typeof query.deviceId === 'string' && query.deviceId !== '') {
      if (!isUuid(query.deviceId)) throw new HttpError(400, 'deviceId is not valid.');
      params.push(query.deviceId);
      where.push(`c.device_id = $${params.length}`);
    }
    if (typeof query.status === 'string' && query.status !== '') {
      const list = query.status.split(',').filter((s) => (COMMAND_STATUSES as readonly string[]).includes(s));
      params.push(list);
      where.push(`c.status = ANY($${params.length})`);
    }
    if (typeof query.type === 'string' && query.type !== '') {
      const list = query.type.split(',').filter((s) => (COMMAND_TYPES as readonly string[]).includes(s));
      params.push(list);
      where.push(`c.type = ANY($${params.length})`);
    }
    const cond = where.join(' AND ');
    const total = (
      await this.ctx.db.one<{ n: number }>(
        `SELECT COUNT(*) AS n FROM commands c JOIN devices d ON d.id = c.device_id WHERE ${cond}`,
        params,
      )
    )!.n;
    const rows = await this.ctx.db.rows<CommandRow>(
      `SELECT c.*, u.username
         FROM commands c JOIN devices d ON d.id = c.device_id JOIN users u ON u.id = c.user_id
        WHERE ${cond}
        ORDER BY c.created_at DESC, c.seq DESC
        LIMIT $${params.length + 1} OFFSET $${params.length + 2}`,
      [...params, limit, offset],
    );
    return { items: rows.map(commandFromRow), total: Number(total), limit, offset };
  }
}

export function registerCommandRoutes(app: FastifyInstance, ctx: Ctx): void {
  const auth = { preHandler: requireAuth(ctx) };

  app.post('/api/commands', auth, async (req, reply): Promise<CommandResponse> => {
    const command = await ctx.commands.create(authOf(req), req);
    reply.code(201);
    return { command };
  });

  app.get('/api/commands', auth, async (req): Promise<CommandsResponse> => {
    return ctx.commands.list(authOf(req).userId, req.query as Record<string, unknown>);
  });
}
