package ru.mehanik88.efir;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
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
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Locale;

import static ru.mehanik88.efir.Ui.*;

@OptIn(markerClass = UnstableApi.class)
public final class PlayerActivity extends Activity {
    static final String SECTION_RESULT = "section";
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
    private LinearLayout layout, channelOverlay;
    private LiveBrowser browser;
    private Store.Catalog catalog;
    private Guide guide = new Guide();
    private final ExecutorService catalogWorker = Executors.newSingleThreadExecutor();
    private List<Playlist.Entry> recentCycle = Collections.emptyList();
    private String browserGroup;
    private boolean loadingChannels, openChannelsWhenLoaded;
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
        layout = column(this);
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
        fullHeader.addView(iconButton("scale", "Размер изображения", this::showScale), dp(this, 48), dp(this, 48));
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
        if (tunedChannel == null) return;
        putChannelInfo(getIntent(), tunedChannel, guide);
        bindChannelLogos();
        updateDescription();
    }

    @Override protected void onStart() {
        super.onStart();
        if (surface == null) return;
        player = new ExoPlayer.Builder(this).build();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
        player.setHandleAudioBecomingNoisy(true);
        surface.setPlayer(player);
        player.addListener(new Player.Listener() {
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
                errorPanel.setVisibility(View.VISIBLE);
            }
        });
        prepare();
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
        boolean wide = landscape(configuration);
        if (!wide) compactLandscape = false;
        fullScreen = forcedLandscape || (wide && !compactLandscape);
        if (surface != null) applyFullScreen();
    }

    private static boolean landscape(Configuration configuration) {
        return configuration.orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private void updateOverlay() {
        boolean controls = fullScreen && surface.isControllerFullyVisible();
        if (fullControls != null) fullControls.setVisibility(controls ? View.VISIBLE : View.GONE);
        if (channelBanner != null) channelBanner.setVisibility(fullScreen && !controls && bannerRequested && channelOverlay == null
                ? View.VISIBLE : View.GONE);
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

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (key == remoteKey && key != KeyEvent.KEYCODE_UNKNOWN) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                remoteKey = KeyEvent.KEYCODE_UNKNOWN;
                if (!event.isCanceled()) handleVideoKey(key);
            }
            return true;
        }
        if (player == null || channelOverlay != null || surface.isControllerFullyVisible()) {
            return super.dispatchKeyEvent(event);
        }
        boolean videoKey = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_CENTER
                || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER;
        boolean channelKey = live && (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_LEFT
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
        loadingChannels = true;
        catalogWorker.execute(() -> {
            Store.Catalog loaded;
            try {
                loaded = store.readCatalog(source);
            } catch (IOException ignored) {
                loaded = null;
            }
            Store.Catalog result = loaded;
            Guide saved = loaded == null ? new Guide() : store.readGuide(source).guide;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                loadingChannels = false;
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
                if (openChannelsWhenLoaded) {
                    openChannelsWhenLoaded = false;
                    openChannels();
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
        String current = extra("channel_key");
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
        closeChannels();
        if (extra("channel_key").equals(LiveBrowser.channelKey(channel)) && address.equals(channel.url)
                && extra("agent").equals(channel.userAgent) && extra("referer").equals(channel.referer)) return;
        String sourceId = extra("source_id");
        Intent next = intent(this, channel).putExtra("source_id", sourceId);
        setIntent(next);
        tunedChannel = channel;
        store.rememberChannel(sourceId, extra("channel_key"));
        if (!keepCycle) recentCycle = Collections.emptyList();
        readStream();
        position = 0;
        playWhenReady = true;
        triedHls = false;
        title.setText(channel.title);
        fullTitle.setText(channel.title);
        bannerTitle.setText(channel.title);
        refreshProgramme();
        showChannelBanner();
        errorPanel.setVisibility(View.GONE);
        Diagnostics.log(this, "player_switch", "live=true");
        prepare();
    }

    private void openChannels() {
        if (channelOverlay != null) return;
        if (loadingChannels) {
            openChannelsWhenLoaded = true;
            return;
        }
        if (catalog == null || catalog.playlist.channels.isEmpty()) {
            Toast.makeText(this, "Список каналов недоступен", Toast.LENGTH_SHORT).show();
            return;
        }
        browserGroup = extra("channel_group");
        surface.hideController();
        layout.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        layout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        channelOverlay = row(this);
        channelOverlay.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        channelOverlay.setClickable(true);
        LinearLayout navigation = column(this);
        navigation.setBackgroundColor(color(this, NAV));
        padding(navigation, 6, 12, 6, 8);
        boolean compact = getResources().getConfiguration().screenWidthDp < 600;
        navigation.addView(MainActivity.sectionButton(this, MainActivity.WATCH, MainActivity.LIVE, compact, false,
                () -> openMainSection(MainActivity.WATCH)), MATCH, dp(this, compact ? 48 : 66));
        gap(navigation, 8);
        navigation.addView(MainActivity.sectionButton(this, MainActivity.LIVE, MainActivity.LIVE, compact, false,
                () -> browser.focusCurrentChannel()), MATCH, dp(this, compact ? 48 : 66));
        gap(navigation, 8);
        navigation.addView(MainActivity.sectionButton(this, MainActivity.SOURCES, MainActivity.LIVE, compact, false,
                () -> openMainSection(MainActivity.SOURCES)), MATCH, dp(this, compact ? 48 : 66));
        channelOverlay.addView(navigation, dp(this, compact ? 60 : 124), MATCH);
        LinearLayout panel = column(this);
        channelOverlay.addView(panel, new LinearLayout.LayoutParams(0, MATCH, 1));
        LinearLayout top = row(this);
        padding(top, 12, 4, 12, 4);
        top.addView(iconButton("back", "Вернуться к видео", this::closeChannels), dp(this, 44), dp(this, 44));
        TextView heading = text(this, "Сейчас", 19, WHITE, 700);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(heading, new LinearLayout.LayoutParams(0, dp(this, 44), 1));
        panel.addView(top, MATCH, WRAP);
        browser = new LiveBrowser(this, channelLogos, group -> {
            browserGroup = group;
            renderChannels(false);
        }, channel -> { }, channel -> switchChannel(channel, false),
                (channel, programme) -> new AlertDialog.Builder(this).setTitle(programme.title)
                        .setMessage(programme.info.description).setPositiveButton("Закрыть", null).show(), null, true);
        browser.setPanelTransparency(store.playbackTransparency());
        panel.addView(browser.view(), new LinearLayout.LayoutParams(MATCH, 0, 1));
        root.addView(channelOverlay, MATCH, MATCH);
        updateOverlay();
        renderChannels(true);
        Diagnostics.log(this, "player_browser", "opened=true");
    }

    private void renderChannels(boolean focus) {
        List<Playlist.Entry> recent = store.recentChannels(catalog);
        List<LiveBrowser.Group> groups = LiveBrowser.groups(catalog.playlist.channels, recent.size());
        int groupIndex = 0;
        for (int i = 1; i < groups.size(); i++) {
            if (Objects.equals(browserGroup, groups.get(i).key)) groupIndex = i;
        }
        browserGroup = groups.get(groupIndex).key;
        List<Playlist.Entry> channels = new ArrayList<>();
        if (LiveBrowser.RECENT.equals(browserGroup)) channels.addAll(recent);
        else for (Playlist.Entry channel : catalog.playlist.channels) {
            if (browserGroup == null || browserGroup.equals(channel.group)) channels.add(channel);
        }
        int current = channelIndex(channels);
        int selected = current < 0 && !channels.isEmpty() ? 0 : current;
        browser.show(groups, groupIndex, channels, selected, guide, System.currentTimeMillis(), false, false);
        if (focus) browser.focusChannel(selected);
    }

    private void openMainSection(int section) {
        setResult(RESULT_OK, new Intent().putExtra(SECTION_RESULT, section));
        finish();
    }

    private void closeChannels() {
        if (channelOverlay == null) return;
        root.removeView(channelOverlay);
        channelOverlay = null;
        browser = null;
        updateOverlay();
        layout.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        layout.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        surface.requestFocus();
    }

    @Override protected void onDestroy() {
        catalogWorker.shutdownNow();
        if (channelLogos != null) channelLogos.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (channelOverlay != null) closeChannels();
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
