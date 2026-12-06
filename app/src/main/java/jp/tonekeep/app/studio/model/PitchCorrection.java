package jp.tonekeep.app.studio.model;

import org.json.JSONException;
import org.json.JSONObject;

/** A monophonic correction plan. Range boundaries belong to StudioSettings. */
public record PitchCorrection(boolean enabled, Scale scale, int key, int strength, int retuneMs,
                              int toleranceCents, boolean keepVibrato, boolean preserveFormants, boolean selectedOnly) {
    public enum Scale { CHROMATIC, MAJOR, MINOR }
    public static final PitchCorrection DEFAULT = new PitchCorrection(false, Scale.CHROMATIC, 0, 70, 110, 15, true, true, false);
    private static final int MAJOR = (1 << 0) | (1 << 2) | (1 << 4) | (1 << 5) | (1 << 7) | (1 << 9) | (1 << 11);
    private static final int MINOR = (1 << 0) | (1 << 2) | (1 << 3) | (1 << 5) | (1 << 7) | (1 << 8) | (1 << 10);

    public PitchCorrection {
        if (scale == null || key < 0 || key > 11 || strength < 0 || strength > 100 ||
                retuneMs < 10 || retuneMs > 500 || toleranceCents < 0 || toleranceCents > 50) {
            throw new IllegalArgumentException("ピッチ補正の設定が範囲外です。");
        }
    }

    public boolean processes() { return enabled && strength > 0; }

    public int target(double note) {
        int nearest = (int) Math.round(note);
        if (scale == Scale.CHROMATIC) return nearest;
        int allowed = scale == Scale.MAJOR ? MAJOR : MINOR;
        int best = nearest;
        double difference = Double.POSITIVE_INFINITY;
        for (int n = nearest - 2; n <= nearest + 2; n++) {
            if ((allowed & (1 << Math.floorMod(n - key, 12))) == 0) continue;
            if (Math.abs(n - note) < difference) { difference = Math.abs(n - note); best = n; }
        }
        return best;
    }

    JSONObject json() throws JSONException {
        return new JSONObject().put("enabled", enabled).put("scale", scale.name()).put("key", key)
                .put("strength", strength).put("retuneMs", retuneMs).put("tolerance", toleranceCents)
                .put("keepVibrato", keepVibrato).put("preserveFormants", preserveFormants).put("selectedOnly", selectedOnly);
    }

    static PitchCorrection fromJson(JSONObject json) {
        return json == null ? DEFAULT : new PitchCorrection(json.optBoolean("enabled"),
                Scale.valueOf(json.optString("scale", "CHROMATIC")), json.optInt("key"),
                json.optInt("strength", 70), json.optInt("retuneMs", 110), json.optInt("tolerance", 15),
                json.optBoolean("keepVibrato", true), json.optBoolean("preserveFormants", true), json.optBoolean("selectedOnly"));
    }
}
