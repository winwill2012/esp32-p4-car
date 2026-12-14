import { createRecording } from './rtc-recording.js';
import { createFeatures } from './rtc-features.js';
import { createTilt } from './rtc-tilt.js';
import { createEchoFilter } from './rtc-echo.js';

const options = new URLSearchParams(location.hash.slice(1));
const directOnly = options.get('ice') === 'direct';
const recordMode = options.get('record') === '1';
document.body.classList.toggle('recording-mode', recordMode);
document.body.classList.toggle('mini', options.get('mini') === '1');
const communication = document.querySelector('#communication');
const help = document.querySelector('#help');
const probe = document.querySelector('#environment');
const resolution = document.querySelector('#resolution');
const video = document.querySelector('#video');
const speaker = document.querySelector('#speaker');
const audioButton = document.querySelector('#audio');
const micButton = document.querySelector('#mic');
const headlightButton = document.querySelector('#headlight');
const audioStatus = document.querySelector('#audio-status');
const status = document.querySelector('#connection');
const placeholder = document.querySelector('#placeholder');
const fullscreenShell = document.querySelector('#fullscreen-shell');
const driveView = document.querySelector('#drive-view');
const fullscreenButton = document.querySelector('#fullscreen');
const qualityMenu = document.querySelector('#video-quality');
const qualityLabel = document.querySelector('#quality-label');
const qualityButtons = [...qualityMenu.querySelectorAll('button[data-quality]')];
qualityMenu.querySelector('.picture-layer').addEventListener('click', event => {
  if (event.target.matches('.picture-layer, #picture-close')) qualityMenu.open = false;
});
const flipControls = [
  { button: document.querySelector('#flip-horizontal'), attribute: 'data-flip-x', bit: 1 },
  { button: document.querySelector('#flip-vertical'), attribute: 'data-flip-y', bit: 2 },
];
const steering = document.querySelector('#steering');
const steeringOffline = document.querySelector('#steering-offline');
const steeringValue = document.querySelector('#steering-value');
const throttle = document.querySelector('#throttle');
const throttleValue = document.querySelector('#throttle-value');
const throttleMode = document.querySelector('#throttle-mode');
const portrait = matchMedia('(orientation: portrait)');
const STEERING_DEAD_ZONE = 0.06;
const STEERING_UPDATE_MS = 40;
const STEERING_HEARTBEAT_MS = 80;
const RECOVERY_CHECK_MS = 4500;
const DIRECT_OFFER_TIMEOUT_MS = 6500;
const DIRECT_ICE_TIMEOUT_MS = 5500;
const DIRECT_HANDSHAKE_TIMEOUT_MS = 9500;

let signal, call, micStream, retry, handshake, stopped = false;
let wantsAudio = false;
let hostVisible = true;
let pageShown = true;
let gatherAllOnRetry = false;
let recordingMicBusy = false, micOpening, echoFilter, noticeTimeout;
let blurred = false;
const pageActive = () => !document.hidden && hostVisible && pageShown;
let visible = pageActive();
const modalOpen = () => qualityMenu.open || Boolean(document.querySelector('dialog[open]'));
const canDrive = () => pageActive() && !blurred && !modalOpen() && call?.connected &&
  call.fresh && performance.now() - call.lastFrame < 1300 && signal?.readyState === WebSocket.OPEN;

const ORIENTATION_KEY = 'p4-car-video-orientation-v1';
const QUALITY_KEY = 'p4-car-video-quality-v1';
let orientation = 2;
let preferredQuality = 'hd';
try {
  const stored = localStorage.getItem(ORIENTATION_KEY);
  if (/^[0-3]$/.test(stored)) orientation = Number(stored);
  if (localStorage.getItem(QUALITY_KEY) === 'sd') preferredQuality = 'sd';
} catch {
  // Orientation still works in this session when WebView storage is unavailable.
}
function applyOrientation() {
  for (const { button, attribute, bit } of flipControls) {
    const flipped = Boolean(orientation & bit);
    video.toggleAttribute(attribute, flipped);
    button.setAttribute('aria-pressed', String(flipped));
  }
}
for (const { button, bit } of flipControls) {
  button.addEventListener('click', () => {
    orientation ^= bit;
    applyOrientation();
    try {
      localStorage.setItem(ORIENTATION_KEY, String(orientation));
    } catch {}
  });
}
applyOrientation();

function renderQuality(quality = preferredQuality, standardSupported = true) {
  qualityLabel.textContent = quality === 'sd' ? '标清' : '高清';
  for (const button of qualityButtons) {
    button.setAttribute('aria-pressed', String(button.dataset.quality === quality));
    button.disabled = !standardSupported && button.dataset.quality === 'sd';
  }
}

function changeQuality(quality) {
  qualityMenu.open = false;
  if (quality === preferredQuality && (!call?.quality || quality === call.quality)) return;
  preferredQuality = quality;
  try {
    localStorage.setItem(QUALITY_KEY, quality);
  } catch {}
  renderQuality();
  if (!call) return;
  const active = call;
  closeCall();
  clearTimeout(retry);
  screen('正在切换清晰度', '正在等待新的画面…');
  send({ type: 'restart', id: active.id });
}

for (const button of qualityButtons) {
  button.addEventListener('click', () => changeQuality(button.dataset.quality));
}
renderQuality();

function sendSteering(position) {
  if (!call?.steering || (position !== 0 && (!canDrive() || signal.bufferedAmount > 1024))) return false;
  return send({ type: 'steer', id: call.id, position });
}

function sendThrottle(position) {
  if (!call?.motor || (position !== 0 && (!canDrive() || signal.bufferedAmount > 1024))) return false;
  return send({ type: 'drive', id: call.id, position });
}

function createJoystick(element, { vertical = false, sendPosition, readout }) {
  const knob = element.querySelector('.steering-knob');
  const [negativeKey, positiveKey] = vertical ? ['ArrowDown', 'ArrowUp'] : ['ArrowLeft', 'ArrowRight'];
  const [negativeLabel, positiveLabel, neutralLabel] = vertical ? ['后退', '前进', '停止'] : ['向左', '向右', '回中'];
  let position = 0;
  let pointer, key, interval;
  let sentPosition, sentAt;

  function travel() {
    return vertical ? (element.clientHeight - knob.offsetHeight) / 2 :
                      (element.clientWidth - knob.offsetWidth) / 2;
  }

  function draw(value) {
    position = value;
    element.style.setProperty('--stick-offset', `${Math.max(0, travel()) * position / 100}px`);
    const label = position === 0 ? neutralLabel : `${position < 0 ? negativeLabel : positiveLabel} ${Math.abs(position)}%`;
    element.setAttribute('aria-valuenow', position);
    element.setAttribute('aria-valuetext', label);
    if (readout) readout.textContent = label;
  }

  function updateFromPointer(event) {
    const halfTravel = travel();
    if (halfTravel <= 0) return;
    const bounds = element.getBoundingClientRect();
    const x = event.clientX - bounds.left - bounds.width / 2;
    const y = event.clientY - bounds.top - bounds.height / 2;
    const rotated = driveView.hasAttribute('data-rotated');
    const delta = vertical ? (rotated ? x : -y) : (rotated ? y : x);
    const displacement = Math.min(1, Math.abs(delta) / halfTravel);
    const deadZone = sendPosition ? STEERING_DEAD_ZONE : 0;
    const travelFraction = Math.max(0, (displacement - deadZone) / (1 - deadZone));
    draw(Math.round(Math.sign(delta) * travelFraction * 100));
  }

  function updateCommand() {
    const now = performance.now();
    if (position === sentPosition && (position === 0 || now - sentAt < STEERING_HEARTBEAT_MS)) return;
    if (!sendPosition(position)) return release();
    sentPosition = position;
    sentAt = now;
  }

  function start() {
    if (!sendPosition) return;
    interval ??= setInterval(updateCommand, STEERING_UPDATE_MS);
    updateCommand();
  }

  function release() {
    const releasedPointer = pointer;
    const held = releasedPointer !== undefined || key !== undefined;
    pointer = undefined;
    key = undefined;
    clearInterval(interval);
    interval = undefined;
    sentPosition = undefined;
    if (releasedPointer !== undefined && element.hasPointerCapture(releasedPointer)) {
      element.releasePointerCapture(releasedPointer);
    }
    draw(0);
    if (held) sendPosition?.(0);
  }

  element.addEventListener('pointerdown', event => {
    if (!canDrive() || element.getAttribute('aria-disabled') === 'true' || event.button !== 0 ||
        pointer !== undefined || key !== undefined) return;
    element.setPointerCapture(event.pointerId);
    pointer = event.pointerId;
    updateFromPointer(event);
    start();
  });
  element.addEventListener('pointermove', event => {
    if (pointer === event.pointerId) updateFromPointer(event);
  });
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) {
    element.addEventListener(type, event => {
      if (pointer === event.pointerId) release();
    });
  }
  element.addEventListener('keydown', event => {
    if (!canDrive() || element.getAttribute('aria-disabled') === 'true' || pointer !== undefined ||
        (event.key !== negativeKey && event.key !== positiveKey)) return;
    event.preventDefault();
    if (key === event.key) return;
    key = event.key;
    draw(key === negativeKey ? -100 : 100);
    start();
  });
  element.addEventListener('keyup', event => {
    if (key === event.key) release();
  });
  element.addEventListener('blur', () => {
    if (key !== undefined) release();
  });
  new ResizeObserver(() => draw(position)).observe(element);
  return release;
}

const releaseSteering = createJoystick(steering, { sendPosition: sendSteering, readout: steeringValue });
const releaseThrottle = createJoystick(throttle, { vertical: true, sendPosition: sendThrottle, readout: throttleValue });
const tilt = createTilt({
  enabled: options.get('steering') === 'tilt', rotated: () => driveView.hasAttribute('data-rotated'),
  send: sendSteering, notify: showAudioStatus,
});
const features = createFeatures({ recording: recordMode, video, release: releaseControls, onSwitch: reconnect });
const recording = createRecording({
  enabled: recordMode, recordMic: options.get('recordMic') === '1', recordInternal: options.get('recordAudio') === '1',
  stopMic, onMicBusy(busy) { recordingMicBusy = busy; renderControls(); }, notify: showAudioStatus,
});

function releaseControls() {
  releaseSteering();
  releaseThrottle();
  tilt.reset();
}

function renderControls() {
  const drive = Boolean(canDrive());
  const turn = Boolean(drive && call.steering);
  const motor = Boolean(drive && call.motor);
  if (!turn) releaseSteering();
  if (!motor) releaseThrottle();
  tilt.setActive(turn);
  steering.setAttribute('aria-disabled', String(!turn));
  steeringOffline.hidden = turn;
  steeringValue.hidden = !turn;
  throttle.setAttribute('aria-disabled', String(!motor));
  throttleMode.textContent = motor ? '松手停止' : '等待小车连接';
  const connected = pageActive() && call?.connected;
  const ready = Boolean(connected && call.lights);
  const on = ready && call.headlight;
  headlightButton.disabled = !ready || call.headlightTimeout !== undefined;
  headlightButton.setAttribute('aria-pressed', String(Boolean(on)));
  headlightButton.setAttribute('aria-label', on ? '关闭前大灯' : '开启前大灯');
  audioButton.disabled = !connected;
  micButton.disabled = !connected || !call.micSender || Boolean(micOpening) || recordingMicBusy;
  help.disabled = !connected || !call.help || call.helpTimeout !== undefined;
  probe.disabled = !drive;
}

help.onclick = () => {
  const active = call;
  if (help.disabled || !active?.help || !send({ type: 'request-help', id: active.id })) return;
  active.helpTimeout = setTimeout(() => {
    if (call !== active) return;
    if (!active.helpAnswered) showAudioStatus('未收到小车确认，请稍后重试。');
    active.helpTimeout = undefined;
    renderControls();
  }, 5100);
  active.helpAnswered = false;
  renderControls();
};

headlightButton.addEventListener('click', () => {
  const active = call;
  if (headlightButton.disabled || !active || signal?.readyState !== WebSocket.OPEN) return;
  send({ type: 'headlight', id: active.id, on: !active.headlight });
  active.headlightTimeout = setTimeout(() => {
    active.headlightTimeout = undefined;
    if (call === active) renderControls();
  }, 2000);
  renderControls();
});

const modalObserver = new MutationObserver(renderControls);
for (const modal of [qualityMenu, ...document.querySelectorAll('dialog')]) {
  modalObserver.observe(modal, { attributes: true, attributeFilter: ['open'] });
}
addEventListener('blur', () => { blurred = true; renderControls(); });
addEventListener('focus', () => { blurred = false; renderControls(); });
function updatePageVisibility() {
  const active = pageActive();
  if (visible === active) return;
  visible = active;
  // Hidden WebViews can keep answering pings indefinitely. Relinquish the
  // viewer slot even when the car is offline, without changing user intent.
  if (!active) {
    qualityMenu.open = false;
    releaseSession();
  } else connect();
  recording.setVisible(active);
  speaker.muted = !active || !wantsAudio;
}

document.addEventListener('visibilitychange', updatePageVisibility);
addEventListener('p4-app-visibility', ({ detail }) => {
  hostVisible = detail === true;
  updatePageVisibility();
});

function updateFullscreenLayout() {
  const rotated = driveView.hasAttribute('data-expanded') && portrait.matches;
  if (rotated !== driveView.hasAttribute('data-rotated')) releaseControls();
  driveView.toggleAttribute('data-rotated', rotated);
}

function setExpandedVideo(expanded) {
  if (recordMode) return;
  qualityMenu.open = false;
  driveView.toggleAttribute('data-expanded', expanded);
  document.body.classList.toggle('video-expanded', expanded);
  updateFullscreenLayout();
  toggle(fullscreenButton, expanded, '退出全屏', '全屏');
}

fullscreenButton.addEventListener('click', async () => {
  if (recordMode) return;
  releaseControls();
  if (driveView.hasAttribute('data-expanded')) {
    setExpandedVideo(false);
    if (document.fullscreenElement === fullscreenShell) {
      await document.exitFullscreen().catch(() => {});
    }
    return;
  }

  setExpandedVideo(true);
  if (document.fullscreenEnabled && fullscreenShell.requestFullscreen) {
    try {
      await fullscreenShell.requestFullscreen();
      if (document.fullscreenElement === fullscreenShell) await window.screen.orientation?.lock?.('landscape');
    } catch {
      // The rotated viewport works when WebView rejects fullscreen or orientation locking.
    }
  }
});
document.addEventListener('fullscreenchange', () => {
  releaseControls();
  if (document.fullscreenElement === fullscreenShell) {
    setExpandedVideo(true);
  } else {
    setExpandedVideo(false);
    try {
      window.screen.orientation?.unlock?.();
    } catch {
      // Some WebViews reject orientation calls outside native fullscreen.
    }
  }
});
if (portrait.addEventListener) portrait.addEventListener('change', updateFullscreenLayout);
else portrait.addListener?.(updateFullscreenLayout);
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && qualityMenu.open) {
    qualityMenu.open = false;
    qualityMenu.querySelector('summary').focus();
    return;
  }
  if (event.key === 'Escape' && !document.fullscreenElement && driveView.hasAttribute('data-expanded')) {
    releaseControls();
    setExpandedVideo(false);
  }
});

function screen(label, detail = '') {
  status.textContent = label;
  status.toggleAttribute('data-live', !detail);
  placeholder.textContent = detail;
  placeholder.toggleAttribute('data-loading', Boolean(detail) && !stopped);
  placeholder.hidden = !detail;
  resolution.hidden = Boolean(detail) || !video.videoWidth;
  video.hidden = !video.srcObject;
}

function toggle(button, enabled, on, off) {
  button.setAttribute('aria-pressed', enabled);
  button.setAttribute('aria-label', enabled ? on : off);
  button.querySelector('.button-label').textContent = enabled ? on : off;
}

function showAudioStatus(message = '') {
  clearTimeout(noticeTimeout);
  audioStatus.textContent = message;
  audioStatus.hidden = !message;
  if (message) noticeTimeout = setTimeout(() => showAudioStatus(), 4000);
}

function stopMic() {
  micOpening?.close();
  micOpening = undefined;
  echoFilter?.close();
  echoFilter = undefined;
  micStream?.getTracks().forEach(track => track.stop());
  micStream = undefined;
  toggle(micButton, false, '关闭麦克风', '开启麦克风');
  renderControls();
  return call?.micSender?.replaceTrack(null).catch(() => {});
}

function closeCall() {
  releaseControls();
  features.cancelProbe();
  if (call) {
    const previous = call;
    call = undefined;
    clearTimeout(previous.timeout);
    clearTimeout(previous.recovery?.timer);
    clearTimeout(previous.headlightTimeout);
    clearTimeout(previous.helpTimeout);
    clearInterval(previous.watch);
    if (previous.frameId != null) video.cancelVideoFrameCallback?.(previous.frameId);
    previous.cancelIceWait?.();
    previous.peer.close();
  }
  stopMic();
  showAudioStatus();
  video.srcObject = null;
  speaker.srcObject = null;
  renderControls();
}

function send(message) {
  if (signal?.readyState !== WebSocket.OPEN) return false;
  signal.send(JSON.stringify(message));
  return true;
}

function restart(active) {
  if (call !== active) return;
  if (!active.direct && active.usedEarlyAnswer && !active.connected) gatherAllOnRetry = true;
  closeCall();
  screen('正在重新连接', '正在重新建立通讯…');
  clearTimeout(retry);
  const delay = active.direct ? (directOnly ? 3500 : 150) : 1200;
  retry = setTimeout(() => send({ type: 'restart', id: active.id }), delay);
}

function waitForDirectPath(active) {
  const { peer } = active;
  const iceConnected = () => ['connected', 'completed'].includes(peer.iceConnectionState);
  clearTimeout(active.timeout);
  const waitForHandshake = () => setTimeout(() => restart(active), DIRECT_HANDSHAKE_TIMEOUT_MS);
  if (peer.connectionState === 'connected') return;
  active.timeout = iceConnected() ? waitForHandshake() : setTimeout(() => {
    if (iceConnected()) active.timeout = waitForHandshake();
    else restart(active);
  }, DIRECT_ICE_TIMEOUT_MS);
}

function waitForIce(active, allowEarlyAnswer) {
  const { peer } = active;
  return new Promise(resolve => {
    let graceTimer;
    const deadline = setTimeout(() => done(false), 6500);
    function done(early) {
      peer.removeEventListener('icegatheringstatechange', check);
      peer.removeEventListener('icecandidate', check);
      clearTimeout(graceTimer);
      clearTimeout(deadline);
      active.cancelIceWait = undefined;
      resolve(early);
    }
    function check() {
      if (peer.iceGatheringState === 'complete') return done(false);
      const sdp = peer.localDescription?.sdp ?? '';
      const candidateReady = active.direct ? /^a=candidate:[^\r\n]+ typ srflx(?: |\r?$)/m :
                                             /^a=candidate:[^\r\n]+ typ relay(?: |\r?$)/m;
      if (allowEarlyAnswer && graceTimer === undefined && candidateReady.test(sdp)) {
        // Give candidates that are being gathered concurrently time to enter the SDP.
        graceTimer = setTimeout(() => done(peer.iceGatheringState !== 'complete'), 180);
      }
    }
    active.cancelIceWait = () => done(false);
    peer.addEventListener('icegatheringstatechange', check);
    peer.addEventListener('icecandidate', check);
    check();
  });
}

async function inboundBytes(peer) {
  try {
    let bytes = 0;
    for (const stream of (await peer.getStats()).values()) {
      if (stream.type === 'inbound-rtp') bytes += stream.bytesReceived ?? 0;
    }
    return bytes;
  } catch {
    return -1;
  }
}

function waitForRecovery(active) {
  clearTimeout(active.timeout);
  clearTimeout(active.recovery?.timer);
  const recovery = {before: inboundBytes(active.peer)};
  active.recovery = recovery;
  active.timeout = setTimeout(() => restart(active), RECOVERY_CHECK_MS * 2);
  recovery.timer = setTimeout(async () => {
    const [before, after] = await Promise.all([recovery.before, inboundBytes(active.peer)]);
    if (call !== active || active.recovery !== recovery) return;
    if (before < 0 || after <= before) restart(active);
  }, RECOVERY_CHECK_MS);
}

function begin({ id, iceServers, stunServers }) {
  closeCall();
  renderQuality();
  const hasStun = Array.isArray(stunServers) && stunServers.length > 0;
  if (directOnly && !hasStun) {
    screen('无法开启仅直连', '请更新服务器版本，启用仅直连模式。');
    return;
  }
  const direct = directOnly || !iceServers?.length;
  const peer = new RTCPeerConnection({
    iceServers: direct ? stunServers : [...(stunServers ?? []), ...iceServers],
    bundlePolicy: 'max-bundle',
    iceTransportPolicy: 'all',
  });
  const active = {
    id, peer, direct, candidates: [],
    timeout: setTimeout(() => restart(active), direct ? DIRECT_OFFER_TIMEOUT_MS : 18000),
  };
  call = active;
  screen('正在连接', '正在建立通讯…');

  peer.ontrack = ({ track, receiver }) => {
    if (call !== active) return;
    if (track.kind === 'video') {
      video.hidden = false;
      video.srcObject = new MediaStream([track]);
      if (video.requestVideoFrameCallback) {
        const next = () => {
          if (call !== active) return;
          frame(active);
          active.frameId = video.requestVideoFrameCallback(next);
        };
        active.frameId = video.requestVideoFrameCallback(next);
      }
      video.play().catch(() => {});
    } else if (track.kind === 'audio') {
      if ('jitterBufferTarget' in receiver) receiver.jitterBufferTarget = 70;
      speaker.srcObject = new MediaStream([track]);
      speaker.muted = !wantsAudio || !pageActive();
      if (wantsAudio) speaker.play().catch(() => {
        showAudioStatus('点击声音按钮恢复播放。');
      });
    }
  };
  peer.onconnectionstatechange = () => {
    if (call !== active) return;
    if (peer.connectionState === 'connected') {
      clearTimeout(active.timeout);
      clearTimeout(active.recovery?.timer);
      active.recovery = undefined;
      active.connected = true;
      gatherAllOnRetry = false;
      active.waitSince = performance.now();
      renderControls();
      if (!active.fresh) screen('正在连接', '正在等待摄像头画面…');
    } else if (peer.connectionState === 'failed') restart(active);
    else if (peer.connectionState === 'disconnected') {
      active.connected = false;
      active.fresh = false;
      stopMic();
      screen('正在重连', '连接波动，正在重连…');
      waitForRecovery(active);
    }
  };
  active.watch = setInterval(() => {
    if (!active.connected || !pageActive() || call !== active) return;
    const time = video.getVideoPlaybackQuality?.().totalVideoFrames ?? video.webkitDecodedFrameCount ?? video.currentTime;
    if (!video.requestVideoFrameCallback && time !== active.playTime) {
      active.playTime = time;
      frame(active);
    }
    const age = performance.now() - Math.max(active.waitSince, active.lastFrame || 0);
    if (age > 1300 && active.fresh) {
      active.fresh = false;
      renderControls();
      screen('正在恢复画面', '连接波动，正在恢复画面…');
    }
    if (age > 7000) restart(active);
  }, 200);
  send({ type: 'start', id, mode: direct ? 'direct' : 'relay', quality: preferredQuality });
}

async function answer(active, sdp) {
  const { peer } = active;
  await peer.setRemoteDescription({ type: 'offer', sdp });
  for (const candidate of active.candidates.splice(0)) await peer.addIceCandidate(candidate).catch(() => {});
  const audio = peer.getTransceivers().find(transceiver => transceiver.receiver.track.kind === 'audio');
  if (audio) {
    audio.direction = 'sendrecv';
    active.micSender = audio.sender;
  }
  await peer.setLocalDescription(await peer.createAnswer());
  if (call !== active) return;
  active.usedEarlyAnswer = await waitForIce(active, active.direct || !gatherAllOnRetry);
  if (call !== active) return;
  send({ type: 'answer', id: active.id, sdp: peer.localDescription.sdp });
  if (active.direct) waitForDirectPath(active);
}

function connect() {
  if (stopped || !pageActive() || signal) return;
  if (!window.RTCPeerConnection) return screen('浏览器不支持', '请使用支持 WebRTC 的微信版本或 Android 版。');
  screen('正在连接', '正在连接小车…');
  const url = new URL('./browser', location.href);
  url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  url.searchParams.set('car', features.carId());
  const socket = new WebSocket(url.href, 'p4-v1');
  signal = socket;
  handshake = setTimeout(() => { if (signal === socket) socket.close(); }, 12000);
  socket.onmessage = async ({ data }) => {
    if (signal !== socket) return;
    clearTimeout(handshake);
    const message = JSON.parse(data);
    if (message.type === 'offline') {
      closeCall();
      screen('小车离线', '小车离线，点击重试');
    } else if (message.type === 'ready') {
      clearTimeout(retry);
      begin(message);
    } else if (call && message.id === call.id) {
      const active = call;
      if (message.type === 'offer' && !active.answering) {
        active.answering = true;
        try {
          await answer(active, message.sdp);
        } catch {
          restart(active);
        }
      } else if (message.type === 'candidate') {
        const candidate = { candidate: message.candidate, sdpMLineIndex: 0 };
        if (active.peer.remoteDescription) active.peer.addIceCandidate(candidate).catch(() => {});
        else active.candidates.push(candidate);
      } else if (message.type === 'steering-ready') {
        active.steering = true;
        renderControls();
      } else if (message.type === 'motor-ready' && !active.motor) {
        releaseThrottle();
        active.motor = true;
        renderControls();
      } else if (message.type === 'lights-ready') {
        active.lights = true;
        renderControls();
      } else if (message.type === 'help-ready') {
        active.help = true;
        renderControls();
      } else if (['help-ack', 'help-unavailable'].includes(message.type) && active.helpTimeout !== undefined) {
        active.helpAnswered = true;
        showAudioStatus(message.type === 'help-ack' ? '小车已收到求助请求' : '小车暂时无法播报，请稍后重试。');
      } else if (message.type === 'headlight-state' && active.lights) {
        active.headlight = message.on === true;
        clearTimeout(active.headlightTimeout);
        active.headlightTimeout = undefined;
        renderControls();
      } else if (message.type === 'video-quality' && ['sd', 'hd', 'hd-only'].includes(message.quality)) {
        active.quality = message.quality === 'sd' ? 'sd' : 'hd';
        active.standardSupported = message.quality !== 'hd-only';
        renderQuality(active.quality, active.standardSupported);
      } else if (message.type === 'failed') restart(active);
    }
  };
  socket.onclose = ({ code }) => {
    if (signal !== socket) return;
    signal = undefined;
    clearTimeout(handshake);
    closeCall();
    clearTimeout(retry);
    if (stopped || !pageActive()) return;
    screen('等待连接', code === 4001 ? '小车正在被使用，稍后重试。' : '正在重新连接…');
    retry = setTimeout(connect, code === 4001 ? 3500 : 1800);
  };
}

function frame(active) {
  if (!active?.connected || call !== active || !pageActive() || !video.videoWidth ||
      video.readyState < 2 || video.paused || !video.srcObject) return;
  active.lastFrame = performance.now();
  if (active.fresh) return;
  active.fresh = true;
  if (!active.quality) renderQuality(video.videoWidth === 640 && video.videoHeight === 360 ? 'sd' : 'hd');
  updateResolution();
  screen('已连接');
  renderControls();
}

function updateResolution() {
  if (!call || !video.srcObject || !video.videoWidth) return;
  resolution.textContent = video.videoWidth + ' × ' + video.videoHeight;
  if (video.videoWidth !== 640 || video.videoHeight !== 360) {
    qualityMenu.querySelector('[data-quality="hd"] small').textContent = resolution.textContent;
  }
}
video.addEventListener('resize', updateResolution);
video.addEventListener('playing', () => frame(call));

audioButton.onclick = async () => {
  const active = call;
  if (!active?.connected) return;
  const desired = !wantsAudio;
  speaker.muted = !desired;
  if (desired) {
    try { await speaker.play(); }
    catch {
      if (call !== active) return;
      speaker.muted = true;
      showAudioStatus('无法播放声音，请重试。');
      return;
    }
  }
  if (call !== active) return;
  wantsAudio = desired;
  speaker.muted = !desired || !pageActive();
  toggle(audioButton, desired, '关闭声音', '开启声音');
  showAudioStatus();
};

micButton.onclick = async () => {
  const active = call;
  if (!active?.micSender || micButton.disabled) return;
  if (micStream) return stopMic();
  const filter = micOpening = createEchoFilter();
  const valid = () => micOpening === filter && call === active && active.connected && pageActive() && !recordingMicBusy;
  renderControls();
  let opened;
  try {
    opened = await navigator.mediaDevices.getUserMedia({
      audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: false },
    });
    if (!valid()) return;
    const output = await filter.attach(opened);
    const [track] = output.getAudioTracks();
    if (!valid() || !track) return;
    try {
      await active.micSender.replaceTrack(track);
    } catch (error) {
      // Some WebViews only accept the native capture track on the negotiated sender.
      if (output === opened || !valid()) throw error;
      filter.close();
      await active.micSender.replaceTrack(opened.getAudioTracks()[0]);
    }
    if (!valid()) return;
    echoFilter = filter;
    micStream = opened;
    opened.getAudioTracks()[0].addEventListener('ended', () => {
      if (micStream === opened) stopMic();
    }, { once: true });
    toggle(micButton, true, '关闭麦克风', '开启麦克风');
  } catch {
    if (valid()) showAudioStatus('无法使用麦克风，请检查录音权限。');
  } finally {
    if (micOpening === filter) micOpening = undefined;
    if (filter !== echoFilter) {
      filter.close();
      opened?.getTracks().forEach(track => track.stop());
    }
    renderControls();
  }
};

function releaseSession() {
  clearTimeout(retry);
  clearTimeout(handshake);
  features.cancel();
  // Send neutral commands while the socket is still writable. Ignore late
  // messages and close callbacks from this socket after a quick resume.
  closeCall();
  const previous = signal;
  signal = undefined;
  previous?.close();
}

function disconnect() {
  stopped = true;
  releaseSession();
  recording.stop();
  wantsAudio = false;
  speaker.muted = true;
  toggle(audioButton, false, '关闭声音', '开启声音');
  toggle(communication, true, '重新连接', '结束通讯');
  screen('未连接', '通讯已结束，点击重新连接');
}

function reconnect() {
  disconnect();
  stopped = false;
  toggle(communication, false, '重新连接', '结束通讯');
  connect();
}

communication.onclick = () => stopped ? reconnect() : disconnect();
placeholder.onclick = reconnect;
addEventListener('pagehide', ({ persisted }) => {
  pageShown = false;
  updatePageVisibility();
  if (persisted) return;
  stopped = true;
  recording.dispose();
});
addEventListener('pageshow', ({ persisted }) => {
  if (!persisted) return;
  pageShown = true;
  updatePageVisibility();
});

renderControls();
connect();
