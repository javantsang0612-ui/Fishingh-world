// Shared test plumbing: a throwaway database per test app, an HTTP client with a cookie jar,
// a dashboard socket client and small waiting helpers.

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import pg from 'pg';
import WebSocket from 'ws';
import { buildApp, type App, type AppOptions } from '../src/app.js';
import { loadConfig, type Config } from '../src/config.js';
import { SimulatedDevice, type SimOptions } from '../dev/simulate-device.js';
import type { DashboardServerMessage } from '../../shared/api-types.js';

const ADMIN_URL = process.env.TEST_DATABASE_URL ?? 'postgres://autofish:autofish@127.0.0.1:5432/autofish_dev';
const PREFIX = 'autofish_test_';

export const SETUP_TOKEN = 'test-setup-token';
export const USERNAME = 'owner';
export const PASSWORD = 'correct horse battery';

async function admin<T>(fn: (c: pg.Client) => Promise<T>): Promise<T> {
  const client = new pg.Client({ connectionString: ADMIN_URL });
  await client.connect();
  try {
    return await fn(client);
  } finally {
    await client.end();
  }
}

/** Creates an empty database with a unique name. `drop` removes it again. */
export async function createTestDatabase(): Promise<{ url: string; name: string; drop: () => Promise<void> }> {
  const name = `${PREFIX}${Date.now().toString(36)}_${process.pid}_${crypto.randomBytes(4).toString('hex')}`;
  await admin(async (c) => {
    // Databases left behind by a test run that was killed: drop those older than an hour.
    const old = await c.query<{ datname: string }>('SELECT datname FROM pg_database WHERE datname LIKE $1', [`${PREFIX}%`]);
    for (const row of old.rows) {
      const stamp = parseInt(row.datname.slice(PREFIX.length).split('_')[0] ?? '', 36);
      if (Number.isFinite(stamp) && Date.now() - stamp > 60 * 60_000) {
        await c.query(`DROP DATABASE IF EXISTS "${row.datname}" WITH (FORCE)`).catch(() => undefined);
      }
    }
    await c.query(`CREATE DATABASE "${name}"`);
  });
  const url = new URL(ADMIN_URL);
  url.pathname = `/${name}`;
  return {
    url: url.toString(),
    name,
    drop: () => admin(async (c) => void (await c.query(`DROP DATABASE IF EXISTS "${name}" WITH (FORCE)`))),
  };
}

export interface TestApp {
  app: App;
  /** http://127.0.0.1:<port> */
  base: string;
  config: Config;
  db: App['ctx']['db'];
  close: () => Promise<void>;
}

export interface StartOptions extends Omit<AppOptions, 'config'> {
  env?: Record<string, string>;
}

/** Builds the real app on a fresh database and a free port. */
export async function startApp(opts: StartOptions = {}): Promise<TestApp> {
  const database = await createTestDatabase();
  const { env, ...appOpts } = opts;
  const config = loadConfig({
    DATABASE_URL: database.url,
    DATABASE_SSL: 'disable',
    PORT: '0',
    HOST: '127.0.0.1',
    SETUP_TOKEN,
    WEB_DIST: '/nonexistent-web-dist',
    ...env,
  });
  let app: App;
  try {
    app = await buildApp({
      logger: false,
      retentionJob: false,
      ...appOpts,
      // The request limits have their own tests; everywhere else they must not get in the way.
      limits: { generalPerMin: 1_000_000, authPerMin: 1_000_000, pairPerMin: 1_000_000, ...appOpts.limits },
      config,
    });
  } catch (err) {
    await database.drop();
    throw err;
  }
  const port = await app.listen();
  let closed = false;
  return {
    app,
    base: `http://127.0.0.1:${port}`,
    config,
    db: app.ctx.db,
    close: async () => {
      if (closed) return;
      closed = true;
      try {
        await app.close();
      } finally {
        await database.drop();
      }
    },
  };
}

export interface Reply<T = any> {
  status: number;
  body: T;
  headers: Headers;
  text: string;
}

/** A small HTTP client that keeps the session cookie, like a browser tab on our own origin. */
export class Client {
  cookie: string | null = null;
  /** Sent as Origin on state-changing requests. Null sends none. */
  origin: string | null;

  constructor(
    readonly base: string,
    origin?: string | null,
  ) {
    this.origin = origin === undefined ? base : origin;
  }

  async req<T = any>(method: string, path: string, body?: unknown, headers: Record<string, string> = {}): Promise<Reply<T>> {
    const h: Record<string, string> = { ...headers };
    if (this.cookie && h.Cookie === undefined) h.Cookie = this.cookie;
    if (method !== 'GET' && this.origin && h.Origin === undefined) h.Origin = this.origin;
    let payload: string | Uint8Array | undefined;
    if (body !== undefined) {
      if (Buffer.isBuffer(body)) payload = new Uint8Array(body);
      else {
        payload = JSON.stringify(body);
        h['Content-Type'] ??= 'application/json';
      }
    }
    const res = await fetch(this.base + path, { method, headers: h, body: payload, redirect: 'manual' });
    const setCookie = res.headers.getSetCookie();
    for (const c of setCookie) {
      const pair = c.split(';')[0]!;
      if (pair.startsWith('autofish_session=')) this.cookie = pair.endsWith('=') ? null : pair;
    }
    const buf = Buffer.from(await res.arrayBuffer());
    const text = buf.toString('utf8');
    let parsed: unknown = text;
    if ((res.headers.get('content-type') ?? '').includes('application/json')) {
      try {
        parsed = JSON.parse(text);
      } catch {
        // leave the text
      }
    } else if (!(res.headers.get('content-type') ?? '').startsWith('text/')) {
      parsed = buf;
    }
    return { status: res.status, body: parsed as T, headers: res.headers, text };
  }

  get<T = any>(path: string, headers?: Record<string, string>) {
    return this.req<T>('GET', path, undefined, headers);
  }
  post<T = any>(path: string, body?: unknown, headers?: Record<string, string>) {
    return this.req<T>('POST', path, body, headers);
  }
  put<T = any>(path: string, body?: unknown, headers?: Record<string, string>) {
    return this.req<T>('PUT', path, body, headers);
  }
  patch<T = any>(path: string, body?: unknown, headers?: Record<string, string>) {
    return this.req<T>('PATCH', path, body, headers);
  }
  del<T = any>(path: string, headers?: Record<string, string>) {
    return this.req<T>('DELETE', path, undefined, headers);
  }
}

/** Creates the owner account and returns a signed-in client. */
export async function setupOwner(t: TestApp): Promise<Client> {
  const client = new Client(t.base);
  const res = await client.post('/api/auth/setup', { setupToken: SETUP_TOKEN, username: USERNAME, password: PASSWORD });
  assert.equal(res.status, 200, `setup failed: ${res.text}`);
  assert.ok(client.cookie, 'setup must set the session cookie');
  return client;
}

export async function login(t: TestApp): Promise<Client> {
  const client = new Client(t.base);
  const res = await client.post('/api/auth/login', { username: USERNAME, password: PASSWORD });
  assert.equal(res.status, 200, `login failed: ${res.text}`);
  return client;
}

/** Makes a pairing code and pairs a simulated device with it. The device is not connected yet. */
export async function pairDevice(t: TestApp, client: Client, name = 'Test PC', sim: SimOptions = {}): Promise<SimulatedDevice> {
  const code = await client.post('/api/devices/pairing-codes');
  assert.equal(code.status, 200, `pairing code failed: ${code.text}`);
  const creds = await SimulatedDevice.pair(t.base, code.body.code, name, '1.15.0');
  return new SimulatedDevice(creds, { commandDelayMs: 30, heartbeat: false, ...sim });
}

/** Pairs a device and connects it. */
export async function connectDevice(t: TestApp, client: Client, name = 'Test PC', sim: SimOptions = {}): Promise<SimulatedDevice> {
  const device = await pairDevice(t, client, name, sim);
  await device.connect();
  return device;
}

export const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

/** Polls until the function returns something truthy. Fails after the timeout. */
export async function waitFor<T>(fn: () => T | Promise<T>, what = 'condition', timeoutMs = 4000): Promise<NonNullable<T>> {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const v = await fn();
    if (v) return v as NonNullable<T>;
    if (Date.now() > end) throw new Error(`Timed out waiting for ${what}`);
    await sleep(15);
  }
}

/** A dashboard socket that records every message. */
export class Dashboard {
  readonly messages: DashboardServerMessage[] = [];
  closed: { code: number; reason: string } | null = null;

  private constructor(readonly ws: WebSocket) {
    ws.on('message', (data) => this.messages.push(JSON.parse(data.toString())));
    ws.on('close', (code, reason) => (this.closed = { code, reason: reason.toString() }));
  }

  /** Opens /ws/dashboard. Rejects with `.status` when the handshake is refused. */
  static open(t: TestApp, o: { cookie?: string | null; origin?: string | null; query?: string } = {}): Promise<Dashboard> {
    return new Promise((resolve, reject) => {
      const headers: Record<string, string> = {};
      if (o.cookie) headers.Cookie = o.cookie;
      const origin = o.origin === undefined ? t.base : o.origin;
      if (origin) headers.Origin = origin;
      const ws = new WebSocket(`${t.base.replace('http', 'ws')}/ws/dashboard${o.query ?? ''}`, { headers });
      const dash = new Dashboard(ws);
      ws.on('open', () => resolve(dash));
      ws.on('unexpected-response', (req, res) => {
        res.resume();
        req.destroy();
        reject(Object.assign(new Error(`refused: HTTP ${res.statusCode}`), { status: res.statusCode }));
      });
      ws.on('error', (err) => reject(err));
    });
  }

  of<K extends DashboardServerMessage['t']>(t: K): Extract<DashboardServerMessage, { t: K }>[] {
    return this.messages.filter((m) => m.t === t) as Extract<DashboardServerMessage, { t: K }>[];
  }

  async next<K extends DashboardServerMessage['t']>(
    t: K,
    pred: (m: Extract<DashboardServerMessage, { t: K }>) => boolean = () => true,
    timeoutMs = 4000,
  ): Promise<Extract<DashboardServerMessage, { t: K }>> {
    return waitFor(() => this.of(t).find(pred), `dashboard message "${t}"`, timeoutMs);
  }

  close(): Promise<void> {
    if (this.ws.readyState === WebSocket.CLOSED) return Promise.resolve();
    return new Promise((resolve) => {
      this.ws.once('close', () => resolve());
      this.ws.close();
    });
  }
}

/** The HTTP status a WebSocket handshake to `path` is refused with. */
export function handshakeStatus(base: string, path: string, headers: Record<string, string> = {}): Promise<number> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(base.replace('http', 'ws') + path, { headers });
    ws.on('open', () => {
      ws.close();
      resolve(101);
    });
    ws.on('unexpected-response', (req, res) => {
      res.resume();
      req.destroy();
      resolve(res.statusCode ?? 0);
    });
    ws.on('error', (err) => reject(err));
  });
}
