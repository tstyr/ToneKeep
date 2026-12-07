package jp.tonekeep.app;

import android.app.Activity;
import android.os.Bundle;

/** Applies the saved appearance before inflating any platform widget or dialog. */
abstract class ToneActivity extends Activity {
    ToneTheme tone;
    ToneUi ui;

    @Override protected void onCreate(Bundle saved) {
        tone = ToneTheme.resolve(this);
        setTheme(tone.windowStyle());
        super.onCreate(saved);
        ui = new ToneUi(this, tone);
    }

    @Override protected void onResume() {
        super.onResume();
        if (tone != ToneTheme.resolve(this)) recreate();
    }

    final void showContent(android.view.View root) {
        setContentView(root);
        tone.inset(root, getWindow());
    }
}
