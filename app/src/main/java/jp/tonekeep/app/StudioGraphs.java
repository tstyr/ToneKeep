package jp.tonekeep.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.engine.Biquad;
import jp.tonekeep.app.studio.model.EffectChain;
import java.util.Locale;
import java.util.function.IntConsumer;

final class StudioGraphs {
    record Colors(int background, int grid, int text, int accent, int secondary) { }
    interface Range { void set(int start, int end); }

    private abstract static class Plot extends View {
        final Colors colors;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Plot(Context context, Colors colors, String label) {
            super(context);
            this.colors = colors;
            setContentDescription(label);
            setFocusable(true);
            setBackgroundColor(colors.background);
        }
        void line(Canvas canvas, float x, float y, float endX, float endY, int color, float width) {
            paint.setColor(color);
            paint.setStrokeWidth(width);
            paint.setStyle(Paint.Style.STROKE);
            canvas.drawLine(x, y, endX, endY, paint);
        }
        void label(Canvas canvas, String text, float x, float y) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(colors.text);
            paint.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity);
            canvas.drawText(text, x, y, paint);
        }
        void path(Canvas canvas, Path path, int color, float width) {
            paint.setColor(color);
            paint.setStrokeWidth(width);
            paint.setStyle(Paint.Style.STROKE);
            canvas.drawPath(path, paint);
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }

    static final class Wave extends Plot {
        private final IntConsumer seek;
        private final Range selected;
        private float[] values = new float[0];
        private int duration, position, rangeStart, rangeEnd, down;
        private boolean selecting;
        Wave(Context context, Colors colors, IntConsumer seek, Range selected) {
            super(context, colors, "波形。再生位置は下のスライダーでも変更できます。");
            this.seek = seek;
            this.selected = selected;
        }
        void audio(StudioTasks.Audio audio) {
            duration = audio == null ? 0 : audio.ms();
            values = audio == null ? new float[0] : audio.wave();
            invalidate();
        }
        void positions(int current, int from, int to) {
            position = current; rangeStart = from; rangeEnd = to; invalidate();
        }
        void selecting(boolean on) { selecting = on; }
        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), middle = h * .5f;
            for (int i = 1; i < 8; i++) line(canvas, w * i / 8, 0, w * i / 8, h, colors.grid, 1);
            line(canvas, 0, middle, w, middle, colors.grid, 1);
            if (duration <= 0) return;
            if (rangeEnd > rangeStart) {
                paint.setColor(colors.accent);
                paint.setAlpha(32);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRect(w * rangeStart / duration, 0, w * rangeEnd / duration, h, paint);
                paint.setAlpha(255);
            }
            int count = Math.min(values.length, Math.max(1, (int) w / 3));
            for (int i = 0; i < count; i++) {
                int from = i * values.length / count, to = (i + 1) * values.length / count;
                float amplitude = 0;
                for (int j = from; j < to; j++) amplitude = Math.max(amplitude, values[j]);
                float x = (i + .5f) * w / count, bar = amplitude * h * .46f + 1;
                line(canvas, x, middle - bar, x, middle + bar, colors.accent, 2);
            }
            float x = w * position / duration;
            line(canvas, x, 0, x, h, colors.secondary, 3);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (duration == 0) return false;
            int ms = Math.max(0, Math.min(duration - 1, (int) (event.getX() * duration / getWidth())));
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    down = ms;
                    if (selecting) getParent().requestDisallowInterceptTouchEvent(true);
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (selecting) positions(position, Math.min(ms, down), Math.max(ms, down));
                }
                case MotionEvent.ACTION_UP -> {
                    if (selecting && down != ms) selected.set(Math.min(ms, down), Math.max(ms, down));
                    else seek.accept(ms);
                    performClick();
                }
                default -> { }
            }
            return true;
        }
    }

    interface BandEdit { void update(int index, int hz, int tenths, boolean finished); }

    static final class Eq extends Plot {
        private final int rate;
        private final double max;
        private final BandEdit edit;
        private final EffectChain.Band[] bands;
        private final Biquad[] filters;
        private int dragging = -1;
        Eq(Context context, Colors colors, int rate, EffectChain.Effect eq, BandEdit edit) {
            super(context, colors, "フィルターの周波数応答。各バンドの数値は詳細から編集できます。");
            this.rate = rate;
            this.max = Math.min(20000, rate * .499);
            this.edit = edit;
            bands = eq.bands().toArray(new EffectChain.Band[0]);
            filters = new Biquad[bands.length];
            for (int i = 0; i < bands.length; i++) update(i);
        }
        private void update(int index) { filters[index] = Biquad.of(bands[index], rate); }
        private float x(double hz) { return (float) (Math.log(hz / 20) / Math.log(max / 20) * getWidth()); }
        private double freq(float x) { return 20 * Math.pow(max / 20, Math.max(0, Math.min(1, x / getWidth()))); }
        private float y(double db) { return (float) (getHeight() * (.5 - Math.max(-24, Math.min(24, db)) / 48)); }
        @Override protected void onDraw(Canvas canvas) {
            for (int db = -18; db <= 18; db += 6) line(canvas, 0, y(db), getWidth(), y(db), colors.grid, db == 0 ? 2 : 1);
            for (int hz : new int[]{50, 100, 200, 500, 1000, 2000, 5000, 10000}) {
                if (hz >= max) continue;
                float px = x(hz);
                line(canvas, px, 0, px, getHeight(), colors.grid, 1);
                if (hz == 100 || hz == 1000 || hz == 10000) label(canvas, hz >= 1000 ? (hz / 1000) + "k" : "" + hz, px + 2, getHeight() - 6);
            }
            Path path = new Path();
            for (int i = 0; i <= getWidth(); i += 2) {
                double db = 0, freq = freq(i);
                for (int j = 0; j < filters.length; j++) if (bands[j].enabled()) db += filters[j].db(freq, rate);
                if (i == 0) path.moveTo(i, y(db)); else path.lineTo(i, y(db));
            }
            path(canvas, path, colors.accent, 3);
            paint.setStyle(Paint.Style.FILL);
            for (var b : bands) {
                paint.setColor(b.enabled() ? colors.secondary : colors.text);
                canvas.drawCircle(x(Math.min(b.hz(), max)), y(b.gainTenths() / 10d), 8 * getResources().getDisplayMetrics().density, paint);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX(), y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    double nearest = 36 * getResources().getDisplayMetrics().density;
                    for (int i = 0; i < bands.length; i++) {
                        double dist = Math.hypot(x - x(Math.min(bands[i].hz(), max)), y - y(bands[i].gainTenths() / 10d));
                        if (dist < nearest) { nearest = dist; dragging = i; }
                    }
                    if (dragging < 0) return false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                case MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (dragging < 0) return false;
                    int hz = (int) Math.round(freq(x));
                    int db = Math.max(-240, Math.min(240, Math.round(480 * (.5f - y / getHeight()))));
                    var band = bands[dragging];
                    bands[dragging] = new EffectChain.Band(band.filter(), hz, db, band.qHundredths(), band.enabled());
                    update(dragging);
                    boolean finished = event.getActionMasked() == MotionEvent.ACTION_UP;
                    edit.update(dragging, hz, db, finished);
                    if (finished) { dragging = -1; performClick(); }
                    invalidate();
                }
                case MotionEvent.ACTION_CANCEL -> dragging = -1;
                default -> { }
            }
            return true;
        }
    }

    static final class Pitch extends Plot {
        private final StudioTasks.Comparison data;
        private final IntConsumer seek;
        private final ScaleGestureDetector pinch;
        private final int totalStart, totalEnd;
        private final String units;
        private float low, high, first, span, down, last;
        private int playhead;
        private boolean moved;

        Pitch(Context context, Colors colors, StudioTasks.Comparison data, String units, IntConsumer seek) {
            super(context, colors, "ピッチグラフ。ピンチで拡大、横にドラッグで移動、タップでシーク。");
            this.data = data;
            this.seek = seek;
            this.units = units;
            var frames = data.original().frames();
            totalStart = data.sourceStart();
            totalEnd = frames.isEmpty() ? totalStart + 1000 : frames.get(frames.size() - 1).ms() + 20;
            first = totalStart;
            span = totalEnd - totalStart;
            low = units.equals("cent") ? -50 : 33;
            high = units.equals("cent") ? 50 : 90;
            if (!units.equals("cent")) {
                double a = data.original().summary().low(), b = data.original().summary().high();
                if (data.processed() != null) {
                    double p = data.processed().summary().low(), q = data.processed().summary().high();
                    if (Double.isFinite(p)) a = Double.isFinite(a) ? Math.min(a, p) : p;
                    if (Double.isFinite(q)) b = Double.isFinite(b) ? Math.max(b, q) : q;
                }
                if (Double.isFinite(a) && Double.isFinite(b)) {
                    low = (float) Math.floor(VocalAnalyzer.midi(a)) - 3;
                    high = (float) Math.ceil(VocalAnalyzer.midi(b)) + 3;
                }
            }
            pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    float at = detector.getFocusX() / getWidth(), fixed = first + span * at;
                    span = Math.max(Math.min(500, totalEnd - totalStart), Math.min(totalEnd - totalStart, span / detector.getScaleFactor()));
                    first = Math.max(totalStart, Math.min(totalEnd - span, fixed - span * at));
                    moved = true;
                    invalidate();
                    return true;
                }
            });
        }
        void position(int ms) { playhead = ms; invalidate(); }
        private float x(double ms) { return (float) ((ms - first) / span * getWidth()); }
        private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
        private float y(double value) {
            return dp(12) + (float) ((high - value) / (high - low) * (getHeight() - dp(40)));
        }
        @Override protected void onDraw(Canvas canvas) {
            for (int i = 0; i <= 4; i++) {
                double value = low + (high - low) * i / 4;
                float py = y(value);
                line(canvas, 0, py, getWidth(), py, colors.grid, 1);
                String text = switch (units) {
                    case "Hz" -> Math.round(VocalAnalyzer.hz(value)) + " Hz";
                    case "日本式" -> VocalAnalyzer.japanese(VocalAnalyzer.hz(value));
                    case "cent" -> Math.round(value) + " ¢";
                    default -> VocalAnalyzer.note(VocalAnalyzer.hz(value));
                };
                label(canvas, text, dp(3), py + dp(4));
            }
            for (int index = 0; index < 5; index++) {
                float x = getWidth() * index / 5f;
                line(canvas, x, 0, x, getHeight() - dp(20), colors.grid, 1);
                double ms = first + span * index / 5.0;
                label(canvas, String.format(Locale.ROOT, "%.1f s", ms / 1000), x + dp(3), getHeight() - dp(5));
            }
            pitches(canvas, data.original(), false, colors.accent);
            if (data.processed() != null) pitches(canvas, data.processed(), true, colors.secondary);
            line(canvas, x(playhead), 0, x(playhead), getHeight(), colors.secondary, 2);
        }
        private void pitches(Canvas canvas, VocalAnalyzer.Result result, boolean wet, int color) {
            Path path = new Path();
            boolean open = false;
            for (var frame : result.frames()) {
                double ms = wet && result != data.original() ? data.sourceStart() + frame.ms() * data.speed() : frame.ms();
                if (ms < first - 40 || ms > first + span + 40) continue;
                if (!Double.isFinite(frame.hz()) || frame.confidence() < .8) {
                    if (frame.confidence() > .25) line(canvas, x(ms), getHeight() - dp(24), x(ms), getHeight() - dp(17), colors.text, 2);
                    open = false;
                    continue;
                }
                double value = units.equals("cent") ? VocalAnalyzer.cents(frame.hz()) : VocalAnalyzer.midi(frame.hz());
                if (open) path.lineTo(x(ms), y(value));
                else path.moveTo(x(ms), y(value));
                open = true;
            }
            path(canvas, path, color, 3);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            pinch.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { down = last = event.getX(); moved = false; }
                case MotionEvent.ACTION_POINTER_DOWN -> getParent().requestDisallowInterceptTouchEvent(true);
                case MotionEvent.ACTION_MOVE -> {
                    if (!pinch.isInProgress() && Math.abs(event.getX() - down) > 10 && span < totalEnd - totalStart) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                        moved = true;
                        first = Math.max(totalStart, Math.min(totalEnd - span, first + (last - event.getX()) * span / getWidth()));
                        invalidate();
                    }
                    last = event.getX();
                }
                case MotionEvent.ACTION_UP -> {
                    if (!moved) { seek.accept((int) (first + event.getX() * span / getWidth())); performClick(); }
                }
                default -> { }
            }
            return true;
        }
    }

    static final class Distribution extends Plot {
        private final int[] original, processed;
        private final int low, high, peak;

        Distribution(Context context, Colors colors, StudioTasks.Comparison data) {
            super(context, colors, "音域分布。信頼度の高いフレームを半音ごとに集計。");
            original = counts(data.original());
            processed = data.processed() == null ? new int[original.length] : counts(data.processed());
            int min = original.length, max = 0, maxCount = 0;
            for (int i = 0; i < original.length; i++) {
                if (original[i] != 0 || processed[i] != 0) { min = Math.min(min, i); max = i; }
                maxCount = Math.max(maxCount, Math.max(original[i], processed[i]));
            }
            low = min;
            high = max;
            peak = maxCount;
        }

        private static int[] counts(VocalAnalyzer.Result result) {
            int[] bins = new int[128];
            for (var frame : result.frames()) if (frame.confidence() >= .8 && Double.isFinite(frame.hz())) {
                int note = (int) Math.round(VocalAnalyzer.midi(frame.hz()));
                if (note >= 0 && note < bins.length) bins[note]++;
            }
            return bins;
        }

        @Override protected void onDraw(Canvas canvas) {
            if (peak == 0) { label(canvas, "音域の推定値なし", 8, getHeight() / 2f); return; }
            float width = (getWidth() - 16) / (float) (high - low + 1);
            float bottom = getHeight() - 20;
            paint.setStyle(Paint.Style.FILL);
            for (int i = low; i <= high; i++) {
                float x = 8 + (i - low) * width;
                paint.setColor(colors.accent);
                canvas.drawRect(x, bottom * (1 - original[i] / (float) peak), x + width * .42f, bottom, paint);
                paint.setColor(colors.secondary);
                canvas.drawRect(x + width * .46f, bottom * (1 - processed[i] / (float) peak), x + width * .88f, bottom, paint);
                if ((i - low) % Math.max(1, (int) Math.ceil(42 / width)) == 0) {
                    label(canvas, VocalAnalyzer.note(VocalAnalyzer.hz(i)), x, getHeight() - 3);
                }
            }
        }
    }

    static final class Formants extends Plot {
        private final StudioTasks.Comparison data;
        Formants(Context context, Colors colors, StudioTasks.Comparison data) {
            super(context, colors, "フォルマント F1、F2、F3 の時系列。推定できない区間は空欄。");
            this.data = data;
        }
        @Override protected void onDraw(Canvas canvas) {
            for (int i = 1; i <= 3; i++) {
                float y = y(i * 1000);
                line(canvas, 0, y, getWidth(), y, colors.grid, 1);
                label(canvas, i + " kHz", 5, y - 3);
            }
            drawSeries(canvas, data.original(), false, colors.accent);
            if (data.processed() != null) drawSeries(canvas, data.processed(), true, colors.secondary);
        }
        private float y(double hz) { return (float) ((4000 - hz) / 4000 * getHeight()); }
        private void drawSeries(Canvas canvas, VocalAnalyzer.Result result, boolean processed, int color) {
            var frames = data.original().frames();
            if (frames.isEmpty()) return;
            int from = data.sourceStart(), to = frames.get(frames.size() - 1).ms() + VocalAnalyzer.HOP_MS;
            for (int formant = 0; formant < 3; formant++) {
                Path trace = new Path();
                boolean open = false;
                int count = 0;
                for (var frame : result.frames()) {
                    // LPC is estimated every fourth analysis frame. Skip intervening
                    // placeholders, but break the line at a missing LPC estimate.
                    if (count++ % 4 != 0) continue;
                    double hz = formant == 0 ? frame.f1() : formant == 1 ? frame.f2() : frame.f3();
                    if (!Double.isFinite(hz)) { open = false; continue; }
                    double ms = processed && result != data.original() ? from + frame.ms() * data.speed() : frame.ms();
                    float x = (float) ((ms - from) * getWidth() / (to - from));
                    if (open) trace.lineTo(x, y(hz)); else trace.moveTo(x, y(hz));
                    open = true;
                }
                path(canvas, trace, color, 2 + formant);
            }
        }
    }

    static final class Spectrum extends Plot {
        private final StudioTasks.Comparison data;
        Spectrum(Context context, Colors colors, StudioTasks.Comparison data) {
            super(context, colors, "スペクトルと LPC 包絡");
            this.data = data;
        }
        @Override protected void onDraw(Canvas canvas) {
            for (int i = 1; i < 4; i++) {
                float x = getWidth() * i / 4f;
                line(canvas, x, 0, x, getHeight(), colors.grid, 1);
                label(canvas, String.format(Locale.ROOT, "%.1f kHz", i * 1.5), x + 2, getHeight() - 5);
            }
            spectrum(canvas, data.original(), colors.accent);
            if (data.processed() != null) spectrum(canvas, data.processed(), colors.secondary);
        }
        private void spectrum(Canvas c, VocalAnalyzer.Result result, int color) {
            trace(c, result.spectrum(), -90, 0, color, 2);
            trace(c, result.envelope(), -30, 60, color, 4);
        }
        private void trace(Canvas c, double[] bins, double min, double max, int color, float stroke) {
            Path trace = new Path();
            boolean open = false;
            for (int i = 0; i < bins.length; i++) {
                if (!Double.isFinite(bins[i])) { open = false; continue; }
                float x = getWidth() * i / (float) (bins.length - 1);
                float y = (float) ((max - Math.max(min, Math.min(max, bins[i]))) / (max - min) * (getHeight() - 18));
                if (open) trace.lineTo(x, y); else trace.moveTo(x, y);
                open = true;
            }
            path(c, trace, color, stroke);
        }
    }

    private StudioGraphs() { }
}
