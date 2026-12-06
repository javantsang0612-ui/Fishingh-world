// The device WebSocket (/ws/device): one connection per paired mod. PROTOCOL.md section 2.

import type { FastifyInstance } from 'fastify';
import type { RawData, WebSocket } from 'ws';
import { z } from 'zod';
import type { Ctx } from './context.js';
import { broadcastDevice, deviceOf, requireDeviceAuth, type DeviceAuth } from './devices.js';
import { ingestFrame } from './ingest.js';
import { writeServerActivity } from './activityLog.js';
import { DECIMAL_RE } from './util.js';
import { WS_CLOSE, type DeviceServerFrame, type DeviceState } from '../../shared/api-types.js';

const MAX_QUEUED_FRAMES = 500;
const MAX_STATE_BYTES = 64 * 1024;
/** A revoked socket gets this long to take the 4401 close frame before it is cut. */
const REVOKE_GRACE_MS = 2000;

const optStr = (max: number) => z.string().max(max).nullish();
const decimalStr = z.string().regex(DECIMAL_RE);
const count = z.number().int().min(0).max(Number.MAX_SAFE_INTEGER);
const millis = z.number().min(0).max(1e15);

/** The state snapshot of PROTOCOL.md section 3. Unknown fields pass through untouched. */
const stateSchema = z.looseObject({
  inWorld: z.boolean(),
  server: optStr(255),
  player: optStr(64),
  mod: z.looseObject({
    enabled: z.boolean(),
    status: z.string().min(1).max(32),
    detail: optStr(500),
    message: optStr(1000),
    messageAt: millis.nullish(),
    error: optStr(1000),
  }),
  island: optStr(100),
  islandKind: optStr(32),
  inventory: z.looseObject({ used: count, total: count, free: count, fish: count }).nullish(),
  session: z
    .looseObject({
      id: z.string().min(1).max(80),
      startedAt: millis,
      durationSec: count,
      activeSec: count,
      idleSec: count,
      money: decimalStr,
      tokens: decimalStr,
      fish: count,
      sold: count,
      islandSwitches: count,
    })
    .nullish(),
  totals: z
    .looseObject({
      money: decimalStr,
      tokens: decimalStr,
      fish: count,
      sold: count,
      sessions: count,
      fishingSec: count,
    })
    .nullish(),
  lastCatchAt: millis.nullish(),
  screenshots: z.looseObject({ auto: z.boolean(), intervalSec: count, lastAt: millis.nullish() }).nullish(),
  scoreboard: z
    .looseObject({
      title: optStr(200),
      lines: z.array(z.string().max(300)).max(40).optional(),
      moneyLine: optStr(300),
      tokenLine: optStr(300),
      money: decimalStr.nullish(),
      tokens: decimalStr.nullish(),
      source: optStr(32),
    })
    .nullish(),
});

const helloSchema = z.looseObject({
  protocol: z.number().int().optional(),
  modVersion: z.string().max(40).optional(),
  installId: z.string().max(80).optional(),
  trackerId: z.string().max(80).optional(),
  lastCommandSeq: z.number().int().min(0).max(Number.MAX_SAFE_INTEGER).optional(),
  buffered: z.number().int().min(0).optional(),
});

const cmdStatusSchema = z.looseObject({
  id: z.string().min(1).max(64),
  status: z.enum(['received', 'executing', 'completed', 'failed']),
  message: z.string().max(2000).nullish(),
});

let nextConnId = 1;

class DeviceConn {
  /** Tells connections of the same device apart (a command belongs to the one it was sent on). */
  readonly id = nextConnId++;
  lastRecv: number;
  lastSent: number;
  /** Set when a newer connection of the same device took this one's place. */
  replaced = false;
  /** Set when the device's access was revoked: nothing it sends is handled any more. */
  revoked = false;
  private chain: Promise<void> = Promise.resolve();
  private queued = 0;

  constructor(
    readonly ws: WebSocket,
    readonly device: DeviceAuth,
    now: number,
  ) {
    this.lastRecv = now;
    this.lastSent = now;
  }

  /** Frames of one connection are handled one after the other, in the order they arrived. */
  enqueue(task: () => Promise<void>, onError: (err: unknown) => void): boolean {
    if (this.queued >= MAX_QUEUED_FRAMES) return false;
    this.queued++;
    this.chain = this.chain
      // Frames still waiting when the device was revoked are dropped.
      .then(() => (this.revoked ? undefined : task()))
      .catch(onError)
      .finally(() => {
        this.queued--;
      });
    return true;
  }

  drained(): Promise<void> {
    return this.chain;
  }
}

interface CachedState {
  state: DeviceState;
  stateAt: number;
  dirty: boolean;
  persistedAt: number;
}

export class DeviceHub {
  private readonly conns = new Map<string, DeviceConn>();
  private readonly states = new Map<string, CachedState>();
  private readonly offlineTimers = new Map<string, NodeJS.Timeout>();
  private readonly closing = new Set<Promise<void>>();
  private readonly lastSeenWritten = new Map<string, number>();
  /**
   * Devices revoked while this process runs. A socket whose token was checked just before the
   * revocation can still reach accept() after kick() found nothing to close; this catches it.
   */
  private readonly revokedIds = new Set<string>();
  private timer: NodeJS.Timeout | null = null;

  constructor(private readonly ctx: Ctx) {}

  start(): void {
    const every = Math.max(50, Math.min(1000, Math.floor(this.ctx.timings.heartbeatIdleMs / 4)));
    this.timer = setInterval(() => this.tick(), every);
    this.timer.unref();
  }

  isOnline(deviceId: string): boolean {
    const c = this.conns.get(deviceId);
    return c !== undefined && c.ws.readyState === c.ws.OPEN;
  }

  /** When the device last sent anything, while it is connected. */
  lastSeen(deviceId: string): number | undefined {
    const c = this.conns.get(deviceId);
    return c && c.ws.readyState === c.ws.OPEN ? c.lastRecv : undefined;
  }

  /** The newest state snapshot held in memory (newer than the database copy while the device is online). */
  cachedState(deviceId: string): { state: DeviceState; stateAt: number } | undefined {
    const s = this.states.get(deviceId);
    return s ? { state: s.state, stateAt: s.stateAt } : undefined;
  }

  /** The id of the device's open connection, or null when it is not connected. */
  connectionId(deviceId: string): number | null {
    const c = this.conns.get(deviceId);
    return c && c.ws.readyState === c.ws.OPEN ? c.id : null;
  }

  /** Sends a frame to the device. False when it is not connected. */
  send(deviceId: string, frame: DeviceServerFrame): boolean {
    const c = this.conns.get(deviceId);
    if (!c || c.ws.readyState !== c.ws.OPEN) return false;
    return this.sendTo(c, frame);
  }

  private sendTo(c: DeviceConn, frame: DeviceServerFrame): boolean {
    if (c.ws.readyState !== c.ws.OPEN) return false;
    try {
      c.ws.send(JSON.stringify(frame));
      c.lastSent = this.ctx.now();
      return true;
    } catch (err) {
      this.ctx.log.warn({ err, deviceId: c.device.id }, 'Could not send to the device');
      return false;
    }
  }

  sendToUser(userId: string, frame: DeviceServerFrame): void {
    for (const c of this.conns.values()) if (c.device.userId === userId) this.sendTo(c, frame);
  }

  /** Closes the device's socket with the given code. */
  kick(deviceId: string, code: number, reason: string): void {
    const c = this.conns.get(deviceId);
    if (!c) return;
    c.ws.close(code, reason);
    // A revoked peer that does not answer the close frame is cut after a short grace.
    if (c.revoked) setTimeout(() => c.ws.terminate(), REVOKE_GRACE_MS).unref();
  }

  /**
   * The device's token was revoked (call before the database update, then `kick`). Its open
   * socket stops being handled at once and is cut if the peer does not close it, and a socket
   * that passed the token check just before is refused when it arrives.
   */
  revoke(deviceId: string): void {
    this.revokedIds.add(deviceId);
    const c = this.conns.get(deviceId);
    if (c) c.revoked = true;
  }

  /** Takes back `revoke` when the database update failed. */
  unrevoke(deviceId: string): void {
    this.revokedIds.delete(deviceId);
    const c = this.conns.get(deviceId);
    if (c) c.revoked = false;
  }

  /** Closes a socket with 4401 and cuts it if the peer does not finish the close in time. */
  private closeRevoked(ws: WebSocket): void {
    ws.close(WS_CLOSE.UNAUTHORIZED, 'Access revoked');
    setTimeout(() => ws.terminate(), REVOKE_GRACE_MS).unref();
  }

  renamed(deviceId: string, name: string): void {
    const c = this.conns.get(deviceId);
    if (c) c.device.name = name;
  }

  register(app: FastifyInstance): void {
    app.get(
      '/ws/device',
      { websocket: true, preValidation: requireDeviceAuth(this.ctx) },
      (socket, req) => this.accept(socket, deviceOf(req)),
    );
  }

  private accept(ws: WebSocket, device: DeviceAuth): void {
    if (this.revokedIds.has(device.id)) {
      ws.on('error', (err) => this.ctx.log.debug({ err, deviceId: device.id }, 'Device socket error'));
      this.closeRevoked(ws);
      return;
    }
    const now = this.ctx.now();
    const conn = new DeviceConn(ws, { ...device }, now);
    const old = this.conns.get(device.id);
    if (old) {
      old.replaced = true;
      old.ws.close(WS_CLOSE.REPLACED, 'Connected elsewhere');
    }
    this.conns.set(device.id, conn);

    const onError = (err: unknown) => this.ctx.log.error({ err, deviceId: device.id }, 'Device frame failed');
    ws.on('message', (data, isBinary) => this.onMessage(conn, data, isBinary, onError));
    ws.on('error', (err) => this.ctx.log.debug({ err, deviceId: device.id }, 'Device socket error'));
    ws.on('close', () => {
      const done = conn
        .drained()
        .then(() => this.onClose(conn))
        .catch((err) => this.ctx.log.error({ err, deviceId: device.id }, 'Device close handling failed'));
      this.closing.add(done);
      void done.finally(() => this.closing.delete(done));
    });
    conn.enqueue(() => this.onOpen(conn, old !== undefined), onError);
  }

  private async onOpen(conn: DeviceConn, replacedOlder: boolean): Promise<void> {
    const { device } = conn;
    const now = this.ctx.now();
    const before = await this.ctx.db.one<{ last_seen_at: number | null }>(
      'SELECT last_seen_at FROM devices WHERE id = $1',
      [device.id],
    );
    await this.ctx.db.query('UPDATE devices SET last_seen_at = $2 WHERE id = $1', [device.id, now]);
    this.lastSeenWritten.set(device.id, now);

    // A short gap (a restart of either side, a network blip) is not announced on Discord.
    const pending = this.offlineTimers.get(device.id);
    if (pending) {
      clearTimeout(pending);
      this.offlineTimers.delete(device.id);
    }
    const lastSeen = before?.last_seen_at ?? null;
    const shortGap = pending !== undefined || (lastSeen !== null && now - lastSeen < this.ctx.timings.offlineNotifyMs);
    if (!replacedOlder) {
      await writeServerActivity(
        this.ctx,
        device,
        { uid: `srv:online:${now}`, kind: 'device_online', level: 'info', text: `${device.name} connected.` },
        !shortGap,
      );
    }
    await broadcastDevice(this.ctx, device.id);
  }

  private onMessage(conn: DeviceConn, data: RawData, isBinary: boolean, onError: (err: unknown) => void): void {
    // The ws library still delivers frames while our close handshake is under way (up to its
    // 30 s close timeout). A socket we are closing (revoked, replaced, refused) is not listened to.
    if (conn.revoked || conn.ws.readyState !== conn.ws.OPEN) return;
    conn.lastRecv = this.ctx.now();
    if (isBinary) return;
    let msg: unknown;
    try {
      msg = JSON.parse(data.toString());
    } catch {
      this.ctx.log.warn({ deviceId: conn.device.id }, 'Device sent a frame that is not JSON');
      return;
    }
    if (!msg || typeof msg !== 'object' || Array.isArray(msg)) return;
    const frame = msg as Record<string, unknown>;
    switch (frame.t) {
      case 'ping':
        this.sendTo(conn, {
          t: 'pong',
          ts: typeof frame.ts === 'number' ? frame.ts : 0,
          now: this.ctx.now(),
        });
        return;
      case 'pong':
        return;
      case 'hello':
      case 'state':
      case 'events':
      case 'cmd':
        if (!conn.enqueue(() => this.handle(conn, frame), onError)) {
          this.ctx.log.warn({ deviceId: conn.device.id }, 'Device sends faster than frames can be stored; closing');
          conn.ws.close(1013, 'Too many frames');
        }
        return;
      default:
        this.ctx.log.debug({ deviceId: conn.device.id, t: String(frame.t).slice(0, 32) }, 'Unknown device frame ignored');
    }
  }

  private async handle(conn: DeviceConn, frame: Record<string, unknown>): Promise<void> {
    switch (frame.t) {
      case 'hello':
        return this.onHello(conn, frame);
      case 'state':
        return this.onState(conn, frame);
      case 'events':
        return this.onEvents(conn, frame);
      case 'cmd':
        return this.onCmd(conn, frame);
    }
  }

  private async onHello(conn: DeviceConn, frame: Record<string, unknown>): Promise<void> {
    const { device } = conn;
    const parsed = helloSchema.safeParse(frame);
    const hello = parsed.success ? parsed.data : {};
    if (!parsed.success) this.ctx.log.warn({ deviceId: device.id }, 'Device sent a hello frame with wrong fields');
    if (hello.protocol !== undefined && hello.protocol !== 1) {
      this.ctx.log.warn({ deviceId: device.id, protocol: hello.protocol }, 'Device speaks another protocol version');
    }
    const now = this.ctx.now();
    // The mod refuses a command whose seq is not above the highest it has accepted, so our
    // counter must never be behind the mod's (it can be after a re-pairing or a restored database).
    await this.ctx.db.query(
      `UPDATE devices
          SET mod_version = COALESCE($2, mod_version),
              install_id = COALESCE($3, install_id),
              tracker_id = COALESCE($4, tracker_id),
              last_command_seq = GREATEST(last_command_seq, $5),
              last_seen_at = $6
        WHERE id = $1`,
      [device.id, hello.modVersion ?? null, hello.installId ?? null, hello.trackerId ?? null, hello.lastCommandSeq ?? 0, now],
    );
    this.sendTo(conn, {
      t: 'welcome',
      serverTime: this.ctx.now(),
      deviceId: device.id,
      deviceName: device.name,
      settings: await this.ctx.settings.modSettings(device.userId),
    });
    await broadcastDevice(this.ctx, device.id);
  }

  private async onState(conn: DeviceConn, frame: Record<string, unknown>): Promise<void> {
    const { device } = conn;
    const parsed = stateSchema.safeParse(frame.state);
    if (!parsed.success) {
      this.ctx.log.warn(
        { deviceId: device.id, issue: parsed.error.issues[0]?.path.join('.') },
        'Device sent a state snapshot with wrong fields; ignored',
      );
      return;
    }
    const state = parsed.data as DeviceState;
    if (JSON.stringify(state).length > MAX_STATE_BYTES) {
      this.ctx.log.warn({ deviceId: device.id }, 'Device sent a state snapshot that is too large; ignored');
      return;
    }
    const now = this.ctx.now();
    const prev = this.states.get(device.id);
    const entry: CachedState = { state, stateAt: now, dirty: true, persistedAt: prev?.persistedAt ?? 0 };
    this.states.set(device.id, entry);
    this.ctx.dash.broadcast(device.userId, { t: 'state', deviceId: device.id, state, stateAt: now });
    if (now - entry.persistedAt >= this.ctx.timings.statePersistMs) await this.persistState(device.id);
  }

  /** Writes the newest snapshot and the last-seen time to the database. */
  private async persistState(deviceId: string): Promise<void> {
    const entry = this.states.get(deviceId);
    const now = this.ctx.now();
    const seen = this.lastSeen(deviceId) ?? now;
    if (entry && entry.dirty) {
      entry.dirty = false;
      entry.persistedAt = now;
      await this.ctx.db.query('UPDATE devices SET state = $2::jsonb, state_at = $3, last_seen_at = $4 WHERE id = $1', [
        deviceId,
        JSON.stringify(entry.state),
        entry.stateAt,
        seen,
      ]);
    } else {
      await this.ctx.db.query('UPDATE devices SET last_seen_at = $2 WHERE id = $1', [deviceId, seen]);
    }
    this.lastSeenWritten.set(deviceId, now);
  }

  private async onEvents(conn: DeviceConn, frame: Record<string, unknown>): Promise<void> {
    const { device } = conn;
    if (!Array.isArray(frame.events)) return;
    let result;
    try {
      result = await ingestFrame(this.ctx, device, frame.events);
    } catch (err) {
      // Nothing of the frame was stored and no ack goes out. Closing makes the mod reconnect
      // and send its buffer again.
      this.ctx.log.error({ err, deviceId: device.id }, 'Could not store an events frame');
      conn.ws.close(1011, 'Could not store events');
      return;
    }
    // The transaction has committed: only now the ack.
    if (result.ackSeq !== null) this.sendTo(conn, { t: 'ack', seq: result.ackSeq });
  }

  private async onCmd(conn: DeviceConn, frame: Record<string, unknown>): Promise<void> {
    const parsed = cmdStatusSchema.safeParse(frame);
    if (!parsed.success) {
      this.ctx.log.warn({ deviceId: conn.device.id }, 'Device sent a cmd frame with wrong fields; ignored');
      return;
    }
    await this.ctx.commands.onDeviceStatus(conn.device.id, parsed.data.id, parsed.data.status, parsed.data.message ?? null);
  }

  private async onClose(conn: DeviceConn): Promise<void> {
    const { device } = conn;
    const current = this.conns.get(device.id) === conn;
    if (current) this.conns.delete(device.id);
    const now = this.ctx.now();

    // Commands sent over this socket can no longer report back.
    await this.ctx.commands.onDeviceDisconnected(device.id, conn.id);

    if (!current) return; // a newer connection is in place: the device is still online
    const entry = this.states.get(device.id);
    if (entry?.dirty) {
      entry.dirty = false;
      await this.ctx.db.query('UPDATE devices SET state = $2::jsonb, state_at = $3 WHERE id = $1', [
        device.id,
        JSON.stringify(entry.state),
        entry.stateAt,
      ]);
    }
    this.states.delete(device.id);
    await this.ctx.db.query('UPDATE devices SET last_seen_at = $2 WHERE id = $1', [device.id, conn.lastRecv]);
    this.lastSeenWritten.delete(device.id);

    if (this.ctx.shuttingDown) return; // the backend is stopping; the device did not go away
    const item = await writeServerActivity(
      this.ctx,
      device,
      { uid: `srv:offline:${now}`, kind: 'device_offline', level: 'warn', text: `${device.name} disconnected.` },
      false,
    );
    await broadcastDevice(this.ctx, device.id);
    if (item) {
      const timer = setTimeout(() => {
        this.offlineTimers.delete(device.id);
        if (!this.isOnline(device.id)) {
          void this.ctx.notifier.onActivity(device.userId, device.name, { ...item, ts: this.ctx.now() });
        }
      }, this.ctx.timings.offlineNotifyMs);
      timer.unref();
      this.offlineTimers.set(device.id, timer);
    }
  }

  /** Heartbeat and the periodic write of state and last-seen time. */
  private tick(): void {
    const now = this.ctx.now();
    const { heartbeatIdleMs, heartbeatDeadMs, statePersistMs } = this.ctx.timings;
    for (const c of this.conns.values()) {
      if (c.ws.readyState !== c.ws.OPEN) continue;
      if (now - c.lastRecv >= heartbeatDeadMs) {
        this.ctx.log.info({ deviceId: c.device.id }, 'Device sent nothing for too long; closing its socket');
        c.ws.terminate();
        continue;
      }
      if (now - c.lastSent >= heartbeatIdleMs) this.sendTo(c, { t: 'ping', ts: now });
      const written = this.lastSeenWritten.get(c.device.id) ?? 0;
      if (now - written >= statePersistMs) {
        this.lastSeenWritten.set(c.device.id, now);
        this.persistState(c.device.id).catch((err) =>
          this.ctx.log.error({ err, deviceId: c.device.id }, 'Could not store the device state'),
        );
      }
    }
  }

  /** Closes every device socket and waits until their close handling is done. */
  async stop(): Promise<void> {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    for (const t of this.offlineTimers.values()) clearTimeout(t);
    this.offlineTimers.clear();
    for (const c of this.conns.values()) c.ws.close(1001, 'Server is restarting');
    const deadline = Date.now() + 3000;
    while ((this.conns.size > 0 || this.closing.size > 0) && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 20));
      for (const c of this.conns.values()) if (Date.now() > deadline - 1500) c.ws.terminate();
    }
    await Promise.allSettled([...this.closing]);
  }
}
