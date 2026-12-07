package jp.tonekeep.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.StudioSettings;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

final class StudioTasks implements AutoCloseable {
    static final int PREVIEW_MS = 20000;
    private static final long CACHE_BYTES = 96L * 1024 * 1024;
    private static final int WAVE_POINTS = 8192;
    private static final java.util.Set<File> ACTIVE_ROOTS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final String TEMP_PREFIX = "studio-work-";
    record Audio(File file, int rate, int channels, int ms, String codec, String container, float[] wave) { }
    record Clip(File original, File processed, StudioEngine.Render render, double originalLufs,
                double processedLufs, boolean matchMeasured, int start, int end, double speed) { }
    record Comparison(VocalAnalyzer.Result original, VocalAnalyzer.Result processed, int sourceStart,
                      double speed, boolean full) { }
    private record Key(StudioSettings settings, int start, int end, EffectChain.Kind monitor) { }
    private record StoredClip(Clip clip, File directory) { }
    private record StoredAnalysis(Comparison result, Key key, boolean compare) { }
    interface Reply<T> { void done(T value); void error(Exception error); }
    private interface Work<T> { T run(String job, BooleanSupplier active) throws Exception; }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger generation = new AtomicInteger();
    private final File root;
    private final LinkedHashMap<Key, StoredClip> clips = new LinkedHashMap<>(16, .75f, true);
    private StudioEngine.Source source;
    private StoredAnalysis lastAnalysis;
    private Future<?> pending;
    private String id;
    private boolean closed;

    StudioTasks(Context context) {
        this.context = context.getApplicationContext();
        root = new File(this.context.getCacheDir(), TEMP_PREFIX + UUID.randomUUID());
        ACTIVE_ROOTS.add(root);
    }

    void load(String uri, Reply<Audio> reply) {
        submit((job, active) -> {
            discardStaleCache();
            StudioEngine engine = new StudioEngine(context, new File(root, "source"), job, active);
            source = engine.source(uri);
            File pcm = engine.waveformPcm(source);
            try {
                return new Audio(source.file(), source.rate(), source.channels(), source.ms(), source.codec(), source.container(), wave(pcm, Math.min(2, source.channels()), active));
            } finally { Files.deleteIfExists(pcm.toPath()); }
        }, reply);
    }

    void preview(StudioSettings settings, int position, EffectChain.Kind monitor, Reply<Clip> reply) {
        submit((job, active) -> {
            int start = Math.max(0, Math.min(source.ms() - 1, position));
            int end = (int) Math.min(source.ms(), (long) start + PREVIEW_MS);
            if (settings.scope() == StudioSettings.Scope.TRIM) {
                start = Math.max(start, settings.startMs());
                end = Math.min((int) Math.min(source.ms(), (long) start + PREVIEW_MS),
                        settings.endMs() == 0 ? source.ms() : settings.endMs());
            }
            Key key = new Key(settings, start, end, monitor);
            StoredClip previous = clips.get(key);
            if (previous != null) return previous.clip;
            File dir = new File(root, job);
            boolean saved = false;
            try {
                StudioEngine engine = new StudioEngine(context, dir, job, active);
                var original = engine.render(source, StudioSettings.DEFAULT, start, end, null, (p, m) -> { });
                var processed = settings.unchanged() ? original : engine.render(source, settings, start, end, monitor, (p, m) -> { });
                double a = engine.loudness(original.file(), source.channels() == 1);
                double b = original.equals(processed) ? a : engine.loudness(processed.file(), engine.probe(processed.file()).channels() == 1);
                boolean measured = Double.isFinite(a) && Double.isFinite(b) && a > -69 && b > -69;
                if (!measured) {
                    a = rms(engine.monoPcm(original.file(), 8000), active);
                    b = original.equals(processed) ? a : rms(engine.monoPcm(processed.file(), 8000), active);
                }
                File renderedA = engine.previewFile(original.file(), original.peak());
                File renderedB = original.equals(processed) ? renderedA : engine.previewFile(processed.file(), processed.peak());
                // The cached meters describe the float render before peak protection.
                a -= Math.max(0, original.peak() + .1);
                b -= Math.max(0, processed.peak() + .1);
                Clip clip = new Clip(renderedA, renderedB, processed, a, b, measured, start, end, settings.voice().speed());
                File[] files = dir.listFiles();
                if (files != null) for (File file : files) if (!file.equals(renderedA) && !file.equals(renderedB)) Files.deleteIfExists(file.toPath());
                // Keep recent files openable by MediaPlayer through a pending pause/seek.
                clips.put(key, new StoredClip(clip, dir));
                pruneClips();
                saved = true;
                return clip;
            } finally { if (!saved) clean(dir); }
        }, reply);
    }

    void analyze(StudioSettings settings, int start, int end, boolean compare, Reply<Comparison> reply) {
        submit((job, active) -> {
            int finish = end > 0 ? Math.min(end, source.ms()) : source.ms();
            if (settings.scope() == StudioSettings.Scope.TRIM) {
                startCheck(settings);
            }
            int from = settings.scope() == StudioSettings.Scope.TRIM ? Math.max(start, settings.startMs()) : start;
            int to = settings.scope() == StudioSettings.Scope.TRIM && settings.endMs() > 0 ? Math.min(finish, settings.endMs()) : finish;
            // Bound retained frames and CSV/JSON size. Long sources can be analyzed in successive selections.
            to = (int) Math.min(to, (long) from + 300000);
            Key key = new Key(settings, from, to, null);
            if (lastAnalysis != null && key.equals(lastAnalysis.key) && compare == lastAnalysis.compare) return lastAnalysis.result;
            File dir = new File(root, job);
            try {
                StudioEngine engine = new StudioEngine(context, dir, job, active);
                var original = engine.render(source, StudioSettings.DEFAULT, from, to, null, (p, m) -> { });
                var a = analyze(engine, original.file(), from, active);
                VocalAnalyzer.Result b = null;
                if (compare) {
                    var processed = settings.unchanged() ? original : engine.render(source, settings, from, to, null, (p, m) -> { });
                    b = processed == original ? a : analyze(engine, processed.file(), 0, active);
                }
                Comparison result = new Comparison(a, b, from, settings.voice().speed(), to == finish && from == start);
                lastAnalysis = new StoredAnalysis(result, key, compare);
                return result;
            } finally { clean(dir); }
        }, reply);
    }

    private void startCheck(StudioSettings settings) throws java.io.IOException {
        if (settings.startMs() >= source.ms()) throw new java.io.IOException("トリミング範囲を確認してください。");
    }

    private static VocalAnalyzer.Result analyze(StudioEngine engine, File file, int start, BooleanSupplier active) throws Exception {
        File pcm = engine.monoPcm(file, VocalAnalyzer.RATE);
        var analysis = VocalAnalyzer.analyze(pcm, start, active);
        double lufs = engine.loudness(file, false);
        return analysis.withLufs(lufs <= -69 ? Double.NaN : lufs);
    }

    private <T> void submit(Work<T> work, Reply<T> reply) {
        cancel();
        if (closed) return;
        int token = generation.get();
        String job = "studio-" + UUID.randomUUID();
        id = job;
        pending = worker.submit(() -> {
            BooleanSupplier active = () -> token == generation.get() && !Thread.currentThread().isInterrupted();
            try {
                T result = work.run(job, active);
                handler.post(() -> { if (!closed && token == generation.get()) reply.done(result); });
            } catch (Exception error) {
                handler.post(() -> { if (!closed && token == generation.get()) reply.error(error); });
            }
        });
    }

    void cancel() {
        generation.incrementAndGet();
        if (id != null) PitchEngine.cancel(id);
        if (pending != null) pending.cancel(true);
    }

    private static float[] wave(File file, int channels, BooleanSupplier active) throws Exception {
        float[] points = new float[WAVE_POINTS];
        scan(file, channels, active, (index, count, sample) -> {
            int bucket = Math.min(WAVE_POINTS - 1, (int) (index * WAVE_POINTS / count));
            points[bucket] = Math.max(points[bucket], Math.min(1, Math.abs(sample)));
        });
        return points;
    }

    private static double rms(File file, BooleanSupplier active) throws Exception {
        double[] sum = {0};
        long[] samples = {0};
        try {
            scan(file, 1, active, (index, count, sample) -> { sum[0] += sample * (double) sample; samples[0]++; });
            return samples[0] > 0 && sum[0] > 0 ? 10 * Math.log10(sum[0] / samples[0]) : Double.NEGATIVE_INFINITY;
        } finally { Files.deleteIfExists(file.toPath()); }
    }

    private interface Sample { void accept(long frame, long count, float value); }

    private static void scan(File file, int channels, BooleanSupplier active, Sample reader) throws Exception {
        byte[] bytes = new byte[16384];
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long count = file.length() / (4L * channels), index = 0;
        try (var input = new BufferedInputStream(new FileInputStream(file))) {
            int size = 0, n;
            while ((n = input.read(bytes, size, bytes.length - size)) > 0) {
                if (!active.getAsBoolean()) throw new InterruptedException();
                size += n;
                int i = 0;
                for (; i + 4 <= size; i += 4, index++) {
                    float sample = buffer.getFloat(i);
                    if (Float.isFinite(sample)) reader.accept(index / channels, count, sample);
                }
                System.arraycopy(bytes, i, bytes, 0, size - i);
                size -= i;
            }
        }
    }

    private void pruneClips() {
        long size = 0;
        for (StoredClip clip : clips.values()) size += bytes(clip);
        var cursor = clips.values().iterator();
        while ((clips.size() > 8 || size > CACHE_BYTES) && clips.size() > 1 && cursor.hasNext()) {
            StoredClip oldest = cursor.next();
            size -= bytes(oldest);
            clean(oldest.directory);
            cursor.remove();
        }
    }
    private static long bytes(StoredClip stored) {
        return stored.clip.original.length() + (stored.clip.original.equals(stored.clip.processed) ? 0 : stored.clip.processed.length());
    }

    @Override public void close() {
        closed = true;
        cancel();
        worker.execute(() -> {
            clean(root);
            ACTIVE_ROOTS.remove(root);
        });
        worker.shutdown();
    }

    private void discardStaleCache() {
        File[] roots = context.getCacheDir().listFiles((directory, name) -> name.startsWith(TEMP_PREFIX));
        if (roots == null) return;
        for (File old : roots) if (!ACTIVE_ROOTS.contains(old)) clean(old);
    }

    static void clean(File root) {
        File[] files = root.listFiles();
        if (files != null) for (File file : files) clean(file);
        try { Files.deleteIfExists(root.toPath()); } catch (java.io.IOException ignored) { }
    }
}
