package jp.tonekeep.app;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.PitchCorrection;
import jp.tonekeep.app.studio.model.StudioSettings;
import jp.tonekeep.app.studio.model.StudioSettings.Voice;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.ToDoubleFunction;

import static jp.tonekeep.app.StudioActivity.fmt;
import static jp.tonekeep.app.StudioActivity.parse;
import static jp.tonekeep.app.StudioActivity.scaled;
import static jp.tonekeep.app.ToneUi.Role.TEXT;

final class StudioPanels {
    private final StudioActivity activity;
    private final ToneUi ui;
    private final LinearLayout editor;
    private final EnumMap<EffectChain.Kind, TextView> meters = new EnumMap<>(EffectChain.Kind.class);

    StudioPanels(StudioActivity activity, ToneUi ui, LinearLayout editor) {
        this.activity = activity;
        this.ui = ui;
        this.editor = editor;
    }

    void render(StudioActivity.Page page) {
        meters.clear();
        switch (page) {
            case VOICE -> voice();
            case EQ -> eq();
            case EFFECTS -> effects();
            case ANALYSIS -> analysis();
        }
    }

    private void voice() {
        var v = activity.settings().voice();
        parameter("ピッチ", "半音", 10, -120, 120, v.pitchTenths(), 0,
                n -> changeVoice(n, null, null, null, null));
        ui.line(editor);
        ui.add(editor, ui.heading("フォルマント", 15), 12);
        ui.add(editor, ui.segments(new String[]{"保持", "連動", "カスタム"}, v.mode().ordinal(),
                i -> changeVoice(null, StudioSettings.Formants.values()[i], null, null, null)), 4);
        if (v.mode() == StudioSettings.Formants.CUSTOM) {
            parameter("フォルマント", "半音相当", 10, -60, 60, v.formantTenths(), 0,
                    n -> changeVoice(null, null, n, null, null));
        }
        ui.line(editor);
        parameter(v.varispeed() ? "速度" : "テンポ", "%", 1, 50, 200, v.tempoPercent(), 100,
                n -> changeVoice(null, null, null, n, null));
        ui.line(editor);
        editor.addView(ui.settingsRow("速度の詳細", v.varispeed() ? "通常速度" : "ピッチを維持", null, () -> {
            var mode = toggle("速度とピッチを連動", activity.settings().voice().varispeed(), ignored -> { });
            activity.editDialog("速度の詳細", mode, () -> changeVoice(null, null, null, null, mode.isChecked()));
        }));
        ui.line(editor);
        editor.addView(ui.settingsRow("ピッチ補正", activity.settings().correction().enabled() ? "有効" : "無効",
                null, this::correction));
    }

    private void parameter(String name, String unit, int scale, int min, int max, int value, int reset, IntConsumer update) {
        ParameterSlider.add(activity, ui, editor, new ParameterSlider.Spec(name, unit, scale, min, max, reset), value, update);
    }

    private void changeVoice(Integer pitch, StudioSettings.Formants mode, Integer formant, Integer tempo, Boolean speed) {
        var settings = activity.settings();
        var old = settings.voice();
        activity.change(settings.withVoice(new Voice(pitch == null ? old.pitchTenths() : pitch, mode == null ? old.mode() : mode,
                formant == null ? old.formantTenths() : formant, tempo == null ? old.tempoPercent() : tempo,
                speed == null ? old.varispeed() : speed)), mode != null || speed != null);
    }

    private void correction() {
        var current = activity.settings().correction();
        var fields = ui.column();
        var enabled = toggle("単音ボーカルの補正を有効にする", current.enabled(), ignored -> { });
        fields.addView(enabled);
        var scale = new PitchCorrection.Scale[]{current.scale()};
        int[] key = {current.key()};
        var scales = new String[]{"クロマチック", "メジャー", "マイナー"};
        var keys = new String[]{"C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"};
        var selection = ui.row();
        choice(selection, "スケール", scales, scale[0].ordinal(), i -> scale[0] = PitchCorrection.Scale.values()[i]);
        choice(selection, "キー", keys, key[0], i -> key[0] = i);
        fields.addView(selection);
        var strength = field(fields, "補正強度 (%)", current.strength(), 1);
        var retune = field(fields, "補正速度 (ms)", current.retuneMs(), 1);
        var tolerance = field(fields, "許容偏差 (cent)", current.toleranceCents(), 1);
        var vibrato = toggle("ビブラート保持", current.keepVibrato(), ignored -> { });
        var formants = toggle("フォルマント保持", current.preserveFormants(), ignored -> { });
        var selected = toggle("選択区間だけを補正", current.selectedOnly(), ignored -> { });
        fields.addView(vibrato);
        fields.addView(formants);
        fields.addView(selected);
        activity.editDialog("ピッチ補正", fields, () -> {
            var settings = activity.settings();
            if (enabled.isChecked() && selected.isChecked() && settings.endMs() == 0) {
                throw new IllegalArgumentException("編集範囲から補正する区間を選択してください。");
            }
            activity.change(settings.withCorrection(new PitchCorrection(enabled.isChecked(), scale[0], key[0],
                    parse(strength, 1, 0, 100), parse(retune, 1, 10, 500), parse(tolerance, 1, 0, 50),
                    vibrato.isChecked(), formants.isChecked(), selected.isChecked())), true);
        });
    }

    private void eq() {
        var eq = activity.settings().effects().get(EffectChain.Kind.EQ);
        int index = activity.eqBand();
        var controls = ui.row();
        ui.weight(controls, toggle("EQ を有効にする", eq.enabled(), on -> changeEffect(eq.enabled(on), true)));
        controls.addView(ui.button("プリセット", TEXT, () -> activity.options("EQ プリセット",
                EffectChain.EQ_PRESETS.toArray(new String[0]), i ->
                        changeEffect(EffectChain.eqPreset(EffectChain.EQ_PRESETS.get(i)).get(EffectChain.Kind.EQ), true))));
        editor.addView(controls);
        int rate = activity.audio() == null ? 48000 : activity.audio().rate();
        var graph = new StudioGraphs.Eq(activity, ui.tone.graph(), rate, eq, index, (i, hz, gain) -> {
            activity.eqBand(i);
            var band = eq.bands().get(i);
            var changed = eq.withBand(i, new EffectChain.Band(band.filter(), hz, gain, band.qHundredths(), band.enabled()));
            if (changed.equals(eq)) refresh(StudioActivity.Page.EQ);
            else changeEffect(changed, true);
        });
        editor.addView(graph, new LinearLayout.LayoutParams(-1, ui.dp(160)));
        String[] labels = new String[eq.bands().size()];
        for (int i = 0; i < labels.length; i++) labels[i] = Integer.toString(i + 1);
        var bands = ui.tabs(labels, index, i -> {
            activity.eqBand(i);
            refresh(StudioActivity.Page.EQ);
        });
        for (int i = 0; i < bands.getChildCount(); i++) {
            ((android.view.ViewGroup) bands.getChildAt(i)).getChildAt(0).setContentDescription("EQ バンド " + (i + 1));
        }
        editor.addView(bands);
        var b = eq.bands().get(index);
        editor.addView(ui.settingsRow("バンド " + (index + 1) + " · " + bandName(b.filter()),
                b.hz() + " Hz  ·  " + scaled(b.gainTenths(), 10) + " dB  ·  Q " + scaled(b.qHundredths(), 100)
                        + (b.enabled() ? "" : "  ·  無効"), null, () -> bandDialog(index)));
    }

    private static String bandName(EffectChain.Filter type) {
        return switch (type) {
            case BELL -> "ベル";
            case LOW_SHELF -> "ローシェルフ";
            case HIGH_SHELF -> "ハイシェルフ";
            case HIGH_PASS -> "ハイパス";
            case LOW_PASS -> "ローパス";
            case NOTCH -> "ノッチ";
        };
    }

    private void bandDialog(int index) {
        var eq = activity.settings().effects().get(EffectChain.Kind.EQ);
        var band = eq.bands().get(index);
        var choices = EffectChain.Filter.values();
        var labels = new String[choices.length];
        for (int i = 0; i < choices.length; i++) labels[i] = bandName(choices[i]);
        var type = new EffectChain.Filter[]{band.filter()};
        var fields = ui.column();
        choice(fields, "フィルター形式", labels, type[0].ordinal(), i -> type[0] = choices[i]);
        var enabled = toggle("バンドを有効にする", band.enabled(), ignored -> { });
        fields.addView(enabled);
        var hz = field(fields, "周波数 (Hz)", band.hz(), 1);
        var gain = field(fields, "ゲイン (dB)", band.gainTenths(), 10);
        var q = field(fields, "Q", band.qHundredths(), 100);
        activity.editDialog("EQ バンド " + (index + 1), fields, () -> changeEffect(eq.withBand(index,
                new EffectChain.Band(type[0], parse(hz, 1, 20, 20000), parse(gain, 10, -240, 240),
                        parse(q, 100, 10, 2000), enabled.isChecked())), true));
    }

    private void effects() {
        var chain = activity.settings().effects();
        var rows = new ArrayList<View>();
        for (int i = 0; i < chain.items().size(); i++) {
            int index = i;
            var effect = chain.items().get(i);
            var kind = effect.kind();
            var row = ui.row();
            var grip = ui.icon(UiIcon.Kind.GRIP, kind.label + "を並び替える", () -> reorderMenu(index, rows.size()));
            row.addView(grip);
            var detail = ui.settingsRow(kind.label, effect.enabled() ? "有効" : "バイパス", null, () -> {
                if (kind == EffectChain.Kind.EQ) activity.showPage(StudioActivity.Page.EQ);
                else effectDialog(activity.settings().effects().get(kind));
            });
            if (kind == EffectChain.Kind.COMPRESSOR || kind == EffectChain.Kind.DEESSER) {
                var labels = (LinearLayout) detail.getChildAt(0);
                meters.put(kind, (TextView) labels.getChildAt(1));
            }
            ui.weight(row, detail);
            var enabled = toggle("", effect.enabled(), on -> changeEffect(activity.settings().effects().get(kind).enabled(on), true));
            enabled.setContentDescription(kind.label + "を有効にする");
            row.addView(enabled);
            rows.add(row);
            editor.addView(row);
            ui.line(editor);
            drag(grip, row, rows, index);
        }
        updateMeters();
    }

    private void drag(View grip, View row, List<View> rows, int index) {
        grip.setOnTouchListener(new View.OnTouchListener() {
            private final int slop = ViewConfiguration.get(activity).getScaledTouchSlop();
            private float start;
            private boolean moved;
            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        start = event.getRawY();
                        moved = false;
                        row.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        float distance = event.getRawY() - start;
                        moved |= Math.abs(distance) > slop;
                        if (moved) {
                            row.setBackgroundColor(ui.tone.surface());
                            row.setTranslationZ(ui.dp(4));
                            float lower = rows.get(0).getTop() - row.getTop();
                            float upper = rows.get(rows.size() - 1).getBottom() - row.getBottom();
                            row.setTranslationY(Math.max(lower, Math.min(upper, distance)));
                        }
                    }
                    case MotionEvent.ACTION_UP -> {
                        if (!moved) view.performClick();
                        else {
                            float center = row.getY() + row.getHeight() / 2f;
                            int target = index;
                            float distance = Float.MAX_VALUE;
                            for (int i = 0; i < rows.size(); i++) {
                                var candidate = rows.get(i);
                                float delta = Math.abs(center - candidate.getTop() - candidate.getHeight() / 2f);
                                if (delta < distance) { distance = delta; target = i; }
                            }
                            clear();
                            reorder(index, target);
                        }
                        if (!moved) clear();
                    }
                    case MotionEvent.ACTION_CANCEL -> clear();
                    default -> { }
                }
                return true;
            }
            private void clear() {
                row.setTranslationY(0);
                row.setTranslationZ(0);
                row.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                row.getParent().requestDisallowInterceptTouchEvent(false);
            }
        });
    }

    private void reorderMenu(int from, int count) {
        var labels = new ArrayList<String>();
        var positions = new ArrayList<Integer>();
        for (int i = 0; i < count; i++) {
            if (i == from) continue;
            var kind = activity.settings().effects().items().get(i).kind();
            labels.add((i + 1) + " · " + kind.label + (i < from ? " の前" : " の後"));
            positions.add(i);
        }
        activity.options("処理順を変更", labels.toArray(new String[0]), i -> reorder(from, positions.get(i)));
    }

    private void reorder(int from, int to) {
        if (from == to) return;
        var settings = activity.settings();
        activity.change(settings.withEffects(settings.effects().move(from, to)), true);
    }

    void updateMeters() {
        var clip = activity.previewClip();
        meters.forEach((kind, status) -> {
            var meter = clip == null ? null : clip.render().meters().get(kind);
            boolean enabled = activity.settings().effects().get(kind).enabled();
            status.setText(!enabled ? "バイパス" : meter == null ? "有効"
                    : fmt(meter.inputDb(), " → ") + fmt(meter.outputDb(), " dBFS")
                    + "\nゲインリダクション " + fmt(meter.reductionDb(), " dB"));
        });
    }

    private void changeEffect(EffectChain.Effect effect, boolean rebuild) {
        var current = activity.settings();
        activity.change(current.withEffects(current.effects().replace(effect)), rebuild);
    }

    private void effectDialog(EffectChain.Effect effect) {
        var fields = ui.column();
        var inputs = new ArrayList<ParameterEditor>();
        for (int i = 0; i < effect.values().size(); i++) {
            inputs.add(effectParameter(fields, effect.kind(), i, effect.value(i)));
        }
        if (effect.kind() == EffectChain.Kind.DENOISE) {
            var monitor = toggle("除去するノイズを試聴", activity.monitor() == effect.kind(), checked -> {
                var current = activity.settings().effects().get(effect.kind());
                if (checked && !current.enabled()) changeEffect(current.enabled(true), true);
                activity.monitor(checked ? effect.kind() : null);
            });
            fields.addView(monitor);
        }
        fields.addView(ui.button("設定をリセット", TEXT, () -> {
            var defaults = EffectChain.Effect.defaults(effect.kind());
            for (int i = 0; i < inputs.size(); i++) inputs.get(i).write().accept(defaults.value(i));
        }));
        activity.editDialog(effect.kind().label, fields, () -> {
            var values = new ArrayList<Integer>();
            for (var input : inputs) values.add(input.read().getAsInt());
            changeEffect(new EffectChain.Effect(effect.kind(), true, values, effect.bands()), true);
        });
    }

    private record ParameterEditor(IntSupplier read, IntConsumer write) { }

    private ParameterEditor effectParameter(LinearLayout fields, EffectChain.Kind kind, int index, int value) {
        var p = kind.parameters.get(index);
        if (kind == EffectChain.Kind.REVERB && index == 0) {
            return parameterChoice(fields, "空間タイプ", new String[]{"ルーム", "スタジオ", "ホール", "プレート"},
                    new int[]{0, 1, 2, 3}, value);
        }
        if (kind == EffectChain.Kind.NORMALIZE && index == 0) {
            return parameterChoice(fields, "基準", new String[]{"ピーク", "ラウドネス (LUFS)"}, new int[]{0, 1}, value);
        }
        if (kind == EffectChain.Kind.DENOISE && index == 3) {
            return parameterChoice(fields, "ハム除去", new String[]{"無効", "50 Hz", "60 Hz"}, new int[]{0, 50, 60}, value);
        }
        if (kind == EffectChain.Kind.STEREO && index == 2) {
            var mono = toggle("モノラルに変換", value != 0, ignored -> { });
            fields.addView(mono);
            return new ParameterEditor(() -> mono.isChecked() ? 1 : 0, v -> mono.setChecked(v != 0));
        }
        String label = switch (p.label()) {
            case "Threshold" -> "しきい値";
            case "Attack" -> "アタック";
            case "Release" -> "リリース";
            case "Knee" -> "ニー";
            case "Makeup" -> "メイクアップゲイン";
            case "Ratio" -> "圧縮比";
            case "Decay" -> "減衰時間";
            case "Pre-delay" -> "プリディレイ";
            case "Wet" -> "エフェクト音の割合";
            case "Damping" -> "高域の減衰";
            case "Delay" -> "ディレイ時間";
            case "Feedback" -> "フィードバック";
            case "BPM (0 = ms)" -> "テンポ同期・0 で時間指定";
            default -> p.label();
        };
        var input = field(fields, label + (p.unit().isBlank() ? "" : " (" + p.unit() + ")"), value, 1);
        return new ParameterEditor(() -> parse(input, 1, p.min(), p.max()), n -> input.setText(scaled(n, 1)));
    }

    private ParameterEditor parameterChoice(LinearLayout fields, String label, String[] options, int[] values, int value) {
        var button = ui.button("", TEXT, () -> { });
        button.setContentDescription(label);
        int[] current = {0};
        IntConsumer select = i -> {
            current[0] = i;
            button.setText(options[i]);
        };
        IntConsumer selectValue = requested -> {
            for (int i = 0; i < values.length; i++) if (values[i] == requested) { select.accept(i); return; }
        };
        selectValue.accept(value);
        button.setOnClickListener(v -> activity.options(label, options, select));
        ui.add(fields, ui.text(label, 13, ui.tone.secondary(), false), 8);
        fields.addView(button);
        return new ParameterEditor(() -> values[current[0]], selectValue);
    }

    private void analysis() {
        var data = activity.analysis();
        var controls = ui.row();
        ui.weight(controls, ui.heading("歌声分析", 16));
        controls.addView(ui.button(data == null ? "分析する" : "再分析", TEXT, activity::analyze));
        controls.addView(ui.icon(UiIcon.Kind.SETTINGS, "分析設定", this::analysisOptions));
        editor.addView(controls);
        if (data == null) return;
        var original = data.original();
        var processed = data.processed();
        var a = original.summary();
        var b = processed == null ? null : processed.summary();
        var extremes = ui.row();
        ui.weight(extremes, overview("最低音", activity.pitch(a.low()), b == null ? null : activity.pitch(b.low())));
        ui.weight(extremes, overview("最高音", activity.pitch(a.high()), b == null ? null : activity.pitch(b.high())));
        editor.addView(extremes);
        ui.line(editor);
        var sustained = ui.row();
        ui.weight(sustained, overview("安定最高音", activity.pitch(a.sustainedHigh()), b == null ? null : activity.pitch(b.sustainedHigh())));
        ui.weight(sustained, overview("主な音域", activity.pitch(a.common()), b == null ? null : activity.pitch(b.common())));
        editor.addView(sustained);

        var graph = new StudioGraphs.Pitch(activity, ui.tone.graph(), data, activity.pitchUnits(), activity::seekTo);
        activity.pitchGraph(graph);
        graph.position(activity.currentPosition());
        var graphTitle = ui.row();
        ui.weight(graphTitle, ui.heading("ピッチ", 14));
        if (b != null) {
            graphTitle.addView(ui.text("原音", 12, ui.tone.accent(), false));
            var processedLabel = ui.text("加工後", 12, ui.tone.signal(), false);
            processedLabel.setPaddingRelative(ui.dp(12), 0, 0, 0);
            graphTitle.addView(processedLabel);
        }
        ui.add(editor, graphTitle, 8);
        ui.add(editor, graph, 4);
        graph.getLayoutParams().height = ui.dp(152);
        if (!data.full()) ui.add(editor, ui.text("最大 5 分の範囲を表示中", 12, ui.tone.secondary(), false), 4);
        ui.line(editor);
        boolean expanded = activity.showAnalysisDetails();
        editor.addView(ui.settingsRow(expanded ? "詳細指標を閉じる" : "詳細指標", "", null, () -> {
            activity.showAnalysisDetails(!expanded);
            refresh(StudioActivity.Page.ANALYSIS);
        }));
        if (expanded) details(data);
        editor.addView(ui.button("分析結果を保存", TEXT, activity::saveAnalysis));
    }

    private void analysisOptions() {
        String[] units = {"音名", "Hz", "日本式", "cent"};
        var range = toggle("選択区間を分析", activity.selectedAnalysis(), ignored -> { });
        var compare = toggle("原音と加工後を比較", activity.compareAnalysis(), ignored -> { });
        var unit = new String[]{activity.pitchUnits()};
        var body = ui.column();
        choice(body, "ピッチの単位", units, Math.max(0, List.of(units).indexOf(unit[0])), i -> unit[0] = units[i]);
        body.addView(range);
        body.addView(compare);
        activity.editDialog("分析設定", body, () -> {
            activity.selectedAnalysis(range.isChecked());
            activity.compareAnalysis(compare.isChecked());
            activity.pitchUnits(unit[0]);
        });
    }

    private void details(StudioTasks.Comparison data) {
        var original = data.original();
        var processed = data.processed();
        var a = original.summary();
        var b = processed == null ? null : processed.summary();
        editor.addView(metric("持続音域（0.18 秒以上）", activity.pitch(a.sustainedLow()) + " 〜 " + activity.pitch(a.sustainedHigh()),
                b == null ? null : activity.pitch(b.sustainedLow()) + " 〜 " + activity.pitch(b.sustainedHigh())));
        editor.addView(metric("平均音 / 中央音 / 音域幅", pitchSummary(a), b == null ? null : pitchSummary(b)));
        editor.addView(metric("ロングトーン / 音程変動", stability(a), b == null ? null : stability(b)));
        editor.addView(metric("ビブラート", vibrato(a), b == null ? null : vibrato(b)));
        chart("音域分布", new StudioGraphs.Distribution(activity, ui.tone.graph(), data), 96);
        chart("音程偏差", new StudioGraphs.Trace(activity, ui.tone.graph(), data, true), 104);
        editor.addView(metric("ラウドネス / 音量変動", fmt(original.lufs(), " LUFS") + " / " + fmt(a.levelRange(), " dB"),
                b == null ? null : fmt(processed.lufs(), " LUFS") + " / " + fmt(b.levelRange(), " dB")));
        chart("音量の時系列", new StudioGraphs.Trace(activity, ui.tone.graph(), data, false), 104);
        editor.addView(metric("HNR 推定 / スペクトル傾斜", harmonic(a), b == null ? null : harmonic(b)));
        editor.addView(metric("フォルマント F1 / F2 / F3", formants(original), b == null ? null : formants(processed)));
        chart("スペクトル · LPC 包絡", new StudioGraphs.Spectrum(activity, ui.tone.graph(), data), 128);
        chart("フォルマントの時系列", new StudioGraphs.Formants(activity, ui.tone.graph(), data), 136);
    }

    private String pitchSummary(VocalAnalyzer.Summary s) {
        return activity.pitch(s.average()) + " / " + activity.pitch(s.median()) + " / " + fmt(s.span(), " 半音");
    }
    private static String stability(VocalAnalyzer.Summary s) { return fmt(s.longToneSeconds(), " 秒") + " / " + fmt(s.stabilityCents(), " ¢"); }
    private static String vibrato(VocalAnalyzer.Summary s) { return fmt(s.vibratoHz(), " Hz") + " / " + fmt(s.vibratoCents(), " ¢"); }
    private static String harmonic(VocalAnalyzer.Summary s) { return fmt(s.hnr(), " dB") + " / " + fmt(s.tilt(), " dB/oct"); }

    private static String formants(VocalAnalyzer.Result result) {
        var values = new ArrayList<String>();
        for (ToDoubleFunction<VocalAnalyzer.Frame> get : List.<ToDoubleFunction<VocalAnalyzer.Frame>>of(
                VocalAnalyzer.Frame::f1, VocalAnalyzer.Frame::f2, VocalAnalyzer.Frame::f3)) {
            var hz = result.frames().stream().mapToDouble(get).filter(Double::isFinite).sorted().toArray();
            values.add(hz.length == 0 ? "—" : Math.round(hz[hz.length / 2]) + " Hz");
        }
        return String.join(" / ", values);
    }

    private LinearLayout overview(String label, String original, String processed) {
        var cell = ui.column();
        cell.setPadding(0, ui.dp(6), ui.dp(4), ui.dp(6));
        cell.addView(ui.text(label, 12, ui.tone.secondary(), false));
        var values = ui.row();
        if (processed == null) values.addView(ui.text(original, 15, ui.tone.text(), true));
        else {
            ui.weight(values, ui.text(original, 15, ui.tone.text(), true));
            ui.weight(values, ui.text(processed, 15, ui.tone.signal(), true));
        }
        cell.addView(values);
        return cell;
    }

    private LinearLayout metric(String label, String original, String processed) {
        var cell = ui.column();
        cell.setPadding(0, ui.dp(6), ui.dp(4), ui.dp(6));
        cell.addView(ui.text(label, 12, ui.tone.secondary(), false));
        cell.addView(ui.text(original, 15, ui.tone.text(), true));
        if (processed != null) cell.addView(ui.text(processed, 13, ui.tone.signal(), false));
        return cell;
    }

    private void chart(String label, View graph, int height) {
        ui.add(editor, ui.heading(label, 14), 12);
        ui.add(editor, graph, 4);
        graph.getLayoutParams().height = ui.dp(height);
    }

    private void refresh(StudioActivity.Page page) { activity.showPage(page); }

    private void choice(LinearLayout parent, String label, String[] choices, int selected, IntConsumer apply) {
        var button = ui.button(choices[selected], TEXT, () -> { });
        button.setContentDescription(label);
        button.setOnClickListener(v -> activity.options(label, choices, i -> {
            apply.accept(i);
            button.setText(choices[i]);
        }));
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) ui.weight(parent, button);
        else parent.addView(button);
    }

    private Switch toggle(String label, boolean value, Consumer<Boolean> update) {
        var toggle = new Switch(activity);
        toggle.setText(label);
        ui.toggle(toggle);
        toggle.setChecked(value);
        toggle.setOnCheckedChangeListener((button, checked) -> update.accept(checked));
        return toggle;
    }

    private EditText field(LinearLayout parent, String label, int value, int scale) {
        ui.add(parent, ui.text(label, 13, ui.tone.secondary(), false), 8);
        var field = activity.field(label, scaled(value, scale), true);
        parent.addView(field);
        return field;
    }
}
