package jp.tonekeep.app;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** Fixed timeline and transport, with an independently scrolling editor. */
final class StudioChrome {
    record Actions(Runnable back, Runnable undo, Runnable redo, Runnable menu, Runnable source, Runnable range,
                   Runnable play, Runnable loop, Runnable compare, Runnable cancel, Runnable presets, Runnable export,
                   IntConsumer seek, IntConsumer scrub, StudioGraphs.Range selection) { }

    final LinearLayout root, tabs, editor;
    final ScrollView editorScroll;
    final StudioGraphs.Wave wave;
    final ImageButton undo, redo, play, loop, cancel;
    final TextView title, metadata, clock, status;
    final Button presets;
    private final ToneUi ui;
    private final LinearLayout comparison;
    private final ImageButton fold, range, compare;
    private final boolean split;
    private boolean folded;

    StudioChrome(Activity activity, ToneUi ui, Actions actions, IntConsumer audition) {
        this.ui = ui;
        var config = activity.getResources().getConfiguration();
        split = config.screenWidthDp >= 820 || config.screenWidthDp >= 570 && config.screenWidthDp > config.screenHeightDp;
        root = ui.column();
        root.setBackgroundColor(ui.tone.bg());

        LinearLayout header = ui.row();
        header.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        header.addView(ui.icon(UiIcon.Kind.BACK, "戻る", actions.back));
        header.addView(ui.heading("Studio", 20), new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(undo = ui.icon(UiIcon.Kind.UNDO, "元に戻す", actions.undo));
        header.addView(redo = ui.icon(UiIcon.Kind.REDO, "やり直す", actions.redo));
        header.addView(ui.icon(UiIcon.Kind.MORE, "プロジェクト操作", actions.menu));
        root.addView(header);
        ui.line(root);

        LinearLayout timeline = ui.column();
        timeline.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), 0);
        var sourceBar = ui.row();
        LinearLayout source = ui.row();
        source.setMinimumHeight(ui.dp(48));
        source.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        source.setBackground(ui.ripple(android.graphics.Color.TRANSPARENT, 8));
        source.setOnClickListener(v -> actions.source.run());
        source.setContentDescription("音源を切り替える");
        var file = ui.symbol(UiIcon.Kind.MUSIC, ui.tone.accent(), 22);
        var fileBounds = (LinearLayout.LayoutParams) file.getLayoutParams();
        fileBounds.setMarginEnd(ui.dp(8));
        source.addView(file, fileBounds);
        LinearLayout labels = ui.column();
        title = ui.text("音源を選択", 15, ui.tone.text(), true);
        title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END);
        metadata = ui.text("", 12, ui.tone.secondary(), false);
        metadata.setVisibility(View.GONE);
        labels.addView(title); labels.addView(metadata);
        source.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        source.addView(ui.symbol(UiIcon.Kind.DOWN, ui.tone.secondary(), 15));
        sourceBar.addView(source, new LinearLayout.LayoutParams(0, -2, 1));
        sourceBar.addView(range = ui.icon(UiIcon.Kind.RANGE, "編集範囲", actions.range));
        sourceBar.addView(fold = ui.icon(UiIcon.Kind.WAVE, "波形を折りたたむ", () -> fold(!folded)));
        timeline.addView(sourceBar);

        wave = new StudioGraphs.Wave(activity, ui.tone.graph(), actions.seek, actions.scrub, actions.selection);
        wave.setBackground(ui.shape(ui.tone.surface(), 8));
        wave.setClipToOutline(true);
        int waveHeight = split && config.screenHeightDp < 420 ? 92 : config.screenHeightDp < 700 ? 100 : 120;
        var waveBounds = new LinearLayout.LayoutParams(-1, ui.dp(waveHeight));
        waveBounds.topMargin = ui.dp(4);
        timeline.addView(wave, waveBounds);

        LinearLayout info = ui.row();
        info.setMinimumHeight(ui.dp(24));
        info.setPadding(ui.dp(4), 0, 0, 0);
        clock = ui.text("0:00 / 0:00", 12, ui.tone.secondary(), false);
        clock.setTypeface(android.graphics.Typeface.MONOSPACE);
        info.addView(clock);
        status = ui.text("", 12, ui.tone.secondary(), false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPaddingRelative(ui.dp(8), 0, 0, 0);
        info.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        info.addView(cancel = ui.icon(UiIcon.Kind.CLOSE, "処理を中止", actions.cancel));
        cancel.setVisibility(View.GONE);
        timeline.addView(info);

        LinearLayout transport = ui.row();
        play = ui.radioIcon(UiIcon.Kind.PLAY_SOLID, "再生", actions.play);
        transport.addView(play);
        comparison = ui.row();
        var segments = new LinearLayout.LayoutParams(0, -2, 1);
        segments.setMarginStart(ui.dp(8));
        transport.addView(comparison, segments);
        transport.addView(loop = ui.icon(UiIcon.Kind.REPEAT, "ループ", actions.loop));
        transport.addView(compare = ui.icon(UiIcon.Kind.COMPARE, "比較設定", actions.compare));
        timeline.addView(transport);

        LinearLayout editing = ui.column();
        tabs = ui.column();
        editing.addView(tabs);
        ui.line(editing);
        editorScroll = new ScrollView(activity);
        editorScroll.setFillViewport(false);
        editorScroll.setClipToPadding(false);
        editor = ui.column();
        editor.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16));
        editorScroll.addView(editor, new FrameLayout.LayoutParams(-1, -2));
        editing.addView(editorScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        if (split) {
            LinearLayout workspace = ui.row();
            workspace.setGravity(Gravity.TOP);
            ScrollView monitor = new ScrollView(activity);
            monitor.addView(timeline, new FrameLayout.LayoutParams(-1, -2));
            workspace.addView(monitor, new LinearLayout.LayoutParams(0, -1, config.screenWidthDp >= 900 ? 0.39f : 0.46f));
            View separator = new View(activity);
            separator.setBackgroundColor(ui.tone.divider());
            workspace.addView(separator, new LinearLayout.LayoutParams(ui.dp(1), -1));
            workspace.addView(editing, new LinearLayout.LayoutParams(0, -1, config.screenWidthDp >= 900 ? 0.61f : 0.54f));
            root.addView(workspace, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(timeline);
            root.addView(editing, new LinearLayout.LayoutParams(-1, 0, 1));
        }

        ui.line(root);
        LinearLayout actionsBar = ui.row();
        actionsBar.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
        var spacer = new View(activity);
        actionsBar.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1));
        actionsBar.addView(presets = ui.button("プリセット", ToneUi.Role.TEXT, actions.presets));
        Button export = ui.button("書き出し", ToneUi.Role.PRIMARY, actions.export);
        var exportBounds = new LinearLayout.LayoutParams(-2, -2);
        exportBounds.setMarginStart(ui.dp(8));
        actionsBar.addView(export, exportBounds);
        root.addView(actionsBar);

        renderTransport(false, false, false, true, audition);
    }

    void renderTransport(boolean available, boolean playing, boolean looping, boolean processed, IntConsumer audition) {
        play.setEnabled(available);
        range.setEnabled(available);
        loop.setEnabled(available);
        compare.setEnabled(available);
        int playKey = (available ? 2 : 0) + (playing ? 1 : 0);
        if (!Integer.valueOf(playKey).equals(play.getTag())) {
            play.setTag(playKey);
            ui.iconState(play, playing ? UiIcon.Kind.PAUSE_SOLID : UiIcon.Kind.PLAY_SOLID, playing ? "一時停止" : "再生", available);
        }
        if (!Boolean.valueOf(looping).equals(loop.getTag())) {
            loop.setTag(looping);
            ui.iconState(loop, UiIcon.Kind.REPEAT, looping ? "ループを解除" : "ループ", looping);
        }
        int key = (available ? 2 : 0) + (processed ? 1 : 0);
        if (!Integer.valueOf(key).equals(comparison.getTag())) {
            comparison.setTag(key);
            comparison.removeAllViews();
            LinearLayout segments = ui.segments(new String[]{"原音", "加工後"}, processed ? 1 : 0, index -> {
                if (available) audition.accept(index);
            });
            segments.setAlpha(available ? 1 : .55f);
            if (!available) for (int i = 0; i < segments.getChildCount(); i++)
                ((FrameLayout) segments.getChildAt(i)).getChildAt(0).setEnabled(false);
            comparison.addView(segments, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    void sourceInfo(String name, String description) {
        title.setText(name);
        metadata.setText(description);
        metadata.setVisibility(description.isBlank() ? View.GONE : View.VISIBLE);
        ((View) title.getParent().getParent()).setContentDescription("音源を切り替える " + name + " " + description);
    }

    void fold(boolean value) {
        folded = value;
        wave.setVisibility(value ? View.GONE : View.VISIBLE);
        ui.iconState(fold, UiIcon.Kind.WAVE, value ? "波形を表示" : "波形を折りたたむ", !value);
    }

    boolean folded() { return folded; }
}
