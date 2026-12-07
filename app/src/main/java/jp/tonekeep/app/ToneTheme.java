package jp.tonekeep.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

record ToneTheme(boolean dark, int bg, int surface, int accent, int onAccent, int text, int secondary,
                 int divider, int selection, int signal, int error) {
    enum Mode {
        DARK("ダーク"), LIGHT("ライト"), SYSTEM("システムに合わせる");

        final String label;
        Mode(String label) { this.label = label; }
    }

    private static final ToneTheme DARK = new ToneTheme(true, 0xff151519, 0xff222228, 0xffdedbfa,
            0xff211e35, 0xfff6f4fa, 0xffaaa7b5, 0xff35343c, 0xff302f3e, 0xff8dd8c5, 0xffffb5a0);
    private static final ToneTheme LIGHT = new ToneTheme(false, 0xfffaf9fc, 0xffefedf4, 0xff554681,
            0xffffffff, 0xff24212b, 0xff625d6c, 0xffdcd8e3, 0xffe7e1f5, 0xff136f62, 0xffa72c37);
    private static final String PREFS = "tonekeep-appearance";
    private static final String KEY = "mode";

    static Mode mode(Context context) {
        String value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, Mode.DARK.name());
        try { return Mode.valueOf(value); }
        catch (IllegalArgumentException invalid) { return Mode.DARK; }
    }

    static void setMode(Context context, Mode mode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, mode.name()).apply();
    }

    static ToneTheme resolve(Context context) {
        return switch (mode(context)) {
            case DARK -> DARK;
            case LIGHT -> LIGHT;
            case SYSTEM -> (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES ? DARK : LIGHT;
        };
    }

    int windowStyle() { return dark ? R.style.AppTheme : R.style.AppThemeLight; }
    int ripple() { return dark ? 0x24ffffff : 0x20000000; }

    StudioGraphs.Colors graph() { return new StudioGraphs.Colors(surface, divider, secondary, accent, signal); }

    void appearance(ToneActivity activity) {
        Mode[] modes = Mode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = modes[i].label;
        Mode previous = mode(activity);
        new AlertDialog.Builder(activity).setTitle("外観").setSingleChoiceItems(labels, previous.ordinal(), (dialog, which) -> {
            dialog.dismiss();
            if (modes[which] != previous) {
                setMode(activity, modes[which]);
                if (resolve(activity) != this) activity.recreate();
            }
        }).setNegativeButton("閉じる", null).show();
    }

    void inset(View root, Window window) {
        bars(window);
        int left = root.getPaddingLeft(), top = root.getPaddingTop();
        int right = root.getPaddingRight(), bottom = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bounds = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                view.setPadding(left + bounds.left, top + bounds.top, right + bounds.right, bottom + bounds.bottom);
            } else {
                view.setPadding(left + insets.getSystemWindowInsetLeft(), top + insets.getSystemWindowInsetTop(),
                        right + insets.getSystemWindowInsetRight(), bottom + insets.getSystemWindowInsetBottom());
            }
            bars(window);
            return insets;
        });
    }

    @SuppressWarnings("deprecation")
    void bars(Window window) {
        if (Build.VERSION.SDK_INT < 35) {
            window.setStatusBarColor(bg);
            window.setNavigationBarColor(bg);
        }
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            var controller = decor.getWindowInsetsController();
            int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            if (controller != null) controller.setSystemBarsAppearance(dark ? 0 : flags, flags);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility((decor.getSystemUiVisibility() & ~flags) | (dark ? 0 : flags));
        }
    }
}
