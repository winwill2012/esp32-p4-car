package io.welinklab.p4car;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Process;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/** The encoder owns the clock. Each read produces mono PCM16 LE, including silence during gaps. */
final class RecordingAudio implements AutoCloseable {
    private static final int RATE = 48_000;
    private static final int BLOCK = RATE / 50;
    private static final int BUFFER_FRAMES = BLOCK * 4;
    private static final AtomicReference<Playout> activePlayout = new AtomicReference<>();

    private final MediaProjection projection;
    private final boolean mic;
    private final Playout car;
    private final short[] samples = new short[BLOCK * 2];
    private final int[] mix = new int[BLOCK];
    private AudioRecord microphone;
    private AudioRecord playback;
    private AcousticEchoCanceler echoCanceler;
    private boolean started;
    private boolean closed;
    private int prefill = BLOCK;
    private float gain = 1;

    RecordingAudio(MediaProjection projection, boolean mic, boolean internal) {
        this.projection = projection;
        this.mic = mic;
        car = internal ? new Playout() : null;
    }

    void start() throws IOException {
        if (closed || started) throw new IOException("录音会话已结束或已启动");
        String source = "手机麦克风";
        try {
            if (mic) microphone = createInput(false);
            if (car != null && Build.VERSION.SDK_INT >= 29) {
                source = "手机内部声音";
                playback = createInput(true);
            }
            if (microphone != null) {
                source = "手机麦克风";
                if (car != null) enableEchoCancellation();
                startInput(microphone);
            }
            if (playback != null) {
                source = "手机内部声音";
                startInput(playback);
            }
            if (car != null && !activePlayout.compareAndSet(null, car)) {
                throw new IOException("已有录屏正在采集小车声音");
            }
            started = true;
        } catch (RuntimeException e) {
            throw new IOException("无法录制" + source + "，请检查录音权限或关闭该选项后重试", e);
        } finally {
            if (!started) close();
        }
    }

    // The activity obtains RECORD_AUDIO before starting the recording service.
    @SuppressLint("MissingPermission")
    private AudioRecord createInput(boolean media) {
        int mask = media ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        int channels = media ? 2 : 1;
        int min = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IllegalStateException("不支持 48 kHz 音频输入");
        AudioRecord.Builder builder = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(mask).setSampleRate(RATE).build())
                .setBufferSizeInBytes(Math.max(min, BUFFER_FRAMES * channels * Short.BYTES));
        if (!media) {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC);
        } else if (Build.VERSION.SDK_INT >= 29) {
            // Car audio comes directly from WebRTC, even on Android 8 and 9.
            builder.setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .excludeUid(Process.myUid()).build());
        } else {
            throw new UnsupportedOperationException("系统不支持采集其他应用声音");
        }
        return builder.build();
    }

    private static void startInput(AudioRecord input) {
        input.startRecording();
        if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("音频输入启动失败");
        }
    }

    private void enableEchoCancellation() {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(microphone.getAudioSessionId());
                if (echoCanceler != null && !echoCanceler.getEnabled()) echoCanceler.setEnabled(true);
            }
        } catch (RuntimeException ignored) {
            // Some devices expose AEC only on voice-call inputs. Keep the original mic signal.
        }
    }

    static void onPlayout(byte[] data, int sampleRate, int channels) {
        Playout target = activePlayout.get();
        if (target != null) target.offer(data, sampleRate, channels);
    }

    int read(byte[] dst) throws IOException {
        if (!started || closed) throw new IOException("录音未启动");
        // One block of slack absorbs the different delivery intervals of AudioRecord and WebRTC.
        int silence = Math.min(prefill, dst.length / 2);
        prefill -= silence;
        Arrays.fill(dst, 0, silence * 2, (byte) 0);
        for (int offset = silence * 2; offset + 1 < dst.length; ) {
            int count = Math.min(BLOCK, (dst.length - offset) / 2);
            Arrays.fill(mix, 0, count, 0);
            if (microphone != null) addInput(microphone, count, false);
            if (playback != null) addInput(playback, count, true);
            if (car != null) car.addTo(mix, count);
            // Leave quiet sources at unity. Limit peaks before converting back to PCM16,
            // then recover gradually so a loud transient doesn't pump the volume.
            int peak = Short.MAX_VALUE;
            for (int i = 0; i < count; i++) peak = Math.max(peak, Math.abs(mix[i]));
            gain = Math.min(gain + 0.05f, (float) Short.MAX_VALUE / peak);
            for (int i = 0; i < count; i++) {
                int value = Math.round(mix[i] * gain);
                dst[offset++] = (byte) value;
                dst[offset++] = (byte) (value >> 8);
            }
        }
        if ((dst.length & 1) != 0) dst[dst.length - 1] = 0;
        return dst.length;
    }

    private void addInput(AudioRecord input, int count, boolean stereo) throws IOException {
        int n;
        String source = stereo ? "手机内部声音" : "手机麦克风";
        try {
            n = input.read(samples, 0, stereo ? count * 2 : count, AudioRecord.READ_NON_BLOCKING);
        } catch (RuntimeException e) {
            throw new IOException("读取" + source + "失败", e);
        }
        if (n < 0) throw new IOException("读取" + source + "失败，错误码 " + n);
        if (stereo) {
            for (int i = 0; i < n / 2; i++) mix[i] += (samples[2 * i] + samples[2 * i + 1]) / 2;
        } else {
            for (int i = 0; i < n; i++) mix[i] += samples[i];
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (car != null) activePlayout.compareAndSet(car, null);
        try {
            if (echoCanceler != null) echoCanceler.release();
        } finally {
            try {
                if (microphone != null) microphone.release();
            } finally {
                if (playback != null) playback.release();
            }
        }
    }

    // Single WebRTC playback thread -> single encoder thread. Publish only complete packets.
    // If encoding stalls, drop packets instead of blocking audio playback or growing the queue.
    private static final class Playout {
        private final short[] ring = new short[BUFFER_FRAMES];
        private volatile long written;
        private volatile long consumed;

        void offer(byte[] data, int rate, int channels) {
            if (data == null || rate < 8000 || rate > 192000 || (channels != 1 && channels != 2)) return;
            int stride = channels * 2;
            int frames = data.length / stride;
            int count = (int) (((long) frames * RATE + rate / 2) / rate);
            long start = written;
            if (count <= 0 || start - consumed + count > ring.length) return;
            int dest = (int) (start % ring.length);
            for (int i = 0; i < count; i++) {
                int pos = i * rate;
                int frame = pos / RATE;
                int sample = mono(data, frame * stride, channels);
                if (rate != RATE && frame + 1 < frames) {
                    int next = mono(data, (frame + 1) * stride, channels);
                    sample += Math.round((next - sample) * ((pos % RATE) / (float) RATE));
                }
                ring[dest++] = (short) sample;
                if (dest == ring.length) dest = 0;
            }
            written = start + count;
        }

        void addTo(int[] mix, int count) {
            long start = consumed;
            int n = Math.min(count, (int) (written - start));
            int src = (int) (start % ring.length);
            for (int i = 0; i < n; i++) {
                mix[i] += ring[src++];
                if (src == ring.length) src = 0;
            }
            consumed = start + n;
        }

        private static int mono(byte[] data, int i, int channels) {
            int left = (data[i] & 255) | (data[i + 1] << 8);
            if (channels == 1) return left;
            int right = (data[i + 2] & 255) | (data[i + 3] << 8);
            return (left + right) / 2;
        }
    }
}
