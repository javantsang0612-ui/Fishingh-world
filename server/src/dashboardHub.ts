// The dashboard WebSocket (/ws/dashboard): live pushes to the signed-in owner's browser.
//
// Authenticated by the session cookie, refused for a foreign Origin, closed with 4401 when the
// session ends. Heartbeat as on the device socket: ping after 10 s of silence, pong back, a
// socket that delivered nothing for 30 s is dropped.

import type { FastifyInstance, FastifyRequest } from 'fastify';
import type { RawData, WebSocket } from 'ws';
import type { Ctx } from './context.js';
import { resolveDevice, type DeviceRow } from './devices.js';
import { buildOverview, liveTotals } from './read.js';
import { originMatches } from './security.js';
import { HttpError } from './util.js';
import { WS_CLOSE, type DashboardServerMessage } from '../../shared/api-types.js';

const MAX_CLIENT_MESSAGE_BYTES = 16 * 1024;
const MAX_PENDING = 500;

interface DashConn {
  ws: WebSocket;
  userId: string;
  sessionKey: string;
  tz: string;
  lastRecv: number;
  lastSent: number;
  lastSessionCheck: number;
  /** Pushes that arrive before the init message went out wait here. */
  pending: string[] | null;
}

interface Accepted {
  userId: string;
  sessionKey: string;
  tz: string;
  device: DeviceRow | null;
}

const accepted = new WeakMap<FastifyRequest, Accepted>();

export class DashboardHub {
  private readonly conns = new Set<DashConn>();
  private readonly totalsTimers = new Map<string, NodeJS.Timeout>();
  private timer: NodeJS.Timeout | null = null;

  constructor(private readonly ctx: Ctx) {}

  start(): void {
    const every = Math.max(50, Math.min(1000, Math.floor(this.ctx.timings.heartbeatIdleMs / 4)));
    this.timer = setInterval(() => this.tick(), every);
    this.timer.unref();
  }

  get connectionCount(): number {
    return this.conns.size;
  }

  register(app: FastifyInstance): void {
    const check = async (req: FastifyRequest): Promise<void> => {
      // A browser always sends Origin on a WebSocket handshake. Another site's page could open
      // this socket with the owner's cookie, so the Origin must be ours.
      const origin = req.headers.origin;
      if (typeof origin !== 'string' || !originMatches(this.ctx.config, req, origin)) {
        throw new HttpError(403, 'Request refused: wrong origin.');
      }
      const auth = await this.ctx.auth.authenticate(req);
      if (!auth) throw new HttpError(401, 'Not signed in.');
      const q = req.query as Record<string, unknown>;
      accepted.set(req, {
        userId: auth.userId,
        sessionKey: auth.sessionKey,
        tz: await this.ctx.settings.timezoneFor(auth.userId, q.tz),
        device: await resolveDevice(this.ctx, auth.userId, q.deviceId),
      });
    };
    app.get('/ws/dashboard', { websocket: true, preValidation: check }, (socket, req) => {
      const a = accepted.get(req);
      if (!a) {
        socket.close(WS_CLOSE.UNAUTHORIZED, 'Not signed in');
        return;
      }
      this.accept(socket, a);
    });
  }

  private accept(ws: WebSocket, a: Accepted): void {
    const now = this.ctx.now();
    const conn: DashConn = {
      ws,
      userId: a.userId,
      sessionKey: a.sessionKey,
      tz: a.tz,
      lastRecv: now,
      lastSent: now,
      lastSessionCheck: now,
      pending: [],
    };
    this.conns.add(conn);
    ws.on('message', (data, isBinary) => this.onMessage(conn, data, isBinary));
    ws.on('error', (err) => this.ctx.log.debug({ err }, 'Dashboard socket error'));
    ws.on('close', () => this.conns.delete(conn));

    buildOverview(this.ctx, a.userId, a.device, a.tz)
      .then((overview) => {
        const waiting = conn.pending ?? [];
        conn.pending = null;
        this.sendRaw(conn, JSON.stringify({ t: 'init', overview } satisfies DashboardServerMessage));
        for (const raw of waiting) this.sendRaw(conn, raw);
      })
      .catch((err) => {
        this.ctx.log.error({ err }, 'Could not build the first dashboard message');
        ws.close(1011, 'Server error');
      });
  }

  private onMessage(conn: DashConn, data: RawData, isBinary: boolean): void {
    conn.lastRecv = this.ctx.now();
    if (isBinary) return;
    const text = data.toString();
    if (text.length > MAX_CLIENT_MESSAGE_BYTES) {
      conn.ws.close(1009, 'Message too large');
      return;
    }
    let msg: unknown;
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (!msg || typeof msg !== 'object') return;
    const m = msg as Record<string, unknown>;
    if (m.t === 'ping') {
      this.sendRaw(
        conn,
        JSON.stringify({ t: 'pong', ts: typeof m.ts === 'number' ? m.ts : 0, now: this.ctx.now() } satisfies DashboardServerMessage),
      );
    }
    // pong and anything unknown: receiving it was the point
  }

  private sendRaw(conn: DashConn, raw: string): void {
    if (conn.ws.readyState !== conn.ws.OPEN) return;
    try {
      conn.ws.send(raw);
      conn.lastSent = this.ctx.now();
    } catch (err) {
      this.ctx.log.debug({ err }, 'Could not send to a dashboard');
    }
  }

  private deliver(conn: DashConn, raw: string): void {
    if (conn.pending) {
      if (conn.pending.length < MAX_PENDING) conn.pending.push(raw);
      return;
    }
    this.sendRaw(conn, raw);
  }

  /** Sends a message to every open dashboard of the user. */
  broadcast(userId: string, msg: DashboardServerMessage): void {
    let raw: string | null = null;
    for (const conn of this.conns) {
      if (conn.userId !== userId) continue;
      raw ??= JSON.stringify(msg);
      this.deliver(conn, raw);
    }
  }

  /** New samples were stored: push fresh totals shortly (once, however many frames arrive). */
  scheduleTotals(userId: string, deviceId: string): void {
    const key = `${userId}:${deviceId}`;
    if (this.totalsTimers.has(key)) return;
    const timer = setTimeout(() => {
      this.totalsTimers.delete(key);
      this.pushTotals(userId, deviceId).catch((err) => this.ctx.log.error({ err }, 'Could not push totals'));
    }, this.ctx.timings.totalsPushDelayMs);
    timer.unref();
    this.totalsTimers.set(key, timer);
  }

  private async pushTotals(userId: string, deviceId: string): Promise<void> {
    // "Today" depends on each dashboard's time zone.
    const byTz = new Map<string, DashConn[]>();
    for (const conn of this.conns) {
      if (conn.userId !== userId) continue;
      const list = byTz.get(conn.tz) ?? [];
      list.push(conn);
      byTz.set(conn.tz, list);
    }
    for (const [tz, conns] of byTz) {
      const totals = await liveTotals(this.ctx, deviceId, tz);
      const raw = JSON.stringify({ t: 'totals', deviceId, ...totals } satisfies DashboardServerMessage);
      for (const conn of conns) this.deliver(conn, raw);
    }
  }

  /** The session ended (sign-out, expiry): its dashboards are closed. */
  closeSession(sessionKey: string): void {
    for (const conn of this.conns) {
      if (conn.sessionKey === sessionKey) conn.ws.close(WS_CLOSE.UNAUTHORIZED, 'Session ended');
    }
  }

  /** Closes every dashboard of the user, except those of one session (if given). */
  closeUser(userId: string, exceptSessionKey: string | null): void {
    for (const conn of this.conns) {
      if (conn.userId === userId && conn.sessionKey !== exceptSessionKey) {
        conn.ws.close(WS_CLOSE.UNAUTHORIZED, 'Session ended');
      }
    }
  }

  private tick(): void {
    const now = this.ctx.now();
    const { heartbeatIdleMs, heartbeatDeadMs, sessionTouchMs } = this.ctx.timings;
    for (const conn of this.conns) {
      if (conn.ws.readyState !== conn.ws.OPEN) continue;
      if (now - conn.lastRecv >= heartbeatDeadMs) {
        conn.ws.terminate();
        continue;
      }
      if (now - conn.lastSent >= heartbeatIdleMs) {
        this.sendRaw(conn, JSON.stringify({ t: 'ping', ts: now } satisfies DashboardServerMessage));
      }
      // An open dashboard counts as use of the session (the idle expiry slides), but the session
      // must still exist: signed out elsewhere, expired or past its maximum age means closed.
      if (now - conn.lastSessionCheck >= sessionTouchMs) {
        conn.lastSessionCheck = now;
        this.ctx.auth
          .checkSession(conn.sessionKey)
          .then((auth) => {
            if (!auth) conn.ws.close(WS_CLOSE.UNAUTHORIZED, 'Session ended');
          })
          .catch((err) => this.ctx.log.error({ err }, 'Could not check a dashboard session'));
      }
    }
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    for (const t of this.totalsTimers.values()) clearTimeout(t);
    this.totalsTimers.clear();
    for (const conn of this.conns) conn.ws.close(1001, 'Server is restarting');
  }
}
