// Remote commands: validation, conflicts, the status lifecycle, timeouts, replay protection.

import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { SimulatedDevice } from '../dev/simulate-device.js';
import { Client, connectDevice, pairDevice, setupOwner, sleep, startApp, waitFor, type TestApp } from './helpers.js';

const OFFLINE = 'The mod is not connected, so commands cannot be sent.';

describe('commands', () => {
  let t: TestApp;
  let owner: Client;
  before(async () => {
    t = await startApp({ timings: { commandAckMs: 400, commandRunMs: 900 } });
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const send = (dev: SimulatedDevice | null, body: Record<string, unknown>, headers?: Record<string, string>) =>
    owner.post('/api/commands', { ...(dev ? { deviceId: dev.creds.deviceId } : {}), ...body }, headers);
  const audit = async (dev: SimulatedDevice) => (await owner.get(`/api/commands?deviceId=${dev.creds.deviceId}`)).body;
  const byId = async (dev: SimulatedDevice, id: string) => (await audit(dev)).items.find((c: any) => c.id === id);
  const waitStatus = (dev: SimulatedDevice, id: string, status: string) =>
    waitFor(async () => {
      const c = await byId(dev, id);
      return c.status === status ? c : null;
    }, `command ${status}`);

  it('refuses when no device is paired, and when the device is offline', async () => {
    const none = await send(null, { type: 'start' });
    assert.equal(none.status, 404);
    assert.equal(none.body.error, 'No device is paired yet.');

    const dev = await pairDevice(t, owner, 'Offline PC');
    const res = await send(dev, { type: 'start' });
    assert.equal(res.status, 503);
    assert.deepEqual(res.body, { error: OFFLINE });
    // Nothing is stored for later: a command is never queued.
    assert.equal((await audit(dev)).total, 0);
    await dev.connect();
    await sleep(50);
    assert.equal(dev.commands.length, 0);
    await dev.close();
    await waitFor(async () => (await send(dev, { type: 'start' })).status === 503, 'offline again');
  });

  it('runs the whole lifecycle: pending, received, executing, completed', async () => {
    const dev = await connectDevice(t, owner, 'Lifecycle PC');
    const before = Date.now();
    const res = await send(dev, { type: 'start' }, { 'User-Agent': 'TestBrowser/1.0' });
    assert.equal(res.status, 201);
    const c = res.body.command;
    assert.equal(c.status, 'pending');
    assert.equal(c.type, 'start');
    assert.equal(c.seq, 1);
    assert.deepEqual(c.args, {});
    assert.equal(c.deviceId, dev.creds.deviceId);
    assert.equal(c.username, 'owner');
    assert.equal(c.userAgent, 'TestBrowser/1.0');
    assert.equal(c.ip, '127.0.0.1');
    assert.ok(c.createdAt >= before && c.createdAt <= Date.now());
    assert.equal(c.expiresAt, c.createdAt + 30_000);
    assert.equal(c.sentAt, c.createdAt);

    const done = await waitStatus(dev, c.id, 'completed');
    assert.equal(done.message, 'Fishing started.');
    assert.ok(done.createdAt <= done.receivedAt && done.receivedAt <= done.executingAt && done.executingAt <= done.finishedAt);

    // What the mod got: one frame, as PROTOCOL.md section 2.2 describes it.
    assert.deepEqual(dev.commands, [
      { t: 'cmd', id: c.id, seq: 1, type: 'start', args: {}, issuedAt: c.createdAt, expiresAt: c.createdAt + 30_000 },
    ]);

    // One "command" activity line with the outcome.
    const line = await waitFor(async () => {
      const items = (await owner.get(`/api/activity?deviceId=${dev.creds.deviceId}&kinds=command`)).body.items;
      return items.find((i: any) => i.source === 'server');
    }, 'command activity line');
    assert.equal(line.text, 'Remote command start completed: Fishing started.');
    assert.equal(line.level, 'info');
    assert.deepEqual(line.extra, { commandId: c.id, type: 'start', status: 'completed' });

    // A failure reported by the mod is kept with its message.
    const resume = await send(dev, { type: 'resume' });
    const failed = await waitStatus(dev, resume.body.command.id, 'failed');
    assert.equal(failed.message, 'Not paused.');
    assert.equal(failed.seq, 2);
    // The activity line is written just after the status: wait for it rather than race it.
    const lines = await waitFor(async () => {
      const items = (await owner.get(`/api/activity?deviceId=${dev.creds.deviceId}&kinds=command`)).body.items.filter((i: any) => i.source === 'server');
      return items.length === 2 ? items : null;
    }, 'second command activity line');
    assert.equal(lines.length, 2);
    assert.equal(lines[0].text, 'Remote command resume failed: Not paused.');
    assert.equal(lines[0].level, 'warn');
    await dev.close();
  });

  it('fails a command the mod never acknowledges', async () => {
    const dev = await connectDevice(t, owner, 'Silent PC', { commandMode: 'manual' });
    const res = await send(dev, { type: 'sell' });
    assert.equal(res.status, 201);
    const id = res.body.command.id;
    await sleep(200);
    assert.equal((await byId(dev, id)).status, 'pending');
    const failed = await waitStatus(dev, id, 'failed');
    assert.equal(failed.message, 'The mod did not answer.');
    assert.equal(failed.receivedAt, null);
    assert.ok(failed.finishedAt - failed.createdAt >= 390);
    // A status that arrives after the end changes nothing.
    dev.reportCommand(id, 'completed', 'Sold 21 fish.');
    await sleep(100);
    const still = await byId(dev, id);
    assert.equal(still.status, 'failed');
    assert.equal(still.message, 'The mod did not answer.');
    await dev.close();
  });

  it('fails an executing command that never finishes', async () => {
    const dev = await connectDevice(t, owner, 'Hanging PC', { commandMode: 'manual' });
    const id = (await send(dev, { type: 'sell' })).body.command.id;
    dev.reportCommand(id, 'received');
    dev.reportCommand(id, 'executing');
    const executing = await waitStatus(dev, id, 'executing');
    assert.ok(executing.receivedAt && executing.executingAt);
    await sleep(500);
    assert.equal((await byId(dev, id)).status, 'executing', 'the 10 s rule no longer applies once the mod answered');
    const failed = await waitStatus(dev, id, 'failed');
    assert.equal(failed.message, 'Timed out.');
    await dev.close();
  });

  it('fails every unfinished command when the device disconnects', async () => {
    const dev = await connectDevice(t, owner, 'Leaving PC', { commandMode: 'manual' });
    const a = (await send(dev, { type: 'sell' })).body.command.id;
    const b = (await send(dev, { type: 'screenshot' })).body.command.id;
    dev.reportCommand(a, 'received');
    dev.reportCommand(a, 'executing');
    await waitStatus(dev, a, 'executing');
    await dev.drop();
    for (const id of [a, b]) {
      const failed = await waitStatus(dev, id, 'failed');
      assert.equal(failed.message, 'The connection to the mod was lost.');
    }
    assert.equal((await send(dev, { type: 'sell' })).status, 503);
  });

  it('moves statuses forward only, and only for the device that owns the command', async () => {
    const dev = await connectDevice(t, owner, 'Order PC', { commandMode: 'manual' });
    const other = await connectDevice(t, owner, 'Other PC', { commandMode: 'manual' });
    const id = (await send(dev, { type: 'sell' })).body.command.id;
    other.reportCommand(id, 'completed', 'not mine'); // another device cannot finish it
    await sleep(100);
    assert.equal((await byId(dev, id)).status, 'pending');
    dev.reportCommand(id, 'executing'); // received may be skipped
    await waitStatus(dev, id, 'executing');
    dev.reportCommand(id, 'received'); // never backwards
    await sleep(100);
    assert.equal((await byId(dev, id)).status, 'executing');
    dev.reportCommand(id, 'completed', 'Sold 21 fish.');
    const done = await waitStatus(dev, id, 'completed');
    assert.equal(done.message, 'Sold 21 fish.');
    dev.reportCommand(id, 'failed', 'too late');
    dev.reportCommand('not-a-uuid', 'completed');
    dev.send({ t: 'cmd', id, status: 'exploded' });
    await sleep(100);
    assert.equal((await byId(dev, id)).status, 'completed');
    await dev.close();
    await other.close();
  });

  it('applies the conflict rules', async () => {
    const dev = await connectDevice(t, owner, 'Conflict PC', { commandMode: 'manual' });
    const start = await send(dev, { type: 'start' });
    assert.equal(start.status, 201);
    dev.reportCommand(start.body.command.id, 'received');
    dev.reportCommand(start.body.command.id, 'executing');

    // Another control command while one is unfinished: refused.
    for (const type of ['sell', 'pause', 'resume', 'restart', 'return_to_spot', 'reset_session']) {
      const res = await send(dev, { type });
      assert.equal(res.status, 409, type);
      assert.match(res.body.error, /Another command \(start\) is still in progress/);
    }
    // The same type twice: refused.
    const twice = await send(dev, { type: 'start' });
    assert.equal(twice.status, 409);
    assert.match(twice.body.error, /same command \(start\) is still in progress/);

    // stop is always sent, also twice.
    const stop1 = await send(dev, { type: 'stop' });
    const stop2 = await send(dev, { type: 'stop' });
    assert.equal(stop1.status, 201);
    assert.equal(stop2.status, 201);

    // Commands that do not drive the routine are not blocked by it; one screenshot at a time.
    const shot = await send(dev, { type: 'screenshot' });
    assert.equal(shot.status, 201);
    const shot2 = await send(dev, { type: 'screenshot' });
    assert.equal(shot2.status, 409);
    assert.equal(shot2.body.error, 'A screenshot is already being taken.');
    assert.equal((await send(dev, { type: 'set_auto_screenshots', args: { enabled: false } })).status, 201);

    // Refused commands were never sent, and left no row behind.
    assert.deepEqual(dev.commands.map((c) => c.type), ['start', 'stop', 'stop', 'screenshot', 'set_auto_screenshots']);
    assert.deepEqual(dev.commands.map((c) => c.seq), [1, 2, 3, 4, 5], 'seq grows by one per command that was sent');
    assert.equal((await audit(dev)).total, 5);

    // Once the control commands are finished, the next one goes through.
    for (const c of dev.commands) dev.reportCommand(c.id, 'completed', 'ok');
    await waitFor(async () => (await audit(dev)).items.every((c: any) => c.status === 'completed'), 'all completed');
    assert.equal((await send(dev, { type: 'sell' })).status, 201);
    // A conflict on one device does not concern another.
    const other = await connectDevice(t, owner, 'Free PC', { commandMode: 'manual' });
    assert.equal((await send(other, { type: 'sell' })).status, 201);
    await dev.close();
    await other.close();
  });

  it('lets only one of several simultaneous clicks through', async () => {
    const dev = await connectDevice(t, owner, 'Clicks PC', { commandMode: 'manual' });
    const results = await Promise.all(Array.from({ length: 8 }, () => send(dev, { type: 'start' })));
    assert.deepEqual(results.map((r) => r.status).sort(), [201, 409, 409, 409, 409, 409, 409, 409]);
    await sleep(50);
    assert.equal(dev.commands.length, 1, 'the routine was started once');
    await dev.close();
  });

  it('validates the request body exactly', async () => {
    const dev = await connectDevice(t, owner, 'Validate PC', { commandMode: 'manual' });
    const bad: [Record<string, unknown>, RegExp][] = [
      [{ type: 'explode' }, /Unknown command type/],
      [{}, /Unknown command type/],
      [{ type: 'start', args: { force: true } }, /args/],
      [{ type: 'start', extra: 1 }, /./],
      [{ type: 'set_auto_screenshots' }, /args/],
      [{ type: 'set_auto_screenshots', args: {} }, /args\.enabled/],
      [{ type: 'set_auto_screenshots', args: { enabled: 'yes' } }, /args\.enabled/],
      [{ type: 'set_auto_screenshots', args: { enabled: true, intervalSec: 59 } }, /args\.intervalSec/],
      [{ type: 'set_auto_screenshots', args: { enabled: true, intervalSec: 86401 } }, /args\.intervalSec/],
      [{ type: 'chat' }, /args/],
      [{ type: 'chat', args: { text: 5 } }, /args\.text/],
      [{ type: 'chat', args: { text: 'hi', color: 'red' } }, /args/],
      [{ type: 'start', confirmed: 'yes' }, /confirmed/],
    ];
    for (const [body, message] of bad) {
      const res = await send(dev, body);
      assert.equal(res.status, 400, JSON.stringify(body));
      assert.match(res.body.error, message, JSON.stringify(body));
    }
    assert.equal((await send(null, { type: 'start', deviceId: 'nope' })).status, 400);
    assert.equal((await send(null, { type: 'start', deviceId: '11111111-2222-3333-4444-555555555555' })).status, 404);
    assert.equal(dev.commands.length, 0);
    await dev.close();
  });

  it('validates chat text as PROTOCOL.md says', async () => {
    const dev = await connectDevice(t, owner, 'Chat PC', { commandMode: 'manual' });
    const bad: [string, RegExp][] = [
      ['', /empty/],
      ['    ', /empty/],
      ['x'.repeat(257), /too long/],
      ['two\nlines', /line breaks or control characters/],
      ['bell\u0007', /line breaks or control characters/],
      ['sep arator', /line breaks or control characters/],
      ['tab\there', /line breaks or control characters/],
      ['\u00a7cred text', /^Formatting codes \(\u00a7\) cannot be sent\.$/],
      ['/gamemode creative', /must not start with "\/"/],
      ['  /spawn', /must not start with "\/"/],
    ];
    for (const [text, message] of bad) {
      const res = await send(dev, { type: 'chat', args: { text } });
      assert.equal(res.status, 400, JSON.stringify(text));
      assert.match(res.body.error, message);
    }
    assert.equal(dev.commands.length, 0);
    const ok = await send(dev, { type: 'chat', args: { text: `  ${'x'.repeat(256)}  ` } });
    assert.equal(ok.status, 201);
    assert.equal(ok.body.command.args.text, 'x'.repeat(256), 'surrounding spaces are cut off');
    await waitFor(() => dev.commands.length === 1, 'chat command sent');
    assert.deepEqual(dev.commands[0]!.args, { text: 'x'.repeat(256) });
    await dev.close();
  });

  it('a completed set_auto_screenshots becomes a setting and reaches the mod', async () => {
    await owner.put('/api/settings', { autoScreenshots: true, screenshotIntervalSec: 1200 });
    const dev = await connectDevice(t, owner, 'Auto shots PC');
    const res = await send(dev, { type: 'set_auto_screenshots', args: { enabled: false } });
    assert.equal(res.status, 201);
    assert.deepEqual(res.body.command.args, { enabled: false, intervalSec: 1200 }, 'the interval defaults to the setting');
    await waitStatus(dev, res.body.command.id, 'completed');
    await waitFor(async () => (await owner.get('/api/settings')).body.settings.autoScreenshots === false, 'setting changed');
    const frame = await waitFor(() => dev.frames.find((f) => f.t === 'settings'), 'settings frame');
    assert.equal((frame as any).settings.autoScreenshots, false);

    const res2 = await send(dev, { type: 'set_auto_screenshots', args: { enabled: true, intervalSec: 300 } });
    await waitStatus(dev, res2.body.command.id, 'completed');
    await waitFor(async () => {
      const s = (await owner.get('/api/settings')).body.settings;
      return s.autoScreenshots === true && s.screenshotIntervalSec === 300;
    }, 'setting changed back');
    await owner.put('/api/settings', { screenshotIntervalSec: 1200 });
    await dev.close();
  });

  it('never sends a command twice, also after the device reconnects', async () => {
    const dev = await connectDevice(t, owner, 'Replay PC', { commandMode: 'manual' });
    const first = (await send(dev, { type: 'start' })).body.command;
    await waitFor(() => dev.commands.length === 1, 'command arrived');
    await dev.drop();
    await waitStatus(dev, first.id, 'failed');
    await dev.connect();
    await dev.flush();
    await sleep(300);
    assert.equal(dev.commands.filter((c) => c.id === first.id).length, 1, 'not sent again after the reconnect');
    assert.equal(dev.commands.length, 1);

    // New commands get new ids and higher seqs; old ones stay failed.
    const second = (await send(dev, { type: 'start' })).body.command;
    await waitFor(() => dev.commands.length === 2, 'second command');
    assert.notEqual(second.id, first.id);
    assert.equal(second.seq, first.seq + 1);
    dev.reportCommand(first.id, 'completed', 'late answer to the first one');
    await sleep(100);
    assert.equal((await byId(dev, first.id)).status, 'failed');
    assert.equal(new Set(dev.commands.map((c) => c.id)).size, dev.commands.length);
    await dev.close();
  });

  it('the simulated mod itself refuses a replayed or expired command', async () => {
    const dev = await connectDevice(t, owner, 'Mod side PC');
    const res = (await send(dev, { type: 'start' })).body.command;
    await waitStatus(dev, res.id, 'completed');
    const sentByMod: any[] = [];
    const realSend = dev.send.bind(dev);
    dev.send = (frame) => {
      sentByMod.push(frame);
      return realSend(frame);
    };
    const frame = dev.commands[0]!;
    // Feed the same frame to the mod again, then one with an old seq, then an expired one.
    (dev as any).onFrame(frame);
    (dev as any).onFrame({ ...frame, id: '99999999-9999-4999-8999-999999999999' });
    (dev as any).onFrame({ ...frame, id: '88888888-8888-4888-8888-888888888888', seq: 99, expiresAt: Date.now() - 60_000 });
    await sleep(100);
    assert.deepEqual(
      sentByMod.filter((f) => f.t === 'cmd').map((f) => [f.status, f.message]),
      [
        ['failed', 'This command was already handled.'],
        ['failed', 'This command is older than one already handled.'],
        ['failed', 'This command arrived too late.'],
      ],
    );
    assert.equal(dev.sessionsCount, 1, 'the routine was started once');
    await dev.close();
  });

  it('fails commands left unfinished by an earlier run of the backend', async () => {
    const dev = await connectDevice(t, owner, 'Leftover PC', { commandMode: 'manual' });
    const user = (await t.db.one<{ id: string }>('SELECT id FROM users'))!.id;
    await t.db.query(
      `INSERT INTO commands (id, device_id, user_id, seq, type, status, created_at, expires_at, sent_at)
       VALUES ('77777777-7777-4777-8777-777777777777', $1, $2, 900, 'sell', 'executing', 1, 2, 1)`,
      [dev.creds.deviceId, user],
    );
    assert.equal((await send(dev, { type: 'start' })).status, 409, 'it blocks while it looks unfinished');
    await t.app.ctx.commands.failLeftovers(); // what every start of the backend does
    const row = await byId(dev, '77777777-7777-4777-8777-777777777777');
    assert.equal(row.status, 'failed');
    assert.equal(row.message, 'The connection to the mod was lost.');
    await dev.close();
  });

  it('pages the audit log, newest first, with filters', async () => {
    const dev = await connectDevice(t, owner, 'Audit PC', { commandMode: 'manual' });
    const ids: string[] = [];
    for (const type of ['start', 'screenshot', 'set_auto_screenshots'] as const) {
      const res = await send(dev, { type, ...(type === 'set_auto_screenshots' ? { args: { enabled: true } } : {}) });
      ids.push(res.body.command.id);
      await sleep(5);
    }
    dev.reportCommand(ids[0]!, 'completed', 'ok');
    await waitStatus(dev, ids[0]!, 'completed');
    const all = await audit(dev);
    assert.equal(all.total, 3);
    assert.deepEqual(all.items.map((c: any) => c.id), [...ids].reverse());
    const page = (await owner.get(`/api/commands?deviceId=${dev.creds.deviceId}&limit=2&offset=1`)).body;
    assert.deepEqual([page.total, page.limit, page.offset], [3, 2, 1]);
    assert.deepEqual(page.items.map((c: any) => c.id), [ids[1], ids[0]]);
    const done = (await owner.get(`/api/commands?deviceId=${dev.creds.deviceId}&status=completed`)).body;
    assert.deepEqual(done.items.map((c: any) => c.id), [ids[0]]);
    const shots = (await owner.get(`/api/commands?deviceId=${dev.creds.deviceId}&type=screenshot,start`)).body;
    assert.equal(shots.total, 2);
    // Without a deviceId the log covers all of the owner's devices.
    const everything = (await owner.get('/api/commands?limit=200')).body;
    assert.ok(everything.total > 3);
    for (const key of ['createdAt', 'sentAt', 'receivedAt', 'executingAt', 'finishedAt', 'message', 'username', 'ip', 'userAgent']) {
      assert.ok(key in everything.items[0], key);
    }
    // The unfinished ones are in the overview.
    const ov = (await owner.get(`/api/overview?deviceId=${dev.creds.deviceId}`)).body;
    assert.deepEqual(ov.commands.map((c: any) => c.id).sort(), [ids[1], ids[2]].sort());
    await dev.close();
  });
});

describe('server commands: allowed and dangerous lists', () => {
  let t: TestApp;
  let owner: Client;
  let clock = 0;
  before(async () => {
    t = await startApp({ now: () => Date.now() + clock });
    owner = await setupOwner(t);
  });
  after(() => t.close());

  const send = (dev: SimulatedDevice, body: Record<string, unknown>) =>
    owner.post('/api/commands', { deviceId: dev.creds.deviceId, ...body });
  const waitStatus = (dev: SimulatedDevice, id: string, status: string) =>
    waitFor(async () => {
      const c = (await owner.get(`/api/commands?deviceId=${dev.creds.deviceId}`)).body.items.find((x: any) => x.id === id);
      return c.status === status ? c : null;
    }, `command ${status}`);

  it('applies the allowed list and asks for confirmation of dangerous commands', async () => {
    const dev = await connectDevice(t, owner, 'Command PC');
    const cmd = (text: string, confirmed?: boolean) =>
      send(dev, { type: 'command', args: { text }, ...(confirmed === undefined ? {} : { confirmed }) });
    const finish = async (res: any) => {
      assert.equal(res.status, 201, JSON.stringify(res.body));
      await waitStatus(dev, res.body.command.id, 'completed');
      clock += 2100; // step over the chat rate limit (one per second, five per ten seconds)
    };

    const slash = await cmd('/fishing');
    assert.equal(slash.status, 400);
    assert.equal(slash.body.error, 'Type the command without the leading slash.');

    // The formatting sign is refused here, not sent to a mod that must refuse it.
    const formatted = await cmd('msg Steve \u00a7ahi');
    assert.equal(formatted.status, 400);
    assert.equal(formatted.body.error, 'Formatting codes (\u00a7) cannot be sent.');

    const unknown = await cmd('op SimPlayer');
    assert.equal(unknown.status, 400);
    assert.match(unknown.body.error, /"op" is not on the list of allowed commands/);
    assert.equal(unknown.body.needsConfirmation, undefined);

    // On the allowed list (default settings): sent as it is.
    await finish(await cmd('fishing'));
    assert.deepEqual(dev.commands.at(-1)!.args, { text: 'fishing' });
    await finish(await cmd('WARP crates')); // the first word is compared without regard to case

    // Allowed first word, but the command matches a dangerous entry ("sell all").
    const danger = await cmd('sell all');
    assert.equal(danger.status, 400);
    assert.equal(danger.body.needsConfirmation, true);
    assert.match(danger.body.error, /Confirm/);
    assert.equal((await cmd('SELL    ALL', false)).body.needsConfirmation, true);
    await finish(await cmd('sell all', true));
    assert.deepEqual(dev.commands.at(-1)!.args, { text: 'sell all' });
    await finish(await cmd('sell hand')); // "sell" alone is not dangerous

    // "pay" is dangerous but not allowed either: the allowed list answers first.
    const pay = await cmd('pay Steve 100', true);
    assert.equal(pay.status, 400);
    assert.match(pay.body.error, /not on the list of allowed commands/);

    // With "allow any command" the allowed list is off; the dangerous list still asks.
    assert.equal((await owner.put('/api/settings', { allowAnyCommand: true })).status, 200);
    const pay2 = await cmd('pay Steve 100');
    assert.equal(pay2.status, 400);
    assert.equal(pay2.body.needsConfirmation, true);
    assert.equal((await cmd('essentials:pay Steve 100')).body.needsConfirmation, true, 'a plugin prefix does not hide it');
    assert.equal((await cmd('gang  LEAVE')).body.needsConfirmation, true);
    await finish(await cmd('payday')); // another word that only starts the same way
    await finish(await cmd('pay Steve 100', true));
    assert.deepEqual(dev.commands.at(-1)!.args, { text: 'pay Steve 100' });

    // The lists come from the settings.
    await owner.put('/api/settings', { allowAnyCommand: false, allowedCommands: ['home'], dangerousCommands: ['home delete'] });
    assert.equal((await cmd('fishing')).status, 400);
    assert.equal((await cmd('home delete base')).body.needsConfirmation, true);
    await finish(await cmd('home base'));
    await owner.put('/api/settings', { allowedCommands: ['fishing', 'sell'], dangerousCommands: ['sell all'] });
    await dev.close();
  });
});

describe('chat rate limit', () => {
  it('allows one per second and five per ten seconds, per user', async () => {
    let clock = 0;
    const t = await startApp({ now: () => Date.now() + clock });
    try {
      const owner = await setupOwner(t);
      const dev = await connectDevice(t, owner, 'Limit PC', { commandDelayMs: 1 });
      const say = async (type: 'chat' | 'command' = 'chat') => {
        const res = await owner.post('/api/commands', { type, args: { text: type === 'chat' ? 'hello' : 'fishing' } });
        if (res.status === 201) {
          // let it finish, so the "same type unfinished" rule is not what answers next
          await waitFor(async () => (await owner.get('/api/commands')).body.items[0].status === 'completed', 'chat sent');
        }
        return res;
      };
      assert.equal((await say()).status, 201);
      const fast = await say('command');
      assert.equal(fast.status, 429, 'chat and command share the one-per-second limit');
      assert.equal(fast.body.error, 'Too many messages. Wait a moment.');
      assert.equal(fast.headers.get('retry-after'), '1');
      for (let i = 0; i < 4; i++) {
        clock += 1100;
        assert.equal((await say(i % 2 ? 'chat' : 'command')).status, 201, `message ${i + 2}`);
      }
      clock += 1100; // 5.5 s after the first: five were sent in the last 10 s
      const sixth = await say();
      assert.equal(sixth.status, 429);
      assert.ok(Number(sixth.headers.get('retry-after')) >= 4);
      // Other command types are not slowed down by it.
      assert.equal((await owner.post('/api/commands', { type: 'screenshot' })).status, 201);
      await waitFor(async () => (await owner.get('/api/commands')).body.items[0].status === 'completed', 'screenshot done');
      clock += 5000; // the first one is now older than 10 s
      assert.equal((await say()).status, 201);
      // A refused message does not use up the allowance.
      clock += 20_000;
      assert.equal((await owner.post('/api/commands', { type: 'chat', args: { text: '/nope' } })).status, 400);
      assert.equal((await say()).status, 201);
      assert.equal(dev.commands.filter((c) => c.type === 'chat' || c.type === 'command').length, 7);
      await dev.close();
    } finally {
      await t.close();
    }
  });
});
