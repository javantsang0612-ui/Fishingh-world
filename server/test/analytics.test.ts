// Analytics against numbers worked out by hand. The data set is small on purpose, so every
// expected figure can be checked from the table below.
//
// Samples of device A (one tracker), times in UTC:
//
//  #  time               money  tokens fish sold fishingSec | difference to the one before
//  1  2026-03-09 22:30    1000   100    10    0      0      | first sample: nothing
//  2  2026-03-09 22:45    1100   110    12    0    900      | +100  +10   +2  +0   +900
//  3  2026-03-09 23:15    1400   310    15    5   2700      | +300  +200  +3  +5  +1800  (a sale)
//  4  2026-03-10 00:10    1450   315    16    5   3000      | +50   +5    +1  +0   +300
//  5  2026-03-10 00:50    2000   330    20   12   5400      | +550  +15   +4  +7  +2400  (a sale)
//  6  2026-03-10 12:00    2600   350    30   20   9000      | +600  +20   +10 +8  +3600  (a sale)
//  7  2026-03-11 08:00    3000   380    35   20  12600      | +400  +30   +5  +0  +3600
//  8  2026-03-16 10:00    3500   390    40   30  16200      | +500  +10   +5  +10 +3600  (a sale)
//  9  2026-04-02 10:00    4500   480    50   40  19800      | +1000 +90   +10 +10 +3600  (a sale)
//
// Sessions: S1 from 03-09 22:30 to 03-10 00:50 (two events), S2 from 03-10 11:00 to 12:00.
// The backend's clock stands still at 2026-04-02 12:00 UTC (a Thursday).

import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { SimulatedDevice } from '../dev/simulate-device.js';
import { Client, connectDevice, login, setupOwner, startApp, type TestApp } from './helpers.js';

const utc = (s: string) => Date.parse(s.replace(' ', 'T') + ':00Z');
const NOW = utc('2026-04-02 12:00');
const HOUR = 3_600_000;

let t: TestApp;
let owner: Client;
let A: SimulatedDevice;
let B: SimulatedDevice;
const clock = { t: NOW };

const row = (p: any) => [p.money, p.tokens, p.fish, p.sold, p.fishingSec, p.sales, p.samples];
const tot = (p: any) => [p.money, p.tokens, p.fish, p.sold, p.fishingSec, p.sales];
const ZERO = ['0', '0', 0, 0, 0, 0, 0];

function sample(dev: SimulatedDevice, at: string, money: number, tokens: number, fish: number, sold: number, fishingSec: number, sessionId: string | null = null) {
  dev.addEvent(
    'sample',
    { trackerId: dev.creds.trackerId, money: String(money), tokens: String(tokens), fish, sold, fishingSec, sessionId, status: 'fishing', island: 'Sakura Island', invUsed: 1, invTotal: 36 },
    utc(at),
  );
}

function session(dev: SimulatedDevice, at: string, o: Record<string, unknown>) {
  dev.addEvent('session', { endedAt: null, idleSec: 0, islandSwitches: 0, endReason: null, ...o }, utc(at));
}

before(async () => {
  t = await startApp({ now: () => clock.t });
  owner = await setupOwner(t);
  A = await connectDevice(t, owner, 'Device A');
  sample(A, '2026-03-09 22:30', 1000, 100, 10, 0, 0);
  sample(A, '2026-03-09 22:45', 1100, 110, 12, 0, 900, 'S1');
  sample(A, '2026-03-09 23:15', 1400, 310, 15, 5, 2700, 'S1');
  sample(A, '2026-03-10 00:10', 1450, 315, 16, 5, 3000, 'S1');
  sample(A, '2026-03-10 00:50', 2000, 330, 20, 12, 5400, 'S1');
  sample(A, '2026-03-10 12:00', 2600, 350, 30, 20, 9000, 'S2');
  sample(A, '2026-03-11 08:00', 3000, 380, 35, 20, 12600);
  sample(A, '2026-03-16 10:00', 3500, 390, 40, 30, 16200);
  sample(A, '2026-04-02 10:00', 4500, 480, 50, 40, 19800);
  const s1 = { sessionId: 'S1', startedAt: utc('2026-03-09 22:30') };
  session(A, '2026-03-09 23:15', { ...s1, durationSec: 2700, activeSec: 2700, money: '400', tokens: '210', fish: 5, sold: 5, islandSwitches: 1 });
  session(A, '2026-03-10 00:50', {
    ...s1, endedAt: utc('2026-03-10 00:50'), durationSec: 8400, activeSec: 5400, idleSec: 3000,
    money: '1000', tokens: '50', fish: 10, sold: 12, islandSwitches: 3, endReason: 'Stopped in game',
  });
  session(A, '2026-03-10 12:00', {
    sessionId: 'S2', startedAt: utc('2026-03-10 11:00'), endedAt: utc('2026-03-10 12:00'), durationSec: 3600, activeSec: 3600,
    money: '600', tokens: '20', fish: 10, sold: 8, endReason: 'Stopped from the dashboard',
  });
  await A.flush();

  // Device B: samples around the clock changes in New York (2026-03-08 and 2026-11-01).
  B = await connectDevice(t, owner, 'Device B');
  sample(B, '2026-03-08 04:30', 0, 0, 0, 0, 0); //   03-07 23:30 EST
  sample(B, '2026-03-08 05:30', 10, 0, 0, 0, 0); //  03-08 00:30 EST   +10
  sample(B, '2026-03-09 03:30', 30, 0, 0, 0, 0); //  03-08 23:30 EDT   +20
  sample(B, '2026-03-09 04:30', 70, 0, 0, 0, 0); //  03-09 00:30 EDT   +40
  await B.flush();
});
after(async () => {
  await A.close();
  await B.close();
  await t.close();
});

const series = (dev: SimulatedDevice, q: string) => owner.get(`/api/analytics/series?deviceId=${dev.creds.deviceId}&${q}`);

describe('series', () => {
  it('sums by hour (UTC) and fills empty buckets with zeros', async () => {
    const res = await series(A, `from=${utc('2026-03-09 21:00')}&to=${utc('2026-03-10 02:00')}&bucket=hour&tz=UTC`);
    assert.equal(res.status, 200);
    assert.equal(res.body.bucket, 'hour');
    assert.equal(res.body.tz, 'UTC');
    assert.equal(res.body.tokenRate, '0');
    assert.deepEqual(
      res.body.points.map((p: any) => [new Date(p.t).toISOString().slice(0, 16), ...row(p)]),
      [
        ['2026-03-09T21:00', ...ZERO],
        ['2026-03-09T22:00', '100', '10', 2, 0, 900, 0, 2],
        ['2026-03-09T23:00', '300', '200', 3, 5, 1800, 1, 1],
        ['2026-03-10T00:00', '600', '20', 5, 7, 2700, 1, 2],
        ['2026-03-10T01:00', ...ZERO],
      ],
    );
  });

  it('puts the active and idle seconds of session events into their buckets', async () => {
    const res = await series(A, `from=${utc('2026-03-09 22:00')}&to=${utc('2026-03-10 13:00')}&bucket=hour&tz=UTC`);
    const withTime = res.body.points.filter((p: any) => p.activeSec || p.idleSec).map((p: any) => [new Date(p.t).toISOString().slice(0, 16), p.activeSec, p.idleSec]);
    assert.deepEqual(withTime, [
      ['2026-03-09T23:00', 2700, 0],
      ['2026-03-10T00:00', 2700, 3000],
      ['2026-03-10T12:00', 3600, 0],
    ]);
    assert.equal(res.body.points.length, 15);
  });

  it('sums by 15 minutes, 5 minutes and minute', async () => {
    const q = `from=${utc('2026-03-09 22:30')}&to=${utc('2026-03-09 23:30')}&tz=UTC`;
    const quarter = (await series(A, `${q}&bucket=15min`)).body.points;
    assert.deepEqual(
      quarter.map((p: any) => [new Date(p.t).toISOString().slice(11, 16), p.money, p.samples]),
      [['22:30', '0', 1], ['22:45', '100', 1], ['23:00', '0', 0], ['23:15', '300', 1]],
    );
    const five = (await series(A, `${q}&bucket=5min`)).body.points;
    assert.equal(five.length, 12);
    assert.deepEqual(five.filter((p: any) => p.samples).map((p: any) => [new Date(p.t).toISOString().slice(11, 16), p.money]), [['22:30', '0'], ['22:45', '100'], ['23:15', '300']]);
    const minute = (await series(A, `${q}&bucket=minute`)).body.points;
    assert.equal(minute.length, 60);
    assert.equal(minute[15].money, '100');
    assert.equal(minute[45].tokens, '200');
  });

  it('cuts days at local midnight: UTC, Berlin (+1) and Kolkata (+5:30) give different days', async () => {
    const q = `from=${utc('2026-03-09 00:00')}&to=${utc('2026-03-12 00:00')}&bucket=day`;
    const days = async (tz: string) =>
      (await series(A, `${q}&tz=${encodeURIComponent(tz)}`)).body.points.map((p: any) => [new Date(p.t).toISOString().slice(0, 16), ...row(p)]);

    assert.deepEqual(await days('UTC'), [
      ['2026-03-09T00:00', '400', '210', 5, 5, 2700, 1, 3], //  samples 1-3
      ['2026-03-10T00:00', '1200', '40', 15, 15, 6300, 2, 3], // samples 4-6
      ['2026-03-11T00:00', '400', '30', 5, 0, 3600, 0, 1], //   sample 7
    ]);
    // Berlin's day starts at 23:00 UTC of the day before: sample 3 (23:15 UTC) is already the 10th.
    assert.deepEqual(await days('Europe/Berlin'), [
      ['2026-03-08T23:00', '100', '10', 2, 0, 900, 0, 2], //    samples 1-2
      ['2026-03-09T23:00', '1500', '240', 18, 20, 8100, 3, 4], // samples 3-6
      ['2026-03-10T23:00', '400', '30', 5, 0, 3600, 0, 1], //   sample 7
      ['2026-03-11T23:00', ...ZERO], //                         the last hour of the range
    ]);
    // Kolkata's day starts at 18:30 UTC: samples 1-6 all fall on its 10th.
    assert.deepEqual(await days('Asia/Kolkata'), [
      ['2026-03-08T18:30', ...ZERO],
      ['2026-03-09T18:30', '1600', '250', 20, 20, 9000, 3, 6],
      ['2026-03-10T18:30', '400', '30', 5, 0, 3600, 0, 1],
      ['2026-03-11T18:30', ...ZERO],
    ]);
  });

  it('cuts hours by the local clock in a zone with a half-hour offset', async () => {
    const res = await series(A, `from=${utc('2026-03-09 22:30')}&to=${utc('2026-03-10 01:30')}&bucket=hour&tz=Asia/Kolkata`);
    // 22:30 UTC is 04:00 in Kolkata: samples 1, 2 and 3 (04:00, 04:15, 04:45) share one hour there.
    assert.deepEqual(
      res.body.points.map((p: any) => [new Date(p.t).toISOString().slice(11, 16), p.money, p.samples]),
      [['22:30', '400', 3], ['23:30', '50', 1], ['00:30', '550', 1]],
    );
  });

  it('sums by week (from Monday) and by month', async () => {
    const q = `from=${utc('2026-03-01 00:00')}&to=${utc('2026-04-03 00:00')}&tz=UTC`;
    const weeks = (await series(A, `${q}&bucket=week`)).body.points;
    assert.deepEqual(
      weeks.map((p: any) => [new Date(p.t).toISOString().slice(0, 10), p.money, p.tokens]),
      [
        ['2026-02-23', '0', '0'],
        ['2026-03-02', '0', '0'],
        ['2026-03-09', '2000', '280'], // samples 2-7
        ['2026-03-16', '500', '10'],
        ['2026-03-23', '0', '0'],
        ['2026-03-30', '1000', '90'],
      ],
    );
    const months = (await series(A, `${q}&bucket=month`)).body.points;
    assert.deepEqual(
      months.map((p: any) => [new Date(p.t).toISOString().slice(0, 10), ...row(p)]),
      [
        ['2026-03-01', '2500', '290', 30, 30, 16200, 4, 8],
        ['2026-04-01', '1000', '90', 10, 10, 3600, 1, 1],
      ],
    );
  });

  it('the sum over any bucket size is the same total', async () => {
    const q = `from=${utc('2026-03-09 00:00')}&to=${utc('2026-03-12 00:00')}`;
    for (const bucket of ['5min', '15min', 'hour', 'day', 'week', 'month']) {
      for (const tz of ['UTC', 'Asia/Kolkata', 'America/New_York']) {
        const points = (await series(A, `${q}&bucket=${bucket}&tz=${tz}`)).body.points;
        const sum = (k: string) => points.reduce((a: number, p: any) => a + Number(p[k]), 0);
        assert.deepEqual([sum('money'), sum('tokens'), sum('fish'), sum('sold'), sum('fishingSec'), sum('samples')], [2000, 280, 25, 20, 12600, 7], `${bucket} ${tz}`);
      }
    }
  });

  it('follows daylight saving time: the 23-hour day in New York is one bucket', async () => {
    const res = await series(B, `from=${utc('2026-03-07 05:00')}&to=${utc('2026-03-10 04:00')}&bucket=day&tz=America/New_York`);
    assert.deepEqual(
      res.body.points.map((p: any) => [new Date(p.t).toISOString().slice(0, 16), p.money, p.samples]),
      [
        ['2026-03-07T05:00', '0', 1], //  midnight EST is 05:00 UTC
        ['2026-03-08T05:00', '30', 2], // this day has 23 hours
        ['2026-03-09T04:00', '40', 1], // midnight EDT is 04:00 UTC
      ],
    );
  });

  it('keeps the two 01:00 hours apart when clocks are set back', async () => {
    // Seven months on, the owner's sign-in has expired (as it should): sign in again for this test.
    clock.t = utc('2026-11-02 00:00');
    try {
    const later = await login(t);
    const C = await connectDevice(t, later, 'Device C');
    sample(C, '2026-11-01 04:30', 0, 0, 0, 0, 0); // 00:30 EDT
    sample(C, '2026-11-01 05:30', 1, 0, 0, 0, 0); // 01:30 EDT
    sample(C, '2026-11-01 06:30', 3, 0, 0, 0, 0); // 01:30 EST, one real hour later
    sample(C, '2026-11-01 07:30', 7, 0, 0, 0, 0); // 02:30 EST
    await C.flush();
    const series = (dev: SimulatedDevice, q: string) => later.get(`/api/analytics/series?deviceId=${dev.creds.deviceId}&${q}`);
    const hours = await series(C, `from=${utc('2026-11-01 04:00')}&to=${utc('2026-11-01 08:00')}&bucket=hour&tz=America/New_York`);
    assert.deepEqual(
      hours.body.points.map((p: any) => [new Date(p.t).toISOString().slice(11, 16), p.money]),
      [['04:00', '0'], ['05:00', '1'], ['06:00', '2'], ['07:00', '4']],
    );
    // That day has 25 hours and is still one day.
    const day = await series(C, `from=${utc('2026-11-01 04:00')}&to=${utc('2026-11-02 05:00')}&bucket=day&tz=America/New_York`);
    assert.deepEqual(day.body.points.map((p: any) => [new Date(p.t).toISOString().slice(0, 16), p.money]), [['2026-11-01T04:00', '7']]);
    await C.close();
    } finally {
      clock.t = NOW;
    }
  });

  it('picks a bucket for auto that gives a readable number of points', async () => {
    const pick = async (ms: number) => {
      const res = await series(A, `from=${NOW - ms}&to=${NOW}&bucket=auto`);
      return [res.body.bucket, res.body.points.length];
    };
    assert.deepEqual(await pick(HOUR), ['minute', 60]);
    assert.deepEqual(await pick(6 * HOUR), ['5min', 72]);
    assert.deepEqual(await pick(24 * HOUR), ['15min', 96]);
    assert.deepEqual(await pick(7 * 24 * HOUR), ['hour', 168]);
    assert.deepEqual((await pick(30 * 24 * HOUR))[0], 'day');
    assert.deepEqual((await pick(365 * 24 * HOUR))[0], 'week');
    assert.deepEqual((await pick(10 * 365 * 24 * HOUR))[0], 'month');
    // Without parameters: the last 24 hours.
    const def = await owner.get(`/api/analytics/series?deviceId=${A.creds.deviceId}`);
    assert.deepEqual([def.body.from, def.body.to, def.body.bucket], [NOW - 24 * HOUR, NOW, '15min']);
    assert.equal(def.body.points.reduce((a: number, p: any) => a + Number(p.money), 0), 1000);
  });

  it('refuses bad parameters', async () => {
    const bad = [
      `from=${NOW}&to=${NOW - 1}`,
      `from=${NOW}&to=${NOW}`,
      'from=yesterday',
      'bucket=fortnight',
      'tz=Mars/Olympus',
      `tz=${encodeURIComponent("UTC'; DROP TABLE samples; --")}`,
      `from=0&to=${NOW}&bucket=minute`,
      'deviceId=nope',
    ];
    for (const q of bad) {
      const res = await owner.get(`/api/analytics/series?${q}`);
      assert.equal(res.status, 400, q);
      assert.ok(res.body.error, q);
    }
    assert.equal((await owner.get('/api/analytics/series?deviceId=11111111-2222-3333-4444-555555555555')).status, 404);
    assert.equal((await series(A, 'tz=europe/berlin')).body.tz, 'Europe/Berlin', 'the zone name is matched without regard to case');
  });
});

describe('all time', () => {
  it('starts "from=first" at the first sample of the device', async () => {
    const res = await owner.get(`/api/analytics/summary?deviceId=${A.creds.deviceId}&from=first&to=${NOW}&tz=UTC`);
    assert.equal(res.status, 200);
    assert.equal(res.body.from, utc('2026-03-09 22:30'));
    assert.equal(res.body.totals.money, '3500');
    const s = await series(A, `from=first&to=${NOW}&bucket=auto&tz=UTC`);
    assert.equal(s.status, 200);
    assert.equal(s.body.from, utc('2026-03-09 22:30'));
    assert.equal(s.body.points.reduce((a: number, p: any) => a + Number(p.money), 0), 3500);
  });
});

describe('summary', () => {
  const from = utc('2026-03-09 22:00');
  const to = utc('2026-03-10 13:00');

  it('gives totals, rates, session figures and the best hour', async () => {
    const res = await owner.get(`/api/analytics/summary?deviceId=${A.creds.deviceId}&from=${from}&to=${to}&tz=UTC`);
    assert.equal(res.status, 200);
    const s = res.body;
    // samples 2-6
    assert.deepEqual(tot(s.totals), ['1600', '250', 20, 20, 9000, 3]);
    // 9000 s of fishing = 2.5 h = 150 min
    assert.deepEqual(s.perFishingHour, { money: '640', tokens: '100', fish: '8' });
    assert.deepEqual(s.perFishingMinute, { money: '10.6667', tokens: '1.6667', fish: '0.1333' });
    // the range is 15 hours long
    assert.deepEqual(s.perWallHour, { money: '106.6667', tokens: '16.6667', fish: '1.3333' });
    // S1 and S2 started in the range
    assert.equal(s.sessions, 2);
    assert.deepEqual(s.avgPerSession, { money: '800', tokens: '35', fish: '10', sold: '10', durationSec: '6000' });
    // 2700 + 2700 + 3600 active, 3000 idle; island switches 1 + 2
    assert.deepEqual([s.activeSec, s.idleSec, s.islandSwitches], [9000, 3000, 3]);
    // With tokenRate 0, the hours 00:00 and 12:00 both made 600; 12:00 caught more fish.
    assert.deepEqual(s.bestHour, { t: utc('2026-03-10 12:00'), money: '600', tokens: '20', fish: 10 });
    assert.equal(s.tokenRate, '0');
  });

  it('ranks the best hour by money + tokens x the current rate, without changing stored figures', async () => {
    assert.equal((await owner.put('/api/settings', { tokenRate: '10' })).status, 200);
    const s = (await owner.get(`/api/analytics/summary?deviceId=${A.creds.deviceId}&from=${from}&to=${to}&tz=UTC`)).body;
    // 23:00 made 300 + 200 tokens x 10 = 2300; 12:00 made 600 + 20 x 10 = 800.
    assert.deepEqual(s.bestHour, { t: utc('2026-03-09 23:00'), money: '300', tokens: '200', fish: 3 });
    assert.equal(s.tokenRate, '10');
    assert.deepEqual(tot(s.totals), ['1600', '250', 20, 20, 9000, 3], 'raw money and tokens are untouched by the rate');
    await owner.put('/api/settings', { tokenRate: '0' });
  });

  it('answers with zeros and nulls for a range without data', async () => {
    const s = (await owner.get(`/api/analytics/summary?deviceId=${A.creds.deviceId}&from=${utc('2026-01-01 00:00')}&to=${utc('2026-01-02 00:00')}`)).body;
    assert.deepEqual(tot(s.totals), ['0', '0', 0, 0, 0, 0]);
    assert.equal(s.perFishingHour, null);
    assert.equal(s.perFishingMinute, null);
    assert.deepEqual(s.perWallHour, { money: '0', tokens: '0', fish: '0' });
    assert.deepEqual([s.sessions, s.avgPerSession, s.bestHour, s.activeSec, s.idleSec], [0, null, null, 0, 0]);
  });

  it('clips the wall-clock time to now for a range that reaches into the future', async () => {
    // from 10:00 to tomorrow: only the two hours until "now" (12:00) count. Sample 9 made 1000.
    const s = (await owner.get(`/api/analytics/summary?deviceId=${A.creds.deviceId}&from=${utc('2026-04-02 10:00')}&to=${utc('2026-04-03 10:00')}`)).body;
    assert.equal(s.totals.money, '1000');
    assert.equal(s.perWallHour.money, '500');
  });
});

describe('periods', () => {
  it('gives today, yesterday, weeks, months and lifetime (UTC)', async () => {
    const p = (await owner.get(`/api/analytics/periods?deviceId=${A.creds.deviceId}&tz=UTC`)).body;
    assert.deepEqual(tot(p.today), ['1000', '90', 10, 10, 3600, 1]);
    assert.equal(p.today.from, utc('2026-04-02 00:00'));
    assert.deepEqual(tot(p.yesterday), ['0', '0', 0, 0, 0, 0]);
    assert.deepEqual([p.yesterday.from, p.yesterday.to], [utc('2026-04-01 00:00'), utc('2026-04-02 00:00')]);
    assert.deepEqual(tot(p.thisWeek), ['1000', '90', 10, 10, 3600, 1]);
    assert.equal(p.thisWeek.from, utc('2026-03-30 00:00'), 'the week starts on Monday');
    assert.deepEqual(tot(p.lastWeek), ['0', '0', 0, 0, 0, 0]);
    assert.deepEqual([p.lastWeek.from, p.lastWeek.to], [utc('2026-03-23 00:00'), utc('2026-03-30 00:00')]);
    assert.deepEqual(tot(p.thisMonth), ['1000', '90', 10, 10, 3600, 1]);
    assert.deepEqual(tot(p.lastMonth), ['2500', '290', 30, 30, 16200, 4]); // samples 2-8
    assert.deepEqual([p.lastMonth.from, p.lastMonth.to], [utc('2026-03-01 00:00'), utc('2026-04-01 00:00')]);
    assert.deepEqual(tot(p.lifetime), ['3500', '380', 40, 40, 19800, 5]);

    assert.equal(p.days.length, 30);
    assert.equal(p.days[0].t, utc('2026-03-04 00:00'));
    assert.equal(p.days[29].t, utc('2026-04-02 00:00'));
    const day = (d: string) => p.days.find((x: any) => x.t === utc(`${d} 00:00`)).money;
    assert.deepEqual([day('2026-03-09'), day('2026-03-10'), day('2026-03-11'), day('2026-03-16'), day('2026-04-02')], ['400', '1200', '400', '500', '1000']);
    assert.equal(p.days.reduce((a: number, x: any) => a + Number(x.money), 0), 3500);

    assert.equal(p.weeks.length, 12);
    assert.deepEqual(p.weeks.slice(-4).map((w: any) => [new Date(w.t).toISOString().slice(0, 10), w.money]), [
      ['2026-03-09', '2000'], ['2026-03-16', '500'], ['2026-03-23', '0'], ['2026-03-30', '1000'],
    ]);
    assert.equal(p.months.length, 12);
    assert.equal(p.months[0].t, utc('2025-05-01 00:00'));
    assert.deepEqual(p.months.slice(-2).map((m: any) => [new Date(m.t).toISOString().slice(0, 10), m.money]), [['2026-03-01', '2500'], ['2026-04-01', '1000']]);
  });

  it('moves "today" with the time zone', async () => {
    // In Auckland (UTC+13) it is already 01:00 on April 3rd: sample 9 was earned yesterday there.
    const p = (await owner.get(`/api/analytics/periods?deviceId=${A.creds.deviceId}&tz=Pacific/Auckland`)).body;
    assert.equal(p.today.from, utc('2026-04-02 11:00'));
    assert.equal(p.today.money, '0');
    assert.equal(p.yesterday.money, '1000');
    assert.deepEqual(tot(p.lifetime), ['3500', '380', 40, 40, 19800, 5], 'lifetime does not depend on the zone');
  });

  it('uses the time zone from the settings when the request names none', async () => {
    await owner.put('/api/settings', { timezone: 'Pacific/Auckland' });
    const p = (await owner.get(`/api/analytics/periods?deviceId=${A.creds.deviceId}`)).body;
    assert.equal(p.tz, 'Pacific/Auckland');
    assert.equal(p.yesterday.money, '1000');
    await owner.put('/api/settings', { timezone: 'browser' });
    assert.equal((await owner.get(`/api/analytics/periods?deviceId=${A.creds.deviceId}`)).body.tz, 'UTC');
  });
});

describe('overview totals', () => {
  it('has lifetime, today and the last hour', async () => {
    clock.t = utc('2026-04-02 10:30');
    const o = (await owner.get(`/api/overview?deviceId=${A.creds.deviceId}&tz=UTC`)).body;
    assert.equal(o.serverTime, clock.t);
    assert.deepEqual(tot(o.lifetime), ['3500', '380', 40, 40, 19800, 5]);
    assert.deepEqual(tot(o.today), ['1000', '90', 10, 10, 3600, 1]);
    assert.deepEqual([o.today.from, o.today.to], [utc('2026-04-02 00:00'), clock.t]);
    assert.deepEqual(tot(o.lastHour), ['1000', '90', 10, 10, 3600, 1]);
    assert.deepEqual([o.lastHour.from, o.lastHour.to], [utc('2026-04-02 09:30'), clock.t]);
    clock.t = utc('2026-04-02 11:30');
    const later = (await owner.get(`/api/overview?deviceId=${A.creds.deviceId}&tz=UTC`)).body;
    assert.equal(later.lastHour.money, '0', 'an hour and a half later it is out of the last hour');
    assert.equal(later.today.money, '1000');
    clock.t = NOW;
  });
});

describe('sessions', () => {
  const list = (q = '') => owner.get(`/api/sessions?deviceId=${A.creds.deviceId}${q}`);

  it('lists sessions with their figures and sorts them', async () => {
    const res = await list();
    assert.equal(res.status, 200);
    assert.deepEqual([res.body.total, res.body.limit, res.body.offset, res.body.tokenRate], [2, 50, 0, '0']);
    assert.deepEqual(res.body.items.map((s: any) => s.id), ['S2', 'S1'], 'newest first by default');
    const s1 = res.body.items[1];
    assert.deepEqual(
      [s1.status, s1.startedAt, s1.endedAt, s1.durationSec, s1.activeSec, s1.idleSec, s1.money, s1.tokens, s1.fish, s1.sold, s1.islandSwitches, s1.endReason],
      ['ended', utc('2026-03-09 22:30'), utc('2026-03-10 00:50'), 8400, 5400, 3000, '1000', '50', 10, 12, 3, 'Stopped in game'],
    );
    // 1000 in 8400 s = 428.57 per hour; S2: 600 in one hour
    assert.equal(s1.moneyPerHour, '428.57');
    assert.equal(res.body.items[0].moneyPerHour, '600');

    const ids = async (q: string) => (await list(q)).body.items.map((s: any) => s.id);
    assert.deepEqual(await ids('&sort=money'), ['S1', 'S2']);
    assert.deepEqual(await ids('&sort=money&order=asc'), ['S2', 'S1']);
    assert.deepEqual(await ids('&sort=moneyPerHour'), ['S2', 'S1']);
    assert.deepEqual(await ids('&sort=durationSec&order=desc'), ['S1', 'S2']);
    assert.deepEqual(await ids('&sort=startedAt&order=asc&limit=1&offset=1'), ['S2']);
    assert.deepEqual(await ids(`&from=${utc('2026-03-10 00:00')}`), ['S2']);
    assert.deepEqual(await ids(`&to=${utc('2026-03-10 00:00')}`), ['S1']);
    assert.equal((await list('&sort=password')).status, 400);
    assert.equal((await list('&order=sideways')).status, 400);
  });

  it('sorts by combined value with the current token rate', async () => {
    // rate 0: S1 1000 > S2 600. rate 20: S1 1000 + 50 x 20 = 2000; S2 600 + 20 x 20 = 1000.
    // rate 20 per hour: S1 2000 / 8400 s = 857 per hour; S2 1000 per hour.
    const ids = async (q: string) => (await list(q)).body.items.map((s: any) => s.id);
    assert.deepEqual(await ids('&sort=combinedPerHour'), ['S2', 'S1']);
    await owner.put('/api/settings', { tokenRate: '20' });
    assert.deepEqual(await ids('&sort=combined'), ['S1', 'S2']);
    assert.deepEqual(await ids('&sort=combinedPerHour'), ['S2', 'S1']);
    await owner.put('/api/settings', { tokenRate: '1000' });
    // rate 1000: S1 51000 in 2.33 h = 21857 per hour; S2 20600 per hour.
    assert.deepEqual(await ids('&sort=combinedPerHour'), ['S1', 'S2']);
    assert.equal((await list()).body.tokenRate, '1000');
    assert.equal((await list()).body.items[1].money, '1000', 'the stored money is not the combined value');
    await owner.put('/api/settings', { tokenRate: '0' });
  });

  it('gives one session with the series of its samples', async () => {
    const res = await owner.get(`/api/sessions/S1?deviceId=${A.creds.deviceId}&bucket=hour&tz=UTC`);
    assert.equal(res.status, 200);
    assert.equal(res.body.session.id, 'S1');
    assert.deepEqual([res.body.series.from, res.body.series.to], [utc('2026-03-09 22:30'), utc('2026-03-10 00:50') + 1]);
    assert.deepEqual(
      res.body.series.points.map((p: any) => [new Date(p.t).toISOString().slice(11, 16), p.money, p.tokens, p.activeSec, p.idleSec, p.samples]),
      [['22:00', '100', '10', 0, 0, 1], ['23:00', '300', '200', 2700, 0, 1], ['00:00', '600', '20', 2700, 3000, 2]],
    );
    // Sample 1 has no session and sample 6 belongs to S2: neither is in S1's series.
    const auto = (await owner.get(`/api/sessions/S1?deviceId=${A.creds.deviceId}`)).body.series;
    assert.equal(auto.bucket, 'minute');
    assert.equal(auto.points.length, 141);
    assert.equal(auto.points.reduce((a: number, p: any) => a + Number(p.money), 0), 1000);
    assert.equal((await owner.get(`/api/sessions/S1?deviceId=${B.creds.deviceId}`)).status, 404, 'not a session of device B');
  });
});

describe('CSV exports', () => {
  const BOM = String.fromCharCode(0xfeff);
  const parse = (text: string) => {
    assert.ok(text.startsWith(BOM), 'starts with a UTF-8 byte order mark');
    assert.ok(text.endsWith('\r\n'));
    return text.slice(1).trimEnd().split('\r\n');
  };

  it('series.csv has the same numbers as the series', async () => {
    const res = await owner.get(`/api/export/series.csv?deviceId=${A.creds.deviceId}&from=${utc('2026-03-09 22:00')}&to=${utc('2026-03-10 01:00')}&bucket=hour&tz=UTC`);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get('content-type'), 'text/csv; charset=utf-8');
    assert.match(res.headers.get('content-disposition')!, /^attachment; filename="autofish-series-2026-04-02\.csv"$/);
    const bytes = Buffer.from(await (await fetch(`${t.base}/api/export/series.csv?deviceId=${A.creds.deviceId}`, { headers: { Cookie: owner.cookie! } })).arrayBuffer());
    assert.deepEqual([...bytes.subarray(0, 3)], [0xef, 0xbb, 0xbf]);
    assert.deepEqual(parse(res.text), [
      'bucket_start,bucket,money,tokens,fish,sold,fishing_sec,active_sec,idle_sec,sales,samples',
      '2026-03-09T22:00:00.000Z,hour,100,10,2,0,900,0,0,0,2',
      '2026-03-09T23:00:00.000Z,hour,300,200,3,5,1800,2700,0,1,1',
      '2026-03-10T00:00:00.000Z,hour,600,20,5,7,2700,2700,3000,1,2',
    ]);
  });

  it('sessions.csv lists every session', async () => {
    const res = await owner.get(`/api/export/sessions.csv?deviceId=${A.creds.deviceId}&sort=startedAt&order=asc`);
    assert.deepEqual(parse(res.text), [
      'session_id,status,started_at,ended_at,duration_sec,active_sec,idle_sec,money,tokens,fish,sold,island_switches,money_per_hour,tokens_per_hour,fish_per_hour,end_reason',
      'S1,ended,2026-03-09T22:30:00.000Z,2026-03-10T00:50:00.000Z,8400,5400,3000,1000,50,10,12,3,428.57,21.43,4.29,Stopped in game',
      'S2,ended,2026-03-10T11:00:00.000Z,2026-03-10T12:00:00.000Z,3600,3600,0,600,20,10,8,0,600,20,10,Stopped from the dashboard',
    ]);
  });

  it('daily.csv has one row per local day, with the sessions started that day', async () => {
    const q = `deviceId=${A.creds.deviceId}&from=${utc('2026-03-09 00:00')}&to=${utc('2026-03-12 00:00')}`;
    assert.deepEqual(parse((await owner.get(`/api/export/daily.csv?${q}&tz=UTC`)).text), [
      'date,day_start,money,tokens,fish,sold,fishing_sec,active_sec,idle_sec,sales,sessions',
      '2026-03-09,2026-03-09T00:00:00.000Z,400,210,5,5,2700,2700,0,1,1',
      '2026-03-10,2026-03-10T00:00:00.000Z,1200,40,15,15,6300,6300,3000,2,1',
      '2026-03-11,2026-03-11T00:00:00.000Z,400,30,5,0,3600,0,0,0,0',
    ]);
    const berlin = parse((await owner.get(`/api/export/daily.csv?${q}&tz=Europe/Berlin`)).text);
    assert.equal(berlin[1], '2026-03-09,2026-03-08T23:00:00.000Z,100,10,2,0,900,0,0,0,1');
    assert.equal(berlin[2], '2026-03-10,2026-03-09T23:00:00.000Z,1500,240,18,20,8100,9000,3000,3,1');
    // Without a range: from the first data until now.
    const all = parse((await owner.get(`/api/export/daily.csv?deviceId=${A.creds.deviceId}&tz=UTC`)).text);
    assert.equal(all.length, 1 + 25); // header + March 9th ... April 2nd
    assert.ok(all[1]!.startsWith('2026-03-09,'));
    assert.ok(all[25]!.startsWith('2026-04-02,2026-04-02T00:00:00.000Z,1000,90,'));
  });

  it('activity.csv quotes text and defuses spreadsheet formulas', async () => {
    const D = await connectDevice(t, owner, 'Device D');
    D.addEvent('activity', { kind: 'sold', level: 'info', text: 'Sold 21 fish for $276.97B, "nice"' }, utc('2026-04-01 10:00'));
    D.addEvent('activity', { kind: 'error', level: 'error', text: '=HYPERLINK("http://evil.example","click")' }, utc('2026-04-01 11:00'));
    await D.flush();
    const res = await owner.get(`/api/export/activity.csv?deviceId=${D.creds.deviceId}&to=${utc('2026-04-02 00:00')}`);
    assert.deepEqual(parse(res.text), [
      'time,kind,level,source,text',
      `2026-04-01T11:00:00.000Z,error,error,mod,"'=HYPERLINK(""http://evil.example"",""click"")"`,
      '2026-04-01T10:00:00.000Z,sold,info,mod,"Sold 21 fish for $276.97B, ""nice"""',
    ]);
    const onlyErrors = parse((await owner.get(`/api/export/activity.csv?deviceId=${D.creds.deviceId}&level=error`)).text);
    assert.equal(onlyErrors.length, 2);
    await D.close();
  });
});
