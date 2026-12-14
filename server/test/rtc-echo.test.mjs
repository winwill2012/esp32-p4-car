import assert from 'node:assert/strict';
import { test } from 'node:test';

// Exercise the actual registered processor, without opening a microphone.
let Processor;
globalThis.AudioWorkletProcessor = class {};
globalThis.registerProcessor = (name, ctor) => {
  assert.equal(name, 'p4-talkback-echo');
  Processor = ctor;
};
const { createEchoFilter } = await import('../web/rtc-echo.js');
delete globalThis.registerProcessor;
delete globalThis.AudioWorkletProcessor;

function processAudio(rate, input) {
  globalThis.sampleRate = rate;
  const filter = new Processor();
  delete globalThis.sampleRate;
  const output = new Float32Array(input.length);
  for (let i = 0; i < input.length; i += 128) {
    filter.process([[input.subarray(i, i + 128)]], [[output.subarray(i, i + 128)]]);
  }
  return output;
}

const energy = signal => signal.reduce((sum, x) => sum + x * x, 0);

for (const rate of [16000, 44100, 48000]) {
  test('passes near-end speech and attenuates delayed, inverted copies at ' + rate + ' Hz', () => {
    let seed = 34;
    const random = () => {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      return seed / 2 ** 32 - .5;
    };
    for (const delay of [.45, .4589, 1.28]) {
      // Include fractional analysis bins and wrap the history ring.
      const lag = Math.round(rate * delay);
      const begin = 2 * rate + lag;
      const end = begin + Math.round(rate * .45);
      const input = new Float32Array(end + rate / 5);
      let x = 0;
      for (let i = 0; i < input.length; i++) {
        x = .83 * x + .12 * random();
        input[i] = i >= begin && i < end
          ? -.5 * input[i - lag] + .0015 * random()
          : x * (1 + .65 * Math.sin(31 * i / rate));
      }
      const output = processAudio(rate, input);
      assert.deepEqual(output.subarray(0, begin), input.subarray(0, begin));
      const ratio = energy(output.subarray(begin, end)) / energy(input.subarray(begin, end));
      assert.ok(ratio < (delay === .4589 ? .5 : .25), 'feedback energy ratio ' + ratio);
      const after = end + Math.round(.02 * rate);
      assert.ok(energy(output.subarray(after)) >= .95 * energy(input.subarray(after)));
    }
  });

  test('distinguishes a voiced vowel from feedback howl at ' + rate + ' Hz', () => {
    const vowel = Float32Array.from({ length: rate }, (_, i) => {
      const t = i / rate;
      const phase = 2 * Math.PI * 180 * t + .7 * Math.sin(13 * t);
      return .13 * (Math.sin(phase) + .35 * Math.cos(2 * phase) + .2 * Math.sin(4 * phase))
        * (.67 + .25 * Math.cos(7 * t) + .15 * Math.sin(16 * t));
    });
    assert.deepEqual(processAudio(rate, vowel), vowel);
    const howl = Float32Array.from({ length: rate / 5 }, (_, i) => .3 * Math.sin(2 * Math.PI * 2700 * i / rate));
    const result = processAudio(rate, howl);
    assert.deepEqual(result.subarray(0, rate / 20), howl.subarray(0, rate / 20));
    assert.ok(result.subarray(rate / 10).every(x => Math.abs(x) < .005));
  });
}

test('falls back to the original stream without a worklet or if blocked by policy', async t => {
  const raw = {};
  assert.equal(await createEchoFilter().attach(raw), raw);
  t.after(() => { delete globalThis.AudioContext; delete globalThis.AudioWorkletNode; });
  let closed = 0;
  globalThis.AudioWorkletNode = class {};
  globalThis.AudioContext = class {
    audioWorklet = { async addModule() { throw new Error('blocked'); } };
    async resume() {}
    async close() { closed++; }
  };
  const filter = createEchoFilter();
  assert.equal(await filter.attach(raw), raw);
  filter.close();
  assert.equal(closed, 1);
});

test('starts in the gesture, bypasses processor failure and releases only its own track', async t => {
  t.after(() => { delete globalThis.AudioContext; delete globalThis.AudioWorkletNode; });
  let started = false, stopped = 0, active, node, moduleUrl;
  const raw = { getTracks: () => [{ stop: () => assert.fail('caller owns raw audio') }] };
  const output = { getTracks: () => [{ stop: () => stopped++ }] };
  const destination = { stream: output };
  globalThis.AudioContext = class {
    audioWorklet = { async addModule(url) { moduleUrl = url; } };
    async resume() { started = true; this.state = 'running'; }
    async close() { this.state = 'closed'; }
    createMediaStreamSource(stream) {
      assert.equal(stream, raw);
      return { connect(target) { active = target; }, disconnect() { active = null; } };
    }
    createMediaStreamDestination() { return destination; }
  };
  globalThis.AudioWorkletNode = class {
    constructor() { node = this; }
    connect(target) { assert.equal(target, destination); }
    disconnect() {}
  };
  const filter = createEchoFilter();
  assert.equal(started, true);
  assert.equal(moduleUrl, new URL('../web/rtc-echo.js', import.meta.url).href);
  assert.equal(await filter.attach(raw), output);
  assert.equal(destination.channelCount, 1);
  assert.equal(active, node);
  node.onprocessorerror();
  assert.equal(active, destination);
  filter.close();
  filter.close();
  assert.equal(stopped, 1);
  assert.equal(active, null);
  const cancelled = createEchoFilter();
  const pending = cancelled.attach(raw);
  cancelled.close();
  assert.equal(await pending, raw);
  assert.equal(stopped, 1);
});
