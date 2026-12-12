package io.welinklab.p4car;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

final class NativeControlView extends FrameLayout {
    interface Actions {
        void fullscreen();
        void speaker();
        void microphone();
        void communication();
        void standard(boolean enabled);
        void orientation(boolean horizontal, boolean vertical);
        void steer(int position);
        void throttle(int position);
        void headlight();
        void environment();
        void help();
        void recenterTilt();
        void retry();
    }

    private static final int INK = 0xff15312d;
    private static final int MUTED = 0xff52686d;
    private static final int GREEN = 0xff086b56;
    private static final int LIGHT = 0xffe0efe9;
    private static final int VIDEO_BG = 0xff0a1919;

    private final NativeVideoView video;
    private final TextView headline;
    private final TextView status;
    private final LinearLayout waiting;
    private final ConnectionAnimation connectionAnimation;
    private final TextView placeholder;
    private final TextView resolution;
    private final FrameLayout panel;
    private final FrameLayout phonePanel;
    private final TextView cameraStatus;
    private final TextView carBadge;
    private final LinearLayout tools;
    private final TextView pictureButton;
    private final TextView headlightButton;
    private final TextView fullButton;
    private final TextView environmentButton;
    private final TextView helpButton;
    private final LinearLayout audio;
    private final TextView speakerButton;
    private final TextView microphoneButton;
    private final TextView communicationButton;
    private final Pad throttle;
    private final Pad steering;
    private final TiltPanel tiltPanel;
    private final Actions actions;
    private boolean fullscreen;
    private boolean recordingMode;
    private boolean recordingIconsOnly;
    private boolean recordingMicBusy;
    private boolean audioReady;
    private RtcClient.Connection connectionState = RtcClient.Connection.IDLE;
    private boolean hasFrame;
    private boolean standard;
    private boolean canSwitch = true;
    private boolean horizontal;
    private boolean vertical;
    private boolean sound;
    private boolean lightsReady;
    private boolean motorReady;
    private boolean steeringReady;
    private boolean tiltMode;
    private boolean tiltReady;
    private int tiltPosition;
    private boolean communicationEnded;
    private boolean probingEnvironment;
    private boolean helpPending;
    private RtcClient.Microphone mic;
    private String connectionMessage = "正在等待连接";
    private boolean compactTools;
    private int insetLeft, insetTop, insetRight, insetBottom;

    NativeControlView(Context context, Actions actions, boolean horizontal, boolean vertical) {
        super(context);
        this.actions = actions;
        this.horizontal = horizontal;
        this.vertical = vertical;
        headline = label(context.getString(R.string.car_view), 22, INK, true);
        status = label("正在等待连接", 13, MUTED, false);
        status.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        panel = new FrameLayout(context);
        panel.setClipToOutline(true);
        panel.setBackground(shape(VIDEO_BG, 18));
        resolution = label("", 12, Color.WHITE, true);
        video = new NativeVideoView(context, (width, height) -> {
            hasFrame = true;
            resolution.setText(width + "×" + height);
            updateVideoStatus();
        });
        video.setOrientation(horizontal, vertical);
        panel.addView(video, new FrameLayout.LayoutParams(-1, -1));
        waiting = new LinearLayout(context);
        waiting.setOrientation(LinearLayout.VERTICAL);
        waiting.setGravity(Gravity.CENTER);
        waiting.setBackgroundColor(VIDEO_BG);
        waiting.setOnClickListener(v -> actions.retry());
        connectionAnimation = new ConnectionAnimation(context);
        connectionAnimation.setVisibility(GONE);
        waiting.addView(connectionAnimation, new LinearLayout.LayoutParams(-1, dp(58)));
        placeholder = label("正在等待连接", 15, 0xffd2e9e3, true);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setOnClickListener(v -> actions.retry());
        waiting.addView(placeholder, new LinearLayout.LayoutParams(-1, -2));
        panel.addView(waiting, new FrameLayout.LayoutParams(-1, -1));
        resolution.setBackground(shape(0x99152e2c, 8));
        resolution.setPadding(dp(9), dp(4), dp(9), dp(4));
        FrameLayout.LayoutParams badge = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        badge.bottomMargin = dp(9);
        panel.addView(resolution, badge);
        resolution.setVisibility(GONE);
        carBadge = addCameraBadge(panel, context.getString(R.string.car_view));
        carBadge.setVisibility(GONE);

        phonePanel = new FrameLayout(context);
        phonePanel.setBackgroundColor(VIDEO_BG);
        phonePanel.setVisibility(GONE);
        cameraStatus = label("正在开启手机摄像头", 14, 0xffd2e9e3, true);
        cameraStatus.setGravity(Gravity.CENTER);
        cameraStatus.setPadding(dp(12), dp(12), dp(12), 0);
        cameraStatus.setBackgroundColor(VIDEO_BG);
        cameraStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        phonePanel.addView(cameraStatus, new FrameLayout.LayoutParams(-1, -1));
        addCameraBadge(phonePanel, "手机视角");

        tools = new LinearLayout(context);
        headlightButton = button("大灯", R.drawable.ic_headlight, true, actions::headlight);
        pictureButton = button("画面", R.drawable.ic_picture, true, this::showPictureMenu);
        fullButton = button("全屏", R.drawable.ic_fullscreen, true, actions::fullscreen);
        tools.addView(headlightButton, new LinearLayout.LayoutParams(-2, -1));
        LinearLayout.LayoutParams picture = new LinearLayout.LayoutParams(-2, -1);
        picture.leftMargin = dp(6);
        tools.addView(pictureButton, picture);
        LinearLayout.LayoutParams full = new LinearLayout.LayoutParams(-2, -1);
        full.leftMargin = dp(6);
        tools.addView(fullButton, full);
        environmentButton = button("环境探测", R.drawable.ic_environment, true, actions::environment);
        environmentButton.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        helpButton = button("请求帮助", R.drawable.ic_help, true, actions::help);
        helpButton.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        audio = new LinearLayout(context);
        speakerButton = button("开启声音", R.drawable.ic_sound, false, actions::speaker);
        microphoneButton = button("开启麦克风", R.drawable.ic_mic, false, actions::microphone);
        communicationButton = button("结束通讯", R.drawable.ic_disconnect, false, actions::communication);
        for (TextView control : new TextView[] {speakerButton, microphoneButton, communicationButton}) {
            control.setPadding(dp(7), 0, dp(7), 0);
        }
        audio.addView(speakerButton, new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout.LayoutParams micParams = new LinearLayout.LayoutParams(0, -1, 1.18f);
        micParams.leftMargin = dp(6);
        audio.addView(microphoneButton, micParams);
        LinearLayout.LayoutParams communicationParams = new LinearLayout.LayoutParams(0, -1, 1);
        communicationParams.leftMargin = dp(6);
        audio.addView(communicationButton, communicationParams);

        throttle = new Pad("前进 / 后退", "等待小车连接", true);
        steering = new Pad("转向", "等待转向连接", false);
        steering.joystick.setEnabled(false);
        tiltPanel = new TiltPanel();
        tiltPanel.setVisibility(GONE);
        addView(phonePanel);
        addView(panel);
        addView(headline);
        addView(status);
        addView(tools);
        addView(environmentButton);
        addView(helpButton);
        addView(audio);
        addView(throttle);
        addView(steering);
        addView(tiltPanel);
        setCommunicationEnded(false);
        lights(false, false, false);
        help(false, false);
        setAudio(false, false, RtcClient.Microphone.OFF);
        updateVideoStatus();
    }

    NativeVideoView video() { return video; }

    private TextView addCameraBadge(FrameLayout target, String name) {
        TextView badge = label(name, 11, Color.WHITE, true);
        badge.setGravity(Gravity.CENTER);
        badge.setSingleLine(true);
        badge.setEllipsize(TextUtils.TruncateAt.END);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        badge.setBackground(shape(0xb5102926, 7));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        params.setMarginStart(dp(8));
        params.topMargin = dp(7);
        target.addView(badge, params);
        return badge;
    }

    void attachPhonePreview(PhoneCameraPreview preview, Runnable retry) {
        phonePanel.addView(preview, 0, new FrameLayout.LayoutParams(-1, -1));
        cameraStatus.setOnClickListener(view -> retry.run());
        showCameraStatus(false, null);
    }

    void showCameraStatus(boolean ready, String error) {
        boolean retry = !ready && !TextUtils.isEmpty(error);
        cameraStatus.setVisibility(ready ? GONE : VISIBLE);
        cameraStatus.setClickable(retry);
        cameraStatus.setFocusable(retry);
        cameraStatus.setText(retry ? error + "\n轻点重试" : "正在开启手机摄像头");
    }

    void setRecordingMode(boolean enabled) {
        if (recordingMode == enabled) return;
        if (enabled && fullscreen) setFullscreen(false);
        releaseControls();
        recordingMode = enabled;
        panel.setBackground(shape(VIDEO_BG, enabled ? 0 : 18));
        phonePanel.setVisibility(enabled ? VISIBLE : GONE);
        carBadge.setVisibility(enabled ? VISIBLE : GONE);
        headline.setVisibility(enabled ? GONE : VISIBLE);
        status.setVisibility(enabled ? GONE : VISIBLE);
        fullButton.setVisibility(enabled ? GONE : VISIBLE);
        int padding = dp(enabled ? 4 : 10);
        for (TextView button : new TextView[]{headlightButton, pictureButton, environmentButton, helpButton}) {
            button.setPadding(padding, 0, padding, 0);
            button.setTextSize(enabled ? 12 : 13);
            button.setBackground(toolBackground(button.isSelected()));
        }
        connectionAnimation.getLayoutParams().height = dp(enabled ? 44 : 58);
        throttle.setFloating(enabled);
        steering.setFloating(enabled);
        tiltPanel.style(enabled);
        tiltPanel.title.setVisibility(enabled ? GONE : VISIBLE);
        if (!enabled) {
            headlightButton.getLayoutParams().width = pictureButton.getLayoutParams().width = LayoutParams.WRAP_CONTENT;
            video.getLayoutParams().width = LayoutParams.MATCH_PARENT;
        }
        updateActionLabels();
        updateCommunicationLabel();
        setAudio(audioReady, sound, mic);
        updateVideoStatus();
        requestLayout();
    }

    void connection(String message, RtcClient.Connection state) {
        connectionState = state;
        connectionMessage = message;
        updateStatusLabel();
        status.setTextColor(fullscreen ? Color.WHITE : isLive() ? GREEN : MUTED);
        if (!isLive()) {
            hasFrame = false;
            video.expectNextFrame();
        }
        updateThrottleAvailability();
        if (!isLive()) tiltReady = false;
        updateTiltPanel();
        updateVideoStatus();
    }

    private boolean isLive() { return connectionState == RtcClient.Connection.LIVE; }

    private void updateVideoStatus() {
        boolean showing = isLive() && hasFrame;
        boolean loading = !showing && connectionState != RtcClient.Connection.IDLE;
        placeholder.setText(isLive() ? "正在等待摄像头画面" : connectionMessage);
        waiting.setPadding(dp(14), 0, dp(14), 0);
        connectionAnimation.setVisibility(loading ? VISIBLE : GONE);
        waiting.setVisibility(showing ? GONE : VISIBLE);
        resolution.setVisibility(showing && !fullscreen && !recordingMode ? VISIBLE : GONE);
        updatePadVisibility();
        boolean canProbe = showing && !probingEnvironment;
        environmentButton.setEnabled(canProbe);
        environmentButton.setAlpha(canProbe || probingEnvironment ? 1f : .55f);
    }

    void setEnvironmentPending(boolean pending) {
        probingEnvironment = pending;
        updateActionLabels();
        environmentButton.setContentDescription(pending ? "正在分析摄像头照片" : "环境探测");
        updateVideoStatus();
    }

    void help(boolean ready, boolean pending) {
        helpPending = pending;
        updateActionLabels();
        helpButton.setContentDescription(pending ? "正在等待小车确认"
                : ready ? "请求帮助" : "当前小车暂不可请求帮助");
        helpButton.setEnabled(ready && !pending);
        helpButton.setAlpha(ready ? 1f : .55f);
    }

    private void updateActionLabels() {
        if (recordingMode && recordingIconsOnly) {
            setButtonPresentation(environmentButton, "");
            setButtonPresentation(helpButton, "");
            return;
        }
        setButtonPresentation(environmentButton, recordingMode ? (probingEnvironment ? "分析" : "探测")
                : probingEnvironment ? "探测中" : "环境探测");
        setButtonPresentation(helpButton, recordingMode ? (helpPending ? "发送" : "求助")
                : helpPending ? "发送中" : "请求帮助");
    }

    void steering(boolean enabled) {
        steeringReady = enabled;
        boolean touchEnabled = enabled && !tiltMode;
        if (!touchEnabled) steering.joystick.release();
        steering.joystick.setEnabled(touchEnabled);
        steering.hint.setText(enabled ? "左右拖动，松手回中" : "等待转向连接");
    }

    void setTiltMode(boolean enabled) {
        if (tiltMode == enabled) return;
        releaseControls();
        tiltMode = enabled;
        steering(steeringReady);
        updatePadVisibility();
        setTiltSteering(false, 0);
        requestLayout();
    }

    private void updatePadVisibility() {
        // Leave the retry message and its touch target clear while waiting for a frame.
        int visibility = recordingMode && !(isLive() && hasFrame) ? INVISIBLE : VISIBLE;
        throttle.setVisibility(visibility);
        steering.setVisibility(tiltMode ? GONE : visibility);
        tiltPanel.setVisibility(tiltMode ? visibility : GONE);
    }

    void setTiltSteering(boolean ready, int position) {
        tiltReady = ready;
        tiltPosition = position;
        updateTiltPanel();
    }

    private void updateTiltPanel() {
        boolean canSteer = tiltMode && tiltReady && isLive();
        String direction = tiltPosition < 0 ? "向左" : tiltPosition > 0 ? "向右" : "方向居中";
        tiltPanel.setDirection(canSteer ? direction : isLive() ? "等待方向就绪" : "等待小车连接",
                tiltMode && isLive());
    }

    void motor(boolean enabled) {
        if (motorReady == enabled) return;
        throttle.joystick.release();
        motorReady = enabled;
        updateThrottleAvailability();
    }

    private void updateThrottleAvailability() {
        boolean enabled = isLive() && (motorReady || lightsReady);
        if (!enabled) throttle.joystick.release();
        throttle.joystick.setEnabled(enabled);
        updateThrottleHint(0);
    }

    private void updateThrottleHint(int position) {
        String direction = position > 0 ? "前进" : "后退";
        if (!isLive()) {
            throttle.hint.setText("等待小车连接");
        } else if (motorReady) {
            throttle.hint.setText(position == 0 ? "松手停止" : direction + " " + Math.abs(position) + "%");
        } else if (lightsReady) throttle.hint.setText(position < 0 ? "倒车灯亮" : "后拉点亮倒车灯");
        else throttle.hint.setText("油门不可用");
    }

    void lights(boolean ready, boolean headlight, boolean pending) {
        boolean wasReady = lightsReady;
        lightsReady = ready;
        if (!ready && wasReady) throttle.joystick.release();
        updateThrottleAvailability();
        headlightButton.setEnabled(ready && !pending);
        headlightButton.setSelected(headlight);
        headlightButton.setAlpha(ready ? (pending ? .72f : 1f) : .55f);
        headlightButton.setContentDescription(pending ? "正在切换前大灯" : headlight ? "关闭前大灯" : "开启前大灯");
        int color = headlight ? 0xff593e05 : Color.WHITE;
        headlightButton.setTextColor(color);
        headlightButton.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        headlightButton.setBackground(toolBackground(headlight));
    }

    private RippleDrawable toolBackground(boolean selected) {
        return ripple(selected ? 0xfff5d48c : recordingMode ? 0xa6102926 : 0xd5263d39, 11);
    }

    void setRecordingMicBusy(boolean busy) {
        if (recordingMicBusy == busy) return;
        recordingMicBusy = busy;
        setAudio(audioReady, sound, mic);
    }

    void setAudio(boolean ready, boolean sound, RtcClient.Microphone mic) {
        audioReady = ready;
        this.sound = sound;
        this.mic = mic;
        styleAudio(speakerButton, ready, sound, sound ? "关闭声音" : "开启声音");
        boolean starting = mic == RtcClient.Microphone.STARTING;
        boolean active = mic == RtcClient.Microphone.ON;
        styleAudio(microphoneButton, ready && !recordingMicBusy, active && !recordingMicBusy,
                recordingMicBusy ? "录屏正在使用麦克风，暂时无法对讲"
                        : active ? "关闭麦克风" : starting ? "取消开启麦克风" : "开启麦克风");
        if (recordingMicBusy) setButtonLabel(microphoneButton, "录音中");
        else if (starting) setButtonLabel(microphoneButton, "开启中");
    }

    private void updateCommunicationLabel() {
        String label = communicationEnded ? "重新连接" : "结束通讯";
        communicationButton.setText(recordingMode ? (communicationEnded ? "重连" : "断开") : label);
        communicationButton.setContentDescription(label);
    }

    void setCommunicationEnded(boolean ended) {
        communicationEnded = ended;
        updateCommunicationLabel();
        communicationButton.setCompoundDrawablesWithIntrinsicBounds(ended ? R.drawable.ic_connect : R.drawable.ic_disconnect, 0, 0, 0);
        int color = ended ? GREEN : 0xff9a3939;
        communicationButton.setTextColor(color);
        communicationButton.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        communicationButton.setBackground(ripple(ended ? LIGHT : 0xfff8eae8, 12));
        waiting.setClickable(!ended);
        placeholder.setClickable(!ended);
        if (ended) {
            setAudio(false, false, RtcClient.Microphone.OFF);
            steering(false);
            motor(false);
            lights(false, false, false);
            connection("通讯已结束", RtcClient.Connection.IDLE);
        }
    }

    private void styleAudio(TextView button, boolean enabled, boolean active, String name) {
        button.setContentDescription(name);
        button.setSelected(active);
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : .55f);
        int color = fullscreen || active ? Color.WHITE : GREEN;
        button.setTextColor(color);
        button.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        button.setBackground(ripple(active ? GREEN : fullscreen ? 0xd5243c38 : LIGHT, 12));
        setButtonLabel(button, recordingMode ? (button == speakerButton ? "声音" : "对讲")
                : fullscreen ? (button == speakerButton ? "声音" : "麦克风") : name);
    }

    void quality(boolean standard, boolean usable) { this.standard = standard; canSwitch = usable; }

    void setFullscreen(boolean enabled) {
        if (recordingMode) return;
        releaseControls();
        fullscreen = enabled;
        headline.setVisibility(enabled ? GONE : VISIBLE);
        communicationButton.setVisibility(enabled ? GONE : VISIBLE);
        fullButton.setContentDescription(enabled ? "退出全屏" : "全屏");
        panel.setBackground(shape(VIDEO_BG, enabled ? 0 : 18));
        status.setTextColor(enabled ? Color.WHITE : isLive() ? GREEN : MUTED);
        status.setBackground(enabled ? shape(0x96203330, 9) : null);
        status.setPadding(enabled ? dp(9) : 0, 0, enabled ? dp(9) : 0, 0);
        throttle.style(enabled);
        steering.style(enabled);
        tiltPanel.style(enabled);
        LinearLayout.LayoutParams animationSize = (LinearLayout.LayoutParams) connectionAnimation.getLayoutParams();
        animationSize.height = dp(enabled ? 112 : 58);
        connectionAnimation.setLayoutParams(animationSize);
        updateStatusLabel();
        setAudio(audioReady, sound, mic);
        updateVideoStatus();
        requestLayout();
    }

    private void updateStatusLabel() {
        status.setContentDescription(connectionMessage);
        if (!fullscreen) status.setText(connectionMessage);
        else if (isLive()) status.setText("已连接");
        else status.setText(communicationEnded ? "已结束"
                : connectionState == RtcClient.Connection.IDLE ? "未连接" : "连接中");
    }

    void releaseControls() {
        throttle.joystick.release();
        steering.joystick.release();
    }

    void setFullscreenInsets(int left, int top, int right, int bottom) {
        if (left == insetLeft && top == insetTop && right == insetRight && bottom == insetBottom) return;
        insetLeft = left;
        insetTop = top;
        insetRight = right;
        insetBottom = bottom;
        if (fullscreen) requestLayout();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (width != oldWidth || height != oldHeight) releaseControls();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        // Size the video and controls before the children are measured during rotation.
        arrange(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec));
        super.onMeasure(widthSpec, heightSpec);
    }

    private void arrange(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (fullscreen) {
            arrangeFullscreen(width, height);
            return;
        }
        compactTools = false;
        if (recordingMode) {
            arrangeRecording(width, height);
            return;
        }
        int margin = dp(15);
        int content = width - margin * 2;
        int top = dp(47);
        int available = Math.max(dp(126), height - top - dp(210));
        int playerHeight = Math.min(content * 9 / 16, available);
        place(headline, content, dp(37), margin, dp(5));
        placeEnd(status, Math.max(dp(120), content / 2), dp(37), margin, dp(5));
        place(panel, content, playerHeight, margin, top);
        int videoToolsWidth = buttonWidth(headlightButton, "大灯") + buttonWidth(pictureButton, "画面")
                + buttonWidth(fullButton, "全屏") + dp(12);
        boolean showToolText = videoToolsWidth + dp(16) <= content;
        setButtonPresentation(headlightButton, showToolText ? "大灯" : "");
        setButtonPresentation(pictureButton, showToolText ? "画面" : "");
        setButtonPresentation(fullButton, showToolText ? "全屏" : "");
        placeEnd(tools, -2, dp(38), margin + dp(8), top + dp(8));
        place(environmentButton, buttonWidth(environmentButton, "环境探测"), dp(42),
                margin + dp(8), top + playerHeight - dp(50));
        placeEnd(helpButton, buttonWidth(helpButton, "请求帮助"), dp(42),
                margin + dp(8), top + playerHeight - dp(50));
        int padWidth = (content - dp(10)) / 2;
        int padHeight = Math.max(dp(100), Math.min(dp(204), height - top - playerHeight - dp(76)));
        int padTop = top + playerHeight + dp(10);
        place(throttle, padWidth, padHeight, margin, padTop);
        place(steering, padWidth, padHeight, margin + padWidth + dp(10), padTop);
        place(tiltPanel, padWidth, padHeight, margin + padWidth + dp(10), padTop);
        place(audio, content, dp(47), margin, padTop + padHeight + dp(10));
    }

    private void arrangeRecording(int width, int height) {
        int gap = Math.min(dp(6), height / 20);
        int audioHeight = Math.min(dp(46), height / 6);
        int carBottom = height - audioHeight - 2 * gap;
        int carHeight = Math.min(Math.round(width * 9f / 16), carBottom * 2 / 3);
        int carTop = carBottom - carHeight;
        place(phonePanel, width, carTop, 0, 0);
        place(panel, width, carHeight, 0, carTop);
        place(audio, Math.max(1, width - dp(20)), audioHeight, dp(10), carBottom + gap);
        // In a very short multi-window viewport, letterbox the feed instead of cropping it.
        FrameLayout.LayoutParams frame = (FrameLayout.LayoutParams) video.getLayoutParams();
        frame.width = Math.min(width, Math.round(carHeight * 16f / 9));
        frame.gravity = Gravity.CENTER;

        int edge = dp(8);
        int toolTop = carTop + gap;
        int toolHeight = Math.min(dp(40), carHeight / 4);
        int spacing = dp(6);
        int rowWidth = width - 2 * edge - 3 * spacing;
        FrameLayout.LayoutParams badge = (FrameLayout.LayoutParams) carBadge.getLayoutParams();
        int badgeWidth = (int) Math.ceil(carBadge.getPaint().measureText(carBadge.getText().toString()))
                + carBadge.getPaddingLeft() + carBadge.getPaddingRight();
        badge.width = Math.max(0, Math.min(badgeWidth, rowWidth - 4 * dp(44) - spacing));
        badge.height = Math.min(toolHeight, Math.max(dp(24),
                carBadge.getLineHeight() + carBadge.getPaddingTop() + carBadge.getPaddingBottom()));
        badge.topMargin = gap + (toolHeight - badge.height) / 2;
        carBadge.setVisibility(badge.width >= dp(40) ? VISIBLE : GONE);
        if (carBadge.getVisibility() == VISIBLE) rowWidth -= badge.width + spacing;
        int buttonRoom = Math.max(1, rowWidth / 4);
        int preferred = buttonWidth(headlightButton, "大灯");
        recordingIconsOnly = buttonRoom < preferred;
        int cell = Math.min(buttonRoom, recordingIconsOnly ? dp(44) : Math.max(dp(64), preferred));
        int step = cell + spacing;
        int left = width - edge - 4 * cell - 3 * spacing;
        setButtonPresentation(headlightButton, recordingIconsOnly ? "" : "大灯");
        setButtonPresentation(pictureButton, recordingIconsOnly ? "" : "画面");
        updateActionLabels();
        headlightButton.getLayoutParams().width = pictureButton.getLayoutParams().width = cell;
        place(tools, 2 * cell + spacing, toolHeight, left, toolTop);
        place(environmentButton, cell, toolHeight, left + 2 * step, toolTop);
        place(helpButton, cell, toolHeight, left + 3 * step, toolTop);

        int bottom = carBottom - edge;
        int room = Math.max(0, bottom - toolTop - toolHeight - gap);
        int throttleHeight = Math.min(dp(142), room);
        int steeringHeight = Math.min(dp(98), room);
        int tiltHeight = Math.min(dp(78), room);
        place(throttle, Math.min(dp(92), width / 4), throttleHeight, edge, bottom - throttleHeight);
        placeEnd(steering, Math.min(dp(158), width * 2 / 5), steeringHeight, edge, bottom - steeringHeight);
        placeEnd(tiltPanel, Math.min(dp(124), width * 2 / 5), tiltHeight, edge, bottom - tiltHeight);
    }

    private void arrangeFullscreen(int width, int height) {
        place(panel, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, 0, 0);
        int left = insetLeft + dp(12);
        int right = insetRight + dp(12);
        int top = insetTop + dp(7);
        int safeWidth = Math.max(1, width - left - right);
        int fullAudioWidth = 2 * Math.max(buttonWidth(speakerButton, "声音"), buttonWidth(microphoneButton, "麦克风")) + dp(6);
        int fullToolsWidth = buttonWidth(headlightButton, "大灯") + buttonWidth(pictureButton, "画面")
                + buttonWidth(fullButton, "退出全屏") + dp(12);
        compactTools = fullAudioWidth + 2 * (fullToolsWidth + dp(8)) > safeWidth;
        setButtonLabel(headlightButton, "大灯");
        setButtonLabel(pictureButton, "画面");
        setButtonLabel(fullButton, "退出全屏");
        setButtonLabel(speakerButton, "声音");
        setButtonLabel(microphoneButton, mic == RtcClient.Microphone.STARTING ? "开启中" : "麦克风");
        int audioWidth = compactTools ? Math.min(dp(104), safeWidth / 3) : fullAudioWidth;
        int sideWidth = Math.max(0, (safeWidth - audioWidth) / 2 - dp(8));
        int toolsWidth = Math.min(sideWidth, compactTools ? dp(146) : fullToolsWidth);
        placeEnd(tools, toolsWidth, dp(44), right, top);
        place(audio, audioWidth, dp(44), left + (safeWidth - audioWidth) / 2, top);
        int statusWidth = Math.min(sideWidth,
                (int) Math.ceil(status.getPaint().measureText(status.getText().toString()))
                        + status.getPaddingLeft() + status.getPaddingRight() + dp(1));
        place(status, statusWidth, dp(32), left, top + dp(6));

        int padBottom = height - insetBottom - dp(10);
        int halfWidth = Math.max(0, (safeWidth - dp(16)) / 2);
        int throttleWidth = Math.min(dp(134), halfWidth);
        int steeringWidth = Math.min(dp(224), halfWidth);
        int environmentWidth = buttonWidth(environmentButton, "环境探测");
        int helpWidth = buttonWidth(helpButton, "请求帮助");
        int actionGap = dp(8);
        int actionsWidth = environmentWidth + actionGap + helpWidth;
        int centerWidth = safeWidth - throttleWidth - steeringWidth;
        boolean fitBetweenPads = centerWidth >= actionsWidth + dp(10);
        int padRoom = Math.max(0, padBottom - top - dp(fitBetweenPads ? 48 : 100));
        int throttleHeight = Math.min(padRoom, Math.min(dp(212), dp(118) + padRoom / 3));
        int steeringHeight = Math.min(dp(168), padRoom);
        place(throttle, throttleWidth, throttleHeight, left, padBottom - throttleHeight);
        place(steering, steeringWidth, steeringHeight, width - right - steeringWidth, padBottom - steeringHeight);
        place(tiltPanel, steeringWidth, steeringHeight, width - right - steeringWidth, padBottom - steeringHeight);
        int actionsLeft = fitBetweenPads ? left + throttleWidth + (centerWidth - actionsWidth) / 2
                : left + (safeWidth - actionsWidth) / 2;
        int actionsTop = fitBetweenPads ? padBottom - dp(44) : top + dp(50);
        place(environmentButton, environmentWidth, dp(44), actionsLeft, actionsTop);
        place(helpButton, helpWidth, dp(44), actionsLeft + environmentWidth + actionGap, actionsTop);
    }

    private int buttonWidth(TextView button, String text) {
        int iconWidth = button.getCompoundDrawables()[0].getIntrinsicWidth();
        return Math.max(dp(48), button.getPaddingLeft() + iconWidth + dp(4) + button.getPaddingRight()
                + (int) Math.ceil(button.getPaint().measureText(text)) + dp(1));
    }

    private void setButtonLabel(TextView button, String text) {
        setButtonPresentation(button, fullscreen && compactTools ? "" : text);
    }

    private void setButtonPresentation(TextView button, String label) {
        if (!TextUtils.equals(button.getText(), label)) button.setText(label);
        int gap = label.isEmpty() ? 0 : dp(4);
        if (button.getCompoundDrawablePadding() != gap) button.setCompoundDrawablePadding(gap);
    }

    private void place(View view, int width, int height, int left, int top) {
        setBounds(view, width, height, Gravity.LEFT, left, 0, top);
    }

    private void placeEnd(View view, int width, int height, int right, int top) {
        setBounds(view, width, height, Gravity.RIGHT, 0, right, top);
    }

    private void setBounds(View view, int width, int height, int side, int left, int right, int top) {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
        params.width = width;
        params.height = height;
        params.gravity = Gravity.TOP | side;
        params.leftMargin = left;
        params.rightMargin = right;
        params.topMargin = top;
    }

    private void showPictureMenu() {
        ControlDialog controls = new ControlDialog(getContext(), "画面设置", R.drawable.ic_picture);
        controls.section("清晰度", 12);
        LinearLayout qualityRow = new LinearLayout(getContext());
        ControlDialog.Choice hd = controls.new Choice(0, 0, "高清", "1280 × 720", false);
        ControlDialog.Choice sd = controls.new Choice(0, 0, "标清", canSwitch ? "640 × 360" : "设备不支持", false);
        hd.check(!standard);
        sd.check(standard);
        hd.setOnClickListener(view -> {
            controls.dismiss();
            actions.standard(false);
        });
        sd.setOnClickListener(view -> {
            controls.dismiss();
            actions.standard(true);
        });
        sd.setEnabled(canSwitch);
        sd.setAlpha(canSwitch ? 1f : .55f);
        qualityRow.addView(hd, new LinearLayout.LayoutParams(0, -1, 1f));
        LinearLayout.LayoutParams sdParams = new LinearLayout.LayoutParams(0, -1, 1f);
        sdParams.leftMargin = controls.dp(8);
        qualityRow.addView(sd, sdParams);
        controls.add(qualityRow, 6);

        controls.section("画面方向", 12);
        ControlDialog.Choice flipX = controls.new Choice(R.drawable.ic_flip, 0, "水平翻转", "", true);
        ControlDialog.Choice flipY = controls.new Choice(R.drawable.ic_flip, 90, "垂直翻转", "", true);
        flipX.check(horizontal);
        flipY.check(vertical);
        flipX.setOnClickListener(view -> {
            horizontal = !horizontal;
            flipX.check(horizontal);
            video.setOrientation(horizontal, vertical);
            actions.orientation(horizontal, vertical);
        });
        flipY.setOnClickListener(view -> {
            vertical = !vertical;
            flipY.check(vertical);
            video.setOrientation(horizontal, vertical);
            actions.orientation(horizontal, vertical);
        });
        controls.add(flipX, 6);
        controls.add(flipY, 6);
        controls.show(pictureButton, fullscreen);
    }

    private TextView button(String name, int icon, boolean overlay, Runnable click) {
        int color = overlay ? Color.WHITE : GREEN;
        TextView button = label(name, 13, color, true);
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setContentDescription(name);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0);
        button.setCompoundDrawableTintList(ColorStateList.valueOf(color));
        button.setCompoundDrawablePadding(dp(4));
        button.setBackground(ripple(overlay ? 0xd5263d39 : LIGHT, 11));
        button.setOnClickListener(view -> click.run());
        button.setFocusable(true);
        return button;
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private GradientDrawable shape(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private RippleDrawable ripple(int fill, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x287abdaa), shape(fill, radius), null);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private final class TiltPanel extends LinearLayout {
        private final TextView title;
        private final TextView direction;
        private final TextView recenter;

        TiltPanel() {
            super(NativeControlView.this.getContext());
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(8), dp(6), dp(8), dp(6));
            title = label("倾斜手机转向", 14, INK, true);
            title.setGravity(Gravity.CENTER);
            direction = label("等待小车连接", 13, MUTED, false);
            direction.setGravity(Gravity.CENTER);
            recenter = button("方向回中", R.drawable.ic_recenter, false, actions::recenterTilt);
            addView(title, new LinearLayout.LayoutParams(-1, -2));
            addView(direction, new LinearLayout.LayoutParams(-1, 0, 1));
            addView(recenter, new LinearLayout.LayoutParams(-2, dp(42)));
            setDirection("等待小车连接", false);
            style(false);
        }

        void setDirection(String text, boolean canRecenter) {
            if (!TextUtils.equals(direction.getText(), text)) direction.setText(text);
            recenter.setEnabled(canRecenter);
            recenter.setAlpha(canRecenter ? 1f : .55f);
        }

        void style(boolean fullscreen) {
            setBackground(shape(recordingMode ? 0x95102926 : fullscreen ? 0xd51d3834 : Color.WHITE, 15));
            title.setTextColor(fullscreen ? Color.WHITE : INK);
            direction.setTextColor(fullscreen ? 0xffdaeee7 : MUTED);
            int color = fullscreen ? Color.WHITE : GREEN;
            recenter.setTextColor(color);
            recenter.setCompoundDrawableTintList(ColorStateList.valueOf(color));
            recenter.setBackground(ripple(fullscreen ? 0xd53b5c54 : LIGHT, 11));
        }
    }

    private final class Pad extends LinearLayout {
        final JoystickView joystick;
        final TextView title;
        final TextView hint;

        Pad(String name, String instruction, boolean vertical) {
            super(NativeControlView.this.getContext());
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(8), dp(8), dp(8), dp(8));
            title = label(name, 15, INK, true);
            hint = label(instruction, 11, MUTED, false);
            joystick = new JoystickView(getContext(), vertical, name, position -> {
                if (vertical) {
                    updateThrottleHint(position);
                    if ((position == 0 || isLive()) && (motorReady || lightsReady)) actions.throttle(position);
                } else if (!tiltMode) actions.steer(position);
            });
            addView(title, new LinearLayout.LayoutParams(-2, -2));
            addView(joystick, new LinearLayout.LayoutParams(-1, 0, 1));
            addView(hint, new LinearLayout.LayoutParams(-2, -2));
            style(false);
        }

        void setFloating(boolean enabled) {
            style(enabled);
            int padding = enabled ? 0 : dp(8);
            setPadding(padding, padding, padding, padding);
            title.setVisibility(enabled ? GONE : VISIBLE);
            hint.setVisibility(enabled ? GONE : VISIBLE);
        }

        void style(boolean fullscreen) {
            setBackground(fullscreen ? null : shape(Color.WHITE, 15));
            title.setTextColor(fullscreen ? Color.WHITE : INK);
            hint.setTextColor(fullscreen ? 0xffdcf1eb : MUTED);
            joystick.setTranslucent(fullscreen);
        }
    }
}
