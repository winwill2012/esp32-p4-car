import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createTilt, displayTilt, steeringPosition } from '../web/rtc-tilt.js';

test('tilt follows the visible right edge, including both landscape rotations', () => {
  for (const [beta, gamma, orientation] of [[0, 18, 0], [18, 0, 90], [0, -18, 180], [-18, 0, 270]]) {
    assert.equal(steeringPosition(displayTilt(beta, gamma, orientation)), 50);
    assert.equal(steeringPosition(displayTilt(-beta, -gamma, orientation)), -50);
  }
  assert.equal(steeringPosition(4), 0);
  assert.equal(steeringPosition(-70), -100);
  assert.equal(steeringPosition(65), 100);
});

function simulatedPhone(t, sensor) {
  const classes = new Set(), sent = [], notices = [];
  const button = { querySelector: () => ({}) };
  const window = Object.assign(new EventTarget(), {
    screen: { orientation: { angle: 0 } }, DeviceOrientationEvent: sensor,
  });
  globalThis.window = window;
  globalThis.document = {
    querySelector: id => id === '#recenter' ? button : { dataset: {} },
    body: { classList: {
      toggle: (key, enabled) => enabled ? classes.add(key) : classes.delete(key),
      remove: key => classes.delete(key),
    } },
  };
  const tilt = createTilt({
    enabled: true, send: value => sent.push(value), notify: msg => notices.push(msg), rotated: () => false,
  });
  t.after(() => {
    tilt.setActive(false);
    delete globalThis.window;
    delete globalThis.document;
  });
  tilt.setActive(true);
  return { window, button, tilt, classes, sent, notices };
}

test('permission refusal restores the manual stick without issuing a turn', async t => {
  const { button, classes, sent, notices } = simulatedPhone(t, { requestPermission: async () => 'denied' });
  await button.onclick();
  assert.equal(classes.has('tilt-mode'), false);
  assert.equal(notices.length, 1);
  assert.deepEqual(sent, []);
});

test('missing sensor also restores the manual stick', t => {
  assert.equal(simulatedPhone(t, undefined).classes.has('tilt-mode'), false);
});

test('recalibrate on rotation and stop steering when samples go stale or a dialog opens', t => {
  let now = 100;
  t.mock.timers.enable({ apis: ['setInterval', 'setTimeout'] });
  t.mock.method(performance, 'now', () => now);
  const { window, tilt, sent } = simulatedPhone(t, {});
  const tick = (beta, gamma) => {
    now += 50;
    if (beta !== undefined) {
      const event = Object.assign(new Event('deviceorientation'), { beta, gamma });
      Object.defineProperty(event, 'timeStamp', { value: now });
      window.dispatchEvent(event);
    }
    t.mock.timers.tick(50);
  };
  tick(0, 6);
  tick(0, 32);
  assert(sent.at(-1) > 0);
  window.screen.orientation.angle = 90;
  tick(5, 0);
  assert.equal(sent.at(-1), 0);
  tick(-25, 0);
  assert(sent.at(-1) < 0);
  for (let i = 0; i < 5; i++) tick();
  assert.equal(sent.at(-1), 0);
  tick(5, 0);
  tick(30, 0);
  assert(sent.at(-1) > 0);
  tilt.setActive(false);
  assert.equal(sent.at(-1), 0);
  tick(-25, 0);
  assert.equal(sent.at(-1), 0);
});
