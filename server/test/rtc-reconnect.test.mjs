import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { Server } from 'node:http';
import { test } from 'node:test';
import { WebSocket } from 'ws';

const key = () => randomBytes(32).toString('hex');
const origin = 'https://car.example.test';
const timeout = { timeout: 5000 };
let instance = 0;

// Exercise the production upgrade handler and real TCP close ordering. Bind only
// to an ephemeral loopback port, even if a development server is already running.
async function fixture(t) {
  const keys = { default: key(), second: key() };
  const sockets = [];
  let server;
  const listen = Server.prototype.listen;
  const hook = t.mock.method(Server.prototype, 'listen', function () {
    server = this;
    return listen.call(this, 0, '127.0.0.1');
  });
  const env = process.env;
  process.env = {
    DEVICE_KEY: keys.default, PUBLIC_ORIGIN: origin, TURN_SECRET: key(), TURN_HOST: '127.0.0.1',
    P4_CARS: JSON.stringify([{ id: 'second', name: 'Test 2', key: keys.second }]),
  };
  try {
    await import('../webrtc.mjs?test=' + (++instance));
  } finally {
    process.env = env;
    hook.mock.restore();
  }
  t.after(() => {
    for (const ws of sockets) ws.terminate();
    server.closeAllConnections();
    server.close();
  });
  if (!server.listening) await once(server, 'listening');
  const base = '127.0.0.1:' + server.address().port + '/p4-intercom/rtc/';

  function client(ws, device = false) {
    sockets.push(ws);
    const messages = [];
    const readers = [];
    function receive(value) {
      if (readers.length) readers.shift()(value);
      else messages.push(value);
    }
    ws.on('message', data => receive(device ? data.toString() : JSON.parse(data)));
    ws.on('close', code => receive({ closed: code }));
    ws.on('error', error => receive({ error: error.message }));
    return {
      ws,
      next: () => messages.length ? messages.shift() : new Promise(resolve => readers.push(resolve)),
      send: (type, id, fields) => ws.send(JSON.stringify({ type, id, ...fields })),
    };
  }
  return {
    httpBase: 'http://' + base,
    viewer(token, car = 'default', clientOrigin = origin) {
      const headers = { 'User-Agent': 'okhttp/test' };
      if (token !== undefined) headers['X-P4-Resume'] = token;
      return client(new WebSocket('ws://' + base + 'browser?car=' + car, 'p4-v1', { origin: clientOrigin, headers }));
    },
    async device(car = 'default') {
      const ws = new WebSocket('ws://' + base + 'device', { headers: { Authorization: 'Bearer ' + keys[car] } });
      const peer = client(ws, true);
      await once(ws, 'open');
      return peer;
    },
    async online() {
      const response = await fetch('http://' + base + 'cars');
      return (await response.json()).cars[0].online;
    },
  };
}

test('HTTP serves the native APIs without pages, redirects or static files', timeout, async t => {
  const { httpBase } = await fixture(t);
  for (const path of ['/', '/p4-intercom', '/p4-intercom/', './', 'rtc.js', 'style.css', 'wl_car.png']) {
    const response = await fetch(new URL(path, httpBase), { redirect: 'manual' });
    assert.equal(response.status, 404, path);
  }
  const health = await fetch(new URL('/healthz', httpBase));
  assert.equal(health.status, 200);
  assert.equal(await health.text(), 'ok\n');
  const cars = await fetch(httpBase + 'cars');
  assert.deepEqual(await cars.json(), { cars: [
    { id: 'default', name: '小车 1', online: false },
    { id: 'second', name: 'Test 2', online: false },
  ] });
  // The isolated fixture has no API key. This must never call a paid service.
  const environment = await fetch(httpBase + 'environment', { method: 'POST' });
  assert.equal(environment.status, 503);
  assert.ok((await environment.json()).error);
});

test('only the configured app origin can start a relay session and forward controls', timeout, async t => {
  const { device, viewer } = await fixture(t);
  const car = await device();
  const rejected = viewer(key(), 'default', 'https://other.example.test');
  assert.match((await rejected.next()).error, /403/);
  const app = viewer(key());
  const { type, id, iceServers } = await app.next();
  assert.equal(type, 'ready');
  assert.equal(app.ws.protocol, 'p4-v1');
  assert.deepEqual(iceServers[0].urls, [
    'turn:127.0.0.1:3478?transport=udp', 'turn:127.0.0.1:3478?transport=tcp',
  ]);
  app.send('start', id, { quality: 'sd' });
  const [start, turn, username, credential, quality] = (await car.next()).split('\n');
  assert.deepEqual([start, turn, quality], ['start ' + id, 'turn:127.0.0.1:3478', 'sd']);
  assert.ok(username && credential && iceServers[0].username && iceServers[0].credential);
  assert.notEqual(username, iceServers[0].username);
  car.ws.send('lights-ready ' + id);
  assert.deepEqual(await app.next(), { type: 'lights-ready', id });
  app.send('headlight', id, { on: true });
  assert.equal(await car.next(), 'headlight ' + id + '\n1');
});

async function start(viewer, device, answer = true) {
  const ready = await viewer.next();
  assert.equal(ready.type, 'ready');
  const id = ready.id;
  viewer.send('start', id, { mode: 'direct' });
  assert.equal((await device.next()).split('\n')[0], 'start ' + id);
  if (answer) {
    device.ws.send('offer ' + id + '\nv=0');
    assert.deepEqual(await viewer.next(), { type: 'offer', id, sdp: 'v=0' });
    viewer.send('answer', id, { sdp: 'v=0' });
    assert.equal(await device.next(), 'answer ' + id + '\nv=0');
  }
  return id;
}

test('same app reconnects before its old socket closes, stopping only the old session', timeout, async t => {
  const { device, viewer } = await fixture(t);
  const car = await device();
  const token = key();
  const old = viewer(token);
  const previous = await start(old, car);
  old.ws.pause(); // Delay the close handshake until after the new session starts.
  const next = viewer(token);
  assert.equal(await car.next(), 'stop ' + previous);
  const id = await start(next, car);
  assert.notEqual(id, previous);
  old.send('restart', previous);
  old.send('restart', id);
  old.ws.resume();
  assert.deepEqual(await old.next(), { closed: 4002 });
  next.send('restart', previous);
  car.ws.send('failed ' + previous);
  car.ws.send('help-ready ' + id);
  assert.deepEqual(await next.next(), { type: 'help-ready', id });
  next.send('request-help', id);
  assert.equal(await car.next(), 'request-help ' + id);
  next.ws.close();
  assert.equal(await car.next(), 'stop ' + id);
});

test('same IP and user agent cannot replace another installation or legacy viewer', timeout, async t => {
  const { device, viewer } = await fixture(t);
  const car = await device();
  const token = key();
  for (const owner of [token, undefined, 'invalid']) {
    const active = viewer(owner);
    const id = await start(active, car);
    for (const other of [key(), undefined, '', 'invalid', 'A'.repeat(64), token.slice(1)]) {
      assert.deepEqual(await viewer(other).next(), { closed: 4001 });
    }
    active.ws.close();
    assert.equal(await car.next(), 'stop ' + id);
  }
});

test('resuming on one car does not affect the same installation on another car', timeout, async t => {
  const { device, viewer } = await fixture(t);
  const car = await device();
  const otherCar = await device('second');
  const token = key();
  const first = viewer(token);
  const second = viewer(token, 'second');
  const id = await start(first, car);
  const otherId = await start(second, otherCar);
  const resumed = viewer(token);
  assert.equal(await car.next(), 'stop ' + id);
  await start(resumed, car);
  assert.deepEqual(await viewer(key(), 'second').next(), { closed: 4001 });
  second.ws.close();
  assert.equal(await otherCar.next(), 'stop ' + otherId);
});

test('offline viewers wait without a busy error and only one may start on power-up', timeout, async t => {
  const { device, viewer, online } = await fixture(t);
  assert.equal(await online(), false);
  const token = key();
  const old = viewer(token);
  assert.deepEqual(await old.next(), { type: 'offline' });
  const first = viewer(token);
  assert.deepEqual(await old.next(), { closed: 4002 });
  assert.deepEqual(await first.next(), { type: 'offline' });
  const other = viewer(key());
  assert.deepEqual(await other.next(), { type: 'offline' });
  const car = await device();
  assert.equal(await online(), true);
  const id = await start(first, car);
  assert.deepEqual(await other.next(), { closed: 4001 });
  car.ws.terminate();
  assert.deepEqual(await first.next(), { type: 'offline' });
  assert.equal(await online(), false);
  const waiting = viewer();
  assert.deepEqual(await waiting.next(), { type: 'offline' });
  first.ws.close();
  await once(first.ws, 'close');
  assert.notEqual(await start(waiting, await device()), id);
});

test('unresponsive negotiation expires, but an answered session survives idle time', timeout, async t => {
  const { device, viewer } = await fixture(t);
  const car = await device();
  // Advance only application timeouts. The 12-second WebSocket heartbeat stays real.
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const noStart = viewer();
  assert.equal((await noStart.next()).type, 'ready');
  t.mock.timers.tick(12000);
  assert.deepEqual(await noStart.next(), { closed: 4003 });
  const noAnswer = viewer();
  const old = await start(noAnswer, car, false);
  t.mock.timers.tick(35000);
  assert.deepEqual(await noAnswer.next(), { closed: 4003 });
  assert.equal(await car.next(), 'stop ' + old);
  const active = viewer();
  const id = await start(active, car);
  t.mock.timers.tick(90000);
  assert.deepEqual(await viewer().next(), { closed: 4001 });
  active.ws.close();
  assert.equal(await car.next(), 'stop ' + id);
});
