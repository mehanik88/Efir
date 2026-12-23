package ru.mehanik88.efir;

import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.ActivityNotFoundException;
import android.content.res.Configuration;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Rational;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Locale;

import static ru.mehanik88.efir.Ui.*;

@OptIn(markerClass = UnstableApi.class)
public final class PlayerActivity extends ScaledActivity {
    private static final int PLAYBACK_MENU = 40;
    private static final int FLOATING_PERMISSION = 41;
    private static final String[] SCALE_NAMES = {"По размеру экрана", "Заполнить с обрезкой", "Растянуть"};
    private static final int[] SCALE_MODES = {AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL};
    private ExoPlayer player;
    private Store store;
    private Posters channelLogos;
    private ChannelLogo headerLogo, fullLogo, bannerLogo;
    private LinearLayout channelBanner;
    private TextView bannerTitle, bannerDescription;
    private boolean bannerRequested;
    private final Runnable hideChannelBanner = () -> {
        bannerRequested = false;
        updateOverlay();
    };
    private PlayerView surface;
    private View compactPipButton, fullPipButton;
    private boolean pipVideoOnly, openFloatingWhenReady;
    private FloatingPlayer floatingPlayer;
    private MediaSession pipSession;
    private FrameLayout root;
    private LinearLayout header, footer, errorPanel, fullControls;
    private TextView errorText, title, fullTitle, footerDescription, fullDescription;
    private Playlist.Entry tunedChannel;
    private final Runnable programmeTicker = new Runnable() {
        @Override public void run() {
            refreshProgramme();
            root.postDelayed(this, 30_000L);
        }
    };
    private boolean menuOpen;
    private Store.Catalog catalog;
    private Guide guide = new Guide();
    private final ExecutorService catalogWorker = Executors.newSingleThreadExecutor();
    private List<Playlist.Entry> recentCycle = Collections.emptyList();
    private int remoteKey = KeyEvent.KEYCODE_UNKNOWN;
    private String address, mimeType;
    private boolean live, fullScreen, forcedLandscape, compactLandscape, triedHls, playWhenReady = true;
    private int scale;
    private long position;

    static Intent intent(Context context, Playlist.Entry entry) {
        return new Intent(context, PlayerActivity.class).putExtra("title", entry.title)
                .putExtra("description", entry.episodeLabel).putExtra("url", entry.url)
                .putExtra("agent", entry.userAgent).putExtra("referer", entry.referer)
                .putExtra("type", entry.type).putExtra("live", entry.kind == Playlist.Kind.LIVE)
                .putExtra("playlist_logo", entry.logo).putExtra("channel_key", LiveBrowser.channelKey(entry)).putExtra("channel_group", entry.group);
    }

    static void putChannelInfo(Intent player, Playlist.Entry channel, Guide guide) {
        Guide.Programme programme = guide.current(channel, System.currentTimeMillis());
        player.putExtra("guide_logo", guide.logo(channel));
        player.putExtra("channel_description", guide.description(channel));
        player.putExtra("description", programme == null ? "" : programme.title);
        player.putExtra("programme_summary", programme == null ? "" : programme.info.description);
    }

    @Override public void onCreate(Bundle state) {
        store = new Store(this);
        Ui.applyTheme(this, store.theme());
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Ui.day(this) ? color(this, BG) : Color.BLACK);
        getWindow().setNavigationBarColor(Ui.day(this) ? color(this, NAV) : Color.BLACK);
        scale = Math.max(0, Math.min(store.videoScale(), SCALE_MODES.length - 1));
        if (state != null && state.getBundle("stream") != null) {
            Intent stream = new Intent(getIntent());
            stream.replaceExtras(state.getBundle("stream"));
            setIntent(stream);
        }
        readStream();
        if (Playlist.resolve("", address).isEmpty()) { finish(); return; }
        if (live) channelLogos = Posters.channelLogos(this);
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
        if (isInPictureInPictureMode()) applyPipUi(true);
        if (live) {
            store.rememberChannel(extra("source_id"), extra("channel_key"));
            loadChannels();
        }
        Diagnostics.log(this, "player_start", "live=" + live);
    }

    private void readStream() {
        address = extra("url");
        live = getIntent().getBooleanExtra("live", false);
        String type = extra("type").toLowerCase(Locale.ROOT);
        mimeType = null;
        if (type.equals("hls") || type.equals(MimeTypes.APPLICATION_M3U8)) mimeType = MimeTypes.APPLICATION_M3U8;
        if (type.equals("dash") || type.equals(MimeTypes.APPLICATION_MPD)) mimeType = MimeTypes.APPLICATION_MPD;
    }

    private void createUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (fullScreen || pipVideoOnly) view.setPadding(0, 0, 0, 0);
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
        if (live) {
            headerLogo = new ChannelLogo(this, channelLogos, 12);
            header.addView(headerLogo, dp(this, 32), dp(this, 32));
            gap(header, 7);
        }
        title = text(this, extra("title"), 17, WHITE, 700);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(iconButton("guide", "Разделы Эфира", this::openChannels), dp(this, 44), dp(this, 44));
        gap(header, 8);
        header.addView(iconButton("scale", "Размер изображения", this::showScale), dp(this, 44), dp(this, 44));
        gap(header, 8);
        header.addView(iconButton("expand", "На весь экран", () -> setFullScreen(!fullScreen)), dp(this, 44), dp(this, 44));
        layout.addView(header, MATCH, WRAP);
        FrameLayout stage = new FrameLayout(this);
        surface = new PlayerView(this);
        surface.setResizeMode(SCALE_MODES[scale]);
        surface.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        surface.setControllerAutoShow(getPackageManager().hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
                && !getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK));
        surface.setShowNextButton(false);
        surface.setShowPreviousButton(false);
        surface.setShowRewindButton(!live);
        surface.setShowFastForwardButton(!live);
        surface.setShowSubtitleButton(true);
        surface.setFullscreenButtonClickListener(this::setFullScreen);
        stage.addView(surface, MATCH, MATCH);
        fullControls = column(this);
        padding(fullControls, 14, 12, 14, 12);
        LinearLayout fullHeader = row(this);
        fullHeader.setGravity(Gravity.CENTER_VERTICAL);
        fullHeader.addView(iconButton("back", "Закрыть плеер", this::finish), dp(this, 48), dp(this, 48));
        gap(fullHeader, 9);
        if (live) {
            fullLogo = new ChannelLogo(this, channelLogos, 13);
            fullHeader.addView(fullLogo, dp(this, 35), dp(this, 35));
            gap(fullHeader, 7);
        }
        fullTitle = text(this, extra("title"), 16, WHITE, 700);
        fullTitle.setSingleLine();
        fullTitle.setTextColor(WHITE);
        fullTitle.setShadowLayer(dp(this, 3), 0, dp(this, 1), Color.BLACK);
        fullTitle.setEllipsize(TextUtils.TruncateAt.END);
        fullHeader.addView(fullTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        fullHeader.addView(iconButton("guide", "Разделы Эфира", this::openChannels), dp(this, 48), dp(this, 48));
        gap(fullHeader, 8);
        fullHeader.addView(iconButton("scale", "Размер изображения", this::showScale), dp(this, 48), dp(this, 48));
        if (supportsFloatingPlayer() || supportsNativePip()) {
            fullPipButton = iconButton("pip", "Картинка в картинке", this::enterPip);
            gap(fullHeader, 8);
            fullHeader.addView(fullPipButton, dp(this, 48), dp(this, 48));
            compactPipButton = iconButton("pip", "Картинка в картинке", this::enterPip);
            FrameLayout.LayoutParams pipParams = new FrameLayout.LayoutParams(dp(this, 44), dp(this, 44),
                    Gravity.TOP | Gravity.END);
            pipParams.setMargins(dp(this, 8), dp(this, 8), dp(this, 8), 0);
            stage.addView(compactPipButton, pipParams);
            if (supportsFloatingPlayer() && supportsNativePip()) {
                View.OnLongClickListener nativePip = view -> {
                    enterNativePip();
                    return true;
                };
                fullPipButton.setOnLongClickListener(nativePip);
                compactPipButton.setOnLongClickListener(nativePip);
            }
        }
        fullControls.addView(fullHeader, MATCH, WRAP);
        fullDescription = text(this, "", 14, WHITE, 500);
        fullDescription.setTextColor(WHITE);
        fullDescription.setShadowLayer(dp(this, 3), 0, dp(this, 1), Color.BLACK);
        fullDescription.setMaxLines(3);
        fullDescription.setEllipsize(TextUtils.TruncateAt.END);
        padding(fullDescription, 9, 6, 9, 6);
        fullDescription.setBackground(background(this, 0xb0000000, 8, 0));
        fullControls.addView(fullDescription, WRAP, WRAP);
        stage.addView(fullControls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));
        if (live) addChannelBanner(stage);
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
        footerDescription = text(this, "", 15, SECONDARY, 500);
        if (live) {
            padding(footerDescription, 0, 9, 0, 0);
            footerDescription.setMaxLines(4);
            footerDescription.setEllipsize(TextUtils.TruncateAt.END);
        }
        footer.addView(footerDescription, MATCH, WRAP);
        updateDescription();
        layout.addView(footer, MATCH, WRAP);
        setContentView(root);
    }

    private void addChannelBanner(FrameLayout stage) {
        channelBanner = row(this);
        channelBanner.setGravity(Gravity.CENTER_VERTICAL);
        channelBanner.setBackground(background(this, 0xc8000000, 10, 0));
        padding(channelBanner, 12, 9, 12, 9);
        bannerLogo = new ChannelLogo(this, channelLogos, 14);
        channelBanner.addView(bannerLogo, dp(this, 40), dp(this, 40));
        gap(channelBanner, 10);
        LinearLayout details = column(this);
        bannerTitle = text(this, extra("title"), 16, WHITE, 700);
        bannerTitle.setTextColor(WHITE);
        bannerTitle.setSingleLine();
        bannerTitle.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(bannerTitle, MATCH, WRAP);
        bannerDescription = text(this, "", 13, WHITE, 500);
        bannerDescription.setTextColor(WHITE);
        bannerDescription.setMaxLines(3);
        bannerDescription.setEllipsize(TextUtils.TruncateAt.END);
        details.addView(bannerDescription, MATCH, WRAP);
        channelBanner.addView(details, new LinearLayout.LayoutParams(0, WRAP, 1));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP);
        int margin = dp(this, 14);
        params.setMargins(margin, margin, margin, 0);
        stage.addView(channelBanner, params);
        channelBanner.setVisibility(View.GONE);
        bindChannelLogos();
    }

    private void showChannelBanner() {
        if (channelBanner == null || !fullScreen) return;
        bannerRequested = true;
        root.removeCallbacks(hideChannelBanner);
        root.postDelayed(hideChannelBanner, 5_000L);
        updateOverlay();
    }

    private void bindChannelLogos() {
        headerLogo.bind(extra("title"), extra("guide_logo"), extra("playlist_logo"));
        fullLogo.bind(extra("title"), extra("guide_logo"), extra("playlist_logo"));
        bannerLogo.bind(extra("title"), extra("guide_logo"), extra("playlist_logo"));
    }

    private void updateDescription() {
        String title = extra("description");
        String summary = extra("programme_summary");
        if (summary.isEmpty()) summary = extra("channel_description");
        String details = title.isEmpty() ? summary : summary.isEmpty() ? title : title + "\n" + summary;
        footerDescription.setText(details);
        footerDescription.setVisibility(details.isEmpty() ? View.GONE : View.VISIBLE);
        fullDescription.setText(details);
        fullDescription.setVisibility(live && !details.isEmpty() ? View.VISIBLE : View.GONE);
        if (bannerDescription != null) {
            bannerDescription.setText(details);
            bannerDescription.setVisibility(details.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void refreshProgramme() {
        Store.SavedGuide downloaded = store.cachedGuide(catalog);
        if (downloaded != null) guide = downloaded.guide;
        if (tunedChannel != null) putChannelInfo(getIntent(), tunedChannel, guide);
        bindChannelLogos();
        updateDescription();
    }

    @Override protected void onStart() {
        super.onStart();
        if (surface == null) return;
        if (floatingPlayer != null) return;
        FloatingPlayer.dismissActive();
        player = new ExoPlayer.Builder(this).build();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
        player.setHandleAudioBecomingNoisy(true);
        surface.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onEvents(Player changed, Player.Events events) {
                updateOverlay();
                updatePipPlayback();
                if (floatingPlayer != null) floatingPlayer.updatePlayback();
                maybeOpenFloatingPlayer();
            }

            @Override public void onVideoSizeChanged(VideoSize size) {
                if (floatingPlayer != null) floatingPlayer.updateAspect(size);
                if (isInPictureInPictureMode() && size.width > 0) setPictureInPictureParams(pipParams(size));
            }

            @Override public void onPlaybackStateChanged(int state) {
                Diagnostics.log(PlayerActivity.this, "player_state", "state=" + state);
            }

            @Override public void onPlayWhenReadyChanged(boolean playing, int reason) {
                Diagnostics.log(PlayerActivity.this, "player_play", "play=" + playing + " reason=" + reason);
            }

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
                errorPanel.setVisibility(pipVideoOnly ? View.GONE : View.VISIBLE);
            }
        });
        prepare();
        if (pipVideoOnly) startPipSession();
        if (live) {
            programmeTicker.run();
            showChannelBanner();
        }
    }

    private void prepare() {
        if (player == null) return;
        MediaItem item = new MediaItem.Builder().setUri(address).setMimeType(mimeType).build();
        String agent = extra("agent");
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(agent.isEmpty() ? Network.AGENT : agent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000).setReadTimeoutMs(12_000);
        String referer = extra("referer");
        if (!referer.isEmpty()) http.setDefaultRequestProperties(Collections.singletonMap("Referer", referer));
        player.setMediaSource(new DefaultMediaSourceFactory(http).createMediaSource(item));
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
        remoteKey = KeyEvent.KEYCODE_UNKNOWN;
        if (root != null) {
            root.removeCallbacks(programmeTicker);
            root.removeCallbacks(hideChannelBanner);
        }
        bannerRequested = false;
        if (floatingPlayer == null) {
            releasePipSession();
            releasePlayer();
        }
        super.onStop();
    }

    private void releasePlayer() {
        if (player != null) {
            Diagnostics.log(this, "player_stop", "menu_open=" + menuOpen);
            position = player.getCurrentPosition();
            playWhenReady = player.getPlayWhenReady();
            surface.setPlayer(null);
            player.release();
            player = null;
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBundle("stream", getIntent().getExtras());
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
        if (pipVideoOnly || isInPictureInPictureMode()) return;
        updateFullScreenFor(configuration);
        if (surface != null) applyFullScreen();
    }

    private void updateFullScreenFor(Configuration configuration) {
        boolean wide = landscape(configuration);
        if (!wide) compactLandscape = false;
        fullScreen = forcedLandscape || (wide && !compactLandscape);
    }

    private static boolean landscape(Configuration configuration) {
        return configuration.orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private void updateOverlay() {
        boolean controls = !pipVideoOnly && surface.isControllerFullyVisible();
        if (fullControls != null) fullControls.setVisibility(fullScreen && controls ? View.VISIBLE : View.GONE);
        if (channelBanner != null) channelBanner.setVisibility(!pipVideoOnly && fullScreen && !controls
                && bannerRequested && !menuOpen ? View.VISIBLE : View.GONE);
        if (fullPipButton != null) {
            boolean available = canEnterPip();
            fullPipButton.setVisibility(available ? View.VISIBLE : View.GONE);
            compactPipButton.setVisibility(available && !fullScreen && controls ? View.VISIBLE : View.GONE);
        }
    }

    private boolean canEnterPip() {
        return !pipVideoOnly && floatingPlayer == null && !menuOpen && player != null && player.getPlaybackState() == Player.STATE_READY
                && player.getVideoSize().width > 0 && player.getVideoSize().height > 0;
    }

    private boolean supportsNativePip() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private boolean supportsFloatingPlayer() {
        PackageManager manager = getPackageManager();
        return manager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
                && !manager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                && !manager.hasSystemFeature(PackageManager.FEATURE_RAM_LOW);
    }

    private void enterPip() {
        if (!canEnterPip()) return;
        if (!supportsFloatingPlayer()) {
            enterNativePip();
            return;
        }
        if (Settings.canDrawOverlays(this)) {
            openFloatingPlayer();
            return;
        }
        AlertDialog.Builder options = dialogBuilder().setTitle("Картинка в картинке")
                .setMessage("Разрешите «Эфиру» показывать окно поверх других приложений, чтобы менять его размер шестерёнкой.")
                .setPositiveButton("Разрешить", (dialog, button) -> requestFloatingPermission())
                .setNegativeButton("Отмена", null);
        if (supportsNativePip()) options.setNeutralButton("Системное окно", (dialog, button) -> enterNativePip());
        showDialog(options.create());
    }

    private void requestFloatingPermission() {
        try {
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.fromParts("package", getPackageName(), null)), FLOATING_PERMISSION);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            if (supportsNativePip()) enterNativePip();
            else Toast.makeText(this, "Настройки плавающих окон недоступны.", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (floatingPlayer != null) {
            closeFloatingPlayer(true);
            if (live) {
                root.removeCallbacks(programmeTicker);
                programmeTicker.run();
                showChannelBanner();
            }
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && root != null && openFloatingWhenReady) root.post(this::maybeOpenFloatingPlayer);
    }

    private void maybeOpenFloatingPlayer() {
        if (openFloatingWhenReady && hasWindowFocus() && canEnterPip() && !isFinishing()) {
            openFloatingWhenReady = false;
            openFloatingPlayer();
        }
    }

    private void openFloatingPlayer() {
        FloatingPlayer window = new FloatingPlayer(this, player, store.playbackTransparency(), () -> {
            Intent restore = new Intent(this, PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(restore);
        }, () -> {
            closeFloatingPlayer(false);
            finish();
        });
        try {
            window.open(surface);
        } catch (WindowManager.BadTokenException | SecurityException unavailable) {
            window.close(surface);
            if (supportsNativePip()) enterNativePip();
            else Toast.makeText(this, "Не удалось открыть плавающее окно.", Toast.LENGTH_SHORT).show();
            return;
        }
        floatingPlayer = window;
        startPipSession();
        surface.hideController();
        if (!moveTaskToBack(true)) closeFloatingPlayer(true);
        updateOverlay();
    }

    private void closeFloatingPlayer(boolean restoreVideo) {
        if (floatingPlayer == null) return;
        FloatingPlayer window = floatingPlayer;
        floatingPlayer = null;
        releasePipSession();
        window.close(restoreVideo ? surface : null);
        if (restoreVideo) updateOverlay();
        else releasePlayer();
    }

    private void enterNativePip() {
        if (!canEnterPip()) return;
        PictureInPictureParams params = pipParams(player.getVideoSize());
        applyPipUi(true);
        try {
            if (enterPictureInPictureMode(params)) return;
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            Diagnostics.log(this, "pip_unavailable", "error=" + unavailable.getClass().getSimpleName());
        }
        applyPipUi(false);
        Toast.makeText(this, "Режим «Картинка в картинке» недоступен.", Toast.LENGTH_SHORT).show();
    }

    private static PictureInPictureParams pipParams(VideoSize size) {
        // Android limits PiP window proportions. FIT still preserves the exact video proportions.
        Rational windowRatio = new Rational(16, 9);
        if (size.width > 0 && size.height > 0) {
            double ratio = size.width * (double) size.pixelWidthHeightRatio / size.height;
            if (ratio <= 100d / 239) windowRatio = new Rational(100, 239);
            else if (ratio >= 239d / 100) windowRatio = new Rational(239, 100);
            else if (size.pixelWidthHeightRatio == 1f) windowRatio = new Rational(size.width, size.height);
            else windowRatio = new Rational((int) Math.ceil(ratio * 10_000), 10_000);
        }
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder().setAspectRatio(windowRatio);
        if (Build.VERSION.SDK_INT >= 31) params.setSeamlessResizeEnabled(true);
        return params.build();
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration configuration) {
        super.onPictureInPictureModeChanged(inPip, configuration);
        if (surface == null) return;
        if (!inPip) updateFullScreenFor(configuration);
        applyPipUi(inPip);
    }

    private void applyPipUi(boolean inPip) {
        pipVideoOnly = inPip;
        remoteKey = KeyEvent.KEYCODE_UNKNOWN;
        if (inPip) {
            bannerRequested = false;
            header.setVisibility(View.GONE);
            footer.setVisibility(View.GONE);
            errorPanel.setVisibility(View.GONE);
            surface.hideController();
            startPipSession();
        } else {
            releasePipSession();
            errorPanel.setVisibility(player != null && player.getPlayerError() != null ? View.VISIBLE : View.GONE);
        }
        surface.setUseController(!inPip);
        surface.setShowBuffering(inPip ? PlayerView.SHOW_BUFFERING_NEVER : PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        surface.setArtworkDisplayMode(inPip ? PlayerView.ARTWORK_DISPLAY_MODE_OFF : PlayerView.ARTWORK_DISPLAY_MODE_FIT);
        if (surface.getSubtitleView() != null) surface.getSubtitleView().setVisibility(inPip ? View.GONE : View.VISIBLE);
        surface.setResizeMode(inPip ? AspectRatioFrameLayout.RESIZE_MODE_FIT : SCALE_MODES[scale]);
        if (inPip) {
            updateOverlay();
            root.requestApplyInsets();
        } else {
            applyFullScreen();
        }
    }

    private void startPipSession() {
        if (pipSession == null) {
            pipSession = new MediaSession(this, "EfirPiP");
            pipSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { if (player != null) player.play(); }
                @Override public void onPause() { if (player != null) player.pause(); }
                @Override public void onSeekTo(long position) {
                    if (player != null && player.isCurrentMediaItemSeekable()) player.seekTo(position);
                }
                @Override public void onRewind() {
                    if (player != null && player.isCurrentMediaItemSeekable()) player.seekBack();
                }
                @Override public void onFastForward() {
                    if (player != null && player.isCurrentMediaItemSeekable()) player.seekForward();
                }
            });
            long duration = player == null ? C.TIME_UNSET : player.getDuration();
            if (duration > 0) {
                pipSession.setMetadata(new MediaMetadata.Builder().putLong(MediaMetadata.METADATA_KEY_DURATION, duration).build());
            }
        }
        updatePipPlayback();
        pipSession.setActive(true);
    }

    private void updatePipPlayback() {
        if (pipSession == null || player == null) return;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE;
        if (player.isCurrentMediaItemSeekable()) {
            actions |= PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_FAST_FORWARD;
        }
        int state = PlaybackState.STATE_PAUSED;
        if (player.isPlaying()) state = PlaybackState.STATE_PLAYING;
        else if (player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_BUFFERING) {
            state = PlaybackState.STATE_BUFFERING;
        }
        pipSession.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(state, player.getCurrentPosition(), player.isPlaying() ? player.getPlaybackParameters().speed : 0f)
                .build());
    }

    private void releasePipSession() {
        if (pipSession == null) return;
        pipSession.release();
        pipSession = null;
    }

    private void showScale() {
        showDialog(dialogBuilder().setTitle("Размер изображения").setSingleChoiceItems(SCALE_NAMES, scale, (dialog, selected) -> {
            scale = selected;
            store.setVideoScale(selected);
            surface.setResizeMode(SCALE_MODES[selected]);
            dialog.dismiss();
            surface.showController();
        }).setNegativeButton("Закрыть", null).create());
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

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (pipVideoOnly) return super.dispatchKeyEvent(event);
        int key = event.getKeyCode();
        if (key == remoteKey && key != KeyEvent.KEYCODE_UNKNOWN) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                remoteKey = KeyEvent.KEYCODE_UNKNOWN;
                if (!event.isCanceled()) handleVideoKey(key);
            }
            return true;
        }
        if (player == null || menuOpen || surface.isControllerFullyVisible()) {
            return super.dispatchKeyEvent(event);
        }
        boolean videoKey = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_CENTER
                || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER;
        boolean channelKey = key == KeyEvent.KEYCODE_DPAD_DOWN || live && (key == KeyEvent.KEYCODE_DPAD_LEFT
                || key == KeyEvent.KEYCODE_DPAD_RIGHT || key == KeyEvent.KEYCODE_CHANNEL_UP
                || key == KeyEvent.KEYCODE_CHANNEL_DOWN || key == KeyEvent.KEYCODE_PAGE_UP
                || key == KeyEvent.KEYCODE_PAGE_DOWN);
        if (!videoKey && !channelKey) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) remoteKey = key;
        return true;
    }

    private void handleVideoKey(int key) {
        if (player == null) return;
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP:
                surface.setControllerShowTimeoutMs(0);
                surface.showController();
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                openChannels();
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                cycleChannel(true, key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                break;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                cycleChannel(false, 1);
                break;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                cycleChannel(false, -1);
                break;
            default:
                surface.setControllerAutoShow(false);
                player.setPlayWhenReady(!player.getPlayWhenReady());
                break;
        }
    }

    private void loadChannels() {
        Store.Source source = store.source();
        if (source == null || !source.id.equals(extra("source_id"))) return;
        recentCycle = Collections.emptyList();
        catalogWorker.execute(() -> {
            Store.Catalog loaded;
            try {
                loaded = store.readCatalog(source);
            } catch (IOException ignored) {
                loaded = null;
            }
            Store.Catalog result = loaded;
            Guide saved = loaded == null ? new Guide() : store.readGuide(loaded).guide;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                Store.Source active = store.source();
                if (active == null || !source.file.equals(active.file) || !source.id.equals(extra("source_id"))) return;
                catalog = result;
                guide = saved;
                if (catalog != null) {
                    List<Playlist.Entry> channels = catalog.playlist.channels;
                    int current = channelIndex(channels);
                    if (current >= 0) {
                        tunedChannel = channels.get(current);
                        refreshProgramme();
                    }
                }
            });
        });
    }

    private void cycleChannel(boolean recent, int step) {
        if (catalog == null) return;
        if (recent && recentCycle.isEmpty()) recentCycle = store.recentChannels(catalog);
        List<Playlist.Entry> channels = recent ? recentCycle : catalog.playlist.channels;
        if (channels.size() < 2) return;
        int current = channelIndex(channels);
        int target = current < 0 ? (step > 0 ? 0 : channels.size() - 1) : Math.floorMod(current + step, channels.size());
        switchChannel(channels.get(target), recent);
    }

    private int channelIndex(List<Playlist.Entry> channels) {
        String key = extra("channel_key");
        String current = catalog == null ? key : catalog.playlist.preferredChannelKey(key);
        int fallback = -1;
        for (int i = 0; i < channels.size(); i++) {
            Playlist.Entry entry = channels.get(i);
            if (!current.equals(LiveBrowser.channelKey(entry))) continue;
            if (address.equals(entry.url)) return i;
            if (fallback < 0) fallback = i;
        }
        return fallback;
    }

    private void switchChannel(Playlist.Entry channel, boolean keepCycle) {
        Intent next = intent(this, channel).putExtra("source_id", extra("source_id"));
        putChannelInfo(next, channel, guide);
        tune(next, channel, keepCycle);
    }

    private void tune(Intent next, Playlist.Entry channel, boolean keepCycle) {
        if (extra("source_id").equals(next.getStringExtra("source_id"))
                && extra("channel_key").equals(next.getStringExtra("channel_key"))
                && address.equals(next.getStringExtra("url")) && extra("type").equals(next.getStringExtra("type"))
                && extra("agent").equals(next.getStringExtra("agent")) && extra("referer").equals(next.getStringExtra("referer"))) return;
        setIntent(next);
        tunedChannel = channel;
        store.rememberChannel(extra("source_id"), extra("channel_key"));
        if (!keepCycle) recentCycle = Collections.emptyList();
        readStream();
        position = 0;
        playWhenReady = true;
        triedHls = false;
        title.setText(extra("title"));
        fullTitle.setText(extra("title"));
        bannerTitle.setText(extra("title"));
        refreshProgramme();
        showChannelBanner();
        errorPanel.setVisibility(View.GONE);
        Diagnostics.log(this, "player_switch", "live=true");
        prepare();
    }

    private void openChannels() {
        if (menuOpen || player == null) return;
        menuOpen = true;
        surface.hideController();
        updateOverlay();
        Intent menu = new Intent(this, PlaybackMenuActivity.class)
                .putExtra("source_id", extra("source_id"))
                .putExtra("channel_key", live ? extra("channel_key") : null)
                .putExtra("channel_group", live ? extra("channel_group") : null)
                .putExtra("fullscreen", fullScreen);
        startActivityForResult(menu, PLAYBACK_MENU);
        Diagnostics.log(this, "player_browser", "opened=true");
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent result) {
        super.onActivityResult(requestCode, resultCode, result);
        if (requestCode == FLOATING_PERMISSION) {
            openFloatingWhenReady = Settings.canDrawOverlays(this);
            if (openFloatingWhenReady && root != null) root.post(this::maybeOpenFloatingPlayer);
            return;
        }
        if (requestCode != PLAYBACK_MENU) return;
        menuOpen = false;
        surface.requestFocus();
        updateOverlay();
        if (resultCode != RESULT_OK || result == null) {
            if (live) syncChannels();
            return;
        }
        if (!live || !result.getBooleanExtra("live", false)) {
            startActivity(result.setClass(this, PlayerActivity.class));
            finish();
            return;
        }
        Store.Source source = store.source();
        Store.Catalog next = store.cachedCatalog(source);
        if (next != null && next.source.id.equals(result.getStringExtra("source_id"))) {
            catalog = next;
            Store.SavedGuide saved = store.cachedGuide(next);
            guide = saved == null ? new Guide() : saved.guide;
        } else {
            catalog = null;
            guide = new Guide();
        }
        Playlist.Entry channel = null;
        if (catalog != null) {
            for (Playlist.Entry entry : catalog.playlist.channels) {
                if (entry.url.equals(result.getStringExtra("url"))
                        && LiveBrowser.channelKey(entry).equals(result.getStringExtra("channel_key"))) {
                    channel = entry;
                    break;
                }
            }
        }
        tune(result, channel, false);
        if (catalog == null) loadChannels();
    }

    private void syncChannels() {
        Store.Source source = store.source();
        if (source == null || !source.id.equals(extra("source_id"))) {
            catalog = null;
            recentCycle = Collections.emptyList();
            return;
        }
        if (catalog == null || !source.file.equals(catalog.source.file)) {
            loadChannels();
        } else {
            Store.SavedGuide updated = store.cachedGuide(catalog);
            if (updated != null && updated.guide != guide) {
                guide = updated.guide;
                refreshProgramme();
            }
        }
    }

    @Override protected void onDestroy() {
        closeFloatingPlayer(false);
        releasePipSession();
        catalogWorker.shutdownNow();
        if (channelLogos != null) channelLogos.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (pipVideoOnly) super.onBackPressed();
        else if (surface != null && surface.isControllerFullyVisible()) {
            surface.hideController();
            surface.setControllerShowTimeoutMs(5000);
        }
        else if (forcedLandscape) setFullScreen(false);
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
