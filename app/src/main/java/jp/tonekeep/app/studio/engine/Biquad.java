package jp.tonekeep.app.studio.engine;

import jp.tonekeep.app.studio.model.EffectChain.Band;
import java.util.Locale;

/** Audio EQ Cookbook coefficients shared by graph and renderer. */
public record Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
    public static Biquad of(Band band, int rate) {
        double w = 2 * Math.PI * Math.min(band.hz(), rate * .499) / rate;
        double c = Math.cos(w), alpha = Math.sin(w) / (2 * band.qHundredths() / 100d);
        double a = Math.pow(10, band.gainTenths() / 400d), t = 2 * Math.sqrt(a) * alpha;
        double minus = a - 1, plus = a + 1;
        return switch (band.filter()) {
            case BELL -> new Biquad(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a);
            case LOW_PASS -> new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + alpha, -2 * c, 1 - alpha);
            case HIGH_PASS -> new Biquad((1 + c) / 2, -1 - c, (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha);
            case NOTCH -> new Biquad(1, -2 * c, 1, 1 + alpha, -2 * c, 1 - alpha);
            case LOW_SHELF -> new Biquad(a * (plus - minus * c + t), 2 * a * (minus - plus * c), a * (plus - minus * c - t),
                    plus + minus * c + t, -2 * (minus + plus * c), plus + minus * c - t);
            case HIGH_SHELF -> new Biquad(a * (plus + minus * c + t), -2 * a * (minus + plus * c), a * (plus + minus * c - t),
                    plus - minus * c + t, 2 * (minus - plus * c), plus - minus * c - t);
        };
    }
    public double db(double hz, int rate) {
        double w = 2 * Math.PI * hz / rate;
        double c = Math.cos(w), s = Math.sin(w), c2 = Math.cos(2 * w), s2 = Math.sin(2 * w);
        double top = Math.hypot(b0 + b1 * c + b2 * c2, b1 * s + b2 * s2);
        double bottom = Math.hypot(a0 + a1 * c + a2 * c2, a1 * s + a2 * s2);
        return 20 * Math.log10(Math.max(1e-8, top / bottom));
    }
    public String filter() {
        return String.format(Locale.ROOT, "biquad=b0=%.15g:b1=%.15g:b2=%.15g:a0=%.15g:a1=%.15g:a2=%.15g:precision=f64",
                b0, b1, b2, a0, a1, a2);
    }
}
