package jp.tonekeep.app;

import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.view.MotionEvent;
import android.widget.LinearLayout;
import jp.tonekeep.app.studio.model.StudioSettings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h760dp-notnight")
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class StudioInterfaceTest {
    @Test public void sharedAppearanceDefaultsToDarkAndAppliesToBothActivities() throws Exception {
        var database = DownloadStore.class.getDeclaredField("instance");
        database.setAccessible(true);
        database.set(null, null);
        var core = PlaybackCore.class.getDeclaredField("instance");
        core.setAccessible(true);
        core.set(null, null);
        var app = RuntimeEnvironment.getApplication();
        assertEquals(Color.rgb(21, 21, 25), ToneTheme.resolve(app).bg());
        ToneTheme.setMode(app, ToneTheme.Mode.LIGHT);
        try (var main = Robolectric.buildActivity(MainActivity.class).setup();
             var studio = Robolectric.buildActivity(StudioActivity.class).setup()) {
            assertFalse(main.get().tone.dark());
            assertEquals(main.get().tone, studio.get().tone);
        }
        ToneTheme.setMode(app, ToneTheme.Mode.SYSTEM);
        assertFalse(ToneTheme.resolve(app).dark());
        RuntimeEnvironment.setQualifiers("+night");
        assertTrue(ToneTheme.resolve(app).dark());
    }

    @Test public void themeCanInstallInsetsOnAnUnshownPlayerDialog() {
        try (var controller = Robolectric.buildActivity(android.app.Activity.class).setup()) {
            var owner = controller.get();
            var tone = ToneTheme.resolve(owner);
            var dialog = new Dialog(owner, tone.windowStyle());
            var content = new LinearLayout(owner);
            tone.inset(content, dialog.getWindow());
            dialog.setContentView(content);
            dialog.show();
            try { assertTrue(dialog.isShowing()); }
            finally { dialog.dismiss(); }
        }
    }

    @Test public void recreatingStudioKeepsVoiceSettingsAndCurrentBand() throws Exception {
        var app = RuntimeEnvironment.getApplication();
        var project = new StudioProjectStore(app).open("content://test-fixture/recreation", "Studio fixture");
        var intent = new Intent(app, StudioActivity.class).putExtra("studio_project", project.id());
        try (var controller = Robolectric.buildActivity(StudioActivity.class, intent).setup()) {
            var studio = controller.get();
            var voice = new StudioSettings.Voice(17, StudioSettings.Formants.CUSTOM, -8, 125, false);
            studio.change(studio.settings().withVoice(voice), true);
            studio.showPage(StudioActivity.Page.EQ);
            studio.eqBand(4);
            controller.recreate();
            assertEquals(voice, controller.get().settings().voice());
            assertEquals(4, controller.get().eqBand());
        }
    }

    @Test public void waveformDragCommitsOneSeekAndSelectionDoesNotSeek() {
        var app = RuntimeEnvironment.getApplication();
        var seeks = new ArrayList<Integer>();
        var scrubs = new ArrayList<Integer>();
        var ranges = new ArrayList<List<Integer>>();
        var wave = new StudioGraphs.Wave(app, ToneTheme.resolve(app).graph(), seeks::add, scrubs::add,
                (start, end) -> ranges.add(List.of(start, end)));
        new LinearLayout(app).addView(wave);
        wave.layout(0, 0, 360, 140);
        wave.audio(new StudioTasks.Audio(new File("synthetic.wav"), 48000, 1, 10000, "pcm_s16le", "wav", new float[100]));
        wave.restoreWindow(2000, 3600);

        touch(wave, MotionEvent.ACTION_DOWN, 50, 0);
        touch(wave, MotionEvent.ACTION_MOVE, 70, 10);
        touch(wave, MotionEvent.ACTION_UP, 100, 20);
        assertEquals(List.of(3000), seeks);
        assertTrue(scrubs.contains(2700));
        assertEquals(2000, wave.first(), .01);

        wave.selecting(true);
        touch(wave, MotionEvent.ACTION_DOWN, 100, 0);
        touch(wave, MotionEvent.ACTION_MOVE, 220, 10);
        touch(wave, MotionEvent.ACTION_UP, 220, 20);
        assertEquals(List.of(List.of(3000, 4200)), ranges);
        assertEquals(List.of(3000), seeks);
    }

    private static void touch(StudioGraphs.Wave wave, int action, float x, long elapsed) {
        var event = MotionEvent.obtain(100, 100 + elapsed, action, x, 80, 0);
        try { assertTrue(wave.onTouchEvent(event)); }
        finally { event.recycle(); }
    }
}
