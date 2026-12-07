package ru.mehanik88.efir;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class Store {
    private static final long PLAYLIST_LIMIT = 40L * 1024 * 1024;
    private static final long GUIDE_LIMIT = 256L * 1024 * 1024;
    private static final long EPG_ONE_LIMIT = 512L * 1024 * 1024;
    private static final long EPG_ONE_CACHE_AGE = 12 * 3_600_000L;
    private static final String EPG_ONE = "https://cdn.epg.one/edem.xml.gz";
    private static final String IPTVX = "https://iptvx.one/epg/epg.xml.gz";
    private static final String EPG_PW = "https://epg.pw/xmltv/epg_";
    private static final String EPG_SHARE = "https://epgshare01.online/epgshare01/epg_ripper_";
    private static final Object CATALOG_LOCK = new Object();
    private static final Object GUIDE_LOCK = new Object();
    private static volatile Catalog currentCatalog;
    private static volatile SavedGuide currentGuide;
    private static final ExecutorService GUIDE_WORKER = Executors.newSingleThreadExecutor();
    private static final List<Runnable> GUIDE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler GUIDE_EVENTS = new Handler(Looper.getMainLooper());
    private static volatile GuideRequest guideRequest;

    private static final class GuideRequest {
        final Catalog catalog;

        GuideRequest(Catalog catalog) { this.catalog = catalog; }
    }
    private final Context context;
    private final SharedPreferences preferences;
    private final File directory;

    enum GuideRefresh {
        HOURLY(1, "Каждый час"), FOUR_HOURS(4, "Каждые 4 часа"), TWELVE_HOURS(12, "Каждые 12 часов"),
        DAILY(24, "Раз в сутки"), MANUAL(0, "Вручную");

        final long interval;
        final String label;

        GuideRefresh(int hours, String label) {
            interval = hours * 3_600_000L;
            this.label = label;
        }

        boolean due(long checkedAt, long now) {
            return interval > 0 && (checkedAt == 0 || now - checkedAt >= interval);
        }
    }

    static final class Source {
        final String id;
        final String address;
        final String base;
        final String file;
        final String name;
        final long updatedAt;

        Source(String id, String address, String base, String file, String name, long updatedAt) {
            this.id = id;
            this.address = address;
            this.base = base;
            this.file = file;
            this.name = name;
            this.updatedAt = updatedAt;
        }

        boolean isRemote() { return !address.isEmpty(); }
    }

    static final class Catalog {
        final Source source;
        final Playlist playlist;

        Catalog(Source source, Playlist playlist) {
            this.source = source;
            this.playlist = playlist;
        }
    }

    static final class SavedGuide {
        final Guide guide;
        final long checkedAt;
        final String playlistFile;
        final boolean restoring;

        SavedGuide(Guide guide, long checkedAt, String playlistFile, boolean restoring) {
            this.guide = guide;
            this.checkedAt = checkedAt;
            this.playlistFile = playlistFile;
            this.restoring = restoring;
        }
    }

    Store(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences("sources", Context.MODE_PRIVATE);
        directory = this.context.getFilesDir();
    }

    String tmdbToken() { return preferences.getString("tmdb_read_token", ""); }

    void setTmdbToken(String token) {
        if (token.isEmpty()) preferences.edit().remove("tmdb_read_token").apply();
        else preferences.edit().putString("tmdb_read_token", token).apply();
    }

    String theme() { return preferences.getString("theme", "night"); }
    boolean playLastChannelOnLaunch() { return preferences.getBoolean("play_last_channel_on_launch", true); }
    void setPlayLastChannelOnLaunch(boolean enabled) {
        preferences.edit().putBoolean("play_last_channel_on_launch", enabled).apply();
    }

    int videoScale() { return preferences.getInt("video_scale", 0); }
    int airingTimeOrder() {
        int legacy = preferences.getInt("airing_sort", 0);
        return preferences.getInt("airing_time_order", legacy >= 0 && legacy <= 2 ? legacy : 0);
    }

    int airingRatingSource() {
        return preferences.getInt("airing_rating_source", preferences.getInt("airing_sort", 0) == 4 ? 4 : 3);
    }

    void setTheme(String theme) { preferences.edit().putString("theme", theme).apply(); }
    void setVideoScale(int mode) { preferences.edit().putInt("video_scale", mode).apply(); }
    void setAiringTimeOrder(Airing.Sort time) { preferences.edit().putInt("airing_time_order", time.ordinal()).apply(); }
    void setAiringRatingSource(Airing.Sort source) { preferences.edit().putInt("airing_rating_source", source.ordinal()).apply(); }

    int playbackTransparency() { return Math.max(0, Math.min(70, preferences.getInt("playback_transparency", 25))); }
    void setPlaybackTransparency(int value) { preferences.edit().putInt("playback_transparency", value).apply(); }

    void rememberChannel(String sourceId, String channel) {
        if (sourceId.isEmpty() || channel.isEmpty() || !sourceId.equals(preferences.getString("source_id", ""))) return;
        List<String> keys = recentChannelKeys(sourceId);
        keys.remove(channel);
        keys.add(0, channel);
        if (keys.size() > 20) keys.subList(20, keys.size()).clear();
        preferences.edit().putString("recent_channels_" + sourceId, new JSONArray(keys).toString()).apply();
    }

    Playlist.Entry lastChannel(Catalog catalog) {
        List<String> keys = recentChannelKeys(catalog.source.id);
        if (keys.isEmpty()) return null;
        String lastKey = catalog.playlist.preferredChannelKey(keys.get(0));
        for (Playlist.Entry channel : catalog.playlist.channels) {
            if (lastKey.equals(LiveBrowser.channelKey(channel))) return channel;
        }
        return null;
    }

    List<Playlist.Entry> recentChannels(Catalog catalog) {
        Map<String, Playlist.Entry> byKey = new java.util.HashMap<>();
        for (Playlist.Entry channel : catalog.playlist.channels) byKey.putIfAbsent(LiveBrowser.channelKey(channel), channel);
        List<Playlist.Entry> recent = new ArrayList<>();
        for (String key : recentChannelKeys(catalog.source.id)) {
            Playlist.Entry channel = byKey.get(catalog.playlist.preferredChannelKey(key));
            if (channel != null && !recent.contains(channel)) recent.add(channel);
        }
        return recent;
    }

    private List<String> recentChannelKeys(String sourceId) {
        Set<String> keys = new LinkedHashSet<>();
        try {
            JSONArray entries = new JSONArray(preferences.getString("recent_channels_" + sourceId, "[]"));
            for (int i = 0; i < entries.length() && keys.size() < 20; i++) {
                String key = entries.optString(i);
                if (!key.isEmpty()) keys.add(key);
            }
        } catch (JSONException ignored) { }
        return new ArrayList<>(keys);
    }

    boolean findPublicGuide() { return preferences.getBoolean("public_guide", true); }
    String manualGuide() { return preferences.getString("manual_guide", ""); }

    GuideRefresh guideRefresh() {
        String value = preferences.getString("guide_refresh", GuideRefresh.FOUR_HOURS.name());
        try { return GuideRefresh.valueOf(value); }
        catch (IllegalArgumentException ignored) { return GuideRefresh.FOUR_HOURS; }
    }

    void setGuideRefresh(GuideRefresh refresh) {
        preferences.edit().putString("guide_refresh", refresh.name()).apply();
    }

    void setFindPublicGuide(boolean enabled) {
        preferences.edit().putBoolean("public_guide", enabled).apply();
    }

    void setManualGuide(String address) {
        preferences.edit().putString("manual_guide", address).apply();
    }

    Source source() {
        String id = preferences.getString("source_id", "");
        if (id.isEmpty()) return null;
        return new Source(id, preferences.getString("address", ""), preferences.getString("base", ""),
                preferences.getString("playlist_file", ""), preferences.getString("name", ""),
                preferences.getLong("updated_at", 0));
    }

    boolean beginAutomaticPlaylistRefresh(Source source, long now, long retryDelay) {
        String previousSource = preferences.getString("playlist_refresh_source", "");
        long previousTime = preferences.getLong("playlist_refresh_time", 0);
        if (source.id.equals(previousSource) && now >= previousTime && now - previousTime < retryDelay) return false;
        preferences.edit().putString("playlist_refresh_source", source.id).putLong("playlist_refresh_time", now).apply();
        return true;
    }

    Catalog cachedCatalog(Source source) {
        Catalog cached = currentCatalog;
        return cached != null && source != null && cached.source.file.equals(source.file) ? cached : null;
    }

    Catalog readCatalog(Source source) throws IOException {
        synchronized (CATALOG_LOCK) {
            Catalog cached = cachedCatalog(source);
            if (cached != null) return cached;
            Catalog loaded = parseCatalog(source);
            Source active = source();
            if (active != null && active.file.equals(source.file)) currentCatalog = loaded;
            return loaded;
        }
    }

    private Catalog parseCatalog(Source source) throws IOException {
        try (InputStream input = new FileInputStream(new File(directory, source.file))) {
            return new Catalog(source, Playlist.read(input, source.base));
        }
    }

    Catalog fetch(String address, Source previous) throws IOException {
        try (Network.Response response = Network.open(address, PLAYLIST_LIMIT, 12_000, "*/*")) {
            String host = Uri.parse(address).getHost();
            String id = previous != null && previous.address.equals(address) ? previous.id : UUID.randomUUID().toString();
            return savePlaylist(id, address, response.url, host == null ? "Подписка M3U" : host, response.input, previous);
        }
    }

    Catalog importFile(Uri uri, String name, Source previous) throws IOException {
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("Не удалось открыть выбранный файл.");
        try (InputStream decoded = Network.decoded(input, PLAYLIST_LIMIT)) {
            return savePlaylist(UUID.randomUUID().toString(), "", "", name, decoded, previous);
        }
    }

    private Catalog savePlaylist(String id, String address, String base, String name, InputStream input, Source previous)
            throws IOException {
        File destination = File.createTempFile("playlist-", ".m3u", directory);
        boolean saved = false;
        try {
            try (FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[16384];
                for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
                output.getFD().sync();
            }
            Source source = new Source(id, address, base, destination.getName(), name, System.currentTimeMillis());
            Catalog catalog = parseCatalog(source);
            synchronized (CATALOG_LOCK) {
                Source active = source();
                if (active == null ? previous != null : previous == null || !active.file.equals(previous.file)) {
                    throw new IOException("Плейлист уже изменён. Повторите обновление.");
                }
                if (!preferences.edit().putString("source_id", source.id).putString("address", source.address)
                        .putString("base", source.base).putString("playlist_file", source.file).putString("name", source.name)
                        .putLong("updated_at", source.updatedAt).commit()) throw new IOException("Не удалось сохранить плейлист.");
                currentCatalog = catalog;
                saved = true;
                if (previous != null) {
                    new File(directory, previous.file).delete();
                    if (!source.id.equals(previous.id)) clearSourceData(previous);
                }
            }
            return catalog;
        } finally {
            if (!saved) destination.delete();
        }
    }

    void remove(Source source) throws IOException {
        synchronized (CATALOG_LOCK) {
            Source active = source();
            if (active == null) return;
            if (source == null || !active.file.equals(source.file)) throw new IOException("Плейлист уже изменён.");
            if (!preferences.edit().remove("source_id").remove("address").remove("base").remove("playlist_file")
                    .remove("name").remove("updated_at").commit()) throw new IOException("Не удалось удалить подписку.");
            currentCatalog = null;
            new File(directory, source.file).delete();
            clearSourceData(source);
        }
    }

    private void clearSourceData(Source source) {
        synchronized (GUIDE_LOCK) {
            currentGuide = null;
            preferences.edit().remove("recent_channels_" + source.id).apply();
            guideFile(source).delete();
            startupGuideFile(source).delete();
            epgOneFile(source).delete();
        }
    }

    SavedGuide cachedGuide(Catalog catalog) {
        SavedGuide cached = currentGuide;
        return cached != null && catalog != null && cached.playlistFile.equals(catalog.source.file) ? cached : null;
    }

    void restoreStartupGuide(Catalog catalog) {
        synchronized (GUIDE_LOCK) {
            if (cachedGuide(catalog) == null) loadStartupGuide(catalog, System.currentTimeMillis());
        }
    }

    private GuideCache.Snapshot loadStartupGuide(Catalog catalog, long now) {
        long started = System.nanoTime();
        GuideCache.Snapshot startup = readGuideFile(startupGuideFile(catalog.source), now);
        if (!startup.guide.schedules.isEmpty()) {
            restoreGuideSnapshot(catalog, new SavedGuide(startup.guide, startup.checkedAt, catalog.source.file, true));
            Diagnostics.log(context, "guide_cache_startup", "schedules=" + startup.guide.schedules.size() + Diagnostics.elapsed(started));
        }
        return startup;
    }

    SavedGuide readGuide(Catalog catalog) {
        synchronized (GUIDE_LOCK) {
            SavedGuide cached = cachedGuide(catalog);
            if (cached != null && !cached.restoring) return cached;
            long started = System.nanoTime();
            long now = System.currentTimeMillis();
            GuideCache.Snapshot startup = cached == null ? loadStartupGuide(catalog, now)
                    : new GuideCache.Snapshot(cached.guide, cached.checkedAt);
            GuideCache.Snapshot full = readGuideFile(guideFile(catalog.source), now);
            boolean usableFull = !full.guide.schedules.isEmpty();
            GuideCache.Snapshot restored = usableFull || startup.guide.schedules.isEmpty() ? full : startup;
            if (restored.guide.schedules.isEmpty() && restored.checkedAt == 0) {
                GuideCache.Snapshot supplement = readGuideFile(epgOneFile(catalog.source), now);
                if (!supplement.guide.schedules.isEmpty()) restored = new GuideCache.Snapshot(supplement.guide, 0);
            }
            if (startup.guide.schedules.isEmpty() && !restored.guide.schedules.isEmpty()) {
                restoreGuideSnapshot(catalog, new SavedGuide(restored.guide, restored.checkedAt, catalog.source.file, true));
            }
            Guide indexed = new Guide();
            indexed.schedules.putAll(restored.guide.schedules);
            indexed.channelInfo.putAll(restored.guide.channelInfo);
            indexed.indexTitles(catalog.playlist.channels);
            SavedGuide result = new SavedGuide(indexed, restored.checkedAt, catalog.source.file, false);
            restoreGuideSnapshot(catalog, result);
            Diagnostics.log(context, "guide_cache", "schedules=" + indexed.schedules.size()
                    + " checked_at=" + result.checkedAt + Diagnostics.elapsed(started));
            if (usableFull && (startup.checkedAt != full.checkedAt || startup.guide.schedules.isEmpty())) {
                saveGuide(catalog.source, startupGuideFile(catalog.source), full.guide, full.checkedAt, true);
            }
            return result;
        }
    }

    private void restoreGuideSnapshot(Catalog catalog, SavedGuide snapshot) {
        if (currentCatalog != catalog) return;
        currentGuide = snapshot;
        notifyGuideChanged();
    }

    private GuideCache.Snapshot readGuideFile(AtomicFile file, long now) {
        try (Reader input = new BufferedReader(new InputStreamReader(file.openRead(), StandardCharsets.UTF_8))) {
            return GuideCache.read(input, now);
        } catch (FileNotFoundException ignored) {
            return new GuideCache.Snapshot(new Guide(), 0);
        } catch (IOException | IllegalArgumentException | IllegalStateException error) {
            Diagnostics.log(context, "guide_cache_error", "error=" + error.getClass().getSimpleName());
            return new GuideCache.Snapshot(new Guide(), 0);
        }
    }

    void addGuideListener(Runnable listener) { GUIDE_LISTENERS.add(listener); }

    void removeGuideListener(Runnable listener) { GUIDE_LISTENERS.remove(listener); }

    boolean guideUpdating(Catalog catalog) {
        GuideRequest request = guideRequest;
        return request != null && request.catalog == catalog;
    }

    private static void notifyGuideChanged() {
        GUIDE_EVENTS.post(() -> GUIDE_LISTENERS.forEach(Runnable::run));
    }

    // Requests come from the UI thread. A change to guide settings can supersede an in-flight request.
    void updateGuide(Catalog catalog, boolean keepCached) {
        if (catalog != currentCatalog || catalog.playlist.channels.isEmpty() || keepCached && guideUpdating(catalog)) return;
        GuideRequest request = new GuideRequest(catalog);
        guideRequest = request;
        String manual = manualGuide();
        boolean publicSources = findPublicGuide();
        notifyGuideChanged();
        GUIDE_WORKER.execute(() -> {
            BooleanSupplier cancelled = () -> guideRequest != request || currentCatalog != catalog;
            try {
                if (cancelled.getAsBoolean()) return;
                SavedGuide cached = readGuide(catalog);
                if (cancelled.getAsBoolean()) return;
                long now = System.currentTimeMillis();
                long started = System.nanoTime();
                Diagnostics.log(context, "guide_start", "channels=" + catalog.playlist.channels.size() + " public=" + publicSources);
                Guide result = findGuide(catalog, manual, publicSources, now, cancelled, first -> {
                    if (cancelled.getAsBoolean()) return;
                    Guide preview = new Guide();
                    preview.fillGaps(first, now);
                    if (keepCached) preview.fillGaps(cached.guide, now);
                    preview.indexTitles(catalog.playlist.channels);
                    publishGuide(catalog, request, preview, cached.checkedAt);
                    Diagnostics.log(context, "guide_available", "schedules=" + preview.schedules.size() + Diagnostics.elapsed(started));
                });
                if (cancelled.getAsBoolean()) return;
                if (keepCached || result.schedules.isEmpty()) result.fillGaps(cached.guide, now);
                result.indexTitles(catalog.playlist.channels);
                if (cancelled.getAsBoolean()) return;
                boolean saved;
                synchronized (GUIDE_LOCK) {
                    if (cancelled.getAsBoolean()) return;
                    saved = saveGuide(catalog.source, guideFile(catalog.source), result, now, false);
                }
                publishGuide(catalog, request, result, now);
                if (saved) {
                    synchronized (GUIDE_LOCK) {
                        if (!cancelled.getAsBoolean()) saveGuide(catalog.source, startupGuideFile(catalog.source), result, now, true);
                    }
                }
                Diagnostics.log(context, "guide_ready", "schedules=" + result.schedules.size() + " saved=" + saved + Diagnostics.elapsed(started));
            } finally {
                GUIDE_EVENTS.post(() -> {
                    if (guideRequest != request) return;
                    guideRequest = null;
                    notifyGuideChanged();
                });
            }
        });
    }

    private void publishGuide(Catalog catalog, GuideRequest request, Guide guide, long checkedAt) {
        synchronized (GUIDE_LOCK) {
            if (guideRequest != request || currentCatalog != catalog) return;
            currentGuide = new SavedGuide(guide, checkedAt, catalog.source.file, false);
        }
        notifyGuideChanged();
    }

    private boolean saveGuide(Source source, AtomicFile file, Guide guide, long checkedAt, boolean startup) {
        Source active = source();
        if (active == null || !active.file.equals(source.file)) return false;
        FileOutputStream stream = null;
        try {
            stream = file.startWrite();
            GuideCache.write(new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8)),
                    guide, checkedAt, System.currentTimeMillis(), startup);
            file.finishWrite(stream);
            return true;
        } catch (IOException | IllegalArgumentException error) {
            if (stream != null) file.failWrite(stream);
            Diagnostics.log(context, "guide_cache_write_error", "error=" + error.getClass().getSimpleName());
            return false;
        }
    }

    private AtomicFile startupGuideFile(Source source) {
        return new AtomicFile(new File(directory, "guide-startup-" + source.id + ".json"));
    }

    private AtomicFile guideFile(Source source) {
        return new AtomicFile(new File(directory, "guide-" + source.id + ".json"));
    }

    private AtomicFile epgOneFile(Source source) {
        return new AtomicFile(new File(directory, "epg-one-" + source.id + ".json"));
    }

    private Guide findGuide(Catalog catalog, String manual, boolean publicSources, long now,
                            BooleanSupplier cancelled, Consumer<Guide> firstSchedule) {
        Playlist playlist = catalog.playlist;
        List<Playlist.Entry> channels = playlist.channels;
        Guide guide = new Guide();
        Consumer<Guide> merge = new Consumer<Guide>() {
            private boolean published;

            @Override public void accept(Guide result) {
                if (result == null || cancelled.getAsBoolean()) return;
                guide.fillGaps(result, now);
                if (!published && !guide.schedules.isEmpty()) {
                    published = true;
                    firstSchedule.accept(guide);
                }
            }
        };
        Set<String> providers = new LinkedHashSet<>();
        if (!manual.isEmpty()) providers.add(manual);
        providers.addAll(playlist.guides);
        boolean hasIptvx = false, hasEpgOne = false;
        for (String address : providers) {
            if (cancelled.getAsBoolean()) return guide;
            Guide loaded = downloadGuide(address, channels, now, true, cancelled);
            if (loaded == null) continue;
            merge.accept(loaded);
            if (loaded.schedules.isEmpty()) continue;
            if (hasHost(address, "iptvx.one")) hasIptvx = true;
            Uri uri = Uri.parse(address);
            String path = uri.getPath();
            if (isEpgOne(address) && path != null && (path.endsWith("/edem.xml.gz") || path.endsWith("/epg.xml.gz")
                    || path.endsWith("/epg2.xml.gz") || path.endsWith("/pp.xml.gz"))) hasEpgOne = true;
        }
        if (!publicSources) return guide;
        for (String country : playlist.guideRegions()) {
            if (cancelled.getAsBoolean()) break;
            boolean covered = guide.covers(channels, now);
            if (country.equals("RU")) {
                if (!hasIptvx && (!covered || guide.lacksDetails(channels, now, false))) {
                    merge.accept(downloadGuide(IPTVX, channels, now, false, cancelled));
                }
                if (!hasEpgOne && !cancelled.getAsBoolean()
                        && (!guide.covers(channels, now) || guide.lacksDetails(channels, now, true))) {
                    boolean trustNumericIds = playlist.guides.stream().anyMatch(Store::isEpgOne)
                            || hasHost(catalog.source.address, "ilook.tv");
                    merge.accept(epgOneSupplement(catalog, now, trustNumericIds, cancelled));
                }
            } else if (!covered && hasEpgShare(country)) {
                String region = country.equals("GB") ? "UK1" : country.equals("US") ? "US2" : country + "1";
                merge.accept(downloadGuide(EPG_SHARE + region + ".xml.gz", channels, now, false, cancelled));
            }
            String fallback = EPG_PW + country + ".xml.gz";
            if (!cancelled.getAsBoolean() && !guide.covers(channels, now) && hasEpgPw(country) && !providers.contains(fallback)) {
                merge.accept(downloadGuide(fallback, channels, now, false, cancelled));
            }
        }
        return guide;
    }

    private Guide epgOneSupplement(Catalog catalog, long now, boolean trustNumericIds, BooleanSupplier cancelled) {
        AtomicFile file = epgOneFile(catalog.source);
        GuideCache.Snapshot cached;
        synchronized (GUIDE_LOCK) {
            cached = readGuideFile(file, now);
        }
        if (cached.checkedAt >= catalog.source.updatedAt && now - cached.checkedAt < EPG_ONE_CACHE_AGE) return cached.guide;
        Guide loaded = downloadGuide(EPG_ONE, catalog.playlist.channels, now, trustNumericIds, cancelled);
        if (loaded == null) return cached.guide;
        synchronized (GUIDE_LOCK) {
            if (!cancelled.getAsBoolean()) saveGuide(catalog.source, file, loaded, now, false);
        }
        return loaded;
    }

    private static boolean hasHost(String address, String domain) {
        String host = Uri.parse(address).getHost();
        return host != null && (host.equalsIgnoreCase(domain) || host.toLowerCase(Locale.ROOT).endsWith("." + domain));
    }

    private static boolean isEpgOne(String address) {
        return hasHost(address, "epg.one") || hasHost(address, "epg.it999.ru");
    }

    private static boolean hasEpgPw(String country) {
        return !country.equals("BY") && !country.equals("KZ") && !country.equals("UA");
    }

    private static boolean hasEpgShare(String country) {
        return country.equals("KZ") || country.equals("US") || country.equals("GB")
                || country.equals("DE") || country.equals("FR") || country.equals("UA");
    }

    private Guide downloadGuide(String address, List<Playlist.Entry> channels, long now,
                                       boolean trustNumericIds, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) return null;
        long started = System.nanoTime();
        String source = isEpgOne(address) ? "epg_one" : hasHost(address, "iptvx.one") ? "iptvx"
                : hasHost(address, "epg.pw") ? "epg_pw" : hasHost(address, "epgshare01.online") ? "epgshare" : "provider_or_manual";
        long limit = isEpgOne(address) ? EPG_ONE_LIMIT : GUIDE_LIMIT;
        try (Network.Response response = Network.open(address, limit, 7_000, "application/xml, */*")) {
            Guide loaded = Guide.read(response.input, channels, now, response.url, trustNumericIds, cancelled);
            boolean stopped = cancelled.getAsBoolean();
            Diagnostics.log(context, "guide_source", "source=" + source + " schedules=" + loaded.schedules.size()
                    + " cancelled=" + stopped + Diagnostics.elapsed(started));
            return stopped || loaded.schedules.isEmpty() && loaded.channelInfo.isEmpty() ? null : loaded;
        } catch (IOException | org.xmlpull.v1.XmlPullParserException error) {
            Diagnostics.log(context, "guide_source_error", "source=" + source + " error=" + error.getClass().getSimpleName()
                    + Diagnostics.elapsed(started));
            return null;
        }
    }
}
