// Pairing, device tokens, the device socket and its lifecycle.

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { once } from 'node:events';
import net from 'node:net';
import { after, before, describe, it } from 'node:test';
import { SimulatedDevice } from '../dev/simulate-device.js';
import { sha256 } from '../src/util.js';
import { Client, connectDevice, handshakeStatus, pairDevice, setupOwner, sleep, startApp, waitFor, type TestApp } from './helpers.js';

describe('pairing', () => {
  let t: TestApp;
  let owner: Client;
  let clock = 0;
  before(async () => {
    t = await startApp({ now: () => Date.now() + clock, limits: { pairPerMin: 1000 } });
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const pair = (code: string, name = 'Gaming PC') =>
    new Client(t.base, null).post('/api/device/pair', { code, name, modVersion: '1.15.0' });

  it('makes a code in the protocol format and stores only its hash', async () => {
    const res = await owner.post('/api/devices/pairing-codes');
    assert.equal(res.status, 200);
    assert.match(res.body.code, /^[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{4}-[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{4}$/);
    const ttl = res.body.expiresAt - (Date.now() + clock);
    assert.ok(ttl > 9.9 * 60_000 && ttl <= 10 * 60_000, 'valid for 10 minutes');
    const rows = await t.db.rows<{ code_hash: Buffer }>('SELECT code_hash FROM pairing_codes');
    const plain = res.body.code.replace('-', '');
    assert.ok(rows.some((r) => r.code_hash.equals(sha256(plain))));
    assert.ok(!JSON.stringify(rows.map((r) => r.code_hash.toString('latin1'))).includes(plain));
  });

  it('pairs with a good code, in any letter case, with or without the dash', async () => {
    const code: string = (await owner.post('/api/devices/pairing-codes')).body.code;
    const res = await pair(code.toLowerCase().replace('-', ''));
    assert.equal(res.status, 200);
    assert.match(res.body.deviceId, /^[0-9a-f-]{36}$/);
    assert.match(res.body.token, /^[A-Za-z0-9_-]{43,}$/);
    assert.equal(res.body.name, 'Gaming PC');
    // Only the SHA-256 of the token is stored.
    const row = (await t.db.one<{ token_hash: Buffer }>('SELECT token_hash FROM devices WHERE id = $1', [res.body.deviceId]))!;
    assert.ok(row.token_hash.equals(sha256(res.body.token)));
    // The list shows the device and never a token.
    const list = await owner.get('/api/devices');
    const dev = list.body.devices.find((d: any) => d.id === res.body.deviceId);
    assert.deepEqual(Object.keys(dev).sort(), ['createdAt', 'id', 'lastSeenAt', 'modVersion', 'name', 'online', 'revokedAt']);
    assert.equal(dev.name, 'Gaming PC');
    assert.equal(dev.modVersion, '1.15.0');
    assert.equal(dev.online, false);
    assert.equal(dev.revokedAt, null);
    assert.ok(!list.text.includes(res.body.token));
  });

  it('refuses a code that was used before', async () => {
    const code = (await owner.post('/api/devices/pairing-codes')).body.code;
    assert.equal((await pair(code)).status, 200);
    const again = await pair(code);
    assert.equal(again.status, 404);
    assert.deepEqual(again.body, { error: 'That pairing code is not valid or has expired.' });
  });

  it('lets only one of two simultaneous requests use a code', async () => {
    const code = (await owner.post('/api/devices/pairing-codes')).body.code;
    const results = await Promise.all([pair(code), pair(code), pair(code)]);
    assert.deepEqual(results.map((r) => r.status).sort(), [200, 404, 404]);
  });

  it('refuses an expired code', async () => {
    const code = (await owner.post('/api/devices/pairing-codes')).body.code;
    clock += 10 * 60_000 + 1000;
    const res = await pair(code);
    assert.equal(res.status, 404);
    assert.equal(res.body.error, 'That pairing code is not valid or has expired.');
  });

  it('refuses bad codes with the same message', async () => {
    for (const bad of ['', 'ABCD', 'ABCD-EFG1', 'ABCD-EFGO', 'ABCD-EFGH-JKLM', '!!!!-!!!!']) {
      const res = await pair(bad);
      assert.equal(res.status, 400, JSON.stringify(bad));
      assert.equal(res.body.error, 'That pairing code is not valid or has expired.');
    }
    const unknown = await pair('ABCD-EFGH');
    assert.equal(unknown.status, 404);
    const noBody = await new Client(t.base, null).post('/api/device/pair');
    assert.equal(noBody.status, 400);
  });

  it('keeps at most 5 codes open: a sixth ends the oldest', async () => {
    clock += 11 * 60_000; // everything made so far has expired
    const codes: string[] = [];
    for (let i = 0; i < 6; i++) {
      codes.push((await owner.post('/api/devices/pairing-codes')).body.code);
      clock += 10;
    }
    const open = await t.db.one('SELECT COUNT(*) AS n FROM pairing_codes WHERE used_at IS NULL AND expires_at > $1', [Date.now() + clock]);
    assert.equal(open!.n, 5);
    assert.equal((await pair(codes[0]!)).status, 404, 'the oldest no longer works');
    assert.equal((await pair(codes[5]!)).status, 200);
    assert.equal((await pair(codes[1]!)).status, 200);
  });

  it('renames a device and refuses a bad name or a foreign id', async () => {
    const dev = await pairDevice(t, owner, 'Old name');
    const ok = await owner.patch(`/api/devices/${dev.creds.deviceId}`, { name: '  Living room PC ' });
    assert.equal(ok.status, 200);
    assert.equal(ok.body.device.name, 'Living room PC');
    assert.equal((await owner.patch(`/api/devices/${dev.creds.deviceId}`, { name: '   ' })).status, 400);
    assert.equal((await owner.patch(`/api/devices/${dev.creds.deviceId}`, { name: 'a\nb' })).status, 400);
    assert.equal((await owner.patch('/api/devices/11111111-2222-3333-4444-555555555555', { name: 'x' })).status, 404);
    assert.equal((await owner.patch('/api/devices/not-a-uuid', { name: 'x' })).status, 400);
  });
});

describe('pairing rate limit', () => {
  it('answers 429 with the protocol message after too many attempts', async () => {
    const t = await startApp({ limits: { pairPerMin: 4 } });
    try {
      const anon = new Client(t.base, null);
      const statuses: number[] = [];
      let last: any;
      for (let i = 0; i < 6; i++) {
        last = await anon.post('/api/device/pair', { code: 'ABCD-EFGH', name: 'x' });
        statuses.push(last.status);
      }
      assert.deepEqual(statuses, [404, 404, 404, 404, 429, 429]);
      assert.deepEqual(last.body.error, 'Too many attempts. Try again later.');
    } finally {
      await t.close();
    }
  });
});

describe('the device socket', () => {
  let t: TestApp;
  let owner: Client;
  before(async () => {
    t = await startApp({ timings: { heartbeatIdleMs: 150, heartbeatDeadMs: 600, statePersistMs: 0 } });
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const deviceRow = async (id: string) => (await owner.get('/api/devices')).body.devices.find((d: any) => d.id === id);

  it('refuses a bad token with HTTP 401 on the upgrade', async () => {
    assert.equal(await handshakeStatus(t.base, '/ws/device'), 401);
    assert.equal(await handshakeStatus(t.base, '/ws/device', { Authorization: `Bearer ${'z'.repeat(43)}` }), 401);
    assert.equal(await handshakeStatus(t.base, '/ws/device', { Authorization: 'Basic abc' }), 401);
    // A session cookie is not a device token.
    assert.equal(await handshakeStatus(t.base, '/ws/device', { Cookie: owner.cookie! }), 401);
  });

  it('welcomes a paired device with the settings and shows it online', async () => {
    const dev = await pairDevice(t, owner, 'Welcome PC');
    const welcome = await dev.connect();
    assert.equal(welcome.deviceId, dev.creds.deviceId);
    assert.equal(welcome.deviceName, 'Welcome PC');
    assert.ok(Math.abs(welcome.serverTime - Date.now()) < 5000);
    assert.deepEqual(welcome.settings, {
      tokenRate: '0',
      autoScreenshots: true,
      screenshotIntervalSec: 1200,
      forwardChat: true,
      earningsSource: 'scoreboard',
      moneyLabel: '',
      tokenLabel: '',
    });
    const row = await deviceRow(dev.creds.deviceId);
    assert.equal(row.online, true);
    assert.ok(row.lastSeenAt > 0);
    await dev.close();
    await waitFor(async () => (await deviceRow(dev.creds.deviceId)).online === false, 'device offline');
    const offline = await deviceRow(dev.creds.deviceId);
    assert.ok(offline.lastSeenAt > 0, 'last seen is kept');
  });

  it('writes device_online and device_offline activity lines', async () => {
    const dev = await connectDevice(t, owner, 'Lines PC');
    await dev.close();
    const lines = await waitFor(async () => {
      const res = await owner.get(`/api/activity?deviceId=${dev.creds.deviceId}`);
      return res.body.items.length >= 2 ? res.body.items : null;
    }, 'online and offline lines');
    assert.deepEqual(
      lines.map((l: any) => [l.kind, l.level, l.text, l.source]).reverse(),
      [
        ['device_online', 'info', 'Lines PC connected.', 'server'],
        ['device_offline', 'warn', 'Lines PC disconnected.', 'server'],
      ],
    );
  });

  it('keeps the last state snapshot and when it arrived', async () => {
    const dev = await connectDevice(t, owner, 'State PC');
    dev.money = 981234567890n;
    dev.tokens = 5123456n;
    const before = Date.now();
    dev.sendState();
    const ov = await waitFor(async () => {
      const res = await owner.get(`/api/overview?deviceId=${dev.creds.deviceId}`);
      return res.body.state ? res.body : null;
    }, 'state in the overview');
    assert.equal(ov.state.totals.money, '981234567890');
    assert.equal(ov.state.mod.status, 'off');
    assert.equal(ov.state.scoreboard.title, 'SIMULATOR');
    assert.ok(ov.stateAt >= before && ov.stateAt <= Date.now());
    assert.equal(ov.device.online, true);

    // A snapshot with wrong types is ignored; the last good one stays.
    dev.sendState({ inWorld: 'yes', mod: { enabled: true, status: 'fishing' } });
    dev.sendState({ nonsense: true });
    await sleep(100);
    assert.equal((await owner.get(`/api/overview?deviceId=${dev.creds.deviceId}`)).body.state.totals.money, '981234567890');

    // After the device is gone the snapshot is still there (from the database), marked by its time.
    await dev.close();
    await waitFor(async () => (await deviceRow(dev.creds.deviceId)).online === false, 'offline');
    const later = (await owner.get(`/api/overview?deviceId=${dev.creds.deviceId}`)).body;
    assert.equal(later.device.online, false);
    assert.equal(later.state.totals.tokens, '5123456');
    assert.equal(later.stateAt, ov.stateAt);
  });

  it('revoking closes the socket with 4401 at once and the token stops working', async () => {
    const dev = await connectDevice(t, owner, 'Revoke PC');
    const res = await owner.post(`/api/devices/${dev.creds.deviceId}/revoke`);
    assert.equal(res.status, 200);
    assert.equal(res.body.device.online, false);
    assert.ok(res.body.device.revokedAt > 0);
    await waitFor(() => dev.lastClose, 'socket close');
    assert.equal(dev.lastClose!.code, 4401);
    // The token is dead for every endpoint.
    await assert.rejects(dev.connect(), (err: any) => err.status === 401);
    assert.equal((await dev.uploadScreenshotRaw()).status, 401);
    const unpair = await new Client(t.base, null).post('/api/device/unpair', undefined, { Authorization: `Bearer ${dev.creds.token}` });
    assert.equal(unpair.status, 401);
    assert.equal((await owner.post('/api/devices/11111111-2222-3333-4444-555555555555/revoke')).status, 404);
  });

  it('unpair revokes the calling device', async () => {
    const dev = await connectDevice(t, owner, 'Unpair PC');
    const res = await new Client(t.base, null).post('/api/device/unpair', undefined, { Authorization: `Bearer ${dev.creds.token}` });
    assert.equal(res.status, 200);
    assert.deepEqual(res.body, { ok: true });
    await waitFor(() => dev.lastClose, 'socket close');
    assert.equal(dev.lastClose!.code, 4401);
    assert.ok((await deviceRow(dev.creds.deviceId)).revokedAt > 0);
    await assert.rejects(dev.connect(), (err: any) => err.status === 401);
  });

  it('a second connection of the same device closes the first with 4409', async () => {
    const first = await connectDevice(t, owner, 'Twice PC');
    const second = new SimulatedDevice(first.creds, { heartbeat: false });
    await second.connect();
    await waitFor(() => first.lastClose, 'first socket close');
    assert.equal(first.lastClose!.code, 4409);
    assert.equal(second.connected, true);
    await sleep(100);
    assert.equal((await deviceRow(first.creds.deviceId)).online, true, 'still online through the new socket');
    // No "disconnected" line for a replaced socket.
    const lines = (await owner.get(`/api/activity?deviceId=${first.creds.deviceId}`)).body.items;
    assert.deepEqual(lines.map((l: any) => l.kind), ['device_online']);
    await second.close();
  });

  it('answers pings, sends its own, and drops a socket that went silent', async () => {
    const dev = await connectDevice(t, owner, 'Heartbeat PC');
    dev.send({ t: 'ping', ts: 12345 });
    const pong = await waitFor(() => dev.frames.find((f) => f.t === 'pong'), 'pong');
    assert.equal((pong as any).ts, 12345);
    assert.ok(Math.abs((pong as any).now - Date.now()) < 5000);
    // The backend pings after 150 ms without sending anything; the simulator answers.
    await waitFor(() => dev.frames.find((f) => f.t === 'ping'), 'ping from the backend');
    await sleep(900);
    assert.equal(dev.connected, true, 'answered pings keep the socket open');

    const frozen = await connectDevice(t, owner, 'Frozen PC', { answerPings: false });
    await waitFor(() => frozen.lastClose, 'silent socket dropped', 3000);
    assert.equal((await deviceRow(frozen.creds.deviceId)).online, false);
    await dev.close();
  });

  it('ignores unknown frames and frames that are not JSON', async () => {
    const dev = await connectDevice(t, owner, 'Odd PC');
    dev.send({ t: 'something_new', value: 1 });
    (dev as any).ws.send('this is not json');
    (dev as any).ws.send(Buffer.from([1, 2, 3]));
    dev.send({ t: 'ping', ts: 1 });
    await waitFor(() => dev.frames.find((f) => f.t === 'pong'), 'still answering');
    assert.equal(dev.connected, true);
    await dev.close();
  });

  it('takes the higher command counter from hello', async () => {
    const dev = await pairDevice(t, owner, 'Seq PC');
    dev.lastCommandSeq = 41;
    await dev.connect();
    const row = await waitFor(
      async () => {
        const r = await t.db.one<{ last_command_seq: number }>('SELECT last_command_seq FROM devices WHERE id = $1', [dev.creds.deviceId]);
        return r!.last_command_seq === 41 ? r : null;
      },
      'counter raised',
    );
    assert.equal(row.last_command_seq, 41);
    const cmd = await owner.post('/api/commands', { type: 'start', deviceId: dev.creds.deviceId });
    assert.equal(cmd.status, 201);
    assert.equal(cmd.body.command.seq, 42);
    await dev.close();
  });
});

/** A device socket written by hand: it sends what it is told and never answers a close frame. */
async function rawDeviceSocket(base: string, token: string) {
  const url = new URL(base);
  const sock = net.connect(Number(url.port), url.hostname);
  await once(sock, 'connect');
  let closed = false;
  sock.on('close', () => (closed = true));
  sock.on('error', () => undefined);
  sock.write(
    `GET /ws/device HTTP/1.1\r\nHost: ${url.host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n` +
      `Sec-WebSocket-Key: ${crypto.randomBytes(16).toString('base64')}\r\nSec-WebSocket-Version: 13\r\n` +
      `Authorization: Bearer ${token}\r\n\r\n`,
  );
  await new Promise<void>((resolve, reject) => {
    let head = '';
    const onData = (d: Buffer) => {
      head += d.toString('latin1');
      if (!head.includes('\r\n\r\n')) return;
      sock.off('data', onData);
      sock.on('data', () => undefined); // everything after the handshake is ignored, close frames too
      if (head.startsWith('HTTP/1.1 101')) resolve();
      else reject(new Error(head.split('\r\n')[0]));
    };
    sock.on('data', onData);
  });
  return {
    get closed() {
      return closed;
    },
    send(frame: Record<string, unknown>): void {
      const payload = Buffer.from(JSON.stringify(frame));
      const len = payload.length;
      assert.ok(len < 65536);
      const header = len < 126 ? Buffer.from([0x81, 0x80 | len]) : Buffer.from([0x81, 0x80 | 126, len >> 8, len & 255]);
      const mask = crypto.randomBytes(4);
      const masked = Buffer.alloc(len);
      for (let i = 0; i < len; i++) masked[i] = payload[i]! ^ mask[i % 4]!;
      if (!sock.destroyed) sock.write(Buffer.concat([header, mask, masked]));
    },
    destroy(): void {
      sock.destroy();
    },
  };
}

describe('a revoked device', () => {
  let t: TestApp;
  let owner: Client;
  before(async () => {
    t = await startApp();
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const texts = async (id: string): Promise<string[]> =>
    (await owner.get(`/api/activity?deviceId=${id}&limit=100`)).body.items.map((i: any) => i.text);

  it('has nothing stored that it sends after the revocation, even when it ignores the close frame', async () => {
    const dev = await pairDevice(t, owner, 'Rogue PC');
    const id = dev.creds.deviceId;
    const raw = await rawDeviceSocket(t.base, dev.creds.token);
    try {
      raw.send({ t: 'events', events: [dev.activity('error', 'error', 'before revoke')] });
      await waitFor(async () => (await texts(id)).includes('before revoke'), 'the frame before the revocation');

      assert.equal((await owner.post(`/api/devices/${id}/revoke`)).status, 200);
      for (let i = 1; i <= 5; i++) {
        raw.send({ t: 'events', events: [dev.activity('error', 'error', `after revoke ${i}`)] });
        raw.send({ t: 'state', state: { ...dev.stateSnapshot(), player: `Rogue${i}` } });
        await sleep(50);
      }
      // The server does not wait the 30 s close timeout for a peer that never answers.
      await waitFor(() => raw.closed, 'the revoked socket to be cut', 6000);
      const after = await texts(id);
      assert.ok(after.includes('before revoke'));
      assert.deepEqual(after.filter((x) => x.startsWith('after revoke')), [], 'nothing sent after the revocation was stored');
      await sleep(100); // the close handling stores a held state snapshot, if there were one
      assert.equal((await owner.get(`/api/overview?deviceId=${id}`)).body.state, null, 'no state after the revocation either');
    } finally {
      raw.destroy();
    }
  });

  it('is refused when its token check ran just before the revocation', async () => {
    const dev = await pairDevice(t, owner, 'Race PC');
    // The revocation has started (in memory) but its database update has not landed yet, so the
    // token still passes the check of the upgrade.
    t.app.ctx.devices.revoke(dev.creds.deviceId);
    await assert.rejects(dev.connect(), /Socket closed before the welcome \(4401\)/);
    assert.equal(dev.lastClose!.code, 4401);
    await sleep(100);
    assert.equal(t.app.ctx.devices.isOnline(dev.creds.deviceId), false);
    assert.ok(!(await texts(dev.creds.deviceId)).some((x) => x.includes('connected')), 'never counted as connected');
  });
});
