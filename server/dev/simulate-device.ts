/**
 * DEVELOPMENT AND TEST TOOL. NOT PART OF THE PRODUCT.
 *
 * A stand-in for the Minecraft mod: it pairs with a code and then talks to the backend the way
 * docs/PROTOCOL.md describes (hello, state snapshots, events with a buffer that is sent again
 * until acknowledged, command handling with replay protection, screenshot uploads of a generated
 * test-pattern JPEG).
 *
 * Everything it reports is invented by this file. It exists so the backend and the website can
 * be developed and tested without a running game. Production code never imports it and it is
 * not part of the build output (see tsconfig.build.json).
 *
 * Use from the command line:
 *
 *   npm run simulate -- --url http://localhost:8080 --code K7QM-2XPD [--name "Simulator"] [--fast]
 *
 * The first run pairs and stores the device token in dev/.sim-device.json (git-ignored); later
 * runs reuse it, so no code is needed. --fast makes samples and screenshots come much more often.
 *
 * The tests import the SimulatedDevice class and drive it step by step.
 */

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { EventEmitter } from 'node:events';
import WebSocket from 'ws';
import type {
  CommandType,
  DeviceEvent,
  DeviceServerFrame,
  DeviceState,
  ModSettings,
  PairResponse,
  ScreenshotMeta,
} from '../../shared/api-types.js';

export interface DeviceCredentials {
  baseUrl: string;
  deviceId: string;
  token: string;
  installId: string;
  trackerId: string;
}

export interface SimOptions {
  modVersion?: string;
  /**
   * auto: answer commands like the mod (received, executing, completed).
   * manual: only record them; the caller reports statuses with reportCommand().
   */
  commandMode?: 'auto' | 'manual';
  /** How long an automatic command stays in "executing". */
  commandDelayMs?: number;
  /** Send pings and close a silent socket, as PROTOCOL.md section 2 says. Default true. */
  heartbeat?: boolean;
  /** Answer the backend's pings. Default true; false imitates a frozen client. */
  answerPings?: boolean;
  log?: (line: string) => void;
}

type CmdFrame = Extract<DeviceServerFrame, { t: 'cmd' }>;

const wait = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

function wsUrl(baseUrl: string, pathname: string): string {
  const u = new URL(pathname, baseUrl);
  u.protocol = u.protocol === 'https:' ? 'wss:' : 'ws:';
  return u.toString();
}

// ---------------------------------------------------------------------------------------------
// A tiny baseline JPEG writer for the test pattern.
// Every 8x8 block is one flat colour, so only the DC coefficient of each block is coded.
// ---------------------------------------------------------------------------------------------

const DC_BITS = [0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0];
const DC_VALS = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];
// Two symbols: end of block (0x00) and a zero run (0xF0). Only end of block is ever written.
const AC_BITS = [0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
const AC_VALS = [0x00, 0xf0];

function huffmanCodes(bits: number[], vals: number[]): Map<number, { code: number; len: number }> {
  const out = new Map<number, { code: number; len: number }>();
  let code = 0;
  let k = 0;
  for (let len = 1; len <= 16; len++) {
    for (let i = 0; i < bits[len - 1]!; i++) out.set(vals[k++]!, { code: code++, len });
    code <<= 1;
  }
  return out;
}

class BitWriter {
  private readonly bytes: number[] = [];
  private acc = 0;
  private n = 0;

  write(value: number, len: number): void {
    for (let i = len - 1; i >= 0; i--) {
      this.acc = (this.acc << 1) | ((value >> i) & 1);
      if (++this.n === 8) this.flushByte();
    }
  }

  private flushByte(): void {
    this.bytes.push(this.acc);
    if (this.acc === 0xff) this.bytes.push(0x00); // byte stuffing
    this.acc = 0;
    this.n = 0;
  }

  finish(): Buffer {
    while (this.n !== 0) this.write(1, 1); // pad with ones
    return Buffer.from(this.bytes);
  }
}

/** Encodes a grid of blocks (each an RGB colour) as a JPEG of blocksX*8 by blocksY*8 pixels. */
function encodeBlockJpeg(blocksX: number, blocksY: number, colorAt: (bx: number, by: number) => [number, number, number]): Buffer {
  const width = blocksX * 8;
  const height = blocksY * 8;
  const seg = (marker: number, body: number[]) =>
    Buffer.from([0xff, marker, ((body.length + 2) >> 8) & 0xff, (body.length + 2) & 0xff, ...body]);

  const head = Buffer.concat([
    Buffer.from([0xff, 0xd8]),
    seg(0xe0, [0x4a, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00]),
    // One quantisation table, every entry 8: a flat block's DC value is then (pixel - 128).
    seg(0xdb, [0x00, ...new Array<number>(64).fill(8)]),
    seg(0xc0, [8, height >> 8, height & 0xff, width >> 8, width & 0xff, 3, 1, 0x11, 0, 2, 0x11, 0, 3, 0x11, 0]),
    seg(0xc4, [0x00, ...DC_BITS, ...DC_VALS]),
    seg(0xc4, [0x10, ...AC_BITS, ...AC_VALS]),
    seg(0xda, [3, 1, 0x00, 2, 0x00, 3, 0x00, 0, 63, 0]),
  ]);

  const dc = huffmanCodes(DC_BITS, DC_VALS);
  const eob = huffmanCodes(AC_BITS, AC_VALS).get(0x00)!;
  const bits = new BitWriter();
  const prev = [0, 0, 0];
  const clamp = (v: number) => Math.max(-128, Math.min(127, Math.round(v)));
  for (let by = 0; by < blocksY; by++) {
    for (let bx = 0; bx < blocksX; bx++) {
      const [r, g, b] = colorAt(bx, by);
      const ycc = [
        clamp(0.299 * r + 0.587 * g + 0.114 * b - 128),
        clamp(-0.168736 * r - 0.331264 * g + 0.5 * b),
        clamp(0.5 * r - 0.418688 * g - 0.081312 * b),
      ];
      for (let c = 0; c < 3; c++) {
        const diff = ycc[c]! - prev[c]!;
        prev[c] = ycc[c]!;
        const abs = Math.abs(diff);
        const cat = abs === 0 ? 0 : 32 - Math.clz32(abs);
        const h = dc.get(cat)!;
        bits.write(h.code, h.len);
        if (cat > 0) bits.write(diff >= 0 ? diff : diff + (1 << cat) - 1, cat);
        bits.write(eob.code, eob.len);
      }
    }
  }
  return Buffer.concat([head, bits.finish(), Buffer.from([0xff, 0xd9])]);
}

// 3x5 glyphs for the text on the test pattern.
const GLYPHS: Record<string, string[]> = {
  '0': ['111', '101', '101', '101', '111'],
  '1': ['010', '110', '010', '010', '111'],
  '2': ['111', '001', '111', '100', '111'],
  '3': ['111', '001', '111', '001', '111'],
  '4': ['101', '101', '111', '001', '001'],
  '5': ['111', '100', '111', '001', '111'],
  '6': ['111', '100', '111', '101', '111'],
  '7': ['111', '001', '010', '010', '010'],
  '8': ['111', '101', '111', '101', '111'],
  '9': ['111', '101', '111', '001', '111'],
  ':': ['000', '010', '000', '010', '000'],
  '-': ['000', '000', '111', '000', '000'],
  '#': ['101', '111', '101', '111', '101'],
  ' ': ['000', '000', '000', '000', '000'],
};

/**
 * A 1280x720 test pattern: colour bars, a grey ramp, the time (UTC) and a running number, drawn
 * with 8-pixel blocks. Clearly not a game screenshot.
 */
export function testPatternJpeg(takenAt: number, counter: number): Buffer {
  const BX = 160;
  const BY = 90;
  const bars: [number, number, number][] = [
    [235, 235, 235],
    [235, 235, 16],
    [16, 235, 235],
    [16, 235, 16],
    [235, 16, 235],
    [235, 16, 16],
    [16, 16, 235],
    [16, 16, 16],
  ];
  const lines = [new Date(takenAt).toISOString().slice(0, 19).replace('T', ' '), `#${counter}`];
  const lit = new Set<string>();
  lines.forEach((line, row) => {
    const scale = 2;
    let x = 4;
    const y = 58 + row * 14;
    for (const ch of line) {
      const g = GLYPHS[ch] ?? GLYPHS[' ']!;
      g.forEach((bitsRow, gy) => {
        [...bitsRow].forEach((bit, gx) => {
          if (bit !== '1') return;
          for (let sy = 0; sy < scale; sy++) for (let sx = 0; sx < scale; sx++) lit.add(`${x + gx * scale + sx},${y + gy * scale + sy}`);
        });
      });
      x += 4 * scale;
    }
  });
  return encodeBlockJpeg(BX, BY, (bx, by) => {
    if (by < 40) return bars[Math.floor((bx * bars.length) / BX)]!;
    if (by < 50) {
      const v = Math.round((bx / (BX - 1)) * 255);
      return [v, v, v];
    }
    return lit.has(`${bx},${by}`) ? [16, 220, 160] : [18, 22, 28];
  });
}

// ---------------------------------------------------------------------------------------------
// The simulated device
// ---------------------------------------------------------------------------------------------

export class SimulatedDevice extends EventEmitter {
  readonly creds: DeviceCredentials;
  private readonly opts: Required<Omit<SimOptions, 'log'>> & { log: (line: string) => void };
  private ws: WebSocket | null = null;
  private heartbeatTimer: NodeJS.Timeout | null = null;
  private lastSent = 0;
  private lastRecv = 0;

  /** Seq of the next event. Lives as long as the installation. */
  nextSeq = 1;
  /** Events the backend has not acknowledged yet, oldest first. */
  buffer: DeviceEvent[] = [];
  /** Acks to ignore from now on: imitates an ack lost on the way. */
  dropAcks = 0;
  /** Every frame the backend sent, in order. */
  readonly frames: DeviceServerFrame[] = [];
  /** Every command frame received, including replays. */
  readonly commands: CmdFrame[] = [];
  /** Settings from the last welcome or settings frame. */
  settings: ModSettings | null = null;
  /** Offset of the backend's clock to ours, from the last welcome. */
  clockOffset = 0;
  lastCommandSeq = 0;
  readonly seenCommandIds = new Set<string>();
  private busyWith: string | null = null;
  /** Code and reason of the last close. */
  lastClose: { code: number; reason: string } | null = null;

  // The invented world.
  enabled = false;
  paused = false;
  money = 0n;
  tokens = 0n;
  fish = 0;
  sold = 0;
  fishingSec = 0;
  sessionsCount = 0;
  invFish = 0;
  island = 'Sakura Island';
  session: { id: string; startedAt: number; activeSec: number; idleSec: number; money: bigint; tokens: bigint; fish: number; sold: number; islandSwitches: number } | null = null;
  autoScreenshots = true;
  screenshotIntervalSec = 1200;
  lastScreenshotAt: number | null = null;
  lastCatchAt: number | null = null;
  private shotCounter = 0;
  private autoTimer: NodeJS.Timeout | null = null;
  private reconnect = false;
  private backoff = 1000;

  constructor(creds: DeviceCredentials, opts: SimOptions = {}) {
    super();
    this.creds = creds;
    this.opts = {
      modVersion: opts.modVersion ?? '0.0.0-sim',
      commandMode: opts.commandMode ?? 'auto',
      commandDelayMs: opts.commandDelayMs ?? 400,
      heartbeat: opts.heartbeat ?? true,
      answerPings: opts.answerPings ?? true,
      log: opts.log ?? (() => undefined),
    };
  }

  /** POST /api/device/pair. Returns credentials with fresh install and tracker ids. */
  static async pair(baseUrl: string, code: string, name = 'Simulator', modVersion = '0.0.0-sim'): Promise<DeviceCredentials> {
    const res = await fetch(new URL('/api/device/pair', baseUrl), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code, name, modVersion }),
    });
    const body = (await res.json()) as PairResponse & { error?: string };
    if (!res.ok) throw new Error(`Pairing failed (${res.status}): ${body.error ?? 'unknown error'}`);
    return {
      baseUrl,
      deviceId: body.deviceId,
      token: body.token,
      installId: crypto.randomUUID(),
      trackerId: crypto.randomUUID(),
    };
  }

  get connected(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }

  private now(): number {
    return Date.now();
  }

  /** Opens the socket, sends hello and resolves with the welcome frame. Rejects when refused. */
  connect(timeoutMs = 5000): Promise<Extract<DeviceServerFrame, { t: 'welcome' }>> {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl(this.creds.baseUrl, '/ws/device'), {
        headers: { Authorization: `Bearer ${this.creds.token}` },
      });
      this.ws = ws;
      let settled = false;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        ws.terminate();
        reject(new Error('No welcome from the backend in time.'));
      }, timeoutMs);
      const fail = (err: Error) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        reject(err);
      };
      ws.on('unexpected-response', (req, res) => {
        // With this listener ws leaves the request to us: end it, and treat it like a close.
        const status = res.statusCode ?? 0;
        res.resume();
        req.destroy();
        if (this.ws === ws) this.ws = null;
        this.lastClose = { code: status === 401 ? 4401 : 1006, reason: `HTTP ${status}` };
        fail(Object.assign(new Error(`The backend refused the connection (HTTP ${status}).`), { status }));
        if (this.reconnect) void this.reconnectLater(status === 401 ? 4401 : 1006);
      });
      ws.on('error', (err) => fail(err));
      ws.on('open', () => {
        this.lastSent = this.lastRecv = this.now();
        this.send({
          t: 'hello',
          protocol: 1,
          modVersion: this.opts.modVersion,
          installId: this.creds.installId,
          trackerId: this.creds.trackerId,
          lastCommandSeq: this.lastCommandSeq,
          buffered: this.buffer.length,
        });
        if (this.opts.heartbeat) this.startHeartbeat();
      });
      ws.on('message', (data) => {
        this.lastRecv = this.now();
        let frame: DeviceServerFrame;
        try {
          frame = JSON.parse(data.toString()) as DeviceServerFrame;
        } catch {
          return;
        }
        this.frames.push(frame);
        this.onFrame(frame);
        if (frame.t === 'welcome' && !settled) {
          settled = true;
          clearTimeout(timer);
          resolve(frame);
        }
      });
      ws.on('close', (code, reason) => {
        this.lastClose = { code, reason: reason.toString() };
        if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
        this.heartbeatTimer = null;
        if (this.ws === ws) this.ws = null;
        this.busyWith = null;
        this.opts.log(`socket closed (${code} ${reason.toString()})`);
        this.emit('close', code, reason.toString());
        fail(new Error(`Socket closed before the welcome (${code}).`));
        if (this.reconnect) void this.reconnectLater(code);
      });
    });
  }

  private startHeartbeat(): void {
    this.heartbeatTimer = setInterval(() => {
      const now = this.now();
      if (now - this.lastRecv > 30_000) {
        this.ws?.terminate();
        return;
      }
      if (now - this.lastSent > 10_000) this.send({ t: 'ping', ts: now });
    }, 1000);
    this.heartbeatTimer.unref();
  }

  /** Reconnects as the mod does: 1 s, 2 s, 4 s ... up to 60 s, each with 25 % jitter. */
  private async reconnectLater(code: number): Promise<void> {
    if (code === 4401) {
      this.opts.log('access revoked: not reconnecting');
      this.reconnect = false;
      this.emit('revoked');
      return;
    }
    const delay = this.backoff * (0.75 + Math.random() * 0.5);
    this.backoff = Math.min(60_000, this.backoff * 2);
    await wait(delay);
    if (!this.reconnect) return;
    const openedAt = Date.now();
    try {
      await this.connect();
      this.opts.log('reconnected');
      setTimeout(() => {
        if (this.connected && Date.now() - openedAt >= 30_000) this.backoff = 1000;
      }, 30_000).unref();
      await this.flush().catch(() => undefined);
    } catch {
      // the close or refusal handler of that attempt schedules the next one
    }
  }

  /** Closes the socket and resolves when it is closed. */
  close(code = 1000): Promise<void> {
    this.reconnect = false;
    const ws = this.ws;
    if (!ws || ws.readyState === WebSocket.CLOSED) return Promise.resolve();
    return new Promise((resolve) => {
      ws.once('close', () => resolve());
      ws.close(code);
    });
  }

  /** Cuts the connection without a close frame, like a lost network. */
  drop(): Promise<void> {
    const ws = this.ws;
    if (!ws || ws.readyState === WebSocket.CLOSED) return Promise.resolve();
    return new Promise((resolve) => {
      ws.once('close', () => resolve());
      ws.terminate();
    });
  }

  send(frame: Record<string, unknown>): boolean {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return false;
    this.ws.send(JSON.stringify(frame));
    this.lastSent = this.now();
    return true;
  }

  private onFrame(frame: DeviceServerFrame): void {
    switch (frame.t) {
      case 'welcome':
        this.settings = frame.settings;
        this.clockOffset = frame.serverTime - this.now();
        this.applySettings(frame.settings);
        break;
      case 'settings':
        this.settings = frame.settings;
        this.applySettings(frame.settings);
        break;
      case 'ack':
        if (this.dropAcks > 0) {
          this.dropAcks--;
          break;
        }
        this.buffer = this.buffer.filter((e) => e.seq > frame.seq);
        this.emit('ack', frame.seq);
        break;
      case 'ping':
        if (this.opts.answerPings) this.send({ t: 'pong', ts: frame.ts, now: this.now() });
        break;
      case 'pong':
        break;
      case 'cmd':
        this.commands.push(frame);
        this.emit('cmd', frame);
        if (this.opts.commandMode === 'auto') void this.handleCommand(frame);
        break;
    }
  }

  private applySettings(s: ModSettings): void {
    this.autoScreenshots = s.autoScreenshots;
    this.screenshotIntervalSec = s.screenshotIntervalSec;
  }

  // ---- events ---------------------------------------------------------------------------------

  /** Puts an event into the buffer (it is sent by flush()). */
  addEvent(type: string, data: Record<string, unknown>, ts: number = this.now()): DeviceEvent {
    const seq = this.nextSeq++;
    const event: DeviceEvent = { id: `${this.creds.installId}:${seq}`, seq, ts, type, data };
    this.buffer.push(event);
    return event;
  }

  /** Sends one events frame as it is, without touching the buffer. */
  sendEvents(events: DeviceEvent[]): boolean {
    return this.send({ t: 'events', events });
  }

  /**
   * Sends everything in the buffer, oldest first, at most 100 events per frame, and waits for
   * each ack. Resolves when the buffer is empty; rejects when an ack does not come.
   */
  async flush(ackTimeoutMs = 5000): Promise<void> {
    while (this.buffer.length > 0) {
      if (!this.connected) throw new Error('Not connected.');
      const frame = this.buffer.slice(0, 100);
      const highest = frame[frame.length - 1]!.seq;
      await new Promise<void>((resolve, reject) => {
        const timer = setTimeout(() => {
          cleanup();
          reject(new Error(`No ack for seq ${highest}.`));
        }, ackTimeoutMs);
        const onAck = (seq: number) => {
          if (seq < highest) return;
          cleanup();
          resolve();
        };
        const onClose = () => {
          cleanup();
          reject(new Error('Socket closed while waiting for an ack.'));
        };
        const cleanup = () => {
          clearTimeout(timer);
          this.off('ack', onAck);
          this.off('close', onClose);
        };
        this.on('ack', onAck);
        this.on('close', onClose);
        if (!this.sendEvents(frame)) {
          cleanup();
          reject(new Error('Not connected.'));
        }
      });
    }
  }

  sampleData(): Record<string, unknown> {
    return {
      trackerId: this.creds.trackerId,
      money: this.money.toString(),
      tokens: this.tokens.toString(),
      fish: this.fish,
      sold: this.sold,
      fishingSec: this.fishingSec,
      sessionId: this.session?.id ?? null,
      status: this.status(),
      island: this.island,
      invUsed: 9 + this.invFish,
      invTotal: 36,
    };
  }

  sessionData(endedAt: number | null = null, endReason: string | null = null): Record<string, unknown> {
    const s = this.session!;
    return {
      sessionId: s.id,
      startedAt: s.startedAt,
      endedAt,
      durationSec: s.activeSec + s.idleSec,
      activeSec: s.activeSec,
      idleSec: s.idleSec,
      money: s.money.toString(),
      tokens: s.tokens.toString(),
      fish: s.fish,
      sold: s.sold,
      islandSwitches: s.islandSwitches,
      endReason,
    };
  }

  activity(kind: string, level: 'info' | 'warn' | 'error', text: string, extra?: Record<string, unknown>): DeviceEvent {
    return this.addEvent('activity', { kind, level, text, ...(extra ? { extra } : {}) });
  }

  chat(kind: 'player' | 'system' | 'mod', sender: string | null, text: string): DeviceEvent {
    return this.addEvent('chat', { kind, sender, text, spans: [{ text }] });
  }

  // ---- state ----------------------------------------------------------------------------------

  status(): string {
    if (!this.enabled) return 'off';
    return this.paused ? 'paused' : 'fishing';
  }

  stateSnapshot(): DeviceState {
    const s = this.session;
    return {
      inWorld: true,
      server: 'sim.example.net',
      player: 'SimPlayer',
      mod: {
        enabled: this.enabled,
        status: this.status(),
        detail: this.enabled ? (this.paused ? 'Paused' : 'Fishing') : 'Off',
        message: null,
        messageAt: null,
        error: null,
      },
      island: this.island,
      islandKind: 'shore',
      inventory: { used: 9 + this.invFish, total: 36, free: 27 - this.invFish, fish: this.invFish },
      session: s
        ? {
            id: s.id,
            startedAt: s.startedAt,
            durationSec: s.activeSec + s.idleSec,
            activeSec: s.activeSec,
            idleSec: s.idleSec,
            money: s.money.toString(),
            tokens: s.tokens.toString(),
            fish: s.fish,
            sold: s.sold,
            islandSwitches: s.islandSwitches,
          }
        : null,
      totals: {
        money: this.money.toString(),
        tokens: this.tokens.toString(),
        fish: this.fish,
        sold: this.sold,
        sessions: this.sessionsCount,
        fishingSec: this.fishingSec,
      },
      lastCatchAt: this.lastCatchAt,
      screenshots: { auto: this.autoScreenshots, intervalSec: this.screenshotIntervalSec, lastAt: this.lastScreenshotAt },
      scoreboard: {
        title: 'SIMULATOR',
        lines: [`Money Made: $${this.money}`, `Tokens: ${this.tokens}`],
        moneyLine: `Money Made: $${this.money}`,
        tokenLine: `Tokens: ${this.tokens}`,
        money: this.money.toString(),
        tokens: this.tokens.toString(),
        source: 'scoreboard',
      },
    };
  }

  sendState(state: DeviceState | Record<string, unknown> = this.stateSnapshot()): boolean {
    return this.send({ t: 'state', ts: this.now(), state });
  }

  // ---- commands -------------------------------------------------------------------------------

  /** Sends a cmd status frame, for manual command mode. */
  reportCommand(id: string, status: 'received' | 'executing' | 'completed' | 'failed', message?: string): boolean {
    return this.send({ t: 'cmd', id, status, ...(message !== undefined ? { message } : {}), ts: this.now() });
  }

  /** What the mod does with a command: PROTOCOL.md section 4. */
  private async handleCommand(cmd: CmdFrame): Promise<void> {
    // 1. Replay protection.
    const serverNow = this.now() + this.clockOffset;
    if (this.seenCommandIds.has(cmd.id)) return void this.reportCommand(cmd.id, 'failed', 'This command was already handled.');
    if (cmd.seq <= this.lastCommandSeq) return void this.reportCommand(cmd.id, 'failed', 'This command is older than one already handled.');
    if (cmd.expiresAt < serverNow) return void this.reportCommand(cmd.id, 'failed', 'This command arrived too late.');
    this.seenCommandIds.add(cmd.id);
    this.lastCommandSeq = cmd.seq;

    // 2. Received, at once.
    this.reportCommand(cmd.id, 'received');
    // One command at a time; stop is always accepted.
    if (this.busyWith && cmd.type !== 'stop') {
      this.reportCommand(cmd.id, 'failed', 'Still busy with the previous command.');
      return;
    }
    this.busyWith = cmd.id;
    // 3. Run it.
    this.reportCommand(cmd.id, 'executing');
    try {
      await wait(this.opts.commandDelayMs);
      const message = await this.execute(cmd.type, cmd.args, cmd.id);
      this.reportCommand(cmd.id, 'completed', message);
    } catch (err) {
      this.reportCommand(cmd.id, 'failed', (err as Error).message);
    } finally {
      if (this.busyWith === cmd.id) this.busyWith = null;
      this.sendState();
      void this.flush().catch(() => undefined);
    }
  }

  private async execute(type: CommandType, args: Record<string, unknown>, commandId: string): Promise<string> {
    switch (type) {
      case 'start':
        if (this.enabled) return 'Already running.';
        this.startFishing();
        return 'Fishing started.';
      case 'stop':
        if (!this.enabled) return 'Already off.';
        this.stopFishing('Stopped from the dashboard');
        return 'Stopped.';
      case 'pause':
        if (!this.enabled) throw new Error('Not running.');
        this.paused = true;
        this.activity('paused', 'info', 'Paused from the dashboard.');
        return 'Paused.';
      case 'resume':
        if (!this.enabled || !this.paused) throw new Error('Not paused.');
        this.paused = false;
        this.activity('resumed', 'info', 'Resumed from the dashboard.');
        return 'Running again.';
      case 'restart':
        if (this.enabled) this.stopFishing('Restarted from the dashboard');
        this.startFishing();
        return 'Restarted.';
      case 'sell':
        return this.sell();
      case 'return_to_spot':
        return 'Back at the fishing spot.';
      case 'screenshot': {
        const id = await this.uploadScreenshot({ reason: 'manual', commandId });
        return `Screenshot uploaded (${id}).`;
      }
      case 'reset_session':
        if (this.session) Object.assign(this.session, { activeSec: 0, idleSec: 0, money: 0n, tokens: 0n, fish: 0, sold: 0, islandSwitches: 0 });
        return 'Session statistics reset.';
      case 'set_auto_screenshots':
        this.autoScreenshots = args.enabled === true;
        if (typeof args.intervalSec === 'number') this.screenshotIntervalSec = args.intervalSec;
        return this.autoScreenshots ? 'Automatic screenshots are on.' : 'Automatic screenshots are off.';
      case 'chat':
        this.chat('player', 'SimPlayer', String(args.text));
        return 'Sent.';
      case 'command':
        this.chat('system', null, `(simulator) ran /${String(args.text)}`);
        return 'Sent.';
    }
  }

  // ---- the invented world ---------------------------------------------------------------------

  startFishing(): void {
    this.enabled = true;
    this.paused = false;
    this.sessionsCount++;
    this.session = { id: crypto.randomUUID(), startedAt: this.now(), activeSec: 0, idleSec: 0, money: 0n, tokens: 0n, fish: 0, sold: 0, islandSwitches: 0 };
    this.activity('fishing_started', 'info', 'Fishing started.');
    this.addEvent('session', this.sessionData());
    this.addEvent('sample', this.sampleData());
  }

  stopFishing(reason: string): void {
    if (this.session) {
      this.addEvent('session', this.sessionData(this.now(), reason));
      this.addEvent('sample', this.sampleData());
    }
    this.session = null;
    this.enabled = false;
    this.paused = false;
    this.activity('fishing_stopped', 'info', `Fishing stopped: ${reason}.`);
  }

  sell(): string {
    const n = this.invFish;
    if (n === 0) return 'Nothing to sell.';
    const money = BigInt(n) * 13_190_000_000n;
    const tokens = BigInt(n) * 526n;
    this.money += money;
    this.tokens += tokens;
    this.sold += n;
    this.invFish = 0;
    if (this.session) {
      this.session.money += money;
      this.session.tokens += tokens;
      this.session.sold += n;
    }
    this.activity('sold', 'info', `Sold ${n} fish for $${money} + ${tokens} tokens.`, { count: n });
    this.addEvent('sample', this.sampleData());
    return `Sold ${n} fish.`;
  }

  /** One second of the invented game. */
  tick(): void {
    if (!this.enabled || !this.session) return;
    if (this.paused) {
      this.session.idleSec++;
      return;
    }
    this.session.activeSec++;
    this.fishingSec++;
    if (Math.random() < 0.2) {
      this.fish++;
      this.session.fish++;
      this.invFish++;
      this.lastCatchAt = this.now();
      if (this.invFish >= 27) {
        this.activity('inventory_full', 'info', 'Inventory full.');
        this.sell();
      }
    }
  }

  /** Uploads a test-pattern screenshot. Returns its id. */
  async uploadScreenshot(o: { reason?: 'auto' | 'manual'; commandId?: string | null; id?: string; body?: Buffer; contentType?: string; meta?: Partial<ScreenshotMeta> } = {}): Promise<string> {
    const res = await this.uploadScreenshotRaw(o);
    const body = (await res.json()) as { id?: string; error?: string };
    if (!res.ok || !body.id) throw new Error(`Upload failed (${res.status}): ${body.error ?? 'unknown error'}`);
    return body.id;
  }

  /** The upload request itself, for tests that look at refusals. */
  async uploadScreenshotRaw(o: { reason?: 'auto' | 'manual'; commandId?: string | null; id?: string; body?: Buffer; contentType?: string; meta?: Partial<ScreenshotMeta>; token?: string } = {}): Promise<Response> {
    const takenAt = this.now();
    const meta: ScreenshotMeta = {
      takenAt,
      reason: o.reason ?? 'auto',
      commandId: o.commandId ?? null,
      status: this.status(),
      island: this.island,
      sessionSec: this.session ? this.session.activeSec + this.session.idleSec : 0,
      money: (this.session?.money ?? 0n).toString(),
      tokens: (this.session?.tokens ?? 0n).toString(),
      width: 1280,
      height: 720,
      ...o.meta,
    };
    const body = o.body ?? testPatternJpeg(takenAt, ++this.shotCounter);
    const res = await fetch(new URL('/api/device/screenshots', this.creds.baseUrl), {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${o.token ?? this.creds.token}`,
        'Content-Type': o.contentType ?? 'image/jpeg',
        'X-Screenshot-Id': o.id ?? crypto.randomUUID(),
        'X-Screenshot-Meta': Buffer.from(JSON.stringify(meta), 'utf8').toString('base64url'),
      },
      body: new Uint8Array(body),
    });
    if (res.ok) this.lastScreenshotAt = takenAt;
    return res;
  }

  /**
   * Runs the invented game by the clock, for use from the command line: a state snapshot at
   * least every 5 s, a sample and a session event every `sampleEverySec`, some chat, automatic
   * screenshots, and reconnects with backoff.
   */
  runAutomatically(o: { sampleEverySec?: number; screenshotEverySec?: number } = {}): void {
    const sampleEvery = o.sampleEverySec ?? 60;
    this.reconnect = true;
    if (!this.connected && !this.ws) void this.reconnectLater(1006);
    let second = 0;
    let lastStateAt = 0;
    let lastStateJson = '';
    this.autoTimer = setInterval(() => {
      second++;
      this.tick();
      if (this.session && second % sampleEvery === 0) {
        this.addEvent('sample', this.sampleData());
        this.addEvent('session', this.sessionData());
      }
      if (second % 23 === 0) this.chat('player', 'Alex', `anyone selling rods? (${second})`);
      if (second % 61 === 0) this.chat('system', null, 'Server: the ship leaves in 5 minutes.');
      const shotEvery = o.screenshotEverySec ?? this.screenshotIntervalSec;
      if (this.autoScreenshots && this.connected && this.now() - (this.lastScreenshotAt ?? 0) >= shotEvery * 1000) {
        this.lastScreenshotAt = this.now();
        this.uploadScreenshot({ reason: 'auto' })
          .then(() => this.activity('screenshot', 'info', 'Screenshot captured.'))
          .catch((err) => this.opts.log(`screenshot upload failed: ${(err as Error).message}`));
      }
      if (!this.connected) return;
      const json = JSON.stringify(this.stateSnapshot());
      const now = this.now();
      if ((json !== lastStateJson && now - lastStateAt >= 1000) || now - lastStateAt >= 5000) {
        lastStateJson = json;
        lastStateAt = now;
        this.sendState();
      }
      if (this.buffer.length > 0 && second % 2 === 0) void this.flush().catch(() => undefined);
    }, 1000);
  }

  stopAutomatic(): void {
    if (this.autoTimer) clearInterval(this.autoTimer);
    this.autoTimer = null;
    this.reconnect = false;
  }
}

// ---------------------------------------------------------------------------------------------
// Command line
// ---------------------------------------------------------------------------------------------

function arg(name: string): string | undefined {
  const i = process.argv.indexOf(`--${name}`);
  return i >= 0 ? process.argv[i + 1] : undefined;
}

async function main(): Promise<void> {
  const baseUrl = arg('url') ?? 'http://localhost:8080';
  const stateFile = arg('state-file') ?? path.join(path.dirname(fileURLToPath(import.meta.url)), '.sim-device.json');
  const fast = process.argv.includes('--fast');
  const log = (line: string) => console.log(`[sim ${new Date().toISOString().slice(11, 19)}] ${line}`);

  let saved: (DeviceCredentials & { nextSeq?: number; lastCommandSeq?: number }) | null = null;
  if (fs.existsSync(stateFile)) saved = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
  const code = arg('code');
  if (code || !saved || saved.baseUrl !== baseUrl) {
    if (!code) {
      console.error('No stored device for this URL. Make a pairing code on the website and pass it with --code.');
      process.exit(1);
    }
    saved = await SimulatedDevice.pair(baseUrl, code, arg('name') ?? 'Simulator');
    log(`paired as device ${saved.deviceId}`);
  }
  const device = new SimulatedDevice(saved, { log, commandDelayMs: 1200 });
  device.nextSeq = saved.nextSeq ?? 1;
  device.lastCommandSeq = saved.lastCommandSeq ?? 0;
  // The file holds the device token: readable by the owner only. The token is never printed.
  const save = () =>
    fs.writeFileSync(stateFile, JSON.stringify({ ...device.creds, nextSeq: device.nextSeq, lastCommandSeq: device.lastCommandSeq }), { mode: 0o600 });
  save();

  device.on('cmd', (cmd: CmdFrame) => log(`command ${cmd.type} (seq ${cmd.seq})`));
  device.on('revoked', () => {
    log('the backend revoked this device; delete dev/.sim-device.json and pair again');
    process.exit(0);
  });
  try {
    await device.connect();
    log(`connected to ${baseUrl}`);
  } catch (err) {
    if ((err as { status?: number }).status === 401) {
      console.error('The stored device token is no longer valid. Delete dev/.sim-device.json and pair again with --code.');
      process.exit(1);
    }
    log(`could not connect yet (${(err as Error).message}); retrying`);
  }
  device.startFishing();
  device.runAutomatically(fast ? { sampleEverySec: 5, screenshotEverySec: 30 } : {});
  setInterval(save, 5000).unref();

  const stop = () => {
    device.stopAutomatic();
    save();
    void device.close().then(() => process.exit(0));
  };
  process.on('SIGINT', stop);
  process.on('SIGTERM', stop);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((err) => {
    console.error((err as Error).message);
    process.exit(1);
  });
}
