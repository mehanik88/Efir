package ru.mehanik88.efir;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.WindowInsetsController;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Ui {
    static final int BG = 0xff0c131d;
    static final int NAV = 0xff101923;
    static final int PANEL = 0xff15212e;
    static final int BORDER = 0xff263646;
    static final int WHITE = 0xfff0f6fa;
    static final int SECONDARY = 0xffafbfcd;
    static final int MUTED = 0xff8196aa;
    static final int MINT = 0xff65eac3;
    static final int DARK_MINT = 0xff092822;
    static final int MINT_PANEL = 0xff183833;
    static final int RED = 0xffff8c8a;
    static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface DISPLAY = Typeface.create("sans-serif", Typeface.BOLD);

    static void applyTheme(Activity activity, String preference) {
        applyTheme(activity, preference, false);
    }

    static void applyTheme(Activity activity, String preference, boolean overlay) {
        boolean day = preference.equals("day") || (preference.equals("system")
                && (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_NO);
        if (overlay) activity.setTheme(day ? R.style.PlaybackMenuThemeDay : R.style.PlaybackMenuTheme);
        else activity.setTheme(day ? R.style.AppThemeDay : R.style.AppTheme);
    }

    static boolean day(Context context) {
        TypedValue value = new TypedValue();
        return context.getTheme().resolveAttribute(R.attr.efirDay, value, true) && value.data != 0;
    }

    static void updateSystemBars(Activity activity) {
        if (Build.VERSION.SDK_INT < 30) return;
        WindowInsetsController controller = activity.getWindow().getInsetsController();
        if (controller == null) return;
        int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(day(activity) ? flags : 0, flags);
    }

    static int color(Context context, int token) {
        if (!day(context)) return token;
        switch (token) {
            case BG: return 0xfff3f7f9;
            case NAV: return 0xffe6eef1;
            case PANEL: return 0xffffffff;
            case BORDER: return 0xffcad8de;
            case WHITE: return 0xff172832;
            case SECONDARY: return 0xff415d68;
            case MUTED: return 0xff536e7b;
            case MINT: return 0xff08775f;
            case DARK_MINT: return 0xfff6fffb;
            case MINT_PANEL: return 0xffd7efe5;
            case RED: return 0xffa33142;
            case 0xff1d2c3a: return 0xffeaf1f3;
            case 0xff293a4c: return 0xffe1e9ee;
            case 0xff334452: return 0xffccdce0;
            case 0xff203d40: return 0xffd0e9e3;
            case 0xff2c5d53: return 0xffa9d8c8;
            case 0xff9aa9ef:
            case 0xffaeb9fc: return 0xff51438c;
            default: return token;
        }
    }

    static int dp(Context context, float value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout row(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    static TextView text(Context context, String value, int size, int color, int weight) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color(context, color));
        view.setTypeface(weight >= 700 ? DISPLAY : weight >= 500 ? MEDIUM : REGULAR);
        view.setIncludeFontPadding(false);
        return view;
    }

    static GradientDrawable background(Context context, int color, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color(context, color));
        shape.setCornerRadius(dp(context, radius));
        if (stroke != 0) shape.setStroke(dp(context, 1), color(context, stroke));
        return shape;
    }

    static void click(View view, int color, int radius, int stroke, Runnable action) {
        Context context = view.getContext();
        StateListDrawable states = new StateListDrawable();
        GradientDrawable focused = background(context, color, radius, 0);
        int outline = color == MINT ? WHITE : MINT;
        focused.setStroke(dp(context, 3), color(context, outline));
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{}, background(context, color, radius, stroke));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3371f4d0), states,
                background(context, Color.WHITE, radius, 0)));
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
    }

    static void padding(View view, int left, int top, int right, int bottom) {
        Context context = view.getContext();
        view.setPadding(dp(context, left), dp(context, top), dp(context, right), dp(context, bottom));
    }

    static void gap(LinearLayout parent, int size) {
        View gap = new View(parent.getContext());
        int pixels = dp(parent.getContext(), size);
        if (parent.getOrientation() == LinearLayout.VERTICAL) parent.addView(gap, 1, pixels);
        else parent.addView(gap, pixels, 1);
    }

    static class Icon extends View {
        private final String kind;
        private final int color;
        private final float size;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Icon(Context context, String kind, int color, float size) {
            super(context);
            this.kind = kind;
            this.color = color(context, color);
            this.size = size;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pixels = dp(getContext(), size);
            canvas.save();
            canvas.translate((getWidth() - pixels) / 2, (getHeight() - pixels) / 2);
            canvas.scale(pixels / 24f, pixels / 24f);
            drawIcon(canvas, paint, kind, color);
            canvas.restore();
        }
    }

    private static void drawIcon(Canvas canvas, Paint paint, String kind, int color) {
        paint.setShader(null);
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.7f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        switch (kind) {
            case "play":
                paint.setStyle(Paint.Style.FILL);
                path(canvas, paint, 7, 4, 20, 12, 7, 20, 7, 4);
                break;
            case "spark":
                path(canvas, paint, 11, 3, 13.5f, 9.5f, 20, 12, 13.5f, 14.5f, 11, 21, 8.5f, 14.5f, 2, 12, 8.5f, 9.5f, 11, 3);
                canvas.drawLine(18, 5, 23, 5, paint);
                canvas.drawLine(20.5f, 2.5f, 20.5f, 7.5f, paint);
                break;
            case "live":
                canvas.drawRoundRect(2.5f, 4.5f, 21.5f, 17.5f, 3, 3, paint);
                canvas.drawLine(8, 21, 16, 21, paint);
                path(canvas, paint, 6, 11, 8.5f, 11, 10.5f, 8.5f, 13.5f, 13.5f, 15, 11, 18, 11);
                break;
            case "sources":
                path(canvas, paint, 12, 3, 22, 8, 12, 13, 2, 8, 12, 3);
                path(canvas, paint, 3, 12.5f, 12, 17, 21, 12.5f);
                path(canvas, paint, 3, 17, 12, 21.5f, 21, 17);
                break;
            case "search":
                canvas.drawCircle(10.5f, 10.5f, 6, paint);
                canvas.drawLine(15, 15, 20, 20, paint);
                break;
            case "close":
                canvas.drawLine(6, 6, 18, 18, paint);
                canvas.drawLine(6, 18, 18, 6, paint);
                break;
            case "plus":
                canvas.drawLine(12, 5, 12, 19, paint);
                canvas.drawLine(5, 12, 19, 12, paint);
                break;
            case "chevron": path(canvas, paint, 9, 6, 15, 12, 9, 18); break;
            case "back": path(canvas, paint, 15, 5, 8, 12, 15, 19); break;
            case "movie":
                canvas.drawRoundRect(3, 8, 21, 20, 2, 2, paint);
                path(canvas, paint, 3, 8, 20.5f, 3.8f, 19.5f, 1.8f, 2.5f, 5.8f, 3, 8);
                canvas.drawLine(3, 12.5f, 21, 12.5f, paint);
                break;
            case "series":
                canvas.drawRoundRect(3, 9, 21, 20, 2.5f, 2.5f, paint);
                canvas.drawLine(6, 6, 18, 6, paint);
                canvas.drawLine(9, 3, 15, 3, paint);
                path(canvas, paint, 10, 12, 15, 14.5f, 10, 17, 10, 12);
                break;
            case "guide":
                canvas.drawRoundRect(3, 5, 21, 21, 2, 2, paint);
                canvas.drawLine(3, 10, 21, 10, paint);
                canvas.drawLine(8, 3, 8, 7, paint);
                canvas.drawLine(16, 3, 16, 7, paint);
                canvas.drawLine(7, 15, 12, 15, paint);
                canvas.drawLine(7, 18, 15, 18, paint);
                break;
            case "file":
                path(canvas, paint, 6, 2.5f, 14, 2.5f, 19, 7.5f, 19, 21, 5, 21, 5, 2.5f, 6, 2.5f);
                path(canvas, paint, 14, 3, 14, 8, 19, 8);
                canvas.drawLine(8, 13, 16, 13, paint);
                canvas.drawLine(8, 17, 14, 17, paint);
                break;
            case "refresh":
                canvas.drawArc(4, 4, 20, 20, 15, 300, false, paint);
                path(canvas, paint, 20, 5, 20, 10, 15, 10);
                break;
            case "expand":
                path(canvas, paint, 8, 4, 4, 4, 4, 8);
                path(canvas, paint, 16, 4, 20, 4, 20, 8);
                path(canvas, paint, 4, 16, 4, 20, 8, 20);
                path(canvas, paint, 20, 16, 20, 20, 16, 20);
                break;
            case "sort":
                canvas.drawLine(4, 6, 20, 6, paint);
                canvas.drawLine(4, 12, 16, 12, paint);
                canvas.drawLine(4, 18, 12, 18, paint);
                break;
            case "theme":
                canvas.drawCircle(12, 12, 4.5f, paint);
                for (int i = 0; i < 8; i++) {
                    canvas.save();
                    canvas.rotate(i * 45, 12, 12);
                    canvas.drawLine(12, 2, 12, 4.6f, paint);
                    canvas.restore();
                }
                break;
            case "pip":
                canvas.drawRoundRect(2.5f, 4.5f, 21.5f, 19.5f, 2, 2, paint);
                canvas.drawRect(11, 11, 18, 16, paint);
                break;
            case "pause":
                canvas.drawLine(9, 6, 9, 18, paint);
                canvas.drawLine(15, 6, 15, 18, paint);
                break;
            case "resize":
                canvas.drawCircle(12, 12, 7, paint);
                canvas.drawCircle(12, 12, 2.6f, paint);
                for (int i = 0; i < 8; i++) {
                    canvas.save();
                    canvas.rotate(i * 45, 12, 12);
                    canvas.drawLine(12, 2, 12, 5, paint);
                    canvas.restore();
                }
                break;
            case "scale":
                canvas.drawRoundRect(2.5f, 4.5f, 21.5f, 19.5f, 2, 2, paint);
                path(canvas, paint, 7, 15, 17, 9);
                path(canvas, paint, 13, 9, 17, 9, 17, 13);
                break;
            case "link":
                canvas.save();
                canvas.rotate(-39, 12, 12);
                canvas.drawRoundRect(2, 8, 12, 16, 4, 4, paint);
                canvas.drawRoundRect(12, 8, 22, 16, 4, 4, paint);
                canvas.drawLine(8, 12, 16, 12, paint);
                canvas.restore();
                break;
            default:
                canvas.drawCircle(12, 12, 9, paint);
                canvas.drawLine(12, 7, 12, 12, paint);
                canvas.drawLine(12, 12, 15, 14, paint);
        }
    }

    private static void path(Canvas canvas, Paint paint, float... points) {
        Path path = new Path();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        canvas.drawPath(path, paint);
    }

    static final class Artwork extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean wide;
        private final Playlist.Kind kind;
        private final int color;
        private final boolean light;
        private final RectF card = new RectF();
        private Shader backgroundShade, glow, frontShade, backShade;
        private float centerX, centerY, unit, cardWidth;

        Artwork(Context context, boolean wide, Playlist.Kind kind, int color) {
            super(context);
            this.wide = wide;
            this.kind = kind;
            this.color = color(context, color);
            light = day(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            if (width <= 0 || height <= 0) return;
            centerX = width * (wide ? .82f : .52f);
            centerY = height * (wide ? .38f : .50f);
            unit = Math.min(width, height);
            backgroundShade = new LinearGradient(0, height, width, 0,
                    light ? new int[]{0xffeaf6f3, 0xffdfeeee, 0xffc7e6df}
                            : new int[]{0xff111d2a, 0xff172c38, 0xff1a3842}, null, Shader.TileMode.CLAMP);
            glow = new RadialGradient(centerX, centerY, unit * .7f,
                    new int[]{(color & 0x00ffffff) | 0x41000000, 0x0f7ce9ce, 0}, null, Shader.TileMode.CLAMP);
            cardWidth = unit * (wide ? .38f : .48f);
            float cardHeight = cardWidth * 1.28f;
            card.set(-cardWidth / 2, -cardHeight / 2, cardWidth / 2, cardHeight / 2);
            frontShade = new LinearGradient(card.left, card.top, card.right, card.bottom,
                    light ? 0xffd9eee8 : 0xff244853, light ? 0xffb7d9d3 : 0xff101e2b, Shader.TileMode.CLAMP);
            backShade = new LinearGradient(card.left, card.top, card.right, card.bottom,
                    light ? 0xffd0e8e4 : 0xff1a333d, light ? 0xffaecdc8 : 0xff101e2b, Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (backgroundShade == null) return;
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(backgroundShade);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setShader(glow);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(getContext(), 1));
            for (int i = 0; i < 5; i++) {
                paint.setColor(light ? 0x2263978c : 0x1870d8c0);
                canvas.drawCircle(centerX, centerY, unit * (.25f + i * .115f), paint);
            }
            for (int i = 2; i >= 0; i--) {
                canvas.save();
                canvas.translate(centerX + cardWidth * (.13f * i), centerY + cardWidth * (.04f * i));
                canvas.rotate(-17f + i * 14f);
                paint.setStyle(Paint.Style.FILL);
                paint.setShader(i == 0 ? frontShade : backShade);
                canvas.drawRoundRect(card, cardWidth * .14f, cardWidth * .14f, paint);
                paint.setShader(null);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(light ? (i == 0 ? 0xff76aaa0 : 0xff9ac1b9) : (i == 0 ? 0xff619b96 : 0xff375f66));
                paint.setStrokeWidth(dp(getContext(), i == 0 ? 1.4f : 1f));
                canvas.drawRoundRect(card, cardWidth * .14f, cardWidth * .14f, paint);
                if (i == 0) {
                    float icon = cardWidth * .43f;
                    canvas.translate(-icon / 2, -icon / 2);
                    canvas.scale(icon / 24, icon / 24);
                    drawIcon(canvas, paint, wide ? "play" : kind == Playlist.Kind.SERIES ? "series" : "movie", color);
                }
                canvas.restore();
            }
        }
    }
}
