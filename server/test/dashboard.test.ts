// The dashboard socket: how a missing sign-in is answered, and totals that move on with time.

import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { SimulatedDevice } from '../dev/simulate-device.js';
import { Client, connectDevice, Dashboard, login, setupOwner, startApp, waitFor, type TestApp } from './helpers.js';

const MIN = 60_000;
const DAY = 24 * 60 * MIN;

/** Waits until the socket is closed and returns the close code. */
async function closeCode(dash: Dashboard): Promise<number> {
  const closed = await waitFor(() => dash.closed, 'the dashboard socket to close');
  return closed.code;
}

describe('dashboard socket sign-in', () => {
  let t: TestApp;
  let owner: Client;
  before(async () => {
    t = await startApp();
    owner = await setupOwner(t);
  });
  after(() => t.close());

  it('closes with 4401 (not an HTTP 401 a browser cannot read) when there is no sign-in', async () => {
    const anon = await Dashboard.open(t, {});
    assert.equal(await closeCode(anon), 4401);
    assert.equal(anon.of('init').length, 0, 'no data without a sign-in');

    const forged = await Dashboard.open(t, { cookie: `autofish_session=${'A'.repeat(43)}` });
    assert.equal(await closeCode(forged), 4401);
    assert.equal(forged.of('init').length, 0);
  });

  it('closes with 4401 when the sign-in has ended before the reconnect', async () => {
    const second = await login(t);
    const cookie = second.cookie;
    assert.equal((await second.post('/api/auth/logout')).status, 200);
    const dash = await Dashboard.open(t, { cookie });
    assert.equal(await closeCode(dash), 4401);
    assert.equal(dash.of('init').length, 0);
  });

  it('still refuses a foreign origin on the upgrade', async () => {
    await assert.rejects(Dashboard.open(t, { cookie: owner.cookie, origin: 'https://evil.example' }), (err: any) => err.status === 403);
  });

  it('opens with a valid sign-in, and an unknown time zone falls back instead of failing every retry', async () => {
    const dash = await Dashboard.open(t, { cookie: owner.cookie, query: '?tz=Not/AZone' });
    const init = await dash.next('init');
    assert.equal(init.overview.tz, 'UTC');
    assert.equal(dash.closed, null);
    await dash.close();
  });
});

describe('dashboard totals without new samples', () => {
  let t: TestApp;
  let owner: Client;
  let dev: SimulatedDevice;
  // Starts at 23:30 UTC, so the test can step over midnight.
  const real = Date.now();
  let clock = Math.ceil(real / DAY) * DAY - 30 * MIN - real;
  const now = () => Date.now() + clock;

  before(async () => {
    t = await startApp({
      now,
      // Ticks every 100 ms; nothing is dropped for silence when the test moves the clock on.
      timings: { heartbeatIdleMs: 400, heartbeatDeadMs: 10 * DAY, totalsRefreshMs: MIN },
    });
    owner = await setupOwner(t);
    dev = await connectDevice(t, owner, 'Totals PC');
  });
  after(() => t.close());

  const sample = (money: string, ts: number) =>
    dev.addEvent(
      'sample',
      { trackerId: dev.creds.trackerId, money, tokens: '0', fish: 0, sold: 0, fishingSec: 0, sessionId: null, status: 'fishing', island: 'Sakura Island', invUsed: 1, invTotal: 36 },
      ts,
    );

  it('moves "last 60 minutes" on and starts "today" over at midnight', async () => {
    sample('0', now() - 10_000);
    sample('2000000000', now());
    await dev.flush();
    await dev.close(); // the game goes offline: no more samples

    const dash = await Dashboard.open(t, { cookie: owner.cookie, query: '?tz=UTC' });
    const init = await dash.next('init');
    assert.equal(init.overview.lastHour.money, '2000000000');
    assert.equal(init.overview.today.money, '2000000000');
    const id = dev.creds.deviceId;

    // 00:01 the next day: today is empty, the last hour still has the earnings.
    clock += 31 * MIN;
    const afterMidnight = await dash.next('totals', (m) => m.deviceId === id && m.today.money === '0');
    assert.equal(afterMidnight.lastHour.money, '2000000000');
    assert.equal(afterMidnight.today.from, Math.ceil(real / DAY) * DAY, 'today starts at midnight UTC');
    assert.equal(afterMidnight.lifetime.money, '2000000000');

    // 00:32: the earnings are more than an hour old.
    clock += 31 * MIN;
    const later = await dash.next('totals', (m) => m.deviceId === id && m.lastHour.money === '0');
    assert.equal(later.today.money, '0');
    assert.equal(later.lifetime.money, '2000000000', 'lifetime is untouched');
    await dash.close();
  });
});
