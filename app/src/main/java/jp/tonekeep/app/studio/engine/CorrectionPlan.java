package jp.tonekeep.app.studio.engine;

import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.model.PitchCorrection;

import java.io.BufferedOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;

/** Creates one pitch scale per analysis hop, with unvoiced and range bypass. */
public final class CorrectionPlan {
    private CorrectionPlan() { }
    public static boolean write(File mono, File plan, PitchCorrection correction, double rangeStart, double rangeEnd,
                                BooleanSupplier active) throws Exception {
        Filter filter = new Filter(correction, rangeStart, rangeEnd);
        ByteBuffer word = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        try (var out = new BufferedOutputStream(Files.newOutputStream(plan.toPath()))) {
            VocalAnalyzer.pitchFrames(mono, active, (ms, pitch) -> {
                word.putFloat(0, (float) filter.ratio(ms, pitch));
                out.write(word.array());
            });
        }
        return filter.changed;
    }

    static final class Filter {
        private final PitchCorrection settings;
        private final double start, end, smoothing;
        private double center = Double.NaN, correction;
        private boolean changed;

        Filter(PitchCorrection settings, double start, double end) {
            this.settings = settings;
            this.start = start;
            this.end = end;
            smoothing = Math.exp(-VocalAnalyzer.HOP_MS / (double) settings.retuneMs());
        }

        double ratio(int ms, VocalAnalyzer.Pitch pitch) {
            if (ms < start || ms >= end || !Double.isFinite(pitch.hz()) || pitch.confidence() < .82) {
                center = Double.NaN;
                correction = 0;
                return 1;
            }
            double detected = VocalAnalyzer.midi(pitch.hz());
            if (!Double.isFinite(center) || Math.abs(detected - center) > 1.4) center = detected;
            else center += .14 * (detected - center);
            double reference = settings.keepVibrato() ? center : detected;
            double distance = settings.target(center) - reference;
            double tolerance = settings.toleranceCents() / 100d;
            double desired = Math.copySign(Math.max(0, Math.abs(distance) - tolerance), distance) * settings.strength() / 100d;
            correction = desired + (correction - desired) * smoothing;
            changed |= Math.abs(correction) > .001;
            return Math.pow(2, correction / 12);
        }
    }
}
