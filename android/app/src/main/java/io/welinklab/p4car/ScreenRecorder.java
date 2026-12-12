package io.welinklab.p4car;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Environment;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

/** All codec, audio and muxer operations run on one worker, never on the control UI. */
final class ScreenRecorder {
    private static final String TAG = "ScreenRecorder";
    private static final int FPS = 30;
    private static final int AUDIO_RATE = 48_000;
    private static final int BLOCK_US = 20_000;
    private static final int BLOCK_BYTES = AUDIO_RATE / 50 * 2;

    private final Context context;
    private final ScreenRecordingService.Session session;
    private final MediaProjection projection;
    private final RecordingViewport viewport = new RecordingViewport();
    private final Track video = new Track();
    private final Track audio;
    private final byte[] pcm = new byte[BLOCK_BYTES];
    private RecordingAudio source;
    private Surface surface;
    private VirtualDisplay display;
    private MediaMuxer muxer;
    private boolean muxing;
    private boolean audioEndSent;
    private long startUs, videoOffsetUs, audioUs;
    private int width, height;

    ScreenRecorder(Context context, ScreenRecordingService.Session session, MediaProjection projection) {
        this.context = context;
        this.session = session;
        this.projection = projection;
        audio = session.mic || session.internal ? new Track() : null;
    }

    String record() throws IOException {
        try (RecordingFile output = new RecordingFile(context)) {
            String warning = "";
            try {
                checkSpace();
                muxer = output.open();
                prepareVideo();
                if (session.stopping) throw new IOException("录屏已取消。");
                Surface input = viewport.open(surface, session.size, session.controls, width, height);
                if (audio != null) prepareAudio();
                if (session.stopping) throw new IOException("录屏已取消。");
                startUs = nowUs();
                display = projection.createVirtualDisplay("P4Car", session.size.x, session.size.y, session.density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null);
                if (display == null) throw new IOException("无法获取屏幕画面，请重新授权。");
                encode();
            } catch (IOException | RuntimeException error) {
                if (!hasSamples()) throw error;
                Log.w(TAG, "Interrupted, finalizing available frames", error);
                warning = error instanceof IOException ? error.getMessage() + " " : "录屏意外中断，";
            } finally {
                session.onStop();
                if (display != null) release(display::release);
                release(viewport::close);
                if (source != null) release(source::close);
                if (surface != null) release(surface::release);
                if (video.codec != null) release(video.codec::release);
                if (audio != null && audio.codec != null) release(audio.codec::release);
            }
            if (!hasSamples()) throw new IOException("录制时间太短，未生成视频。");
            return warning + (warning.isEmpty() ? "视频已保存到 " : "已保存已有片段到 ") + output.publish();
        }
    }

    private void prepareVideo() throws IOException {
        int contentWidth = session.controls.width();
        int contentHeight = session.controls.height();
        String mime = MediaFormat.MIMETYPE_VIDEO_AVC;
        for (MediaCodecInfo encoder : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!encoder.isEncoder() || !Arrays.asList(encoder.getSupportedTypes()).contains(mime)) continue;
            MediaCodecInfo.VideoCapabilities caps = encoder.getCapabilitiesForType(mime).getVideoCapabilities();
            int alignW = Math.max(2, caps.getWidthAlignment());
            int alignH = Math.max(2, caps.getHeightAlignment());
            boolean software = Build.VERSION.SDK_INT >= 29 && encoder.isSoftwareOnly();
            int tried = 0;
            for (int limit : new int[]{2400, 1920, 1600, 1280, 960, 720}) {
                if (session.stopping) throw new IOException("录屏已取消。");
                if (software && limit > 1280) continue;
                double scale = Math.min(1.0, Math.min(1080.0 / contentWidth, (double) limit / contentHeight));
                width = (int) (contentWidth * scale) / alignW * alignW;
                height = (int) (contentHeight * scale) / alignH * alignH;
                if (height == tried || !caps.areSizeAndRateSupported(width, height, FPS)) continue;
                tried = height;
                MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, caps.getBitrateRange().clamp(width * height * 4));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L);
                if (Build.VERSION.SDK_INT >= 29) format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS);
                try {
                    video.codec = MediaCodec.createByCodecName(encoder.getName());
                    video.codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surface = video.codec.createInputSurface();
                    video.codec.start();
                    return;
                } catch (IOException | RuntimeException error) {
                    Log.w(TAG, "Cannot encode " + width + "x" + height + " using " + encoder.getName(), error);
                    if (surface != null) release(surface::release);
                    if (video.codec != null) release(video.codec::release);
                    surface = null;
                    video.codec = null;
                }
            }
        }
        throw new IOException("无法启动视频编码器，请关闭其他录屏应用后重试。");
    }

    private void prepareAudio() throws IOException {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 1);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
        try {
            audio.codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            audio.codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            audio.codec.start();
        } catch (IOException | RuntimeException error) {
            throw new IOException("无法启动音频编码器，请关闭录音选项后重试。", error);
        }
        source = new RecordingAudio(projection, session.mic, session.internal);
        source.start();
    }

    private void encode() throws IOException {
        long endUs = -1;
        long spaceCheckUs = startUs;
        boolean started = false;
        while (!video.ended || (audio != null && !audio.ended)) {
            long now = nowUs();
            if (session.stopping && endUs < 0) {
                endUs = now;
                display.release();
                display = null;
                if (!video.ended) video.codec.signalEndOfInputStream();
            }
            if (endUs >= 0 && now - endUs > 3_000_000) throw new IOException("结束录制超时。");
            if (endUs < 0 && !started && now - startUs > 8_000_000) {
                throw new IOException("未收到录屏数据，请检查共享窗口和录音权限。");
            }
            if (now - spaceCheckUs >= 3_000_000) {
                checkSpace();
                spaceCheckUs = now;
            }
            boolean progress = audio != null && feedAudio(now - startUs, endUs >= 0);
            progress |= drain(video);
            if (audio != null) progress |= drain(audio);
            // While the muxer waits for AAC format, the video codec is holding its first keyframe.
            if (!session.stopping && !video.ended && (muxing || video.index < 0)) viewport.drawIfReady(FPS);
            if (endUs < 0 && (video.ended || (audio != null && audio.ended))) {
                session.onStop();
            }
            if (!started && hasSamples()) {
                started = true;
                session.started();
            }
            if (!progress) LockSupport.parkNanos(5_000_000L);
        }
    }

    private boolean feedAudio(long elapsedUs, boolean stopping) throws IOException {
        if (audioEndSent || audio.ended || (!stopping && elapsedUs < audioUs + BLOCK_US)) return false;
        if (!stopping && elapsedUs - audioUs > 2_000_000) throw new IOException("录音处理超时。");
        int index = audio.codec.dequeueInputBuffer(0);
        if (index < 0) return false;
        int size = 0;
        if (!stopping && !session.stopping) {
            try {
                size = source.read(pcm);
            } catch (IOException error) {
                // Revocation can invalidate playback capture while a read is in flight.
                if (!session.stopping) throw error;
            }
        }
        if (size == 0) {
            audio.codec.queueInputBuffer(index, 0, 0, audioUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            audioEndSent = true;
        } else {
            ByteBuffer buffer = audio.codec.getInputBuffer(index);
            if (buffer == null || buffer.capacity() < pcm.length) throw new IOException("音频编码缓冲区不足。");
            buffer.clear();
            buffer.put(pcm, 0, size);
            audio.codec.queueInputBuffer(index, 0, size, audioUs, 0);
            audioUs += BLOCK_US;
        }
        return true;
    }

    private boolean drain(Track track) throws IOException {
        // Keep the first keyframe in the codec until both MP4 tracks can be added.
        if (track.ended || (!muxing && track.index >= 0)) return false;
        MediaCodec.BufferInfo info = track.info;
        int index = track.codec.dequeueOutputBuffer(info, 0);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (track.index >= 0) throw new IOException("录制格式发生变化。");
            track.index = muxer.addTrack(track.codec.getOutputFormat());
            if (video.index >= 0 && (audio == null || audio.index >= 0)) {
                muxer.start();
                muxing = true;
            }
            return true;
        }
        if (index < 0) return false;
        try {
            track.ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return true;
            ByteBuffer buffer = track.codec.getOutputBuffer(index);
            if (!muxing || buffer == null) throw new IOException("无法获取编码数据。");
            if (track == video) {
                if (track.lastUs < 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return true;
                    // Surface timestamps normally use CLOCK_MONOTONIC. Some codecs
                    // rebase them to zero, so align their first frame to the same clock.
                    long now = nowUs();
                    videoOffsetUs = Math.abs(info.presentationTimeUs - now) < 2_000_000
                            ? startUs : info.presentationTimeUs - (now - startUs);
                }
                info.presentationTimeUs -= videoOffsetUs;
            }
            info.presentationTimeUs = Math.max(track.lastUs + 1, info.presentationTimeUs);
            muxer.writeSampleData(track.index, buffer, info);
            track.lastUs = info.presentationTimeUs;
            return true;
        } finally {
            track.codec.releaseOutputBuffer(index, false);
        }
    }

    private boolean hasSamples() {
        return video.lastUs >= 0 && (audio == null || audio.lastUs >= 0);
    }

    private static long nowUs() { return System.nanoTime() / 1000; }

    private static void checkSpace() throws IOException {
        long bytes = Environment.getExternalStorageDirectory().getUsableSpace();
        if (bytes > 0 && bytes < 32L * 1024 * 1024) throw new IOException("手机可用空间不足。");
    }

    private static void release(Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) { Log.w(TAG, "Capture resource already closed", error); }
    }

    private static final class Track {
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaCodec codec;
        int index = -1;
        long lastUs = -1;
        boolean ended;
    }
}
