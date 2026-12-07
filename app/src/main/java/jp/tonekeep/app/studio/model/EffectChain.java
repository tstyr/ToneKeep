package jp.tonekeep.app.studio.model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

public record EffectChain(List<Effect> items) {
    public enum Kind {
        INPUT("入力ゲイン", p("ゲイン", "dB", -24, 24, 0)),
        EQ("EQ"),
        COMPRESSOR("コンプレッサー", p("Threshold", "dBFS", -60, 0, -20), p("Ratio", ":1", 1, 20, 3),
                p("Attack", "ms", 1, 200, 20), p("Release", "ms", 10, 1500, 180), p("Knee", "dB", 0, 18, 6),
                p("Makeup", "dB", 0, 24, 0)),
        DENOISE("FFT ノイズ除去", p("除去強度", "dB", 1, 30, 9), p("ノイズフロア", "dBFS", -80, -20, -50),
                p("低域カット", "Hz", 0, 180, 0), p("ハム", "Hz (0 / 50 / 60)", 0, 60, 0)),
        GATE("ノイズゲート", p("Threshold", "dBFS", -80, -6, -45),
                p("Attack", "ms", 1, 200, 12), p("Release", "ms", 10, 1500, 160)),
        DEESSER("ディエッサー", p("対象周波数", "Hz", 2500, 12000, 6500),
                p("強度", "%", 0, 100, 50), p("Threshold", "dBFS", -60, 0, -24), p("最大減衰", "dB", 0, 24, 8)),
        REVERB("リバーブ", p("Room / Studio / Hall / Plate", "", 0, 3, 1),
                p("Decay", "ms", 100, 6000, 1300), p("Pre-delay", "ms", 0, 200, 18),
                p("Wet", "%", 0, 100, 18), p("Damping", "%", 0, 100, 60)),
        DELAY("ディレイ", p("Delay", "ms", 10, 2000, 280), p("Feedback", "%", 0, 90, 28),
                p("Wet", "%", 0, 100, 18), p("BPM (0 = ms)", "BPM", 0, 300, 0)),
        STEREO("ステレオ", p("幅", "%", 0, 200, 100), p("左右バランス", "%", -100, 100, 0), p("モノラル", "0 / 1", 0, 1, 0)),
        FADE("フェード", p("イン", "ms", 0, 10000, 150), p("アウト", "ms", 0, 10000, 300)),
        GAIN("出力ゲイン", p("ゲイン", "dB", -24, 24, 0)),
        NORMALIZE("ノーマライズ", p("ピーク / LUFS", "0 / 1", 0, 1, 0),
                p("ピーク目標", "dBFS", -24, 0, -1), p("ラウドネス目標", "LUFS", -36, -9, -16)),
        LIMITER("リミッター", p("上限", "dBFS", -18, 0, -1), p("Release", "ms", 10, 600, 75));

        public final String label;
        public final List<Parameter> parameters;
        Kind(String label, Parameter... parameters) { this.label = label; this.parameters = List.of(parameters); }

        private static Parameter p(String name, String unit, int min, int max, int initial) {
            return new Parameter(name, unit, min, max, initial);
        }
    }
    public record Parameter(String label, String unit, int min, int max, int initial) { }

    public enum Filter { BELL, LOW_SHELF, HIGH_SHELF, HIGH_PASS, LOW_PASS, NOTCH }
    public record Band(Filter filter, int hz, int gainTenths, int qHundredths, boolean enabled) {
        public Band {
            if (filter == null || hz < 20 || hz > 20000 || Math.abs((long) gainTenths) > 240
                    || qHundredths < 10 || qHundredths > 2000) throw new IllegalArgumentException("EQ設定が範囲外です。");
        }
    }

    public record Effect(Kind kind, boolean enabled, List<Integer> values, List<Band> bands) {
        public Effect {
            values = List.copyOf(values);
            bands = List.copyOf(bands);
            if (values.size() != kind.parameters.size() || bands.size() != (kind == Kind.EQ ? 6 : 0)) {
                throw new IllegalArgumentException("エフェクトの設定数が違います。");
            }
            for (int i = 0; i < values.size(); i++) {
                Parameter p = kind.parameters.get(i);
                if (values.get(i) < p.min || values.get(i) > p.max) throw new IllegalArgumentException(p.label + " が範囲外です。");
            }
            if (kind == Kind.DENOISE && v(3, values) != 0 && v(3, values) != 50 && v(3, values) != 60) {
                throw new IllegalArgumentException("ハム除去は 0 / 50 / 60 Hz で指定してください。");
            }
        }
        private static int v(int i, List<Integer> values) { return values.get(i); }
        public int value(int i) { return values.get(i); }
        public Effect enabled(boolean on) { return new Effect(kind, on, values, bands); }
        public Effect withBand(int index, Band band) {
            var next = new ArrayList<>(bands); next.set(index, band);
            return new Effect(kind, enabled, values, next);
        }

        public static Effect defaults(Kind kind) {
            var defaults = new ArrayList<Integer>();
            for (Parameter parameter : kind.parameters) defaults.add(parameter.initial());
            return new Effect(kind, false, defaults, kind == Kind.EQ ? List.of(
                    new Band(Filter.LOW_SHELF, 80, 0, 71, true), new Band(Filter.BELL, 180, 0, 100, true),
                    new Band(Filter.BELL, 500, 0, 110, true), new Band(Filter.BELL, 1500, 0, 100, true),
                    new Band(Filter.BELL, 3500, 0, 120, true), new Band(Filter.HIGH_SHELF, 8400, 0, 71, true)) : List.of());
        }
    }

    public EffectChain {
        items = List.copyOf(items);
        var kinds = EnumSet.noneOf(Kind.class);
        for (Effect item : items) if (!kinds.add(item.kind)) throw new IllegalArgumentException("重複するエフェクトです。");
    }

    public static final EffectChain DEFAULT = defaults();

    private static EffectChain defaults() {
        var items = new ArrayList<Effect>();
        for (Kind kind : Kind.values()) items.add(Effect.defaults(kind));
        return new EffectChain(items);
    }

    public boolean enabled() {
        for (Effect item : items) if (item.enabled) return true;
        return false;
    }
    public Effect get(Kind kind) {
        for (Effect item : items) if (item.kind == kind) return item;
        return Effect.defaults(kind);
    }
    public EffectChain enable(Kind kind) { return replace(get(kind).enabled(true)); }
    public EffectChain replace(Effect effect) {
        var next = new ArrayList<>(items);
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).kind == effect.kind) {
                next.set(i, effect);
                return new EffectChain(next);
            }
        }
        next.add(effect);
        return new EffectChain(next);
    }
    public EffectChain move(int from, int to) {
        var next = new ArrayList<>(items);
        next.add(to, next.remove(from));
        return new EffectChain(next);
    }

    public JSONArray toJson() throws JSONException {
        JSONArray chain = new JSONArray();
        for (Effect effect : items) {
            JSONArray bands = new JSONArray();
            for (Band b : effect.bands) {
                bands.put(new JSONObject().put("type", b.filter.name()).put("hz", b.hz)
                        .put("gain", b.gainTenths).put("q", b.qHundredths).put("on", b.enabled));
            }
            chain.put(new JSONObject().put("kind", effect.kind.name()).put("on", effect.enabled)
                    .put("values", new JSONArray(effect.values)).put("bands", bands));
        }
        return chain;
    }

    public static EffectChain fromJson(JSONArray json) throws JSONException {
        if (json.length() > Kind.values().length) throw new JSONException("エフェクトが多すぎます。");
        var items = new ArrayList<Effect>();
        for (int i = 0; i < json.length(); i++) {
            JSONObject entry = json.getJSONObject(i);
            Kind kind = Kind.valueOf(entry.getString("kind"));
            JSONArray values = entry.getJSONArray("values"), bands = entry.getJSONArray("bands");
            if (values.length() != kind.parameters.size() || bands.length() != (kind == Kind.EQ ? 6 : 0)) {
                throw new JSONException("エフェクトの設定数が違います。");
            }
            var numbers = new ArrayList<Integer>();
            var eq = new ArrayList<Band>();
            for (int j = 0; j < values.length(); j++) numbers.add(values.getInt(j));
            for (int j = 0; j < bands.length(); j++) {
                JSONObject b = bands.getJSONObject(j);
                eq.add(new Band(Filter.valueOf(b.getString("type")), b.getInt("hz"), b.getInt("gain"), b.getInt("q"), b.getBoolean("on")));
            }
            items.add(new Effect(kind, entry.getBoolean("on"), numbers, eq));
        }
        EffectChain chain = new EffectChain(items);
        for (Kind kind : Kind.values()) if (items.stream().noneMatch(effect -> effect.kind == kind)) chain = chain.replace(Effect.defaults(kind));
        return chain;
    }

    public static final List<String> EQ_PRESETS = List.of("Vocal Clarity", "Vocal Warmth", "Bass Reduction", "Treble Softening", "Bass Boost", "Flat");

    public static EffectChain eqPreset(String name) {
        Effect eq = Effect.defaults(Kind.EQ).enabled(true);
        eq = switch (name) {
            case "Vocal Clarity" -> eq.withBand(2, new Band(Filter.BELL, 420, -25, 100, true))
                    .withBand(4, new Band(Filter.BELL, 3300, 30, 115, true));
            case "Vocal Warmth" -> eq.withBand(1, new Band(Filter.BELL, 220, 25, 95, true));
            case "Bass Reduction" -> eq.withBand(0, new Band(Filter.HIGH_PASS, 90, 0, 71, true));
            case "Treble Softening" -> eq.withBand(5, new Band(Filter.HIGH_SHELF, 5800, -30, 71, true));
            case "Bass Boost" -> eq.withBand(0, new Band(Filter.LOW_SHELF, 115, 40, 71, true));
            default -> eq;
        };
        return DEFAULT.replace(eq);
    }
}
