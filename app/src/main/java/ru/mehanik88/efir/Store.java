package ru.mehanik88.efir;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
    private static final int GUIDE_CACHE_VERSION = 6;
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

        SavedGuide(Guide guide, long checkedAt) {
            this(guide, checkedAt, "");
        }

        SavedGuide(Guide guide, long checkedAt, String playlistFile) {
            this.guide = guide;
            this.checkedAt = checkedAt;
            this.playlistFile = playlistFile;
        }
    }

    Store(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences("sources", Context.MODE_PRIVATE);
        directory = this.context.getFilesDir();
    }

    String theme() { return preferences.getString("theme", "night"); }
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
        String lastKey = keys.get(0);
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
            Playlist.Entry channel = byKey.get(key);
            if (channel != null) recent.add(channel);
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
            epgOneFile(source).delete();
        }
    }

    SavedGuide cachedGuide(Catalog catalog) {
        SavedGuide cached = currentGuide;
        return cached != null && catalog != null && cached.playlistFile.equals(catalog.source.file) ? cached : null;
    }

    SavedGuide readGuide(Catalog catalog) {
        synchronized (GUIDE_LOCK) {
            SavedGuide cached = cachedGuide(catalog);
            if (cached != null) return cached;
            long started = System.nanoTime();
            SavedGuide loaded = readGuide(guideFile(catalog.source));
            loaded.guide.indexTitles(catalog.playlist.channels);
            SavedGuide indexed = new SavedGuide(loaded.guide, loaded.checkedAt, catalog.source.file);
            Source active = source();
            if (active != null && active.file.equals(catalog.source.file)) {
                currentGuide = indexed;
                Diagnostics.log(context, "guide_cache", "schedules=" + indexed.guide.schedules.size() + Diagnostics.elapsed(started));
                notifyGuideChanged();
            }
            return indexed;
        }
    }

    private SavedGuide readGuide(AtomicFile file) {
        Guide guide = new Guide();
        try (InputStream input = new BufferedInputStream(file.openRead());
             ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[16384];
            for (int count; (count = input.read(chunk)) != -1;) {
                if (buffer.size() + count > 48 * 1024 * 1024) return new SavedGuide(new Guide(), 0);
                buffer.write(chunk, 0, count);
            }
            JSONObject stored = new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
            JSONObject programmes = stored.getJSONObject("programmes");
            for (java.util.Iterator<String> keys = programmes.keys(); keys.hasNext();) {
                String key = keys.next();
                JSONArray rows = programmes.getJSONArray(key);
                List<Guide.Programme> schedule = new ArrayList<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONArray item = rows.getJSONArray(i);
                    String title = item.getString(2);
                    JSONObject extra = item.optJSONObject(3);
                    Guide.Programme programme = extra == null ? new Guide.Programme(item.getLong(0), item.getLong(1), title)
                            : new Guide.Programme(item.getLong(0), item.getLong(1), title, new Airing.Info(
                                    Airing.Kind.valueOf(extra.optString("kind", "OTHER")), extra.optString("name", title),
                                    extra.optString("description"), extra.optString("poster"), extra.optInt("year"),
                                    extra.optString("imdbId"), extra.optString("kpId"), extra.optDouble("imdb", 0),
                                    extra.optDouble("kp", 0), "").withOriginalTitle(extra.optString("originalTitle")));
                    schedule.add(programme);
                }
                guide.schedules.put(key, schedule);
            }
            JSONObject channels = stored.optJSONObject("channels");
            if (channels != null) {
                for (java.util.Iterator<String> keys = channels.keys(); keys.hasNext();) {
                    String key = keys.next();
                    JSONArray info = channels.optJSONArray(key);
                    if (info != null) guide.channelInfo.put(key,
                            new Guide.ChannelInfo(Playlist.resolve("", info.optString(0)), info.optString(1)));
                }
            }
            return new SavedGuide(guide, stored.optInt("version") == GUIDE_CACHE_VERSION ? stored.getLong("checked") : 0);
        } catch (IOException | JSONException | IllegalArgumentException ignored) {
            return new SavedGuide(new Guide(), 0);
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
                publishGuide(catalog, request, result, now);
                boolean saved;
                synchronized (GUIDE_LOCK) {
                    if (cancelled.getAsBoolean()) return;
                    saved = saveGuide(catalog.source, guideFile(catalog.source), result, now);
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
            currentGuide = new SavedGuide(guide, checkedAt, catalog.source.file);
        }
        notifyGuideChanged();
    }

    private boolean saveGuide(Source source, AtomicFile file, Guide guide, long checkedAt) {
        Source active = source();
        if (active == null || !active.file.equals(source.file)) return false;
        FileOutputStream stream = null;
        try {
            JSONObject programmes = new JSONObject();
            for (Map.Entry<String, List<Guide.Programme>> entry : guide.schedules.entrySet()) {
                JSONArray rows = new JSONArray();
                for (Guide.Programme programme : entry.getValue()) {
                    Airing.Info info = programme.info;
                    JSONArray row = new JSONArray().put(programme.start).put(programme.end).put(programme.title);
                    if (info.kind != Airing.Kind.OTHER || !info.description.isEmpty() || !info.poster.isEmpty()
                            || !info.imdbId.isEmpty() || !info.kpId.isEmpty() || info.imdb > 0 || info.kp > 0 || info.year > 0) {
                        JSONObject extra = new JSONObject().put("kind", info.kind.name()).put("name", info.name);
                        if (!info.description.isEmpty()) extra.put("description", info.description);
                        if (!info.poster.isEmpty()) extra.put("poster", info.poster);
                        if (info.year > 0) extra.put("year", info.year);
                        if (!info.originalTitle.isEmpty()) extra.put("originalTitle", info.originalTitle);
                        if (!info.imdbId.isEmpty()) extra.put("imdbId", info.imdbId);
                        if (!info.kpId.isEmpty()) extra.put("kpId", info.kpId);
                        if (info.imdb > 0) extra.put("imdb", info.imdb);
                        if (info.kp > 0) extra.put("kp", info.kp);
                        row.put(extra);
                    }
                    rows.put(row);
                }
                programmes.put(entry.getKey(), rows);
            }
            JSONObject channels = new JSONObject();
            for (Map.Entry<String, Guide.ChannelInfo> entry : guide.channelInfo.entrySet()) {
                Guide.ChannelInfo info = entry.getValue();
                channels.put(entry.getKey(), new JSONArray().put(info.logo).put(info.description));
            }
            JSONObject saved = new JSONObject().put("version", GUIDE_CACHE_VERSION).put("checked", checkedAt)
                    .put("programmes", programmes).put("channels", channels);
            stream = file.startWrite();
            stream.write(saved.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
            return true;
        } catch (JSONException | IOException ignored) {
            if (stream != null) file.failWrite(stream);
            return false;
        }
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
        SavedGuide cached;
        synchronized (GUIDE_LOCK) {
            cached = readGuide(file);
        }
        if (cached.checkedAt >= catalog.source.updatedAt && now - cached.checkedAt < EPG_ONE_CACHE_AGE) return cached.guide;
        Guide loaded = downloadGuide(EPG_ONE, catalog.playlist.channels, now, trustNumericIds, cancelled);
        if (loaded == null) return cached.guide;
        synchronized (GUIDE_LOCK) {
            if (!cancelled.getAsBoolean()) saveGuide(catalog.source, file, loaded, now);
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
