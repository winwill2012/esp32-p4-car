package io.welinklab.p4car;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ResultReceiver;
import android.util.Log;
import android.view.WindowManager;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

public final class ScreenRecordingService extends Service {
    public static final int STARTED = 1;
    public static final int SAVED = 2;
    public static final int FAILED = 3;
    public static final int STOPPING = 4;

    private static final String CHANNEL = "screen-recording";
    private static final String STOP = "io.welinklab.p4car.STOP_RECORDING";
    private static final int NOTIFICATION = 101;

    // The activity and service share one process. Reserve the session before launching
    // the service so leaving the activity can cancel even a pending foreground start.
    private static final AtomicReference<Session> current = new AtomicReference<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Session active;
    private MediaProjection projection;

    @SuppressWarnings("deprecation") // Display.getRealSize() is needed before WindowMetrics.
    public static void start(Context context, Intent projectionData, Rect controls, boolean mic,
                             boolean internal, ResultReceiver receiver) {
        Session session = new Session(projectionData, controls, mic, internal, receiver);
        if (!current.compareAndSet(null, session)) {
            session.result(FAILED, "正在录制或保存上一段视频，请稍后重试。");
            return;
        }
        try {
            WindowManager wm = context.getSystemService(WindowManager.class);
            if (Build.VERSION.SDK_INT >= 30) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                session.size.set(bounds.width(), bounds.height());
            } else {
                wm.getDefaultDisplay().getRealSize(session.size);
            }
            if (controls.isEmpty() || !new Rect(0, 0, session.size.x, session.size.y).contains(controls)) {
                throw new IllegalArgumentException("Control view outside screen bounds");
            }
            session.density = context.getResources().getConfiguration().densityDpi;
            if (context.startForegroundService(new Intent(context, ScreenRecordingService.class)) == null) {
                throw new IllegalStateException("Recording service unavailable");
            }
        } catch (RuntimeException error) {
            current.compareAndSet(session, null);
            Log.e(CHANNEL, "Cannot launch recorder", error);
            session.result(FAILED, "无法启动录屏，请返回遥控页面重试。");
        }
    }

    public static void stop() {
        Session session = current.get();
        if (session != null) session.onStop();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            if (active == null) stopSelf(startId);
            else active.onStop();
            return START_NOT_STICKY;
        }
        if (active != null) return START_NOT_STICKY;
        active = current.get();
        if (active == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            showNotification(active.mic);
            if (active.stopping) {
                finish(FAILED, "录屏已取消。");
                return START_NOT_STICKY;
            }
            // A fresh consent token is consumed once, after foreground promotion.
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(Activity.RESULT_OK, active.consent);
            if (projection == null) throw new SecurityException("Missing projection");
            projection.registerCallback(active, main);
            new Thread(this::record, "P4-screen-recorder").start();
        } catch (RuntimeException error) {
            Log.e(CHANNEL, "Cannot start projection", error);
            finish(FAILED, "无法开始录屏，请检查权限并重新授权。");
        }
        return START_NOT_STICKY;
    }

    private void showNotification(boolean mic) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "遥控录屏", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, ScreenRecordingService.class).setAction(STOP);
        PendingIntent action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("正在录制遥控画面")
                .setContentText("结束后将保存到相册的 P4Car 目录")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(
                        this, android.R.drawable.ic_media_pause), "停止并保存", action).build());
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (Build.VERSION.SDK_INT >= 30 && mic) types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(NOTIFICATION, builder.build(), types);
        } else {
            startForeground(NOTIFICATION, builder.build());
        }
    }

    private void record() {
        try {
            String saved = new ScreenRecorder(this, active, projection).record();
            main.post(() -> finish(SAVED, saved));
        } catch (IOException | RuntimeException error) {
            Log.e(CHANNEL, "Recording failed", error);
            String message = error instanceof IOException && error.getMessage() != null
                    ? error.getMessage() : "录屏失败，请检查录屏权限和可用空间。";
            main.post(() -> finish(FAILED, message));
        }
    }

    private void finish(int code, String message) {
        Session session = active;
        if (projection != null) {
            try {
                projection.unregisterCallback(session);
                projection.stop();
            } catch (RuntimeException error) {
                Log.w(CHANNEL, "Projection already closed", error);
            }
            projection = null;
        }
        active = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        current.compareAndSet(session, null);
        session.result(code, message);
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (active != null) active.onStop();
    }

    @Override public void onDestroy() {
        if (active != null) active.onStop();
        super.onDestroy();
    }

    static final class Session extends MediaProjection.Callback {
        final Intent consent;
        final boolean mic, internal;
        final ResultReceiver receiver;
        final Point size = new Point();
        final Rect controls;
        int density;
        volatile boolean stopping;

        Session(Intent consent, Rect controls, boolean mic, boolean internal, ResultReceiver receiver) {
            this.consent = consent;
            this.controls = new Rect(controls);
            this.mic = mic;
            this.internal = internal;
            this.receiver = receiver;
        }

        @Override public void onCapturedContentResize(int width, int height) {
            // A different source would put the toolbar inside the selected area.
            if (width != size.x || height != size.y) onStop();
        }

        @Override public synchronized void onStop() {
            if (stopping) return;
            stopping = true;
            receiver.send(STOPPING, Bundle.EMPTY);
        }

        synchronized void started() {
            if (!stopping) receiver.send(STARTED, Bundle.EMPTY);
        }

        synchronized void result(int code, String message) {
            stopping = true;
            Bundle bundle = new Bundle();
            bundle.putString("message", message);
            receiver.send(code, bundle);
        }
    }
}
