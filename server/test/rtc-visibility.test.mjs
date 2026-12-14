import assert from 'node:assert/strict';
import { test } from 'node:test';

// Run the page module with an in-memory viewer socket. No connection to a car.
let instance = 0;
async function openPage(t, { hidden = false, record = false, getUserMedia } = {}) {
  const sockets = [], peers = [], elements = new Map();
  class Element extends EventTarget {
    attributes = new Map();
    classList = { toggle() {} };
    style = { setProperty() {} };
    dataset = {};
    querySelector() { return new Element(); }
    querySelectorAll() { return []; }
    append() {}
    toggleAttribute(name, enabled) { if (enabled) this.attributes.set(name, ''); else this.attributes.delete(name); }
    hasAttribute(name) { return this.attributes.has(name); }
    setAttribute(name, value) { this.attributes.set(name, String(value)); }
    removeAttribute(name) { this.attributes.delete(name); }
    getAttribute(name) { return this.attributes.get(name); }
    async play() {}
  }
  class Socket {
    static OPEN = 1;
    readyState = Socket.OPEN;
    sent = [];
    constructor() { sockets.push(this); }
    send(data) { assert.equal(this.readyState, Socket.OPEN); this.sent.push(JSON.parse(data)); }
    close() { this.readyState = 2; }
    message(type) { return this.onmessage({ data: JSON.stringify({ type, id: 'session' }) }); }
  }
  class Observer { observe() {} }
  class Peer {
    connectionState = 'connected';
    constructor() { peers.push(this); }
    close() { this.connectionState = 'closed'; }
  }
  const element = selector => {
    if (selector === 'dialog[open]') return null;
    if (!elements.has(selector)) elements.set(selector, new Element());
    return elements.get(selector);
  };
  const window = Object.assign(new EventTarget(), { RTCPeerConnection: Peer, screen: {} });
  const document = Object.assign(new Element(), {
    hidden, body: new Element(), querySelector: element, createElement: () => new Element(),
  });
  const emit = (type, fields = {}) => window.dispatchEvent(Object.assign(new Event(type), fields));
  const hide = value => { document.hidden = value; document.dispatchEvent(new Event('visibilitychange')); };
  const globals = {
    window, document, addEventListener: window.addEventListener.bind(window),
    location: new URL('https://example.invalid/p4-intercom/rtc/' + (record ? '#record=1' : '')),
    navigator: { mediaDevices: { getUserMedia } }, localStorage: { getItem: () => null },
    matchMedia: () => new EventTarget(), ResizeObserver: Observer, MutationObserver: Observer,
    WebSocket: Socket, RTCPeerConnection: Peer,
  };
  t.mock.timers.enable({ apis: ['setInterval', 'setTimeout'] });
  for (const [name, value] of Object.entries(globals)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, { configurable: true, value });
    t.after(() => {
      if (original) Object.defineProperty(globalThis, name, original);
      else delete globalThis[name];
    });
  }
  await import('../web/rtc.js?visibility=' + ++instance);
  return { sockets, peers, emit, hide, element };
}

test('hidden load, host visibility and BFCache must all allow a single viewer', async t => {
  const { sockets, emit, hide } = await openPage(t, { hidden: true });
  assert.equal(sockets.length, 0);
  hide(false);
  emit('blur'); // Permission prompts and fullscreen transitions may briefly blur the page.
  emit('focus');
  assert.equal(sockets[0].readyState, 1);
  emit('pagehide', { persisted: true });
  assert.equal(sockets[0].readyState, 2);
  emit('p4-app-visibility', { detail: false });
  emit('pageshow', { persisted: true });
  assert.equal(sockets.length, 1);
  emit('p4-app-visibility', { detail: true });
  hide(false);
  sockets[0].onclose({ code: 4001 });
  t.mock.timers.tick(4000);
  assert.equal(sockets.length, 2);
  emit('p4-app-visibility', { detail: false });
  assert.equal(sockets[1].readyState, 2);
});

test('hide cancels busy retries and manual disconnect stays disconnected after restore', async t => {
  const { sockets, hide, element } = await openPage(t);
  sockets[0].onclose({ code: 4001 });
  hide(true);
  t.mock.timers.tick(20000);
  assert.equal(sockets.length, 1);
  hide(false);
  await sockets[1].message('offline');
  hide(true);
  assert.equal(sockets[1].readyState, 2);
  hide(false);
  element('#communication').onclick();
  assert.equal(sockets[2].readyState, 2);
  hide(true);
  hide(false);
  assert.equal(sockets.length, 3);
  element('#communication').onclick();
  assert.equal(sockets.length, 4);
});

test('hide sends neutral input before closing and ignores late callbacks', async t => {
  const { sockets, peers, element, hide } = await openPage(t);
  const ws = sockets[0];
  for (const type of ['ready', 'motor-ready', 'steering-ready']) await ws.message(type);
  peers[0].onconnectionstatechange();
  const video = element('#video');
  Object.assign(video, { videoWidth: 640, videoHeight: 360, srcObject: {}, readyState: 2 });
  video.dispatchEvent(new Event('playing'));
  for (const [stick, key] of [['#throttle', 'ArrowUp'], ['#steering', 'ArrowLeft']]) {
    element(stick).dispatchEvent(Object.assign(new Event('keydown'), { key }));
  }
  hide(true);
  assert.equal(ws.readyState, 2);
  assert.equal(peers[0].connectionState, 'closed');
  assert.deepEqual(ws.sent.slice(1).map(m => [m.type, m.position]),
    [['drive', 100], ['steer', -100], ['steer', 0], ['drive', 0]]);
  hide(false);
  await ws.message('ready');
  ws.onclose({ code: 1006 });
  t.mock.timers.tick(5000);
  assert.equal(peers.length, 1);
  assert.equal(sockets.length, 2);
});

test('camera permission resolved after hiding cannot revive the preview', async t => {
  let grant, stopped = false;
  const request = new Promise(resolve => { grant = resolve; });
  const { sockets, hide, element } = await openPage(t, { record: true, getUserMedia: () => request });
  hide(true);
  grant({ getTracks: () => [{ stop() { stopped = true; } }] });
  await request;
  assert.equal(stopped, true);
  assert.equal(element('#phone-video').srcObject, null);
  assert.equal(sockets[0].readyState, 2);
});
