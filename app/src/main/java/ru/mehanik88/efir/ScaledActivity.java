package ru.mehanik88.efir;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.Insets;
import android.os.Build;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.ViewGroup.LayoutParams;
import android.widget.FrameLayout;
import android.widget.ScrollView;

abstract class ScaledActivity extends Activity {
    private static final String SCALE = "ui_scale_percent";
    private int appliedScale;

    private static int savedScale(Context context) {
        int value = context.getSharedPreferences("sources", MODE_PRIVATE).getInt(SCALE, 100);
        return Math.max(100, Math.min(200, value));
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        appliedScale = savedScale(base);
        if (appliedScale != 100) {
            Configuration override = new Configuration();
            override.densityDpi = Math.round(base.getResources().getDisplayMetrics().densityDpi * appliedScale / 100f);
            applyOverrideConfiguration(override);
        }
    }

    int uiScale() { return appliedScale; }

    void setUiScale(int value) {
        if (value == appliedScale) return;
        getSharedPreferences("sources", MODE_PRIVATE).edit().putInt(SCALE, value).apply();
        recreate();
    }

    @Override protected void onResume() {
        super.onResume();
        // Another activity can change the scale in the menu over the video.
        if (savedScale(this) != appliedScale) recreate();
    }

    int layoutDp(int deviceDp) {
        int nativeDensity = getBaseContext().getResources().getDisplayMetrics().densityDpi;
        int uiDensity = getResources().getDisplayMetrics().densityDpi;
        return Math.round(deviceDp * (float) nativeDensity / uiDensity);
    }

    // Use the host window in pixels. Display-wide dp values can include space
    // outside a floating or resized window, particularly with a density override.
    private Rect visibleHost() {
        View host = findViewById(android.R.id.content);
        Rect frame = new Rect();
        host.getWindowVisibleDisplayFrame(frame);
        int[] location = new int[2];
        host.getLocationOnScreen(location);
        if (host.getWidth() > 0 && host.getHeight() > 0) {
            Rect bounds = new Rect(location[0], location[1],
                    location[0] + host.getWidth(), location[1] + host.getHeight());
            if (Build.VERSION.SDK_INT >= 30 && host.getRootWindowInsets() != null) {
                View root = host.getRootView();
                int[] origin = new int[2];
                root.getLocationOnScreen(origin);
                Insets bars = host.getRootWindowInsets().getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                bounds.intersect(origin[0] + bars.left, origin[1] + bars.top,
                        origin[0] + root.getWidth() - bars.right, origin[1] + root.getHeight() - bars.bottom);
            }
            if (!frame.intersect(bounds)) return bounds;
        }
        return frame;
    }

    AlertDialog.Builder dialogBuilder() {
        Rect bounds = visibleHost();
        int dpi = getResources().getDisplayMetrics().densityDpi;
        int baseDpi = getBaseContext().getResources().getDisplayMetrics().densityDpi;
        // Reserve room for the native title and button row on small windows.
        int fit = Math.min(bounds.width() * 160 / 320, bounds.height() * 160 / 240);
        if (fit <= 0 || dpi <= Math.max(baseDpi, fit)) return new AlertDialog.Builder(this);
        Configuration config = new Configuration();
        config.densityDpi = Math.max(baseDpi, fit);
        ContextThemeWrapper context = new ContextThemeWrapper(this, getTheme());
        context.applyOverrideConfiguration(config);
        return new AlertDialog.Builder(context);
    }

    ScrollView scrollForm(View form) {
        ScrollView scroll = new ScrollView(form.getContext());
        scroll.addView(form);
        return scroll;
    }

    void showDialog(AlertDialog dialog) {
        dialog.create();
        Window window = dialog.getWindow();
        window.setGravity(Gravity.CENTER);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        FrameLayout content = dialog.findViewById(android.R.id.content);
        LimitedHeight body = new LimitedHeight(dialog.getContext());
        View panel = content.getChildAt(0);
        content.removeView(panel);
        body.addView(panel);
        content.addView(body, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        View decor = window.getDecorView();
        View host = getWindow().getDecorView();
        Runnable fit = () -> {
            Rect available = visibleHost();
            if (available.isEmpty()) return;
            int margin = Ui.dp(getBaseContext(), 8);
            int width = Math.max(1, Math.min(available.width() - 2 * margin, Ui.dp(dialog.getContext(), 600)));
            int height = Math.max(1, available.height() - 2 * margin - decor.getPaddingTop() - decor.getPaddingBottom());
            if (body.limit != height) {
                body.limit = height;
                body.requestLayout();
            }
            if (window.getAttributes().width != width) window.setLayout(width, LayoutParams.WRAP_CONTENT);
        };
        fit.run();
        View.OnLayoutChangeListener resize = (v, l, t, r, b, ol, ot, or, ob) -> fit.run();
        host.addOnLayoutChangeListener(resize);
        decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                host.removeOnLayoutChangeListener(resize);
            }
        });
        dialog.show();
    }

    private static final class LimitedHeight extends FrameLayout {
        int limit = Integer.MAX_VALUE;
        LimitedHeight(Context context) { super(context); }

        @Override protected void onMeasure(int width, int height) {
            int cap = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED
                    ? limit : Math.min(limit, MeasureSpec.getSize(height));
            super.onMeasure(width, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }
}
