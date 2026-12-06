package jp.tonekeep.app;

import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

final class ToneTheme {
    static final int BG = 0xff151519;
    static final int CARD = 0xff222228;
    static final int ACCENT = 0xffdedbfa;
    static final int TEXT = 0xfff6f4fa;
    static final int MUTED = 0xffaaa7b5;
    static final int BORDER = 0xff35343c;

    static void lightSystemBarIcons(Window window) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        } else {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
        }
    }

    private ToneTheme() { }
}
