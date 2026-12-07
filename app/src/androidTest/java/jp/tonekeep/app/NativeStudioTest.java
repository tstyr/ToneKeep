package jp.tonekeep.app;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import jp.tonekeep.app.studio.model.EffectChain;
import jp.tonekeep.app.studio.model.StudioSettings;
import jp.tonekeep.app.studio.model.PitchCorrection;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class NativeStudioTest {
    private final android.app.Instrumentation test = InstrumentationRegistry.getInstrumentation();
    private final Context app = test.getTargetContext();

    @Test public void packagedPipelineRendersEffectsCorrectionAndPublishesWithoutTouchingSource() throws Exception {
        Uri audio = fixture();
        File folder = new File(app.getCacheDir(), "studio-device-fixture");
        try {
            var engine = new StudioEngine(app, folder, "studio-device-fixture", () -> true);
            var source = engine.source(audio.toString());
            var initial = Files.readAllBytes(source.file().toPath());
            String available = PitchEngine.execute(app, "libffmpeg.so", List.of("-hide_banner", "-filters"),
                    "studio-filter-list", new File(folder, "filters.log"), () -> true, null);
            for (String filter : List.of("biquad", "afftdn", "agate", "alimiter", "aeval", "amix", "loudnorm", "stereotools")) {
                assertTrue(filter, available.contains(" " + filter + " "));
            }
            var effects = EffectChain.eqPreset("Vocal Clarity");
            for (var kind : List.of(EffectChain.Kind.COMPRESSOR, EffectChain.Kind.DENOISE, EffectChain.Kind.GATE, EffectChain.Kind.DEESSER,
                    EffectChain.Kind.REVERB, EffectChain.Kind.DELAY, EffectChain.Kind.STEREO, EffectChain.Kind.FADE,
                    EffectChain.Kind.NORMALIZE, EffectChain.Kind.LIMITER)) effects = effects.enable(kind);
            var settings = StudioSettings.DEFAULT
                    .withVoice(new StudioSettings.Voice(5, StudioSettings.Formants.CUSTOM, 0, 125, false))
                    .withEffects(effects).withRange(500, 3500, StudioSettings.Scope.EFFECTS_IN_RANGE)
                    .withCorrection(new PitchCorrection(true, PitchCorrection.Scale.CHROMATIC, 0, 65, 100, 0, true, true, true));
            var processed = engine.render(source, settings, 0, source.ms(), null, (a, b) -> { });
            var info = engine.probe(processed.file());
            assertEquals(48000, info.rate());
            assertEquals(1, info.channels());
            assertEquals(source.ms() / 1.25, info.ms(), 45);
            assertTrue(processed.meters().containsKey(EffectChain.Kind.COMPRESSOR));
            assertTrue(processed.meters().containsKey(EffectChain.Kind.DEESSER));
            assertArrayEquals(initial, Files.readAllBytes(source.file().toPath()));
            var exported = engine.export(source, settings.withRange(500, 3500, StudioSettings.Scope.TRIM), "wav32", (a, b) -> { });
            var encoded = engine.probe(exported);
            assertEquals("pcm_f32le", encoded.codec());
            assertEquals(2400, encoded.ms(), 45);

            var foreground = test.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            var downloads = new DownloadStore(app);
            var job = downloads.enqueueStudio(audio.toString(), "Studio export fixture", StudioSettings.DEFAULT.toJson().toString(), "flac");
            try {
                test.runOnMainSync(() -> DownloadService.start(app));
                waitFor(() -> !downloads.find(job.id()).active(), 180_000);
                var result = downloads.find(job.id());
                assertEquals(result.message(), "complete", result.status());
                assertNotEquals(audio.toString(), result.contentUri());
            } finally {
                var result = downloads.find(job.id());
                if (!result.contentUri().isBlank()) app.getContentResolver().delete(Uri.parse(result.contentUri()), null, null);
                downloads.database().delete("jobs", "id=?", new String[]{job.id()});
                test.runOnMainSync(foreground::finish);
            }
        } finally {
            StudioTasks.clean(folder);
            app.getContentResolver().delete(audio, null, null);
        }
    }

    @Test public void navigatesStudioAndCapturesLiveAndroidViews() throws Exception {
        Uri audio = fixture();
        Intent open = new Intent(app, StudioActivity.class).putExtra("studio_source", audio.toString())
                .putExtra("studio_name", "Vocal Lab · Synthetic Take").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = test.startActivitySync(open);
        try {
            awaitText(activity, "48,000 Hz", 300_000);
            tap(activity, "ピッチの数値を入力", true);
            clickDialogDescription("ピッチを上げる");
            clickDialogDescription("ピッチを上げる");
            clickDialogText("適用");
            awaitText(activity, "0.2 半音", 20_000);
            tap(activity, "カスタム", false);
            tap(activity, "フォルマントの数値を入力", true);
            clickDialogDescription("フォルマントを上げる");
            clickDialogText("適用");
            awaitText(activity, "0.1 半音相当", 20_000);
            tap(activity, "再生", true);
            waitFor(() -> view(activity, v -> v instanceof TextView text
                    && (text.getText().toString().startsWith("試聴を準備しました")
                        || text.getText().toString().startsWith("ピーク保護"))) != null, 180_000);
            waitFor(() -> view(activity, v -> "一時停止".equals(v.getContentDescription())) != null, 20_000);
            tap(activity, "原音", false);
            tap(activity, "加工後", false);
            if (view(activity, v -> "一時停止".equals(v.getContentDescription())) != null) tap(activity, "一時停止", true);
            capture("studio-voice");
            tap(activity, "EQ", false);
            capture("studio-eq");
            tap(activity, "エフェクト", false);
            capture("studio-effects");
            tap(activity, "分析", false);
            tap(activity, "分析する", false);
            awaitText(activity, "分析完了", 180_000);
            capture("studio-analysis");
            test.runOnMainSync(() -> activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            waitFor(() -> app.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE, 90000);
        } finally {
            test.runOnMainSync(activity::finish);
            app.getContentResolver().delete(audio, null, null);
        }
    }

    private Uri fixture() throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, "ToneKeep-Studio-synthetic.wav");
        values.put(MediaStore.Downloads.MIME_TYPE, "audio/wav");
        values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/ToneKeep-tests");
        Uri destination = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(destination);
        int rate = 48000, size = rate * 10 * 2;
        ByteBuffer audio = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
        audio.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + size)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(size);
        double phase = 0;
        for (int i = 0; i < size / 2; i++) {
            double sec = i / (double) rate;
            double hz = sec < 2.5 ? 224 : sec < 5 ? 249 : sec < 7.5 ? 275 : 330;
            phase += 2 * Math.PI * (hz + 2.8 * Math.sin(2 * Math.PI * 5.2 * sec)) / rate;
            double shape = .62 + .25 * Math.sin(sec * 2.6);
            short sample = (short) (10200 * shape * (Math.sin(phase) + .32 * Math.sin(phase * 3) + .24 * Math.sin(phase * 6)));
            audio.putShort(sample);
        }
        try (var out = app.getContentResolver().openOutputStream(destination)) {
            assertNotNull(out);
            out.write(audio.array());
        }
        return destination;
    }

    private void clickDialogText(String value) throws Exception {
        clickDialog(value, false);
    }

    private void clickDialogDescription(String value) throws Exception {
        clickDialog(value, true);
    }

    private void clickDialog(String value, boolean description) throws Exception {
        waitFor(() -> {
            var root = test.getUiAutomation().getRootInActiveWindow();
            if (root == null) return false;
            for (var node : root.findAccessibilityNodeInfosByText(value)) {
                var label = description ? node.getContentDescription() : node.getText();
                if (label != null && value.contentEquals(label)
                        && node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return false;
        }, 20_000);
    }

    private View view(Activity activity, Predicate<View> condition) {
        var found = new AtomicReference<View>();
        test.runOnMainSync(() -> found.set(find(activity.findViewById(android.R.id.content), condition)));
        return found.get();
    }

    private View find(View view, Predicate<View> condition) {
        if (view == null) return null;
        if (condition.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), condition);
            if (found != null) return found;
        }
        return null;
    }

    private void tap(Activity activity, String value, boolean description) throws Exception {
        Predicate<View> condition = v -> v.isEnabled() && (description ? value.equals(v.getContentDescription())
                : v instanceof TextView t && value.contentEquals(t.getText()));
        waitFor(() -> view(activity, condition) != null, 30000);
        test.runOnMainSync(() -> {
            View button = find(activity.findViewById(android.R.id.content), condition);
            assertNotNull(value, button);
            assertTrue(value, button.performClick());
        });
    }

    private void awaitText(Activity activity, String value, long limit) throws Exception {
        waitFor(() -> view(activity, v -> v instanceof TextView t && t.getText().toString().contains(value)) != null, limit);
    }

    private static void waitFor(BooleanSupplier condition, long ms) throws Exception {
        long deadline = android.os.SystemClock.elapsedRealtime() + ms;
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(120);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("Studio operation timed out");
    }

    private void capture(String filename) throws Exception {
        test.waitForIdleSync();
        Thread.sleep(300);
        Bitmap bitmap = test.getUiAutomation().takeScreenshot();
        assertNotNull(bitmap);
        var values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, filename + ".png");
        values.put(MediaStore.Downloads.MIME_TYPE, "image/png");
        values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/ToneKeep-verification");
        Uri destination = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        assertNotNull(destination);
        try (var out = app.getContentResolver().openOutputStream(destination)) {
            assertNotNull(out);
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        } finally { bitmap.recycle(); }
    }
}
