package io.welinklab.p4car;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Chronometer;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/** The drive page owns the preview. A projection is requested only for an explicit recording. */
final class RecordingController extends LinearLayout {
    private static final int CAMERA = 40, AUDIO_STORAGE = 41, CAPTURE = 42;
    private static final int RED = 0xffbf3046;
    private enum State { IDLE, PERMISSIONS, CONSENT, WAIT_CAMERA, STARTING, RUNNING, SAVING }

    private final Activity activity;
    private final NativeControlView drive;
    private final SettingsView settings;
    private final TextView carSwitch;
    private final Runnable prepare;
    private final PhoneCameraPreview camera;
    private final TextView action;
    private final Chronometer timer;
    private State state = State.IDLE;
    private boolean onDrive, visible, cameraReady, cameraAsked, mic, internal, released;
    private Intent grant;
    private Rect captureBounds;

    RecordingController(Activity activity, NativeControlView drive, SettingsView settings,
                        TextView carSwitch, Runnable prepare) {
        super(activity);
        this.activity = activity;
        this.drive = drive;
        this.settings = settings;
        this.carSwitch = carSwitch;
        this.prepare = prepare;
        camera = new PhoneCameraPreview(activity, this::cameraChanged);
        drive.attachPhonePreview(camera, this::retryCamera);
        drive.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            // A changed window (e.g. split screen) invalidates the encoder's fixed crop.
            if ((state == State.RUNNING || state == State.STARTING)
                    && !driveBounds().equals(captureBounds)) stopIfBusy();
        });
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(8), 0, 0, 0);
        timer = new Chronometer(activity);
        timer.setTextSize(15);
        timer.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timer.setTextColor(RED);
        timer.setPadding(0, 0, dp(10), 0);
        addView(timer);
        action = new TextView(activity);
        action.setGravity(Gravity.CENTER);
        action.setTextSize(14);
        action.setSingleLine();
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        action.setTextColor(Color.WHITE);
        action.setPadding(dp(14), 0, dp(14), 0);
        action.setCompoundDrawablePadding(dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(RED);
        bg.setCornerRadius(dp(22));
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44ffffff), bg, null));
        action.setOnClickListener(v -> toggle());
        addView(action, new LayoutParams(-2, dp(44)));
    }

    void updatePage(boolean onDrive, boolean resumed) {
        this.onDrive = onDrive;
        boolean enabled = settings.recordingMode();
        visible = onDrive && resumed && enabled;
        drive.setRecordingMode(enabled);
        if (!visible) {
            // System permission dialogs pause the activity before returning their result.
            if (!onDrive || !enabled || state == State.STARTING || state == State.RUNNING) stopIfBusy();
            camera.setActive(false);
        } else if (granted(Manifest.permission.CAMERA)) {
            camera.setActive(true);
            advance();
        } else {
            if (state == State.WAIT_CAMERA) reset("需要相机权限才能录制手机画面。");
            drive.showCameraStatus(false, "需要相机权限");
            if (!cameraAsked) requestCamera();
        }
        render();
    }

    private void requestCamera() {
        cameraAsked = true;
        activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
    }

    private void retryCamera() {
        if (!visible) return;
        if (granted(Manifest.permission.CAMERA)) {
            camera.setActive(false);
            camera.setActive(true);
        } else if (activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            requestCamera();
        } else {
            permissionHelp("请允许相机权限，才能显示手机画面。");
        }
    }

    private void cameraChanged(boolean ready, String error) {
        if (released) return;
        cameraReady = ready;
        drive.showCameraStatus(ready, error);
        if (error != null) {
            if (state == State.WAIT_CAMERA) reset(error);
            else if (state == State.RUNNING || state == State.STARTING) stopIfBusy();
        } else if (ready) advance();
        render();
    }

    private void toggle() {
        if (stopIfBusy() || !visible || !cameraReady) return;
        prepare.run();
        mic = settings.recordMic();
        internal = settings.recordInternal();
        state = State.PERMISSIONS;
        render();
        ArrayList<String> needed = new ArrayList<>();
        if (needsAudioPermission() && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (needsStoragePermission()) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if (!needed.isEmpty()) activity.requestPermissions(needed.toArray(new String[0]), AUDIO_STORAGE);
        else requestConsent();
    }

    private boolean needsAudioPermission() {
        return mic || (internal && Build.VERSION.SDK_INT >= 29);
    }

    private boolean needsStoragePermission() {
        return Build.VERSION.SDK_INT < 29 && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE);
    }

    private boolean granted(String permission) {
        return activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(int code) {
        if (released) return;
        if (code == CAMERA) {
            if (granted(Manifest.permission.CAMERA)) camera.setActive(visible);
            else drive.showCameraStatus(false, "需要相机权限");
        } else if (code == AUDIO_STORAGE && state == State.PERMISSIONS) {
            if ((needsAudioPermission() && !granted(Manifest.permission.RECORD_AUDIO)) || needsStoragePermission()) {
                reset(null);
                permissionHelp(needsStoragePermission() ? "允许存储权限后才能保存视频。"
                        : "录制所选声音需要录音权限。也可以在「设置」关闭两个声音选项，录制无声视频。");
            } else requestConsent();
        }
    }

    private void permissionHelp(String message) {
        new AlertDialog.Builder(activity).setTitle("录制权限").setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("打开系统设置", (dialog, which) -> activity.startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName()))))
                .show();
    }

    private void requestConsent() {
        state = State.CONSENT;
        try {
            MediaProjectionManager manager = activity.getSystemService(MediaProjectionManager.class);
            // The single-app picker can launch a second controller and interrupt the live session.
            Intent consent = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            activity.startActivityForResult(consent, CAPTURE);
        } catch (RuntimeException e) {
            reset("系统无法启动录屏，请检查设备的录屏设置。");
        }
    }

    void projectionResult(int code, int result, Intent data) {
        if (released || code != CAPTURE || state != State.CONSENT) return;
        if (result != Activity.RESULT_OK || data == null) {
            reset(Build.VERSION.SDK_INT >= 34 ? "未开始录制。请在授权时选择「整个屏幕」。" : "已取消录制");
            return;
        }
        grant = data;
        state = State.WAIT_CAMERA;
        advance();
    }

    private Rect driveBounds() {
        int[] location = new int[2];
        drive.getLocationOnScreen(location);
        return new Rect(location[0], location[1], location[0] + drive.getWidth(), location[1] + drive.getHeight());
    }

    // Android can deliver the projection token before onResume. Wait for a fresh local frame.
    private void advance() {
        if (!visible || !cameraReady || state != State.WAIT_CAMERA) return;
        captureBounds = driveBounds();
        state = State.STARTING;
        ScreenRecordingService.start(activity, grant, captureBounds, mic, internal, new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override protected void onReceiveResult(int result, Bundle data) {
                if (released) return;
                if (result == ScreenRecordingService.STARTED) {
                    if (state != State.STARTING) return;
                    state = State.RUNNING;
                    timer.setBase(SystemClock.elapsedRealtime());
                    timer.start();
                } else if (result == ScreenRecordingService.STOPPING) {
                    state = State.SAVING;
                    timer.stop();
                } else {
                    reset(data.getString("message"));
                    return;
                }
                render();
            }
        });
        grant = null;
        render();
    }

    boolean stopIfBusy() {
        if (state == State.IDLE) return false;
        if (state == State.RUNNING || state == State.STARTING) {
            state = State.SAVING;
            timer.stop();
            ScreenRecordingService.stop();
            render();
        } else if (state != State.SAVING) reset(null);
        return true;
    }

    private void reset(String message) {
        grant = null;
        captureBounds = null;
        state = State.IDLE;
        timer.stop();
        render();
        if (message != null) Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }

    boolean usesMic() { return mic && state != State.IDLE; }

    private void render() {
        boolean enabled = onDrive && settings.recordingMode();
        boolean running = state == State.RUNNING;
        boolean idle = state == State.IDLE;
        drive.setRecordingMicBusy(usesMic());
        setVisibility(enabled ? VISIBLE : GONE);
        carSwitch.setVisibility(onDrive && (!enabled || idle) ? VISIBLE : GONE);
        carSwitch.setText(enabled ? "" : "切换小车");
        if (!enabled) return;
        timer.setVisibility(running ? VISIBLE : GONE);
        action.setEnabled(running || (idle && cameraReady));
        action.setAlpha(action.isEnabled() ? 1f : .55f);
        action.setText(running ? "停止录制" : idle ? "开始录制" : state == State.SAVING ? "保存中" : "准备中");
        GradientDrawable marker = new GradientDrawable();
        marker.setColor(Color.WHITE);
        marker.setCornerRadius(dp(running ? 2 : 6));
        marker.setBounds(0, 0, dp(12), dp(12));
        action.setCompoundDrawables(marker, null, null, null);
    }

    void release() {
        stopIfBusy();
        released = true;
        camera.release();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
