// Accounts and security: setup, login, sessions, rate limits, the origin rule, headers.

import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Writable } from 'node:stream';
import { after, before, describe, it } from 'node:test';
import { pino } from 'pino';
import { Client, login, PASSWORD, SETUP_TOKEN, setupOwner, startApp, USERNAME, type TestApp } from './helpers.js';
import { sha256 } from '../src/util.js';

const DAY = 86_400_000;

describe('first-run setup', () => {
  let t: TestApp;
  before(async () => (t = await startApp()));
  after(() => t.close());

  it('says that setup is needed while no user exists', async () => {
    const res = await new Client(t.base).get('/api/auth/me');
    assert.equal(res.status, 200);
    assert.equal(res.body.setupNeeded, true);
    assert.equal(res.body.user, null);
    assert.equal(typeof res.body.serverTime, 'number');
  });

  it('refuses a wrong setup token and a short password', async () => {
    const c = new Client(t.base);
    const wrong = await c.post('/api/auth/setup', { setupToken: 'nope-nope', username: USERNAME, password: PASSWORD });
    assert.equal(wrong.status, 403);
    const short = await c.post('/api/auth/setup', { setupToken: SETUP_TOKEN, username: USERNAME, password: 'short' });
    assert.equal(short.status, 400);
    assert.match(short.body.error, /at least 10 characters/);
    assert.equal((await c.get('/api/auth/me')).body.setupNeeded, true);
  });

  it('creates the owner, signs in, and answers 409 afterwards', async () => {
    const c = new Client(t.base);
    const res = await c.post('/api/auth/setup', { setupToken: SETUP_TOKEN, username: USERNAME, password: PASSWORD });
    assert.equal(res.status, 200);
    assert.deepEqual(res.body, { user: { username: USERNAME } });
    const cookie = res.headers.getSetCookie()[0]!;
    assert.match(cookie, /^autofish_session=[A-Za-z0-9_-]{43};/);
    assert.match(cookie, /HttpOnly/);
    assert.match(cookie, /SameSite=Strict/);
    assert.match(cookie, /Path=\//);
    assert.doesNotMatch(cookie, /Secure/, 'no PUBLIC_ORIGIN: plain http in development');

    const me = await c.get('/api/auth/me');
    assert.deepEqual(me.body.user, { username: USERNAME });
    assert.equal(me.body.setupNeeded, false);

    const again = await new Client(t.base).post('/api/auth/setup', {
      setupToken: SETUP_TOKEN,
      username: 'second',
      password: PASSWORD,
    });
    assert.equal(again.status, 409);
    assert.equal((await t.db.one('SELECT COUNT(*) AS n FROM users'))!.n, 1);
  });

  it('stores a salted scrypt hash, not the password', async () => {
    const row = (await t.db.one<{ password_hash: string }>('SELECT password_hash FROM users'))!;
    assert.match(row.password_hash, /^scrypt\$32768\$8\$1\$[A-Za-z0-9+/=]+\$[A-Za-z0-9+/=]+$/);
    assert.ok(!row.password_hash.includes(PASSWORD));
  });
});

describe('setup code printed at boot', () => {
  it('works when SETUP_TOKEN is unset, and is printed once', async () => {
    const lines: string[] = [];
    const sink = new Writable({
      write(chunk, _enc, cb) {
        lines.push(chunk.toString());
        cb();
      },
    });
    const t = await startApp({ env: { SETUP_TOKEN: '' }, logger: pino({ level: 'info' }, sink) });
    try {
      const printed = lines.filter((l) => l.includes('Setup code for this start'));
      assert.equal(printed.length, 1);
      const code = /Setup code for this start: ([A-Za-z0-9_-]+)/.exec(JSON.parse(printed[0]!).msg)![1]!;
      const c = new Client(t.base);
      assert.equal((await c.post('/api/auth/setup', { setupToken: 'guess-guess', username: USERNAME, password: PASSWORD })).status, 403);
      assert.equal((await c.post('/api/auth/setup', { setupToken: code, username: USERNAME, password: PASSWORD })).status, 200);
      // Nothing secret in the log: no password, no session cookie value.
      const all = lines.join('');
      assert.ok(!all.includes(PASSWORD));
      assert.ok(!all.includes(c.cookie!.split('=')[1]!));
    } finally {
      await t.close();
    }
  });
});

describe('login and sessions', () => {
  let t: TestApp;
  let clock = 0;
  before(async () => {
    t = await startApp({ now: () => Date.now() + clock });
    await setupOwner(t);
  });
  after(() => t.close());

  it('signs in with the right password and stores only the hash of the session id', async () => {
    const c = new Client(t.base);
    const res = await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD });
    assert.equal(res.status, 200);
    const value = c.cookie!.split('=')[1]!;
    const rows = await t.db.rows<{ id_hash: Buffer }>('SELECT id_hash FROM auth_sessions');
    assert.ok(rows.some((r) => r.id_hash.equals(sha256(value))));
    assert.ok(!rows.some((r) => r.id_hash.toString('utf8').includes(value)));
    assert.equal((await c.get('/api/settings')).status, 200);
  });

  it('answers the same for a wrong password and an unknown user', async () => {
    const c = new Client(t.base);
    const wrong = await c.post('/api/auth/login', { username: USERNAME, password: 'not the password' });
    const unknown = await c.post('/api/auth/login', { username: 'nobody', password: 'not the password' });
    assert.equal(wrong.status, 401);
    assert.equal(unknown.status, 401);
    assert.deepEqual(wrong.body, unknown.body);
    assert.equal(c.cookie, null);
  });

  it('is case-insensitive about the username', async () => {
    const c = new Client(t.base);
    assert.equal((await c.post('/api/auth/login', { username: USERNAME.toUpperCase(), password: PASSWORD })).status, 200);
  });

  it('logout ends the session', async () => {
    const c = await login(t);
    assert.equal((await c.get('/api/devices')).status, 200);
    const cookie = c.cookie!;
    assert.equal((await c.post('/api/auth/logout')).status, 200);
    assert.equal(c.cookie, null);
    assert.equal((await new Client(t.base).get('/api/devices', { Cookie: cookie })).status, 401);
  });

  it('logout-all ends every session', async () => {
    const a = await login(t);
    const b = await login(t);
    assert.equal((await a.post('/api/auth/logout-all')).status, 200);
    assert.equal((await a.get('/api/devices')).status, 401);
    assert.equal((await b.get('/api/devices')).status, 401);
  });

  it('a session expires after the idle time, and slides while it is used', async () => {
    const c = await login(t);
    for (let day = 0; day < 10; day++) {
      clock += 5 * DAY; // used every 5 days: under the 7-day idle limit
      const res = await c.get('/api/devices');
      if (day < 5) assert.equal(res.status, 200, `day ${(day + 1) * 5}`);
      // 30 days after sign-in the absolute maximum ends it, however active it was
      else assert.equal(res.status, 401, `day ${(day + 1) * 5}`);
    }
    const idle = await login(t);
    clock += 8 * DAY;
    assert.equal((await idle.get('/api/devices')).status, 401, 'unused for 8 days');
  });

  it('changing the password needs the current one and ends the other sessions', async () => {
    const a = await login(t);
    const b = await login(t);
    const bad = await a.post('/api/auth/password', { currentPassword: 'wrong wrong wrong', newPassword: 'another long password' });
    assert.equal(bad.status, 403);
    const short = await a.post('/api/auth/password', { currentPassword: PASSWORD, newPassword: 'short' });
    assert.equal(short.status, 400);
    const ok = await a.post('/api/auth/password', { currentPassword: PASSWORD, newPassword: 'another long password' });
    assert.equal(ok.status, 200);
    assert.equal((await a.get('/api/devices')).status, 200, 'the session that changed it stays');
    assert.equal((await b.get('/api/devices')).status, 401, 'other sessions end');
    const c = new Client(t.base);
    assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 401);
    assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: 'another long password' })).status, 200);
    // put it back for the other tests
    assert.equal((await c.post('/api/auth/password', { currentPassword: 'another long password', newPassword: PASSWORD })).status, 200);
  });
});

describe('login rate limit', () => {
  it('delays grow per IP and per username, and lock out even the right password', async () => {
    let clock = 0;
    const t = await startApp({
      now: () => Date.now() + clock,
      limits: { loginFreeAttemptsIp: 3, loginFreeAttemptsUser: 3, authPerMin: 1000 },
    });
    try {
      await setupOwner(t);
      const c = new Client(t.base);
      const wrong = () => c.post('/api/auth/login', { username: USERNAME, password: 'wrong password!' });
      // Two failures are free; the third starts a 1 s lock.
      assert.equal((await wrong()).status, 401);
      assert.equal((await wrong()).status, 401);
      assert.equal((await wrong()).status, 401);
      const locked = await wrong();
      assert.equal(locked.status, 429);
      assert.equal(locked.body.error, 'Too many attempts. Try again later.');
      assert.equal(locked.headers.get('retry-after'), '1');
      // Locked means locked: the right password is not even looked at.
      assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 429);

      const waits: number[] = [];
      for (let i = 0; i < 4; i++) {
        clock += waits.length === 0 ? 1100 : waits[waits.length - 1]! * 1000 + 100;
        assert.equal((await wrong()).status, 401, 'after the lock one attempt is looked at again');
        const again = await wrong();
        assert.equal(again.status, 429);
        waits.push(Number(again.headers.get('retry-after')));
      }
      assert.deepEqual(waits, [2, 4, 8, 16], 'each failure doubles the lock');

      // The username is locked for other addresses too (here: the same address, other name is free).
      const other = await c.post('/api/auth/login', { username: 'someone-else', password: 'wrong password!' });
      assert.equal(other.status, 429, 'the IP is locked whatever the username');

      clock += 17_000;
      const ok = await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD });
      assert.equal(ok.status, 200, 'after the lock the right password works');
      // Success forgets the failures.
      assert.equal((await wrong()).status, 401);
      assert.equal((await wrong()).status, 401);
    } finally {
      await t.close();
    }
  });

  it('evaluates a burst of parallel wrong passwords no further than the free attempts', async () => {
    let clock = 0;
    const t = await startApp({
      now: () => Date.now() + clock,
      limits: { loginFreeAttemptsIp: 3, loginFreeAttemptsUser: 3, authPerMin: 1000 },
    });
    try {
      await setupOwner(t);
      const c = new Client(t.base);
      const burst = await Promise.all(
        Array.from({ length: 20 }, () => c.post('/api/auth/login', { username: USERNAME, password: 'wrong password!' })),
      );
      const statuses = burst.map((r) => r.status);
      const checked = statuses.filter((s) => s === 401).length;
      assert.ok(checked >= 1 && checked <= 3, `at most the 3 free attempts are checked, got ${statuses.join(',')}`);
      assert.equal(statuses.filter((s) => s === 429).length, 20 - checked, 'the rest is refused unchecked');

      // Once the check is over the next attempt waits for the lock like a sequential one would.
      for (let i = checked; i < 3; i++) {
        assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: 'wrong password!' })).status, 401);
      }
      assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 429);
      clock += 1100;
      assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 200);
    } finally {
      await t.close();
    }
  });

  it('evaluates a burst of wrong setup codes no further than the free attempts', async () => {
    const t = await startApp({ limits: { loginFreeAttemptsIp: 3, authPerMin: 1000 } });
    try {
      const c = new Client(t.base);
      const burst = await Promise.all(
        Array.from({ length: 20 }, () => c.post('/api/auth/setup', { setupToken: 'not-the-token', username: USERNAME, password: PASSWORD })),
      );
      const statuses = burst.map((r) => r.status);
      const checked = statuses.filter((s) => s === 403).length;
      assert.ok(checked >= 1 && checked <= 3, `at most the 3 free attempts are checked, got ${statuses.join(',')}`);
      assert.equal(statuses.filter((s) => s === 429).length, 20 - checked);
    } finally {
      await t.close();
    }
  });

  it('runs at most two password checks at once per IP', async () => {
    const t = await startApp({ limits: { loginFreeAttemptsIp: 1000, loginFreeAttemptsUser: 1000, authPerMin: 1000 } });
    try {
      await setupOwner(t);
      const c = new Client(t.base);
      const burst = await Promise.all(
        Array.from({ length: 6 }, (_, i) => c.post('/api/auth/login', { username: `user${i}`, password: 'wrong password!' })),
      );
      const statuses = burst.map((r) => r.status).sort();
      assert.deepEqual(statuses, [401, 401, 429, 429, 429, 429]);
    } finally {
      await t.close();
    }
  });

  it('keeps the long delays on the IP but locks a username for at most a minute', async () => {
    let clock = 0;
    const t = await startApp({
      now: () => Date.now() + clock,
      limits: { loginFreeAttemptsIp: 1000, loginFreeAttemptsUser: 1, authPerMin: 1000 },
    });
    try {
      await setupOwner(t);
      const c = new Client(t.base);
      const wrong = () => c.post('/api/auth/login', { username: USERNAME, password: 'wrong password!' });
      // 1 s, 2 s, ... 32 s, then 60 s (not 64 s, 128 s ...) however often it fails.
      const waits: number[] = [];
      for (let i = 0; i < 9; i++) {
        assert.equal((await wrong()).status, 401);
        const locked = await wrong();
        assert.equal(locked.status, 429);
        const wait = Number(locked.headers.get('retry-after'));
        waits.push(wait);
        clock += wait * 1000 + 100;
      }
      assert.deepEqual(waits, [1, 2, 4, 8, 16, 32, 60, 60, 60]);
      // One more failure: the owner waits at most a minute, then the right password works.
      assert.equal((await wrong()).status, 401);
      const owner = await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD });
      assert.equal(owner.status, 429);
      assert.ok(owner.body.retryAfterSec <= 60);
      clock += 60_100;
      assert.equal((await c.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 200);
    } finally {
      await t.close();
    }

    const t2 = await startApp({
      now: () => Date.now() + clock,
      limits: { loginFreeAttemptsIp: 1, loginFreeAttemptsUser: 1000, authPerMin: 1000 },
    });
    try {
      await setupOwner(t2);
      const c = new Client(t2.base);
      let wait = 0;
      for (let i = 0; i < 9; i++) {
        assert.equal((await c.post('/api/auth/login', { username: `name${i}`, password: 'wrong password!' })).status, 401);
        wait = Number((await c.post('/api/auth/login', { username: `other${i}`, password: 'x' })).headers.get('retry-after'));
        clock += wait * 1000 + 100;
      }
      assert.equal(wait, 256, 'the IP lock keeps doubling past a minute');
    } finally {
      await t2.close();
    }
  });

  it('counts percent-encoded API paths against the same limits', async () => {
    const t = await startApp({ limits: { generalPerMin: 8, authPerMin: 3 } });
    try {
      const c = new Client(t.base);
      const auth: number[] = [];
      for (const p of ['/%61pi/auth/login', '/api/%61uth/login', '/%61pi/%61uth/login', '/api/auth/login', '/%61pi/auth/login']) {
        auth.push((await c.post(p, { username: 'x', password: 'y' })).status);
      }
      assert.deepEqual(auth, [401, 401, 401, 429, 429]);
      // Unknown encoded API paths count too: 5 + 3 reach the 8 per minute.
      const general: number[] = [];
      for (let i = 0; i < 4; i++) general.push((await c.get('/%61pi/nothing-here')).status);
      assert.deepEqual(general, [404, 404, 404, 429]);
      assert.equal((await c.get('/%77s/device')).status, 429, 'and the WebSocket paths');
    } finally {
      await t.close();
    }
  });

  it('limits requests per IP on /api, tighter on auth', async () => {
    const t = await startApp({ limits: { generalPerMin: 12, authPerMin: 3 } });
    try {
      const c = new Client(t.base);
      const auth: number[] = [];
      for (let i = 0; i < 5; i++) auth.push((await c.post('/api/auth/login', { username: 'x', password: 'y' })).status);
      assert.deepEqual(auth, [401, 401, 401, 429, 429]);
      const general: number[] = [];
      for (let i = 0; i < 9; i++) general.push((await c.get('/api/health')).status);
      // 5 auth requests + 7 health requests reach the 12 per minute; the rest is refused.
      assert.deepEqual(general, [200, 200, 200, 200, 200, 200, 200, 429, 429]);
      const res = await c.get('/api/health');
      assert.equal(res.body.error, 'Too many attempts. Try again later.');
      assert.ok(Number(res.headers.get('retry-after')) >= 1);
    } finally {
      await t.close();
    }
  });
});

describe('protected routes', () => {
  let t: TestApp;
  let owner: Client;
  before(async () => {
    t = await startApp();
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const ID = '11111111-2222-3333-4444-555555555555';
  const families: [string, string][] = [
    ['POST', '/api/auth/logout-all'],
    ['POST', '/api/auth/password'],
    ['GET', '/api/settings'],
    ['PUT', '/api/settings'],
    ['POST', '/api/settings/discord-test'],
    ['GET', '/api/devices'],
    ['POST', '/api/devices/pairing-codes'],
    ['PATCH', `/api/devices/${ID}`],
    ['POST', `/api/devices/${ID}/revoke`],
    ['POST', '/api/commands'],
    ['GET', '/api/commands'],
    ['GET', '/api/screenshots'],
    ['GET', '/api/screenshots/latest'],
    ['GET', `/api/screenshots/${ID}/image`],
    ['DELETE', `/api/screenshots/${ID}`],
    ['GET', '/api/overview'],
    ['GET', '/api/analytics/series'],
    ['GET', '/api/analytics/summary'],
    ['GET', '/api/analytics/periods'],
    ['GET', '/api/sessions'],
    ['GET', `/api/sessions/${ID}`],
    ['GET', '/api/activity'],
    ['GET', '/api/chat'],
    ['GET', '/api/export/series.csv'],
    ['GET', '/api/export/sessions.csv'],
    ['GET', '/api/export/activity.csv'],
    ['GET', '/api/export/daily.csv'],
  ];

  it('every dashboard route answers 401 without a session', async () => {
    const anon = new Client(t.base);
    for (const [method, path] of families) {
      const res = await anon.req(method, path, method === 'GET' || method === 'DELETE' ? undefined : {});
      assert.equal(res.status, 401, `${method} ${path}`);
      assert.equal(res.body.error, 'Not signed in.', `${method} ${path}`);
    }
  });

  it('every dashboard route answers 401 with a made-up session cookie', async () => {
    const forged = new Client(t.base);
    forged.cookie = `autofish_session=${'A'.repeat(43)}`;
    for (const [method, path] of families) {
      const res = await forged.req(method, path, method === 'GET' || method === 'DELETE' ? undefined : {});
      assert.equal(res.status, 401, `${method} ${path}`);
    }
  });

  it('the mod endpoints answer 401 without a device token', async () => {
    const anon = new Client(t.base, null);
    assert.equal((await anon.post('/api/device/unpair')).status, 401);
    assert.equal((await anon.post('/api/device/unpair', undefined, { Authorization: `Bearer ${'x'.repeat(43)}` })).status, 401);
    const upload = await anon.post('/api/device/screenshots', Buffer.from([0xff, 0xd8, 0xff, 0xe0]), { 'Content-Type': 'image/jpeg' });
    assert.equal(upload.status, 401);
  });

  it('a session cookie does not open the mod endpoints, and a device token does not open the dashboard', async () => {
    assert.equal((await owner.post('/api/device/unpair')).status, 401);
    const code = (await owner.post('/api/devices/pairing-codes')).body.code;
    const pair = await new Client(t.base, null).post('/api/device/pair', { code, name: 'PC' });
    assert.equal(pair.status, 200);
    const asDevice = await new Client(t.base).get('/api/devices', { Authorization: `Bearer ${pair.body.token}` });
    assert.equal(asDevice.status, 401);
  });

  it('refuses a state-changing request from another origin, with a valid session', async () => {
    const evil = new Client(t.base, 'https://evil.example');
    evil.cookie = owner.cookie;
    for (const [method, path] of families.filter(([m]) => m !== 'GET')) {
      const res = await evil.req(method, path, method === 'DELETE' ? undefined : {});
      assert.equal(res.status, 403, `${method} ${path}`);
      assert.equal(res.body.error, 'Request refused: wrong origin.');
    }
    // Reading is not state-changing: the cookie alone decides (and SameSite=Strict keeps it home).
    assert.equal((await evil.get('/api/devices')).status, 200);
    // Nothing was changed by the refused requests.
    assert.equal((await owner.get('/api/devices')).status, 200, 'logout-all from the foreign origin did not happen');
  });

  it('applies the origin rule to percent-encoded API paths', async () => {
    const evil = new Client(t.base, 'https://evil.example');
    evil.cookie = owner.cookie;
    for (const p of ['/%61pi/settings', '/api/%73ettings', '/%61%70%69/settings']) {
      const res = await evil.put(p, { allowAnyCommand: true });
      assert.equal(res.status, 403, p);
      assert.equal(res.body.error, 'Request refused: wrong origin.');
    }
    assert.equal((await owner.get('/api/settings')).body.settings.allowAnyCommand, false, 'nothing was changed');
    // The same path from our own page works: it is the same route.
    assert.equal((await owner.put('/%61pi/settings', { forwardChat: true })).status, 200);
  });

  it('needs an Origin, or the X-Requested-With header when there is none', async () => {
    const bare = new Client(t.base, null);
    bare.cookie = owner.cookie;
    assert.equal((await bare.put('/api/settings', { forwardChat: true })).status, 403);
    assert.equal((await bare.put('/api/settings', { forwardChat: true }, { 'X-Requested-With': 'autofish' })).status, 200);
    assert.equal((await bare.put('/api/settings', { forwardChat: true }, { 'X-Requested-With': 'XMLHttpRequest' })).status, 403);
    // The header does not rescue a wrong Origin.
    assert.equal(
      (await bare.put('/api/settings', { forwardChat: true }, { Origin: 'https://evil.example', 'X-Requested-With': 'autofish' })).status,
      403,
    );
    // Login and setup are covered by the same rule.
    const anon = new Client(t.base, 'https://evil.example');
    assert.equal((await anon.post('/api/auth/login', { username: USERNAME, password: PASSWORD })).status, 403);
  });

  it('sends the security headers on every kind of answer', async () => {
    const answers = [
      await owner.get('/api/health'),
      await owner.get('/api/overview'),
      await new Client(t.base).get('/api/devices'), // 401
      await owner.get('/api/nothing-here'), // 404
      await owner.get('/some/page'), // 404 without a built website
    ];
    const host = new URL(t.base).host;
    for (const res of answers) {
      const csp = res.headers.get('content-security-policy')!;
      assert.ok(csp, 'CSP present');
      for (const part of [
        `default-src 'self'`,
        `script-src 'self'`,
        `img-src 'self' blob: data:`,
        `connect-src 'self' ws://${host} wss://${host}`,
        `frame-ancestors 'none'`,
        `object-src 'none'`,
      ]) {
        assert.ok(csp.includes(part), `CSP has ${part}`);
      }
      assert.ok(!csp.includes('unsafe'), 'no unsafe-inline or unsafe-eval');
      assert.equal(res.headers.get('x-content-type-options'), 'nosniff');
      assert.equal(res.headers.get('referrer-policy'), 'no-referrer');
      assert.equal(res.headers.get('strict-transport-security'), null, 'no HSTS without https');
    }
  });

  it('answers unknown API paths with JSON 404 and broken JSON with 400', async () => {
    const res = await owner.get('/api/nothing-here');
    assert.equal(res.status, 404);
    assert.deepEqual(res.body, { error: 'Not found.' });
    const bad = await fetch(`${t.base}/api/settings`, {
      method: 'PUT',
      headers: { Cookie: owner.cookie!, Origin: t.base, 'Content-Type': 'application/json' },
      body: '{"tokenRate": ',
    });
    assert.equal(bad.status, 400);
    assert.deepEqual(await bad.json(), { error: 'The request body is not valid JSON.' });
  });
});

describe('with PUBLIC_ORIGIN (https) and a built website', () => {
  let t: TestApp;
  let dist: string;
  const ORIGIN = 'https://fish.example.com';
  before(async () => {
    dist = fs.mkdtempSync(path.join(os.tmpdir(), 'autofish-web-'));
    fs.mkdirSync(path.join(dist, 'assets'));
    fs.writeFileSync(path.join(dist, 'index.html'), '<!doctype html><title>Autofish</title><div id="root"></div>');
    fs.writeFileSync(path.join(dist, 'assets', 'app-abc123.js'), 'console.log("app")');
    t = await startApp({ env: { PUBLIC_ORIGIN: ORIGIN, WEB_DIST: dist } });
  });
  after(async () => {
    await t.close();
    fs.unlinkSync(path.join(dist, 'assets', 'app-abc123.js'));
    fs.rmdirSync(path.join(dist, 'assets'));
    fs.unlinkSync(path.join(dist, 'index.html'));
    fs.rmdirSync(dist);
  });

  it('accepts only the configured origin and marks the cookie Secure', async () => {
    const sameHost = new Client(t.base); // Origin http://127.0.0.1:port is not the public origin
    const body = { setupToken: SETUP_TOKEN, username: USERNAME, password: PASSWORD };
    assert.equal((await sameHost.post('/api/auth/setup', body)).status, 403);
    const c = new Client(t.base, ORIGIN);
    const res = await c.post('/api/auth/setup', body);
    assert.equal(res.status, 200);
    assert.match(res.headers.getSetCookie()[0]!, /; Secure/);
    assert.equal(res.headers.get('strict-transport-security'), 'max-age=31536000; includeSubDomains');
    assert.ok(res.headers.get('content-security-policy')!.includes(`connect-src 'self' ws://fish.example.com wss://fish.example.com`));
  });

  it('serves the website, with index.html for client-side routes', async () => {
    const c = new Client(t.base);
    const root = await c.get('/');
    assert.equal(root.status, 200);
    assert.match(root.headers.get('content-type')!, /text\/html/);
    assert.match(root.text, /<div id="root">/);
    assert.ok(root.headers.get('content-security-policy'));
    assert.equal(root.headers.get('cache-control'), 'no-cache');

    const route = await c.get('/analytics/sessions?range=7d');
    assert.equal(route.status, 200);
    assert.match(route.text, /<div id="root">/);

    const asset = await c.get('/assets/app-abc123.js');
    assert.equal(asset.status, 200);
    assert.match(asset.headers.get('cache-control')!, /immutable/);
    assert.equal(asset.text, 'console.log("app")');

    assert.equal((await c.get('/assets/missing.js')).status, 404, 'a missing file is not answered with the page');
    const api = await c.get('/api/unknown');
    assert.equal(api.status, 404);
    assert.deepEqual(api.body, { error: 'Not found.' });
    const encoded = await c.get('/%61pi/unknown');
    assert.equal(encoded.status, 404, 'an encoded API path is an API path, not a page');
    assert.deepEqual(encoded.body, { error: 'Not found.' });
    assert.equal((await c.get('/../package.json')).status !== 200 || !(await c.get('/../package.json')).text.includes('world-autofish-server'), true);
  });
});
