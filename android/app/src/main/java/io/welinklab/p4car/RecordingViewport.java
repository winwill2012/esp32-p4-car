package io.welinklab.p4car;

import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import org.webrtc.EglBase;
import org.webrtc.GlRectDrawer;
import org.webrtc.GlUtil;

import java.util.concurrent.atomic.AtomicBoolean;

/** Samples the drive area of the display directly into the encoder, without CPU pixel copies. */
final class RecordingViewport implements AutoCloseable {
    private final AtomicBoolean available = new AtomicBoolean();
    private final float[] crop = new float[16];
    private final float[] transform = new float[16];
    private final float[] sampling = new float[16];
    private final GlRectDrawer drawer = new GlRectDrawer();
    private EglBase egl;
    private SurfaceTexture screen;
    private Surface input;
    private int texture;
    private int width, height;
    private long nextFrameNs;

    // All GL work and cleanup run on the recorder thread, alongside codec draining.
    Surface open(Surface encoder, Point display, Rect area, int width, int height) {
        this.width = width;
        this.height = height;
        egl = EglBase.create(null, EglBase.CONFIG_RECORDABLE);
        egl.createSurface(encoder);
        egl.makeCurrent();
        texture = GlUtil.generateTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
        screen = new SurfaceTexture(texture);
        screen.setDefaultBufferSize(display.x, display.y);
        screen.setOnFrameAvailableListener(ignored -> available.set(true), new Handler(Looper.getMainLooper()));
        input = new Surface(screen);

        // Android measures from the top. The GL quad starts at bottom left, before
        // the producer-specific SurfaceTexture transform is applied.
        Matrix.setIdentityM(crop, 0);
        Matrix.translateM(crop, 0, (float) area.left / display.x,
                (float) (display.y - area.bottom) / display.y, 0);
        Matrix.scaleM(crop, 0, (float) area.width() / display.x, (float) area.height() / display.y, 1);
        return input;
    }

    void drawIfReady(int fps) {
        long now = System.nanoTime();
        if (now < nextFrameNs || !available.getAndSet(false)) return;
        // Serialize the texture update with WebRTC's EGL swaps on affected GL drivers.
        synchronized (EglBase.lock) {
            screen.updateTexImage();
        }
        screen.getTransformMatrix(transform);
        Matrix.multiplyMM(sampling, 0, transform, 0, crop, 0);
        drawer.drawOes(texture, sampling, width, height, 0, 0, width, height);
        egl.swapBuffers(now);
        long interval = 1_000_000_000L / fps;
        nextFrameNs = Math.max(nextFrameNs + interval, now + interval / 2);
    }

    @Override public void close() {
        if (egl == null) return;
        try {
            if (input != null) input.release();
            if (screen != null) {
                screen.setOnFrameAvailableListener(null);
                screen.release();
            }
            drawer.release();
            if (texture != 0) GLES20.glDeleteTextures(1, new int[]{texture}, 0);
        } finally {
            egl.release();
            egl = null;
        }
    }
}
