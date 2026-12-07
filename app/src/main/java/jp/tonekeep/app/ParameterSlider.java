package jp.tonekeep.app;

import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;

import java.util.function.IntConsumer;

import static jp.tonekeep.app.StudioActivity.parse;
import static jp.tonekeep.app.StudioActivity.scaled;

final class ParameterSlider {
    record Spec(String name, String unit, int scale, int min, int max, int reset) {
        String format(int value) { return scaled(value, scale) + " " + unit; }
    }

    private ParameterSlider() { }

    static void add(StudioActivity activity, ToneUi ui, LinearLayout parent, Spec spec, int value, IntConsumer update) {
        var slider = new SeekBar(activity);
        slider.setMax(spec.max() - spec.min());
        slider.setProgress(value - spec.min());
        slider.setContentDescription(spec.name() + " (" + spec.unit() + ")");
        ui.slider(slider);

        var header = ui.row();
        ui.weight(header, ui.heading(spec.name(), 15));
        var readout = ui.button(spec.format(value), ToneUi.Role.TEXT,
                () -> input(activity, ui, spec, slider, update));
        readout.setContentDescription(spec.name() + "の数値を入力");
        header.addView(readout);
        header.addView(ui.icon(UiIcon.Kind.RETRY, spec.name() + "をリセット",
                () -> apply(slider, spec, spec.reset(), update)));
        ui.add(parent, header, 4);
        ui.add(parent, slider, 0);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean dragging;
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean byUser) {
                int next = progress + spec.min();
                readout.setText(spec.format(next));
                if (byUser && !dragging) update.accept(next);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                update.accept(bar.getProgress() + spec.min());
            }
        });
    }

    private static void input(StudioActivity activity, ToneUi ui, Spec spec, SeekBar slider, IntConsumer update) {
        var row = ui.row();
        var field = activity.field(spec.name() + " (" + spec.unit() + ")",
                scaled(slider.getProgress() + spec.min(), spec.scale()), true);
        ui.weight(row, field);
        row.addView(ui.icon(UiIcon.Kind.MINUS, spec.name() + "を下げる", () -> step(field, spec, -1)));
        row.addView(ui.icon(UiIcon.Kind.PLUS, spec.name() + "を上げる", () -> step(field, spec, 1)));
        activity.editDialog(spec.name() + " · " + spec.format(spec.min()) + " 〜 " + spec.format(spec.max()), row,
                () -> apply(slider, spec, parse(field, spec.scale(), spec.min(), spec.max()), update));
    }

    private static void step(EditText field, Spec spec, int direction) {
        try {
            int next = parse(field, spec.scale(), spec.min(), spec.max()) + direction;
            next = Math.max(spec.min(), Math.min(spec.max(), next));
            field.setText(scaled(next, spec.scale()));
        } catch (IllegalArgumentException invalid) {
            field.setError(invalid.getMessage());
        }
    }

    private static void apply(SeekBar slider, Spec spec, int value, IntConsumer update) {
        slider.setProgress(value - spec.min());
        update.accept(value);
    }
}
