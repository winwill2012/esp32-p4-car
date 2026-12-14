// Native AEC knows what the phone plays, but cannot hear the reference signal
// for the car's loudspeaker. Look for delayed copies of our own outgoing voice.
const PROCESSOR = 'p4-talkback-echo';
const BLOCK = 40; // 10 ms at 4 kHz, for analysis only
const WINDOW = 8 * BLOCK;
const MIN_DELAY = 8 * BLOCK;
const MAX_DELAY = 130 * BLOCK;
const RING = 8192; // larger than MAX_DELAY + WINDOW
const MIN_POWER = (16 / 32768) ** 2;

class Suppressor {
  constructor(rate) {
    this.rate = rate;
    this.mic = new Float32Array(WINDOW);
    this.sent = new Float32Array(RING * 2); // mirrored for contiguous lag windows
    this.write = this.frames = this.delay = this.confidence = 0;
    this.phase = this.count = this.sum = this.previous = this.emphasis = this.power = 0;
    this.cursor = WINDOW - BLOCK;
    this.gain = this.target = 1;
    this.ramp = Math.round(rate * .002);
    this.remaining = 0;
    this.toneStep = Math.max(1, Math.round(rate / 12000));
    this.toneCount = this.toneFrames = this.toneCoefficient = 0;
    this.xx = this.xy = this.yy = this.left = this.middle = 0;
  }

  process(input, output) {
    // A render quantum may straddle analysis frames. Output at the native
    // rate immediately and ramp the next gain decision over 2 ms.
    for (let i = 0; i < output.length; i++) {
      const x = input ? input[i] : 0;
      if (this.remaining > 0) {
        this.gain += (this.target - this.gain) / this.remaining;
        this.remaining--;
      }
      output[i] = x * this.gain;

      if (++this.toneCount === this.toneStep) {
        this.toneCount = 0;
        const y = this.left + x;
        this.xx += this.middle * this.middle;
        this.xy += this.middle * y;
        this.yy += y * y;
        this.left = this.middle;
        this.middle = x;
      }
      this.sum += x;
      this.count++;
      this.phase += 4000;
      if (this.phase < this.rate) continue;
      this.phase -= this.rate;
      const average = this.sum / this.count;
      this.sum = this.count = 0;
      // Smooth two adjacent analysis bins so fractional-sample delays can
      // still match. This does not filter the audio we send.
      const emphasis = average - .8 * this.previous;
      const value = .5 * (emphasis + this.emphasis);
      this.emphasis = emphasis;
      this.previous = average;
      this.power += value * value;
      this.mic[this.cursor++] = value;
      this.sent[this.write] = this.sent[this.write + RING] = value * this.gain;
      this.write = (this.write + 1) & (RING - 1);
      if (this.cursor === WINDOW) this.finishBlock();
    }
  }

  finishBlock() {
    // For a single sustained tone, x[n-1] + x[n+1] = 2*cos(w)*x[n].
    // Require a loud, stable frequency and low prediction error for 60 ms.
    const c = this.xy / Math.max(1e-12, this.xx);
    if (this.xx < (500 / 32768) ** 2 * this.rate / (100 * this.toneStep)
        || Math.abs(c) > 1.90 || this.yy - c * this.xy > .0035 * this.xx) {
      this.toneFrames = 0;
    } else {
      this.toneFrames = Math.abs(c - this.toneCoefficient) < .06 ? this.toneFrames + 1 : 1;
    }
    this.toneCoefficient = c;
    this.xx = this.xy = this.yy = 0;
    const target = this.toneFrames >= 6 ? .015 : this.feedbackGain();
    if (target === 1 && this.confidence) this.confidence--;
    if (target !== this.target) {
      this.target = target;
      this.remaining = this.ramp;
    }
    this.mic.copyWithin(0, BLOCK);
    this.cursor = WINDOW - BLOCK;
    this.power = 0;
    this.frames++;
  }

  feedbackGain() {
    const max = Math.min(this.frames * BLOCK, MAX_DELAY);
    if (this.power < BLOCK * MIN_POWER || max < MIN_DELAY) return 1;
    // Track small clock drift locally. Only search the whole range every
    // other block while unlocked, first checking 1 in 4 samples.
    let lag = this.confidence ? this.bestLag(Math.max(MIN_DELAY, this.delay - 6),
      Math.min(max, this.delay + 6), 1, 0, .22) : 0;
    let start = 0;
    if (!lag && !(this.frames & 1)) {
      // If the mic already repeats at a vocal pitch (50–500 Hz), a similar
      // vowel in the history is insufficient evidence of a feedback path.
      if (this.bestLag(8, 80, 2, WINDOW / 2, .64, this.mic)) return 1;
      const coarse = this.bestLag(MIN_DELAY, max, 4, WINDOW / 2, .24);
      if (!coarse) return 1;
      const low = Math.max(MIN_DELAY, coarse - 2), high = Math.min(max, coarse + 2);
      lag = this.bestLag(low, high, 1, WINDOW / 2, .90);
      if (lag) start = WINDOW / 2;
      else lag = this.bestLag(low, high, 1, 0, .46);
    }
    if (!lag) return 1;
    const ref = this.write + RING - lag - WINDOW;
    const tracking = this.confidence && Math.abs(lag - this.delay) <= 6;
    if (!tracking && !this.matchingEnvelope(ref, start)) return 1;

    // A second voice over the echo should pass as soon as the most recent
    // 10 ms no longer agree, even if the preceding 70 ms matched.
    let dot = 0, energy = 0;
    for (let i = WINDOW - BLOCK; i < WINDOW; i++) {
      const x = this.sent[ref + i];
      dot += x * this.mic[i];
      energy += x * x;
    }
    if (energy < BLOCK * MIN_POWER || this.power > 2.25 * energy
        || dot * dot < .15 * this.power * energy) return 1;
    this.delay = lag;
    this.confidence = tracking ? Math.min(this.confidence + 4, 20) : 3;
    return tracking ? .035 : .35;
  }

  matchingEnvelope(ref, start) {
    let power = 0, energy = 0, similarity = 0, matches = 0;
    for (let i = start; i < WINDOW; i += BLOCK) {
      let a = 0, b = 0, dot = 0;
      for (let j = i; j < i + BLOCK; j++) {
        const x = this.mic[j], y = this.sent[ref + j];
        a += x * x;
        b += y * y;
        dot += x * y;
      }
      power += a;
      energy += b;
      similarity += Math.sqrt(a * b);
      if (a > BLOCK * MIN_POWER && dot * dot > .20 * a * b) matches += Math.sign(dot);
    }
    return Math.abs(matches) >= 3 && similarity * similarity > .975 * power * energy;
  }

  bestLag(from, to, step, start, minimum, source = this.sent) {
    const base = source === this.mic ? 0 : this.write + RING - WINDOW;
    let power = 0, best = 0;
    for (let i = start; i < WINDOW; i += step) power += this.mic[i] * this.mic[i];
    let score = power * minimum;
    for (let lag = from; lag <= to; lag++) {
      const ref = base - lag;
      let dot = 0, energy = 0;
      for (let i = start; i < WINDOW; i += step) {
        const x = source[ref + i];
        dot += x * this.mic[i];
        energy += x * x;
      }
      if (energy > MIN_POWER * (WINDOW - start) / step && dot * dot > score * energy) {
        score = dot * dot / energy;
        best = lag;
      }
    }
    return best;
  }
}

if (typeof AudioWorkletProcessor !== 'undefined') {
  registerProcessor(PROCESSOR, class extends AudioWorkletProcessor {
    constructor() {
      super();
      this.filter = new Suppressor(sampleRate);
    }
    process(inputs, outputs) {
      this.filter.process(inputs[0][0], outputs[0][0]);
      return true;
    }
  });
}

// Start the context within the same user gesture as the microphone request.
// This module doubles as its own same-origin worklet for strict CSP sites.
export function createEchoFilter() {
  let context, ready, source, node, destination, closed = false;
  function close() {
    if (closed) return;
    closed = true;
    source?.disconnect();
    node?.disconnect();
    destination?.stream.getTracks().forEach(track => track.stop());
    context?.close().catch(() => {});
  }

  const Context = globalThis.AudioContext || globalThis.webkitAudioContext;
  if (Context && typeof AudioWorkletNode === 'function') {
    try {
      context = new Context({ latencyHint: 'interactive' });
      if (context.audioWorklet) {
        ready = Promise.all([context.resume(), context.audioWorklet.addModule(import.meta.url)])
          .then(() => true, () => false);
      } else close();
    } catch { close(); }
  }

  async function attach(rawStream) {
    if (!ready || closed) return rawStream;
    let timeout;
    try {
      // Some WebViews leave resume() pending despite a user gesture.
      const running = await Promise.race([ready, new Promise(resolve => {
        timeout = setTimeout(() => resolve(false), 800);
      })]);
      if (!running || closed || context.state !== 'running') {
        close();
        return rawStream;
      }
      source = context.createMediaStreamSource(rawStream);
      destination = context.createMediaStreamDestination();
      destination.channelCount = 1;
      node = new AudioWorkletNode(context, PROCESSOR, {
        channelCount: 1, channelCountMode: 'explicit', outputChannelCount: [1],
      });
      node.onprocessorerror = () => {
        if (closed) return;
        source.disconnect();
        node.disconnect();
        source.connect(destination);
      };
      source.connect(node);
      node.connect(destination);
      return destination.stream;
    } catch {
      close();
      return rawStream; // Browser AEC stays active on the original track.
    } finally {
      clearTimeout(timeout);
    }
  }
  return { attach, close };
}
