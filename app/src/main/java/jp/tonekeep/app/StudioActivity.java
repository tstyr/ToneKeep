package jp.tonekeep.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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

public final class StudioActivity extends ToneActivity {
    private static final int AUDIO = 7401, IMPORT_PRESET = 7402, EXPORT_PRESET = 7403, EXPORT_ANALYSIS = 7404;
    enum Page { VOICE, EQ, EFFECTS, ANALYSIS }
    private record Retained(String projectId, EditHistory history, StudioSettings comparisonA,
                            StudioSettings comparisonB, StudioTasks.Comparison analysis) { }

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
    private StudioChrome chrome;
    private Page page = Page.VOICE;
    private StudioGraphs.Wave wave;
    private StudioGraphs.Pitch pitchGraph;
    private StudioPanels panels;
    private TextView meta, clock, status;
    private LinearLayout editor, tabs;
    private final int[] panelScroll = new int[Page.values().length];
    private int eqBand;
    private boolean showAnalysisDetails;
    private double restoredWaveStart, restoredWaveSpan;
    private int position, audioImport;
    private boolean wet = true, match = true, loop, resumed, pendingPlay;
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
            if (!wave.interacting() && clip != null && playing) {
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

    static void openProject(Activity activity, String projectId) {
        activity.startActivity(new Intent(activity, StudioActivity.class).putExtra("studio_project", projectId));
    }

    static void newEdit(Activity activity) {
        activity.startActivity(new Intent(activity, StudioActivity.class).putExtra("studio_new", true));
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new StudioProjectStore(this);
        downloads = new DownloadStore(this);
        transport = new StudioTransport(this, this::transportChanged, this::previewEnded, this::showError);
        if (state != null) {
            page = Page.valueOf(state.getString("page", "VOICE"));
            position = state.getInt("position");
            wet = state.getBoolean("wet", true);
            match = state.getBoolean("match", true);
            loop = state.getBoolean("loop");
            pitchUnits = state.getString("pitch_units", "音名");
            selectedAnalysis = state.getBoolean("analysis_range");
            compareAnalysis = state.getBoolean("analysis_compare", true);
            showAnalysisDetails = state.getBoolean("analysis_details");
            eqBand = state.getInt("eq_band");
            int[] previousScroll = state.getIntArray("panel_scroll");
            if (previousScroll != null && previousScroll.length == panelScroll.length)
                System.arraycopy(previousScroll, 0, panelScroll, 0, panelScroll.length);
            restoredWaveStart = state.getDouble("wave_first");
            restoredWaveSpan = state.getDouble("wave_span");
        }
        retained = getLastNonConfigurationInstance() instanceof Retained previous ? previous : null;
        transport.select(wet);
        transport.match(match);
        build();
        if (state != null && state.getBoolean("wave_folded")) chrome.fold(true);
        if (state != null) {
            var restored = store.project(state.getString("project", ""));
            if (restored != null) { select(restored, position); return; }
            if (getIntent().getBooleanExtra("studio_new", false)) return;
        }
        Intent intent = getIntent();
        String projectId = intent.getStringExtra("studio_project");
        if (projectId != null) {
            var selected = store.project(projectId);
            if (selected != null) select(selected, 0);
        } else if (intent.getBooleanExtra("studio_new", false)) {
            chooseAudio();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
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
        return project == null ? null : new Retained(project.id(), history, comparisonA, comparisonB, analysis);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("page", page.name());
        state.putString("project", project == null ? "" : project.id());
        state.putInt("position", position);
        state.putBoolean("wet", wet);
        state.putBoolean("match", match);
        state.putBoolean("loop", loop);
        state.putString("pitch_units", pitchUnits);
        state.putBoolean("analysis_range", selectedAnalysis);
        state.putBoolean("analysis_compare", compareAnalysis);
        state.putBoolean("analysis_details", showAnalysisDetails);
        state.putBoolean("wave_folded", chrome.folded());
        state.putDouble("wave_first", wave.first());
        state.putDouble("wave_span", wave.span());
        state.putInt("eq_band", eqBand);
        panelScroll[page.ordinal()] = chrome.editorScroll.getScrollY();
        state.putIntArray("panel_scroll", panelScroll);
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

    private void build() {
        var events = new StudioChrome.Actions(this::finish, () -> historyStep(false), () -> historyStep(true),
                this::projectMenu, this::sourceMenu, this::rangeDialog, this::togglePlay,
                () -> { loop = !loop; updateActions(); updateTimeline(); }, this::compareMenu,
                this::cancelWork, this::presets, this::exportMenu, ms -> moveTo(ms, transport.playing()),
                this::scrubTimeline, (a, b) -> setRange(a, b, history.current().scope()));
        chrome = new StudioChrome(this, ui, events, index -> setWet(index == 1));
        wave = chrome.wave;
        meta = chrome.metadata;
        clock = chrome.clock;
        status = chrome.status;
        tabs = chrome.tabs;
        editor = chrome.editor;
        panels = new StudioPanels(this, ui, editor);
        showContent(chrome.root);
        updateActions();
        renderEditor();
    }

    private void cancelWork() {
        if (tasks != null) tasks.cancel();
        handler.removeCallbacks(previewChange);
        pendingPlay = false;
        working(false);
        updateActions();
        setStatus("処理を中止しました");
    }

    private void sourceMenu() {
        options("音源を切り替える", new String[]{"ファイルを開く", "ライブラリから選ぶ", "プロジェクトを開く"}, index -> {
            switch (index) {
                case 0 -> chooseAudio();
                case 1 -> library();
                case 2 -> projects();
                default -> { }
            }
        });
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
        if (retained != null && retained.projectId.equals(selected.id())) {
            history = retained.history;
            comparisonA = retained.comparisonA;
            comparisonB = retained.comparisonB;
            analysis = retained.analysis;
        }
        retained = null;
        position = at;
        chrome.sourceInfo(project.title(), "");
        wave.audio(null);
        setStatus("波形を作成中");
        tasks = new StudioTasks(this);
        tasks.load(project.uri(), this.<StudioTasks.Audio>reply(audio -> {
            source = audio;
            chrome.sourceInfo(project.title(), String.format(Locale.ROOT, "%s  ·  %,.0f Hz  ·  %s",
                    formatName(source), (double) source.rate(), time(source.ms())));
            position = Math.max(0, Math.min(position, source.ms() - 1));
            wave.audio(audio);
            wave.restoreWindow(restoredWaveStart, restoredWaveSpan);
            restoredWaveSpan = 0;
            updateActions();
            renderEditor();
            updateTimeline();
            setStatus("");
            schedulePreview();
        }));
        updateActions();
        renderEditor();
    }

    private static String formatName(StudioTasks.Audio audio) {
        String container = switch (audio.container().split(",", 2)[0]) {
            case "wav" -> "WAV";
            case "aiff" -> "AIFF";
            case "mov" -> "M4A / MP4";
            case "ogg" -> "Ogg";
            case "matroska" -> "MKV / WebM";
            default -> "";
        };
        String codec = audio.codec();
        if (!container.isEmpty()) return container;
        if (codec.startsWith("pcm_")) return "PCM";
        return switch (codec) {
            case "mp3" -> "MP3";
            case "aac" -> "AAC";
            case "alac" -> "ALAC";
            case "flac" -> "FLAC";
            case "opus" -> "Opus";
            case "vorbis" -> "Vorbis";
            default -> codec.isBlank() ? "音声" : codec.toUpperCase(Locale.ROOT);
        };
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
            options("Studio", new String[]{"プロジェクト一覧", "書き出し履歴", "外観"}, i -> { if (i == 0) projects(); else if (i == 1) exportHistory(); else tone.appearance(this); });
            return;
        }
        options("プロジェクト", new String[]{"プロジェクト一覧", "名前を変更", "複製", "すべての加工をリセット", "プロジェクトを削除", "書き出し履歴", "外観"},
                index -> {
                    switch (index) {
                        case 0 -> projects();
                        case 1 -> nameDialog("プロジェクト名", project.title(), value -> {
                            try {
                                project = store.save(new StudioProjectStore.Project(project.id(), project.uri(), value, history.current(), 0));
                                chrome.sourceInfo(value, meta.getText().toString());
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
                        case 6 -> tone.appearance(this);
                        default -> { }
                    }
                });
    }

    private void historyStep(boolean forward) {
        if (history == null) return;
        if (forward) history.redo(); else history.undo();
        edited(true);
    }

    void change(StudioSettings value, boolean rebuild) {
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
                setStatus(ready.render().peak() > -.1 ? "ピーク保護 " + fmt(ready.render().peak(), " dBFS") : "試聴を準備しました");
                updateActions();
                updateTimeline();
                if (page == Page.EFFECTS) panels.updateMeters();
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
        String matching = !match || clip == null ? "" : clip.matchMeasured() ? "（LUFS）"
                : Double.isFinite(clip.originalLufs()) && Double.isFinite(clip.processedLufs()) ? "（RMS）" : "";
        options("比較設定", new String[]{match ? "音量を揃える" + matching + " · オン" : "音量を揃える · オフ",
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

    void showPage(Page selected) {
        panelScroll[page.ordinal()] = chrome.editorScroll.getScrollY();
        page = selected;
        renderEditor();
    }

    private void renderEditor() {
        if (page.equals(tabs.getTag()) && editor.getChildCount() > 0) {
            panelScroll[page.ordinal()] = chrome.editorScroll.getScrollY();
        }
        if (!page.equals(tabs.getTag())) {
            tabs.setTag(page);
            tabs.removeAllViews();
            tabs.addView(ui.tabs(new String[]{"ボイス", "EQ", "エフェクト", "分析"}, page.ordinal(),
                    index -> showPage(Page.values()[index])));
        }
        editor.removeAllViews();
        pitchGraph = null;
        if (history == null) return;
        panels.render(page);
        int scroll = panelScroll[page.ordinal()];
        chrome.editorScroll.post(() -> chrome.editorScroll.scrollTo(0, scroll));
    }

    void analyze() {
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

    String pitch(double hz) {
        if (!Double.isFinite(hz)) return "—";
        return switch (pitchUnits) {
            case "Hz" -> fmt(hz, " Hz");
            case "日本式" -> VocalAnalyzer.japanese(hz);
            case "cent" -> VocalAnalyzer.note(hz) + " " + fmt(VocalAnalyzer.cents(hz), " ¢");
            default -> VocalAnalyzer.note(hz);
        };
    }

    void saveAnalysis() {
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

    private void scrubTimeline(int ms) {
        if (source == null) return;
        clock.setText(time(ms < 0 ? position : ms) + " / " + time(source.ms()));
        if (pitchGraph != null) pitchGraph.position(ms < 0 ? position : ms);
    }

    private void updateTimeline() {
        if (source == null) return;
        if (!wave.interacting()) scrubTimeline(-1);
        var settings = history.current();
        wave.positions(position, settings.startMs(), settings.endMs(), loop, transport.playing());
    }

    private void updateActions() {
        if (chrome == null) return;
        chrome.renderTransport(source != null, transport.playing() || pendingPlay, loop, wet, index -> setWet(index == 1));
        chrome.undo.setEnabled(history != null && history.canUndo());
        chrome.redo.setEnabled(history != null && history.canRedo());
        chrome.presets.setEnabled(history != null);
    }

    void options(String title, String[] labels, IntConsumer selected) { ui.sheetOptions(title, labels, selected); }

    void editDialog(String title, View fields, Runnable confirm) {
        ui.sheet(title, fields, () -> {
            try { confirm.run(); return true; }
            catch (Exception failure) { toast(failure.getMessage()); return false; }
        });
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
        if (chrome != null) chrome.cancel.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private void setStatus(String value) {
        if (status == null || value.equals(lastMessage)) return;
        lastMessage = value;
        status.setText(value);
        status.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }
    private void toast(String message) { Toast.makeText(this, message == null ? "設定を確認してください。" : message, Toast.LENGTH_SHORT).show(); }

    EditText field(String label, String value, boolean number) {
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

    StudioSettings settings() { return history.current(); }
    StudioTasks.Audio audio() { return source; }
    StudioTasks.Comparison analysis() { return analysis; }
    StudioTasks.Clip previewClip() { return clip; }
    int currentPosition() { return position; }
    void pitchGraph(StudioGraphs.Pitch graph) { pitchGraph = graph; }
    int eqBand() { return eqBand; }
    void eqBand(int value) { eqBand = value; }
    boolean selectedAnalysis() { return selectedAnalysis; }
    void selectedAnalysis(boolean value) { selectedAnalysis = value; }
    boolean compareAnalysis() { return compareAnalysis; }
    void compareAnalysis(boolean value) { compareAnalysis = value; }
    boolean showAnalysisDetails() { return showAnalysisDetails; }
    void showAnalysisDetails(boolean value) { showAnalysisDetails = value; }
    String pitchUnits() { return pitchUnits; }
    void pitchUnits(String value) { pitchUnits = value; renderEditor(); }
    EffectChain.Kind monitor() { return monitor; }
    void monitor(EffectChain.Kind value) { monitor = value; preview(true); }
    void seekTo(int ms) { moveTo(ms, transport.playing()); }

    private Button button(String label, boolean emphasis, Runnable action) {
        return ui.button(label, emphasis ? ToneUi.Role.PRIMARY : ToneUi.Role.SECONDARY, action);
    }
    private LinearLayout column() { return ui.column(); }
    private void add(LinearLayout to, View child, int top) { ui.add(to, child, top); }
    private int dp(int value) { return ui.dp(value); }
    private static String time(int millis) {
        int seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
    static String scaled(int value, int scale) {
        return scale == 1 ? Integer.toString(value) : String.format(Locale.ROOT, scale == 10 ? "%.1f" : "%.2f", value / (double) scale);
    }
    static String fmt(double value, String unit) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.1f%s", value, unit) : "—";
    }
    static int parse(EditText input, int scale, int low, int high) {
        double value = Double.parseDouble(input.getText().toString().trim().replace(',', '.')) * scale;
        if (!Double.isFinite(value) || value < low - 1e-6 || value > high + 1e-6) {
            throw new IllegalArgumentException(input.getContentDescription() + " の入力範囲 " + scaled(low, scale) + "〜" + scaled(high, scale));
        }
        return (int) Math.round(value);
    }
}
