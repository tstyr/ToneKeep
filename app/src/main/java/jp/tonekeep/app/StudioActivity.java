package jp.tonekeep.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.model.EditHistory;
import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.PitchCorrection;
import jp.tonekeep.app.studio.model.StudioSettings;
import jp.tonekeep.app.studio.model.StudioSettings.Voice;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

public final class StudioActivity extends Activity {
    private static final int AUDIO = 7401, IMPORT_PRESET = 7402, EXPORT_PRESET = 7403, EXPORT_ANALYSIS = 7404;
    private enum Page { VOICE, EQ, EFFECTS, ANALYSIS }
    private record Palette(int bg, int panel, int lines, int text, int muted, int accent, int accentInk, int secondary) {
        StudioGraphs.Colors graph() { return new StudioGraphs.Colors(panel, lines, muted, accent, secondary); }
    }
    private record Retained(String projectId, EditHistory history) { }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private StudioProjectStore store;
    private DownloadStore downloads;
    private StudioProjectStore.Project project;
    private EditHistory history;
    private StudioTasks tasks;
    private StudioTasks.Audio source;
    private StudioTasks.Clip clip;
    private StudioTasks.Comparison analysis;
    private StudioTransport transport;
    private EffectChain.Kind monitor;
    private Palette palette;
    private Page page = Page.VOICE;
    private StudioGraphs.Wave wave;
    private StudioGraphs.Pitch pitchGraph;
    private TextView name, meta, clock, status, meters;
    private Button play, original, processed, undo, redo, preset, loopButton, cancel;
    private SeekBar seek;
    private LinearLayout editor, tabs, workspace;
    private int position, audioImport;
    private boolean wet = true, match = true, loop, seeking, resumed, pendingPlay;
    private boolean selectedAnalysis, compareAnalysis = true;
    private String pitchUnits = "音名", lastMessage = "", documentText;
    private StudioSettings comparisonA, comparisonB;
    private Retained retained;
    private final Runnable previewChange = () -> preview(false);
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            boolean playing = transport.playing();
            int now = transport.position();
            if (!seeking && clip != null && playing) {
                position = now;
                if (loop && position >= loopEnd()) moveTo(loopStart(), true);
                updateTimeline();
            }
            handler.postDelayed(this, 70);
        }
    };

    static void open(Activity activity, String uri, String title) {
        Intent intent = new Intent(activity, StudioActivity.class);
        if (uri != null) intent.putExtra("studio_source", uri).putExtra("studio_name", title);
        activity.startActivity(intent);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        setTheme(dark ? R.style.AppTheme : android.R.style.Theme_Material_Light_NoActionBar);
        palette = dark
                ? new Palette(0xff111116, 0xff1e1e26, 0xff353443, 0xfff1eff8, 0xffb7b3c8, 0xffcfc4ff, 0xff261751, 0xff6fdbc1)
                : new Palette(0xfff7f6fb, 0xffeeebf7, 0xffddd7ea, 0xff231d30, 0xff5e566e, 0xff5c419f, Color.WHITE, 0xff087967);
        store = new StudioProjectStore(this);
        downloads = new DownloadStore(this);
        transport = new StudioTransport(this, this::transportChanged, this::previewEnded, this::showError);
        if (state != null) {
            page = Page.valueOf(state.getString("page", "VOICE"));
            position = state.getInt("position");
            wet = state.getBoolean("wet", true);
            match = state.getBoolean("match", true);
            loop = state.getBoolean("loop");
        }
        retained = getLastNonConfigurationInstance() instanceof Retained previous ? previous : null;
        transport.select(wet);
        transport.match(match);
        build(dark);
        if (state != null) {
            var restored = store.project(state.getString("project", ""));
            if (restored != null) { select(restored, position); return; }
        }
        Intent intent = getIntent();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            @SuppressWarnings("deprecation") Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null && intent.getClipData() != null) uri = intent.getClipData().getItemAt(0).getUri();
            if (uri != null) importAudio(uri, true);
        } else {
            String uri = intent.getStringExtra("studio_source");
            // Launcher and share are public entry points. Library launches use a
            // content URI which the app can already read via MediaStore.
            if (uri != null && "content".equals(Uri.parse(uri).getScheme())) openProject(uri, intent.getStringExtra("studio_name"));
            else if (!store.projects().isEmpty()) select(store.projects().get(0), 0);
        }
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return project == null ? null : new Retained(project.id(), history);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("page", page.name());
        state.putString("project", project == null ? "" : project.id());
        state.putInt("position", position);
        state.putBoolean("wet", wet);
        state.putBoolean("match", match);
        state.putBoolean("loop", loop);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        handler.post(ticker);
    }

    @Override protected void onPause() {
        resumed = false;
        pendingPlay = false;
        handler.removeCallbacks(ticker);
        transport.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        audioImport++;
        handler.removeCallbacksAndMessages(null);
        if (tasks != null) tasks.close();
        transport.close();
        files.shutdownNow();
        super.onDestroy();
    }

    private void build(boolean dark) {
        LinearLayout root = column();
        root.setBackgroundColor(palette.bg);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                var controller = getWindow().getInsetsController();
                if (controller != null) {
                    int flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(dark ? 0 : flags, flags);
                }
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                v.setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
            return insets;
        });
        LinearLayout header = row();
        header.setPadding(dp(8), 0, dp(12), 0);
        header.addView(icon("‹", "戻る", this::finish));
        var heading = text("Studio", 24, palette.text, true);
        heading.setAccessibilityHeading(true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(undo = icon("↶", "元に戻す", () -> historyStep(false)));
        header.addView(redo = icon("↷", "やり直す", () -> historyStep(true)));
        header.addView(icon("⋯", "プロジェクト操作", this::projectMenu));
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout center = column();
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        workspace = column();
        workspace.setPadding(dp(16), dp(8), dp(16), dp(20));
        center.addView(workspace, new LinearLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels, dp(780)), -2));
        scroll.addView(center);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        name = text("音源を選択", 22, palette.text, true);
        name.setMaxLines(2); name.setEllipsize(TextUtils.TruncateAt.END);
        add(workspace, name, 1);
        meta = text("", 13, palette.muted, false);
        add(workspace, meta, 3);
        LinearLayout sources = row();
        weight(sources, button("ファイル", false, this::chooseAudio));
        weight(sources, button("ライブラリ", false, this::library));
        weight(sources, button("プロジェクト", false, this::projects));
        add(workspace, sources, 4);

        wave = new StudioGraphs.Wave(this, palette.graph(), ms -> moveTo(ms, transport.playing()),
                (a, b) -> { setRange(a, b, history.current().scope()); wave.selecting(false); renderEditor(); });
        wave.setBackground(shape(palette.panel, 12));
        var graph = new LinearLayout.LayoutParams(-1, dp(94)); graph.topMargin = dp(10);
        workspace.addView(wave, graph);
        seek = new SeekBar(this);
        seek.setContentDescription("再生位置");
        seek.setMinHeight(dp(40));
        seek.setProgressTintList(ColorStateList.valueOf(palette.accent));
        seek.setThumbTintList(ColorStateList.valueOf(palette.accent));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int value, boolean user) {
                if (!user || source == null) return;
                position = value;
                updateTimeline();
                if (!seeking) moveTo(value, transport.playing());
            }
            @Override public void onStartTrackingTouch(SeekBar view) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar view) { seeking = false; moveTo(view.getProgress(), transport.playing()); }
        });
        workspace.addView(seek);
        clock = text("0:00 / 0:00", 12, palette.muted, false);
        clock.setGravity(Gravity.END);
        add(workspace, clock, 0);
        LinearLayout controls = row();
        weight(controls, play = button("再生", true, this::togglePlay));
        weight(controls, original = button("Original", false, () -> setWet(false)));
        weight(controls, processed = button("Processed", true, () -> setWet(true)));
        weight(controls, loopButton = button("Loop", false, () -> { loop = !loop; updateActions(); }));
        add(workspace, controls, 5);
        LinearLayout comparisons = row();
        weight(comparisons, button("比較設定", false, this::compareMenu));
        weight(comparisons, button("編集範囲", false, this::rangeDialog));
        add(workspace, comparisons, 2);
        status = text("", 12, palette.muted, false);
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(workspace, status, 4);
        cancel = button("処理を中止", false, () -> {
            if (tasks != null) tasks.cancel();
            handler.removeCallbacks(previewChange);
            pendingPlay = false;
            working(false);
            updateActions();
            setStatus("処理を中止しました");
        });
        cancel.setVisibility(View.GONE);
        add(workspace, cancel, 3);

        tabs = row();
        add(workspace, tabs, 9);
        editor = column();
        add(workspace, editor, 9);

        LinearLayout bottom = row();
        bottom.setPadding(dp(13), dp(5), dp(13), dp(7));
        bottom.setBackgroundColor(palette.panel);
        weight(bottom, preset = button("プリセット", false, this::presets));
        weight(bottom, button("書き出し", true, this::exportMenu));
        root.addView(bottom);
        setContentView(root);
        updateActions();
        renderEditor();
    }

    private void select(StudioProjectStore.Project selected, int at) {
        handler.removeCallbacks(previewChange);
        working(false);
        if (tasks != null) tasks.close();
        transport.pause();
        comparisonA = comparisonB = null;
        analysis = null;
        clip = null;
        source = null;
        pendingPlay = false;
        monitor = null;
        project = selected;
        history = new EditHistory(selected.settings());
        if (retained != null && retained.projectId.equals(selected.id())) history = retained.history;
        retained = null;
        position = at;
        name.setText(project.title());
        meta.setText("");
        wave.audio(null);
        setStatus("波形を作成中");
        tasks = new StudioTasks(this);
        tasks.load(project.uri(), this.<StudioTasks.Audio>reply(audio -> {
            source = audio;
            seek.setMax(Math.max(0, audio.ms() - 1));
            meta.setText(String.format(Locale.ROOT, "%,.0f Hz  ·  %s  ·  %s", (double) source.rate(),
                    source.channels() == 1 ? "Mono" : source.channels() == 2 ? "Stereo" : source.channels() + " ch", time(source.ms())));
            position = Math.max(0, Math.min(position, source.ms() - 1));
            wave.audio(audio);
            updateActions();
            renderEditor();
            updateTimeline();
            setStatus("");
            schedulePreview();
        }));
        updateActions();
        renderEditor();
    }

    private void openProject(String uri, String title) {
        try { select(store.open(uri, title == null || title.isBlank() ? "音源" : title), 0); }
        catch (Exception error) { showError(error); }
    }

    private void chooseAudio() {
        launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("audio/*")
                .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), AUDIO);
    }

    private void importAudio(Uri uri, boolean copy) {
        if (!"content".equals(uri.getScheme())) return;
        int token = ++audioImport;
        setStatus("音源を取り込み中");
        files.execute(() -> {
            File target = null;
            boolean accepted = false;
            try {
                String title = displayName(uri);
                String address = uri.toString();
                if (copy) {
                    File folder = new File(getFilesDir(), "studio-imports");
                    if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("音源の保存先を作成できません。");
                    target = new File(folder, UUID.randomUUID() + ".audio");
                    try (var in = StudioEngine.open(this, address); var out = Files.newOutputStream(target.toPath())) {
                        StudioEngine.copy(in, out, () -> !Thread.currentThread().isInterrupted());
                    }
                    address = Uri.fromFile(target).toString();
                }
                String finalAddress = address;
                File finalTarget = target;
                accepted = handler.post(() -> {
                    if (token == audioImport && !isDestroyed()) openProject(finalAddress, title);
                    else if (finalTarget != null) StudioTasks.clean(finalTarget);
                });
            } catch (Exception error) {
                handler.post(() -> { if (token == audioImport && !isDestroyed()) showError(error); });
            } finally { if (!accepted && target != null) StudioTasks.clean(target); }
        });
    }

    private String displayName(Uri uri) {
        try (var cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        } catch (RuntimeException ignored) { }
        return "読み込んだ音源";
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == AUDIO) {
            boolean copy = false;
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (SecurityException unavailable) { copy = true; }
            importAudio(uri, copy);
        } else if (request == IMPORT_PRESET) readPreset(uri);
        else if (request == EXPORT_PRESET || request == EXPORT_ANALYSIS) {
            String output = documentText;
            if (output == null) return;
            files.execute(() -> {
                try (var stream = getContentResolver().openOutputStream(uri, "wt")) {
                    if (stream == null) throw new IOException("保存先を開けません。");
                    stream.write(output.getBytes(StandardCharsets.UTF_8));
                    handler.post(() -> setStatus("保存しました"));
                } catch (Exception failure) { handler.post(() -> showError(failure)); }
            });
        }
    }

    private void library() {
        ArrayList<DownloadStore.Entry> entries = new ArrayList<>();
        for (var entry : downloads.all()) if (entry.status().equals("complete") && !entry.contentUri().isBlank()) entries.add(entry);
        if (entries.isEmpty()) { toast("ライブラリに保存済み音源がありません。"); return; }
        options("ライブラリ", entries.stream().map(DownloadStore.Entry::title).toArray(String[]::new),
                index -> { var entry = entries.get(index); openProject(entry.contentUri(), entry.title()); });
    }

    private void projects() {
        var projects = store.projects();
        if (projects.isEmpty()) { toast("音源を選ぶとプロジェクトが作成されます。"); return; }
        options("プロジェクト", projects.stream().map(StudioProjectStore.Project::title).toArray(String[]::new),
                index -> select(projects.get(index), 0));
    }

    private void projectMenu() {
        if (project == null) {
            options("Studio", new String[]{"プロジェクト一覧", "書き出し履歴"}, i -> { if (i == 0) projects(); else exportHistory(); });
            return;
        }
        options("プロジェクト", new String[]{"プロジェクト一覧", "名前を変更", "複製", "すべての加工をリセット", "プロジェクトを削除", "書き出し履歴"},
                index -> {
                    switch (index) {
                        case 0 -> projects();
                        case 1 -> nameDialog("プロジェクト名", project.title(), value -> {
                            try {
                                project = store.save(new StudioProjectStore.Project(project.id(), project.uri(), value, history.current(), 0));
                                name.setText(value);
                            } catch (Exception error) { showError(error); }
                        });
                        case 2 -> nameDialog("複製名", project.title() + " コピー", value -> {
                            try { select(store.duplicate(project, value), position); } catch (Exception error) { showError(error); }
                        });
                        case 3 -> change(StudioSettings.DEFAULT, true);
                        case 4 -> new AlertDialog.Builder(this).setTitle("プロジェクトを削除しますか？")
                                .setNegativeButton("キャンセル", null).setPositiveButton("削除", (d, i) -> {
                                    store.delete(project); finish();
                                }).show();
                        case 5 -> exportHistory();
                        default -> { }
                    }
                });
    }

    private void historyStep(boolean forward) {
        if (history == null) return;
        if (forward) history.redo(); else history.undo();
        edited(true);
    }

    private void change(StudioSettings value, boolean rebuild) {
        if (history == null || value.equals(history.current())) return;
        history.change(value);
        edited(rebuild);
    }

    private void edited(boolean rebuild) {
        try { project = store.save(new StudioProjectStore.Project(project.id(), project.uri(), project.title(), history.current(), 0)); }
        catch (Exception failure) { showError(failure); }
        analysis = null;
        clip = null;
        updateActions();
        updateTimeline();
        if (rebuild || page == Page.ANALYSIS) renderEditor();
        schedulePreview();
    }

    private void schedulePreview() {
        if (source == null) return;
        handler.removeCallbacks(previewChange);
        tasks.cancel();
        working(false);
        handler.postDelayed(previewChange, 340);
    }

    private void preview(boolean playRequested) {
        if (source == null || history == null) return;
        handler.removeCallbacks(previewChange);
        working(true);
        pendingPlay = playRequested || transport.playing() || pendingPlay;
        int from = pendingPlay && transport.playing() ? transport.position() : position;
        if (seeking) from = position;
        StudioSettings settings = history.current();
        if (settings.scope() == StudioSettings.Scope.TRIM) from = Math.max(settings.startMs(), Math.min(from, loopEnd() - 1));
        if (loop) from = Math.max(loopStart(), Math.min(from, loopEnd() - 1));
        from = Math.max(0, Math.min(from, source.ms() - 1));
        final int start = from;
        setStatus("プレビューを作成中");
        tasks.preview(settings, start, monitor, new StudioTasks.Reply<>() {
            @Override public void done(StudioTasks.Clip ready) {
                working(false);
                clip = ready;
                boolean run = pendingPlay && resumed;
                pendingPlay = false;
                int cursor = transport.playing() ? transport.position() : start;
                if (cursor < ready.start() || cursor >= ready.end()) cursor = ready.start();
                position = cursor;
                boolean continuePlaying = run && transport.playing();
                transport.clip(ready, cursor, continuePlaying);
                if (run && !continuePlaying) transport.play(cursor);
                String level = match ? (ready.matchMeasured() ? "LUFS で音量比較" :
                        Double.isFinite(ready.originalLufs()) && Double.isFinite(ready.processedLufs()) ? "RMS で音量比較" : "") : "";
                String clipping = ready.render().peak() > -.1 ? "ピーク保護 " + fmt(ready.render().peak(), " dBFS") : "";
                setStatus(level.isEmpty() ? clipping : clipping.isEmpty() ? level : level + "  ·  " + clipping);
                updateActions();
                updateTimeline();
                if (page == Page.EFFECTS) updateMeters();
            }
            @Override public void error(Exception failure) {
                working(false);
                pendingPlay = false;
                showError(failure);
            }
        });
    }

    private void togglePlay() {
        if (source == null) return;
        if (transport.playing() || pendingPlay) {
            position = transport.playing() ? transport.position() : position;
            pendingPlay = false;
            transport.pause();
            updateActions();
            return;
        }
        PlaybackCore.get(this).pause();
        if (loop) position = Math.max(loopStart(), Math.min(position, loopEnd() - 1));
        if (clip == null || position < clip.start() || position >= clip.end()) preview(true);
        else transport.play(position);
        updateActions();
    }

    private void moveTo(int ms, boolean resume) {
        if (source == null) return;
        position = Math.max(0, Math.min(source.ms() - 1, ms));
        if (transport.playing()) transport.pause();
        if (clip != null && position >= clip.start() && position < clip.end()) {
            if (resume) transport.play(position);
        } else {
            pendingPlay = resume;
            preview(resume);
        }
        updateTimeline();
    }

    private void setWet(boolean enabled) {
        wet = enabled;
        transport.select(enabled);
        updateActions();
    }

    private void transportChanged() {
        if (!resumed || transport == null) return;
        if (transport.playing()) position = transport.position();
        updateActions();
        updateTimeline();
    }

    private void previewEnded(int end) {
        if (!resumed || source == null) return;
        position = end;
        if (end < loopEnd()) moveTo(end, true);
        else if (loop) moveTo(loopStart(), true);
        else transportChanged();
    }

    private void compareMenu() {
        if (history == null) return;
        options("比較設定", new String[]{match ? "音量マッチを解除" : "音量マッチを使用",
                "現在の設定を A に保存", "現在の設定を B に保存", "設定 A を適用", "設定 B を適用"}, index -> {
            switch (index) {
                case 0 -> { match = !match; transport.match(match); if (source != null) preview(false); }
                case 1 -> { comparisonA = history.current(); setStatus("比較設定 A を保存しました"); }
                case 2 -> { comparisonB = history.current(); setStatus("比較設定 B を保存しました"); }
                case 3 -> { if (comparisonA != null) change(comparisonA, true); else toast("比較設定 A は空です。"); }
                case 4 -> { if (comparisonB != null) change(comparisonB, true); else toast("比較設定 B は空です。"); }
                default -> { }
            }
        });
    }

    private void rangeDialog() {
        if (source == null) return;
        StudioSettings settings = history.current();
        options("編集範囲", new String[]{"波形上で範囲をドラッグ", "開始・終了を秒で入力",
                "現在位置を開始に指定", "現在位置を終了に指定", "選択範囲を書き出す", "選択範囲にエフェクト適用", "全体に適用"}, index -> {
            switch (index) {
                case 0 -> { wave.selecting(true); setStatus("波形上で開始から終了までドラッグ"); }
                case 1 -> {
                    LinearLayout layout = column();
                    layout.setPadding(dp(22), dp(6), dp(22), 0);
                    EditText start = field("開始 (秒)", String.format(Locale.ROOT, "%.3f", settings.startMs() / 1000d), true);
                    EditText end = field("終了 (秒)", String.format(Locale.ROOT, "%.3f", rangeEnd() / 1000d), true);
                    layout.addView(start); layout.addView(end);
                    new AlertDialog.Builder(this).setTitle("編集範囲").setView(layout).setNegativeButton("キャンセル", null)
                            .setPositiveButton("適用", (dialog, which) -> {
                                try { setRange(parse(start, 1000, 0, source.ms()), parse(end, 1000, 0, source.ms()), settings.scope()); }
                                catch (RuntimeException failure) { showError(failure); }
                            }).show();
                }
                case 2 -> setRange(position, settings.endMs() == 0 ? source.ms() : settings.endMs(), settings.scope());
                case 3 -> setRange(settings.startMs(), position, settings.scope());
                case 4 -> setRange(settings.startMs(), rangeEnd(), StudioSettings.Scope.TRIM);
                case 5 -> setRange(settings.startMs(), rangeEnd(), StudioSettings.Scope.EFFECTS_IN_RANGE);
                case 6 -> setRange(0, 0, StudioSettings.Scope.ALL);
                default -> { }
            }
        });
    }

    private void setRange(int start, int end, StudioSettings.Scope scope) {
        if (history == null) return;
        if (end > 0 && end <= start) { toast("終了位置は開始位置より後に指定してください。"); return; }
        change(history.current().withRange(start, end, scope), true);
    }

    private int loopStart() { return history == null ? 0 : history.current().startMs(); }
    private int rangeEnd() {
        if (source == null) return 1;
        int end = history.current().endMs();
        return end > 0 ? Math.min(end, source.ms()) : source.ms();
    }
    private int loopEnd() {
        if (source == null) return 1;
        return loop || history.current().scope() == StudioSettings.Scope.TRIM ? rangeEnd() : source.ms();
    }

    private void renderEditor() {
        tabs.removeAllViews();
        for (Page tab : Page.values()) {
            String title = switch (tab) { case VOICE -> "Voice"; case EQ -> "EQ"; case EFFECTS -> "Effects"; case ANALYSIS -> "Analysis"; };
            Button button = button(title, page == tab, () -> { page = tab; renderEditor(); });
            button.setSelected(page == tab);
            weight(tabs, button);
        }
        editor.removeAllViews();
        pitchGraph = null;
        meters = null;
        if (history == null) return;
        switch (page) {
            case VOICE -> voiceEditor();
            case EQ -> eqEditor();
            case EFFECTS -> effectsEditor();
            case ANALYSIS -> analysisEditor();
        }
    }

    private void voiceEditor() {
        Voice voice = history.current().voice();
        slider("ピッチ", "半音", 10, -120, 120, voice.pitchTenths(), 0, n -> changeVoice(n, null, null, null, null));
        LinearLayout formants = row();
        weight(formants, button("フォルマント " + formantLabel(voice.mode()), false,
                () -> options("フォルマント", new String[]{"保持", "ピッチ連動", "カスタム"},
                        index -> changeVoice(null, StudioSettings.Formants.values()[index], null, null, null))));
        add(editor, formants, 4);
        if (voice.mode() == StudioSettings.Formants.CUSTOM) {
            slider("フォルマント", "半音相当", 10, -60, 60, voice.formantTenths(), 0,
                    n -> changeVoice(null, null, n, null, null));
        }
        CheckBox speed = check("通常速度モード", voice.varispeed(), enabled -> changeVoice(null, null, null, null, enabled));
        add(editor, speed, 2);
        slider(voice.varispeed() ? "速度" : "テンポ", "%", 1, 50, 200, voice.tempoPercent(), 100,
                n -> changeVoice(null, null, null, n, null));
        var correction = history.current().correction();
        add(editor, button(correction.enabled() ? "ピッチ補正 · ON" : "ピッチ補正", false, this::correctionDialog), 9);
    }

    private void correctionDialog() {
        var current = history.current().correction();
        LinearLayout fields = column();
        fields.setPadding(dp(22), 0, dp(22), dp(10));
        add(fields, text("単音ボーカル用", 13, palette.muted, false), 4);
        CheckBox enabled = check("ピッチ補正を有効にする", current.enabled(), value -> { });
        fields.addView(enabled);
        PitchCorrection.Scale[] scale = {current.scale()};
        int[] key = {current.key()};
        String[] scales = {"クロマチック", "メジャー", "マイナー"};
        String[] keys = {"C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"};
        Button scaleButton = button(scales[scale[0].ordinal()], false, () -> { });
        scaleButton.setOnClickListener(v -> options("スケール", scales, i -> {
            scale[0] = PitchCorrection.Scale.values()[i]; scaleButton.setText(scales[i]);
        }));
        Button keyButton = button("キー " + keys[key[0]], false, () -> { });
        keyButton.setOnClickListener(v -> options("キー", keys, i -> { key[0] = i; keyButton.setText("キー " + keys[i]); }));
        LinearLayout scaleRow = row();
        weight(scaleRow, scaleButton); weight(scaleRow, keyButton); add(fields, scaleRow, 2);
        EditText strength = labeledField(fields, "補正強度 (%)", current.strength());
        EditText retune = labeledField(fields, "Retune Speed (ms)", current.retuneMs());
        EditText tolerance = labeledField(fields, "許容偏差 (cent)", current.toleranceCents());
        CheckBox vibrato = check("ビブラート保持", current.keepVibrato(), value -> { });
        CheckBox formants = check("フォルマント保持", current.preserveFormants(), value -> { });
        CheckBox selected = check("選択区間だけを補正", current.selectedOnly(), value -> { });
        fields.addView(vibrato); fields.addView(formants); fields.addView(selected);
        editDialog("ピッチ補正", fields, () -> {
            if (enabled.isChecked() && selected.isChecked() && history.current().endMs() == 0) {
                throw new IllegalArgumentException("編集範囲から補正する区間を選択してください。");
            }
            change(history.current().withCorrection(new PitchCorrection(enabled.isChecked(), scale[0], key[0],
                    parse(strength, 1, 0, 100), parse(retune, 1, 10, 500), parse(tolerance, 1, 0, 50),
                    vibrato.isChecked(), formants.isChecked(), selected.isChecked())), true);
        });
    }

    private EditText labeledField(LinearLayout fields, String label, int value) {
        add(fields, text(label, 13, palette.muted, false), 6);
        EditText input = field(label, Integer.toString(value), true);
        fields.addView(input);
        return input;
    }

    private static String formantLabel(StudioSettings.Formants mode) {
        return switch (mode) { case PRESERVE -> "保持"; case FOLLOW -> "ピッチ連動"; case CUSTOM -> "カスタム"; };
    }

    private void changeVoice(Integer pitch, StudioSettings.Formants mode, Integer formants, Integer tempo, Boolean speed) {
        var old = history.current().voice();
        change(history.current().withVoice(new Voice(pitch == null ? old.pitchTenths() : pitch, mode == null ? old.mode() : mode,
                formants == null ? old.formantTenths() : formants, tempo == null ? old.tempoPercent() : tempo,
                speed == null ? old.varispeed() : speed)), mode != null || speed != null);
    }

    private void slider(String label, String unit, int scale, int min, int max, int value, int reset, IntConsumer apply) {
        LinearLayout line = row();
        var heading = text(label, 16, palette.text, true);
        line.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        SeekBar bar = new SeekBar(this);
        bar.setContentDescription(label + " (" + unit + ")");
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setMinHeight(dp(44));
        bar.setProgressTintList(ColorStateList.valueOf(palette.accent));
        bar.setThumbTintList(ColorStateList.valueOf(palette.accent));
        Button readout = button(scaled(value, scale) + " " + unit, false, () -> {
            EditText field = field(label + " (" + unit + ")", scaled(bar.getProgress() + min, scale), true);
            var dialog = new AlertDialog.Builder(this).setTitle(label + " (" + unit + ")").setView(inset(field))
                    .setNegativeButton("キャンセル", null).setPositiveButton("適用", null).create();
            dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    int next = parse(field, scale, min, max);
                    bar.setProgress(next - min);
                    apply.accept(next);
                    dialog.dismiss();
                } catch (RuntimeException invalid) { field.setError("入力範囲 " + scaled(min, scale) + "〜" + scaled(max, scale)); }
            }));
            dialog.show();
        });
        readout.setContentDescription(label + "の数値を入力");
        line.addView(readout);
        line.addView(icon("↺", label + "をリセット", () -> { bar.setProgress(reset - min); apply.accept(reset); }));
        add(editor, line, 5);
        LinearLayout slider = row();
        slider.addView(icon("−", label + "を下げる", () -> {
            int next = Math.max(min, bar.getProgress() + min - 1); bar.setProgress(next - min); apply.accept(next);
        }));
        slider.addView(bar, new LinearLayout.LayoutParams(0, -2, 1));
        slider.addView(icon("+", label + "を上げる", () -> {
            int next = Math.min(max, bar.getProgress() + min + 1); bar.setProgress(next - min); apply.accept(next);
        }));
        add(editor, slider, 0);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            boolean dragging;
            @Override public void onProgressChanged(SeekBar view, int raw, boolean user) {
                readout.setText(scaled(raw + min, scale) + " " + unit);
                if (user && !dragging) apply.accept(raw + min);
            }
            @Override public void onStartTrackingTouch(SeekBar view) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar view) { dragging = false; apply.accept(view.getProgress() + min); }
        });
    }

    private void eqEditor() {
        var eq = history.current().effects().get(EffectChain.Kind.EQ);
        LinearLayout controls = row();
        weight(controls, check("EQ", eq.enabled(), enabled -> changeEffect(eq.enabled(enabled), true)));
        weight(controls, button("EQ プリセット", false, () -> options("EQ プリセット", EffectChain.EQ_PRESETS.toArray(new String[0]),
                index -> changeEffect(EffectChain.eqPreset(EffectChain.EQ_PRESETS.get(index)).get(EffectChain.Kind.EQ), true))));
        add(editor, controls, 0);
        StudioGraphs.Eq graph = new StudioGraphs.Eq(this, palette.graph(), source == null ? 48000 : source.rate(), eq,
                (index, hz, gain, finished) -> {
                    if (!finished) return;
                    var current = history.current().effects().get(EffectChain.Kind.EQ);
                    var band = current.bands().get(index);
                    changeEffect(current.withBand(index, new EffectChain.Band(band.filter(), hz, gain, band.qHundredths(), band.enabled())).enabled(true), true);
                });
        editor.addView(graph, new LinearLayout.LayoutParams(-1, dp(154)));
        for (int i = 0; i < eq.bands().size(); i++) {
            int index = i;
            var band = eq.bands().get(i);
            String description = (i + 1) + "  " + bandName(band.filter()) + "  ·  " + band.hz() + " Hz  ·  "
                    + scaled(band.gainTenths(), 10) + " dB";
            add(editor, button(description + (band.enabled() ? "" : "  ·  OFF"), false, () -> bandDialog(index)), 3);
        }
    }

    private String bandName(EffectChain.Filter type) {
        return switch (type) {
            case BELL -> "Bell"; case LOW_SHELF -> "Low Shelf"; case HIGH_SHELF -> "High Shelf";
            case HIGH_PASS -> "High Pass"; case LOW_PASS -> "Low Pass"; case NOTCH -> "Notch";
        };
    }

    private void bandDialog(int index) {
        var eq = history.current().effects().get(EffectChain.Kind.EQ);
        var band = eq.bands().get(index);
        LinearLayout fields = column();
        fields.setPadding(dp(22), 0, dp(22), 0);
        EffectChain.Filter[] type = {band.filter()};
        Button kind = button(bandName(type[0]), false, () -> { });
        kind.setOnClickListener(v -> {
            var choices = EffectChain.Filter.values();
            var labels = new String[choices.length];
            for (int i = 0; i < choices.length; i++) labels[i] = bandName(choices[i]);
            options("フィルター形式", labels, i -> { type[0] = choices[i]; kind.setText(bandName(type[0])); });
        });
        var enabled = check("バンドを有効にする", band.enabled(), checked -> { });
        EditText hz = field("周波数 (Hz)", Integer.toString(band.hz()), true);
        EditText gain = field("ゲイン (dB)", scaled(band.gainTenths(), 10), true);
        EditText q = field("Q", scaled(band.qHundredths(), 100), true);
        fields.addView(kind); fields.addView(enabled); fields.addView(hz); fields.addView(gain); fields.addView(q);
        editDialog("EQ バンド " + (index + 1), fields, () -> changeEffect(eq.withBand(index, new EffectChain.Band(
                type[0], parse(hz, 1, 20, 20000), parse(gain, 10, -240, 240), parse(q, 100, 10, 2000), enabled.isChecked())), true));
    }

    private void effectsEditor() {
        meters = text("", 13, palette.muted, false);
        add(editor, meters, 0);
        updateMeters();
        var chain = history.current().effects();
        for (int i = 0; i < chain.items().size(); i++) {
            int index = i;
            var effect = chain.items().get(i);
            LinearLayout line = row();
            CheckBox toggle = check("", effect.enabled(), on -> changeEffect(effect.enabled(on), false));
            toggle.setContentDescription(effect.kind().label + " の有効化");
            line.addView(toggle, new LinearLayout.LayoutParams(dp(48), dp(48)));
            line.addView(button(effect.kind().label, false, () -> {
                if (effect.kind() == EffectChain.Kind.EQ) { page = Page.EQ; renderEditor(); }
                else effectDialog(history.current().effects().get(effect.kind()));
            }), new LinearLayout.LayoutParams(0, -2, 1));
            Button up = icon("↑", effect.kind().label + "を上に移動", () -> reorder(index, index - 1));
            Button down = icon("↓", effect.kind().label + "を下に移動", () -> reorder(index, index + 1));
            up.setEnabled(i > 0); down.setEnabled(i < chain.items().size() - 1);
            line.addView(up); line.addView(down);
            add(editor, line, 1);
        }
    }

    private void updateMeters() {
        if (meters == null) return;
        if (clip == null) { meters.setText(""); meters.setVisibility(View.GONE); return; }
        var value = new StringBuilder();
        for (EffectChain.Kind kind : List.of(EffectChain.Kind.COMPRESSOR, EffectChain.Kind.DEESSER)) {
            var meter = clip.render().meters().get(kind);
            if (meter == null) continue;
            if (value.length() > 0) value.append('\n');
            value.append(kind.label).append("  ").append(fmt(meter.inputDb(), " dBFS → "))
                    .append(fmt(meter.outputDb(), " dBFS")).append("  ·  GR ").append(fmt(meter.reductionDb(), " dB"));
        }
        meters.setText(value);
        meters.setVisibility(value.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private void changeEffect(EffectChain.Effect effect, boolean rebuild) {
        change(history.current().withEffects(history.current().effects().replace(effect)), rebuild);
    }
    private void reorder(int from, int to) { change(history.current().withEffects(history.current().effects().move(from, to)), true); }

    private void effectDialog(EffectChain.Effect effect) {
        LinearLayout fields = column();
        fields.setPadding(dp(22), 0, dp(22), dp(10));
        List<EditText> inputs = new ArrayList<>();
        for (int i = 0; i < effect.values().size(); i++) {
            var p = effect.kind().parameters.get(i);
            var caption = text(p.label() + (p.unit().isBlank() ? "" : " (" + p.unit() + ")"), 13, palette.muted, false);
            add(fields, caption, 6);
            EditText field = field(p.label(), Integer.toString(effect.value(i)), true);
            fields.addView(field);
            inputs.add(field);
        }
        if (effect.kind() == EffectChain.Kind.DENOISE) {
            fields.addView(button(monitor == effect.kind() ? "通常の試聴に戻す" : "除去するノイズを試聴", false, () -> {
                monitor = monitor == effect.kind() ? null : effect.kind();
                if (monitor != null && !effect.enabled()) changeEffect(effect.enabled(true), false);
                preview(true);
            }));
        }
        fields.addView(button("設定をリセット", false, () -> {
            var defaults = EffectChain.Effect.defaults(effect.kind());
            for (int i = 0; i < inputs.size(); i++) inputs.get(i).setText(Integer.toString(defaults.value(i)));
        }));
        editDialog(effect.kind().label, fields, () -> {
            var values = new ArrayList<Integer>();
            for (int i = 0; i < inputs.size(); i++) {
                var p = effect.kind().parameters.get(i);
                values.add(parse(inputs.get(i), 1, p.min(), p.max()));
            }
            changeEffect(new EffectChain.Effect(effect.kind(), true, values, effect.bands()), true);
        });
    }

    private void analysisEditor() {
        LinearLayout actions = row();
        weight(actions, button("分析", true, this::analyze));
        weight(actions, button("単位 " + pitchUnits, false, () -> options("ピッチの単位", new String[]{"音名", "Hz", "日本式", "cent"},
                index -> { pitchUnits = List.of("音名", "Hz", "日本式", "cent").get(index); renderEditor(); })));
        add(editor, actions, 2);
        var range = check("選択区間を分析", selectedAnalysis, checked -> selectedAnalysis = checked);
        var compare = check("Original / Processed を比較", compareAnalysis, checked -> compareAnalysis = checked);
        add(editor, range, 0); add(editor, compare, 0);
        if (analysis == null) return;
        if (!analysis.full()) add(editor, text("最大 5 分の範囲を表示中", 12, palette.muted, false), 4);
        pitchGraph = new StudioGraphs.Pitch(this, palette.graph(), analysis, pitchUnits, ms -> moveTo(ms, transport.playing()));
        editor.addView(pitchGraph, new LinearLayout.LayoutParams(-1, dp(182)));
        pitchGraph.position(position);
        var combined = analysis.processed();
        add(editor, text(combined == null ? "Original" : "Original / Processed", 16, palette.text, true), 12);
        var original = analysis.original();
        var a = original.summary();
        var b = combined == null ? null : combined.summary();
        metric("音域・瞬間", pitchRange(a.low(), a.high()), b == null ? null : pitchRange(b.low(), b.high()));
        metric("音域・持続 0.18 秒以上", pitchRange(a.sustainedLow(), a.sustainedHigh()), b == null ? null : pitchRange(b.sustainedLow(), b.sustainedHigh()));
        metric("平均 / 中央", pitch(a.average()) + " / " + pitch(a.median()),
                b == null ? null : pitch(b.average()) + " / " + pitch(b.median()));
        metric("最頻音 / 音域幅", pitch(a.common()) + " / " + fmt(a.span(), " 半音"),
                b == null ? null : pitch(b.common()) + " / " + fmt(b.span(), " 半音"));
        metric("ロングトーン / 音程変動", fmt(a.longToneSeconds(), " 秒") + " / " + fmt(a.stabilityCents(), " ¢"),
                b == null ? null : fmt(b.longToneSeconds(), " 秒") + " / " + fmt(b.stabilityCents(), " ¢"));
        metric("ビブラート", fmt(a.vibratoHz(), " Hz") + " / ±" + fmt(a.vibratoCents(), " ¢"),
                b == null ? null : fmt(b.vibratoHz(), " Hz") + " / ±" + fmt(b.vibratoCents(), " ¢"));
        metric("ラウドネス / 音量変動", fmt(original.lufs(), " LUFS") + " / " + fmt(a.levelRange(), " dB"),
                combined == null ? null : fmt(combined.lufs(), " LUFS") + " / " + fmt(b.levelRange(), " dB"));
        add(editor, text("音域分布", 16, palette.text, true), 12);
        editor.addView(new StudioGraphs.Distribution(this, palette.graph(), analysis), new LinearLayout.LayoutParams(-1, dp(90)));
        metric("HNR 推定 / スペクトル傾斜", fmt(a.hnr(), " dB") + " / " + fmt(a.tilt(), " dB/oct"),
                b == null ? null : fmt(b.hnr(), " dB") + " / " + fmt(b.tilt(), " dB/oct"));
        metric("フォルマント F1 / F2 / F3", formants(original), combined == null ? null : formants(combined));
        add(editor, text("スペクトル · LPC 包絡", 16, palette.text, true), 12);
        editor.addView(new StudioGraphs.Spectrum(this, palette.graph(), analysis), new LinearLayout.LayoutParams(-1, dp(120)));
        add(editor, text("フォルマントの時系列", 16, palette.text, true), 12);
        editor.addView(new StudioGraphs.Formants(this, palette.graph(), analysis), new LinearLayout.LayoutParams(-1, dp(136)));
        add(editor, button("分析結果を保存", false, this::saveAnalysis), 6);
    }

    private String formants(VocalAnalyzer.Result data) {
        var result = new StringBuilder();
        for (java.util.function.ToDoubleFunction<VocalAnalyzer.Frame> metric :
                List.<java.util.function.ToDoubleFunction<VocalAnalyzer.Frame>>of(VocalAnalyzer.Frame::f1, VocalAnalyzer.Frame::f2, VocalAnalyzer.Frame::f3)) {
            double[] values = data.frames().stream().mapToDouble(metric).filter(Double::isFinite).sorted().toArray();
            if (result.length() > 0) result.append(" / ");
            result.append(values.length == 0 ? "—" : Math.round(values[values.length / 2]) + " Hz");
        }
        return result.toString();
    }

    private void metric(String label, String a, String b) {
        add(editor, text(label, 12, palette.muted, true), 6);
        add(editor, text(b == null ? a : a + "    /    " + b, 14, palette.text, false), 0);
    }

    private void analyze() {
        if (source == null) return;
        handler.removeCallbacks(previewChange);
        working(false);
        pendingPlay = false;
        position = transport.playing() ? transport.position() : position;
        transport.pause();
        working(true);
        setStatus("歌声を分析中");
        var settings = history.current();
        tasks.analyze(settings, selectedAnalysis ? settings.startMs() : 0, selectedAnalysis ? settings.endMs() : 0,
                compareAnalysis, new StudioTasks.Reply<>() {
                    @Override public void done(StudioTasks.Comparison result) {
                        working(false); analysis = result; setStatus("分析完了"); renderEditor();
                    }
                    @Override public void error(Exception error) { working(false); showError(error); }
                });
    }

    private String pitchRange(double low, double high) { return pitch(low) + " 〜 " + pitch(high); }
    private String pitch(double hz) {
        if (!Double.isFinite(hz)) return "—";
        return switch (pitchUnits) {
            case "Hz" -> fmt(hz, " Hz");
            case "日本式" -> VocalAnalyzer.japanese(hz);
            case "cent" -> VocalAnalyzer.note(hz) + " " + fmt(VocalAnalyzer.cents(hz), " ¢");
            default -> VocalAnalyzer.note(hz);
        };
    }

    private void saveAnalysis() {
        if (analysis == null) return;
        var data = analysis;
        options("分析結果の形式", new String[]{"JSON", "CSV"}, choice -> {
            boolean json = choice == 0;
            files.execute(() -> {
                try {
                    String text;
                    if (json) {
                        var object = new JSONObject().put("sourceStartMs", data.sourceStart()).put("speed", data.speed())
                                .put("original", data.original().toJson());
                        if (data.processed() != null) object.put("processed", data.processed().toJson());
                        text = object.toString();
                    } else {
                        text = csvComparison(data.original().toCsv(), data.processed() == null ? null : data.processed().toCsv());
                    }
                    handler.post(() -> createDocument("vocal-analysis." + (json ? "json" : "csv"), json ? "application/json" : "text/csv", text, EXPORT_ANALYSIS));
                } catch (Exception error) { handler.post(() -> showError(error)); }
            });
        });
    }

    private static String csvComparison(String original, String processed) {
        StringBuilder result = new StringBuilder("take,ms,hz,confidence,dbfs,hnr,f1,f2,f3\n");
        for (String line : original.split("\n")) if (!line.startsWith("ms,")) result.append("original,").append(line).append('\n');
        if (processed != null) for (String line : processed.split("\n")) if (!line.startsWith("ms,")) result.append("processed,").append(line).append('\n');
        return result.toString();
    }

    private void presets() {
        if (history == null) return;
        var standard = StudioSettings.builtIns();
        var user = store.presets();
        var labels = new ArrayList<>(List.of("現在の設定を保存", "JSON を読み込む", "現在の設定を JSON に保存"));
        for (var saved : user) labels.add((saved.favorite() ? "★ " : "") + saved.name());
        for (var built : standard) labels.add(built.name());
        options("プリセット", labels.toArray(new String[0]), selected -> {
            if (selected == 0) nameDialog("プリセット名", "", name -> {
                try { store.createPreset(name, presetSettings()); setStatus("プリセットを保存しました"); }
                catch (Exception failure) { showError(failure); }
            });
            else if (selected == 1) launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json")
                    .addCategory(Intent.CATEGORY_OPENABLE), IMPORT_PRESET);
            else if (selected == 2) savePreset(project.title(), presetSettings());
            else if (selected < 3 + user.size()) userPreset(user.get(selected - 3));
            else applyPreset(standard.get(selected - 3 - user.size()).settings());
        });
    }

    private StudioSettings presetSettings() { return history.current().withRange(0, 0, StudioSettings.Scope.ALL); }

    private void applyPreset(StudioSettings preset) {
        var current = history.current();
        change(preset.withRange(current.startMs(), current.endMs(), current.scope()), true);
    }

    private void userPreset(StudioProjectStore.Preset preset) {
        options(preset.name(), new String[]{"適用", "名前を変更", "複製", preset.favorite() ? "お気に入りを解除" : "お気に入りに登録",
                "JSON に保存", "削除"}, index -> {
            try {
                switch (index) {
                    case 0 -> { applyPreset(preset.settings()); store.save(new StudioProjectStore.Preset(preset.id(), preset.name(), preset.settings(), preset.favorite(), System.currentTimeMillis())); }
                    case 1 -> nameDialog("プリセット名", preset.name(), value -> {
                        try { store.save(new StudioProjectStore.Preset(preset.id(), value, preset.settings(), preset.favorite(), preset.used())); }
                        catch (Exception failure) { showError(failure); }
                    });
                    case 2 -> store.createPreset(preset.name() + " コピー", preset.settings());
                    case 3 -> store.save(new StudioProjectStore.Preset(preset.id(), preset.name(), preset.settings(), !preset.favorite(), preset.used()));
                    case 4 -> savePreset(preset.name(), preset.settings());
                    case 5 -> new AlertDialog.Builder(this).setTitle("プリセットを削除しますか？")
                            .setNegativeButton("キャンセル", null).setPositiveButton("削除", (dialog, selected) -> store.delete(preset)).show();
                    default -> { }
                }
            } catch (Exception failure) { showError(failure); }
        });
    }

    private void savePreset(String title, StudioSettings settings) {
        try {
            String json = new JSONObject().put("name", title).put("settings", settings.toJson()).toString(2);
            createDocument("tonekeep-preset.json", "application/json", json, EXPORT_PRESET);
        } catch (Exception failure) { showError(failure); }
    }

    private void readPreset(Uri uri) {
        files.execute(() -> {
            try (var in = getContentResolver().openInputStream(uri); var buffer = new java.io.ByteArrayOutputStream()) {
                if (in == null) throw new IOException("プリセットを開けません。");
                byte[] bytes = new byte[4096];
                int size;
                while ((size = in.read(bytes)) != -1) {
                    if (buffer.size() + size > 131072) throw new IOException("プリセットの容量が上限を超えています。");
                    buffer.write(bytes, 0, size);
                }
                JSONObject json = new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
                StudioSettings settings = StudioSettings.fromJson(json.optJSONObject("settings") == null ? json : json.getJSONObject("settings"));
                String name = json.optString("name", "読み込んだプリセット").strip();
                if (name.length() > 120) throw new IOException("プリセット名が長すぎます。");
                store.createPreset(name.isEmpty() ? "読み込んだプリセット" : name, settings.withRange(0, 0, StudioSettings.Scope.ALL));
                handler.post(() -> setStatus("プリセットを読み込みました"));
            } catch (Exception failure) { handler.post(() -> showError(failure)); }
        });
    }

    private void createDocument(String name, String mime, String text, int code) {
        if (isDestroyed()) return;
        documentText = text;
        launch(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType(mime)
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, name), code);
    }

    private void exportMenu() {
        if (project == null || source == null) { exportHistory(); return; }
        options("書き出し", new String[]{"形式を選んで書き出す", "書き出し履歴"}, index -> {
            if (index == 1) exportHistory();
            else chooseFormat();
        });
    }

    private void chooseFormat() {
        StudioSettings settings = history.current();
        int count = StudioEngine.FORMATS.size() - (settings.unchanged() ? 0 : 1);
        options("書き出し形式", StudioEngine.LABELS.subList(0, count).toArray(new String[0]), index -> {
            String format = StudioEngine.FORMATS.get(index);
            Runnable enqueue = () -> enqueue(settings, format);
            if (format.equals("mp3") || format.equals("opus")) {
                new AlertDialog.Builder(this).setTitle(StudioEngine.LABELS.get(index))
                        .setMessage(format.equals("mp3") ? "最大2チャンネル。32 / 44.1 / 48 kHz。その他の入力は 48 kHz に変換します。"
                                : "48 kHz、最大2チャンネルで保存します。")
                        .setNegativeButton("キャンセル", null).setPositiveButton("書き出す", (d, i) -> enqueue.run()).show();
            } else enqueue.run();
        });
    }

    private void enqueue(StudioSettings settings, String format) {
        DownloadStore.Entry queued = null;
        try {
            queued = downloads.enqueueStudio(project.uri(), project.title() + " [Studio]", settings.toJson().toString(), format);
            DownloadService.start(this);
            setStatus("書き出しキューに追加しました");
            exportHistory();
        } catch (Exception failure) {
            if (queued != null) downloads.update(queued.id(), "failed", DownloadService.error(failure), 0, null, null);
            showError(failure);
        }
    }

    private void exportHistory() {
        var list = downloads.studioRecent();
        if (list.isEmpty()) { toast("書き出し履歴は空です。"); return; }
        var labels = list.stream().map(entry -> entry.title() + "\n" + entry.message() + (entry.active() ? "  " + entry.progress() + "%" : ""))
                .toArray(String[]::new);
        var dialog = new AlertDialog.Builder(this).setTitle("書き出し履歴")
                .setItems(labels, (d, index) -> exportEntry(list.get(index).id()))
                .setNegativeButton("閉じる", null).setNeutralButton("更新", (d, i) -> exportHistory());
        dialog.show();
    }

    private void exportEntry(String id) {
        var item = downloads.find(id);
        if (item == null) return;
        if (item.active()) {
            new AlertDialog.Builder(this).setTitle(item.title()).setMessage(item.message())
                    .setNegativeButton("閉じる", null).setPositiveButton("中止", (d, i) -> DownloadService.cancel(this, id)).show();
        } else if ("complete".equals(item.status())) {
            options(item.title(), new String[]{"共有", "ライブラリを開く", "Studio で開く"}, index -> {
                if (index == 0) {
                    Uri uri = Uri.parse(item.contentUri());
                    String mime = getContentResolver().getType(uri);
                    Intent share = new Intent(Intent.ACTION_SEND).setType(mime == null ? "audio/*" : mime)
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    launch(Intent.createChooser(share, "書き出した音源を共有"), 0);
                } else if (index == 1) launch(new Intent(this, MainActivity.class).putExtra("library", true), 0);
                else openProject(item.contentUri(), item.title());
            });
        } else {
            new AlertDialog.Builder(this).setTitle(item.title()).setMessage(item.message())
                    .setNegativeButton("閉じる", null).setPositiveButton("再試行", (d, i) -> {
                        DownloadStore.Entry queued = null;
                        try { queued = downloads.retry(item); DownloadService.start(this); setStatus("再試行を登録しました"); }
                        catch (Exception error) {
                            if (queued != null) downloads.update(queued.id(), "failed", DownloadService.error(error), 0, null, null);
                            showError(error);
                        }
                    }).show();
        }
    }

    private <T> StudioTasks.Reply<T> reply(Consumer<T> consumer) {
        return new StudioTasks.Reply<>() {
            @Override public void done(T value) { consumer.accept(value); }
            @Override public void error(Exception error) { showError(error); }
        };
    }

    private void updateTimeline() {
        if (source == null || seek == null) return;
        if (!seeking) seek.setProgress(Math.min(source.ms() - 1, position));
        clock.setText(time(position) + " / " + time(source.ms()));
        var settings = history.current();
        wave.positions(position, settings.startMs(), settings.endMs() > 0 ? settings.endMs() : 0);
        if (pitchGraph != null) pitchGraph.position(position);
    }

    private void updateActions() {
        if (play == null) return;
        boolean has = source != null;
        play.setEnabled(has);
        play.setText(transport.playing() || pendingPlay ? "一時停止" : "再生");
        seek.setEnabled(has);
        original.setEnabled(has);
        processed.setEnabled(has);
        tint(original, !wet);
        tint(processed, wet);
        original.setSelected(!wet); processed.setSelected(wet);
        loopButton.setEnabled(has);
        tint(loopButton, loop);
        loopButton.setSelected(loop);
        undo.setEnabled(history != null && history.canUndo());
        redo.setEnabled(history != null && history.canRedo());
        preset.setEnabled(history != null);
    }

    private void options(String title, String[] labels, IntConsumer selected) {
        new AlertDialog.Builder(this).setTitle(title).setItems(labels, (dialog, index) -> selected.accept(index))
                .setNegativeButton("閉じる", null).show();
    }

    private void editDialog(String title, LinearLayout fields, Runnable confirm) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setNegativeButton("キャンセル", null).setPositiveButton("適用", null).create();
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try { confirm.run(); dialog.dismiss(); }
            catch (Exception failure) { toast(failure.getMessage()); }
        }));
        dialog.show();
    }

    private void nameDialog(String title, String initial, Consumer<String> save) {
        EditText input = field(title, initial, false);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(120)});
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(inset(input)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", null).create();
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String value = input.getText().toString().strip();
            if (value.isEmpty()) { input.setError("名前を入力してください。"); return; }
            save.accept(value); dialog.dismiss();
        }));
        dialog.show();
    }

    private LinearLayout inset(View view) {
        LinearLayout layout = column();
        layout.setPadding(dp(22), 0, dp(22), 0);
        layout.addView(view);
        return layout;
    }

    private void launch(Intent intent, int request) {
        try { if (request == 0) startActivity(intent); else startActivityForResult(intent, request); }
        catch (RuntimeException failure) { showError(failure); }
    }

    private void showError(Exception failure) {
        if (isDestroyed()) return;
        String message = failure instanceof PitchEngine.Failure ? failure.getMessage() : DownloadService.error(failure);
        if (message == null || message.isBlank()) message = "音声処理を完了できませんでした。";
        setStatus(message.split("\n", 2)[0]);
        new AlertDialog.Builder(this).setTitle("Studio").setMessage(message).setPositiveButton("閉じる", null).show();
    }

    private void working(boolean on) {
        if (cancel != null) cancel.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private void setStatus(String value) {
        if (status == null || value.equals(lastMessage)) return;
        lastMessage = value;
        status.setText(value);
        status.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }
    private void toast(String message) { Toast.makeText(this, message == null ? "設定を確認してください。" : message, Toast.LENGTH_SHORT).show(); }

    private EditText field(String label, String value, boolean number) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(value);
        input.setHint(label);
        input.setContentDescription(label);
        input.setInputType(number ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setSelectAllOnFocus(true);
        return input;
    }

    private CheckBox check(String text, boolean checked, Consumer<Boolean> change) {
        CheckBox control = new CheckBox(this);
        control.setTextColor(palette.text);
        control.setText(text);
        control.setMinHeight(dp(48));
        control.setChecked(checked);
        control.setButtonTintList(ColorStateList.valueOf(palette.accent));
        control.setOnCheckedChangeListener((button, on) -> change.accept(on));
        return control;
    }

    private Button icon(String text, String description, Runnable action) {
        Button button = button(text, false, action);
        button.setContentDescription(description);
        button.setTextSize(20);
        button.setPadding(0, 0, 0, 0);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }

    private Button button(String label, boolean emphasis, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(13);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setStateListAnimator(null);
        tint(button, emphasis);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void tint(Button button, boolean selected) {
        int text = selected ? palette.accentInk : palette.text;
        int fill = selected ? palette.accent : palette.panel;
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{palette.muted, text}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf((palette.secondary & 0xffffff) | 0x35000000), shape(fill, 13), null));
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return text;
    }

    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private LinearLayout row() { LinearLayout view = new LinearLayout(this); view.setGravity(Gravity.CENTER_VERTICAL); return view; }
    private void add(LinearLayout to, View child, int top) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        to.addView(child, params);
    }
    private void weight(LinearLayout to, View child) {
        var params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(2), 0, dp(2), 0);
        to.addView(child, params);
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private static String time(int millis) {
        int seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
    private static String scaled(int value, int scale) {
        return scale == 1 ? Integer.toString(value) : String.format(Locale.ROOT, scale == 10 ? "%.1f" : "%.2f", value / (double) scale);
    }
    private static String fmt(double value, String unit) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.1f%s", value, unit) : "—";
    }
    private static int parse(EditText input, int scale, int low, int high) {
        double value = Double.parseDouble(input.getText().toString().trim().replace(',', '.')) * scale;
        if (!Double.isFinite(value) || value < low - 1e-6 || value > high + 1e-6) {
            throw new IllegalArgumentException(input.getContentDescription() + " の入力範囲 " + scaled(low, scale) + "〜" + scaled(high, scale));
        }
        return (int) Math.round(value);
    }
}
