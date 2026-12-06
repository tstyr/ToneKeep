package jp.tonekeep.app.studio.analysis;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/** YIN periodicity, LPC envelope and Hann-window spectrum on mono 12 kHz PCM. */
public final class VocalAnalyzer {
    public static final int RATE = 12000;
    public static final int HOP_MS = 20;
    private static final int HOP = RATE * HOP_MS / 1000, WINDOW = 480, ORDER = 14, FFT_SIZE = 512;
    private static final double[] HANN = new double[WINDOW];
    private static final String[] NOTES = {"C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"};
    static {
        for (int i = 0; i < WINDOW; i++) HANN[i] = .5 - .5 * Math.cos(2 * Math.PI * i / (WINDOW - 1));
    }

    public record Pitch(double hz, double confidence) { }
    public record Frame(int ms, double hz, double confidence, double level, double hnr,
                        double f1, double f2, double f3) { }
    public record Summary(double low, double high, double sustainedLow, double sustainedHigh, double average, double median,
                          double common, double span, double longToneSeconds, double stabilityCents, double vibratoHz,
                          double vibratoCents, double hnr, double tilt, double levelRange) { }
    public record Result(List<Frame> frames, double[] spectrum, double[] envelope, Summary summary, double lufs) {
        public Result withLufs(double value) { return new Result(frames, spectrum, envelope, summary, value); }

        public JSONObject toJson() throws JSONException {
            var data = new JSONArray();
            for (Frame f : frames) {
                data.put(new JSONObject().put("ms", f.ms).put("hz", nullable(f.hz)).put("confidence", f.confidence)
                        .put("dbfs", f.level).put("hnr", nullable(f.hnr)).put("f1", nullable(f.f1))
                        .put("f2", nullable(f.f2)).put("f3", nullable(f.f3)));
            }
            return new JSONObject().put("version", 1).put("sampleRate", RATE).put("fftSize", FFT_SIZE)
                    .put("lufs", nullable(lufs)).put("frames", data)
                    .put("spectrumDb", array(spectrum)).put("lpcEnvelopeDb", array(envelope));
        }

        public String toCsv() {
            var output = new StringBuilder("ms,hz,confidence,dbfs,hnr,f1,f2,f3\n");
            for (Frame f : frames) {
                output.append(f.ms).append(',').append(csv(f.hz)).append(',').append(csv(f.confidence))
                        .append(',').append(csv(f.level)).append(',').append(csv(f.hnr)).append(',')
                        .append(csv(f.f1)).append(',').append(csv(f.f2)).append(',').append(csv(f.f3)).append('\n');
            }
            return output.toString();
        }
    }

    private VocalAnalyzer() { }
    private static Object nullable(double value) { return Double.isFinite(value) ? value : JSONObject.NULL; }
    private static String csv(double value) { return Double.isFinite(value) ? Double.toString(value) : ""; }
    private static JSONArray array(double[] values) {
        JSONArray data = new JSONArray();
        for (double value : values) data.put(nullable(value));
        return data;
    }

    public static double midi(double hz) { return 69 + 12 * Math.log(hz / 440) / Math.log(2); }
    public static double hz(double midi) { return 440 * Math.pow(2, (midi - 69) / 12); }
    public static double cents(double hz) { double note = midi(hz); return 100 * (note - Math.rint(note)); }
    public static String note(double hz) {
        if (!(hz > 0)) return "—";
        int midi = (int) Math.round(midi(hz));
        return NOTES[Math.floorMod(midi, 12)] + (Math.floorDiv(midi, 12) - 1);
    }
    public static String japanese(double hz) {
        if (!(hz > 0)) return "—";
        int midi = (int) Math.round(midi(hz)), register = Math.floorDiv(midi - 69, 12);
        return switch (register) {
            case -3 -> "low" + NOTES[Math.floorMod(midi, 12)];
            case -2 -> "mid1" + NOTES[Math.floorMod(midi, 12)];
            case -1 -> "mid2" + NOTES[Math.floorMod(midi, 12)];
            case 0 -> "hi" + NOTES[Math.floorMod(midi, 12)];
            case 1 -> "hihi" + NOTES[Math.floorMod(midi, 12)];
            default -> note(hz);
        };
    }

    public static Pitch pitch(double[] frame, int rate) { return yin(frame, rate, new double[rate / 50 + 2], Double.NaN); }

    private static Pitch yin(double[] frame, int rate, double[] difference, double previous) {
        int min = Math.max(2, rate / 1500), max = Math.min(rate / 50, frame.length / 2);
        if (min >= max || level(frame) < -65) return new Pitch(Double.NaN, 0);
        // Equal support for all lags avoids preferring shorter periods.
        double sum = 0;
        difference[0] = 1;
        for (int lag = 1; lag <= max; lag++) {
            double value = 0;
            for (int i = 0; i < frame.length - max; i++) {
                double delta = frame[i] - frame[i + lag];
                value += delta * delta;
            }
            sum += value;
            difference[lag] = sum > 0 ? value * lag / sum : 1;
        }
        int chosen = min;
        for (int lag = min; lag <= max; lag++) {
            if (difference[lag] < .14) {
                while (lag < max && difference[lag + 1] < difference[lag]) lag++;
                chosen = lag;
                break;
            }
            if (difference[lag] < difference[chosen]) chosen = lag;
        }
        if (Double.isFinite(previous)) {
            int expected = (int) Math.round(rate / previous);
            for (int lag = Math.max(min + 1, expected - expected / 18 - 1); lag < Math.min(max, expected + expected / 18 + 2); lag++) {
                if (difference[lag] <= difference[lag - 1] && difference[lag] <= difference[lag + 1]
                        && difference[lag] < .20 && difference[lag] <= difference[chosen] + .035) {
                    // Prefer temporal continuity only for octave-ambiguous candidates.
                    double ratio = Math.max(chosen, lag) / (double) Math.min(chosen, lag);
                    if (Math.abs(ratio - 2) < .13 || Math.abs(ratio - 3) < .15) chosen = lag;
                }
            }
        }
        double confidence = Math.max(0, 1 - difference[chosen]);
        if (confidence < .72) return new Pitch(Double.NaN, confidence);
        double delay = chosen;
        if (chosen > min && chosen < max) {
            double a = difference[chosen - 1], b = difference[chosen], c = difference[chosen + 1];
            double curvature = a - 2 * b + c;
            if (curvature > 1e-12) delay += Math.max(-.5, Math.min(.5, .5 * (a - c) / curvature));
        }
        return new Pitch(rate / delay, confidence);
    }

    @FunctionalInterface public interface PitchFrame {
        void accept(int ms, Pitch pitch) throws Exception;
    }

    public static void pitchFrames(File pcm, BooleanSupplier active, PitchFrame sink) throws Exception {
        double[] window = new double[WINDOW], difference = new double[RATE / 50 + 2];
        double last = Double.NaN;
        byte[] data = new byte[WINDOW * 4];
        ByteBuffer floats = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        try (var in = new BufferedInputStream(new FileInputStream(pcm))) {
            for (int index = 0; ; index++) {
                if (!active.getAsBoolean()) throw new InterruptedException();
                int offset = index == 0 ? 0 : WINDOW - HOP;
                int count = read(in, data, (WINDOW - offset) * 4) / 4;
                if (count == 0) return;
                Arrays.fill(window, offset, WINDOW, 0);
                for (int i = 0; i < count; i++) {
                    float value = floats.getFloat(i * 4);
                    if (Float.isFinite(value)) window[offset + i] = value;
                }
                Pitch estimate = yin(window, RATE, difference, last);
                last = estimate.hz;
                sink.accept(index * HOP_MS + WINDOW * 500 / RATE, estimate);
                System.arraycopy(window, HOP, window, 0, WINDOW - HOP);
                if (count < WINDOW - offset) return;
            }
        }
    }

    public static Result analyze(File pcm, int offsetMs, BooleanSupplier active) throws Exception {
        var frames = new ArrayList<Frame>();
        double[] window = new double[WINDOW], difference = new double[RATE / 50 + 2], lpc = new double[ORDER + 1];
        double[] spectrum = new double[FFT_SIZE / 2 + 1], envelope = new double[spectrum.length];
        double[] fftReal = new double[FFT_SIZE], fftImag = new double[FFT_SIZE], response = new double[spectrum.length];
        byte[] bytes = new byte[WINDOW * 4];
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        double last = Double.NaN;
        int position = 0, measured = 0, estimated = 0;
        try (var in = new BufferedInputStream(new FileInputStream(pcm))) {
            int read = read(in, bytes, WINDOW * 4) / 4;
            while (read > 0) {
                if (!active.getAsBoolean()) throw new InterruptedException();
                int writeAt = position == 0 ? 0 : WINDOW - HOP;
                Arrays.fill(window, writeAt, WINDOW, 0);
                for (int i = 0; i < read; i++) {
                    float value = buffer.getFloat(i * 4);
                    if (Float.isFinite(value)) window[writeAt + i] = value;
                }
                Pitch pitch = yin(window, RATE, difference, last);
                last = pitch.hz;
                double energy = level(window), hnr = Double.isFinite(last)
                        ? 10 * Math.log10(Math.max(1e-6, pitch.confidence) / Math.max(1e-6, 1 - pitch.confidence)) : Double.NaN;
                double[] formants = {Double.NaN, Double.NaN, Double.NaN};
                if (position % 4 == 0 && energy > -58) {
                    spectrum(window, fftReal, fftImag, spectrum);
                    measured++;
                }
                if (position % 4 == 0 && pitch.confidence >= .85 && last <= 380 && energy > -55 && lpc(window, lpc)) {
                    formants = formants(lpc, response);
                    if (Double.isFinite(formants[0])) {
                        for (int i = 0; i < envelope.length; i++) envelope[i] += response[i];
                        estimated++;
                    }
                }
                frames.add(new Frame(offsetMs + position * HOP_MS + WINDOW * 500 / RATE,
                        last, pitch.confidence, energy, hnr, formants[0], formants[1], formants[2]));
                System.arraycopy(window, HOP, window, 0, WINDOW - HOP);
                read = read == (position == 0 ? WINDOW : HOP) ? read(in, bytes, HOP * 4) / 4 : 0;
                position++;
            }
        }
        for (int i = 0; i < spectrum.length; i++) {
            spectrum[i] = measured == 0 ? Double.NaN : 10 * Math.log10(Math.max(1e-14, spectrum[i] / measured));
            envelope[i] = estimated == 0 ? Double.NaN : envelope[i] / estimated;
        }
        return new Result(List.copyOf(frames), spectrum, envelope, summarize(frames, spectrum), Double.NaN);
    }

    private static int read(BufferedInputStream in, byte[] bytes, int length) throws Exception {
        int size = 0;
        while (size < length) {
            int count = in.read(bytes, size, length - size);
            if (count < 0) break;
            size += count;
        }
        return size;
    }

    private static double level(double[] frame) {
        double sum = 0;
        for (double sample : frame) sum += sample * sample;
        return 10 * Math.log10(Math.max(1e-15, sum / frame.length));
    }

    private static void spectrum(double[] window, double[] re, double[] im, double[] sum) {
        Arrays.fill(re, 0);
        Arrays.fill(im, 0);
        for (int i = 0; i < WINDOW; i++) re[i] = window[i] * HANN[i];
        for (int i = 1, j = 0; i < FFT_SIZE; i++) {
            int bit = FFT_SIZE >> 1;
            while ((j & bit) != 0) { j ^= bit; bit >>= 1; }
            j ^= bit;
            if (i < j) { double swap = re[j]; re[j] = re[i]; re[i] = swap; }
        }
        for (int span = 2; span <= FFT_SIZE; span <<= 1) {
            for (int j = 0; j < span / 2; j++) {
                double angle = -2 * Math.PI * j / span, c = Math.cos(angle), s = Math.sin(angle);
                for (int i = j; i < FFT_SIZE; i += span) {
                    int next = i + span / 2;
                    double r = re[next] * c - im[next] * s, v = re[next] * s + im[next] * c;
                    re[next] = re[i] - r; im[next] = im[i] - v;
                    re[i] += r; im[i] += v;
                }
            }
        }
        for (int i = 0; i < sum.length; i++) sum[i] += (re[i] * re[i] + im[i] * im[i]) * 16.0 / (WINDOW * WINDOW);
    }

    private static boolean lpc(double[] window, double[] a) {
        double[] correlation = new double[ORDER + 1], x = new double[WINDOW], prior = new double[ORDER + 1];
        for (int i = 1; i < WINDOW; i++) x[i] = HANN[i] * (window[i] - .96 * window[i - 1]);
        for (int k = 0; k <= ORDER; k++) for (int i = k; i < WINDOW; i++) correlation[k] += x[i] * x[i - k];
        double error = correlation[0] * 1.00001;
        Arrays.fill(a, 0);
        a[0] = 1;
        for (int k = 1; k <= ORDER; k++) {
            if (error < 1e-14) return false;
            double reflection = correlation[k];
            for (int j = 1; j < k; j++) reflection += a[j] * correlation[k - j];
            reflection = -reflection / error;
            if (Math.abs(reflection) >= 1) return false;
            System.arraycopy(a, 0, prior, 0, k);
            for (int j = 1; j < k; j++) a[j] = prior[j] + reflection * prior[k - j];
            a[k] = reflection;
            error *= 1 - reflection * reflection;
        }
        return true;
    }

    private static final double[][] COS = basis(true), SIN = basis(false);
    private static double[][] basis(boolean cosine) {
        double[][] result = new double[FFT_SIZE / 2 + 1][ORDER + 1];
        for (int i = 0; i < result.length; i++) for (int k = 0; k <= ORDER; k++) {
            double angle = 2 * Math.PI * k * i / FFT_SIZE;
            result[i][k] = cosine ? Math.cos(angle) : Math.sin(angle);
        }
        return result;
    }

    private static double[] formants(double[] a, double[] envelope) {
        double[] peaks = {Double.NaN, Double.NaN, Double.NaN};
        for (int i = 0; i < envelope.length; i++) {
            double real = 0, imag = 0;
            for (int k = 0; k <= ORDER; k++) { real += a[k] * COS[i][k]; imag += a[k] * SIN[i][k]; }
            envelope[i] = -10 * Math.log10(Math.max(1e-10, real * real + imag * imag));
        }
        int used = 0;
        for (int i = 9; i < 172 && used < 3; i++) {
            if (envelope[i] <= envelope[i - 1] || envelope[i] <= envelope[i + 1]) continue;
            double prominence = envelope[i] - Math.max(envelope[i - 6], envelope[i + 6]);
            if (prominence < 1.2) continue;
            double left = envelope[i - 1], mid = envelope[i], right = envelope[i + 1];
            double bin = i + .5 * (left - right) / (left - 2 * mid + right);
            double frequency = bin * RATE / FFT_SIZE;
            if (used == 0 && frequency > 1150) break;
            if (used == 1 && (frequency < 650 || frequency > 3000)) continue;
            if (used == 2 && frequency < 1400) continue;
            if (used == 0 || frequency - peaks[used - 1] >= 180) peaks[used++] = frequency;
        }
        return peaks;
    }

    private static Summary summarize(List<Frame> frames, double[] spectrum) {
        double[] voiced = frames.stream().filter(f -> f.confidence >= .8 && Double.isFinite(f.hz))
                .mapToDouble(Frame::hz).sorted().toArray();
        int[] notes = new int[128];
        double hnr = frames.stream().mapToDouble(Frame::hnr).filter(Double::isFinite).average().orElse(Double.NaN);
        double tilt = tilt(spectrum);
        double[] levels = frames.stream().filter(f -> f.level > -60).mapToDouble(Frame::level).sorted().toArray();
        double levelRange = levels.length < 5 ? Double.NaN : levels[(int) (.9 * (levels.length - 1))] - levels[(int) (.1 * (levels.length - 1))];
        if (voiced.length == 0) return new Summary(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                Double.NaN, Double.NaN, Double.NaN, 0, Double.NaN, Double.NaN, Double.NaN, hnr, tilt, levelRange);
        int mostCommon = 0;
        for (double hz : voiced) {
            int note = (int) Math.round(midi(hz));
            if (++notes[note] > notes[mostCommon]) mostCommon = note;
        }
        double low = Double.POSITIVE_INFINITY, high = 0;
        int longest = 0, start = 0;
        double variation = Double.NaN, vibrato = Double.NaN, depth = Double.NaN;
        while (start < frames.size()) {
            Frame first = frames.get(start);
            int end = start + 1;
            if (Double.isFinite(first.hz) && first.confidence >= .8) {
                double center = midi(first.hz);
                while (end < frames.size()) {
                    Frame frame = frames.get(end);
                    if (frame.confidence < .8 || !Double.isFinite(frame.hz) || Math.abs(midi(frame.hz) - center) > .65) break;
                    end++;
                }
                int length = end - start;
                if (length >= 9) {
                    double mean = 0;
                    for (int i = start; i < end; i++) mean += midi(frames.get(i).hz);
                    mean /= length;
                    low = Math.min(low, hz(mean)); high = Math.max(high, hz(mean));
                    if (length > longest) {
                        longest = length;
                        double square = 0;
                        int crossings = 0;
                        double previous = 0;
                        for (int i = start; i < end; i++) {
                            double cents = 100 * (midi(frames.get(i).hz) - mean);
                            square += cents * cents;
                            if (i > start && cents > 0 && previous <= 0) crossings++;
                            previous = cents;
                        }
                        variation = Math.sqrt(square / length);
                        double frequency = crossings * 1000d / (length * HOP_MS);
                        boolean periodic = length >= 35 && variation > 5 && frequency >= 3 && frequency <= 9;
                        vibrato = periodic ? frequency : Double.NaN;
                        depth = periodic ? variation * Math.sqrt(2) : Double.NaN;
                    }
                }
            }
            start = end;
        }
        return new Summary(voiced[0], voiced[voiced.length - 1], Double.isFinite(low) ? low : Double.NaN,
                high > 0 ? high : Double.NaN, Arrays.stream(voiced).average().orElseThrow(),
                (voiced[voiced.length / 2] + voiced[(voiced.length - 1) / 2]) / 2,
                hz(mostCommon), midi(voiced[voiced.length - 1]) - midi(voiced[0]), longest * HOP_MS / 1000d,
                variation, vibrato, depth, hnr, tilt, levelRange);
    }

    private static double tilt(double[] spectrum) {
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        int n = 0;
        for (int bin = 9; bin < 172; bin++) {
            double y = spectrum[bin];
            if (!Double.isFinite(y) || y < -90) continue;
            double x = Math.log(bin) / Math.log(2);
            sx += x; sy += y; sxx += x * x; sxy += x * y; n++;
        }
        return n > 1 ? (n * sxy - sx * sy) / (n * sxx - sx * sx) : Double.NaN;
    }
}
