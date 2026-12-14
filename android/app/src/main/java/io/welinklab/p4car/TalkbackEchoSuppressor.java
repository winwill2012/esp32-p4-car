package io.welinklab.p4car;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The phone's AEC has a reference for its own speaker, but not for the car's.
 * Match delayed copies of recently transmitted speech before WebRTC encodes
 * them again. Works on the capture thread, without delaying or queuing audio.
 */
final class TalkbackEchoSuppressor {
    // Only the correlation analysis runs at 4 kHz. Keep the original PCM rate.
    private static final int BLOCK = 40;             // 10 ms
    private static final int WINDOW = 8 * BLOCK;
    private static final int MIN_DELAY = 8 * BLOCK;
    private static final int MAX_DELAY = 130 * BLOCK;
    private static final int RING = 8192;            // > MAX_DELAY + WINDOW
    private static final float MIN_POWER = 16 * 16;
    private final float[] mic = new float[WINDOW];
    // Mirrored ring keeps every candidate window contiguous, even across wrap.
    private final float[] sent = new float[RING * 2];
    private int write, frames, delay, confidence, rate, toneFrames;
    private float previous, toneCoefficient, gain = 1;

    void reset() {
        Arrays.fill(mic, 0);
        Arrays.fill(sent, 0);
        write = frames = delay = confidence = rate = toneFrames = 0;
        previous = toneCoefficient = 0;
        gain = 1;
    }

    // Mono signed PCM16 little-endian, exactly one WebRTC callback. Absolute
    // access preserves the JNI buffer's position, byte order and limit.
    void process(ByteBuffer pcm, int sampleRate, int bytes) {
        if (sampleRate < 8000 || sampleRate > 96000 || bytes != 2 * (sampleRate / 100)
                || pcm.limit() < bytes || pcm.isReadOnly()) return;
        if (sampleRate != rate) {
            reset();
            rate = sampleRate;
        }
        int samples = bytes / 2;
        System.arraycopy(mic, BLOCK, mic, 0, WINDOW - BLOCK);
        int n = 0;
        float power = 0;
        for (int i = 0; i < BLOCK; i++) {
            int start = n, end = (i + 1) * samples / BLOCK;
            int sum = 0;
            while (n < end) sum += read(pcm, n++);
            float average = (float) sum / (end - start);
            float value = average - 0.8f * previous;
            previous = average;
            mic[WINDOW - BLOCK + i] = value;
            power += value * value;
        }

        float target = sustainedTone(pcm, samples) ? 0.015f
                : power > BLOCK * MIN_POWER ? feedbackGain(power) : 1;
        if (target == 1 && confidence > 0) confidence--;
        if (target != 1 || gain != 1) {
            int ramp = samples / 5;
            for (int i = 0; i < samples; i++) {
                float scale = i < ramp ? gain + (target - gain) * (i + 1) / ramp : target;
                int v = Math.round(read(pcm, i) * scale);
                pcm.put(2 * i, (byte) v);
                pcm.put(2 * i + 1, (byte) (v >> 8));
            }
        }
        gain = target;
        for (int i = 0; i < BLOCK; i++) {
            float v = mic[WINDOW - BLOCK + i] * gain;
            sent[write] = sent[write + RING] = v;
            write = (write + 1) & (RING - 1);
        }
        frames++;
    }

    private static int read(ByteBuffer b, int i) {
        return (b.get(2 * i) & 255) | (b.get(2 * i + 1) << 8);
    }

    // Feedback can also settle into a loud single tone. A sinusoid satisfies
    // x[n-1] + x[n+1] = 2*cos(w)*x[n]. Require a stable frequency and a very
    // small prediction error for 60 ms before reducing it, even above 2 kHz.
    private boolean sustainedTone(ByteBuffer pcm, int samples) {
        int step = Math.max(1, (rate + 6000) / 12000);
        float xx = 0, xy = 0, yy = 0;
        int left = read(pcm, 0), x = read(pcm, step);
        for (int i = step * 2; i < samples; i += step) {
            int right = read(pcm, i);
            float y = left + right;
            xx += x * (float) x;
            xy += x * y;
            yy += y * y;
            left = x;
            x = right;
        }
        float c = xy / Math.max(1, xx);
        if (xx < 500f * 500 * (samples / step) || Math.abs(c) > 1.90f || yy - c * xy > 0.0035f * xx) {
            toneFrames = 0;
        } else {
            toneFrames = Math.abs(c - toneCoefficient) < 0.06f ? toneFrames + 1 : 1;
        }
        toneCoefficient = c;
        return toneFrames >= 6;
    }

    private float feedbackGain(float power) {
        if (frames < MIN_DELAY / BLOCK) return 1;
        int max = frames < MAX_DELAY / BLOCK ? frames * BLOCK : MAX_DELAY;
        // Follow small clock drift locally. Search the full delay range only
        // when unlocked, using one quarter of the samples for the coarse pass.
        int candidate = confidence > 0 ? bestLag(Math.max(MIN_DELAY, delay - 6),
                Math.min(max, delay + 6), 1, 0, 0.22f) : 0;
        boolean directCopy = false;
        if (candidate == 0 && (frames & 1) == 0) {
            int coarse = bestLag(MIN_DELAY, max, 4, WINDOW / 2, 0.24f);
            if (coarse != 0) {
                int start = Math.max(MIN_DELAY, coarse - 2), end = Math.min(max, coarse + 2);
                // A near-identical repeat needs only 40 ms of evidence. For
                // filtered or reverberant speech, verify the complete 80 ms.
                candidate = bestLag(start, end, 1, WINDOW / 2, 0.90f);
                directCopy = candidate != 0;
                if (!directCopy) candidate = bestLag(start, end, 1, 0, 0.46f);
            }
        }
        if (candidate == 0) return 1;

        int ref = write + RING - candidate + BLOCK - WINDOW;
        boolean tracking = confidence > 0 && Math.abs(candidate - delay) <= 6;
        if (!tracking && !matchingEnvelope(ref, directCopy ? WINDOW / 2 : 0)) return 1;
        float dot = 0, energy = 0;
        for (int i = WINDOW - BLOCK; i < WINDOW; i++) {
            float x = sent[ref + i];
            dot += x * mic[i];
            energy += x * x;
        }
        // The last 10 ms must also match. A new voice over the echo must not
        // be silenced just because the previous 70 ms matched very well.
        if (energy < BLOCK * MIN_POWER || power > 2.25f * energy || dot * dot < 0.15f * power * energy) return 1;
        delay = candidate;
        confidence = tracking ? Math.min(confidence + 4, 20) : 3;
        return tracking ? 0.035f : 0.35f;
    }

    // Similar vowels can produce a large correlation at an unrelated delay.
    // To acquire a path, require consistent polarity and a similar pattern of
    // speech energy across multiple blocks, not just a shared pitch.
    private boolean matchingEnvelope(int ref, int start) {
        float micEnergy = 0, sentEnergy = 0, similarity = 0;
        int matches = 0;
        for (int i = start; i < WINDOW; i += BLOCK) {
            float a = 0, b = 0, dot = 0;
            for (int j = i; j < i + BLOCK; j++) {
                float x = mic[j], y = sent[ref + j];
                a += x * x;
                b += y * y;
                dot += x * y;
            }
            micEnergy += a;
            sentEnergy += b;
            similarity += (float) Math.sqrt(a * b);
            if (a > BLOCK * MIN_POWER && dot * dot > 0.20f * a * b) matches += dot > 0 ? 1 : -1;
        }
        return Math.abs(matches) >= 3 && similarity * similarity > 0.975f * micEnergy * sentEnergy;
    }

    // Compare squared normalized correlation so an inverted speaker also matches.
    private int bestLag(int from, int to, int step, int start, float minimum) {
        float power = 0;
        for (int i = start; i < WINDOW; i += step) power += mic[i] * mic[i];
        int best = 0;
        float score = power * minimum;
        for (int lag = from; lag <= to; lag++) {
            int ref = write + RING - lag + BLOCK - WINDOW;
            float dot = 0, energy = 0;
            for (int i = start; i < WINDOW; i += step) {
                float x = sent[ref + i];
                dot += x * mic[i];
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
