package jp.tonekeep.app;

import jp.tonekeep.app.studio.analysis.VocalAnalyzer;
import jp.tonekeep.app.studio.engine.Biquad;
import jp.tonekeep.app.studio.engine.BlockEffects;
import jp.tonekeep.app.studio.model.EditHistory;
import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.PitchCorrection;
import jp.tonekeep.app.studio.model.StudioSettings;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Random;

import static org.junit.Assert.*;

public class StudioModelTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void legacyIntegerImportAndStudioRoundTrip() throws Exception {
        var legacy = StudioSettings.fromJson(new JSONObject().put("semitones", 4).put("preserveFormants", false));
        assertEquals(40, legacy.voice().pitchTenths());
        assertEquals(StudioSettings.Formants.FOLLOW, legacy.voice().mode());
        var chain = EffectChain.eqPreset("Vocal Warmth").enable(EffectChain.Kind.COMPRESSOR).move(1, 4);
        var settings = StudioSettings.DEFAULT.withVoice(new StudioSettings.Voice(5, StudioSettings.Formants.CUSTOM, 0, 125, false))
                .withEffects(chain).withRange(1000, 3000, StudioSettings.Scope.TRIM)
                .withCorrection(new PitchCorrection(true, PitchCorrection.Scale.MINOR, 9, 80, 50, 8, true, true, true));
        assertEquals(settings, StudioSettings.fromJson(settings.toJson()));
        assertEquals(452.892984, 440 * settings.voice().pitchRatio(), .0001);
        assertEquals(1, settings.voice().formantRatio(), 0);
        assertEquals(800, settings.sourceToOutput(2000));
        assertEquals(2000, settings.outputToSource(800));
        assertFalse(settings.unchanged());
        assertTrue(StudioSettings.DEFAULT.unchanged());
        assertThrows(IllegalArgumentException.class, () -> new StudioSettings.Voice(0, settings.voice().mode(), 61, 100, false));
        assertThrows(IllegalArgumentException.class, () -> new StudioSettings.Voice(0, settings.voice().mode(), 0, 201, false));
    }

    @Test public void undoRedoAndNewBranchOfHistory() {
        var original = StudioSettings.DEFAULT;
        var presets = StudioSettings.builtIns();
        var history = new EditHistory(original);
        history.change(presets.get(2).settings());
        history.change(presets.get(7).settings());
        history.undo();
        assertEquals(presets.get(2).settings(), history.current());
        history.redo();
        assertEquals(70, history.current().voice().tempoPercent());
        history.undo();
        history.change(original);
        assertFalse(history.canRedo());
        assertTrue(history.canUndo());
        assertEquals(original, history.current());
    }

    @Test public void sixBandResponsesUseSampleRateAndCoefficientValues() {
        int rate = 48000;
        var boost = new EffectChain.Band(EffectChain.Filter.BELL, 1000, 60, 120, true);
        assertEquals(6, Biquad.of(boost, rate).db(1000, rate), .001);
        var shelf = new EffectChain.Band(EffectChain.Filter.HIGH_SHELF, 1000, -60, 71, true);
        assertEquals(-6, Biquad.of(shelf, rate).db(15000, rate), .03);
        var highpass = new EffectChain.Band(EffectChain.Filter.HIGH_PASS, 1000, 0, 71, true);
        assertEquals(-3, Biquad.of(highpass, rate).db(1000, rate), .05);
        assertEquals(6, EffectChain.DEFAULT.get(EffectChain.Kind.EQ).bands().size());
    }

    @Test public void dynamicsAndFeedbackUseMeasuredPcmAndCancelAtBlockBoundary() throws Exception {
        var in = temp.newFile();
        var out = temp.newFile();
        var buffer = ByteBuffer.allocate(48000 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 48000; i++) buffer.putFloat((float) (.6 * Math.sin(2 * Math.PI * 440 * i / 48000)));
        Files.write(in.toPath(), buffer.array());
        var compressor = EffectChain.DEFAULT.get(EffectChain.Kind.COMPRESSOR).enabled(true);
        var meter = BlockEffects.apply(in, out, 48000, 1, compressor, () -> true);
        assertEquals(-4.44, meter.inputDb(), .06);
        assertTrue(meter.outputDb() < meter.inputDb());
        assertTrue(meter.reductionDb() > 7);
        assertEquals(in.length(), out.length());
        assertThrows(InterruptedException.class, () -> BlockEffects.apply(in, out, 48000, 1, compressor, () -> false));
        var delay = EffectChain.DEFAULT.get(EffectChain.Kind.DELAY);
        var parameters = new ArrayList<>(delay.values());
        parameters.set(0, 20); parameters.set(1, 50); parameters.set(2, 100);
        var impulse = ByteBuffer.allocate(4000 * 4).order(ByteOrder.LITTLE_ENDIAN);
        impulse.putFloat(0, .5f);
        Files.write(in.toPath(), impulse.array());
        BlockEffects.apply(in, out, 48000, 1,
                new EffectChain.Effect(delay.kind(), true, parameters, delay.bands()), () -> true);
        var data = ByteBuffer.wrap(Files.readAllBytes(out.toPath())).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(.5, data.getFloat(960 * 4), 0);
        assertEquals(.25, data.getFloat(1920 * 4), 0);
    }

    @Test public void yinFindsMissingFundamentalAndRejectsNoiseAndSilence() {
        int rate = VocalAnalyzer.RATE;
        double[] frame = new double[480];
        assertFalse(Double.isFinite(VocalAnalyzer.pitch(frame, rate).hz()));
        Random random = new Random(107);
        for (int i = 0; i < frame.length; i++) frame[i] = random.nextGaussian() * .04;
        assertFalse(Double.isFinite(VocalAnalyzer.pitch(frame, rate).hz()));
        for (int i = 0; i < frame.length; i++) {
            double t = 2 * Math.PI * 220 * i / rate;
            frame[i] = .6 * Math.sin(2 * t) + .4 * Math.sin(3 * t);
        }
        var pitch = VocalAnalyzer.pitch(frame, rate);
        assertEquals(220, pitch.hz(), 1);
        assertTrue(pitch.confidence() > .9);
        assertEquals("A4", VocalAnalyzer.note(440));
        assertEquals("C4", VocalAnalyzer.note(261.625565));
        assertEquals("hiA", VocalAnalyzer.japanese(440));
        assertEquals("mid2C", VocalAnalyzer.japanese(261.625565));
        assertEquals(35, VocalAnalyzer.cents(VocalAnalyzer.hz(69.35)), 1e-8);
    }

    @Test public void correctionScaleDistinguishesMajorAndMinor() {
        var major = new PitchCorrection(true, PitchCorrection.Scale.MAJOR, 0, 100, 100, 5, true, true, false);
        var minor = new PitchCorrection(true, PitchCorrection.Scale.MINOR, 0, 100, 100, 5, true, true, false);
        assertEquals(64, major.target(63.2));
        assertEquals(63, minor.target(63.2));
    }
}
