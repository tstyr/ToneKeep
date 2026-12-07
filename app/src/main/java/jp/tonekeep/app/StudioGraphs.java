package jp.tonekeep.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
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
        private enum Gesture { PLAYHEAD, RANGE_START, RANGE_END, SELECTION }
        private final IntConsumer seek, scrub;
        private final Range selected;
        private final ScaleGestureDetector pinch;
        private float[] values = new float[0];
        private int duration, position, rangeStart, rangeEnd, down, pendingStart, pendingEnd, dragPosition = -1;
        private double first, span;
        private float lastFocus;
        private boolean selecting, looping, touching, pinched, moved;
        private float downX;
        private Gesture gesture;

        Wave(Context context, Colors colors, IntConsumer seek, IntConsumer scrub, Range selected) {
            super(context, colors, "波形・再生位置");
            this.seek = seek;
            this.scrub = scrub;
            this.selected = selected;
            setClickable(true);
            pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                    pinched = true;
                    lastFocus = detector.getFocusX();
                    dragPosition = -1;
                    scrub.accept(-1);
                    return true;
                }

                @Override public boolean onScale(ScaleGestureDetector detector) {
                    double focus = lastFocus / Math.max(1, getWidth());
                    double anchor = first + focus * span;
                    span = Math.max(Math.min(duration, 1000), Math.min(duration, span / detector.getScaleFactor()));
                    lastFocus = detector.getFocusX();
                    first = anchor - span * lastFocus / Math.max(1, getWidth());
                    clampWindow();
                    invalidate();
                    return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
        }

        void audio(StudioTasks.Audio audio) {
            duration = audio == null ? 0 : audio.ms();
            values = audio == null ? new float[0] : audio.wave();
            span = duration;
            first = 0;
            touching = selecting = false;
            dragPosition = -1;
            invalidate();
        }

        void restoreWindow(double start, double length) {
            if (duration == 0 || !Double.isFinite(start) || !Double.isFinite(length) || length <= 0) return;
            span = Math.max(Math.min(duration, 1000), Math.min(duration, length));
            first = start;
            clampWindow();
            invalidate();
        }

        double first() { return first; }
        double span() { return span; }
        boolean interacting() { return touching; }

        void positions(int current, int from, int to, boolean loop, boolean follow) {
            int end = to > 0 ? to : loop || from > 0 ? duration : 0;
            boolean redraw = position != current || rangeStart != from || rangeEnd != end || looping != loop;
            position = current;
            rangeStart = from;
            rangeEnd = end;
            looping = loop;
            if (follow && !touching && span > 0 && (current >= first + span || current < first)) {
                first = current - span * .12;
                clampWindow();
                redraw = true;
            }
            if (redraw) invalidate();
        }

        void selecting(boolean on) { selecting = on; }

        private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
        private void clampWindow() { first = Math.max(0, Math.min(first, duration - span)); }
        private float x(double ms) { return span > 0 ? (float) ((ms - first) * getWidth() / span) : 0; }
        private int ms(float x) { return Math.min(duration, Math.max(0, (int) Math.round(first + x * span / Math.max(1, getWidth())))); }
        private boolean validRange(int start, int end) { return end > start && end <= duration; }

        @Override protected void onDraw(Canvas canvas) {
            float width = getWidth(), height = getHeight();
            float ruler = dp(19) + Math.max(0, 9 * (getResources().getDisplayMetrics().scaledDensity
                    - getResources().getDisplayMetrics().density));
            float center = (height + ruler) * .5f;
            line(canvas, 0, ruler, width, ruler, colors.grid, dp(1));
            if (duration <= 0) {
                label(canvas, "0:00", dp(6), ruler - dp(5));
                line(canvas, 0, center, width, center, colors.grid, dp(1));
                return;
            }

            double rawStep = span / Math.max(2, width / dp(66));
            double magnitude = Math.pow(10, Math.floor(Math.log10(Math.max(1, rawStep))));
            double factor = rawStep / magnitude;
            double step = magnitude * (factor <= 1 ? 1 : factor <= 2 ? 2 : factor <= 5 ? 5 : 10);
            for (double time = Math.ceil(first / step) * step; time < first + span; time += step) {
                float tick = x(time);
                line(canvas, tick, ruler, tick, height, colors.grid, dp(1));
                String tickLabel = step < 1000
                        ? String.format(Locale.ROOT, "%d:%04.1f", (int) (time / 60000), time % 60000 / 1000)
                        : clock((int) time);
                paint.setTextSize(11 * getResources().getDisplayMetrics().scaledDensity);
                float inkWidth = paint.measureText(tickLabel);
                if (tick + inkWidth + dp(6) <= width) label(canvas, tickLabel, tick + dp(4), ruler - dp(5));
            }

            boolean editingRange = touching && !pinched && gesture != Gesture.PLAYHEAD;
            int low = editingRange ? pendingStart : rangeStart;
            int high = editingRange ? pendingEnd : rangeEnd;
            if (validRange(low, high)) {
                paint.setColor(looping ? colors.secondary : colors.accent);
                paint.setAlpha(looping ? 45 : 32);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRect(Math.max(0, x(low)), ruler, Math.min(width, x(high)), height, paint);
                paint.setAlpha(255);
            }
            line(canvas, 0, center, width, center, colors.grid, dp(1));
            int count = Math.max(1, (int) (width / dp(3)));
            for (int i = 0; i < count && values.length > 0; i++) {
                int from = Math.min(values.length - 1, (int) ((first + span * i / count) * values.length / duration));
                int to = Math.min(values.length, Math.max(from + 1, (int) ((first + span * (i + 1) / count) * values.length / duration)));
                float amplitude = 0;
                for (int j = from; j < to; j++) amplitude = Math.max(amplitude, values[j]);
                float head = (i + .5f) * width / count, bar = amplitude * (height - ruler) * .43f + dp(.6f);
                line(canvas, head, center - bar, head, center + bar, colors.accent, dp(1.4f));
            }
            if (validRange(low, high)) {
                handle(canvas, x(low), ruler, height, true);
                handle(canvas, x(high), ruler, height, false);
            }
            float playhead = x(dragPosition < 0 ? position : dragPosition);
            line(canvas, playhead, ruler - dp(4), playhead, height, colors.secondary, dp(1.5f));
            paint.setColor(colors.secondary);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(playhead, ruler - dp(3), dp(3), paint);
        }

        private void handle(Canvas canvas, float x, float top, float bottom, boolean start) {
            if (x < 0 || x > getWidth()) return;
            line(canvas, x, top, x, bottom, colors.secondary, dp(1.5f));
            paint.setColor(colors.secondary);
            paint.setStyle(Paint.Style.FILL);
            float width = dp(6);
            canvas.drawRoundRect(start ? x : x - width, top + dp(3), start ? x + width : x, top + dp(21), dp(2), dp(2), paint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (duration <= 0) return false;
            pinch.onTouchEvent(event);
            int at = ms(event.getX());
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    touching = true;
                    pinched = moved = false;
                    down = at;
                    downX = event.getX();
                    pendingStart = rangeStart;
                    pendingEnd = rangeEnd;
                    gesture = selecting ? Gesture.SELECTION : Gesture.PLAYHEAD;
                    if (!selecting && validRange(rangeStart, rangeEnd) && event.getY() > dp(18)) {
                        double a = Math.abs(x(rangeStart) - downX), b = Math.abs(x(rangeEnd) - downX);
                        if (Math.min(a, b) <= dp(22)) gesture = a <= b ? Gesture.RANGE_START : Gesture.RANGE_END;
                    }
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                case MotionEvent.ACTION_POINTER_DOWN -> pinched = true;
                case MotionEvent.ACTION_MOVE -> {
                    if (pinched) break;
                    moved |= Math.abs(event.getX() - downX) >= android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    if (!moved) break;
                    if (span < duration) {
                        if (event.getX() < dp(12)) first -= span * .02;
                        else if (event.getX() > getWidth() - dp(12)) first += span * .02;
                        clampWindow();
                        at = ms(event.getX());
                    }
                    switch (gesture) {
                        case RANGE_START -> pendingStart = Math.min(at, rangeEnd - 1);
                        case RANGE_END -> pendingEnd = Math.max(at, rangeStart + 1);
                        case SELECTION -> { pendingStart = Math.min(at, down); pendingEnd = Math.max(at, down); }
                        case PLAYHEAD -> { dragPosition = at; scrub.accept(at); }
                    }
                    invalidate();
                }
                case MotionEvent.ACTION_UP -> {
                    touching = false;
                    dragPosition = -1;
                    scrub.accept(-1);
                    if (!pinched) {
                        if (moved && gesture != Gesture.PLAYHEAD) {
                            if (validRange(pendingStart, pendingEnd)) {
                                selecting = false;
                                selected.set(pendingStart, pendingEnd);
                            }
                        } else {
                            seek.accept(at);
                            performClick();
                        }
                    }
                    invalidate();
                }
                case MotionEvent.ACTION_CANCEL -> {
                    touching = false;
                    dragPosition = -1;
                    scrub.accept(-1);
                    invalidate();
                }
                default -> { }
            }
            return true;
        }

        @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName(android.widget.SeekBar.class.getName());
            if (duration <= 0) return;
            info.setRangeInfo(android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(
                    android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, duration, position));
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        }

        @Override public boolean performAccessibilityAction(int action, android.os.Bundle args) {
            var forward = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD;
            var back = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD;
            var set = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS;
            if (duration > 0 && action == set.getId() && args != null) {
                seek.accept(Math.round(args.getFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)));
                return true;
            }
            if (duration > 0 && (action == forward.getId() || action == back.getId())) {
                int step = Math.max(1000, (int) (span / 12));
                seek.accept(position + (action == forward.getId() ? step : -step));
                return true;
            }
            return super.performAccessibilityAction(action, args);
        }
    }

    private static String clock(int ms) {
        return String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60);
    }

    interface BandEdit { void update(int index, int hz, int tenths); }

    static final class Eq extends Plot {
        private final int rate;
        private final double max;
        private final BandEdit edit;
        private final EffectChain.Band[] bands;
        private final Biquad[] filters;
        private final boolean enabled;
        private final int selected, slop;
        private final Path response = new Path();
        private static final int[] FREQUENCIES = {50, 100, 200, 500, 1000, 2000, 5000, 10000};
        private int dragging = -1;
        private EffectChain.Band initial;
        private boolean moved;
        private float downX, downY;

        Eq(Context context, Colors colors, int rate, EffectChain.Effect eq, int selected, BandEdit edit) {
            super(context, colors, "フィルターの周波数応答。各バンドの数値は詳細から編集できます。");
            this.rate = rate;
            this.max = Math.min(20000, rate * .499);
            this.edit = edit;
            this.enabled = eq.enabled();
            this.selected = selected;
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            bands = eq.bands().toArray(new EffectChain.Band[0]);
            filters = new Biquad[bands.length];
            for (int i = 0; i < bands.length; i++) update(i);
        }
        private void update(int index) { filters[index] = Biquad.of(bands[index], rate); }
        private float x(double hz) { return (float) (Math.log(hz / 20) / Math.log(max / 20) * getWidth()); }
        private double freq(float x) { return 20 * Math.pow(max / 20, Math.max(0, Math.min(1, x / getWidth()))); }
        private float y(double db) { return (float) (getHeight() * (.5 - Math.max(-24, Math.min(24, db)) / 48)); }
        @Override protected void onDraw(Canvas canvas) {
            for (int db = -18; db <= 18; db += 6) {
                line(canvas, 0, y(db), getWidth(), y(db), colors.grid, db == 0 ? 2 : 1);
                if (db % 12 == 0) label(canvas, db == 0 ? "0 dB" : (db > 0 ? "+" : "") + db, 5, y(db) - 3);
            }
            for (int hz : FREQUENCIES) {
                if (hz >= max) continue;
                float px = x(hz);
                line(canvas, px, 0, px, getHeight(), colors.grid, 1);
                if (hz == 100 || hz == 1000 || hz == 10000) label(canvas, hz >= 1000 ? (hz / 1000) + "k" : "" + hz, px + 2, getHeight() - 6);
            }
            response.rewind();
            for (int i = 0; i <= getWidth(); i += 2) {
                double db = 0, freq = freq(i);
                if (enabled) {
                    for (int j = 0; j < filters.length; j++) if (bands[j].enabled()) db += filters[j].db(freq, rate);
                }
                if (i == 0) response.moveTo(i, y(db)); else response.lineTo(i, y(db));
            }
            path(canvas, response, colors.accent, 3);
            paint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < bands.length; i++) {
                var b = bands[i];
                boolean active = i == (dragging < 0 ? selected : dragging);
                float density = getResources().getDisplayMetrics().density;
                paint.setColor(active ? colors.accent : b.enabled() ? colors.secondary : colors.text);
                canvas.drawCircle(x(Math.min(b.hz(), max)), y(b.gainTenths() / 10d), (active ? 7 : 4) * density, paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX(), y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    double nearest = 28 * getResources().getDisplayMetrics().density;
                    for (int i = 0; i < bands.length; i++) {
                        double dist = Math.hypot(x - x(Math.min(bands[i].hz(), max)), y - y(bands[i].gainTenths() / 10d));
                        if (dist < nearest) { nearest = dist; dragging = i; }
                    }
                    if (dragging < 0) return false;
                    initial = bands[dragging];
                    downX = x;
                    downY = y;
                    moved = false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                case MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (dragging < 0) return false;
                    moved |= Math.hypot(x - downX, y - downY) > slop;
                    if (moved) {
                        int hz = (int) Math.round(freq(x));
                        int db = Math.max(-240, Math.min(240, Math.round(480 * (.5f - y / getHeight()))));
                        bands[dragging] = new EffectChain.Band(initial.filter(), hz, db, initial.qHundredths(), initial.enabled());
                        update(dragging);
                    }
                    if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                        int index = dragging;
                        dragging = -1;
                        performClick();
                        var band = bands[index];
                        edit.update(index, band.hz(), band.gainTenths());
                    }
                    invalidate();
                }
                case MotionEvent.ACTION_CANCEL -> {
                    if (dragging >= 0) {
                        bands[dragging] = initial;
                        update(dragging);
                        dragging = -1;
                        invalidate();
                    }
                }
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
        private final Path trace = new Path();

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
                    float at = fraction(detector.getFocusX()), fixed = first + span * at;
                    span = Math.max(Math.min(500, totalEnd - totalStart), Math.min(totalEnd - totalStart, span / detector.getScaleFactor()));
                    first = Math.max(totalStart, Math.min(totalEnd - span, fixed - span * at));
                    moved = true;
                    invalidate();
                    return true;
                }
            });
        }
        void position(int ms) {
            if (playhead == ms) return;
            playhead = ms;
            invalidate();
        }
        private float axis() {
            float size = getResources().getDisplayMetrics().scaledDensity;
            return Math.min(getWidth() * .32f, dp(8) + (units.equals("Hz") || units.equals("日本式") ? 54 : 35) * size);
        }
        private float width() { return Math.max(1, getWidth() - axis()); }
        private float fraction(float coordinate) { return Math.max(0, Math.min(1, (coordinate - axis()) / width())); }
        private float x(double ms) { return axis() + (float) ((ms - first) / span * width()); }
        private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
        private float y(double value) {
            return dp(12) + (float) ((high - value) / (high - low) * (getHeight() - dp(40)));
        }
        @Override protected void onDraw(Canvas canvas) {
            for (int i = 0; i <= 4; i++) {
                double value = low + (high - low) * i / 4;
                float py = y(value);
                line(canvas, axis(), py, getWidth(), py, colors.grid, 1);
                String text = switch (units) {
                    case "Hz" -> Math.round(VocalAnalyzer.hz(value)) + " Hz";
                    case "日本式" -> VocalAnalyzer.japanese(VocalAnalyzer.hz(value));
                    case "cent" -> Math.round(value) + " ¢";
                    default -> VocalAnalyzer.note(VocalAnalyzer.hz(value));
                };
                label(canvas, text, dp(3), py + dp(4));
            }
            int ticks = Math.max(2, Math.min(5, (int) (width() / (50 * getResources().getDisplayMetrics().scaledDensity))));
            for (int index = 0; index < ticks; index++) {
                float x = axis() + width() * index / ticks;
                line(canvas, x, 0, x, getHeight() - dp(20), colors.grid, 1);
                double ms = first + span * index / (double) ticks;
                label(canvas, String.format(Locale.ROOT, "%.1f s", ms / 1000), x + dp(3), getHeight() - dp(5));
            }
            canvas.save();
            canvas.clipRect(axis(), 0, getWidth(), getHeight());
            pitches(canvas, data.original(), false, colors.accent);
            if (data.processed() != null) pitches(canvas, data.processed(), true, colors.secondary);
            line(canvas, x(playhead), 0, x(playhead), getHeight(), colors.secondary, 2);
            canvas.restore();
        }
        private void pitches(Canvas canvas, VocalAnalyzer.Result result, boolean wet, int color) {
            trace.rewind();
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
                if (open) trace.lineTo(x(ms), y(value));
                else trace.moveTo(x(ms), y(value));
                open = true;
            }
            path(canvas, trace, color, 3);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            pinch.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { down = last = event.getX(); moved = false; }
                case MotionEvent.ACTION_POINTER_DOWN -> {
                    moved = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (!pinch.isInProgress() && Math.abs(event.getX() - down) > 10 && span < totalEnd - totalStart) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                        moved = true;
                        first = Math.max(totalStart, Math.min(totalEnd - span, first + (last - event.getX()) * span / width()));
                        invalidate();
                    }
                    last = event.getX();
                }
                case MotionEvent.ACTION_UP -> {
                    if (!moved) { seek.accept((int) (first + fraction(event.getX()) * span)); performClick(); }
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

    static final class Trace extends Plot {
        private final StudioTasks.Comparison data;
        private final boolean deviation;
        private final Path trace = new Path();
        private static final int[] CENTS = {25, 0, -25};
        private static final int[] LEVELS = {-15, -30, -45};

        Trace(Context context, Colors colors, StudioTasks.Comparison data, boolean deviation) {
            super(context, colors, deviation ? "音程偏差の時系列" : "音量の時系列");
            this.data = data;
            this.deviation = deviation;
        }

        @Override protected void onDraw(Canvas canvas) {
            for (int tick : deviation ? CENTS : LEVELS) {
                float y = ordinate(tick);
                line(canvas, 0, y, getWidth(), y, colors.grid, 1);
                label(canvas, tick + (deviation ? " ¢" : " dBFS"), 6, y - 3);
            }
            series(canvas, data.original(), false, colors.accent);
            if (data.processed() != null) series(canvas, data.processed(), true, colors.secondary);
        }

        private float ordinate(double value) {
            double top = deviation ? 50 : 0;
            double bottom = deviation ? -50 : -60;
            return (float) ((top - Math.max(bottom, Math.min(top, value))) / (top - bottom) * getHeight());
        }

        private void series(Canvas canvas, VocalAnalyzer.Result result, boolean processed, int color) {
            var original = data.original().frames();
            if (original.isEmpty()) return;
            int start = data.sourceStart();
            int duration = Math.max(1, original.get(original.size() - 1).ms() - start + VocalAnalyzer.HOP_MS);
            trace.rewind();
            boolean continuing = false;
            for (var frame : result.frames()) {
                double value = deviation ? VocalAnalyzer.cents(frame.hz()) : frame.level();
                if (!Double.isFinite(value)) { continuing = false; continue; }
                double elapsed = processed && result != data.original() ? frame.ms() * data.speed() : frame.ms() - start;
                float x = (float) (elapsed * getWidth() / duration);
                if (continuing) trace.lineTo(x, ordinate(value));
                else trace.moveTo(x, ordinate(value));
                continuing = true;
            }
            path(canvas, trace, color, 2);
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
