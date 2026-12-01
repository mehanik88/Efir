package app.efir.iptv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.util.Collections;
import java.util.Locale;

import static app.efir.iptv.Ui.*;

@OptIn(markerClass = UnstableApi.class)
public final class PlayerActivity extends Activity {
    private static final String[] SCALE_NAMES = {"По размеру экрана", "Заполнить с обрезкой", "Растянуть"};
    private static final int[] SCALE_MODES = {AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL};
    private ExoPlayer player;
    private Store store;
    private PlayerView surface;
    private FrameLayout root;
    private LinearLayout header, footer, errorPanel, fullControls;
    private TextView errorText;
    private String address, mimeType;
    private boolean live, fullScreen, forcedLandscape, compactLandscape, triedHls, playWhenReady = true;
    private int scale;
    private long position;

    static Intent intent(Context context, Playlist.Entry entry) {
        return new Intent(context, PlayerActivity.class).putExtra("title", entry.title)
                .putExtra("description", entry.episodeLabel).putExtra("url", entry.url)
                .putExtra("agent", entry.userAgent).putExtra("referer", entry.referer)
                .putExtra("type", entry.type).putExtra("live", entry.kind == Playlist.Kind.LIVE);
    }

    @Override public void onCreate(Bundle state) {
        store = new Store(this);
        Ui.applyTheme(this, store.theme());
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Ui.day(this) ? color(this, BG) : Color.BLACK);
        getWindow().setNavigationBarColor(Ui.day(this) ? color(this, NAV) : Color.BLACK);
        scale = Math.max(0, Math.min(store.videoScale(), SCALE_MODES.length - 1));
        address = extra("url");
        live = getIntent().getBooleanExtra("live", false);
        if (Playlist.resolve("", address).isEmpty()) { finish(); return; }
        String type = extra("type").toLowerCase(Locale.ROOT);
        if (type.equals("hls") || type.equals(MimeTypes.APPLICATION_M3U8)) mimeType = MimeTypes.APPLICATION_M3U8;
        if (type.equals("dash") || type.equals(MimeTypes.APPLICATION_MPD)) mimeType = MimeTypes.APPLICATION_MPD;
        if (state != null) {
            position = state.getLong("position");
            playWhenReady = state.getBoolean("play", true);
            triedHls = state.getBoolean("triedHls");
            forcedLandscape = state.getBoolean("forcedLandscape");
            compactLandscape = state.getBoolean("compactLandscape");
            if (triedHls) mimeType = MimeTypes.APPLICATION_M3U8;
        }
        fullScreen = forcedLandscape || (landscape(getResources().getConfiguration()) && !compactLandscape);
        createUi();
        Ui.updateSystemBars(this);
        applyFullScreen();
    }

    private void createUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (fullScreen) view.setPadding(0, 0, 0, 0);
            else if (Build.VERSION.SDK_INT >= 30) {
                Insets edges = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout layout = column(this);
        root.addView(layout, MATCH, MATCH);
        header = row(this);
        header.setBackgroundColor(Ui.day(this) ? color(this, BG) : Color.BLACK);
        padding(header, 14, 8, 14, 8);
        header.addView(iconButton("back", "Назад", this::finish), dp(this, 44), dp(this, 44));
        gap(header, 11);
        TextView title = text(this, extra("title"), 17, WHITE, 700);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(iconButton("scale", "Размер изображения", this::showScale), dp(this, 44), dp(this, 44));
        gap(header, 8);
        header.addView(iconButton("expand", "На весь экран", () -> setFullScreen(!fullScreen)), dp(this, 44), dp(this, 44));
        layout.addView(header, MATCH, WRAP);
        FrameLayout stage = new FrameLayout(this);
        surface = new PlayerView(this);
        surface.setResizeMode(SCALE_MODES[scale]);
        surface.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        surface.setShowNextButton(false);
        surface.setShowPreviousButton(false);
        surface.setShowRewindButton(!live);
        surface.setShowFastForwardButton(!live);
        surface.setShowSubtitleButton(true);
        surface.setFullscreenButtonClickListener(this::setFullScreen);
        stage.addView(surface, MATCH, MATCH);
        fullControls = row(this);
        padding(fullControls, 14, 12, 14, 12);
        fullControls.addView(iconButton("back", "Закрыть плеер", this::finish), dp(this, 48), dp(this, 48));
        gap(fullControls, 9);
        TextView fullTitle = text(this, extra("title"), 16, WHITE, 700);
        fullTitle.setSingleLine();
        fullTitle.setTextColor(WHITE);
        fullTitle.setShadowLayer(dp(this, 3), 0, dp(this, 1), Color.BLACK);
        fullTitle.setEllipsize(TextUtils.TruncateAt.END);
        fullControls.addView(fullTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        fullControls.addView(iconButton("scale", "Размер изображения", this::showScale), dp(this, 48), dp(this, 48));
        stage.addView(fullControls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));
        surface.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) visibility -> updateOverlay());
        errorPanel = column(this);
        errorPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        errorPanel.setBackground(background(this, PANEL, 18, BORDER));
        padding(errorPanel, 16, 17, 16, 17);
        errorText = text(this, "", 15, WHITE, 500);
        errorText.setGravity(Gravity.CENTER);
        errorPanel.addView(errorText, MATCH, WRAP);
        gap(errorPanel, 12);
        TextView retry = text(this, "Повторить", 14, DARK_MINT, 700);
        retry.setGravity(Gravity.CENTER);
        padding(retry, 14, 10, 14, 10);
        click(retry, MINT, 11, 0, this::retry);
        errorPanel.addView(retry, WRAP, dp(this, 44));
        FrameLayout.LayoutParams errorParams = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER);
        errorParams.setMargins(dp(this, 22), 0, dp(this, 22), 0);
        stage.addView(errorPanel, errorParams);
        errorPanel.setVisibility(View.GONE);
        layout.addView(stage, new LinearLayout.LayoutParams(MATCH, 0, 1));
        footer = column(this);
        footer.setBackgroundColor(Ui.day(this) ? color(this, BG) : Color.BLACK);
        padding(footer, 18, 12, 18, 19);
        if (live) {
            TextView label = text(this, "●  ПРЯМОЙ ЭФИР", 11, MINT, 700);
            label.setLetterSpacing(.08f);
            footer.addView(label, MATCH, WRAP);
        }
        String description = extra("description");
        if (!description.isEmpty()) {
            if (live) gap(footer, 9);
            footer.addView(text(this, description, 15, SECONDARY, 500), MATCH, WRAP);
        }
        layout.addView(footer, MATCH, WRAP);
        setContentView(root);
    }

    @Override protected void onStart() {
        super.onStart();
        if (surface == null) return;
        String agent = extra("agent");
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(agent.isEmpty() ? Network.AGENT : agent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000).setReadTimeoutMs(12_000);
        String referer = extra("referer");
        if (!referer.isEmpty()) http.setDefaultRequestProperties(Collections.singletonMap("Referer", referer));
        player = new ExoPlayer.Builder(this).setMediaSourceFactory(new DefaultMediaSourceFactory(http)).build();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
        player.setHandleAudioBecomingNoisy(true);
        surface.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException error) {
                if (mimeType == null && !triedHls && error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
                    triedHls = true;
                    mimeType = MimeTypes.APPLICATION_M3U8;
                    prepare();
                    return;
                }
                errorText.setText(error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                        ? "Сервер отклонил запрос на воспроизведение."
                        : "Не удалось воспроизвести поток. Проверьте соединение и попробуйте снова.");
                errorPanel.setVisibility(View.VISIBLE);
            }
        });
        prepare();
    }

    private void prepare() {
        if (player == null) return;
        MediaItem item = new MediaItem.Builder().setUri(address).setMimeType(mimeType).build();
        player.setMediaItem(item);
        if (!live && position > 0) player.seekTo(position);
        player.setPlayWhenReady(playWhenReady);
        player.prepare();
    }

    private void retry() {
        if (player == null) return;
        if (!live) position = player.getCurrentPosition();
        errorPanel.setVisibility(View.GONE);
        playWhenReady = true;
        prepare();
    }

    @Override protected void onStop() {
        if (player != null) {
            position = player.getCurrentPosition();
            playWhenReady = player.getPlayWhenReady();
            surface.setPlayer(null);
            player.release();
            player = null;
        }
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putLong("position", player == null ? position : player.getCurrentPosition());
        state.putBoolean("play", player == null ? playWhenReady : player.getPlayWhenReady());
        state.putBoolean("triedHls", triedHls);
        state.putBoolean("forcedLandscape", forcedLandscape);
        state.putBoolean("compactLandscape", compactLandscape);
        super.onSaveInstanceState(state);
    }

    private void setFullScreen(boolean enabled) {
        if (enabled == fullScreen) return;
        boolean wide = landscape(getResources().getConfiguration());
        if (enabled && !wide) {
            forcedLandscape = true;
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        if (!enabled && forcedLandscape) {
            forcedLandscape = false;
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
        compactLandscape = !enabled && wide;
        fullScreen = enabled;
        applyFullScreen();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        boolean wide = landscape(configuration);
        if (!wide) compactLandscape = false;
        fullScreen = forcedLandscape || (wide && !compactLandscape);
        if (surface != null) applyFullScreen();
    }

    private static boolean landscape(Configuration configuration) {
        return configuration.orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private void updateOverlay() {
        if (fullControls != null) fullControls.setVisibility(fullScreen && surface.isControllerFullyVisible() ? View.VISIBLE : View.GONE);
    }

    private void showScale() {
        new AlertDialog.Builder(this).setTitle("Размер изображения").setSingleChoiceItems(SCALE_NAMES, scale, (dialog, selected) -> {
            scale = selected;
            store.setVideoScale(selected);
            surface.setResizeMode(SCALE_MODES[selected]);
            dialog.dismiss();
            surface.showController();
        }).setNegativeButton("Закрыть", null).show();
    }

    private void applyFullScreen() {
        header.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        footer.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        surface.setFullscreenButtonState(fullScreen);
        updateOverlay();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                if (fullScreen) {
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.systemBars());
                } else controller.show(WindowInsets.Type.systemBars());
            }
        } else {
            int lightBars = Ui.day(this) ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0;
            getWindow().getDecorView().setSystemUiVisibility(fullScreen
                    ? View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION : lightBars);
        }
        root.requestApplyInsets();
    }

    @Override public void onBackPressed() {
        if (forcedLandscape) setFullScreen(false);
        else super.onBackPressed();
    }

    private View iconButton(String name, String description, Runnable action) {
        Ui.Icon button = new Ui.Icon(this, name, WHITE, 21);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        button.setContentDescription(description);
        click(button, NAV, 13, 0, action);
        return button;
    }

    private String extra(String name) {
        String value = getIntent().getStringExtra(name);
        return value == null ? "" : value;
    }
}
