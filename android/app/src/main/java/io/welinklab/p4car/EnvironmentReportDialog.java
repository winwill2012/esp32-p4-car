package io.welinklab.p4car;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EnvironmentReportDialog {
    private static final int INK = 0xff173630;
    private static final int MUTED = 0xff4d6661;
    private static final Tone NEUTRAL = new Tone(INK, 0xffe5f4ee, 0xfff5f9f7, 0xffdce8e2);
    private static final Tone PEOPLE = new Tone(0xff693016, 0xfffbe1d0, 0xfffff8f2, 0xffeedbcd);
    private static final Tone OBJECTS = new Tone(0xff164b40, 0xffd9f1e9, 0xfff1faf7, 0xffd6eae3);

    private record Tone(int ink, int chip, int surface, int border) {}

    private final Context context;
    private final ControlDialog dialog;
    private final Map<String, Tone> names = new LinkedHashMap<>();
    private final Pattern mentions;

    static void show(View anchor, boolean fullscreen, EnvironmentReport report) {
        EnvironmentReportDialog result = new EnvironmentReportDialog(anchor.getContext(), report);
        result.dialog.show(anchor, fullscreen);
    }

    private EnvironmentReportDialog(Context context, EnvironmentReport report) {
        this.context = context;
        dialog = new ControlDialog(context, "环境探测", R.drawable.ic_environment);
        addNames(report.people(), PEOPLE);
        addNames(report.objects(), OBJECTS);
        List<String> terms = new ArrayList<>(names.keySet());
        terms.sort(Comparator.comparingInt(String::length).reversed());
        for (int i = 0; i < terms.size(); i++) terms.set(i, Pattern.quote(terms.get(i)));
        mentions = terms.isEmpty() ? null : Pattern.compile(String.join("|", terms));

        if (report.hasSections()) {
            if (!report.scene().isEmpty()) paragraph("场景概况", report.scene());
            findings("人物", "暂无人物描述。", report.people(), PEOPLE);
            findings("物品", "暂无物品描述。", report.objects(), OBJECTS);
            if (!report.path().isEmpty()) paragraph("通行与障碍", report.path());
        } else paragraph("环境描述", report.text());
    }

    private void addNames(List<EnvironmentReport.Finding> findings, Tone tone) {
        for (EnvironmentReport.Finding finding : findings) {
            if (finding.name().length() > 1) names.putIfAbsent(finding.name(), tone);
        }
    }

    private CharSequence highlight(String text) {
        if (mentions == null) return text;
        Matcher matches = mentions.matcher(text);
        if (!matches.find()) return text;
        SpannableString styled = new SpannableString(text);
        do {
            Tone tone = names.get(matches.group());
            int start = matches.start();
            int end = matches.end();
            styled.setSpan(new ForegroundColorSpan(tone.ink()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            styled.setSpan(new BackgroundColorSpan(tone.chip()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            styled.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } while (matches.find());
        return styled;
    }

    private void paragraph(String heading, String value) {
        LinearLayout card = card(heading, NEUTRAL);
        add(card, label(highlight(value), 15, INK, false), 7);
    }

    private void findings(String heading, String empty, List<EnvironmentReport.Finding> findings, Tone tone) {
        LinearLayout card = card(heading, tone);
        if (findings.isEmpty()) {
            add(card, label(empty, 15, MUTED, false), 7);
            return;
        }
        for (EnvironmentReport.Finding finding : findings) {
            if (!finding.name().isEmpty()) {
                TextView chip = label(finding.name(), 15, tone.ink(), true);
                chip.setPadding(dp(9), dp(3), dp(9), dp(3));
                chip.setBackground(shape(tone.chip(), 8, 0));
                LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(-2, -2);
                chipParams.topMargin = dp(9);
                card.addView(chip, chipParams);
            }
            if (!finding.detail().isEmpty()) {
                add(card, label(highlight(finding.detail()), 15, INK, false), 4);
            }
        }
    }

    private LinearLayout card(String title, Tone tone) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        card.setBackground(shape(tone.surface(), 14, tone.border()));
        TextView heading = label(title, 16, tone.ink(), true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(card, heading, 0);
        dialog.add(card, 10);
        return card;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private TextView label(CharSequence value, int size, int ink, boolean bold) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(ink);
        label.setLineSpacing(dp(2), 1f);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private GradientDrawable shape(int fill, int radius, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (border != 0) drawable.setStroke(dp(1), border);
        return drawable;
    }

    private int dp(int value) { return dialog.dp(value); }
}
