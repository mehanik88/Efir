package ru.mehanik88.efir;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.util.DisplayMetrics;
import android.view.WindowManager;

/** Applies the head unit's UI density before views, themes and dialogs read their resources. */
abstract class ScaledActivity extends Activity {
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        WindowManager windows = base.getSystemService(WindowManager.class);
        if (windows == null) return;

        DisplayMetrics display = new DisplayMetrics();
        windows.getDefaultDisplay().getRealMetrics(display);
        Configuration device = base.getResources().getConfiguration();
        boolean television = (device.uiMode & Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
                || base.getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
        int density = uiDensity(display.widthPixels, display.heightPixels, device.densityDpi, television);
        if (density != device.densityDpi) {
            Configuration override = new Configuration();
            override.densityDpi = density;
            applyOverrideConfiguration(override);
        }
    }

    static int uiDensity(int width, int height, int density, boolean television) {
        if (!television && density == DisplayMetrics.DENSITY_MEDIUM
                && Math.min(width, height) == 1440 && Math.max(width, height) == 1920) {
            return DisplayMetrics.DENSITY_HIGH;
        }
        return density;
    }

    // Window dimensions from the base context use the device's original density.
    int layoutDp(int deviceDp) {
        int nativeDensity = getBaseContext().getResources().getDisplayMetrics().densityDpi;
        int uiDensity = getResources().getDisplayMetrics().densityDpi;
        return Math.round(deviceDp * (float) nativeDensity / uiDensity);
    }
}
