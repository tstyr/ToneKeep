package jp.tonekeep.app;

import android.content.Context;
import android.content.SharedPreferences;
import jp.tonekeep.app.studio.model.StudioSettings;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class StudioProjectStore {
    record Project(String id, String uri, String title, StudioSettings settings, long updated) { }
    record Preset(String id, String name, StudioSettings settings, boolean favorite, long used) { }
    private final SharedPreferences projects, presets;

    StudioProjectStore(Context context) {
        projects = context.getSharedPreferences("studio-projects", Context.MODE_PRIVATE);
        presets = context.getSharedPreferences("studio-presets", Context.MODE_PRIVATE);
    }

    Project project(String id) {
        String value = projects.getString(id, null);
        if (value == null) return null;
        try {
            JSONObject json = new JSONObject(value);
            return new Project(id, json.getString("uri"), json.getString("title"),
                    StudioSettings.fromJson(json.getJSONObject("settings")), json.optLong("updated"));
        } catch (Exception invalid) { return null; }
    }

    List<Project> projects() {
        var result = new ArrayList<Project>();
        for (String id : projects.getAll().keySet()) {
            Project project = project(id);
            if (project != null) result.add(project);
        }
        result.sort(Comparator.comparingLong(Project::updated).reversed());
        return result;
    }

    Project open(String uri, String title) throws JSONException {
        for (Project project : projects()) if (project.uri.equals(uri)) return project;
        return save(new Project(UUID.randomUUID().toString(), uri, title, StudioSettings.DEFAULT, 0));
    }

    Project save(Project project) throws JSONException {
        Project next = new Project(project.id, project.uri, project.title, project.settings, System.currentTimeMillis());
        var json = new JSONObject().put("uri", next.uri).put("title", next.title)
                .put("settings", next.settings.toJson()).put("updated", next.updated);
        projects.edit().putString(next.id, json.toString()).apply();
        return next;
    }

    void delete(Project project) { projects.edit().remove(project.id).apply(); }

    Project duplicate(Project project, String name) throws JSONException {
        return save(new Project(UUID.randomUUID().toString(), project.uri, name, project.settings, 0));
    }

    List<Preset> presets() {
        var list = new ArrayList<Preset>();
        for (Map.Entry<String, ?> entry : presets.getAll().entrySet()) {
            try {
                JSONObject json = new JSONObject((String) entry.getValue());
                list.add(new Preset(entry.getKey(), json.getString("name"), StudioSettings.fromJson(json.getJSONObject("settings")),
                        json.optBoolean("favorite"), json.optLong("used")));
            } catch (Exception ignored) { /* Skip a damaged record without discarding other presets. */ }
        }
        list.sort(Comparator.comparing(Preset::favorite).reversed().thenComparing(Comparator.comparingLong(Preset::used).reversed()));
        return list;
    }

    Preset createPreset(String name, StudioSettings settings) throws JSONException {
        return save(new Preset(UUID.randomUUID().toString(), name, settings, false, System.currentTimeMillis()));
    }

    Preset save(Preset preset) throws JSONException {
        JSONObject json = new JSONObject().put("name", preset.name).put("settings", preset.settings.toJson())
                .put("favorite", preset.favorite).put("used", preset.used);
        presets.edit().putString(preset.id, json.toString()).apply();
        return preset;
    }

    void delete(Preset preset) { presets.edit().remove(preset.id).apply(); }
}
