package ru.mehanik88.efir;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import static ru.mehanik88.efir.Ui.*;

@OptIn(markerClass = UnstableApi.class)
final class FloatingPlayer {
    static final String RESTORE_ID = "floating_player_id";
    private static long nextId;
    private static final long CONTROLS_TIMEOUT_MS = 5_000L;
    private static FloatingPlayer active;

    private final WindowManager manager;
    private final WindowManager.LayoutParams window;
    private final FrameLayout frame, controls;
    private final PlayerView video;
    private final PlaybackErrorPanel errorPanel;
    private final ExoPlayer player;
    private final long id = ++nextId;
    private final Intent restore;
    private PipSession mediaSession;
    private PlaybackRecovery recovery;
    private final Player.Listener listener = new Player.Listener() {
        @Override public void onEvents(Player changed, Player.Events events) { updatePlayback(); }
        @Override public void onVideoSizeChanged(VideoSize size) { updateAspect(size); }
        @Override public void onPlayerError(PlaybackException error) {
            MediaItem item = player.getCurrentMediaItem();
            boolean triedHls = restore.getBooleanExtra(PlayerActivity.FLOATING_TRIED_HLS, false);
            if (item != null && item.localConfiguration != null
                    && PlayerActivity.shouldRetryAsHls(item.localConfiguration.mimeType, triedHls, error)) {
                restore.putExtra(PlayerActivity.FLOATING_TRIED_HLS, true);
                prepare(item.buildUpon().setMimeType(MimeTypes.APPLICATION_M3U8).build(), player.getPlayWhenReady());
            }
        }
    };
    private final View toggle, playIcon, pauseIcon;
    private final int button, margin, controlsBackgroundAlpha;
    private final Runnable hideControls;
    private int availableWidth, availableHeight;
    private int preferredWidth;
    private double ratio;
    private boolean shown;

    FloatingPlayer(Activity activity, ExoPlayer player, int transparency, Intent restore) {
        this.player = player;
        this.restore = restore.putExtra(RESTORE_ID, id);
        // Keep the overlay tied to the display rather than to the playback activity.
        Context display = activity.getApplicationContext().createDisplayContext(activity.getWindowManager().getDefaultDisplay());
        Context windowContext = Build.VERSION.SDK_INT >= 30
                ? display.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) : display;
        manager = windowContext.getSystemService(WindowManager.class);
        ContextThemeWrapper context = new ContextThemeWrapper(windowContext, day(activity) ? R.style.AppThemeDay : R.style.AppTheme);
        Configuration density = new Configuration();
        density.densityDpi = activity.getResources().getDisplayMetrics().densityDpi;
        context.applyOverrideConfiguration(density);
        button = dp(context, 44);
        margin = dp(context, 6);
        controlsBackgroundAlpha = Math.round(255 * (100 - transparency) / 100f);
        window = new WindowManager.LayoutParams(0, 0, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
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
        video = (PlayerView) LayoutInflater.from(context).inflate(R.layout.floating_video, frame, false);
        video.setUseController(false);
        video.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        video.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
        video.setArtworkDisplayMode(PlayerView.ARTWORK_DISPLAY_MODE_OFF);
        if (video.getSubtitleView() != null) video.getSubtitleView().setVisibility(View.GONE);
        frame.addView(video, MATCH, MATCH);
        View videoTouch = new View(context);
        videoTouch.setContentDescription("Показать или скрыть кнопки мини-плеера");
        videoTouch.setOnClickListener(v -> toggleControls());
        videoTouch.setOnTouchListener(new Drag(false, context));
        frame.addView(videoTouch, MATCH, MATCH);

        controls = new FrameLayout(context);
        hideControls = () -> controls.setVisibility(View.INVISIBLE);
        frame.addView(controls, MATCH, MATCH);
        errorPanel = new PlaybackErrorPanel(context, true, this::retry);
        FrameLayout.LayoutParams errorPosition = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER);
        errorPosition.setMargins(margin, 0, margin, 0);
        frame.addView(errorPanel, errorPosition);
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
        controls.addView(button(context, "expand", "Вернуться в плеер", this::expand), control(Gravity.BOTTOM | Gravity.LEFT));
        controls.addView(button(context, "close", "Закрыть мини-плеер", this::dismiss), control(Gravity.TOP | Gravity.RIGHT));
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

    private void toggleControls() {
        if (controls.getVisibility() == View.VISIBLE) {
            frame.removeCallbacks(hideControls);
            hideControls.run();
        } else {
            showControls();
        }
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

    static boolean isActive() { return active != null; }

    static void dismissActive() {
        if (active != null) active.dismiss();
    }

    static ExoPlayer takeActive(long id, PlayerView target) {
        FloatingPlayer window = active;
        if (window == null || window.id != id) return null;
        window.detach(target);
        return window.player;
    }

    private void expand() {
        try {
            frame.getContext().startActivity(restore);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(frame.getContext(), "Не удалось открыть плеер.", Toast.LENGTH_SHORT).show();
        }
    }

    private void dismiss() {
        detach(null);
        player.release();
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
        player.addListener(listener);
        mediaSession = new PipSession(frame.getContext(), player);
        recovery = new PlaybackRecovery(frame.getContext(), player, errorPanel);
        showControls();
    }

    void detach(PlayerView target) {
        if (!shown) return;
        shown = false;
        if (active == this) active = null;
        frame.removeCallbacks(hideControls);
        player.removeListener(listener);
        if (recovery != null) {
            recovery.close();
            recovery = null;
        }
        if (mediaSession != null) {
            mediaSession.close();
            mediaSession = null;
        }
        PlayerView.switchTargetView(player, video, target);
        manager.removeViewImmediate(frame);
    }

    private void retry() {
        MediaItem item = player.getCurrentMediaItem();
        if (item == null) return;
        prepare(item, true);
    }

    private void prepare(MediaItem item, boolean playWhenReady) {
        boolean live = restore.getBooleanExtra("live", false);
        long position = live ? 0 : player.getCurrentPosition();
        String agent = restore.getStringExtra("agent");
        String referer = restore.getStringExtra("referer");
        errorPanel.setVisibility(View.GONE);
        PlayerActivity.prepareStream(player, item, agent == null ? "" : agent,
                referer == null ? "" : referer, live, position, playWhenReady);
    }

    private void updatePlayback() {
        boolean playing = player.getPlayWhenReady();
        playIcon.setVisibility(playing ? View.GONE : View.VISIBLE);
        pauseIcon.setVisibility(playing ? View.VISIBLE : View.GONE);
        toggle.setContentDescription(playing ? "Пауза" : "Воспроизвести");
    }

    private void updateAspect(VideoSize size) {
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
        private final boolean resizeButton;
        private final int slop;
        private float startX, startY;
        private int left, top, width;
        private boolean moved, resizing;

        Drag(boolean resizeButton, Context context) {
            this.resizeButton = resizeButton;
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
                    // The touch layer handles corner gestures while the resize button is hidden.
                    resizing = resizeButton || (event.getX() >= view.getWidth() - button - margin
                            && event.getY() >= view.getHeight() - button - margin);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - startX;
                    float dy = event.getRawY() - startY;
                    moved |= Math.hypot(dx, dy) >= slop;
                    if (moved) {
                        if (resizing) {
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
