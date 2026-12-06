package jp.tonekeep.app.studio.model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.List;
import java.util.Objects;

public record StudioSettings(Voice voice, EffectChain effects, int startMs, int endMs, Scope scope, PitchCorrection correction) {
    public enum Formants { PRESERVE, FOLLOW, CUSTOM }
    public enum Scope { ALL, TRIM, EFFECTS_IN_RANGE }

    public record Voice(int pitchTenths, Formants mode, int formantTenths, int tempoPercent, boolean varispeed) {
        public Voice {
            Objects.requireNonNull(mode);
            if (Math.abs((long) pitchTenths) > 120 || Math.abs((long) formantTenths) > 60
                    || tempoPercent < 50 || tempoPercent > 200) throw new IllegalArgumentException("音声設定が範囲外です。");
        }

        public double pitchRatio() { return ratio(pitchTenths); }
        public double formantRatio() { return ratio(formantTenths); }
        public double speed() { return tempoPercent / 100d; }
        public boolean hasVoiceProcessing() {
            return pitchTenths != 0 || (!varispeed && tempoPercent != 100)
                    || (mode == Formants.CUSTOM && formantTenths != 0);
        }
        private static double ratio(int tenths) { return Math.pow(2, tenths / 120d); }
    }

    public static final Voice ORIGINAL = new Voice(0, Formants.PRESERVE, 0, 100, false);
    public static final StudioSettings DEFAULT = new StudioSettings(ORIGINAL, EffectChain.DEFAULT, 0, 0, Scope.ALL, PitchCorrection.DEFAULT);

    public StudioSettings {
        Objects.requireNonNull(voice);
        Objects.requireNonNull(effects);
        Objects.requireNonNull(scope);
        Objects.requireNonNull(correction);
        if (startMs < 0 || endMs < 0 || (endMs > 0 && endMs <= startMs)) throw new IllegalArgumentException("範囲を確認してください。");
    }

    public StudioSettings withVoice(Voice replacement) { return new StudioSettings(replacement, effects, startMs, endMs, scope, correction); }
    public StudioSettings withEffects(EffectChain replacement) { return new StudioSettings(voice, replacement, startMs, endMs, scope, correction); }
    public StudioSettings withRange(int start, int end, Scope selection) { return new StudioSettings(voice, effects, start, end, selection, correction); }

    public StudioSettings withCorrection(PitchCorrection replacement) {
        return new StudioSettings(voice, effects, startMs, endMs, scope, replacement);
    }

    public boolean unchanged() {
        return !voice.hasVoiceProcessing() && voice.tempoPercent == 100
                && !correction.processes() && !effects.enabled() && scope != Scope.TRIM;
    }

    public int sourceToOutput(int sourceMs) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, Math.round((sourceMs - (scope == Scope.TRIM ? startMs : 0)) / voice.speed())));
    }

    public int outputToSource(int outputMs) {
        return (int) Math.min(Integer.MAX_VALUE, Math.round(outputMs * voice.speed()) + (scope == Scope.TRIM ? startMs : 0));
    }

    public JSONObject toJson() throws JSONException {
        return new JSONObject().put("version", 1).put("pitchTenths", voice.pitchTenths)
                .put("formants", voice.mode.name()).put("formantTenths", voice.formantTenths)
                .put("tempoPercent", voice.tempoPercent).put("varispeed", voice.varispeed)
                .put("startMs", startMs).put("endMs", endMs).put("scope", scope.name())
                .put("effects", effects.toJson()).put("correction", correction.json());
    }

    public static StudioSettings fromJson(JSONObject json) throws JSONException {
        int version = json.optInt("version", 0);
        if (version < 0 || version > 1) throw new JSONException("この設定ファイルのバージョンには対応していません。");
        Voice voice = new Voice(json.has("pitchTenths") ? json.getInt("pitchTenths")
                : Math.multiplyExact(json.optInt("semitones", 0), 10),
                Formants.valueOf(json.optString("formants", json.optBoolean("preserveFormants", true) ? "PRESERVE" : "FOLLOW")),
                json.optInt("formantTenths"), json.optInt("tempoPercent", 100), json.optBoolean("varispeed"));
        JSONArray chain = json.optJSONArray("effects");
        return new StudioSettings(voice, chain == null ? EffectChain.DEFAULT : EffectChain.fromJson(chain),
                json.optInt("startMs"), json.optInt("endMs"), Scope.valueOf(json.optString("scope", "ALL")), PitchCorrection.fromJson(json.optJSONObject("correction")));
    }

    public static List<Preset> builtIns() {
        return List.of(preset("Natural", 0, 0, 100, EffectChain.DEFAULT),
                preset("Soft Vocal", 0, -7, 100, EffectChain.eqPreset("Treble Softening")),
                preset("Bright Vocal", 0, 12, 100, EffectChain.eqPreset("Vocal Clarity")),
                preset("Clear Vocal", 0, 4, 100, EffectChain.eqPreset("Vocal Clarity").enable(EffectChain.Kind.DENOISE)),
                preset("Warm Vocal", 0, -12, 100, EffectChain.eqPreset("Vocal Warmth")),
                preset("Karaoke Restore", 0, 0, 100, EffectChain.eqPreset("Bass Reduction").enable(EffectChain.Kind.LIMITER)),
                preset("Voice Practice", 0, 0, 85, EffectChain.DEFAULT.enable(EffectChain.Kind.COMPRESSOR)),
                preset("Slow Practice", 0, 0, 70, EffectChain.DEFAULT));
    }

    private static Preset preset(String name, int pitch, int formants, int tempo, EffectChain effects) {
        return new Preset(name, new StudioSettings(new Voice(pitch, Formants.CUSTOM, formants, tempo, false),
                effects, 0, 0, Scope.ALL, PitchCorrection.DEFAULT));
    }

    public record Preset(String name, StudioSettings settings) { }
}
