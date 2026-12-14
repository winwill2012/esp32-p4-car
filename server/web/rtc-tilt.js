// Project gravity onto the right edge of the display, including CSS fullscreen.
export function displayTilt(beta, gamma, rotation) {
  const rad = Math.PI / 180;
  const x = Math.cos(beta * rad) * Math.sin(gamma * rad);
  const y = Math.sin(beta * rad);
  const right = x * Math.cos(rotation * rad) + y * Math.sin(rotation * rad);
  return Math.asin(Math.max(-1, Math.min(1, right))) / rad;
}

export function steeringPosition(degrees) {
  return Math.sign(degrees) * Math.round(Math.max(0, Math.min(1, (Math.abs(degrees) - 4) / 28)) * 100);
}

export function createTilt({ enabled, send, notify, rotated }) {
  const label = document.querySelector('#tilt-value');
  const center = document.querySelector('#recenter');
  const sensor = window.DeviceOrientationEvent;
  let allowed = typeof sensor?.requestPermission !== 'function';
  let active = false, listening = false, timeout, timer, angle, zero, filtered;
  let lastSample = 0, lastSent = 0, value = 0;
  const rotation = () => ((window.screen.orientation?.angle ?? window.orientation ?? 0) +
    (rotated() ? 90 : 0) + 360) % 360;

  function show(position, hint) {
    const text = hint || (position === 0 ? '方向回中' : (position < 0 ? '左转 ' : '右转 ') + Math.abs(position) + '%');
    if (label.textContent !== text) label.textContent = text;
    label.dataset.position = String(position);
    center.querySelector('.button-label').textContent = allowed ? '方向回中' : '授权方向';
  }
  function reset() {
    if (value) send(0);
    lastSample = lastSent = value = 0;
    angle = rotation();
    show(0, !active ? '等待小车连接' : allowed ? '保持手机平稳' : '请先授权方向传感器');
  }
  function sample(event) {
    if (!Number.isFinite(event.beta) || !Number.isFinite(event.gamma)) return;
    const now = performance.now();
    const time = event.timeStamp > 1e12 ? event.timeStamp - performance.timeOrigin : event.timeStamp;
    if (time > 0 && (time < now - 200 || time > now + 50)) return;
    const current = displayTilt(event.beta, event.gamma, rotation());
    if (angle !== rotation() || (lastSample && now - lastSample > 200)) reset();
    if (!lastSample) zero = filtered = current;
    else filtered += (now - lastSample) / (38 + now - lastSample) * (current - filtered);
    lastSample = now;
    clearTimeout(timeout);
  }
  function tick() {
    const now = performance.now();
    if (!lastSample) return;
    if (now - lastSample > 200 || rotation() !== angle) return reset();
    const position = steeringPosition(filtered - zero);
    if (position !== value || (position && now - lastSent >= 150)) {
      if (!send(position)) return reset();
      lastSent = now;
      value = position;
    }
    show(value);
  }
  function stop() {
    window.removeEventListener('deviceorientation', sample);
    clearTimeout(timeout);
    clearInterval(timer);
    listening = false;
    reset();
  }
  function fallback() {
    enabled = false;
    stop();
    document.body.classList.remove('tilt-mode');
    notify('当前环境无法读取方向传感器，已切换为摇杆。');
  }
  function start() {
    if (!active || !allowed || listening || !enabled) return;
    if (!sensor) return fallback();
    reset();
    listening = true;
    window.addEventListener('deviceorientation', sample);
    timer = setInterval(tick, 50);
    timeout = setTimeout(fallback, 3000);
  }
  center.onclick = async () => {
    if (!allowed && enabled) {
      try { allowed = await sensor.requestPermission() === 'granted'; } catch {}
      if (!allowed) return fallback();
    }
    reset();
    start();
  };
  document.body.classList.toggle('tilt-mode', enabled);
  reset();
  return {
    reset,
    setActive(next) {
      if (!enabled || active === next) return;
      active = next;
      if (active) { reset(); start(); } else stop();
    },
  };
}
