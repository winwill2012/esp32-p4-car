import { createHash, createHmac, randomUUID, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { WebSocket, WebSocketServer } from 'ws';
import { analyzeEnvironment } from './environment.mjs';

const base = '/p4-intercom/rtc/';
const helpRequestIntervalMs = 5000;
const startTimeoutMs = 12000;
const answerTimeoutMs = 35000;
const { DEVICE_KEY, PUBLIC_ORIGIN, TURN_SECRET, TURN_HOST } = process.env;
const keyPattern = /^[a-f0-9]{64}$/;
const carIdPattern = /^[a-z0-9][a-z0-9_-]{0,31}$/;
if (![DEVICE_KEY, TURN_SECRET].every(key => keyPattern.test(key ?? '')) ||
    !PUBLIC_ORIGIN || !TURN_HOST) throw new Error('Missing WebRTC service configuration');

// A mini program uses a verified HTTPS domain. Android can keep using its IP
// endpoint. Only the two explicitly configured origins may open viewer sockets.
const viewerOrigins = new Set([PUBLIC_ORIGIN]);
if (process.env.WEBVIEW_ORIGIN) {
  const extra = new URL(process.env.WEBVIEW_ORIGIN);
  if (extra.protocol !== 'https:' || extra.origin !== process.env.WEBVIEW_ORIGIN) {
    throw new Error('WEBVIEW_ORIGIN must be a canonical HTTPS origin without a path');
  }
  viewerOrigins.add(extra.origin);
}
const socketSources = [...viewerOrigins].map(origin => origin.replace(/^http/, 'ws')).join(' ');

const cars = new Map([['default', { id: 'default', name: '小车 1', key: DEVICE_KEY }]]);
let extraCars;
try { extraCars = JSON.parse(process.env.P4_CARS || '[]'); }
catch { throw new Error('P4_CARS must be a valid JSON array'); }
if (!Array.isArray(extraCars)) throw new Error('P4_CARS must be a JSON array');
const carKeys = new Set([DEVICE_KEY]);
for (const entry of extraCars) {
  const { id, name, key } = entry ?? {};
  if (typeof id !== 'string' || !carIdPattern.test(id) || cars.has(id) ||
      typeof name !== 'string' || !name.trim() || name.trim().length > 24 ||
      typeof key !== 'string' || !keyPattern.test(key) || carKeys.has(key)) {
    throw new Error('P4_CARS requires unique ids and 64-digit hex keys, with names of up to 24 characters');
  }
  cars.set(id, { id, name: name.trim(), key });
  carKeys.add(key);
}
for (const car of cars.values()) car.waiting = new Set();

const assetList = [
  ['', './web/rtc-index.html', 'text/html; charset=utf-8'],
  ['rtc.js', './web/rtc.js', 'text/javascript; charset=utf-8'],
  ...['rtc-features.js', 'rtc-tilt.js', 'rtc-recording.js', 'rtc-echo.js'].map(file =>
    [file, './web/' + file, 'text/javascript; charset=utf-8']),
  ['rtc-ui.css', './web/rtc-ui.css', 'text/css; charset=utf-8'],
  ['rtc-dialog.css', './web/rtc-dialog.css', 'text/css; charset=utf-8'],
  ['wl_car.png', './web/wl_car.png', 'image/png'],
  ['style.css', './web/style.css', 'text/css; charset=utf-8'],
];
const assets = new Map(assetList.map(([route, file, type]) => [
  base + route, [readFileSync(new URL(file, import.meta.url)), type],
]));

const server = createServer((request, response) => {
  if (request.method === 'GET' && request.url === '/healthz') {
    return response.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }).end('ok\n');
  }
  if (request.method === 'GET' && request.url === base + 'cars') {
    const list = [...cars.values()].map(({ id, name, device }) =>
      ({ id, name, online: device?.readyState === WebSocket.OPEN }));
    return response.writeHead(200, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    }).end(JSON.stringify({ cars: list }));
  }
  if (request.method === 'POST' && request.url === base + 'environment') {
    return void analyzeEnvironment(request, response);
  }
  const asset = assets.get(request.url);
  if (!asset || !['GET', 'HEAD'].includes(request.method)) return response.writeHead(404).end();
  const [body, type] = asset;
  response.writeHead(200, {
    'Content-Type': type,
    'Content-Length': body.length,
    'Cache-Control': type === 'image/png' ? 'public, max-age=604800' : 'no-store',
    'Content-Security-Policy': "default-src 'self'; connect-src 'self' " +
      socketSources +
      "; media-src 'self' blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
    'Permissions-Policy': 'microphone=(self), camera=(self), accelerometer=(self), gyroscope=(self)',
    'Referrer-Policy': 'no-referrer',
    'X-Content-Type-Options': 'nosniff',
  }).end(request.method === 'HEAD' ? undefined : body);
});

const wss = new WebSocketServer({
  noServer: true, maxPayload: 16384, handleProtocols: protocols => protocols.has('p4-v1') && 'p4-v1',
});
function authorized(value, secret) {
  return typeof value === 'string' && keyPattern.test(value) &&
    timingSafeEqual(Buffer.from(value, 'hex'), Buffer.from(secret, 'hex'));
}

function send(socket, message) {
  if (socket?.readyState !== WebSocket.OPEN || socket.bufferedAmount >= 32768) return false;
  socket.send(message);
  return true;
}

function credentials(sessionId, who) {
  const username = `${Math.floor(Date.now() / 1000) + 3600}:${sessionId}-${who}`;
  return { username, credential: createHmac('sha1', TURN_SECRET).update(username).digest('base64') };
}

// A fresh socket may resume only the same installation's connection to this car.
// Legacy clients are still exclusive. Neither IP, User-Agent nor an empty key proves ownership.
function identifyViewer(ws, request) {
  const token = request.headers['x-p4-resume'];
  if (typeof token === 'string' && keyPattern.test(token)) {
    ws.resumeHash = createHash('sha256').update(token).digest();
  }
  const agent = request.headers['user-agent'] || '';
  ws.clientKind = ws.resumeHash ? 'app' : /okhttp/i.test(agent) ? 'legacy-app'
    : /MicroMessenger/i.test(agent) ? 'wechat' : /Mozilla/i.test(agent) ? 'web' : 'other';
}

function sameInstallation(previous, next) {
  return previous?.resumeHash && next.resumeHash && timingSafeEqual(previous.resumeHash, next.resumeHash);
}

function clearSession(car, stopDevice) {
  const old = car.session;
  car.session = undefined;
  clearTimeout(old?.timer);
  if (stopDevice && old?.started) send(car.device, 'stop ' + old.id);
}

function watchHandshake(car, timeout) {
  const { session, viewer } = car;
  clearTimeout(session.timer);
  session.timer = setTimeout(() => {
    if (car.session !== session || car.viewer !== viewer) return;
    // A socket answering transport pings alone must not hold the controls.
    clearSession(car, true);
    car.viewer = undefined;
    console.info('viewer timeout', car.id, viewer.clientKind);
    viewer.close(4003, 'handshake timeout');
  }, timeout);
  session.timer.unref();
}

function admitViewer(car, ws) {
  if (!car.device) {
    for (const prior of car.waiting) {
      if (!sameInstallation(prior, ws)) continue;
      car.waiting.delete(prior);
      prior.close(4002, 'resumed');
    }
    car.waiting.add(ws);
    send(ws, JSON.stringify({ type: 'offline' }));
    return;
  }
  const previous = car.viewer;
  if (previous?.readyState === WebSocket.OPEN && !sameInstallation(previous, ws)) {
    if (!previous.reportedBusy) {
      previous.reportedBusy = true;
      console.info('viewer busy', car.id, previous.clientKind, 'waiting', ws.clientKind);
    }
    ws.close(4001, 'busy');
    return;
  }
  // Detach first: stale controls and delayed close callbacks cannot affect the new owner.
  car.viewer = ws;
  clearSession(car, true);
  if (previous?.readyState === WebSocket.OPEN) previous.close(4002, 'resumed');
  console.info(previous ? 'viewer resumed' : 'viewer joined', car.id, ws.clientKind);
  reportAvailability(car);
}

function reportAvailability(car) {
  const { device, viewer, session } = car;
  if (device && viewer?.readyState === WebSocket.OPEN && !session) {
    const id = randomUUID();
    car.session = { id, started: false };
    watchHandshake(car, startTimeoutMs);
    send(viewer, JSON.stringify({
      type: 'ready', id,
      stunServers: [{ urls: 'stun:' + TURN_HOST + ':3478' }],
      iceServers: [{
        urls: [`turn:${TURN_HOST}:3478?transport=udp`, `turn:${TURN_HOST}:3478?transport=tcp`],
        ...credentials(id, 'browser'),
      }],
    }));
  }
}

function fromViewer(car, ws, raw) {
  const { viewer, device, session } = car;
  if (viewer !== ws || !session || !device) return;
  let message;
  try { message = JSON.parse(raw); } catch { return ws.close(1008); }
  if (message?.id !== session.id) return;
  if (message.type === 'start' && !session.started) {
    session.started = true;
    watchHandshake(car, answerTimeoutMs);
    session.direct = message.mode === 'direct';
    const quality = message.quality === 'sd' ? 'sd' : 'hd';
    if (session.direct) {
      // The board expects three ICE fields. STUN does not authenticate with TURN credentials.
      send(device, `start ${session.id}\nstun:${TURN_HOST}:3478\nstun\nstun\n${quality}`);
    } else {
      const { username, credential } = credentials(session.id, 'device');
      send(device, `start ${session.id}\nturn:${TURN_HOST}:3478\n${username}\n${credential}\n${quality}`);
    }
  } else if (message.type === 'answer' && session.started && typeof message.sdp === 'string' &&
             message.sdp.startsWith('v=0') && message.sdp.length <= 13500) {
    clearTimeout(session.timer);
    send(device, `answer ${session.id}\n${message.sdp}`);
  } else if ((message.type === 'steer' && session.steering) ||
             (message.type === 'drive' && session.motor) ||
             (message.type === 'throttle' && session.lights)) {
    const { position, type } = message;
    if (!Number.isInteger(position) || position < -100 || position > 100) return;
    const now = Date.now();
    const last = type === 'steer' ? 'lastSteeringAt' : type === 'drive' ? 'lastDriveAt' : 'lastThrottleAt';
    if (position !== 0 && (now - (session[last] ?? 0) < 30 || device.bufferedAmount > 1024)) return;
    session[last] = now;
    send(device, `${type} ${session.id}\n${position} ${now}`);
  } else if (message.type === 'headlight' && session.lights && typeof message.on === 'boolean') {
    send(device, `headlight ${session.id}\n${message.on ? 1 : 0}`);
  } else if (message.type === 'request-help' && session.started && session.help) {
    const now = performance.now();
    if (now - (session.lastHelpAt ?? -Infinity) < helpRequestIntervalMs ||
        !send(device, `request-help ${session.id}`)) {
      return send(viewer, JSON.stringify({ type: 'help-unavailable', id: session.id }));
    }
    session.lastHelpAt = now;
    session.awaitingHelpAck = true;
  } else if (message.type === 'restart') {
    clearSession(car, true);
    reportAvailability(car);
  }
}

function fromDevice(car, ws, message) {
  const { device, viewer, session } = car;
  if (device !== ws || !session?.started) return;
  const split = message.indexOf('\n');
  const [type, id] = (split < 0 ? message : message.slice(0, split)).split(' ');
  if (id !== session.id) return;
  if (type === 'offer' && split > 0) {
    send(viewer, JSON.stringify({ type, id, sdp: message.slice(split + 1) }));
  } else if (type === 'candidate' && split > 0) {
    const candidate = message.slice(split + 1);
    if (candidate.startsWith('candidate:')) send(viewer, JSON.stringify({ type, id, candidate }));
  } else if (type === 'steering-ready') {
    session.steering = true;
    send(viewer, JSON.stringify({ type, id }));
  } else if (type === 'motor-ready') {
    session.motor = true;
    send(viewer, JSON.stringify({ type, id }));
  } else if (type === 'lights-ready') {
    session.lights = true;
    send(viewer, JSON.stringify({ type, id }));
  } else if (type === 'help-ready') {
    session.help = true;
    send(viewer, JSON.stringify({ type, id }));
  } else if ((type === 'help-ack' || type === 'help-unavailable') && session.awaitingHelpAck) {
    session.awaitingHelpAck = false;
    send(viewer, JSON.stringify({ type, id }));
  } else if (type === 'headlight-state' && session.lights && split > 0) {
    const value = message.slice(split + 1);
    if (value === '0' || value === '1') send(viewer, JSON.stringify({ type, id, on: value === '1' }));
  } else if (type === 'video-quality' && split > 0) {
    const quality = message.slice(split + 1);
    if (['sd', 'hd', 'hd-only'].includes(quality)) send(viewer, JSON.stringify({ type, id, quality }));
  } else if (type === 'failed') {
    send(viewer, JSON.stringify({ type, id }));
  }
}

server.on('upgrade', (request, socket, head) => {
  const isDevice = request.url === base + 'device';
  let target;
  try { target = new URL(request.url, 'http://localhost'); }
  catch { return socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n'); }
  if (!isDevice && target.pathname !== base + 'browser') {
    return socket.end('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
  }
  const protocols = (request.headers['sec-websocket-protocol'] ?? '').split(/,\s*/);
  let car;
  if (isDevice) {
    const token = request.headers.authorization?.replace(/^Bearer /, '');
    car = [...cars.values()].find(entry => authorized(token, entry.key));
  } else if (viewerOrigins.has(request.headers.origin) && protocols[0] === 'p4-v1') {
    car = cars.get(target.searchParams.get('car') ?? 'default');
  }
  if (!car) return socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
  wss.handleUpgrade(request, socket, head, ws => {
    ws.alive = true;
    ws.on('error', () => ws.terminate());
    ws.on('pong', () => { ws.alive = true; });
    ws.on('message', (data, binary) => {
      if (binary) return ws.close(1008);
      if (isDevice) fromDevice(car, ws, data.toString());
      else fromViewer(car, ws, data.toString());
    });
    ws.on('close', () => {
      car.waiting.delete(ws);
      if (isDevice && car.device === ws) {
        car.device = undefined;
        clearSession(car, false);
        const viewer = car.viewer;
        car.viewer = undefined;
        if (viewer?.readyState === WebSocket.OPEN) admitViewer(car, viewer);
      } else if (!isDevice && car.viewer === ws) {
        car.viewer = undefined;
        clearSession(car, true);
        console.info('viewer left', car.id, ws.clientKind);
      }
    });
    if (!isDevice) {
      identifyViewer(ws, request);
      return admitViewer(car, ws);
    }
    const old = car.device;
    car.device = ws;
    clearSession(car, false);
    old?.close(1008);
    // While powered off all callers see offline. On power-up only one may start.
    for (const pending of car.waiting) {
      if (pending.readyState === WebSocket.OPEN) admitViewer(car, pending);
    }
    car.waiting.clear();
    reportAvailability(car);
  });
});

setInterval(() => {
  for (const socket of wss.clients) {
    if (socket.alive) {
      socket.alive = false;
      socket.ping();
    } else socket.terminate();
  }
}, 12000).unref();

server.listen(18128, process.env.SIGNAL_BIND || '127.0.0.1');
