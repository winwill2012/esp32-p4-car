package io.welinklab.p4car;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.Consumer;

final class SettingsView extends ScrollView {
    private static final int GREEN = 0xff086b56;
    private static final int BLUE = 0xff3469b0;
    private static final int MUTED = 0xff5b7071;
    private final LinearLayout list;
    private final TextView address;
    private final TextView controls;
    private final Switch direct;
    private final Switch recording;
    private final Switch microphone;
    private final Switch internal;

    SettingsView(Context context, SharedPreferences prefs, ServerProfile profile, boolean tilt,
                 Runnable editAddress, Runnable selectControls, Consumer<Boolean> changeDirect) {
        super(context);
        setBackgroundColor(0xfff3f7f7);
        setVerticalScrollBarEnabled(false);
        list = column();
        list.setPadding(dp(16), 0, dp(16), dp(20));
        addView(list, new ScrollView.LayoutParams(-1, -2));

        LinearLayout connection = group("连接与控制");
        address = link(connection, R.drawable.ic_server, GREEN, "服务器地址", editAddress);
        setProfile(profile);
        direct = toggle(connection, R.drawable.ic_route, BLUE, "仅 P2P 直连",
                "部分移动网络可能无法直连", profile != null && profile.directOnly, changeDirect);
        controls = link(connection, R.drawable.ic_drive, 0xff7451a5, "控制方式", selectControls);
        setTiltMode(tilt);

        LinearLayout video = group("视频录制");
        recording = toggle(video, R.drawable.ic_video, 0xffc23d4b, "录制模式",
                "竖屏同时显示手机和小车视角", prefs.getBoolean("recordMode", false),
                enabled -> prefs.edit().putBoolean("recordMode", enabled).apply());
        microphone = toggle(video, R.drawable.ic_mic, 0xffac620b, "手机麦克风",
                "录入环境声，同时暂停对讲", prefs.getBoolean("recordMic", false),
                enabled -> prefs.edit().putBoolean("recordMic", enabled).apply());
        internal = toggle(video, R.drawable.ic_sound, BLUE, "手机内部声音",
                Build.VERSION.SDK_INT >= 29 ? "车端声音和可录制的媒体音频" : "当前系统仅支持录制车端声音",
                prefs.getBoolean("recordInternal", false),
                enabled -> prefs.edit().putBoolean("recordInternal", enabled).apply());

        TextView info = text("在控制页点「开始录制」\n视频保存在相册的 P4Car 文件夹", 13, MUTED, false);
        info.setPadding(dp(10), dp(10), dp(10), 0);
        info.setLineSpacing(dp(2), 1);
        list.addView(info);
    }

    void setProfile(ServerProfile profile) {
        address.setText(profile == null ? "点击填写" : profile.ip);
        address.setTextColor(profile == null ? GREEN : MUTED);
    }

    void setTiltMode(boolean tilt) { controls.setText(tilt ? "陀螺仪" : "默认 · 双摇杆"); }
    boolean directOnly() { return direct.isChecked(); }
    boolean recordingMode() { return recording.isChecked(); }
    boolean recordMic() { return microphone.isChecked(); }
    boolean recordInternal() { return internal.isChecked(); }

    private LinearLayout group(String title) {
        TextView header = text(title, 14, GREEN, true);
        header.setPadding(dp(8), dp(list.getChildCount() == 0 ? 8 : 21), 0, dp(9));
        if (Build.VERSION.SDK_INT >= 28) header.setAccessibilityHeading(true);
        list.addView(header);
        LinearLayout card = column();
        card.setBackground(round(Color.WHITE, 18));
        card.setClipToOutline(true);
        list.addView(card, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private LinearLayout row(LinearLayout group, int icon, int color, String title, String subtitle) {
        if (group.getChildCount() > 0) {
            View divider = new View(getContext());
            divider.setBackgroundColor(0xffe4edeb);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, 1);
            params.leftMargin = dp(60);
            params.rightMargin = dp(14);
            group.addView(divider, params);
        }
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(subtitle == null ? 60 : 74));
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x18086b56), null, round(Color.WHITE, 0)));
        row.setFocusable(true);
        ImageView badge = new ImageView(getContext());
        badge.setImageResource(icon);
        badge.setColorFilter(color);
        badge.setBackground(round((color & 0x00ffffff) | 0x19000000, 11));
        badge.setPadding(dp(7), dp(7), dp(7), dp(7));
        badge.setScaleType(ImageView.ScaleType.FIT_CENTER);
        row.addView(badge, new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout labels = column();
        labels.setPadding(dp(12), 0, dp(6), 0);
        labels.addView(text(title, 16, 0xff152e2b, true));
        if (subtitle != null) {
            TextView hint = text(subtitle, 12, MUTED, false);
            hint.setPadding(0, dp(3), 0, 0);
            labels.addView(hint);
        }
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        group.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private TextView link(LinearLayout group, int icon, int color, String title, Runnable click) {
        LinearLayout row = row(group, icon, color, title, null);
        TextView value = text("", 14, MUTED, false);
        value.setSingleLine();
        value.setEllipsize(TextUtils.TruncateAt.END);
        value.setMaxWidth(dp(142));
        row.addView(value);
        ImageView arrow = new ImageView(getContext());
        arrow.setImageResource(R.drawable.ic_chevron_down);
        arrow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        arrow.setColorFilter(0xff889c99);
        arrow.setRotation(-90);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(18), dp(18));
        params.leftMargin = dp(5);
        row.addView(arrow, params);
        row.setOnClickListener(v -> click.run());
        return value;
    }

    private Switch toggle(LinearLayout group, int icon, int color, String title, String hint,
                          boolean checked, Consumer<Boolean> changed) {
        LinearLayout row = row(group, icon, color, title, hint);
        Switch toggle = new Switch(getContext());
        toggle.setChecked(checked);
        toggle.setContentDescription(title);
        toggle.setOnCheckedChangeListener((button, value) -> changed.accept(value));
        row.addView(toggle);
        row.setOnClickListener(v -> toggle.toggle());
        return toggle;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private TextView text(String title, int size, int color, boolean bold) {
        TextView text = new TextView(getContext());
        text.setText(title);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(getContext());
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
