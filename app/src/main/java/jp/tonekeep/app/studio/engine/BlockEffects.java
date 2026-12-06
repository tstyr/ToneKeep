package jp.tonekeep.app.studio.engine;

import jp.tonekeep.app.studio.model.EffectChain.Effect;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.BooleanSupplier;

import static jp.tonekeep.app.studio.engine.StudioFilters.gain;

/** Streaming dynamics and delay-based DSP with per-render state. */
public final class BlockEffects {
    public record Meter(double inputDb, double outputDb, double reductionDb) { }
    private interface Processor { void frame(float[] samples); default double reduction() { return 0; } }

    private BlockEffects() { }

    public static Meter apply(File input, File output, int rate, int channels, Effect effect,
                              BooleanSupplier active) throws Exception {
        Processor process = switch (effect.kind()) {
            case COMPRESSOR -> new Dynamics(rate, channels, effect, false);
            case DEESSER -> new Dynamics(rate, channels, effect, true);
            case DELAY -> new Delay(rate, channels, effect);
            case REVERB -> new Reverb(rate, channels, effect);
            default -> throw new IllegalArgumentException("Unsupported block processor");
        };
        int stride = channels * Float.BYTES;
        byte[] data = new byte[stride * 2048];
        ByteBuffer pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        float[] frame = new float[channels];
        double inputPeak = 0, outputPeak = 0;
        try (var in = new BufferedInputStream(new FileInputStream(input));
             var out = new BufferedOutputStream(new FileOutputStream(output))) {
            int size;
            while ((size = readBlock(in, data)) > 0) {
                if (!active.getAsBoolean()) throw new InterruptedException();
                if (size % stride > 0) throw new IOException("PCM frame is incomplete");
                for (int pos = 0; pos < size; pos += stride) {
                    for (int ch = 0; ch < channels; ch++) {
                        float value = pcm.getFloat(pos + ch * Float.BYTES);
                        frame[ch] = Float.isFinite(value) ? value : 0;
                        inputPeak = Math.max(inputPeak, Math.abs(frame[ch]));
                    }
                    process.frame(frame);
                    for (int ch = 0; ch < channels; ch++) {
                        float value = Float.isFinite(frame[ch]) ? frame[ch] : 0;
                        pcm.putFloat(pos + ch * Float.BYTES, value);
                        outputPeak = Math.max(outputPeak, Math.abs(value));
                    }
                }
                out.write(data, 0, size);
            }
        }
        return new Meter(db(inputPeak), db(outputPeak), process.reduction());
    }

    private static int readBlock(BufferedInputStream in, byte[] data) throws IOException {
        int offset = 0;
        while (offset < data.length) {
            int n = in.read(data, offset, data.length - offset);
            if (n < 0) break;
            offset += n;
        }
        return offset;
    }

    private static double db(double amplitude) { return 20 * Math.log10(Math.max(1e-9, amplitude)); }
    private static double pole(double milliseconds, int rate) { return Math.exp(-1000 / (milliseconds * rate)); }

    private static final class Dynamics implements Processor {
        private final boolean sibilance;
        private final double threshold, slope, knee, makeup, attack, release, maxReduction;
        private final double crossover;
        private final double[] low1, low2, high;
        private double gainDb, peakReduction;

        Dynamics(int rate, int channels, Effect effect, boolean sibilance) {
            this.sibilance = sibilance;
            threshold = effect.value(sibilance ? 2 : 0);
            slope = sibilance ? effect.value(1) / 100d : 1 - 1d / effect.value(1);
            knee = sibilance ? 4 : effect.value(4);
            makeup = sibilance ? 1 : gain(effect.value(5));
            attack = pole(sibilance ? 2 : effect.value(2), rate);
            release = pole(sibilance ? 55 : effect.value(3), rate);
            maxReduction = sibilance ? effect.value(3) : 180;
            // Two one-pole high-pass stages isolate the sibilant band. Use a
            // complementary subtraction to preserve the original when gain is 1.
            crossover = 1 - Math.exp(-2 * Math.PI * Math.min(rate * .44, effect.value(0)) / rate);
            low1 = new double[channels];
            low2 = new double[channels];
            high = new double[channels];
        }

        @Override public void frame(float[] samples) {
            double amplitude = 0;
            for (int ch = 0; ch < samples.length; ch++) {
                if (sibilance) {
                    low1[ch] += crossover * (samples[ch] - low1[ch]);
                    double first = samples[ch] - low1[ch];
                    low2[ch] += crossover * (first - low2[ch]);
                    high[ch] = first - low2[ch];
                } else high[ch] = samples[ch];
                amplitude = Math.max(amplitude, Math.abs(high[ch]));
            }
            double above = db(amplitude) - threshold;
            double over = above <= -knee / 2 ? 0 : above >= knee / 2 ? above : Math.pow(above + knee / 2, 2) / (2 * knee);
            double target = -Math.min(maxReduction, over * slope);
            double smoothing = target < gainDb ? attack : release;
            gainDb = target + smoothing * (gainDb - target);
            peakReduction = Math.max(peakReduction, -gainDb);
            double gain = gain(gainDb);
            for (int ch = 0; ch < samples.length; ch++) {
                samples[ch] = (float) (makeup * (samples[ch] + high[ch] * (gain - 1)));
            }
        }

        @Override public double reduction() { return peakReduction; }
    }

    private static final class Delay implements Processor {
        private final float[][] ring;
        private final float feedback, wet;
        private int cursor;

        Delay(int rate, int channels, Effect effect) {
            double ms = effect.value(3) > 0 ? 60000d / effect.value(3) : effect.value(0);
            // Quarter-note sync is bounded by the same two-second delay line.
            ring = new float[channels][Math.max(1, (int) (rate * Math.min(2000, ms) / 1000d))];
            feedback = effect.value(1) / 100f;
            wet = effect.value(2) / 100f;
        }

        @Override public void frame(float[] samples) {
            for (int ch = 0; ch < samples.length; ch++) {
                float echo = ring[ch][cursor];
                ring[ch][cursor] = samples[ch] + echo * feedback;
                samples[ch] += wet * (echo - samples[ch]);
            }
            if (++cursor == ring[0].length) cursor = 0;
        }
    }

    /** Four orthogonally coupled, independently damped delay lines per channel. */
    private static final class Reverb implements Processor {
        private static final double[][] TIMES = {
                {13.1, 17.9, 22.7, 31.1}, {21.7, 29.3, 37.1, 43.7},
                {31.7, 43.3, 59.9, 71.3}, {11.9, 19.3, 29.9, 47.3}
        };
        private final float[][] pre;
        private final float[][][] lines;
        private final float[][] damped;
        private final float[][] feedback;
        private final int[][] position;
        private final float damp, wet;
        private int preIndex;

        Reverb(int rate, int channels, Effect effect) {
            pre = new float[channels][(int) (effect.value(2) * rate / 1000d)];
            lines = new float[channels][4][];
            damped = new float[channels][4];
            feedback = new float[channels][4];
            position = new int[channels][4];
            damp = effect.value(4) * .0093f;
            wet = effect.value(3) / 100f;
            double[] times = TIMES[effect.value(0)];
            for (int ch = 0; ch < channels; ch++) {
                for (int line = 0; line < 4; line++) {
                    double ms = times[line] + (ch % 5) * (line + 1) * .41;
                    int frames = Math.max(1, (int) Math.round(rate * ms / 1000));
                    lines[ch][line] = new float[frames];
                    feedback[ch][line] = (float) Math.pow(10, -3 * ms / effect.value(1));
                }
            }
        }

        @Override public void frame(float[] samples) {
            for (int ch = 0; ch < samples.length; ch++) {
                float dry = samples[ch], input = dry;
                if (pre[ch].length > 0) {
                    input = pre[ch][preIndex];
                    pre[ch][preIndex] = dry;
                }
                var tail = damped[ch];
                var bank = lines[ch];
                var cursor = position[ch];
                for (int i = 0; i < 4; i++) tail[i] += (bank[i][cursor[i]] - tail[i]) * (1 - damp);
                float sum = (tail[0] + tail[1] + tail[2] + tail[3]) * .5f;
                for (int i = 0; i < 4; i++) {
                    bank[i][cursor[i]] = input * (i % 2 == 0 ? .5f : -.5f) + feedback[ch][i] * (sum - tail[i]);
                    if (++cursor[i] == bank[i].length) cursor[i] = 0;
                }
                samples[ch] = dry * (1 - wet) + wet * ((tail[0] - tail[1] + tail[2] - tail[3]) * .5f);
            }
            if (++preIndex >= pre[0].length) preIndex = 0;
        }
    }
}
