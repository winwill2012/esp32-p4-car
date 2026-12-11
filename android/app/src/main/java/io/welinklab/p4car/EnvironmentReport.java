package io.welinklab.p4car;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

record EnvironmentReport(String text, String scene, List<Finding> people, List<Finding> objects, String path) {
    private static final int MAX_FINDINGS = 20;

    record Finding(String name, String detail) {}

    static EnvironmentReport from(JSONObject payload) {
        String text = text(payload, "text");
        JSONObject report = payload.optJSONObject("report");
        if (report == null) return new EnvironmentReport(text, "", Collections.emptyList(),
                Collections.emptyList(), "");
        return new EnvironmentReport(text, text(report, "scene"), findings(report.optJSONArray("people")),
                findings(report.optJSONArray("objects")), text(report, "path"));
    }

    boolean hasSections() {
        return !scene.isEmpty() || !people.isEmpty() || !objects.isEmpty() || !path.isEmpty();
    }

    private static List<Finding> findings(JSONArray array) {
        if (array == null) return Collections.emptyList();
        List<Finding> findings = new ArrayList<>();
        for (int i = 0; i < array.length() && findings.size() < MAX_FINDINGS; i++) {
            JSONObject row = array.optJSONObject(i);
            if (row == null) continue;
            String name = text(row, "name");
            String detail = text(row, "detail");
            if (!name.isEmpty() || !detail.isEmpty()) findings.add(new Finding(name, detail));
        }
        return findings;
    }

    private static String text(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? ((String) value).trim() : "";
    }
}
