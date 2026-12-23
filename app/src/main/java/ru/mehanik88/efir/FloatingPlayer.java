package ru.mehanik88.efir;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.FrameLayout;

import androidx.annotation.OptIn;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import static ru.mehanik88.efir.Ui.*;

@OptIn(markerClass = UnstableApi.class)
final class FloatingPlayer {
    private static final long CONTROLS_TIMEOUT_MS = 5_000L;
    private static FloatingPlayer active;

    private final WindowManager manager;
    private final WindowManager.LayoutParams window;
    private final FrameLayout frame, controls;
    private final PlayerView video;
    private final Player player;
    private final View toggle, playIcon, pauseIcon;
    private final int button, margin, controlsBackgroundAlpha;
    private final Runnable dismiss, hideControls;
    private int availableWidth, availableHeight;
    private int preferredWidth;
    private double ratio;
    private boolean shown;

    FloatingPlayer(Context context, Player player, int transparency, Runnable expand, Runnable dismiss) {
        this.player = player;
        this.dismiss = dismiss;
        button = dp(context, 44);
        margin = dp(context, 6);
        controlsBackgroundAlpha = Math.round(255 * (100 - transparency) / 100f);
        manager = context.getSystemService(WindowManager.class);
        window = new WindowManager.LayoutParams(0, 0, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE);
        window.gravity = Gravity.TOP | Gravity.LEFT;
        window.setTitle("Эфир · мини-плеер");
        frame = new FrameLayout(context) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) removeCallbacks(hideControls);
                boolean handled = super.dispatchTouchEvent(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) scheduleControlsHide();
                return handled;
            }

            @Override protected void onConfigurationChanged(Configuration configuration) {
                super.onConfigurationChanged(configuration);
                post(FloatingPlayer.this::updateBounds);
            }
        };
        frame.setBackgroundColor(Color.BLACK);
        video = new PlayerView(context);
        video.setUseController(false);
        video.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        video.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
        video.setArtworkDisplayMode(PlayerView.ARTWORK_DISPLAY_MODE_OFF);
        if (video.getSubtitleView() != null) video.getSubtitleView().setVisibility(View.GONE);
        frame.addView(video, MATCH, MATCH);
        video.setContentDescription("Показать кнопки мини-плеера");
        video.setOnClickListener(v -> showControls());
        video.setOnTouchListener(new Drag(false, context));

        controls = new FrameLayout(context);
        hideControls = () -> controls.setVisibility(View.INVISIBLE);
        frame.addView(controls, MATCH, MATCH);
        FrameLayout playback = new FrameLayout(context);
        playIcon = new Ui.Icon(context, "play", WHITE, 22);
        pauseIcon = new Ui.Icon(context, "pause", WHITE, 22);
        playback.addView(playIcon, MATCH, MATCH);
        playback.addView(pauseIcon, MATCH, MATCH);
        toggle = playback;
        toggle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        bindControl(toggle, () -> {
            if (player.getPlayWhenReady()) player.pause();
            else player.play();
        });
        controls.addView(toggle, control(Gravity.TOP | Gravity.LEFT));
        controls.addView(button(context, "expand", "Вернуться в плеер", expand), control(Gravity.BOTTOM | Gravity.LEFT));
        controls.addView(button(context, "close", "Закрыть мини-плеер", dismiss), control(Gravity.TOP | Gravity.RIGHT));
        View resize = button(context, "resize", "Изменить размер мини-плеера", this::changeSize);
        resize.setOnTouchListener(new Drag(true, context));
        controls.addView(resize, control(Gravity.BOTTOM | Gravity.RIGHT));
        updatePlayback();
    }

    private FrameLayout.LayoutParams control(int gravity) {
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(button, button, gravity);
        position.setMargins(margin, margin, margin, margin);
        return position;
    }

    private View button(Context context, String icon, String label, Runnable action) {
        View view = new Ui.Icon(context, icon, WHITE, 22);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        view.setContentDescription(label);
        bindControl(view, action);
        return view;
    }

    private void bindControl(View view, Runnable action) {
        click(view, NAV, 12, 0, () -> {
            action.run();
            scheduleControlsHide();
        });
        view.getBackground().mutate().setAlpha(controlsBackgroundAlpha);
    }

    private void showControls() {
        controls.setVisibility(View.VISIBLE);
        scheduleControlsHide();
    }

    private void scheduleControlsHide() {
        frame.removeCallbacks(hideControls);
        if (shown && controls.getVisibility() == View.VISIBLE) {
            frame.postDelayed(hideControls, CONTROLS_TIMEOUT_MS);
        }
    }

    static void dismissActive() {
        if (active != null) active.dismiss.run();
    }

    void open(PlayerView regularVideo) {
        ratio = aspect(player.getVideoSize());
        readScreen();
        // Scale the preferred size with the UI density, then fit the actual window to the display.
        preferredWidth = dp(frame.getContext(), 248);
        setBounds(preferredWidth, availableWidth, availableHeight * 2 / 3);
        manager.addView(frame, window);
        shown = true;
        active = this;
        PlayerView.switchTargetView(player, regularVideo, video);
        showControls();
    }

    void close(PlayerView restore) {
        frame.removeCallbacks(hideControls);
        if (active == this) active = null;
        PlayerView.switchTargetView(player, video, restore);
        if (shown) {
            shown = false;
            manager.removeViewImmediate(frame);
        }
    }

    void updatePlayback() {
        boolean playing = player.getPlayWhenReady();
        playIcon.setVisibility(playing ? View.GONE : View.VISIBLE);
        pauseIcon.setVisibility(playing ? View.VISIBLE : View.GONE);
        toggle.setContentDescription(playing ? "Пауза" : "Воспроизвести");
    }

    void updateAspect(VideoSize size) {
        if (size.width <= 0 || size.height <= 0) return;
        ratio = aspect(size);
        updateBounds();
    }

    private static double aspect(VideoSize size) {
        return size.width > 0 && size.height > 0
                ? size.width * (double) size.pixelWidthHeightRatio / size.height : 16d / 9;
    }

    private void readScreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = manager.getMaximumWindowMetrics();
            Rect bounds = metrics.getBounds();
            Insets bars = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            availableWidth = Math.max(1, bounds.width() - bars.left - bars.right);
            availableHeight = Math.max(1, bounds.height() - bars.top - bars.bottom);
        } else {
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            manager.getDefaultDisplay().getMetrics(metrics);
            availableWidth = Math.max(1, metrics.widthPixels);
            availableHeight = Math.max(1, metrics.heightPixels);
        }
    }

    private void updateBounds() {
        if (!shown) return;
        readScreen();
        setBounds(preferredWidth, window.x, window.y);
        manager.updateViewLayout(frame, window);
    }

    private void setBounds(int width, int left, int top) {
        int minHeight = Math.min(availableHeight, button * 2 + margin * 3);
        int fitWidth = Math.max(1, (int) Math.min(availableWidth, Math.floor(availableHeight * ratio)));
        int minWidth = Math.min(availableWidth, Math.max(button * 2 + margin * 3,
                Math.min(fitWidth, (int) Math.ceil(minHeight * ratio))));
        // If a very wide/narrow stream cannot fit with all buttons, keep its image letterboxed.
        window.width = Math.max(minWidth, Math.min(fitWidth, width));
        window.height = Math.min(availableHeight, Math.max(minHeight, (int) Math.round(window.width / ratio)));
        window.x = Math.max(0, Math.min(left, availableWidth - window.width));
        window.y = Math.max(0, Math.min(top, availableHeight - window.height));
    }

    private void changeSize() {
        int step = dp(frame.getContext(), 64);
        int before = window.width;
        setBounds(before + step, window.x, window.y);
        if (window.width == before) setBounds(0, window.x, window.y);
        preferredWidth = window.width;
        manager.updateViewLayout(frame, window);
    }

    private final class Drag implements View.OnTouchListener {
        private final boolean resize;
        private final int slop;
        private float startX, startY;
        private int left, top, width;
        private boolean moved;

        Drag(boolean resize, Context context) {
            this.resize = resize;
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = event.getRawX();
                    startY = event.getRawY();
                    left = window.x;
                    top = window.y;
                    width = window.width;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - startX;
                    float dy = event.getRawY() - startY;
                    moved |= Math.hypot(dx, dy) >= slop;
                    if (moved) {
                        if (resize) {
                            double slope = 1 / ratio;
                            int next = width + (int) Math.round((dx + dy * slope) / (1 + slope * slope));
                            setBounds(next, left, top);
                            preferredWidth = window.width;
                        } else {
                            setBounds(width, left + Math.round(dx), top + Math.round(dy));
                        }
                        manager.updateViewLayout(frame, window);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!moved) view.performClick();
                    return true;
                default:
                    return true;
            }
        }
    }
}
