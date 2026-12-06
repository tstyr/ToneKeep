package jp.tonekeep.app.studio.engine;

import jp.tonekeep.app.studio.model.EffectChain;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class StudioFilters {
    private StudioFilters() { }

    public static String number(double value) { return String.format(Locale.ROOT, "%.12f", value); }
    public static double gain(double db) { return Math.pow(10, db / 20); }

    public static List<String> filters(EffectChain.Effect effect, int rate, int channels, double seconds) {
        int a = effect.values().isEmpty() ? 0 : effect.value(0);
        return switch (effect.kind()) {
            case INPUT, GAIN -> List.of("volume=" + a + "dB");
            case EQ -> {
                var filters = new ArrayList<String>();
                for (var band : effect.bands()) if (band.enabled()) filters.add(Biquad.of(band, rate).filter());
                yield filters;
            }
            case DENOISE -> {
                var filters = new ArrayList<String>();
                if (effect.value(2) > 0) filters.add("highpass=f=" + effect.value(2));
                int hum = effect.value(3);
                for (int harmonic = 1; hum > 0 && harmonic <= 4; harmonic++) {
                    filters.add("bandreject=f=" + hum * harmonic + ":width_type=q:width=25");
                }
                filters.add("afftdn=nr=" + a + ":nf=" + effect.value(1) + ":gs=5");
                yield filters;
            }
            case GATE -> List.of("agate=threshold=" + number(gain(a)) + ":attack=" + effect.value(1) + ":release=" + effect.value(2) + ":range=0.025");
            case STEREO -> {
                if (effect.value(2) == 1) yield List.of("aformat=channel_layouts=mono");
                if (channels != 2) yield List.of();
                yield List.of("stereotools=slev=" + number(a / 100d) + ":balance_out=" + number(effect.value(1) / 100d));
            }
            case FADE -> {
                var filters = new ArrayList<String>();
                double in = Math.min(a / 1000d, seconds), out = Math.min(effect.value(1) / 1000d, seconds);
                if (in > 0) filters.add("afade=t=in:d=" + number(in));
                if (out > 0) filters.add("afade=t=out:st=" + number(seconds - out) + ":d=" + number(out));
                yield filters;
            }
            case LIMITER -> List.of("alimiter=limit=" + number(gain(a)) + ":level=0:latency=1:release=" + effect.value(1));
            case COMPRESSOR, DEESSER, REVERB, DELAY, NORMALIZE -> throw new IllegalArgumentException("Separate DSP stage: " + effect.kind());
        };
    }
}
