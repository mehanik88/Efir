package ru.mehanik88.efir;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.AsyncDifferConfig;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.mehanik88.efir.FilmCatalog.RatingState;

import static ru.mehanik88.efir.Ui.*;

public class MainActivity extends ScaledActivity {
    static final int WATCH = 0, LIVE = 1, SOURCES = 2;
    private static final int FILE_PICKER = 40, DIAGNOSTICS_PERMISSION = 41, TMDB_FILE_PICKER = 42;
    private static final int PAGE_SIZE = 30;
    private static final long PLAYLIST_RETRY_AGE = 4 * 3_600_000L;
    private static final long PLAYLIST_AGE = 12 * 3_600_000L;
    private static final long PUBLIC_PLAYLIST_AGE = 2 * 3_600_000L;
    private static final long PUBLIC_PLAYLIST_RETRY_AGE = 15 * 60_000L;
    private static final long DISPLAY_REFRESH = 30_000L;
    private static final Locale RU = new Locale("ru", "RU");
    static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", RU);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEEE, d MMMM", RU);
    static final DateTimeFormatter UPDATED = DateTimeFormatter.ofPattern("d MMM, HH:mm", RU);
    static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("d MMM", RU);
    private static final String[] TAB_NAMES = {"Что посмотреть", "Сейчас", "Настройки"};
    private static final String[] TAB_ICONS = {"spark", "live", "sources"};
    private static final String[] THEME_KEYS = {"day", "night", "system"};
    private static final String[] THEME_NAMES = {"Дневная", "Ночная", "Как в системе"};
    private final ExecutorService updateWorker = Executors.newSingleThreadExecutor();
    private boolean checkedAppUpdate, appUpdateWorking, showDownloadWhenVisible;
    private AppUpdates.Download appDownload;
    private AlertDialog downloadDialog;
    private ProgressBar downloadBar;
    private TextView downloadStatus;
    private final Runnable refreshDownload = this::refreshAppDownload;
    private AppUpdates.Release deferredUpdate;
    private File pendingInstall;
    private static final int INSTALL_PERMISSION = 45;
    private final ExecutorService catalogWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService tmdbFileWorker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Posters posters, channelLogos;
    private static final long METADATA_REFRESH_DELAY = 900L;
    private static final long REMOTE_IDLE_DELAY = 600L;
    private final Runnable metadataRefresh = this::refreshMetadata;
    private final Runnable visibleArtwork = this::requestVisibleArtwork;
    private boolean metadataRefreshQueued;
    private boolean tmdbImporting;
    private static final int EXPORT_CONFIGURATION = 43, IMPORT_CONFIGURATION = 44;
    private boolean configurationWorking, pendingDiagnosticsPermission;
    private boolean checkingPublicPlaylist;
    private final int liveTabId = View.generateViewId();
    private long lastRemoteInput;
    private Airing.Entry openBroadcast;
    private Runnable refreshBroadcastRatings;
    private Runnable refreshGuideProgramme;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!playbackMenu() && guideRefreshDue()) startGuide(true);
            else if (catalog != null && showingGuide()) queueMetadataRefresh();
            handler.postDelayed(this, DISPLAY_REFRESH);
        }
    };

    private final Runnable airingTicker = new Runnable() {
        @Override public void run() {
            boolean changed = syncCatalog();
            if ((updateAiring() || changed) && showingGuide()) queueMetadataRefresh();
            else if (changed && visible) render(true);
            if (savedSource != null && PublicPlaylists.find(savedSource.address) != null) autoRefresh();
            handler.postDelayed(this, DISPLAY_REFRESH);
        }
    };

    private Store store;
    private FilmCatalog filmCatalog;
    private Store.Catalog catalog;
    private boolean startupPlaybackPending;
    private Store.Source savedSource;
    private Guide guide = new Guide();
    private List<Show> movies = new ArrayList<>(), series = new ArrayList<>();
    private long guideCheckedAt;
    private boolean guideWorking, guideRestoring, catalogWorking, restoringPlaylist, searching, visible, playlistMode, compactNav, television, remoteLayout, inlineWatchControls;
    private int tab, watchFilter, limit = PAGE_SIZE, gridColumns = 1;
    private Airing.Sort timeOrder, ratingSource;
    private Store.GuideRefresh guideRefresh;
    private Guide airingGuide;
    private Playlist airingPlaylist;
    private long nextAiringRefresh;
    private List<Airing.Entry> airingEntries = new ArrayList<>();
    private LiveBrowser liveBrowser;
    private Playlist groupedPlaylist;
    private List<Playlist.Entry> recentChannels = new ArrayList<>();
    private List<LiveBrowser.Group> liveGroups = new ArrayList<>();
    private String liveGroup, liveChannel;
    private boolean landscape, narrowContent, showLivePanes;
    private String query = "", sourceError = "";
    private LinearLayout shell, page, toolbar, content, scrollContent, guideHeader, nav;
    private ScrollView scroll;
    private RecyclerView guideList;
    private GridLayoutManager guideLayout;
    private GuideCards guideCards;
    private LiveCards liveCards;
    private final List<Runnable> pendingWatchDiffs = new ArrayList<>();
    private boolean watchRefreshPending;
    private List<GuideItem> guideItems;
    private LinearLayout watchResults;
    private boolean watchHeaderHasPlaylistVideos;
    private EditText searchField;
    private long nextProgressLog;

    private static final class Show {
        final String title;
        final Playlist.Entry lead;
        final List<Playlist.Entry> entries = new ArrayList<>();

        Show(Playlist.Entry lead) {
            this.lead = lead;
            this.title = lead.kind == Playlist.Kind.SERIES ? lead.seriesTitle : lead.title;
        }

        boolean matches(String filter) {
            for (Playlist.Entry entry : entries) if (entry.searchText.contains(filter)) return true;
            return false;
        }
    }

    private final Runnable onMetadataChanged = () -> {
        if (tab == WATCH && !playlistMode || refreshGuideProgramme != null || refreshBroadcastRatings != null) {
            queueMetadataRefresh();
        }
    };

    private final Runnable onGuideChanged = () -> {
        boolean changed = syncCatalog();
        if (changed) updateAiring();
        if (changed && visible) {
            if (showingGuide()) queueMetadataRefresh();
            else render(true);
        }
        if (visible && !playbackMenu() && guideRefreshDue()) startGuide(true);
    };

    boolean playbackMenu() { return false; }

    @Override public void onCreate(Bundle state) {
        store = new Store(this);
        Ui.applyTheme(this, store.theme(), playbackMenu());
        super.onCreate(state);
        Object retained = getLastNonConfigurationInstance();
        if (retained instanceof AppUpdates.Download) appDownload = (AppUpdates.Download) retained;
        if (state != null) {
            showDownloadWhenVisible = state.getBoolean("show_update_download");
            pendingDiagnosticsPermission = state.getBoolean("pending_diagnostics_permission");
            String name = state.getString("pending_update_apk", "");
            if (name.matches("Efir-[0-9.]+[.]apk")) pendingInstall = new File(new File(getCacheDir(), "updates"), name);
        }
        checkedAppUpdate = appDownload != null || pendingInstall != null;
        television = getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
        if (!playbackMenu()) {
            Diagnostics.log(this, "app_start", "version=" + appVersion() + " android_api=" + Build.VERSION.SDK_INT
                    + " device_dpi=" + getBaseContext().getResources().getDisplayMetrics().densityDpi
                    + " ui_dpi=" + getResources().getDisplayMetrics().densityDpi);
        }
        timeOrder = Airing.Sort.values()[Math.max(0, Math.min(2, store.airingTimeOrder()))];
        ratingSource = store.airingRatingSource() == Airing.Sort.KINOPOISK.ordinal() ? Airing.Sort.KINOPOISK : Airing.Sort.IMDB;
        guideRefresh = store.guideRefresh();
        posters = new Posters(this);
        channelLogos = Posters.channelLogos(this);
        filmCatalog = FilmCatalog.acquire(this, onMetadataChanged);
        store.addGuideListener(onGuideChanged);
        savedSource = store.source();
        startupPlaybackPending = state == null && !playbackMenu() && savedSource != null && store.playLastChannelOnLaunch();
        if (playbackMenu()) {
            tab = LIVE;
            if (savedSource != null && savedSource.id.equals(getIntent().getStringExtra("source_id"))) {
                liveGroup = getIntent().getStringExtra("channel_group");
                liveChannel = getIntent().getStringExtra("channel_key");
            }
        }
        if (state != null) {
            tab = state.getInt("tab");
            watchFilter = state.getInt("filter");
            searching = state.getBoolean("searching");
            query = state.getString("query", "");
            playlistMode = state.getBoolean("playlistMode");
            liveGroup = state.getString("liveGroup");
            liveChannel = state.getString("liveChannel");
        }
        FrameLayout root = new FrameLayout(this);
        if (!playbackMenu()) root.setBackgroundColor(color(this, BG));
        shell = row(this);
        shell.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        root.addView(shell, new FrameLayout.LayoutParams(MATCH, MATCH));
        page = column(this);
        toolbar = row(this);
        padding(toolbar, 20, 6, 20, 6);
        page.addView(toolbar, MATCH, dp(this, 60));
        scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        page.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        scrollContent = column(this);
        scroll.addView(scrollContent, new ScrollView.LayoutParams(MATCH, WRAP));
        content = scrollContent;
        guideHeader = column(this);
        guideList = new RecyclerView(this);
        guideList.setClipToPadding(false);
        guideList.setItemAnimator(null);
        guideLayout = new GridLayoutManager(this, 1);
        guideLayout.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            private int header() {
                return guideList.getAdapter() == liveCards && liveCards != null ? liveCards.headerPosition() : 0;
            }

            @Override public int getSpanSize(int position) { return position == header() ? gridColumns : 1; }
            @Override public int getSpanIndex(int position, int count) {
                int header = header();
                return position == header ? 0 : (position < header ? position : position - 1) % count;
            }
            @Override public int getSpanGroupIndex(int position, int count) {
                int header = header();
                return position <= header ? position / count : 1 + (position - 1) / count;
            }
        });
        guideList.setLayoutManager(guideLayout);
        guideCards = new GuideCards();
        liveCards = new LiveCards();
        guideList.setAdapter(guideCards);
        guideList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView list, int dx, int dy) {
                if (tab != WATCH || playlistMode) return;
                resumeWatchUpdates();
                if (dy == 0) return;
                handler.removeCallbacks(visibleArtwork);
                handler.postDelayed(visibleArtwork, 250);
            }

            @Override public void onScrollStateChanged(RecyclerView list, int state) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) resumeWatchUpdates();
            }
        });
        page.addView(guideList, new LinearLayout.LayoutParams(MATCH, 0, 1));
        liveBrowser = new LiveBrowser(this, channelLogos, this::selectLiveGroup,
                channel -> liveChannel = LiveBrowser.channelKey(channel),
                this::play, this::showGuideProgramme, () -> startGuide(true), playbackMenu());
        liveBrowser.setNavigationTarget(liveTabId);
        View browser = liveBrowser.view();
        browser.setVisibility(View.GONE);
        page.addView(browser, new LinearLayout.LayoutParams(MATCH, 0, 1));
        nav = column(this);
        nav.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        nav.setBackgroundColor(color(this, NAV));
        shell.addView(nav, dp(this, 56), MATCH);
        shell.addView(page, new LinearLayout.LayoutParams(0, MATCH, 1));
        arrange(getResources().getConfiguration());
        Diagnostics.log(this, "input_layout", "remote=" + remoteLayout + " leanback=" + television);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets edges = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int bottom = Math.max(edges.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom);
                view.setPadding(edges.left, edges.top, edges.right, bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        Ui.updateSystemBars(this);
        renderBar();
        renderNav();
        if (savedSource != null && !syncCatalog()) restoreCatalog(savedSource);
        handler.postDelayed(airingTicker, DISPLAY_REFRESH);
        render(false);
        if ((television || remoteLayout) && !searching) nav.post(() -> {
            if (playbackMenu() && liveBrowser.view().isShown()) {
                liveBrowser.focusCurrentChannel();
                return;
            }
            View active = nav.findViewWithTag("tab-" + tab);
            if (active != null) active.requestFocus();
        });
    }

    private String appVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException ignored) { return "unknown"; }
    }

    private void arrange(Configuration configuration) {
        Configuration device = getBaseContext().getResources().getConfiguration();
        int orientation = configuration.orientation == Configuration.ORIENTATION_UNDEFINED
                ? device.orientation : configuration.orientation;
        landscape = orientation == Configuration.ORIENTATION_LANDSCAPE;
        int width = layoutDp(device.screenWidthDp);
        int smallestWidth = layoutDp(device.smallestScreenWidthDp);
        remoteLayout = configuration.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH
                || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
        compactNav = remoteLayout || television || width < 600
                || smallestWidth > 0 && smallestWidth < 600;
        if (playbackMenu() && television && width >= 600) compactNav = false;
        int navWidth = compactNav ? 56 : 132;
        nav.setLayoutParams(new LinearLayout.LayoutParams(dp(this, navWidth), MATCH));
        int usableWidth = width - navWidth;
        narrowContent = usableWidth < 360;
        showLivePanes = remoteLayout || (landscape && usableWidth >= 450);
        gridColumns = usableWidth >= 1000 ? 3 : usableWidth >= 580 ? 2 : 1;
        inlineWatchControls = usableWidth >= 450;
        int horizontal = television ? 26 : narrowContent ? 12 : 20;
        int top = landscape || remoteLayout ? 8 : 15;
        toolbar.setLayoutParams(new LinearLayout.LayoutParams(MATCH, dp(this, landscape ? 52 : 60)));
        padding(toolbar, horizontal, landscape ? 3 : 6, horizontal, landscape ? 3 : 6);
        padding(scrollContent, horizontal, top, horizontal, 28);
        padding(guideHeader, 0, top, 0, 0);
        padding(guideList, horizontal - 5, 0, horizontal - 5, 28);
        guideLayout.setSpanCount(gridColumns);
    }

    private boolean showingGuide() { return tab == LIVE || tab == WATCH && !playlistMode; }

    private boolean guideLoading() { return guideWorking || guideRestoring; }

    private boolean guideRefreshDue() {
        return catalog != null && !catalog.playlist.channels.isEmpty() && !guideWorking && !guideRestoring
                && guideRefresh.due(guideCheckedAt, System.currentTimeMillis());
    }

    private void queueMetadataRefresh() {
        if (!visible || metadataRefreshQueued) return;
        metadataRefreshQueued = true;
        handler.postDelayed(metadataRefresh, METADATA_REFRESH_DELAY);
    }

    private boolean watchLayoutFrozen() {
        return tab == WATCH && !playlistMode && guideList.isShown()
                && (guideLayout.findFirstVisibleItemPosition() > 0
                || guideList.getScrollState() != RecyclerView.SCROLL_STATE_IDLE
                || SystemClock.uptimeMillis() - lastRemoteInput < REMOTE_IDLE_DELAY);
    }

    private void resumeWatchUpdates() {
        if (tab == WATCH && guideLayout.findFirstVisibleItemPosition() <= 0
                && (watchRefreshPending || !pendingWatchDiffs.isEmpty())) queueMetadataRefresh();
    }

    private void applyWatchDiffs() {
        List<Runnable> ready = new ArrayList<>(pendingWatchDiffs);
        pendingWatchDiffs.clear();
        ready.forEach(Runnable::run);
    }

    private void refreshMetadata() {
        metadataRefreshQueued = false;
        if (!visible) return;
        if (SystemClock.uptimeMillis() - lastRemoteInput < REMOTE_IDLE_DELAY
                || guideList.isShown() && guideList.getScrollState() != RecyclerView.SCROLL_STATE_IDLE) {
            queueMetadataRefresh();
            return;
        }
        if (!watchLayoutFrozen()) applyWatchDiffs();
        if (showingGuide()) render(true);
        if (refreshGuideProgramme != null) refreshGuideProgramme.run();
        if (refreshBroadcastRatings != null) refreshBroadcastRatings.run();
    }

    @Override protected void onResume() {
        super.onResume();
        visible = true;
        if (!playbackMenu() && !checkedAppUpdate) checkAppUpdate(false);
        guideRefresh = store.guideRefresh();
        boolean changed = syncCatalog();
        playLastChannelOnStartup(catalog);
        updateAiring();
        if (catalog != null) autoRefresh();
        if (!playbackMenu() && guideRefreshDue()) startGuide(true);
        else if (changed || showingGuide()) render(true);
        handler.postDelayed(ticker, DISPLAY_REFRESH);
        if (appDownload != null) {
            refreshAppDownload();
            if (showDownloadWhenVisible) showAppDownload();
        } else if (pendingInstall == null && deferredUpdate != null) {
            showDeferredAppUpdate();
        }
    }

    @Override protected void onPause() {
        visible = false;
        handler.removeCallbacks(refreshDownload);
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(metadataRefresh);
        handler.removeCallbacks(visibleArtwork);
        metadataRefreshQueued = false;
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", tab);
        state.putInt("filter", watchFilter);
        state.putBoolean("searching", searching);
        state.putString("query", query);
        state.putBoolean("playlistMode", playlistMode);
        state.putString("liveGroup", liveGroup);
        state.putString("liveChannel", liveChannel);
        state.putBoolean("show_update_download", showDownloadWhenVisible);
        state.putBoolean("pending_diagnostics_permission", pendingDiagnosticsPermission);
        if (pendingInstall != null) state.putString("pending_update_apk", pendingInstall.getName());
        super.onSaveInstanceState(state);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        arrange(configuration);
        watchResults = null;
        renderNav();
        render(true);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return appDownload;
    }

    @Override protected void onDestroy() {
        dismissAppDownload();
        if (appDownload != null && !isChangingConfigurations()) appDownload.cancel();
        store.removeGuideListener(onGuideChanged);
        handler.removeCallbacksAndMessages(null);
        catalogWorker.shutdownNow();
        updateWorker.shutdownNow();
        tmdbFileWorker.shutdownNow();
        posters.close();
        channelLogos.close();
        filmCatalog.release(onMetadataChanged);
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (searching) closeSearch();
        else if (playbackMenu()) finish();
        else if (tab != WATCH) selectTab(WATCH);
        else if (watchFilter != 0) setFilter(0);
        else if (playlistMode) setWatchMode(false);
        else super.onBackPressed();
    }

    private boolean syncCatalog() {
        if (catalogWorking) return restoringPlaylist && catalog != null && syncGuide(false);
        Store.Source active = store.source();
        Store.Catalog cached = store.cachedCatalog(active);
        if (active != null && cached == null) return false;
        boolean changed = cached != catalog;
        if (changed) {
            catalog = cached;
            savedSource = active;
            sourceError = "";
            if (cached != null) indexTitles(cached.playlist);
            else {
                movies.clear();
                series.clear();
            }
        }
        return syncGuide(changed) || changed;
    }

    private boolean syncGuide(boolean sourceChanged) {
        Store.SavedGuide saved = store.cachedGuide(catalog);
        boolean working = catalog != null && !catalog.playlist.channels.isEmpty()
                && (saved == null || store.guideUpdating(catalog));
        boolean changed = working != guideWorking;
        guideWorking = working;
        guideRestoring = saved != null && saved.restoring;
        if (saved != null && guide != saved.guide) {
            guide = saved.guide;
            guideCheckedAt = saved.checkedAt;
            return true;
        }
        if (sourceChanged && saved == null) {
            guide = new Guide();
            guideCheckedAt = 0;
        }
        return changed;
    }

    private void restoreCatalog(Store.Source source) {
        catalogWorking = true;
        restoringPlaylist = true;
        runCatalog(() -> store.readCatalog(source), true, false);
    }

    private void applyRestoredPlaylist(Store.Catalog loaded) {
        if (isDestroyed() || isFinishing() || loaded != store.cachedCatalog(store.source())) return;
        catalog = loaded;
        savedSource = loaded.source;
        indexTitles(loaded.playlist);
        syncGuide(true);
        playLastChannelOnStartup(loaded);
        updateAiring();
        render(true);
    }

    private interface LoadCatalog { Store.Catalog load() throws IOException; }

    private void runCatalog(LoadCatalog operation, boolean restore, boolean refresh) {
        runCatalog(operation, restore, refresh, false);
    }

    private void runCatalog(LoadCatalog operation, boolean restore, boolean refresh, boolean silent) {
        catalogWorker.execute(() -> {
            try {
                Store.Catalog loaded = operation.load();
                if (restore) {
                    store.restoreStartupGuide(loaded);
                    runOnUiThread(() -> applyRestoredPlaylist(loaded));
                }
                store.readGuide(loaded);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    catalogWorking = false;
                    restoringPlaylist = false;
                    Store.Source active = store.source();
                    if (active == null || !active.file.equals(loaded.source.file)) {
                        syncCatalog();
                        updateAiring();
                        render(true);
                        return;
                    }
                    boolean same = savedSource != null && savedSource.id.equals(loaded.source.id);
                    boolean catalogChanged = syncCatalog();
                    if (silent && !catalogChanged) {
                        if (visible && tab == SOURCES) render(true);
                        return;
                    }
                    Diagnostics.log(this, "playlist_ready", "channels=" + loaded.playlist.channels.size() + " restored=" + restore);
                    if (restore) playLastChannelOnStartup(loaded);
                    updateAiring();
                    render(refresh || restore);
                    if ((!restore && !same) || (!playbackMenu() && guideRefreshDue())) startGuide(true);
                    if (restore && visible) autoRefresh();
                });
            } catch (IOException | SecurityException error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    catalogWorking = false;
                    restoringPlaylist = false;
                    if (silent) {
                        Diagnostics.log(this, "playlist_refresh_error", "error=" + error.getClass().getSimpleName());
                        if (visible && tab == SOURCES) render(true);
                        return;
                    }
                    sourceError = describe(error);
                    render(true);
                    Toast.makeText(this, sourceError, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void indexTitles(Playlist playlist) {
        movies = new ArrayList<>();
        for (Playlist.Entry item : playlist.movies) {
            Show film = new Show(item);
            film.entries.add(item);
            movies.add(film);
        }
        Map<String, Show> titles = new LinkedHashMap<>();
        for (Playlist.Entry item : playlist.series) {
            titles.computeIfAbsent(Playlist.searchKey(item.seriesTitle), unused -> new Show(item)).entries.add(item);
        }
        series = new ArrayList<>(titles.values());
        for (Show show : series) {
            show.entries.sort(Comparator.comparingInt((Playlist.Entry item) -> item.season).thenComparingInt(item -> item.episode));
        }
    }

    private void autoRefresh() {
        Store.Source source = savedSource;
        if (playbackMenu() || source == null || !source.isRemote() || catalogWorking || checkingPublicPlaylist
                || configurationWorking) return;
        boolean publicPlaylist = PublicPlaylists.find(source.address) != null;
        long age = publicPlaylist ? PUBLIC_PLAYLIST_AGE : PLAYLIST_AGE;
        long retry = publicPlaylist ? PUBLIC_PLAYLIST_RETRY_AGE : PLAYLIST_RETRY_AGE;
        long now = System.currentTimeMillis();
        if (now - store.lastPlaylistRefresh(source) < age || !store.beginAutomaticPlaylistRefresh(source, now, retry)) return;
        Diagnostics.log(this, "playlist_refresh_start", "automatic=true public=" + publicPlaylist);
        if (publicPlaylist) {
            catalogWorking = true;
            runCatalog(() -> store.fetch(source.address, source), false, true, true);
        } else {
            fetchPlaylist(source.address, true);
        }
    }

    private void fetchPlaylist(String address, boolean refresh) {
        fetchPlaylist(address, refresh, null);
    }

    private void fetchPlaylist(String address, boolean refresh, String personalName) {
        if (catalogWorking || configurationWorking) return;
        Store.Source previous = store.source();
        catalogWorking = true;
        sourceError = "";
        render(true);
        runCatalog(() -> {
            if (personalName != null) store.savePersonalPlaylist(address, personalName);
            return store.fetch(address, previous);
        }, false, refresh);
    }

    private void startGuide(boolean keepCached) {
        if (catalog == null || catalog.playlist.channels.isEmpty()) return;
        store.updateGuide(catalog, keepCached);
    }

    private void selectTab(int next) {
        startupPlaybackPending = false;
        if (next == tab && !searching) {
            if (playbackMenu() && tab == LIVE && liveBrowser.view().isShown()) liveBrowser.focusCurrentChannel();
            return;
        }
        hideKeyboard();
        boolean restoreNavFocus = nav.hasFocus() && !nav.isInTouchMode();
        tab = next;
        searching = false;
        query = "";
        limit = PAGE_SIZE;
        renderBar();
        renderNav();
        render(false);
        if (restoreNavFocus) {
            View active = nav.findViewWithTag("tab-" + tab);
            if (active != null) active.requestFocus();
        }
    }

    private void setFilter(int next) {
        watchFilter = next;
        limit = PAGE_SIZE;
        render(false);
    }

    private void renderBar() {
        toolbar.removeAllViews();
        searchField = null;
        if (searching && tab != SOURCES) {
            toolbar.addView(iconButton("back", "Закрыть поиск", this::closeSearch), dp(this, 44), dp(this, 44));
            gap(toolbar, 8);
            searchField = field(this, tab == LIVE ? "Поиск канала или передачи" : "Поиск фильма или сериала");
            searchField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            searchField.setText(query);
            searchField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            searchField.setOnEditorActionListener((view, action, event) -> {
                if (action == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(); return true; }
                return false;
            });
            searchField.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                    query = value.toString();
                    limit = PAGE_SIZE;
                    render(false);
                }
                @Override public void afterTextChanged(Editable value) { }
            });
            toolbar.addView(searchField, new LinearLayout.LayoutParams(0, dp(this, 44), 1));
            return;
        }
        if (playbackMenu()) {
            toolbar.addView(iconButton("back", "Вернуться к видео", this::finish), dp(this, 44), dp(this, 44));
        } else {
            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.ic_launcher);
            logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            toolbar.addView(logo, dp(this, 37), dp(this, 37));
        }
        gap(toolbar, 8);
        TextView wordmark = text(this, playbackMenu() ? TAB_NAMES[tab] : "Эфир", 23, WHITE, 700);
        toolbar.addView(wordmark, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (tab != SOURCES) {
            toolbar.addView(iconButton("search", "Поиск", this::openSearch), dp(this, 46), dp(this, 46));
            gap(toolbar, 8);
        }
        toolbar.addView(iconButton("theme", "Оформление", this::showThemes), dp(this, 46), dp(this, 46));
    }

    private void renderNav() {
        boolean restoreFocus = nav.hasFocus() && !nav.isInTouchMode();
        nav.removeAllViews();
        applyPanelOpacity(nav);
        int inset = compactNav && !remoteLayout ? 4 : 8;
        padding(nav, inset, 16, inset, 6);
        for (int i = 0; i < TAB_NAMES.length; i++) {
            int section = i;
            if (i > 0) gap(nav, 8);
            View button = sectionButton(this, section, tab, compactNav, !remoteLayout, () -> selectTab(section));
            if (section == LIVE) button.setId(liveTabId);
            applyPanelOpacity(button);
            nav.addView(button, MATCH, dp(this, compactNav ? 48 : 66));
            if (i == tab && restoreFocus) button.requestFocus();
        }
    }

    private static View sectionButton(Context context, int section, int activeSection, boolean compact, boolean tooltip, Runnable action) {
        LinearLayout button = column(context);
        button.setGravity(Gravity.CENTER);
        boolean selected = section == activeSection;
        int tint = selected ? MINT : SECONDARY;
        button.addView(new Ui.Icon(context, TAB_ICONS[section], tint, 21), dp(context, 25), dp(context, 24));
        if (compact) {
            button.setContentDescription(TAB_NAMES[section]);
            if (tooltip) button.setTooltipText(TAB_NAMES[section]);
        } else {
            gap(button, 4);
            button.addView(text(context, TAB_NAMES[section], 13, tint, 500), WRAP, WRAP);
        }
        click(button, selected ? MINT_PANEL : NAV, 17, 0, action);
        button.setSelected(selected);
        button.setTag("tab-" + section);
        return button;
    }

    private void openSearch() {
        startupPlaybackPending = false;
        searching = true;
        renderBar();
        render(false);
        searchField.requestFocus();
        searchField.post(() -> getSystemService(InputMethodManager.class).showSoftInput(searchField, InputMethodManager.SHOW_IMPLICIT));
    }

    private void closeSearch() {
        hideKeyboard();
        searching = false;
        query = "";
        limit = PAGE_SIZE;
        renderBar();
        render(false);
    }

    private void hideKeyboard() {
        if (searchField != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
    }

    private void applyPanelOpacity(View view) {
        if (playbackMenu()) view.getBackground().mutate().setAlpha(Math.round(255 * (100 - store.playbackTransparency()) / 100f));
    }

    private void render(boolean preservePosition) {
        if (preservePosition && watchLayoutFrozen()) {
            watchRefreshPending = true;
            return;
        }
        watchRefreshPending = false;
        if (!preservePosition) {
            // Invalidate diffs for the previous filter/category before applying the new view.
            guideCards.submitList(null);
            applyWatchDiffs();
        }
        if (playbackMenu()) liveBrowser.setPanelTransparency(store.playbackTransparency());
        boolean browser = showLivePanes && tab == LIVE && catalog != null && !catalog.playlist.channels.isEmpty();
        boolean cards = !browser && catalog != null && showingGuide();
        guideList.setVerticalScrollBarEnabled(tab != LIVE || !landscape);
        liveBrowser.view().setVisibility(browser ? View.VISIBLE : View.GONE);
        guideList.setVisibility(cards ? View.VISIBLE : View.GONE);
        scroll.setVisibility(browser || cards ? View.GONE : View.VISIBLE);
        if (browser) {
            renderLiveBrowser();
            return;
        }
        int position = preservePosition ? scroll.getScrollY() : 0;
        content = cards ? guideHeader : scrollContent;
        View previous = content.findFocus();
        Object focusTag = previous != null && !previous.isInTouchMode() ? previous.getTag() : null;
        boolean keepWatchControls = preservePosition && television && cards && tab == WATCH
                && watchResults != null && watchResults.getParent() == guideHeader
                && watchHeaderHasPlaylistVideos == (!movies.isEmpty() || !series.isEmpty());
        if (!keepWatchControls) content.removeAllViews();
        boolean changedAdapter = false;
        if (cards) {
            RecyclerView.Adapter<?> adapter = tab == LIVE ? liveCards : guideCards;
            changedAdapter = guideList.getAdapter() != adapter;
            if (changedAdapter) guideList.setAdapter(adapter);
            guideItems = new ArrayList<>();
            guideItems.add(GuideItem.HEADER);
        }
        switch (tab) {
            case WATCH: renderWatch(preservePosition, keepWatchControls); break;
            case LIVE: renderLive(); break;
            default: renderSources();
        }
        if (cards) {
            if (tab == LIVE) {
                int previousHeader = liveCards.headerPosition();
                liveCards.replace(guideItems, landscape);
                if (!preservePosition || changedAdapter || previousHeader != liveCards.headerPosition()) {
                    guideLayout.scrollToPositionWithOffset(liveCards.headerPosition(), 0);
                }
            } else {
                guideCards.submitList(guideItems, preservePosition ? null : () -> guideList.scrollToPosition(0));
            }
            guideItems = null;
        }
        LinearLayout rendered = content;
        rendered.post(() -> {
            if (content != rendered) return;
            if (!cards) scroll.scrollTo(0, position);
            if (focusTag == null) return;
            View next = rendered.findViewWithTag(focusTag);
            if (next != null) {
                if (!next.isFocused()) next.requestFocus();
            } else if (getCurrentFocus() == null) {
                View activeTab = nav.findViewWithTag("tab-" + tab);
                if (activeTab != null) activeTab.requestFocus();
            }
        });
    }

    private void title(String name, String description) {
        boolean compact = narrowContent || landscape || remoteLayout;
        content.addView(text(this, name, compact ? 28 : 32, WHITE, 700), MATCH, WRAP);
        if (!description.isEmpty()) {
            gap(content, compact ? 5 : 7);
            content.addView(text(this, description, 14, SECONDARY, 400), MATCH, WRAP);
        }
        gap(content, compact ? 12 : 21);
    }

    private void renderWatch(boolean preservePosition, boolean keepControls) {
        if (keepControls) {
            renderWatchResults(preservePosition);
            return;
        }
        watchResults = null;
        String description = playlistMode ? "Фильмы и сериалы из плейлиста" : "Фильмы и сериалы, которые сейчас идут по каналам";
        if (inlineWatchControls && !playlistMode) description = timeOrder.label + " · " + ratingName(ratingSource);
        title("Что посмотреть", description);
        if (catalog == null) {
            if (catalogWorking) empty("sources", "Загружаем плейлист", "Скоро здесь появится телепрограмма.", null, null);
            else hero(null);
            return;
        }
        boolean hasPlaylistVideos = !movies.isEmpty() || !series.isEmpty();
        if (inlineWatchControls) {
            LinearLayout controls = row(this);
            addWatchFilters(controls, 42);
            if (!playlistMode) {
                gap(controls, 8);
                controls.addView(sortIcon(false), dp(this, 42), dp(this, 42));
                gap(controls, 5);
                controls.addView(sortIcon(true), dp(this, 42), dp(this, 42));
            }
            if (hasPlaylistVideos) {
                gap(controls, 8);
                View mode = filterChip(playlistMode ? "В эфире" : "Из M3U", false, () -> setWatchMode(!playlistMode));
                controls.addView(mode, dp(this, 88), dp(this, 42));
            }
            content.addView(controls, MATCH, WRAP);
            gap(content, 12);
        } else {
            if (hasPlaylistVideos) renderWatchModes();
            LinearLayout filters = row(this);
            addWatchFilters(filters, 44);
            content.addView(filters, MATCH, WRAP);
            gap(content, 13);
        }
        if (!inlineWatchControls && !playlistMode) {
            LinearLayout sorting = row(this);
            sorting.addView(sortButton(false), new LinearLayout.LayoutParams(0, dp(this, 50), 1));
            gap(sorting, 8);
            sorting.addView(sortButton(true), new LinearLayout.LayoutParams(0, dp(this, 50), 1));
            content.addView(sorting, MATCH, WRAP);
            gap(content, 12);
        }
        if (playlistMode) {
            renderWatchItems(Playlist.searchKey(query));
        } else if (television) {
            watchHeaderHasPlaylistVideos = hasPlaylistVideos;
            watchResults = column(this);
            content.addView(watchResults, MATCH, WRAP);
            renderWatchResults(preservePosition);
        } else {
            renderAiring(Playlist.searchKey(query), preservePosition);
        }
    }

    private void renderWatchResults(boolean preservePosition) {
        LinearLayout header = content;
        content = watchResults;
        content.removeAllViews();
        renderAiring(Playlist.searchKey(query), preservePosition);
        content = header;
    }

    private void renderWatchModes() {
        LinearLayout modes = row(this);
        modes.addView(filterChip("В эфире", !playlistMode, () -> setWatchMode(false)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1));
        gap(modes, 8);
        modes.addView(filterChip("Из M3U", playlistMode, () -> setWatchMode(true)),
                new LinearLayout.LayoutParams(0, dp(this, 44), 1));
        content.addView(modes, MATCH, WRAP);
        gap(content, 10);
    }

    private void setWatchMode(boolean playlist) {
        if (playlistMode == playlist) return;
        playlistMode = playlist;
        watchFilter = 0;
        limit = PAGE_SIZE;
        render(false);
    }

    private TextView filterChip(String label, boolean selected, Runnable action) {
        TextView filter = text(this, label, 14, selected ? MINT : SECONDARY, 500);
        filter.setGravity(Gravity.CENTER);
        click(filter, selected ? MINT_PANEL : PANEL, 14, selected ? 0xff2c5d53 : BORDER, action);
        filter.setSelected(selected);
        filter.setTag("filter-" + label);
        return filter;
    }

    private void addWatchFilters(LinearLayout filters, int height) {
        String[] tabs = {playlistMode ? "Подборка" : "Все", "Фильмы", "Сериалы"};
        for (int i = 0; i < tabs.length; i++) {
            int index = i;
            if (i > 0) gap(filters, 7);
            filters.addView(filterChip(tabs[i], i == watchFilter, () -> setFilter(index)),
                    new LinearLayout.LayoutParams(0, dp(this, height), 1));
        }
    }

    private boolean updateAiring() {
        long now = System.currentTimeMillis();
        Playlist playlist = catalog == null ? null : catalog.playlist;
        if (guide == airingGuide && playlist == airingPlaylist && (playlist == null || now < nextAiringRefresh)) return false;
        Guide.AiringSnapshot next = guide.airing(playlist == null ? java.util.Collections.emptyList() : playlist.channels, now);
        boolean changed = !sameAiring(airingEntries, next.entries);
        airingEntries = next.entries;
        airingGuide = guide;
        airingPlaylist = playlist;
        nextAiringRefresh = next.nextChange;
        if (changed && !guideRestoring) filmCatalog.setAiring(airingEntries);
        return changed;
    }

    private static boolean sameAiring(List<Airing.Entry> previous, List<Airing.Entry> next) {
        if (previous.size() != next.size()) return false;
        for (int i = 0; i < next.size(); i++) {
            Airing.Entry a = previous.get(i), b = next.get(i);
            if (a.channel != b.channel || a.programme != b.programme || !a.info.lookupKey().equals(b.info.lookupKey())) return false;
        }
        return true;
    }

    private void renderAiring(String term, boolean preservePosition) {
        long now = System.currentTimeMillis();
        List<Airing.Entry> matches = new ArrayList<>();
        Airing.Entry details = null;
        for (Airing.Entry entry : airingEntries) {
            if (watchFilter == 1 && entry.info.kind != Airing.Kind.FILM) continue;
            if (watchFilter == 2 && entry.info.kind != Airing.Kind.SERIES) continue;
            if (!term.isEmpty() && !Playlist.searchKey(entry.info.name + " " + entry.channel.title).contains(term)) continue;
            Airing.Entry enriched = entry.withInfo(filmCatalog.enrich(entry));
            matches.add(enriched);
            if (openBroadcast != null && openBroadcast.channel == entry.channel
                    && openBroadcast.programme.start == entry.programme.start) details = enriched;
        }
        matches.sort(Airing.order(timeOrder, ratingSource, now));
        if (matches.isEmpty()) {
            if (guideLoading() && airingEntries.isEmpty()) {
                empty("guide", "Загружаем программу передач", "Подборка появится, когда найдём расписание каналов.", null, null);
            } else if (catalog.playlist.channels.isEmpty()) {
                empty("live", "В плейлисте нет телеканалов", "Фильмы и сериалы из подписки доступны во вкладке «Из M3U».",
                        movies.isEmpty() && series.isEmpty() ? null : "Открыть видео из M3U", () -> setWatchMode(true));
            } else if (guide.schedules.isEmpty()) {
                empty("guide", guideCheckedAt == 0 ? "Телепрограмма ещё не проверялась" : "Расписание у проверенных источников не найдено",
                        "Подключите XMLTV или обновите поиск программы передач.",
                        "Открыть настройки", () -> selectTab(SOURCES));
            } else {
                empty("movie", "Ничего не найдено", term.isEmpty() ? "В доступной программе сейчас нет передач этого типа."
                        : "Попробуйте другое название фильма, сериала или канала.", null, null);
            }
            return;
        }
        int first = preservePosition ? Math.max(0, guideLayout.findFirstVisibleItemPosition() - 1) : 0;
        first = Math.min(first, matches.size() - 1);
        int last = preservePosition ? guideLayout.findLastVisibleItemPosition() + 2 * gridColumns : 0;
        last = Math.min(matches.size(), Math.max(first + 8, last));
        List<Airing.Entry> visibleEntries = new ArrayList<>(matches.subList(first, last));
        if (details != null && !visibleEntries.contains(details)) visibleEntries.add(0, details);
        if (!guideRestoring) filmCatalog.requestArtwork(visibleEntries);
        int scored = 0, active = 0, queued = 0, retry = 0;
        long next = 0;
        for (Airing.Entry entry : matches) {
            RatingState state = filmCatalog.ratingState(entry, ratingSource, now);
            switch (state) {
                case SCORED: scored++; break;
                case ACTIVE: active++; break;
                case QUEUED: queued++; break;
                case RETRY:
                case UNAVAILABLE:
                    retry++;
                    long attempt = filmCatalog.nextRatingAttempt(entry, ratingSource, now);
                    if (attempt > 0 && (next == 0 || attempt < next)) next = attempt;
                    break;
                default: break;
            }
            guideItems.add(new GuideItem(entry.channel, entry.programme, entry, ratingSource, state, now, guide.logo(entry.channel), ""));
        }
        if (now >= nextProgressLog) {
            nextProgressLog = now + 5_000L;
            Diagnostics.log(this, "watch_progress", "source=" + ratingSource + " total=" + matches.size() + " scored=" + scored
                    + " active=" + active + " queued=" + queued + " retry=" + retry
                    + " batch_wait_s=" + (next == 0 ? 0 : (next - now + 999) / 1000));
        }
        int missing = matches.size() - scored - active - queued - retry;
        String status = ratingName(ratingSource) + " · с оценкой " + scored + " из " + matches.size() + " передач";
        if (missing > 0) status += " · оценка не найдена " + missing;
        if (active > 0) status += " · проверяем " + active;
        if (queued > 0) status += " · в очереди " + queued;
        if (retry > 0) status += " · повторим " + retry;
        content.addView(text(this, "Интервалы по " + Airing.TIME_INTERVAL_MINUTES + " мин · внутри по рейтингу", 12, SECONDARY, 500), MATCH, WRAP);
        gap(content, 4);
        content.addView(text(this, status, 12, SECONDARY, 500), MATCH, WRAP);
        if (next > 0) {
            gap(content, 4);
            content.addView(text(this, "Следующая попытка поиска около " + format(CLOCK, next), 12, SECONDARY, 500), MATCH, WRAP);
        }
        gap(content, 8);
    }

    private void requestVisibleArtwork() {
        if (!visible || guideRestoring || tab != WATCH || playlistMode || !guideList.isShown()) return;
        if (guideList.getScrollState() != RecyclerView.SCROLL_STATE_IDLE
                || SystemClock.uptimeMillis() - lastRemoteInput < REMOTE_IDLE_DELAY) {
            handler.postDelayed(visibleArtwork, REMOTE_IDLE_DELAY);
            return;
        }
        List<GuideItem> items = guideCards.getCurrentList();
        int first = Math.max(1, guideLayout.findFirstVisibleItemPosition());
        int last = Math.min(items.size() - 1, guideLayout.findLastVisibleItemPosition() + 2 * gridColumns);
        List<Airing.Entry> entries = new ArrayList<>();
        for (int i = first; i <= last; i++) {
            Airing.Entry entry = items.get(i).broadcast;
            if (entry != null) entries.add(entry);
        }
        if (!entries.isEmpty()) filmCatalog.requestArtwork(entries);
    }

    private static final class GuideItem {
        static final GuideItem HEADER = new GuideItem(null, null, null, null, RatingState.MISSING, 0, "", "");
        final Playlist.Entry channel;
        final Guide.Programme programme;
        final Airing.Entry broadcast;
        final Airing.Sort source;
        final RatingState ratingState;
        final long now;
        final String channelLogo, scheduleStatus;

        GuideItem(Playlist.Entry channel, Guide.Programme programme, Airing.Entry broadcast,
                  Airing.Sort source, RatingState ratingState, long now, String channelLogo, String scheduleStatus) {
            this.channel = channel;
            this.programme = programme;
            this.broadcast = broadcast;
            this.source = source;
            this.ratingState = ratingState;
            this.now = now;
            this.channelLogo = channelLogo;
            this.scheduleStatus = scheduleStatus;
        }
    }

    private static final DiffUtil.ItemCallback<GuideItem> GUIDE_DIFF = new DiffUtil.ItemCallback<GuideItem>() {
        @Override public boolean areItemsTheSame(GuideItem previous, GuideItem next) {
            if (previous == GuideItem.HEADER || next == GuideItem.HEADER) return previous == next;
            if (previous.channel != next.channel) return false;
            if (previous.broadcast == null || next.broadcast == null) return previous.broadcast == next.broadcast;
            return previous.programme.start == next.programme.start;
        }

        @Override public boolean areContentsTheSame(GuideItem previous, GuideItem next) {
            if (previous.programme != next.programme || !previous.channelLogo.equals(next.channelLogo)
                    || !previous.scheduleStatus.equals(next.scheduleStatus)) return false;
            if (next.programme != null && previous.now / 60_000L != next.now / 60_000L) return false;
            if (next.broadcast == null) return true;
            if (previous.source != next.source || previous.ratingState != next.ratingState) return false;
            Airing.Info a = previous.broadcast.info, b = next.broadcast.info;
            return a.imdb == b.imdb && a.kp == b.kp && a.kind.equals(b.kind) && a.year == b.year
                    && a.name.equals(b.name) && a.description.equals(b.description) && a.poster.equals(b.poster)
                    && a.source.equals(b.source);
        }
    };

    private final class GuideCards extends ListAdapter<GuideItem, RecyclerView.ViewHolder> {
        GuideCards() { super(watchDifferConfig()); }

        @Override public int getItemViewType(int position) {
            GuideItem item = getItem(position);
            return item == GuideItem.HEADER ? 0 : item.broadcast == null ? 1 : 2;
        }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
            if (type == 2) return new BroadcastCard(guideCard(18));
            return createLiveHolder(type);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (holder instanceof BroadcastCard) ((BroadcastCard) holder).bind(getItem(position));
            else bindGuideHeader(holder);
        }
    }

    @android.annotation.SuppressLint("RestrictedApi")
    private AsyncDifferConfig<GuideItem> watchDifferConfig() {
        return new AsyncDifferConfig.Builder<>(GUIDE_DIFF).setMainThreadExecutor(update -> handler.post(() -> {
            if (watchLayoutFrozen()) pendingWatchDiffs.add(update);
            else update.run();
        })).build();
    }

    private final class LiveCards extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private List<GuideItem> items = java.util.Collections.emptyList();

        private boolean circular;

        LiveCards() { setHasStableIds(true); }

        void replace(List<GuideItem> next, boolean circular) {
            items = next;
            this.circular = circular && next.size() > 2;
            notifyDataSetChanged();
        }

        @Override public int getItemCount() { return circular ? Integer.MAX_VALUE : items.size(); }
        int headerPosition() { return circular ? 1_000_002 : 0; }

        @Override public long getItemId(int position) {
            return position == headerPosition() ? Long.MIN_VALUE : position;
        }
        @Override public int getItemViewType(int position) { return position == headerPosition() ? 0 : 1; }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
            return createLiveHolder(type);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            int header = headerPosition();
            if (position == header) bindGuideHeader(holder);
            else {
                int offset = position < header ? position - header : position - header - 1;
                ((ChannelCard) holder).bind(items.get(1 + Math.floorMod(offset, items.size() - 1)));
            }
        }
    }

    private RecyclerView.ViewHolder createLiveHolder(int type) {
        if (type == 1) return new ChannelCard(guideCard(16));
        FrameLayout frame = new FrameLayout(this);
        RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(MATCH, WRAP);
        int inset = dp(this, 5);
        params.setMargins(inset, 0, inset, 0);
        frame.setLayoutParams(params);
        return new RecyclerView.ViewHolder(frame) {};
    }

    private void bindGuideHeader(RecyclerView.ViewHolder holder) {
        FrameLayout frame = (FrameLayout) holder.itemView;
        if (guideHeader.getParent() == frame) return;
        if (guideHeader.getParent() instanceof ViewGroup) ((ViewGroup) guideHeader.getParent()).removeView(guideHeader);
        frame.addView(guideHeader, MATCH, WRAP);
    }

    private LinearLayout guideCard(int radius) {
        LinearLayout card = row(this);
        card.setBackground(background(this, PANEL, radius, BORDER));
        applyPanelOpacity(card);
        RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(MATCH, WRAP);
        params.setMargins(dp(this, 5), 0, dp(this, 5), dp(this, 10));
        card.setLayoutParams(params);
        return card;
    }

    private final class BroadcastCard extends RecyclerView.ViewHolder {
        private final LinearLayout summary;
        private final CardCover cover = new CardCover();
        private final TextView kind, title, channel, time, ratings, description;
        private final View play;
        private final ChannelLogo logo;
        private Airing.Entry entry;

        BroadcastCard(LinearLayout card) {
            super(card);
            summary = row(MainActivity.this);
            click(summary, Color.TRANSPARENT, 18, 0, () -> {
                if (television) MainActivity.this.play(entry.channel);
                else showBroadcast(entry);
            });
            playOnRemoteConfirm(summary, () -> MainActivity.this.play(entry.channel));
            padding(summary, 10, 10, 5, 10);
            summary.addView(cover.frame, dp(MainActivity.this, 82), dp(MainActivity.this, 82 * 1.47f));
            gap(summary, 12);
            LinearLayout body = column(MainActivity.this);
            kind = text(MainActivity.this, "", 10, MINT, 700);
            kind.setLetterSpacing(.08f);
            body.addView(kind, MATCH, WRAP);
            gap(body, 5);
            title = limited("", 16, WHITE, 700, 2);
            body.addView(title, MATCH, WRAP);
            gap(body, 5);
            LinearLayout station = row(MainActivity.this);
            station.setGravity(Gravity.CENTER_VERTICAL);
            logo = new ChannelLogo(MainActivity.this, channelLogos, 10);
            station.addView(logo, dp(MainActivity.this, 26), dp(MainActivity.this, 26));
            gap(station, 7);
            channel = limited("", 12, SECONDARY, 500, 2);
            station.addView(channel, new LinearLayout.LayoutParams(0, WRAP, 1));
            body.addView(station, MATCH, WRAP);
            gap(body, 5);
            time = limited("", 11, MUTED, 500, 2);
            body.addView(time, MATCH, WRAP);
            gap(body, 5);
            ratings = limited("", 12, SECONDARY, 500, 2);
            body.addView(ratings, MATCH, WRAP);
            description = limited("", 12, SECONDARY, 400, 2);
            LinearLayout.LayoutParams descriptionParams = new LinearLayout.LayoutParams(MATCH, WRAP);
            descriptionParams.topMargin = dp(MainActivity.this, 6);
            body.addView(description, descriptionParams);
            summary.addView(body, new LinearLayout.LayoutParams(0, WRAP, 1));
            card.addView(summary, new LinearLayout.LayoutParams(0, WRAP, 1));
            play = television ? null : iconButton("play", "", () -> MainActivity.this.play(entry.channel));
            if (play != null) {
                LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(dp(MainActivity.this, 46), dp(MainActivity.this, 46));
                actionParams.setMargins(0, 0, dp(MainActivity.this, 8), 0);
                card.addView(play, actionParams);
            }
        }

        void bind(GuideItem item) {
            entry = item.broadcast;
            Airing.Info info = entry.info;
            summary.setTag("broadcast-" + entry.rowKey());
            summary.setContentDescription(info.name + ". " + entry.channel.title);
            if (play != null) {
                play.setTag("broadcast-play-" + entry.rowKey());
                play.setContentDescription("Смотреть эфир. " + entry.channel.title + ". " + info.name);
            }
            int coverWidth = gridColumns > 1 || narrowContent ? 70 : 82;
            ViewGroup.LayoutParams coverParams = cover.frame.getLayoutParams();
            if (coverParams.width != dp(MainActivity.this, coverWidth)) {
                coverParams.width = dp(MainActivity.this, coverWidth);
                coverParams.height = dp(MainActivity.this, coverWidth * 1.47f);
                cover.frame.setLayoutParams(coverParams);
            }
            cover.bind(entry);
            kind.setText(info.kind == Airing.Kind.SERIES ? "СЕРИАЛ" : "ФИЛЬМ");
            title.setText(info.name);
            channel.setText(getString(R.string.channel_and_time, entry.channel.title, programmeTime(entry.programme)));
            logo.bind(entry.channel.title, item.channelLogo, entry.channel.logo);
            time.setText(airTime(entry.programme, item.now));
            boolean rated = item.source.score(info) > 0;
            ratings.setText(cardRatings(entry, item.source, item.ratingState));
            ratings.setTextColor(color(MainActivity.this, rated ? MINT : SECONDARY));
            description.setText(info.description);
            description.setVisibility(info.description.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private final class CardCover {
        final FrameLayout frame = new FrameLayout(MainActivity.this);
        final ImageView poster = picture(MainActivity.this, "", ImageView.ScaleType.CENTER_CROP);
        private Ui.Artwork placeholder;
        private Airing.Kind kind;

        CardCover() {
            frame.setBackground(background(MainActivity.this, PANEL, 10, BORDER));
            frame.setClipToOutline(true);
            frame.addView(poster, MATCH, MATCH);
        }

        void bind(Airing.Entry entry) {
            Airing.Info info = entry.info;
            if (kind != info.kind) {
                if (placeholder != null) frame.removeView(placeholder);
                kind = info.kind;
                boolean series = kind == Airing.Kind.SERIES;
                placeholder = new Ui.Artwork(MainActivity.this, false, series ? Playlist.Kind.SERIES : Playlist.Kind.MOVIE,
                        series ? 0xffaeb9fc : MINT);
                frame.addView(placeholder, 0, new FrameLayout.LayoutParams(MATCH, MATCH));
            }
            posters.load(info.poster, poster, () -> filmCatalog.posterFailed(entry.original, info.poster));
        }
    }

    private FrameLayout cover(Airing.Entry entry) {
        CardCover cover = new CardCover();
        cover.bind(entry);
        return cover.frame;
    }

    private TextView limited(String value, int size, int tint, int weight, int lines) {
        TextView label = text(this, value, size, tint, weight);
        label.setMaxLines(lines);
        label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }

    private void showBroadcast(Airing.Entry entry) {
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        Airing.Info info = entry.info;
        ScrollView scrollDescription = new ScrollView(ui);
        LinearLayout details = column(ui);
        padding(details, 22, 8, 22, 12);
        LinearLayout heading = row(ui);
        heading.setGravity(Gravity.TOP);
        heading.addView(cover(entry), dp(ui, 86), dp(ui, 126));
        gap(heading, 14);
        LinearLayout labels = column(ui);
        String kind = info.kind == Airing.Kind.SERIES ? "Сериал" : "Фильм";
        labels.addView(text(ui, info.year > 0 ? kind + " · " + info.year : kind, 15, WHITE, 700), MATCH, WRAP);
        gap(labels, 7);
        labels.addView(ChannelLogo.heading(ui, channelLogos, entry.channel.title, guide.logo(entry.channel), entry.channel.logo), MATCH, WRAP);
        labels.addView(text(ui, programmeTime(entry.programme), 14, SECONDARY, 500), MATCH, WRAP);
        gap(labels, 7);
        labels.addView(text(ui, airTime(entry.programme, System.currentTimeMillis()), 13, MUTED, 500), MATCH, WRAP);
        heading.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        details.addView(heading, MATCH, WRAP);
        gap(details, 10);
        TextView imdb = text(ui, "", 14, SECONDARY, 500);
        TextView kp = text(ui, "", 14, SECONDARY, 500);
        details.addView(imdb, MATCH, WRAP);
        gap(details, 5);
        details.addView(kp, MATCH, WRAP);
        openBroadcast = entry;
        refreshBroadcastRatings = () -> {
            Airing.Entry updated = entry.withInfo(filmCatalog.enrich(entry));
            long now = System.currentTimeMillis();
            setDetailRating(imdb, updated, Airing.Sort.IMDB, now);
            setDetailRating(kp, updated, Airing.Sort.KINOPOISK, now);
        };
        refreshBroadcastRatings.run();
        gap(details, 14);
        details.addView(text(ui, info.description.isEmpty() ? "Описание пока недоступно" : info.description, 15, SECONDARY, 400), MATCH, WRAP);
        if (!info.source.isEmpty()) {
            gap(details, 9);
            String host = Uri.parse(info.source).getHost();
            String credit = host != null && host.endsWith(".wikipedia.org") ? "Википедия · CC BY-SA"
                    : "commons.wikimedia.org".equals(host) ? "Wikimedia Commons" : "www.tvmaze.com".equals(host) ? "TVmaze"
                    : "www.stremio.com".equals(host) ? "Cinemeta" : "rutube.ru".equals(host) ? "Rutube"
                    : "www.themoviedb.org".equals(host) ? "TMDB" : "Источник данных";
            TextView attribution = text(ui, credit, 13, MINT, 500);
            padding(attribution, 8, 10, 8, 10);
            click(attribution, PANEL, 8, BORDER, () -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(info.source))); }
                catch (android.content.ActivityNotFoundException ignored) {
                    Toast.makeText(this, "На устройстве нет браузера", Toast.LENGTH_SHORT).show();
                }
            });
            details.addView(attribution, WRAP, WRAP);
        }
        scrollDescription.addView(details, MATCH, WRAP);
        showDialog(builder.setTitle(info.name).setView(scrollDescription).setNegativeButton("Закрыть", null)
                .setOnDismissListener(dialog -> {
                    openBroadcast = null;
                    refreshBroadcastRatings = null;
                })
                .setPositiveButton("Смотреть эфир", (dialog, button) -> play(entry.channel)).create());
    }

    private static String cardRatings(Airing.Entry entry, Airing.Sort source, RatingState state) {
        Airing.Sort other = source == Airing.Sort.IMDB ? Airing.Sort.KINOPOISK : Airing.Sort.IMDB;
        String label = ratingText(source, source.score(entry.info), state);
        double otherScore = other.score(entry.info);
        return otherScore > 0 ? label + " · " + ratingText(other, otherScore, RatingState.SCORED) : label;
    }

    private static String ratingText(Airing.Sort source, double score, RatingState state) {
        if (score > 0) return ratingName(source) + " " + String.format(RU, "%.1f", score);
        switch (state) {
            case ACTIVE: return ratingName(source) + " · проверяем…";
            case QUEUED: return ratingName(source) + " · в очереди";
            case RETRY:
            case UNAVAILABLE: return ratingName(source) + " · данные недоступны";
            default: return ratingName(source) + " · нет оценки";
        }
    }

    private void setDetailRating(TextView label, Airing.Entry entry, Airing.Sort source, long now) {
        boolean inGuide = source.score(entry.original) > 0;
        String score = ratingText(source, source.score(entry.info), filmCatalog.ratingState(entry, source, now));
        label.setText(inGuide ? getString(R.string.rating_from_guide, score) : score);
        label.setTextColor(color(this, source.score(entry.info) > 0 ? MINT : SECONDARY));
    }

    private static String ratingName(Airing.Sort source) {
        return source == Airing.Sort.IMDB ? "IMDb" : "Кинопоиск";
    }

    private static String airTime(Guide.Programme programme, long now) {
        long elapsed = Math.min(programme.end - programme.start, Math.max(0, now - programme.start));
        return "В эфире " + minutes(elapsed) + " · Осталось " + minutes(Math.max(0, programme.end - now));
    }

    private String programmeTime(Guide.Programme programme) {
        return getString(R.string.programme_time, format(CLOCK, programme.start), format(CLOCK, programme.end));
    }

    private static String minutes(long millis) {
        long minutes = millis / 60_000;
        return minutes >= 60 ? minutes / 60 + " ч " + minutes % 60 + " мин" : minutes + " мин";
    }

    private View sortIcon(boolean ratings) {
        String label = ratings ? "По рейтингу" : "По времени";
        Ui.Icon button = new Ui.Icon(this, ratings ? "spark" : "clock", MINT, 19);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        button.setContentDescription(label + ". " + (ratings ? ratingSource.label : timeOrder.label));
        button.setTooltipText(label);
        button.setTag(ratings ? "sort-rating" : "sort-time");
        click(button, MINT_PANEL, 12, BORDER, () -> showSort(ratings));
        return button;
    }

    private View sortButton(boolean ratings) {
        String label = ratings ? "По рейтингу" : "По времени";
        String subtitle = ratings ? ratingName(ratingSource) : timeOrder.label;
        LinearLayout button = column(this);
        button.setGravity(Gravity.CENTER_VERTICAL);
        padding(button, 11, 3, 10, 3);
        button.addView(text(this, label, 13, MINT, 700), MATCH, WRAP);
        gap(button, 4);
        button.addView(limited(subtitle, 11, SECONDARY, 500, 1), MATCH, WRAP);
        button.setContentDescription(label + ". " + subtitle);
        button.setTag(ratings ? "sort-rating" : "sort-time");
        click(button, MINT_PANEL, 12, BORDER, () -> showSort(ratings));
        return button;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (event.getAction() == KeyEvent.ACTION_DOWN && (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_CENTER
                || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER)) lastRemoteInput = SystemClock.uptimeMillis();
        if (event.getAction() == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_DPAD_RIGHT
                && nav.hasFocus() && liveBrowser.view().isShown()) {
            liveBrowser.focusGroups();
            return true;
        }
        if (remoteLayout && (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            View focus = getCurrentFocus();
            Object tag = focus == null ? null : focus.getTag();
            if ("sort-rating".equals(tag) || "sort-time".equals(tag)) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) focus.performClick();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void showSort(boolean ratings) {
        Airing.Sort[] options = ratings ? new Airing.Sort[]{Airing.Sort.IMDB, Airing.Sort.KINOPOISK}
                : new Airing.Sort[]{Airing.Sort.NEWEST, Airing.Sort.LONGEST, Airing.Sort.ENDING};
        String[] labels = new String[options.length];
        int checked = -1;
        for (int i = 0; i < options.length; i++) {
            labels[i] = options[i].label;
            if ((ratings ? ratingSource : timeOrder) == options[i]) checked = i;
        }
        AlertDialog choices = dialogBuilder().setTitle(ratings ? "По рейтингу" : "По времени эфира")
                .setSingleChoiceItems(labels, checked, (dialog, selected) -> {
                    if (ratings) {
                        ratingSource = options[selected];
                        store.setAiringRatingSource(ratingSource);
                    } else {
                        timeOrder = options[selected];
                        store.setAiringTimeOrder(timeOrder);
                    }
                    dialog.dismiss();
                    limit = PAGE_SIZE;
                    render(false);
                }).setNegativeButton("Закрыть", null).create();
        int selection = Math.max(0, checked);
        if (remoteLayout) choices.setOnShowListener(dialog -> {
            choices.getListView().requestFocus();
            choices.getListView().setSelection(selection);
        });
        showDialog(choices);
    }

    private void showThemes() {
        int selected = java.util.Arrays.asList(THEME_KEYS).indexOf(store.theme());
        showDialog(dialogBuilder().setTitle("Оформление").setSingleChoiceItems(THEME_NAMES, selected, (dialog, index) -> {
            dialog.dismiss();
            String theme = THEME_KEYS[index];
            if (!theme.equals(store.theme())) {
                store.setTheme(theme);
                recreate();
            }
        }).setNegativeButton("Закрыть", null).create());
    }

    private void renderWatchItems(String term) {
        if (catalog == null) {
            empty("sources", catalogWorking ? "Загружаем плейлист" : "Подключите плейлист",
                    "Фильмы и сериалы появятся здесь после импорта M3U.", catalogWorking ? null : "Добавить подписку", this::showPlaylistDialog);
            return;
        }
        if (watchFilter == 0 && term.isEmpty()) {
            Show featured = !movies.isEmpty() ? movies.get(0) : !series.isEmpty() ? series.get(0) : null;
            if (featured == null) {
                empty("movie", "В каталоге пока пусто", "В подписке пока есть только телеканалы.", "Сейчас в эфире", () -> selectTab(LIVE));
                return;
            }
            hero(featured);
            if (!movies.isEmpty()) shelf("Фильмы", movies, 1);
            if (!series.isEmpty()) shelf("Сериалы", series, 2);
            return;
        }
        List<Show> matches = new ArrayList<>();
        if (watchFilter != 2) for (Show movie : movies) if (movie.matches(term)) matches.add(movie);
        if (watchFilter != 1) for (Show show : series) if (show.matches(term)) matches.add(show);
        if (matches.isEmpty()) {
            empty(watchFilter == 2 ? "series" : "movie", term.isEmpty() ? "Здесь пока пусто" : "Ничего не найдено",
                    term.isEmpty() ? "В подключённом плейлисте нет записей для этого раздела." : "Попробуйте изменить поисковый запрос.", null, null);
            return;
        }
        for (int i = 0; i < Math.min(limit, matches.size()); i += 2) {
            LinearLayout row = row(this);
            row.setGravity(Gravity.TOP);
            row.addView(showCard(matches.get(i)), new LinearLayout.LayoutParams(0, WRAP, 1));
            gap(row, 10);
            View second = i + 1 < Math.min(limit, matches.size()) ? showCard(matches.get(i + 1)) : new View(this);
            row.addView(second, new LinearLayout.LayoutParams(0, WRAP, 1));
            content.addView(row, MATCH, WRAP);
            gap(content, 10);
        }
        more(matches.size());
    }

    private void hero(Show show) {
        FrameLayout card = new FrameLayout(this);
        card.setBackground(background(this, PANEL, 23, 0));
        applyPanelOpacity(card);
        card.setClipToOutline(true);
        Playlist.Kind kind = show == null ? Playlist.Kind.MOVIE : show.lead.kind;
        card.addView(new Ui.Artwork(this, true, kind, MINT), new FrameLayout.LayoutParams(MATCH, MATCH));
        if (show != null && !show.lead.logo.isEmpty()) {
            ImageView image = picture(this, show.lead.logo, ImageView.ScaleType.CENTER_CROP);
            card.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
            View veil = new View(this);
            veil.setBackground(new GradientDrawable(GradientDrawable.Orientation.BL_TR, Ui.day(this)
                    ? new int[]{0xffeff8f5, 0xe7dcefe9, 0x28ebf3ee} : new int[]{0xff111c28, 0xc1192632, 0x2a132430}));
            card.addView(veil, new FrameLayout.LayoutParams(MATCH, MATCH));
        }
        LinearLayout body = column(this);
        padding(body, 19, 20, 19, 21);
        if (show != null) {
            TextView label = text(this, kind == Playlist.Kind.SERIES ? "СЕРИАЛ" : "ФИЛЬМ", 11, MINT, 700);
            label.setLetterSpacing(.13f);
            label.setBackground(background(this, 0xff203d40, 8, 0));
            padding(label, 9, 6, 9, 6);
            body.addView(label, WRAP, WRAP);
            gap(body, 13);
        }
        TextView headline = text(this, show == null ? "Подключите\nподписку" : show.title, 28, WHITE, 700);
        headline.setMaxLines(2);
        headline.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(headline, MATCH, WRAP);
        gap(body, 9);
        TextView subtitle = text(this, show == null ? "Добавьте M3U, чтобы собрать\nканалы, фильмы и сериалы" : showMetadata(show), 14, SECONDARY, 400);
        subtitle.setMaxLines(2);
        body.addView(subtitle, MATCH, WRAP);
        gap(body, 16);
        body.addView(action(show == null ? "Добавить подписку" : show.entries.size() > 1 ? "Список серий" : "Смотреть",
                show == null ? "plus" : "play", true, show == null ? this::showPlaylistDialog : () -> openShow(show)), WRAP, dp(this, 47));
        FrameLayout.LayoutParams bodyParams = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        card.addView(body, bodyParams);
        card.setMinimumHeight(dp(this, 245));
        content.addView(card, MATCH, WRAP);
    }

    private void shelf(String title, List<Show> items, int filter) {
        gap(content, 24);
        LinearLayout section = row(this);
        section.addView(text(this, title, 21, WHITE, 700), new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView all = text(this, "Все", 14, MINT, 500);
        padding(all, 12, 12, 12, 12);
        click(all, BG, 11, 0, () -> setFilter(filter));
        section.addView(all, WRAP, WRAP);
        content.addView(section, MATCH, WRAP);
        gap(content, 6);
        HorizontalScrollView shelf = new HorizontalScrollView(this);
        shelf.setHorizontalScrollBarEnabled(false);
        LinearLayout cards = row(this);
        cards.setGravity(Gravity.TOP);
        for (int i = 0; i < Math.min(items.size(), 8); i++) {
            if (i > 0) gap(cards, 10);
            cards.addView(showCard(items.get(i)), dp(this, 144), WRAP);
        }
        shelf.addView(cards, WRAP, WRAP);
        content.addView(shelf, MATCH, WRAP);
    }

    private View showCard(Show show) {
        LinearLayout card = column(this);
        click(card, PANEL, 16, BORDER, () -> openShow(show));
        playOnRemoteConfirm(card, () -> play(show.entries.get(0)));
        card.setClipToOutline(true);
        FrameLayout image = new FrameLayout(this);
        int accent = show.lead.kind == Playlist.Kind.SERIES ? 0xffaeb9fc : MINT;
        image.addView(new Ui.Artwork(this, false, show.lead.kind, accent), MATCH, MATCH);
        image.addView(picture(this, show.lead.logo, ImageView.ScaleType.CENTER_CROP), MATCH, MATCH);
        card.addView(image, MATCH, dp(this, 137));
        LinearLayout copy = column(this);
        padding(copy, 12, 11, 12, 12);
        TextView name = text(this, show.title, 15, WHITE, 700);
        name.setMaxLines(2);
        name.setMinLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        copy.addView(name, MATCH, WRAP);
        gap(copy, 5);
        TextView detail = text(this, showMetadata(show), 12, MUTED, 400);
        detail.setSingleLine();
        detail.setEllipsize(TextUtils.TruncateAt.END);
        copy.addView(detail, MATCH, WRAP);
        card.addView(copy, MATCH, WRAP);
        return card;
    }

    private String showMetadata(Show show) {
        if (show.lead.kind == Playlist.Kind.SERIES && show.entries.size() > 1) return counted(show.entries.size(), "серия", "серии", "серий");
        if (show.lead.kind == Playlist.Kind.SERIES && !show.lead.episodeLabel.isEmpty()) return show.lead.episodeLabel;
        return show.lead.group.isEmpty() ? show.lead.kind == Playlist.Kind.SERIES ? "Сериал" : "Фильм" : show.lead.group;
    }

    private int liveGroupIndex() {
        Playlist playlist = catalog.playlist;
        List<Playlist.Entry> recent = store.recentChannels(catalog);
        if (playlist != groupedPlaylist || recent.size() != recentChannels.size()) {
            liveGroups = LiveBrowser.groups(playlist.channels, recent.size());
            groupedPlaylist = playlist;
        }
        recentChannels = recent;
        for (int i = 0; i < liveGroups.size(); i++) {
            if (java.util.Objects.equals(liveGroup, liveGroups.get(i).key)) return i;
        }
        liveGroup = null;
        return 0;
    }

    private void selectLiveGroup(String group) {
        if (java.util.Objects.equals(group, liveGroup)) return;
        liveGroup = group;
        liveChannel = null;
        limit = PAGE_SIZE;
        render(false);
    }

    private List<Playlist.Entry> liveMatches(long now) {
        List<Playlist.Entry> matches = new ArrayList<>();
        String term = Playlist.searchKey(query);
        boolean recent = LiveBrowser.RECENT.equals(liveGroup);
        for (Playlist.Entry channel : recent ? recentChannels : catalog.playlist.channels) {
            if (!recent && liveGroup != null && !liveGroup.equals(channel.group)) continue;
            if (channel.searchText.contains(term)) matches.add(channel);
            else {
                Guide.Programme programme = guide.current(channel, now);
                if (programme != null && Playlist.searchKey(programme.title).contains(term)) matches.add(channel);
            }
        }
        return matches;
    }

    private void renderLiveBrowser() {
        int groupIndex = liveGroupIndex();
        long now = System.currentTimeMillis();
        List<Playlist.Entry> channels = liveMatches(now);
        int selection = channels.isEmpty() ? -1 : 0;
        String preferred = liveChannel == null ? null : catalog.playlist.preferredChannelKey(liveChannel);
        for (int i = 0; preferred != null && i < channels.size(); i++) {
            if (preferred.equals(LiveBrowser.channelKey(channels.get(i)))) { selection = i; break; }
        }
        liveBrowser.show(liveGroups, groupIndex, channels, selection, guide, now, guideLoading(), guideCheckedAt > 0, guideWorking,
                !remoteLayout && !playbackMenu(), landscape);
    }

    private void showLiveGroups(int selected) {
        List<LiveBrowser.Group> groups = liveGroups;
        String[] labels = new String[groups.size()];
        for (int i = 0; i < labels.length; i++) {
            LiveBrowser.Group group = groups.get(i);
            labels[i] = group.title + " · " + group.count;
        }
        showDialog(dialogBuilder().setTitle("Группы каналов").setSingleChoiceItems(labels, selected, (dialog, choice) -> {
            dialog.dismiss();
            selectLiveGroup(groups.get(choice).key);
        }).setNegativeButton("Закрыть", null).create());
    }

    private void renderLive() {
        long now = System.currentTimeMillis();
        String date = format(DATE, now);
        title("Сейчас в эфире", date.substring(0, 1).toUpperCase(RU) + date.substring(1));
        if (catalog == null) {
            empty("live", catalogWorking ? "Загружаем каналы" : "Каналы появятся здесь",
                    "Добавьте M3U, чтобы смотреть эфир и узнавать, какие передачи идут прямо сейчас.",
                    catalogWorking ? null : "Добавить подписку", this::showPlaylistDialog);
            return;
        }
        List<Playlist.Entry> channels = catalog.playlist.channels;
        if (channels.isEmpty()) {
            empty("live", "В плейлисте нет телеканалов", "Фильмы и сериалы доступны в каталоге.", "Открыть каталог", () -> selectTab(WATCH));
            return;
        }
        int groupIndex = liveGroupIndex();
        View groupPicker = action(liveGroups.get(groupIndex).title, "sources", false, () -> showLiveGroups(groupIndex));
        groupPicker.setTag("live-groups");
        groupPicker.setContentDescription("Группа каналов. " + liveGroups.get(groupIndex).title);
        content.addView(groupPicker, MATCH, dp(this, 46));
        gap(content, 10);
        List<Playlist.Entry> matches = liveMatches(now);
        int covered = 0;
        for (Playlist.Entry channel : matches) {
            Guide.Programme programme = guide.current(channel, now);
            if (programme != null) covered++;
            String status = programme == null ? guide.scheduleStatus(channel, now, guideLoading(), guideCheckedAt > 0) : "";
            guideItems.add(new GuideItem(channel, programme, null, null, RatingState.MISSING, now, guide.logo(channel), status));
        }
        liveStatus(matches.size(), covered);
        gap(content, 14);
        if (matches.isEmpty()) {
            if (LiveBrowser.RECENT.equals(liveGroup) && recentChannels.isEmpty())
                empty("live", "История просмотров пуста", "Здесь будут последние 20 просмотренных каналов.", null, null);
            else empty("search", "Ничего не найдено", "Попробуйте другое название канала или передачи.", null, null);
            return;
        }
    }

    private void liveStatus(int channelCount, int covered) {
        LinearLayout banner = row(this);
        banner.setBackground(background(this, PANEL, 15, BORDER));
        applyPanelOpacity(banner);
        padding(banner, 12, 10, 7, 10);
        if (guideWorking) {
            ProgressBar spinner = new ProgressBar(this);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(color(this, MINT)));
            spinner.setContentDescription("Ищем программу передач");
            banner.addView(spinner, dp(this, 20), dp(this, 20));
        } else {
            banner.addView(new Ui.Icon(this, "guide", MINT, 19), dp(this, 22), dp(this, 22));
        }
        gap(banner, 9);
        String status = covered > 0 ? "Телепрограмма · " + covered + " из " + channelCount
                : guideLoading() ? "Загружаем расписание…"
                : guideCheckedAt == 0 ? "Расписание ещё не проверялось" : "Нет передач в расписании на это время";
        banner.addView(text(this, status, 13, SECONDARY, 500), new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!guideWorking) banner.addView(iconButton("refresh", "Обновить программу", () -> startGuide(true)), dp(this, 43), dp(this, 40));
        content.addView(banner, MATCH, WRAP);
    }

    private final class ChannelCard extends RecyclerView.ViewHolder {
        private final LinearLayout button, programmeTime;
        private final TextView name, programme, clock;
        private final ChannelLogo logo;
        private final View schedule;
        private final ClipDrawable fill;
        private Playlist.Entry channel;

        ChannelCard(LinearLayout card) {
            super(card);
            button = row(MainActivity.this);
            padding(button, 10, 12, 2, 12);
            click(button, Color.TRANSPARENT, 15, 0, () -> play(channel));
            logo = new ChannelLogo(MainActivity.this, channelLogos, 15);
            button.addView(logo, dp(MainActivity.this, 44), dp(MainActivity.this, 44));
            gap(button, 11);
            LinearLayout details = column(MainActivity.this);
            name = limited("", 15, WHITE, 700, 1);
            details.addView(name, MATCH, WRAP);
            gap(details, 5);
            programme = limited("", 13, SECONDARY, 400, 2);
            details.addView(programme, MATCH, WRAP);
            programmeTime = column(MainActivity.this);
            gap(programmeTime, 6);
            clock = text(MainActivity.this, "", 11, MINT, 500);
            programmeTime.addView(clock, MATCH, WRAP);
            gap(programmeTime, 5);
            View progress = new View(MainActivity.this);
            fill = new ClipDrawable(background(MainActivity.this, MINT, 3, 0), Gravity.START, ClipDrawable.HORIZONTAL);
            progress.setBackground(new LayerDrawable(new Drawable[]{
                    background(MainActivity.this, 0xff334452, 3, 0), fill}));
            programmeTime.addView(progress, MATCH, dp(MainActivity.this, 3));
            details.addView(programmeTime, MATCH, WRAP);
            button.addView(details, new LinearLayout.LayoutParams(0, WRAP, 1));
            card.addView(button, new LinearLayout.LayoutParams(0, WRAP, 1));
            schedule = iconButton("guide", "", () -> showSchedule(channel));
            LinearLayout.LayoutParams scheduleParams = new LinearLayout.LayoutParams(dp(MainActivity.this, 43), dp(MainActivity.this, 45));
            scheduleParams.setMargins(dp(MainActivity.this, 4), 0, dp(MainActivity.this, 5), 0);
            card.addView(schedule, scheduleParams);
        }

        void bind(GuideItem item) {
            channel = item.channel;
            Guide.Programme current = item.programme;
            button.setTag("channel-" + Guide.key(channel));
            button.setContentDescription(channel.title + (current == null ? "" : ", " + current.title) + ". Смотреть канал");
            schedule.setContentDescription("Программа передач. " + channel.title);
            name.setText(channel.title);
            programme.setText(current == null ? item.scheduleStatus : current.title);
            programmeTime.setVisibility(current == null ? View.GONE : View.VISIBLE);
            if (current != null) {
                clock.setText(programmeTime(current));
                fill.setLevel(Math.round(10_000f * (item.now - current.start) / (current.end - current.start)));
            }
            logo.bind(channel.title, item.channelLogo, channel.logo);
        }
    }

    private void showSchedule(Playlist.Entry channel) {
        List<String> rows = new ArrayList<>();
        List<Guide.Programme> upcoming = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Guide.Programme item : guide.schedule(channel)) {
            if (item.end <= now) continue;
            upcoming.add(item);
            String heading = item.isOn(now) ? "Сейчас · " + format(CLOCK, item.start) : format(UPDATED, item.start);
            String description = item.info.description;
            rows.add(heading + "–" + format(CLOCK, item.end) + "\n" + item.title
                    + (description.isEmpty() ? "" : "\n" + description));
        }
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        LinearLayout channelHeading = ChannelLogo.heading(ui, channelLogos, channel.title, guide.logo(channel), channel.logo);
        padding(channelHeading, 22, 12, 22, 6);
        builder.setCustomTitle(channelHeading)
                .setPositiveButton("Смотреть канал", (dialog, button) -> play(channel)).setNegativeButton("Закрыть", null);
        if (rows.isEmpty()) builder.setMessage(guide.scheduleStatus(channel, now, guideLoading(), guideCheckedAt > 0));
        else builder.setItems(rows.toArray(new String[0]), (dialog, which) -> {
            if (((AlertDialog) dialog).getListView().isInTouchMode()) showGuideProgramme(channel, upcoming.get(which));
            else play(channel);
        });
        showDialog(builder.create());
    }

    private void showGuideProgramme(Playlist.Entry channel, Guide.Programme programme) {
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        ScrollView scrollDescription = new ScrollView(ui);
        LinearLayout details = column(ui);
        padding(details, 22, 6, 22, 12);
        details.addView(ChannelLogo.heading(ui, channelLogos, channel.title, guide.logo(channel), channel.logo), MATCH, WRAP);
        gap(details, 7);
        details.addView(text(ui, format(UPDATED, programme.start) + "–" + format(CLOCK, programme.end),
                13, MINT, 500), MATCH, WRAP);
        ImageView poster = picture(ui, "", ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams artwork = new LinearLayout.LayoutParams(MATCH, dp(ui, 160));
        artwork.topMargin = dp(ui, 12);
        poster.setVisibility(View.GONE);
        details.addView(poster, artwork);
        gap(details, 12);
        TextView description = text(ui, "", 15, SECONDARY, 400);
        details.addView(description, MATCH, WRAP);
        scrollDescription.addView(details, MATCH, WRAP);

        Airing.Info original = guide.metadata(channel, programme);
        Airing.Entry entry = new Airing.Entry(channel, programme, original);
        boolean canEnrich = original.kind != Airing.Kind.OTHER;
        refreshGuideProgramme = () -> {
            Airing.Info info = canEnrich ? filmCatalog.enrich(entry) : original;
            String summary = info.description.isEmpty() ? "Описание пока недоступно" : info.description;
            if (!TextUtils.equals(description.getText(), summary)) description.setText(summary);
            if (!info.poster.equals(poster.getTag())) {
                poster.setVisibility(View.GONE);
                posters.load(info.poster, poster, canEnrich ? () -> filmCatalog.posterFailed(original, info.poster) : null);
            }
            if (canEnrich && (info.description.isEmpty() || info.poster.isEmpty())) {
                filmCatalog.requestArtwork(java.util.Collections.singletonList(entry.withInfo(info)));
            }
        };
        refreshGuideProgramme.run();
        showDialog(builder.setTitle(programme.title).setView(scrollDescription)
                .setOnDismissListener(dialog -> refreshGuideProgramme = null)
                .setPositiveButton("Смотреть канал", (dialog, button) -> play(channel)).setNegativeButton("Закрыть", null).create());
    }

    private void checkAppUpdate(boolean manual) {
        if (appUpdateWorking) {
            if (manual) Toast.makeText(this, "Проверка обновления уже идёт.", Toast.LENGTH_SHORT).show();
            return;
        }
        checkedAppUpdate = true;
        appUpdateWorking = true;
        String version = appVersion();
        updateWorker.execute(() -> {
            try {
                AppUpdates.Release release = AppUpdates.latest(version);
                handler.post(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    appUpdateWorking = false;
                    if (release != null) {
                        deferredUpdate = release;
                        if (visible) showDeferredAppUpdate();
                        else Toast.makeText(this, "Доступно обновление «Эфира» " + release.version, Toast.LENGTH_LONG).show();
                    } else if (manual) {
                        Toast.makeText(this, "Установлена последняя версия.", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (IOException | SecurityException error) {
                Diagnostics.log(this, "app_update_check_error", "error=" + error.getClass().getSimpleName());
                handler.post(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    appUpdateWorking = false;
                    if (manual) Toast.makeText(this, "Не удалось проверить обновление на GitHub.", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void showDeferredAppUpdate() {
        AppUpdates.Release release = deferredUpdate;
        deferredUpdate = null;
        String installed = appVersion();
        AlertDialog.Builder builder = dialogBuilder();
        Context context = builder.getContext();
        LinearLayout form = column(context);
        padding(form, 24, 10, 24, 12);
        form.addView(text(context, "Установлена версия " + installed + ". Скачать обновление с GitHub?",
                15, WHITE, 500), MATCH, WRAP);
        gap(form, 12);
        TextView toggle = text(context, "Показать изменения ▾", 15, MINT, 700);
        padding(toggle, 10, 10, 10, 10);
        form.addView(toggle, MATCH, WRAP);
        TextView changes = text(context, "Загружаем изменения…", 14, WHITE, 400);
        padding(changes, 0, 10, 0, 0);
        changes.setVisibility(View.GONE);
        form.addView(changes, MATCH, WRAP);
        AlertDialog dialog = builder.setTitle("Доступен «Эфир» " + release.version).setView(scrollForm(form))
                .setPositiveButton("Скачать и установить", (d, button) -> downloadAppUpdate(release))
                .setNegativeButton("Позже", null).create();
        click(toggle, NAV, 10, 0, () -> {
            boolean expand = changes.getVisibility() != View.VISIBLE;
            changes.setVisibility(expand ? View.VISIBLE : View.GONE);
            toggle.setText(expand ? "Свернуть изменения ▴" : "Показать изменения ▾");
            if (!expand || changes.getTag() != null) return;
            changes.setTag(Boolean.TRUE);
            updateWorker.execute(() -> {
                String history;
                try {
                    history = AppUpdates.changesSince(installed, release);
                } catch (IOException | SecurityException error) {
                    history = "";
                }
                String notes = history.isEmpty() ? "История изменений недоступна."
                        + (release.notes.isEmpty() ? "" : "\n\n" + release.version + "\n" + release.notes) : history;
                handler.post(() -> {
                    if (dialog.isShowing()) changes.setText(notes);
                });
            });
        });
        showDialog(dialog);
    }

    private void downloadAppUpdate(AppUpdates.Release release) {
        if (appUpdateWorking || appDownload != null) return;
        appDownload = new AppUpdates.Download(this, release);
        appDownload.start();
        refreshUpdateAction();
        showAppDownload();
        refreshAppDownload();
    }

    private void showAppDownload() {
        if (appDownload == null || downloadDialog != null) return;
        showDownloadWhenVisible = true;
        AlertDialog.Builder builder = dialogBuilder();
        Context context = builder.getContext();
        LinearLayout form = column(context);
        padding(form, 24, 10, 24, 12);
        downloadBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        downloadBar.setMax(100);
        downloadBar.setProgressTintList(ColorStateList.valueOf(color(context, MINT)));
        form.addView(downloadBar, MATCH, WRAP);
        gap(form, 8);
        downloadStatus = text(context, "", 15, WHITE, 500);
        form.addView(downloadStatus, MATCH, WRAP);
        AlertDialog dialog = builder.setTitle("Скачивание «Эфира» " + appDownload.release.version)
                .setView(scrollForm(form)).setPositiveButton("Скрыть", (d, button) -> hideAppDownload())
                .setNegativeButton("Отменить", (d, button) -> cancelAppDownload()).create();
        dialog.setOnCancelListener(d -> {
            if (downloadDialog == dialog) hideAppDownload();
        });
        downloadDialog = dialog;
        updateDownloadProgress(appDownload);
        showDialog(dialog);
    }

    private void updateDownloadProgress(AppUpdates.Download task) {
        if (downloadDialog == null) return;
        long bytes = task.downloaded;
        int progress = (int) (bytes * 100 / task.release.size);
        boolean waiting = bytes == 0 && !task.verifying;
        if (downloadBar.isIndeterminate() != waiting) downloadBar.setIndeterminate(waiting);
        if (!waiting) downloadBar.setProgress(progress);
        String size = Formatter.formatShortFileSize(this, task.release.size);
        String status = task.verifying ? "Проверка APK…" : waiting ? "Подключение к GitHub · " + size
                : progress + "% · " + Formatter.formatShortFileSize(this, bytes) + " из " + size;
        if (!TextUtils.equals(downloadStatus.getText(), status)) downloadStatus.setText(status);
    }

    private void refreshAppDownload() {
        handler.removeCallbacks(refreshDownload);
        AppUpdates.Download task = appDownload;
        if (task == null) return;
        File apk = task.apk;
        Exception error = task.failure;
        if (apk == null && error == null) {
            updateDownloadProgress(task);
            handler.postDelayed(refreshDownload, 250);
            return;
        }
        appDownload = null;
        boolean openInstaller = showDownloadWhenVisible;
        showDownloadWhenVisible = false;
        dismissAppDownload();
        pendingInstall = apk;
        refreshUpdateAction();
        if (apk != null) {
            if (openInstaller) openAppInstaller(true);
            else Toast.makeText(this, "APK загружен. Установка доступна в настройках «Эфира».", Toast.LENGTH_LONG).show();
        } else {
            Diagnostics.log(this, "app_update_download_error", "error=" + error.getClass().getSimpleName());
            String detail = error.getMessage();
            Toast.makeText(this, detail != null && detail.matches("(?s).*[А-Яа-яЁё].*") ? detail
                    : "Не удалось скачать обновление.", Toast.LENGTH_LONG).show();
        }
    }

    private void cancelAppDownload() {
        if (appDownload == null) return;
        appDownload.cancel();
        appDownload = null;
        showDownloadWhenVisible = false;
        handler.removeCallbacks(refreshDownload);
        dismissAppDownload();
        refreshUpdateAction();
        Toast.makeText(this, "Скачивание отменено.", Toast.LENGTH_SHORT).show();
    }

    private void hideAppDownload() {
        showDownloadWhenVisible = false;
        dismissAppDownload();
    }

    private void dismissAppDownload() {
        AlertDialog dialog = downloadDialog;
        downloadDialog = null;
        downloadBar = null;
        downloadStatus = null;
        if (dialog != null) dialog.dismiss();
    }

    private void refreshUpdateAction() {
        if (tab == SOURCES) render(true);
    }

    private void openAppInstaller(boolean offerPermission) {
        File apk = pendingInstall;
        if (apk == null) return;
        if (!apk.isFile()) {
            clearPendingInstall();
            Toast.makeText(this, "Скачанный APK недоступен. Проверьте обновления ещё раз.", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                if (!offerPermission) {
                    clearPendingInstall();
                    Toast.makeText(this, "Android ожидает разрешение на установку из «Эфира».", Toast.LENGTH_LONG).show();
                    return;
                }
                showDialog(dialogBuilder().setTitle("Разрешение на установку")
                        .setMessage("Разрешите «Эфиру» устанавливать обновления в настройках Android.")
                        .setPositiveButton("Открыть настройки", (dialog, button) -> {
                            try {
                                startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.fromParts("package", getPackageName(), null)), INSTALL_PERMISSION);
                            } catch (android.content.ActivityNotFoundException | SecurityException error) {
                                clearPendingInstall();
                                Toast.makeText(this, "Системные настройки установки недоступны.", Toast.LENGTH_LONG).show();
                            }
                        }).setNegativeButton("Отмена", (dialog, button) -> pendingInstall = null)
                        .setOnCancelListener(dialog -> pendingInstall = null).create());
                return;
            }
            clearPendingInstall();
            startActivity(AppUpdates.installer(this, apk));
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            clearPendingInstall();
            Toast.makeText(this, "Системный установщик Android недоступен.", Toast.LENGTH_LONG).show();
        }
    }

    private void clearPendingInstall() {
        pendingInstall = null;
        refreshUpdateAction();
    }

    private void renderSources() {
        title("Настройки", "Версия " + appVersion());
        if (!playbackMenu()) {
            String updateLabel = appDownload != null ? "Ход скачивания обновления"
                    : pendingInstall != null ? "Установить обновление" : "Проверить обновления";
            View update = action(updateLabel, "refresh", false, () -> {
                if (appDownload != null) showAppDownload();
                else if (pendingInstall != null) openAppInstaller(true);
                else checkAppUpdate(true);
            });
            update.setTag("action-update");
            content.addView(update, MATCH, dp(this, 46));
            gap(content, 8);
        }
        content.addView(action("Масштаб интерфейса · " + uiScale() + "%", "theme", false,
                () -> showDisplaySlider(true)), MATCH, dp(this, 46));
        gap(content, 22);
        panelTitle("Резервная копия", "file");
        content.addView(action("Сохранить конфигурацию", "file", false, this::exportConfiguration), MATCH, dp(this, 46));
        gap(content, 8);
        content.addView(action("Восстановить конфигурацию", "file", false, this::chooseConfiguration), MATCH, dp(this, 46));
        gap(content, 22);
        panelTitle("Подписка M3U", "link");
        LinearLayout playlist = panel();
        if (savedSource == null) {
            playlist.addView(text(this, "Плейлист не подключён", 17, WHITE, 700), MATCH, WRAP);
            gap(playlist, 7);
            playlist.addView(text(this, "Вставьте ссылку от IPTV-провайдера или выберите M3U-файл на устройстве.", 14, SECONDARY, 400), MATCH, WRAP);
        } else {
            playlist.addView(text(this, savedSource.name, 17, WHITE, 700), MATCH, WRAP);
            gap(playlist, 7);
            String details = catalog == null ? "Локальная копия плейлиста"
                    : counted(catalog.playlist.channels.size(), "канал", "канала", "каналов") + " · "
                    + counted(movies.size(), "фильм", "фильма", "фильмов") + " · "
                    + counted(series.size(), "сериал", "сериала", "сериалов");
            playlist.addView(text(this, details, 13, SECONDARY, 400), MATCH, WRAP);
            gap(playlist, 7);
            playlist.addView(text(this, "Обновлено " + format(UPDATED, savedSource.updatedAt), 12, MUTED, 400), MATCH, WRAP);
        }
        gap(playlist, 14);
        if (catalogWorking && (!restoringPlaylist || catalog == null)) playlist.addView(text(this,
                catalog == null ? "Загружаем плейлист…" : "Обновляем плейлист…",
                14, MINT, 500), MATCH, WRAP);
        else {
            playlist.addView(action("Добавить ссылку", "link", true, this::showPlaylistDialog), MATCH, dp(this, 47));
            gap(playlist, 8);
            playlist.addView(action("Импортировать файл", "file", false, this::chooseFile), MATCH, dp(this, 45));
            gap(playlist, 8);
            if (checkingPublicPlaylist) {
                playlist.addView(text(this, "Проверяем открытый плейлист и несколько каналов…", 14, MINT, 500), MATCH, WRAP);
            } else {
                playlist.addView(action("Выбрать плейлист", "live", false, this::showPlaylists), MATCH, dp(this, 45));
            }
            if (savedSource != null && savedSource.isRemote()) {
                gap(playlist, 8);
                playlist.addView(action("Обновить плейлист", "refresh", false, () -> fetchPlaylist(savedSource.address, true)), MATCH, dp(this, 45));
            }
            if (savedSource != null) {
                gap(playlist, 8);
                TextView remove = text(this, "Отключить плейлист", 13, RED, 500);
                remove.setGravity(Gravity.CENTER);
                click(remove, Color.TRANSPARENT, 11, 0, this::confirmRemoval);
                playlist.addView(remove, MATCH, dp(this, 42));
            }
        }
        if (!sourceError.isEmpty()) {
            gap(playlist, 12);
            playlist.addView(text(this, sourceError, 13, RED, 500), MATCH, WRAP);
        }
        content.addView(playlist, MATCH, WRAP);
        gap(content, 22);
        panelTitle("Телепрограмма", "guide");
        LinearLayout epg = panel();
        Switch open = settingsSwitch("Автопоиск в открытых источниках", store.findPublicGuide());
        open.setOnCheckedChangeListener((button, checked) -> {
            store.setFindPublicGuide(checked);
            startGuide(false);
            if (catalog == null || catalog.playlist.channels.isEmpty()) render(true);
        });
        epg.addView(open, MATCH, WRAP);
        gap(epg, 6);
        epg.addView(text(this, "Открытые источники дополняют расписание, описания и постеры из вашего XMLTV.", 13, SECONDARY, 400), MATCH, WRAP);
        gap(epg, 15);
        epg.addView(text(this, "Частота обновления", 14, WHITE, 700), MATCH, WRAP);
        gap(epg, 7);
        View frequency = action(guideRefresh.label, "clock", false, this::showGuideRefresh);
        frequency.setContentDescription("Частота обновления телегида. " + guideRefresh.label);
        epg.addView(frequency, MATCH, dp(this, 46));
        gap(epg, 15);
        String custom = store.manualGuide();
        if (!custom.isEmpty()) {
            String host = Uri.parse(custom).getHost();
            epg.addView(text(this, "Источник XMLTV · " + host, 13, MINT, 500), MATCH, WRAP);
            gap(epg, 8);
        }
        epg.addView(action(custom.isEmpty() ? "Добавить ссылку XMLTV" : "Изменить ссылку XMLTV", "link", false, this::showGuideDialog), MATCH, dp(this, 46));
        if (catalog != null && !catalog.playlist.channels.isEmpty()) {
            gap(epg, 8);
            if (guideCheckedAt > 0) {
                epg.addView(text(this, "Источники проверены " + format(UPDATED, guideCheckedAt), 12, MUTED, 400), MATCH, WRAP);
                gap(epg, 8);
            }
            if (guideWorking) {
                epg.addView(text(this, "Ищем телепрограмму…", 13, MINT, 500), MATCH, WRAP);
            } else {
                epg.addView(action("Обновить программу", "refresh", false, () -> startGuide(true)), MATCH, dp(this, 46));
            }
        }
        content.addView(epg, MATCH, WRAP);
        gap(content, 22);
        panelTitle("Настройки плеера", "play");
        Switch autoplay = settingsSwitch("Включать последний канал при запуске", store.playLastChannelOnLaunch());
        autoplay.setOnCheckedChangeListener((button, checked) -> {
            store.setPlayLastChannelOnLaunch(checked);
            if (!checked) startupPlaybackPending = false;
        });
        content.addView(autoplay, MATCH, WRAP);
        gap(content, 8);
        content.addView(action("Прозрачность поверх видео · " + store.playbackTransparency() + "%", "theme", false,
                () -> showDisplaySlider(false)), MATCH, dp(this, 46));
        gap(content, 22);
        panelTitle("Данные о фильмах и сериалах", "movie");
        content.addView(action(store.tmdbToken().isEmpty() ? "Подключить TMDB" : "Настроить TMDB", "link", false,
                this::showTmdbSettings), MATCH, dp(this, 46));
        if (!store.tmdbToken().isEmpty()) {
            gap(content, 8);
            ImageView tmdb = new ImageView(this);
            tmdb.setImageResource(R.drawable.tmdb_attribution);
            tmdb.setScaleType(ImageView.ScaleType.FIT_START);
            tmdb.setContentDescription("TMDB");
            content.addView(tmdb, dp(this, 90), dp(this, 24));
            content.addView(text(this, "This product uses the TMDB API but is not endorsed or certified by TMDB.",
                    12, SECONDARY, 400), MATCH, WRAP);
            String status = filmCatalog.tmdbStatus();
            if (!status.isEmpty()) content.addView(text(this, status, 13, SECONDARY, 500), MATCH, WRAP);
        }
        gap(content, 22);
        panelTitle("IMDb и диагностика", "file");
        content.addView(action("Сохранить журнал сеанса в «Загрузки»", "file", false, this::saveDiagnosticsFile), MATCH, dp(this, 46));
        gap(content, 22);
        panelTitle("Оформление", "theme");
        int selected = Math.max(0, java.util.Arrays.asList(THEME_KEYS).indexOf(store.theme()));
        content.addView(action(THEME_NAMES[selected], "theme", false, this::showThemes), MATCH, dp(this, 46));
    }

    private Switch settingsSwitch(String label, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setTextColor(color(this, WHITE));
        toggle.setTextSize(15);
        toggle.setChecked(checked);
        toggle.setSwitchPadding(dp(this, 10));
        toggle.setMinHeight(dp(this, 43));
        return toggle;
    }

    private void showTmdbSettings() {
        if (tmdbImporting) return;
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        LinearLayout form = column(ui);
        padding(form, 20, 12, 20, 8);
        form.addView(text(ui, "Вставьте API Read Access Token из настроек TMDB или выберите TXT-файл с токеном.",
                14, SECONDARY, 400), MATCH, WRAP);
        gap(form, 8);
        EditText token = field(ui, "API Read Access Token");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        form.addView(token, MATCH, dp(ui, 48));
        builder.setTitle("Источник TMDB").setView(scrollForm(form))
                .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null);
        if (!store.tmdbToken().isEmpty()) builder.setNeutralButton("Отключить", (dialog, button) -> saveTmdbToken(""));
        AlertDialog settings = builder.create();
        gap(form, 8);
        form.addView(action(ui, "Загрузить из TXT", "file", false, () -> {
            if (pickDocument(TMDB_FILE_PICKER, "text/plain")) settings.dismiss();
        }), MATCH, dp(ui, 46));
        settings.setOnShowListener(dialog -> settings.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String entered = TmdbToken.parse(token.getText().toString());
            if (entered.isEmpty()) {
                token.setError("Нужен API Read Access Token");
                return;
            }
            saveTmdbToken(entered);
            settings.dismiss();
        }));
        showDialog(settings);
    }

    private void importTmdbToken(Uri uri) {
        if (tmdbImporting) return;
        tmdbImporting = true;
        tmdbFileWorker.execute(() -> {
            String token;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Unable to open document");
                token = TmdbToken.fromFile(input);
            } catch (IOException | SecurityException | IllegalArgumentException error) {
                handler.post(() -> finishTmdbImport(null));
                return;
            }
            handler.post(() -> finishTmdbImport(token));
        });
    }

    private void finishTmdbImport(String token) {
        if (isFinishing() || isDestroyed()) return;
        tmdbImporting = false;
        if (token == null) {
            Toast.makeText(this, "Не удалось прочитать TXT-файл.", Toast.LENGTH_LONG).show();
        } else if (token.isEmpty()) {
            Toast.makeText(this, "В TXT-файле должен быть только API Read Access Token TMDB.", Toast.LENGTH_LONG).show();
        } else {
            saveTmdbToken(token);
            Toast.makeText(this, "Токен TMDB сохранён.", Toast.LENGTH_SHORT).show();
        }
    }

    private void saveTmdbToken(String token) {
        store.setTmdbToken(token);
        filmCatalog.metadataSettingsChanged();
        render(true);
    }

    private void showDisplaySlider(boolean scale) {
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        String title = scale ? "Масштаб интерфейса" : "Прозрачность поверх видео";
        SeekBar slider = new SeekBar(ui);
        slider.setMax(scale ? 200 : 70);
        slider.setMin(scale ? 100 : 0);
        slider.setProgress(scale ? uiScale() : store.playbackTransparency());
        slider.setKeyProgressIncrement(5);
        slider.setContentDescription(title);
        TextView value = text(ui, getString(R.string.percent_value, slider.getProgress()), 16, WHITE, 500);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                value.setText(getString(R.string.percent_value, progress));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        LinearLayout body = column(ui);
        padding(body, 20, 12, 20, 6);
        body.addView(value, MATCH, WRAP);
        body.addView(slider, MATCH, dp(ui, 48));
        AlertDialog dialog = builder.setTitle(title).setView(scrollForm(body))
                .setPositiveButton("Сохранить", (window, button) -> {
                    if (scale) {
                        setUiScale(slider.getProgress());
                        return;
                    }
                    store.setPlaybackTransparency(slider.getProgress());
                    renderNav();
                    render(true);
                    if (playbackMenu()) guideCards.notifyDataSetChanged();
                }).setNegativeButton("Отмена", null).create();
        dialog.setOnShowListener(window -> slider.requestFocus());
        showDialog(dialog);
    }

    private boolean canWriteDownloads() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void saveDiagnosticsFile() {
        if (pendingDiagnosticsPermission) return;
        if (canWriteDownloads()) {
            writeDiagnosticsFile();
        } else {
            pendingDiagnosticsPermission = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, DIAGNOSTICS_PERMISSION);
        }
    }

    private void writeDiagnosticsFile() {
        Diagnostics.exportToDownloads(this, success -> runOnUiThread(() -> {
            if (!isDestroyed()) {
                Toast.makeText(this, success ? "Журнал сохранён в «Загрузки»" : "Не удалось записать журнал в «Загрузки»",
                        Toast.LENGTH_SHORT).show();
            }
        }));
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != DIAGNOSTICS_PERMISSION || !pendingDiagnosticsPermission) return;
        pendingDiagnosticsPermission = false;
        if (results.length == 1 && results[0] == PackageManager.PERMISSION_GRANTED && canWriteDownloads()) {
            writeDiagnosticsFile();
        } else {
            Toast.makeText(this, "Для записи в «Загрузки» разрешите доступ к файлам в настройках приложения.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void showGuideRefresh() {
        Store.GuideRefresh[] options = Store.GuideRefresh.values();
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i].label;
        showDialog(dialogBuilder().setTitle("Частота обновления телегида")
                .setSingleChoiceItems(labels, guideRefresh.ordinal(), (dialog, selected) -> {
                    guideRefresh = options[selected];
                    store.setGuideRefresh(guideRefresh);
                    dialog.dismiss();
                    if (guideRefreshDue()) startGuide(true);
                    else render(true);
                }).setNegativeButton("Закрыть", null).create());
    }

    private void panelTitle(String name, String kind) {
        LinearLayout row = row(this);
        row.addView(new Ui.Icon(this, kind, MINT, 19), dp(this, 22), dp(this, 22));
        gap(row, 8);
        row.addView(text(this, name, 20, WHITE, 700), WRAP, WRAP);
        content.addView(row, MATCH, WRAP);
        gap(content, 11);
    }

    private LinearLayout panel() {
        LinearLayout panel = column(this);
        panel.setBackground(background(this, PANEL, 17, BORDER));
        applyPanelOpacity(panel);
        padding(panel, 15, 15, 15, 15);
        return panel;
    }

    private void showPlaylists() {
        if (catalogWorking || checkingPublicPlaylist || configurationWorking) return;
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        LinearLayout form = column(ui);
        padding(form, 20, 10, 20, 12);
        AlertDialog dialog = builder.setTitle("Плейлисты").setView(scrollForm(form))
                .setNegativeButton("Закрыть", null).create();
        form.addView(text(ui, "Мои каналы", 17, WHITE, 700), MATCH, WRAP);
        gap(form, 8);
        Map<String, String> personal = store.personalPlaylists();
        Store.Source current = store.source();
        for (Map.Entry<String, String> entry : personal.entrySet()) {
            String address = entry.getKey();
            boolean active = current != null && current.address.equals(address);
            addPlaylistChoice(form, entry.getValue() + (active ? " · подключён" : ""), () -> {
                dialog.dismiss();
                if (!active || catalog == null) fetchPlaylist(address, false);
            });
        }
        addPlaylistChoice(form, "Добавить ссылку", () -> {
            dialog.dismiss();
            showPlaylistDialog();
        });
        gap(form, 16);
        form.addView(text(ui, "Бесплатные каналы, найденные в интернете", 17, WHITE, 700), MATCH, WRAP);
        gap(form, 8);
        for (PublicPlaylists.Source source : PublicPlaylists.SOURCES) {
            addPlaylistChoice(form, source.name, () -> {
                dialog.dismiss();
                checkPublicPlaylist(source);
            });
        }
        showDialog(dialog);
    }

    private void addPlaylistChoice(LinearLayout form, String label, Runnable action) {
        TextView item = text(form.getContext(), label, 15, WHITE, 500);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setMinHeight(dp(form.getContext(), 48));
        padding(item, 10, 8, 10, 8);
        click(item, NAV, 10, 0, action);
        form.addView(item, MATCH, WRAP);
        gap(form, 5);
    }

    private void checkPublicPlaylist(PublicPlaylists.Source source) {
        if (catalogWorking || checkingPublicPlaylist) return;
        checkingPublicPlaylist = true;
        sourceError = "";
        render(true);
        catalogWorker.execute(() -> {
            try {
                PublicPlaylists.Checked checked = PublicPlaylists.check(source);
                handler.post(() -> showPublicPlaylistResult(checked));
            } catch (IOException | SecurityException error) {
                handler.post(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    checkingPublicPlaylist = false;
                    sourceError = "Не удалось проверить «" + source.name + "». " + describe(error);
                    if (tab == SOURCES) render(true);
                    else Toast.makeText(this, sourceError, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void showPublicPlaylistResult(PublicPlaylists.Checked checked) {
        if (isDestroyed() || isFinishing()) return;
        checkingPublicPlaylist = false;
        if (tab == SOURCES) render(true);
        String available = checked.tested == 0 ? "Нет подходящих потоков для быстрой проверки."
                : "Получены медиаданные от " + checked.available + " из " + checked.tested + " проверенных каналов.";
        String replacement = store.source() == null ? "" : "\n\nПодключение заменит текущий плейлист.";
        showDialog(dialogBuilder().setTitle(checked.source.name)
                .setMessage("Найдено каналов: " + checked.channels + ".\n" + available
                        + "\n\nЭто выборочная проверка. Доступность зависит от сети и региона." + replacement)
                .setNegativeButton("Отмена", null)
                .setPositiveButton(checked.available == 0 ? "Подключить всё равно" : "Подключить",
                        (dialog, button) -> connectPublicPlaylist(checked)).create());
    }

    private void connectPublicPlaylist(PublicPlaylists.Checked checked) {
        if (catalogWorking || configurationWorking) {
            Toast.makeText(this, "Дождитесь завершения текущей операции.", Toast.LENGTH_SHORT).show();
            return;
        }
        Store.Source previous = store.source();
        selectTab(SOURCES);
        catalogWorking = true;
        sourceError = "";
        render(true);
        runCatalog(() -> store.connectPublicPlaylist(checked, previous), false, false);
    }

    private void showPlaylistDialog() {
        if (catalogWorking) return;
        showLinkDialog(false);
    }

    private void showGuideDialog() {
        showLinkDialog(true);
    }

    private void showLinkDialog(boolean guideLink) {
        AlertDialog.Builder builder = dialogBuilder();
        Context ui = builder.getContext();
        LinearLayout form = column(ui);
        padding(form, 22, 14, 22, 8);
        TextView help = text(ui, guideLink ? "Вставьте адрес файла XMLTV или XMLTV.GZ." : "Вставьте ссылку на ваш плейлист M3U или M3U8.", 14, SECONDARY, 400);
        form.addView(help, MATCH, WRAP);
        gap(form, 13);
        EditText name = guideLink ? null : field(ui, "Название плейлиста");
        if (name != null) {
            name.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            form.addView(name, MATCH, dp(ui, 51));
            gap(form, 8);
        }
        EditText url = field(ui, "https://");
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        String previous = guideLink ? store.manualGuide() : "";
        url.setText(previous);
        url.setSelectAllOnFocus(true);
        form.addView(url, MATCH, dp(ui, 51));
        builder
                .setTitle(guideLink ? "Источник телепрограммы" : "Подписка M3U")
                .setView(scrollForm(form)).setNegativeButton("Отмена", null)
                .setPositiveButton(guideLink ? "Сохранить" : "Подключить", null);
        if (!guideLink) builder.setNeutralButton("Файл", (dialog, button) -> chooseFile());
        if (guideLink && !previous.isEmpty()) builder.setNeutralButton("Удалить", (dialog, button) -> updateManualGuide(""));
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(unused -> {
            View positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Runnable submit = () -> {
                String address = Playlist.resolve("", url.getText().toString().trim());
                if (address.isEmpty()) {
                    url.setError("Введите ссылку HTTP или HTTPS");
                    return;
                }
                dialog.dismiss();
                if (guideLink) updateManualGuide(address);
                else {
                    selectTab(SOURCES);
                    fetchPlaylist(address, false, name.getText().toString().trim());
                }
            };
            positive.setOnClickListener(v -> submit.run());
            url.setOnEditorActionListener((view, action, event) -> {
                if (action == EditorInfo.IME_ACTION_DONE) { submit.run(); return true; }
                return false;
            });
        });
        showDialog(dialog);
    }

    private void updateManualGuide(String address) {
        store.setManualGuide(address);
        startGuide(false);
        if (catalog == null || catalog.playlist.channels.isEmpty()) render(true);
    }

    private void exportConfiguration() {
        if (configurationWorking || catalogWorking) return;
        showDialog(dialogBuilder().setTitle("Сохранить конфигурацию")
                .setMessage("Архив содержит настройки, текущий плейлист, ссылки и названия из «Моих каналов» и токен TMDB, если он подключён. Храните архив в личной папке.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Выбрать папку", (dialog, button) -> {
                    Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "Efir-config.zip");
                    try {
                        startActivityForResult(picker, EXPORT_CONFIGURATION);
                    } catch (android.content.ActivityNotFoundException ignored) {
                        Toast.makeText(this, "На устройстве нет приложения для сохранения файлов.", Toast.LENGTH_LONG).show();
                    }
                }).create());
    }

    private void chooseConfiguration() {
        if (configurationWorking || catalogWorking) return;
        showDialog(dialogBuilder().setTitle("Восстановить конфигурацию")
                .setMessage("Настройки и сохранённый список «Мои каналы» будут восстановлены из архива. Если в архиве есть плейлист, он заменит текущий.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Выбрать файл", (dialog, button) -> pickDocument(IMPORT_CONFIGURATION, "*/*")).create());
    }

    private void transferConfiguration(Uri uri, boolean restore) {
        if (configurationWorking || catalogWorking) return;
        configurationWorking = true;
        if (restore) catalogWorking = true;
        Store.Source previous = store.source();
        catalogWorker.execute(() -> {
            String message;
            boolean success;
            try {
                if (restore) store.importConfiguration(uri, previous);
                else store.exportConfiguration(uri);
                message = restore ? "Конфигурация восстановлена." : "Конфигурация сохранена.";
                success = true;
            } catch (IOException | SecurityException error) {
                String detail = error.getMessage();
                message = detail != null && detail.matches("(?s).*[А-Яа-яЁё].*") ? detail
                        : restore ? "Не удалось восстановить конфигурацию." : "Не удалось сохранить конфигурацию.";
                success = false;
            }
            String result = message;
            boolean restored = restore && success;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                configurationWorking = false;
                if (restore) catalogWorking = false;
                Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                if (restored) {
                    filmCatalog.metadataSettingsChanged();
                    syncCatalog();
                    guideRefresh = store.guideRefresh();
                    if (catalog != null) startGuide(false);
                    recreate();
                }
            });
        });
    }

    private void chooseFile() {
        if (!catalogWorking) pickDocument(FILE_PICKER, "*/*");
    }

    private boolean pickDocument(int requestCode, String mimeType) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType(mimeType).addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(picker, requestCode);
            return true;
        } catch (android.content.ActivityNotFoundException ignored) {
            Toast.makeText(this, "На устройстве нет приложения для выбора файлов.", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent result) {
        super.onActivityResult(requestCode, resultCode, result);
        if (requestCode == INSTALL_PERMISSION) {
            openAppInstaller(false);
            return;
        }
        if (resultCode != RESULT_OK || result == null || result.getData() == null) return;
        Uri uri = result.getData();
        if (requestCode == IMPORT_CONFIGURATION || requestCode == EXPORT_CONFIGURATION) {
            transferConfiguration(uri, requestCode == IMPORT_CONFIGURATION);
            return;
        }
        if (requestCode == TMDB_FILE_PICKER) {
            importTmdbToken(uri);
            return;
        }
        if (requestCode != FILE_PICKER || catalogWorking) return;
        Store.Source previous = savedSource;
        selectTab(SOURCES);
        catalogWorking = true;
        sourceError = "";
        render(false);
        runCatalog(() -> store.importFile(uri, fileName(uri), previous), false, false);
    }

    private String fileName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (IllegalArgumentException | SecurityException ignored) { }
        return "Локальный плейлист";
    }

    private void confirmRemoval() {
        showDialog(dialogBuilder().setTitle("Отключить плейлист?")
                .setMessage("Приложение отключит текущий плейлист. Сохранённые ссылки останутся в «Моих каналах».")
                .setNegativeButton("Отмена", null).setPositiveButton("Отключить", (dialog, button) -> removePlaylist()).create());
    }

    private void removePlaylist() {
        if (catalogWorking) return;
        Store.Source removing = savedSource;
        catalogWorking = true;
        guideWorking = false;
        render(true);
        catalogWorker.execute(() -> {
            try {
                store.remove(removing);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    savedSource = null;
                    catalog = null;
                    guide = new Guide();
                    updateAiring();
                    guideCards.submitList(null);
                    movies.clear();
                    series.clear();
                    catalogWorking = false;
                    sourceError = "";
                    render(false);
                });
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    catalogWorking = false;
                    sourceError = describe(error);
                    render(true);
                });
            }
        });
    }

    private void playOnRemoteConfirm(View card, Runnable play) {
        card.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER
                    && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) play.run();
            return true;
        });
    }

    private void openShow(Show show) {
        if (show.entries.size() == 1) {
            play(show.lead);
            return;
        }
        String[] episodes = new String[show.entries.size()];
        for (int i = 0; i < episodes.length; i++) {
            Playlist.Entry entry = show.entries.get(i);
            episodes[i] = entry.episodeLabel.isEmpty() ? entry.title : entry.episodeLabel;
        }
        showDialog(dialogBuilder().setTitle(show.title).setItems(episodes, (dialog, position) -> play(show.entries.get(position)))
                .setNegativeButton("Закрыть", null).create());
    }

    private void playLastChannelOnStartup(Store.Catalog loaded) {
        if (!startupPlaybackPending || !visible || loaded == null || isFinishing() || isDestroyed()) return;
        Store.Source active = store.source();
        if (active == null || !active.file.equals(loaded.source.file)) return;
        startupPlaybackPending = false;
        if (FloatingPlayer.isActive()) return;
        Playlist.Entry last = store.lastChannel(loaded);
        if (last != null) play(last, loaded);
    }

    private void play(Playlist.Entry entry) {
        startupPlaybackPending = false;
        play(entry, catalog);
    }

    private void play(Playlist.Entry entry, Store.Catalog active) {
        hideKeyboard();
        Intent player = PlayerActivity.intent(this, entry);
        if (entry.kind == Playlist.Kind.LIVE) {
            Store.SavedGuide cached = store.cachedGuide(active);
            if (active == catalog) PlayerActivity.putChannelInfo(player, entry, guide);
            else if (cached != null) PlayerActivity.putChannelInfo(player, entry, cached.guide);
            if (active != null) player.putExtra("source_id", active.source.id);
        }
        if (playbackMenu()) {
            setResult(RESULT_OK, player);
            finish();
        } else {
            startActivity(player);
        }
    }

    private void empty(String kind, String title, String detail, String action, Runnable listener) {
        LinearLayout box = panel();
        padding(box, 17, 18, 17, 18);
        Ui.Icon icon = new Ui.Icon(this, kind, MINT, 23);
        icon.setBackground(background(this, MINT_PANEL, 13, 0));
        box.addView(icon, dp(this, 47), dp(this, 47));
        gap(box, 13);
        box.addView(text(this, title, 19, WHITE, 700), MATCH, WRAP);
        gap(box, 8);
        box.addView(text(this, detail, 14, SECONDARY, 400), MATCH, WRAP);
        if (action != null) {
            gap(box, 15);
            box.addView(action(action, "chevron", true, listener), WRAP, dp(this, 45));
        }
        content.addView(box, MATCH, WRAP);
    }

    private void more(int total) {
        if (total <= limit) return;
        content.addView(action("Показать ещё", "plus", false, () -> {
            limit += PAGE_SIZE;
            render(true);
        }), MATCH, dp(this, 46));
    }

    private View action(String label, String icon, boolean accent, Runnable listener) {
        return action(this, label, icon, accent, listener);
    }

    private View action(Context ui, String label, String icon, boolean accent, Runnable listener) {
        LinearLayout button = row(ui);
        button.setGravity(Gravity.CENTER);
        int foreground = accent ? DARK_MINT : WHITE;
        click(button, accent ? MINT : 0xff1d2c3a, 12, accent ? 0 : BORDER, listener);
        button.setTag("action-" + label);
        padding(button, 12, 4, 12, 4);
        button.addView(new Ui.Icon(ui, icon, foreground, 17), dp(ui, 20), dp(ui, 20));
        gap(button, 7);
        button.addView(text(ui, label, 14, foreground, 700), WRAP, WRAP);
        return button;
    }

    private View iconButton(String name, String description, Runnable listener) {
        Ui.Icon button = new Ui.Icon(this, name, SECONDARY, 20);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        button.setContentDescription(description);
        button.setTag("icon-" + description);
        click(button, NAV, 13, BORDER, listener);
        return button;
    }

    private EditText field(Context ui, String hint) {
        EditText input = new EditText(ui);
        input.setSingleLine();
        input.setTextColor(color(ui, WHITE));
        input.setHintTextColor(color(ui, MUTED));
        input.setTextSize(15);
        input.setHint(hint);
        input.setBackground(background(ui, PANEL, 12, BORDER));
        padding(input, 12, 4, 12, 4);
        return input;
    }

    private ImageView picture(Context ui, String url, ImageView.ScaleType scale) {
        ImageView picture = new ImageView(ui);
        picture.setScaleType(scale);
        picture.setVisibility(View.INVISIBLE);
        picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        posters.load(url, picture);
        return picture;
    }

    private static String counted(int amount, String one, String few, String many) {
        int lastTwo = amount % 100;
        int last = amount % 10;
        if (lastTwo >= 11 && lastTwo <= 14) return amount + " " + many;
        if (last == 1) return amount + " " + one;
        return amount + " " + (last >= 2 && last <= 4 ? few : many);
    }

    static String format(DateTimeFormatter formatter, long time) {
        return formatter.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()));
    }

    private static String describe(Exception error) {
        if (error instanceof SocketTimeoutException) return "Источник отвечает слишком долго. Попробуйте ещё раз.";
        if (error instanceof UnknownHostException) return "Источник недоступен. Проверьте ссылку и подключение.";
        String message = error.getMessage();
        if (message != null && message.matches("(?s).*[А-Яа-яЁё].*")) return message;
        return "Не удалось загрузить плейлист. Проверьте источник и подключение.";
    }
}
