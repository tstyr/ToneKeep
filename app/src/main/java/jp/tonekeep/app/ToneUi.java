package jp.tonekeep.app;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Shared surfaces, typography and native touch controls for player and editor screens. */
final class ToneUi {
    enum Role { PRIMARY, SECONDARY, TEXT }

    final Context context;
    final ToneTheme tone;

    ToneUi(Context context, ToneTheme tone) { this.context = context; this.tone = tone; }

    int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    LinearLayout row() {
        LinearLayout result = new LinearLayout(context);
        result.setGravity(Gravity.CENTER_VERTICAL);
        return result;
    }

    TextView text(CharSequence value, int size, int color, boolean strong) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (strong) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    TextView heading(String value, int size) {
        TextView title = text(value, size, tone.text(), true);
        title.setAccessibilityHeading(true);
        return title;
    }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    RippleDrawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(tone.ripple()), shape(color, radius), shape(Color.WHITE, radius));
    }

    Button button(String label, Role role, Runnable action) {
        Button button = new Button(context);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(14);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(12), dp(4), dp(12), dp(4));
        style(button, role);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void style(Button button, Role role) {
        int ink = role == Role.PRIMARY ? tone.onAccent() : tone.text();
        int fill = switch (role) {
            case PRIMARY -> tone.accent();
            case SECONDARY -> tone.surface();
            case TEXT -> Color.TRANSPARENT;
        };
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{tone.secondary(), ink}));
        button.setStateListAnimator(null);
        button.setBackground(ripple(fill, 8));
    }

    ImageButton radioIcon(UiIcon.Kind kind, String label, Runnable action) {
        ImageButton view = icon(kind, label, action);
        view.setBackground(ripple(tone.selection(), 8));
        return view;
    }

    ImageButton icon(UiIcon.Kind kind, String label, Runnable action) {
        ImageButton button = new ImageButton(context);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(13), dp(13), dp(13), dp(13));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setImageDrawable(new UiIcon(kind, tone.text()));
        button.setBackground(ripple(Color.TRANSPARENT, 8));
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setOnClickListener(v -> action.run());
        button.setStateListAnimator(null);
        return button;
    }

    void iconState(ImageButton button, UiIcon.Kind kind, String label, boolean selected) {
        button.setImageDrawable(new UiIcon(kind, selected ? tone.accent() : tone.secondary()));
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setSelected(selected);
    }

    ImageView symbol(UiIcon.Kind kind, int color, int size) {
        ImageView view = new ImageView(context);
        view.setImageDrawable(new UiIcon(kind, color));
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return view;
    }

    void line(LinearLayout parent) {
        View line = new View(context);
        line.setBackgroundColor(tone.divider());
        parent.addView(line, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
    }

    void add(LinearLayout parent, View child, int top) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    void weight(LinearLayout parent, View child) {
        parent.addView(child, new LinearLayout.LayoutParams(0, -2, 1));
    }

    LinearLayout settingsRow(String title, String detail, UiIcon.Kind leading, Runnable action) {
        LinearLayout row = row();
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (leading != null) {
            ImageView image = symbol(leading, tone.secondary(), 20);
            var params = (LinearLayout.LayoutParams) image.getLayoutParams();
            params.setMarginEnd(dp(12));
            row.addView(image, params);
        }
        LinearLayout labels = column();
        labels.addView(text(title, 14, tone.text(), true));
        if (detail != null && !detail.isBlank()) labels.addView(text(detail, 12, tone.secondary(), false));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        if (action != null) {
            row.addView(symbol(UiIcon.Kind.FORWARD, tone.secondary(), 16));
            row.setOnClickListener(v -> action.run());
            row.setBackground(ripple(Color.TRANSPARENT, 8));
        }
        return row;
    }

    void slider(SeekBar bar) {
        bar.setMinHeight(dp(48));
        bar.setProgressTintList(ColorStateList.valueOf(tone.accent()));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(tone.divider()));
        bar.setThumbTintList(ColorStateList.valueOf(tone.accent()));
        bar.setSplitTrack(false);
    }

    void toggle(Switch control) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        control.setThumbTintList(new ColorStateList(states, new int[]{tone.accent(), tone.secondary()}));
        control.setTrackTintList(new ColorStateList(states, new int[]{tone.selection(), tone.divider()}));
        control.setMinHeight(dp(48));
    }

    LinearLayout segments(String[] labels, int selected, IntConsumer select) {
        return selectionBar(labels, selected, select, false);
    }

    LinearLayout tabs(String[] labels, int selected, IntConsumer select) {
        return selectionBar(labels, selected, select, true);
    }

    private LinearLayout selectionBar(String[] labels, int selected, IntConsumer select, boolean tabs) {
        LinearLayout row = row();
        if (!tabs) {
            row.setPadding(dp(2), 0, dp(2), 0);
            row.setBackground(shape(tone.surface(), 10));
        }
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            FrameLayout item = new FrameLayout(context);
            Button control = button(labels[i], Role.TEXT, () -> select.accept(index));
            control.setGravity(Gravity.CENTER);
            control.setPadding(dp(3), dp(4), dp(3), dp(4));
            control.setTextSize(tabs ? 14 : 12);
            control.setSelected(i == selected);
            control.setTextColor(i == selected ? tone.accent() : tone.secondary());
            if (!tabs && i == selected) control.setBackground(ripple(tone.selection(), 7));
            item.addView(control, new FrameLayout.LayoutParams(-1, -2));
            if (tabs && i == selected) {
                View mark = new View(context);
                mark.setBackground(shape(tone.accent(), 1));
                item.addView(mark, new FrameLayout.LayoutParams(dp(32), dp(2), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            }
            weight(row, item);
        }
        return row;
    }

    void sheetOptions(String title, String[] items, IntConsumer selected) {
        Dialog dialog = new Dialog(context);
        LinearLayout body = column();
        for (int i = 0; i < items.length; i++) {
            int index = i;
            body.addView(settingsRow(items[i], null, null, () -> {
                dialog.dismiss();
                selected.accept(index);
            }));
            if (i < items.length - 1) line(body);
        }
        showSheet(dialog, title, body, null);
    }

    void sheet(String title, View body, BooleanSupplier apply) { showSheet(new Dialog(context), title, body, apply); }

    private void showSheet(Dialog dialog, String title, View body, BooleanSupplier apply) {
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout content = column();
        content.setPadding(dp(16), dp(8), dp(16), dp(8));
        GradientDrawable panel = shape(tone.surface(), 0);
        float radius = dp(16);
        panel.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        content.setBackground(panel);
        LinearLayout header = row();
        header.addView(heading(title, 18), new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(icon(UiIcon.Kind.CLOSE, "閉じる", dialog::dismiss));
        content.addView(header);
        ScrollView scroll = new ScrollView(context) {
            @Override protected void onMeasure(int width, int height) {
                int limit = (int) (getResources().getDisplayMetrics().heightPixels *
                        (getResources().getConfiguration().screenHeightDp < 420 ? .48 : .62));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(body);
        content.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        if (apply != null) add(content, button("適用", Role.PRIMARY, () -> {
            if (apply.getAsBoolean()) dialog.dismiss();
        }), 8);
        dialog.setContentView(content);
        dialog.show();
        var window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            window.setLayout(Math.min(dp(600), context.getResources().getDisplayMetrics().widthPixels), -2);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            tone.inset(content, window);
        }
    }
}
