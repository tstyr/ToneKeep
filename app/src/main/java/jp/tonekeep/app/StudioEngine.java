package jp.tonekeep.app;

import android.content.Context;
import android.net.Uri;
import jp.tonekeep.app.studio.engine.BlockEffects;
import jp.tonekeep.app.studio.engine.CorrectionPlan;
import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.engine.NativeVoice;
import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.StudioSettings;

import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static jp.tonekeep.app.studio.engine.StudioFilters.*;

final class StudioEngine {
    static final List<String> FORMATS = List.of("flac", "wav", "mp3", "m4a", "opus", "ogg", "wav32", "wav16", "copy");
    static final List<String> LABELS = List.of("FLAC · 24bit", "WAV · 24bit", "MP3 · 320kbps", "M4A / AAC · 256kbps",
            "Opus · 192kbps · 48 kHz", "Ogg / Vorbis · 品質8", "WAV · 32bit float", "WAV · 16bit", "元ファイルをコピー");
    private static final Pattern PEAK = Pattern.compile("Peak level dB:\\s*(-?\\d+(?:\\.\\d+)?)");

    record Source(File file, int rate, int channels, int ms, String codec, String container) { }
    record Render(File file, Map<EffectChain.Kind, BlockEffects.Meter> meters, double peak) { }
    private record Loudness(double integrated, double truePeak) { }
    private record Pcm(File file, int channels) { }

    private final Context context;
    private final File dir;
    private final String id;
    private final BooleanSupplier active;
    private int sequence;

    StudioEngine(Context context, File dir, String id, BooleanSupplier active) throws IOException {
        this.context = context.getApplicationContext();
        this.dir = dir;
        this.id = id;
        this.active = active;
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("作業フォルダーを作成できません。");
    }

    static InputStream open(Context context, String uri) throws IOException {
        Uri address = Uri.parse(uri);
        InputStream stream;
        if ("content".equals(address.getScheme())) stream = context.getContentResolver().openInputStream(address);
        else if ("file".equals(address.getScheme()) && address.getPath() != null) {
            File file = new File(address.getPath()).getCanonicalFile();
            File imports = new File(context.getFilesDir(), "studio-imports").getCanonicalFile();
            if (!imports.equals(file.getParentFile())) throw new IOException("音源の保存先を確認できません。");
            stream = Files.newInputStream(file.toPath());
        } else throw new IOException("端末内の音源を選択してください。");
        if (stream == null) throw new IOException("音源を開けません。");
        return stream;
    }

    static void copy(InputStream from, OutputStream to, BooleanSupplier active) throws Exception {
        byte[] data = new byte[65536];
        int n;
        while ((n = from.read(data)) >= 0) {
            if (!active.getAsBoolean()) throw new InterruptedException();
            to.write(data, 0, n);
        }
    }

    Source source(String uri) throws Exception {
        File source = temp(".input");
        try (InputStream from = open(context, uri); OutputStream to = Files.newOutputStream(source.toPath())) {
            copy(from, to, active);
        }
        return probe(source);
    }

    Source probe(File file) throws Exception {
        String result = execute("libffprobe.so", List.of("-v", "error", "-protocol_whitelist", "file,pipe",
                "-select_streams", "a:0", "-show_entries", "stream=codec_name,sample_rate,channels,duration:format=duration,format_name",
                "-of", "json", file.getAbsolutePath()), null);
        JSONObject json = new JSONObject(result);
        var streams = json.optJSONArray("streams");
        if (streams == null || streams.length() == 0) throw new IOException("音声トラックが見つかりません。");
        JSONObject stream = streams.getJSONObject(0);
        JSONObject format = json.optJSONObject("format");
        double seconds = stream.optDouble("duration", 0);
        if (!(seconds > 0) && format != null) seconds = format.optDouble("duration", 0);
        int rate = stream.optInt("sample_rate"), channels = stream.optInt("channels");
        if (!(seconds > 0 && seconds < Integer.MAX_VALUE / 2000d) || rate < 8000 || rate > 384000 || channels < 1 || channels > 32) {
            throw new IOException("音源の長さ・サンプルレート・チャンネル数を確認してください。");
        }
        return new Source(file, rate, channels, Math.max(1, (int) Math.round(seconds * 1000)),
                stream.optString("codec_name"), format == null ? "" : format.optString("format_name"));
    }

    File monoPcm(File file, int rate) throws Exception {
        File output = temp(".f32");
        ff(input(file), List.of("aformat=channel_layouts=mono", "aresample=" + rate), null, "pcm_f32le", "f32le", output, null);
        return output;
    }

    File waveformPcm(Source source) throws Exception {
        File output = temp(".f32");
        // Keep the stereo channels apart so out-of-phase audio still shows up.
        ff(input(source.file), List.of("aformat=channel_layouts=" + Math.min(2, source.channels) + "c", "aresample=8000"),
                null, "pcm_f32le", "f32le", output, null);
        return output;
    }

    double loudness(File file, boolean dualMono) throws Exception { return measureLoudness(file, dualMono).integrated; }

    private Loudness measureLoudness(File file, boolean dualMono) throws Exception {
        List<String> args = new ArrayList<>(List.of("-nostdin", "-hide_banner", "-nostats", "-v", "info"));
        args.addAll(input(file));
        args.addAll(List.of("-map", "0:a:0", "-af", "loudnorm=I=-16:TP=-1:LRA=11:print_format=json:dual_mono=" + (dualMono ? 1 : 0), "-f", "null", "-"));
        File log = temp(".log");
        PitchEngine.execute(context, "libffmpeg.so", args, id, log, active, null);
        String text = new String(Files.readAllBytes(log.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        int open = text.lastIndexOf('{'), close = text.lastIndexOf('}');
        if (open < 0 || close <= open) throw new IOException("ラウドネスを測定できません。");
        JSONObject stats = new JSONObject(text.substring(open, close + 1));
        return new Loudness(stats.optDouble("input_i", Double.NEGATIVE_INFINITY),
                stats.optDouble("input_tp", Double.NEGATIVE_INFINITY));
    }

    Render render(Source source, StudioSettings settings, int start, int end,
                  EffectChain.Kind monitor, PitchEngine.Progress progress) throws Exception {
        StudioSettings.Voice voice = settings.voice();
        int rate = source.rate;
        if (settings.scope() == StudioSettings.Scope.TRIM) {
            start = Math.max(start, settings.startMs());
            end = Math.min(end, settings.endMs() == 0 ? source.ms : settings.endMs());
        }
        end = Math.min(end, source.ms);
        if (end <= start) throw new IOException("音源の範囲を確認してください。");
        double duration = (end - start) / (1000d * voice.speed());
        progress.update(5, "浮動小数点 PCM に変換中");
        List<String> sourceInput = new ArrayList<>(List.of("-ss", number(start / 1000d)));
        sourceInput.addAll(input(source.file));
        List<String> filters = new ArrayList<>(List.of("atrim=duration=" + number((end - start) / 1000d), "asetpts=PTS-STARTPTS"));
        if (voice.varispeed() && voice.tempoPercent() != 100) {
            filters.add("asetrate=" + Math.round(rate * voice.speed()));
            filters.add("aresample=" + rate);
        }
        File decoded = temp(".wav");
        ff(sourceInput, filters, null, "pcm_f32le", "wav", decoded, null);
        Pcm pcm = new Pcm(decoded, source.channels);
        if (voice.hasVoiceProcessing()) {
            File in = raw(pcm), out = temp(".f32");
            try {
                NativeVoice.render(in.getAbsolutePath(), out.getAbsolutePath(), rate, source.channels,
                        voice.pitchRatio(), voice.varispeed() ? 1 : voice.speed(), voice.mode().ordinal(), voice.formantRatio(),
                        fraction -> { progress.update(10 + (int) (fraction * 44), "Rubber Band R3 で処理中"); return active.getAsBoolean(); });
                if (out.length() == 0) throw new IOException("音源が R3 処理には短すぎます。");
                pcm = new Pcm(wav(out, rate, source.channels), source.channels);
                Files.deleteIfExists(decoded.toPath());
            } finally {
                Files.deleteIfExists(in.toPath());
                Files.deleteIfExists(out.toPath());
            }
        }
        if (settings.correction().processes()) {
            var correction = settings.correction();
            double left = correction.selectedOnly() ? Math.max(0, (settings.startMs() - start) / voice.speed()) : 0;
            double right = correction.selectedOnly() ? settings.endMs() > 0 ? Math.min(duration * 1000, (settings.endMs() - start) / voice.speed()) : 0
                    : duration * 1000;
            if (right > left) pcm = correct(pcm, rate, correction, left, right, progress);
        }
        var meters = new EnumMap<EffectChain.Kind, BlockEffects.Meter>(EffectChain.Kind.class);
        if (settings.effects().enabled()) {
            Pcm dry = pcm;
            boolean limited = settings.scope() == StudioSettings.Scope.EFFECTS_IN_RANGE;
            double left = Math.max(0, (settings.startMs() - start) / (1000d * voice.speed()));
            double right = Math.min(duration, ((settings.endMs() == 0 ? source.ms : settings.endMs()) - start) / (1000d * voice.speed()));
            if (!limited || right > left) {
                progress.update(56, "エフェクトを適用中");
                pcm = effects(pcm, settings.effects(), rate, duration, meters, dry, limited, monitor);
                if (limited && !dry.equals(pcm)) {
                    File mixed = blend(dry, pcm, left, right);
                    Files.deleteIfExists(dry.file.toPath());
                    Files.deleteIfExists(pcm.file.toPath());
                    pcm = new Pcm(mixed, dry.channels);
                }
            }
        }
        double peak = peak(pcm.file);
        return new Render(pcm.file, Map.copyOf(meters), peak);
    }

    private Pcm correct(Pcm pcm, int rate, jp.tonekeep.app.studio.model.PitchCorrection correction,
                        double left, double right, PitchEngine.Progress progress) throws Exception {
        progress.update(55, "単音ボーカルのピッチを分析中");
        File mono = monoPcm(pcm.file, VocalAnalyzer.RATE), plan = temp(".plan");
        try {
            if (!CorrectionPlan.write(mono, plan, correction, left, right, active)) return pcm;
            File raw = raw(pcm), output = temp(".f32");
            try {
                NativeVoice.correct(raw.getAbsolutePath(), output.getAbsolutePath(), plan.getAbsolutePath(),
                        rate, pcm.channels, correction.preserveFormants(),
                        fraction -> { progress.update(55 + (int) (fraction * 7), "ピッチを補正中"); return active.getAsBoolean(); });
                File corrected = wav(output, rate, pcm.channels);
                if (correction.selectedOnly()) {
                    File mixed = blend(pcm, new Pcm(corrected, pcm.channels), left / 1000, right / 1000);
                    Files.deleteIfExists(corrected.toPath());
                    corrected = mixed;
                }
                Files.deleteIfExists(pcm.file.toPath());
                return new Pcm(corrected, pcm.channels);
            } finally {
                Files.deleteIfExists(raw.toPath());
                Files.deleteIfExists(output.toPath());
            }
        } finally {
            Files.deleteIfExists(mono.toPath());
            Files.deleteIfExists(plan.toPath());
        }
    }

    private File blend(Pcm dry, Pcm wet, double left, double right) throws Exception {
        File mixed = temp(".wav");
        double fade = Math.min(.012, (right - left) / 2);
        String weight = "clip(min((t-" + number(left) + ")/" + number(fade) + ",("
                + number(right) + "-t)/" + number(fade) + ")\\,0\\,1)";
        var inputs = new ArrayList<>(input(dry.file));
        inputs.addAll(input(wet.file));
        String graph = "[0:a]aeval=exprs='val(ch)*(1-" + weight + ")':c=same[a];"
                + "[1:a]aformat=channel_layouts=" + dry.channels + "c,aeval=exprs='val(ch)*" + weight + "':c=same[b];"
                + "[a][b]amix=inputs=2:duration=first:normalize=0[mix]";
        ff(inputs, List.of(), graph, "pcm_f32le", "wav", mixed, null);
        return mixed;
    }

    private Pcm effects(Pcm pcm, EffectChain chain, int rate, double duration,
                        Map<EffectChain.Kind, BlockEffects.Meter> meters, Pcm dry,
                        boolean keepDry, EffectChain.Kind monitor) throws Exception {
        List<String> pending = new ArrayList<>();
        int channels = pcm.channels;
        for (var effect : chain.items()) {
            if (!effect.enabled()) continue;
            switch (effect.kind()) {
                case COMPRESSOR, DEESSER, REVERB, DELAY, NORMALIZE -> {
                    pcm = filter(pcm, pending, channels, dry, keepDry);
                    pending.clear();
                    if (effect.kind() == EffectChain.Kind.NORMALIZE) {
                        boolean lufs = effect.value(0) == 1;
                        double measured = lufs ? loudness(pcm.file, channels == 1) : peak(pcm.file);
                        if (Double.isFinite(measured)) {
                            double adjustment = (lufs ? effect.value(2) : effect.value(1)) - measured;
                            pending.add("volume=" + number(Math.min(36, adjustment)) + "dB");
                        }
                    } else {
                        File input = raw(pcm), output = temp(".f32");
                        try {
                            meters.put(effect.kind(), BlockEffects.apply(input, output, rate, channels, effect, active));
                            File next = wav(output, rate, channels);
                            if (!keepDry || !dry.equals(pcm)) Files.deleteIfExists(pcm.file.toPath());
                            pcm = new Pcm(next, channels);
                        } finally {
                            Files.deleteIfExists(input.toPath());
                            Files.deleteIfExists(output.toPath());
                        }
                    }
                }
                default -> {
                    var filters = filters(effect, rate, channels, duration);
                    if (effect.kind() == monitor && effect.kind() == EffectChain.Kind.DENOISE) {
                        pending.clear();
                        pending.add(filters.get(filters.size() - 1) + ":om=n");
                        return filter(pcm, pending, channels, dry, keepDry);
                    }
                    pending.addAll(filters);
                    if (effect.kind() == EffectChain.Kind.STEREO && effect.value(2) == 1) channels = 1;
                }
            }
        }
        return filter(pcm, pending, channels, dry, keepDry);
    }

    private Pcm filter(Pcm pcm, List<String> filters, int channels, Pcm dry, boolean keepDry) throws Exception {
        if (filters.isEmpty()) return pcm;
        File output = temp(".wav");
        ff(input(pcm.file), filters, null, "pcm_f32le", "wav", output, null);
        if (!keepDry || !dry.equals(pcm)) Files.deleteIfExists(pcm.file.toPath());
        return new Pcm(output, channels);
    }

    double peak(File file) throws Exception {
        File log = temp(".log");
        var args = new PitchSettings(0, true, "wav").peakArgs(file);
        PitchEngine.execute(context, "libffmpeg.so", args, id, log, active, null);
        var match = PEAK.matcher(new String(Files.readAllBytes(log.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        double peak = Double.NEGATIVE_INFINITY;
        while (match.find()) peak = Math.max(peak, Double.parseDouble(match.group(1)));
        return peak;
    }

    File previewFile(File file, double peak) throws Exception {
        File output = temp(".wav");
        double gain = peak > -.1 ? -.1 - peak : 0;
        ff(input(file), List.of("volume=" + number(gain) + "dB"), null, "pcm_s16le", "wav", output, null);
        return output;
    }

    File export(Source source, StudioSettings settings, String format, PitchEngine.Progress progress) throws Exception {
        if (!FORMATS.contains(format)) throw new IOException("この書き出し形式には対応していません。");
        if ("copy".equals(format)) {
            if (!settings.unchanged()) throw new IOException("元ファイルをコピーするには加工をリセットしてください。");
            String extension = switch (source.codec) {
                case "flac" -> "flac";
                case "mp3" -> "mp3";
                case "aac", "alac" -> "m4a";
                case "opus" -> "opus";
                case "vorbis" -> "ogg";
                default -> source.codec.startsWith("pcm_") ? "wav" : "";
            };
            String detected = execute("libffprobe.so", List.of("-v", "error", "-protocol_whitelist", "file,pipe",
                    "-show_entries", "format=format_name", "-of", "default=nw=1:nk=1", source.file.getAbsolutePath()), null);
            if (extension.isBlank() || !copyContainer(extension, detected.strip())) {
                throw new IOException("このコンテナは元ファイルのコピーに対応していません。");
            }
            File output = temp("." + extension);
            Files.move(source.file.toPath(), output.toPath());
            return output;
        }

        Render render = settings.unchanged()
                ? new Render(source.file, Map.of(), peak(source.file))
                : render(source, settings, 0, source.ms, null, progress);
        String extension = format.startsWith("wav") ? "wav" : format;
        File output = temp("." + extension);
        boolean lossy = List.of("mp3", "m4a", "opus", "ogg").contains(format);
        double peak = render.peak;
        if (lossy) {
            progress.update(76, "True Peak を測定中");
            peak = Math.max(peak, measureLoudness(render.file, false).truePeak);
        }
        double gain = (peak > -.1 ? -.1 - peak : 0) - (lossy ? 2 : 0);
        var args = new ArrayList<>(base());
        args.addAll(input(render.file));
        args.addAll(input(source.file));
        args.addAll(List.of("-map", "0:a:0", "-map_metadata", "1", "-map_chapters", "-1", "-af", "volume=" + number(gain) + "dB"));
        switch (format) {
            case "flac" -> args.addAll(List.of("-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-compression_level", "5"));
            case "wav" -> args.addAll(List.of("-c:a", "pcm_s24le", "-rf64", "auto"));
            case "wav32" -> args.addAll(List.of("-c:a", "pcm_f32le", "-rf64", "auto"));
            case "wav16" -> args.addAll(List.of("-c:a", "pcm_s16le", "-rf64", "auto"));
            case "mp3" -> args.addAll(List.of("-c:a", "libmp3lame", "-b:a", "320k", "-id3v2_version", "3"));
            case "m4a" -> args.addAll(List.of("-c:a", "aac", "-b:a", "256k", "-movflags", "+faststart"));
            case "opus" -> args.addAll(List.of("-c:a", "libopus", "-b:a", "192k", "-ar", "48000"));
            case "ogg" -> args.addAll(List.of("-c:a", "libvorbis", "-q:a", "8"));
            default -> throw new IOException("不明な書き出し形式です。");
        }
        int sourceChannels = List.of("mp3", "opus").contains(format) ? 2 : 0;
        if (sourceChannels > 0 && probe(render.file).channels > sourceChannels) args.addAll(List.of("-ac", "2"));
        if (format.equals("mp3") && !List.of(32000, 44100, 48000).contains(source.rate)) args.addAll(List.of("-ar", "48000"));
        args.add(output.getAbsolutePath());
        progress.update(83, "音声をエンコード中");
        execute("libffmpeg.so", args, seconds -> progress.update(83 + Math.min(14, (int) (seconds * 14000 / source.ms)), "音声をエンコード中"));
        return output;
    }

    private static boolean copyContainer(String extension, String container) {
        return switch (extension) {
            case "wav", "flac", "mp3" -> extension.equals(container);
            case "m4a" -> container.contains("m4a");
            case "opus", "ogg" -> container.equals("ogg");
            default -> false;
        };
    }

    private File raw(Pcm input) throws Exception {
        File output = temp(".f32");
        ff(input(input.file), List.of(), null, "pcm_f32le", "f32le", output, null);
        return output;
    }

    private File wav(File raw, int rate, int channels) throws Exception {
        File output = temp(".wav");
        ff(List.of("-f", "f32le", "-ar", Integer.toString(rate), "-ac", Integer.toString(channels), "-i", raw.getAbsolutePath()),
                List.of(), null, "pcm_f32le", "wav", output, null);
        return output;
    }

    private static List<String> base() {
        return List.of("-nostdin", "-hide_banner", "-y", "-v", "error", "-nostats", "-progress", "pipe:1");
    }

    private static List<String> input(File file) {
        return List.of("-protocol_whitelist", "file,pipe", "-i", file.getAbsolutePath());
    }

    private File temp(String suffix) { return new File(dir, "studio-" + ++sequence + suffix); }

    private void ff(List<String> input, List<String> filters, String graph, String codec,
                    String format, File output, PitchEngine.TimeProgress progress) throws Exception {
        var args = new ArrayList<>(base());
        args.addAll(input);
        if (graph == null) args.addAll(List.of("-map", "0:a:0"));
        else args.addAll(List.of("-filter_complex", graph, "-map", "[mix]"));
        if (!filters.isEmpty()) args.addAll(List.of("-af", String.join(",", filters)));
        args.addAll(List.of("-c:a", codec, "-f", format));
        if ("wav".equals(format)) args.addAll(List.of("-rf64", "auto"));
        args.add(output.getAbsolutePath());
        execute("libffmpeg.so", args, progress);
    }

    private String execute(String binary, List<String> args, PitchEngine.TimeProgress progress) throws Exception {
        File log = temp(".log");
        return PitchEngine.execute(context, binary, args, id, log, active, progress);
    }
}
