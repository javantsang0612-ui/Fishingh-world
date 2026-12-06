// Ingest: events are stored exactly once, differences are right, sessions keep the newest event.

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { after, before, describe, it } from 'node:test';
import type { SimulatedDevice } from '../dev/simulate-device.js';
import { SimulatedDevice as Sim } from '../dev/simulate-device.js';
import { Client, connectDevice, setupOwner, sleep, startApp, waitFor, type TestApp } from './helpers.js';

let t: TestApp;
let owner: Client;
before(async () => {
  t = await startApp();
  owner = await setupOwner(t);
});
after(() => t.close());

const count = async (table: string, deviceId: string) =>
  (await t.db.one<{ n: number }>(`SELECT COUNT(*) AS n FROM ${table} WHERE device_id = $1`, [deviceId]))!.n;

const lifetime = async (deviceId: string) => (await owner.get(`/api/overview?deviceId=${deviceId}`)).body.lifetime;

function sample(dev: SimulatedDevice, o: Record<string, unknown>, ts?: number) {
  return dev.addEvent(
    'sample',
    { trackerId: dev.creds.trackerId, money: '0', tokens: '0', fish: 0, sold: 0, fishingSec: 0, sessionId: null, status: 'fishing', island: 'Sakura Island', invUsed: 1, invTotal: 36, ...o },
    ts,
  );
}

const diffs = (deviceId: string) =>
  t.db.rows(
    `SELECT seq, d_money::text AS m, d_tokens::text AS k, d_fish AS f, d_sold AS s, d_fishing_sec AS sec
       FROM samples WHERE device_id = $1 ORDER BY tracker_id = (SELECT tracker_id FROM samples WHERE device_id = $1 ORDER BY id LIMIT 1) DESC, seq`,
    [deviceId],
  );

describe('events are stored once', () => {
  it('stores a repeated frame once and acknowledges both', async () => {
    const dev = await connectDevice(t, owner, 'Dup PC');
    const id = dev.creds.deviceId;
    const events = [
      sample(dev, { money: '1000', tokens: '10', fish: 5, sold: 0, fishingSec: 60 }),
      sample(dev, { money: '1500', tokens: '12', fish: 9, sold: 4, fishingSec: 120 }),
      dev.addEvent('activity', { kind: 'sold', level: 'info', text: 'Sold 4 fish for $500 + 2 tokens.', extra: { count: 4 } }),
      dev.addEvent('chat', { kind: 'player', sender: 'Steve', text: '[VIP] Steve: hi', spans: [{ text: '[VIP] ', color: '#55ffff', bold: true }, { text: 'Steve: hi' }] }),
      dev.addEvent('session', {
        sessionId: 's-1', startedAt: Date.now() - 120_000, endedAt: null, durationSec: 120, activeSec: 110, idleSec: 10,
        money: '500', tokens: '2', fish: 4, sold: 4, islandSwitches: 0, endReason: null,
      }),
    ];
    dev.sendEvents(events);
    dev.sendEvents(events);
    dev.sendEvents(events);
    const acks = await waitFor(() => (dev.frames.filter((f) => f.t === 'ack').length >= 3 ? dev.frames.filter((f) => f.t === 'ack') : null), 'three acks');
    assert.deepEqual(acks.map((a: any) => a.seq), [5, 5, 5], 'the ack carries the highest seq of the frame');

    assert.equal(await count('samples', id), 2);
    assert.equal(await count('chat_messages', id), 1);
    assert.equal(await count('fishing_sessions', id), 1);
    assert.equal(await count('session_ticks', id), 1);
    assert.equal((await t.db.one(`SELECT COUNT(*) AS n FROM activity WHERE device_id = $1 AND source = 'mod'`, [id]))!.n, 1);

    // Totals were counted once: 1500 - 1000, not three times that.
    assert.deepEqual(await lifetime(id), { money: '500', tokens: '2', fish: 4, sold: 4, fishingSec: 60, sales: 1 });

    const chat = (await owner.get(`/api/chat?deviceId=${id}`)).body.items;
    assert.equal(chat.length, 1);
    assert.equal(chat[0].kind, 'player');
    assert.equal(chat[0].sender, 'Steve');
    assert.equal(chat[0].text, '[VIP] Steve: hi');
    assert.deepEqual(chat[0].spans, [{ text: '[VIP] ', color: '#55ffff', bold: true }, { text: 'Steve: hi' }]);
    const act = (await owner.get(`/api/activity?deviceId=${id}&kinds=sold`)).body.items;
    assert.equal(act.length, 1);
    assert.deepEqual([act[0].kind, act[0].level, act[0].text, act[0].extra, act[0].source], ['sold', 'info', 'Sold 4 fish for $500 + 2 tokens.', { count: 4 }, 'mod']);
    await dev.close();
  });

  it('answers the ack only after the frame is stored', async () => {
    const dev = await connectDevice(t, owner, 'Ack PC');
    const id = dev.creds.deviceId;
    let seenAtAck = -1;
    dev.once('ack', () => {
      // Runs the moment the ack arrives: the rows must already be visible to another connection.
      void count('chat_messages', id).then((n) => (seenAtAck = n));
    });
    for (let i = 0; i < 40; i++) dev.chat('system', null, `line ${i}`);
    await dev.flush();
    await waitFor(() => seenAtAck >= 0, 'count at ack time');
    assert.equal(seenAtAck, 40);
    await dev.close();
  });

  it('survives a lost ack: the resend after a reconnect stores nothing twice', async () => {
    const dev = await connectDevice(t, owner, 'Lost ack PC');
    const id = dev.creds.deviceId;
    sample(dev, { money: '5000000', tokens: '100', fish: 10, sold: 0, fishingSec: 100 });
    await dev.flush();

    sample(dev, { money: '5000700', tokens: '130', fish: 17, sold: 7, fishingSec: 160 });
    dev.activity('sold', 'info', 'Sold 7 fish.');
    dev.chat('player', 'Alex', 'hello');
    dev.dropAcks = 1; // the backend stores and acks, but the ack never reaches the mod
    await assert.rejects(dev.flush(300), /No ack/);
    assert.equal(dev.buffer.length, 3, 'unacknowledged events stay in the buffer');
    assert.deepEqual(await lifetime(id), { money: '700', tokens: '30', fish: 7, sold: 7, fishingSec: 60, sales: 1 });

    await dev.drop();
    await sleep(50);
    const welcome = await dev.connect();
    assert.equal(welcome.deviceId, id);
    sample(dev, { money: '5000900', tokens: '130', fish: 19, sold: 7, fishingSec: 220 });
    await dev.flush(); // sends the three old events again, plus the new one
    assert.equal(dev.buffer.length, 0);

    assert.equal(await count('samples', id), 3);
    assert.equal(await count('chat_messages', id), 1);
    assert.equal((await t.db.one(`SELECT COUNT(*) AS n FROM activity WHERE device_id = $1 AND kind = 'sold'`, [id]))!.n, 1);
    assert.deepEqual(await lifetime(id), { money: '900', tokens: '30', fish: 9, sold: 7, fishingSec: 120, sales: 1 });
    await dev.close();
  });

  it('sends no ack and closes the socket when storing fails; the resend is stored once', async () => {
    const dev = await connectDevice(t, owner, 'DB down PC');
    const id = dev.creds.deviceId;
    dev.chat('system', null, 'before the outage');
    await dev.flush();
    await t.db.query('ALTER TABLE chat_messages RENAME TO chat_messages_gone');
    try {
      dev.chat('system', null, 'during the outage');
      sample(dev, { money: '10', tokens: '1', fish: 1, sold: 0, fishingSec: 5 });
      await assert.rejects(dev.flush(2000), /Socket closed/);
      assert.equal(dev.lastClose!.code, 1011);
      assert.equal(dev.buffer.length, 2);
      assert.equal(await count('samples', id), 0, 'the whole frame was rolled back');
    } finally {
      await t.db.query('ALTER TABLE chat_messages_gone RENAME TO chat_messages');
    }
    await dev.connect();
    await dev.flush();
    assert.equal(await count('chat_messages', id), 2);
    assert.equal(await count('samples', id), 1);
    await dev.close();
  });

  it('stores a long backlog sent in frames of 100', async () => {
    const dev = await connectDevice(t, owner, 'Backlog PC');
    for (let i = 0; i < 250; i++) dev.chat(i % 2 ? 'player' : 'system', i % 2 ? 'Steve' : null, `line ${i}`);
    await dev.flush();
    assert.equal(await count('chat_messages', dev.creds.deviceId), 250);
    assert.deepEqual(dev.frames.filter((f) => f.t === 'ack').map((a: any) => a.seq), [100, 200, 250]);
    await dev.close();
  });

  it('skips events that do not fit the protocol, ignores unknown types, and still acknowledges them', async () => {
    const dev = await connectDevice(t, owner, 'Odd events PC');
    const id = dev.creds.deviceId;
    const good = dev.chat('system', null, 'fine');
    const events = [
      good,
      dev.addEvent('sample', { trackerId: 'x', money: 12.5, tokens: '1', fish: 1, sold: 0, fishingSec: 1 }), // money must be a string
      dev.addEvent('sample', { trackerId: 'x', money: '-5', tokens: '1', fish: 1, sold: 0, fishingSec: 1 }),
      dev.addEvent('activity', { kind: 'sold', level: 'loud', text: 'x' }),
      dev.addEvent('chat', { kind: 'whisper', sender: null, text: 'x' }),
      dev.addEvent('weather', { rain: true }), // a type from a future protocol version
      { id: 'no-seq', ts: Date.now(), type: 'chat', data: {} },
      'garbage',
      null,
      dev.addEvent('chat', { kind: 'player', sender: 'Bob', text: 'spans are broken', spans: [{ text: 'x', color: 'red' }] }),
    ];
    dev.send({ t: 'events', events });
    const ack = await waitFor(() => dev.frames.find((f) => f.t === 'ack'), 'ack');
    assert.equal((ack as any).seq, 7);
    assert.equal(await count('samples', id), 0);
    const chat = (await owner.get(`/api/chat?deviceId=${id}`)).body.items;
    assert.deepEqual(chat.map((c: any) => [c.text, c.spans]).reverse(), [['fine', [{ text: 'fine' }]], ['spans are broken', null]]);
    assert.equal((await t.db.one(`SELECT COUNT(*) AS n FROM activity WHERE device_id = $1 AND source = 'mod'`, [id]))!.n, 0);
    assert.equal(dev.connected, true, 'bad events are never fatal');
    await dev.close();
  });

  it('replaces an event time far in the future by the arrival time', async () => {
    const dev = await connectDevice(t, owner, 'Clock PC');
    dev.addEvent('chat', { kind: 'system', sender: null, text: 'from the future' }, Date.now() + 86_400_000);
    dev.addEvent('chat', { kind: 'system', sender: null, text: 'from the past' }, Date.now() - 3_600_000);
    const before = Date.now();
    await dev.flush();
    const rows = await t.db.rows<{ text: string; ts: number }>('SELECT text, ts FROM chat_messages WHERE device_id = $1 ORDER BY seq', [dev.creds.deviceId]);
    assert.ok(rows[0]!.ts >= before - 1000 && rows[0]!.ts <= Date.now() + 1000);
    assert.ok(Math.abs(rows[1]!.ts - (Date.now() - 3_600_000)) < 5000, 'a past time is kept');
    await dev.close();
  });
});

describe('sample differences', () => {
  it('counts nothing for the first sample, whatever the balance, and sums the rest', async () => {
    const dev = await connectDevice(t, owner, 'Diff PC');
    const id = dev.creds.deviceId;
    // The player already owns a fortune when the tracker starts: that is not earnings.
    sample(dev, { money: '981234567890', tokens: '5123456', fish: 99123, sold: 20112, fishingSec: 412345 });
    await dev.flush();
    assert.deepEqual(await lifetime(id), { money: '0', tokens: '0', fish: 0, sold: 0, fishingSec: 0, sales: 0 });

    sample(dev, { money: '981234567890', tokens: '5123456', fish: 99130, sold: 20112, fishingSec: 412405 });
    sample(dev, { money: '981511537890.5', tokens: '5134496', fish: 99144, sold: 20133, fishingSec: 412465 });
    sample(dev, { money: '981511537890.5', tokens: '5134496', fish: 99144, sold: 20133, fishingSec: 412465 }); // nothing changed
    sample(dev, { money: '982000000000.75', tokens: '5140000', fish: 99150, sold: 20140, fishingSec: 412525 });
    await dev.flush();
    assert.deepEqual(
      (await diffs(id)).map((r) => [r.m, r.k, r.f, r.s, r.sec]),
      [
        ['0', '0', 0, 0, 0],
        ['0', '0', 7, 0, 60],
        ['276970000.5', '11040', 14, 21, 60],
        ['0.0', '0', 0, 0, 0],
        ['488462110.25', '5504', 6, 7, 60],
      ],
    );
    // 982000000000.75 - 981234567890 = 765432110.75
    assert.deepEqual(await lifetime(id), { money: '765432110.75', tokens: '16544', fish: 27, sold: 28, fishingSec: 180, sales: 2 });
    await dev.close();
  });

  it('keeps full precision far beyond what a JSON number can hold', async () => {
    const dev = await connectDevice(t, owner, 'Big PC');
    sample(dev, { money: '123456789012345678901234567890.123456', tokens: '9007199254740993' });
    sample(dev, { money: '123456789012345678901234567891.223456', tokens: '9007199254740995' });
    await dev.flush();
    const life = await lifetime(dev.creds.deviceId);
    assert.equal(life.money, '1.1');
    assert.equal(life.tokens, '2');
    await dev.close();
  });

  it('starts from zero again for a new trackerId, without touching the old totals', async () => {
    const dev = await connectDevice(t, owner, 'Tracker PC');
    const id = dev.creds.deviceId;
    sample(dev, { money: '1000', tokens: '10', fish: 10, fishingSec: 100 });
    sample(dev, { money: '4000', tokens: '25', fish: 30, fishingSec: 400 });
    await dev.flush();
    assert.deepEqual(await lifetime(id), { money: '3000', tokens: '15', fish: 20, sold: 0, fishingSec: 300, sales: 0 });

    // The tracker's data file was lost: a new trackerId, counters from zero, then growing.
    const fresh = crypto.randomUUID();
    sample(dev, { trackerId: fresh, money: '500', tokens: '5', fish: 3, fishingSec: 20 });
    await dev.flush();
    assert.deepEqual(await lifetime(id), { money: '3000', tokens: '15', fish: 20, sold: 0, fishingSec: 300, sales: 0 }, 'the first sample of the new tracker adds nothing');
    sample(dev, { trackerId: fresh, money: '900', tokens: '9', fish: 8, fishingSec: 80 });
    // A late sample of the old tracker still continues the old tracker.
    sample(dev, { money: '4100', tokens: '25', fish: 31, fishingSec: 410 });
    await dev.flush();
    assert.deepEqual(await lifetime(id), { money: '3500', tokens: '19', fish: 26, sold: 0, fishingSec: 370, sales: 0 });
    // No warning: the lower counters belong to another tracker.
    assert.equal((await t.db.one(`SELECT COUNT(*) AS n FROM activity WHERE device_id = $1 AND level = 'warn'`, [id]))!.n, 0);
    await dev.close();
  });

  it('gives a zero difference and one warn line when a counter goes down within a tracker', async () => {
    const dev = await connectDevice(t, owner, 'Drop PC');
    const id = dev.creds.deviceId;
    sample(dev, { money: '1000000', tokens: '500', fish: 50, sold: 10, fishingSec: 600 });
    sample(dev, { money: '1500000', tokens: '600', fish: 60, sold: 20, fishingSec: 660 });
    // money and tokens fall (that must never happen for one tracker); fish keeps growing
    const bad = sample(dev, { money: '200000', tokens: '50', fish: 65, sold: 20, fishingSec: 720 });
    sample(dev, { money: '260000', tokens: '80', fish: 70, sold: 25, fishingSec: 780 });
    await dev.flush();
    assert.deepEqual(
      (await diffs(id)).map((r) => [r.m, r.k, r.f, r.s, r.sec]),
      [
        ['0', '0', 0, 0, 0],
        ['500000', '100', 10, 10, 60],
        ['0', '0', 5, 0, 60],
        ['60000', '30', 5, 5, 60],
      ],
    );
    assert.deepEqual(await lifetime(id), { money: '560000', tokens: '130', fish: 20, sold: 15, fishingSec: 180, sales: 2 });

    const warns = (await owner.get(`/api/activity?deviceId=${id}&level=warn`)).body.items;
    assert.equal(warns.length, 1, 'one line for the sample, not one per counter');
    assert.equal(warns[0].kind, 'ambiguous_reading');
    assert.equal(warns[0].source, 'server');
    assert.match(warns[0].text, /money 1500000 -> 200000/);
    assert.match(warns[0].text, /tokens 600 -> 50/);
    assert.equal(warns[0].extra.sampleId, bad.id);

    // The same frame again: no second warning, no change.
    dev.sendEvents([bad]);
    await sleep(150);
    assert.equal((await owner.get(`/api/activity?deviceId=${id}&level=warn`)).body.items.length, 1);
    assert.deepEqual(await lifetime(id), { money: '560000', tokens: '130', fish: 20, sold: 15, fishingSec: 180, sales: 2 });
    await dev.close();
  });

  it('counts a late sample once: the sum is the same in any arrival order', async () => {
    const dev = await connectDevice(t, owner, 'Late PC');
    const id = dev.creds.deviceId;
    const a = sample(dev, { money: '100', tokens: '1', fish: 1, fishingSec: 10 });
    const b = sample(dev, { money: '250', tokens: '4', fish: 5, fishingSec: 70 });
    const c = sample(dev, { money: '900', tokens: '9', fish: 9, fishingSec: 130 });
    const d = sample(dev, { money: '1000', tokens: '12', fish: 12, fishingSec: 190 });
    dev.buffer = [];
    // c arrives before b (frames in the wrong order), and b arrives twice.
    for (const frame of [[a], [c], [d], [b], [b], [a, b, c, d]]) {
      dev.sendEvents(frame);
    }
    await waitFor(() => dev.frames.filter((f) => f.t === 'ack').length >= 6, 'acks');
    assert.deepEqual(
      (await diffs(id)).map((r) => [r.seq, r.m, r.k, r.f, r.sec]),
      [
        [1, '0', '0', 0, 0],
        [2, '150', '3', 4, 60],
        [3, '650', '5', 4, 60],
        [4, '100', '3', 3, 60],
      ],
    );
    assert.deepEqual(await lifetime(id), { money: '900', tokens: '11', fish: 11, sold: 0, fishingSec: 180, sales: 0 });
    await dev.close();
  });

  it('keeps two devices apart', async () => {
    const one = await connectDevice(t, owner, 'One');
    const two = await connectDevice(t, owner, 'Two');
    sample(one, { money: '10' });
    sample(one, { money: '110' });
    sample(two, { money: '7' });
    sample(two, { money: '9' });
    await Promise.all([one.flush(), two.flush()]);
    assert.equal((await lifetime(one.creds.deviceId)).money, '100');
    assert.equal((await lifetime(two.creds.deviceId)).money, '2');
    // The same event ids from another device are that device's own events.
    const twin = new Sim({ ...two.creds, installId: one.creds.installId }, { heartbeat: false });
    await two.close();
    await twin.connect();
    sample(twin, { trackerId: 'other', money: '1' });
    await twin.flush();
    assert.equal(await count('samples', two.creds.deviceId), 3);
    assert.equal(await count('samples', one.creds.deviceId), 2);
    await one.close();
    await twin.close();
  });
});

describe('fishing sessions', () => {
  const sess = (o: Record<string, unknown>) => ({
    sessionId: 'sess-A', startedAt: 1_700_000_000_000, endedAt: null, durationSec: 0, activeSec: 0, idleSec: 0,
    money: '0', tokens: '0', fish: 0, sold: 0, islandSwitches: 0, endReason: null, ...o,
  });

  it('keeps the event with the highest seq, whatever order they arrive in', async () => {
    const dev = await connectDevice(t, owner, 'Session PC');
    const id = dev.creds.deviceId;
    const e1 = dev.addEvent('session', sess({ durationSec: 60, activeSec: 55, idleSec: 5, money: '100', tokens: '1', fish: 3 }));
    const e2 = dev.addEvent('session', sess({ durationSec: 120, activeSec: 100, idleSec: 20, money: '250', tokens: '4', fish: 8, sold: 5, islandSwitches: 1 }));
    const e3 = dev.addEvent('session', sess({
      durationSec: 180, activeSec: 150, idleSec: 30, money: '400', tokens: '6', fish: 12, sold: 9, islandSwitches: 2,
      endedAt: 1_700_000_180_000, endReason: 'Stopped from the dashboard',
    }));
    dev.buffer = [];
    dev.sendEvents([e1]);
    dev.sendEvents([e3]); // the final event overtakes the middle one
    dev.sendEvents([e2]);
    dev.sendEvents([e1]);
    await waitFor(() => dev.frames.filter((f) => f.t === 'ack').length >= 4, 'acks');

    const list = (await owner.get(`/api/sessions?deviceId=${id}`)).body;
    assert.equal(list.total, 1);
    const s = list.items[0];
    assert.deepEqual(
      [s.id, s.status, s.startedAt, s.endedAt, s.durationSec, s.activeSec, s.idleSec, s.money, s.tokens, s.fish, s.sold, s.islandSwitches, s.endReason],
      ['sess-A', 'ended', 1_700_000_000_000, 1_700_000_180_000, 180, 150, 30, '400', '6', 12, 9, 2, 'Stopped from the dashboard'],
    );
    assert.equal(s.moneyPerHour, '8000'); // 400 in 180 s
    assert.equal(s.tokensPerHour, '120');
    assert.equal(s.fishPerHour, '240');

    // One tick per event; what they add up to is the session's final time, counted once.
    const ticks = await t.db.rows(
      'SELECT seq, d_active_sec AS a, d_idle_sec AS i, d_island_switches AS sw FROM session_ticks WHERE device_id = $1 ORDER BY seq',
      [id],
    );
    assert.deepEqual(ticks.map((r) => [r.seq, r.a, r.i, r.sw]), [[1, 55, 5, 0], [2, 0, 0, 0], [3, 95, 25, 2]]);
    await dev.close();
  });

  it('reports a session without an end as open while the device is online, interrupted after', async () => {
    const dev = await connectDevice(t, owner, 'Open PC');
    const id = dev.creds.deviceId;
    dev.addEvent('session', sess({ sessionId: 'old', startedAt: 1_700_000_000_000, durationSec: 50, activeSec: 50 }));
    dev.addEvent('session', sess({ sessionId: 'new', startedAt: 1_700_000_100_000, durationSec: 10, activeSec: 10 }));
    await dev.flush();
    const status = async () =>
      Object.fromEntries((await owner.get(`/api/sessions?deviceId=${id}`)).body.items.map((s: any) => [s.id, s.status]));
    // "old" never got an end and a newer session exists: the game closed or crashed.
    assert.deepEqual(await status(), { old: 'interrupted', new: 'open' });
    await dev.close();
    await waitFor(async () => (await status()).new === 'interrupted', 'interrupted after the disconnect');
    const detail = await owner.get(`/api/sessions/new?deviceId=${id}`);
    assert.equal(detail.status, 200);
    assert.equal(detail.body.session.status, 'interrupted');
    assert.equal((await owner.get('/api/sessions/does-not-exist')).status, 404);
  });
});
