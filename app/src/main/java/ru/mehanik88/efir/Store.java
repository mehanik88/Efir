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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

final class Store {
    private static final String PERSONAL_PLAYLISTS = "personal_playlists";
    private static final int PERSONAL_PLAYLISTS_LIMIT = 192 * 1024;
    private static final long PLAYLIST_LIMIT = 40L * 1024 * 1024;
    private static final long GUIDE_LIMIT = 256L * 1024 * 1024;
    private static final long EPG_ONE_LIMIT = 512L * 1024 * 1024;
    private static final long EPG_ONE_CACHE_AGE = 12 * 3_600_000L;
    private static final String GABBARIT = "https://gabbarit.page.link/epg";
    private static final String EPG_ONE = "https://cdn.epg.one/epg2.xml.gz";
    private static final String IPTVX = "https://iptvx.one/EPG";
    private static final String EPG_ONE_MIRROR = "https://cdn.epg.one/edem.xml.gz";
    private static final String IPTVX_MIRROR = "https://iptvx.one/epg/epg.xml.gz";
    private static final String EPG_PW = "https://epg.pw/xmltv/epg_";
    private static final long GUIDE_HEDGE_NS = TimeUnit.SECONDS.toNanos(12);
    private static final long GUIDE_SELECTION_NS = TimeUnit.MINUTES.toNanos(3);
    private static final String EPG_SHARE = "https://epgshare01.online/epgshare01/epg_ripper_";
    private static final Object CATALOG_LOCK = new Object();
    private static final Object GUIDE_LOCK = new Object();
    private static volatile Catalog currentCatalog;
    private static volatile SavedGuide currentGuide;
    private static final ExecutorService GUIDE_WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService PUBLIC_GUIDE_WORKERS = Executors.newFixedThreadPool(5);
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

    Map<String, String> personalPlaylists() {
        synchronized (CATALOG_LOCK) {
            String saved = preferences.getString(PERSONAL_PLAYLISTS, null);
            if (saved != null) {
                try {
                    return readPersonalPlaylists(new JSONArray(saved));
                } catch (JSONException | IOException ignored) {
                    // Recover the currently connected subscription if the saved list cannot be read.
                }
            }
            Map<String, String> legacy = new LinkedHashMap<>();
            rememberLegacyPlaylist(legacy, source());
            return legacy;
        }
    }

    private static void rememberLegacyPlaylist(Map<String, String> playlists, Source source) {
        if (source != null) rememberLegacyPlaylist(playlists, source.address, source.name);
    }

    private static void rememberLegacyPlaylist(Map<String, String> playlists, String address, String name) {
        String link = Playlist.resolve("", address);
        if (!link.isEmpty() && PublicPlaylists.find(link) == null) {
            playlists.putIfAbsent(link, name.isEmpty() ? playlistName(link) : name);
        }
    }

    void savePersonalPlaylist(String address, String name) throws IOException {
        synchronized (CATALOG_LOCK) {
            String link = Playlist.resolve("", address);
            if (link.isEmpty()) throw new IOException("Введите ссылку HTTP или HTTPS.");
            Map<String, String> playlists = personalPlaylists();
            String title = name.trim();
            playlists.put(link, title.isEmpty() ? playlistName(link) : title);
            String encoded = personalPlaylistsJson(playlists).toString();
            if (!preferences.edit().putString(PERSONAL_PLAYLISTS, encoded).commit()) {
                throw new IOException("Не удалось сохранить плейлист в «Мои каналы».");
            }
        }
    }

    private static String playlistName(String address) {
        PublicPlaylists.Source preset = PublicPlaylists.find(address);
        String host = Uri.parse(address).getHost();
        return preset != null ? preset.name : host == null ? "Подписка M3U" : host;
    }

    private static Map<String, String> readPersonalPlaylists(JSONArray data) throws IOException, JSONException {
        checkPersonalPlaylistsSize(data);
        Map<String, String> playlists = new LinkedHashMap<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject item = data.getJSONObject(i);
            String address = Playlist.resolve("", item.getString("address"));
            String name = item.getString("name").trim();
            if (address.isEmpty() || name.isEmpty()) throw new IOException("Некорректный плейлист в «Моих каналах».");
            playlists.put(address, name);
        }
        return playlists;
    }

    private static JSONArray personalPlaylistsJson(Map<String, String> playlists) throws IOException {
        JSONArray data = new JSONArray();
        try {
            for (Map.Entry<String, String> playlist : playlists.entrySet()) {
                data.put(new JSONObject().put("address", playlist.getKey()).put("name", playlist.getValue()));
            }
        } catch (JSONException invalid) {
            throw new IOException("Не удалось сохранить список «Мои каналы».", invalid);
        }
        checkPersonalPlaylistsSize(data);
        return data;
    }

    private static void checkPersonalPlaylistsSize(JSONArray data) throws IOException {
        if (data.toString().getBytes(StandardCharsets.UTF_8).length > PERSONAL_PLAYLISTS_LIMIT) {
            throw new IOException("Список «Мои каналы» превышает допустимый размер.");
        }
    }

    private void saveLegacyPlaylists(SharedPreferences.Editor editor) throws IOException {
        if (!preferences.contains(PERSONAL_PLAYLISTS)) {
            editor.putString(PERSONAL_PLAYLISTS, personalPlaylistsJson(personalPlaylists()).toString());
        }
    }

    long lastPlaylistRefresh(Source source) {
        return source.id.equals(preferences.getString("playlist_checked_source", ""))
                ? Math.max(source.updatedAt, preferences.getLong("playlist_checked_time", 0)) : source.updatedAt;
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
            String id = previous != null && previous.address.equals(address) ? previous.id : UUID.randomUUID().toString();
            String name = personalPlaylists().getOrDefault(address, playlistName(address));
            return savePlaylist(id, address, response.url, name, response.input, previous);
        }
    }

    Catalog connectPublicPlaylist(PublicPlaylists.Checked checked, Source previous) throws IOException {
        String url = checked.source.url;
        String id = previous != null && previous.address.equals(url) ? previous.id : UUID.randomUUID().toString();
        return savePlaylist(id, url, checked.base, checked.source.name,
                new java.io.ByteArrayInputStream(checked.original), previous);
    }

    Catalog importFile(Uri uri, String name, Source previous) throws IOException {
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("Не удалось открыть выбранный файл.");
        try (InputStream decoded = Network.decoded(input, PLAYLIST_LIMIT)) {
            return savePlaylist(UUID.randomUUID().toString(), "", "", name, decoded, previous);
        }
    }

    void exportConfiguration(Uri uri) throws IOException {
        JSONObject data = new JSONObject();
        Source source;
        InputStream playlist;
        synchronized (CATALOG_LOCK) {
            source = source();
            try {
                data.put("format", 1).put("tmdb_read_token", tmdbToken()).put("theme", theme())
                        .put("ui_scale_percent", preferences.getInt("ui_scale_percent", 100))
                        .put("play_last_channel_on_launch", playLastChannelOnLaunch())
                        .put("video_scale", videoScale()).put("playback_transparency", playbackTransparency())
                        .put("airing_time_order", airingTimeOrder()).put("airing_rating_source", airingRatingSource())
                        .put("manual_guide", manualGuide()).put("guide_refresh", guideRefresh().name())
                        .put("public_guide", findPublicGuide())
                        .put(PERSONAL_PLAYLISTS, personalPlaylistsJson(personalPlaylists()));
                if (source != null) {
                    data.put("playlist", new JSONObject().put("address", source.address)
                            .put("base", source.base).put("name", source.name)
                            .put("recent", new JSONArray(recentChannelKeys(source.id))));
                }
            } catch (JSONException error) {
                throw new IOException("Не удалось подготовить конфигурацию.", error);
            }
            playlist = source == null ? null : new FileInputStream(new File(directory, source.file));
        }
        try (InputStream input = playlist; java.io.OutputStream destination = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (destination == null) throw new IOException("Не удалось открыть файл для записи.");
            try (ZipOutputStream zip = new ZipOutputStream(destination)) {
                zip.putNextEntry(new ZipEntry("settings.json"));
                zip.write(data.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                if (input != null) {
                    zip.putNextEntry(new ZipEntry("playlist.m3u"));
                    copyLimited(input, zip, PLAYLIST_LIMIT);
                    zip.closeEntry();
                }
            }
        }
    }

    void importConfiguration(Uri uri, Source previous) throws IOException {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Не удалось открыть резервную копию.");
            try (ZipInputStream zip = new ZipInputStream(input)) {
                requireBackupEntry(zip, "settings.json");
                ByteArrayOutputStream json = new ByteArrayOutputStream();
                copyLimited(zip, json, 256 * 1024);
                JSONObject data = new JSONObject(new String(json.toByteArray(), StandardCharsets.UTF_8));
                if (data.getInt("format") != 1) throw new IOException("Формат резервной копии не поддерживается.");
                Consumer<SharedPreferences.Editor> settings = backupSettings(data);
                String personal = data.has(PERSONAL_PLAYLISTS)
                        ? personalPlaylistsJson(readPersonalPlaylists(data.getJSONArray(PERSONAL_PLAYLISTS))).toString() : null;
                if (!data.has("playlist")) {
                    synchronized (CATALOG_LOCK) {
                        SharedPreferences.Editor editor = preferences.edit();
                        settings.accept(editor);
                        if (personal != null) editor.putString(PERSONAL_PLAYLISTS, personal);
                        if (!editor.commit()) throw new IOException("Не удалось сохранить конфигурацию.");
                    }
                    return;
                }
                JSONObject source = data.getJSONObject("playlist");
                String address = source.getString("address");
                String base = source.getString("base");
                if ((!address.isEmpty() && Playlist.resolve("", address).isEmpty())
                        || (!base.isEmpty() && Playlist.resolve("", base).isEmpty())) {
                    throw new IOException("Некорректный адрес подписки.");
                }
                String id = UUID.randomUUID().toString();
                String recent = source.getJSONArray("recent").toString();
                String name = source.getString("name");
                requireBackupEntry(zip, "playlist.m3u");
                savePlaylist(id, address, base, name, zip, previous, editor -> {
                    settings.accept(editor);
                    if (personal != null) {
                        editor.putString(PERSONAL_PLAYLISTS, personal);
                    } else {
                        Map<String, String> legacy = personalPlaylists();
                        rememberLegacyPlaylist(legacy, address, name);
                        editor.putString(PERSONAL_PLAYLISTS, personalPlaylistsJson(legacy).toString());
                    }
                    editor.putString("recent_channels_" + id, recent);
                });
            }
        } catch (JSONException error) {
            throw new IOException("Не удалось прочитать конфигурацию.", error);
        }
    }

    private static Consumer<SharedPreferences.Editor> backupSettings(JSONObject data) throws JSONException, IOException {
        String token = data.getString("tmdb_read_token");
        String theme = data.getString("theme");
        String guide = data.getString("manual_guide");
        String interval = data.getString("guide_refresh");
        int scale = data.getInt("ui_scale_percent");
        int video = data.getInt("video_scale");
        int transparency = data.getInt("playback_transparency");
        int time = data.getInt("airing_time_order");
        int rating = data.getInt("airing_rating_source");
        boolean autoplay = data.getBoolean("play_last_channel_on_launch");
        boolean publicGuide = data.getBoolean("public_guide");
        if ((!token.isEmpty() && TmdbToken.parse(token).isEmpty()) || !java.util.Arrays.asList("day", "night", "system").contains(theme)
                || (!guide.isEmpty() && Playlist.resolve("", guide).isEmpty())
                || scale < 100 || scale > 200 || video < 0 || video > 2 || transparency < 0 || transparency > 70
                || time < 0 || time > 2 || (rating != 3 && rating != 4)) {
            throw new IOException("Некорректные настройки в резервной копии.");
        }
        return editor -> editor.putString("tmdb_read_token", token).putString("theme", theme)
                .putString("manual_guide", guide).putString("guide_refresh", interval)
                .putInt("ui_scale_percent", scale).putInt("video_scale", video).putInt("playback_transparency", transparency)
                .putInt("airing_time_order", time).putInt("airing_rating_source", rating)
                .putBoolean("play_last_channel_on_launch", autoplay).putBoolean("public_guide", publicGuide);
    }

    private static void requireBackupEntry(ZipInputStream zip, String name) throws IOException {
        ZipEntry entry = zip.getNextEntry();
        if (entry == null || !entry.getName().equals(name)) throw new IOException("Неполная резервная копия.");
    }

    private static void copyLimited(InputStream input, java.io.OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[16384];
        long total = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            total += count;
            if (total > limit) throw new IOException("Файл превышает допустимый размер.");
            output.write(buffer, 0, count);
        }
    }

    private static boolean samePlaylistFile(File first, File second) throws IOException {
        if (first.length() != second.length()) return false;
        try (InputStream a = new java.io.BufferedInputStream(new FileInputStream(first));
             InputStream b = new java.io.BufferedInputStream(new FileInputStream(second))) {
            for (int value; (value = a.read()) != -1;) if (value != b.read()) return false;
            return b.read() == -1;
        }
    }

    private interface PlaylistSettings {
        void apply(SharedPreferences.Editor editor) throws IOException;
    }

    private Catalog savePlaylist(String id, String address, String base, String name, InputStream input, Source previous)
            throws IOException {
        return savePlaylist(id, address, base, name, input, previous, editor -> {});
    }

    private Catalog savePlaylist(String id, String address, String base, String name, InputStream input, Source previous,
                                 PlaylistSettings settings) throws IOException {
        File destination = File.createTempFile("playlist-", ".m3u", directory);
        boolean saved = false;
        try {
            try (FileOutputStream output = new FileOutputStream(destination)) {
                copyLimited(input, output, PLAYLIST_LIMIT);
                output.getFD().sync();
            }
            Source source = new Source(id, address, base, destination.getName(), name, System.currentTimeMillis());
            Catalog catalog = parseCatalog(source);
            boolean publicPlaylist = PublicPlaylists.find(address) != null;
            if (publicPlaylist && catalog.playlist.channels.isEmpty()) {
                throw new IOException("Открытый источник не вернул телеканалы.");
            }
            synchronized (CATALOG_LOCK) {
                Source active = source();
                if (active == null ? previous != null : previous == null || !active.file.equals(previous.file)) {
                    throw new IOException("Плейлист уже изменён. Повторите обновление.");
                }
                if (publicPlaylist && active != null && id.equals(active.id) && base.equals(active.base) && name.equals(active.name)
                        && cachedCatalog(active) != null) {
                    File previousFile = new File(directory, active.file);
                    if (previousFile.isFile() && samePlaylistFile(destination, previousFile)) {
                        preferences.edit().putString("playlist_checked_source", id)
                                .putLong("playlist_checked_time", source.updatedAt).apply();
                        return cachedCatalog(active);
                    }
                }
                SharedPreferences.Editor editor = preferences.edit().putString("source_id", source.id)
                        .putString("address", source.address).putString("base", source.base)
                        .putString("playlist_file", source.file).putString("name", source.name)
                        .putLong("updated_at", source.updatedAt);
                saveLegacyPlaylists(editor);
                settings.apply(editor);
                if (!editor.commit()) throw new IOException("Не удалось сохранить плейлист.");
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
            SharedPreferences.Editor editor = preferences.edit().remove("source_id").remove("address").remove("base")
                    .remove("playlist_file").remove("name").remove("updated_at");
            saveLegacyPlaylists(editor);
            if (!editor.commit()) throw new IOException("Не удалось удалить подписку.");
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
        Consumer<Guide> previewOnce = new Consumer<Guide>() {
            private boolean published;

            @Override public synchronized void accept(Guide result) {
                if (result != null && !published && !result.schedules.isEmpty() && !cancelled.getAsBoolean()) {
                    published = true;
                    firstSchedule.accept(result);
                }
            }
        };
        Consumer<Guide> merge = result -> {
            if (result == null || cancelled.getAsBoolean()) return;
            guide.fillGaps(result, now);
            previewOnce.accept(guide);
        };
        Set<String> providers = new LinkedHashSet<>();
        if (!manual.isEmpty()) providers.add(manual);
        providers.addAll(playlist.guides);
        Set<String> regions = playlist.guideRegions();
        Future<List<Guide>> russianGuides = publicSources && regions.contains("RU")
                ? PUBLIC_GUIDE_WORKERS.submit(() -> compareRussianGuides(catalog, providers, now, cancelled, previewOnce))
                : null;
        try {
            for (String address : providers) {
                if (cancelled.getAsBoolean()) return guide;
                boolean shared = address.equals(GABBARIT) || address.equals(EPG_ONE) || address.equals(IPTVX);
                merge.accept(downloadGuide(address, channels, now, !shared, cancelled));
            }
            if (!publicSources) return guide;
            for (String country : regions) {
                if (cancelled.getAsBoolean()) break;
                if (country.equals("RU")) {
                    for (Guide candidate : russianGuides.get()) merge.accept(candidate);
                    continue;
                }
                if (!guide.covers(channels, now) && hasEpgShare(country)) {
                    String region = country.equals("GB") ? "UK1" : country.equals("US") ? "US2" : country + "1";
                    merge.accept(downloadGuide(EPG_SHARE + region + ".xml.gz", channels, now, false, cancelled));
                }
                String fallback = EPG_PW + country + ".xml.gz";
                if (!cancelled.getAsBoolean() && !guide.covers(channels, now) && hasEpgPw(country) && !providers.contains(fallback)) {
                    merge.accept(downloadGuide(fallback, channels, now, false, cancelled));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failed) {
            Diagnostics.log(context, "public_guide_error", "error=" + failed.getCause().getClass().getSimpleName());
        } finally {
            if (russianGuides != null && !russianGuides.isDone()) russianGuides.cancel(true);
        }
        return guide;
    }

    private List<Guide> compareRussianGuides(Catalog catalog, Set<String> providers, long now,
                                             BooleanSupplier cancelled, Consumer<Guide> previewOnce) {
        long start = System.nanoTime();
        long deadline = start + GUIDE_SELECTION_NS;
        String fallback = EPG_PW + "RU.xml.gz";
        List<Playlist.Entry> channels = catalog.playlist.channels;
        BooleanSupplier stopProbe = () -> cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                || System.nanoTime() >= deadline;
        ExecutorCompletionService<Guide> results = new ExecutorCompletionService<>(PUBLIC_GUIDE_WORKERS);
        List<Future<Guide>> pending = new ArrayList<>();
        List<Map.Entry<Guide, Long>> ranked = new ArrayList<>();
        List<Callable<Guide>> candidates = new ArrayList<>();
        if (!providers.contains(IPTVX_MIRROR)) {
            candidates.add(() -> {
                Guide iptvx = providers.contains(IPTVX) ? null : downloadGuide(IPTVX, channels, now, false, stopProbe);
                return iptvx != null ? iptvx : downloadGuide(IPTVX_MIRROR, channels, now, false, stopProbe);
            });
        }
        if (!providers.contains(EPG_ONE_MIRROR)) {
            boolean trustNumeric = catalog.playlist.guides.stream().anyMatch(Store::isEpgOne)
                    || hasHost(catalog.source.address, "ilook.tv");
            candidates.add(() -> epgOneSupplement(catalog, now, trustNumeric, providers.contains(EPG_ONE), stopProbe));
        }
        if (!providers.contains(GABBARIT)) {
            candidates.add(() -> downloadGuide(GABBARIT, channels, now, false, stopProbe));
        }
        for (Callable<Guide> candidate : candidates) pending.add(results.submit(candidate));

        boolean fallbackStarted = providers.contains(fallback);
        boolean hasSchedule = false;
        boolean covered = false;
        int remaining = pending.size();
        try {
            while (!stopProbe.getAsBoolean()) {
                boolean fallbackDue = !hasSchedule && System.nanoTime() - start >= GUIDE_HEDGE_NS;
                if (!fallbackStarted && (fallbackDue || remaining == 0 && !covered)) {
                    fallbackStarted = true;
                    pending.add(results.submit(() -> downloadGuide(fallback, channels, now, false, stopProbe)));
                    remaining++;
                }
                if (remaining == 0) break;
                Future<Guide> completed = results.poll(250, TimeUnit.MILLISECONDS);
                if (completed == null) continue;
                remaining--;
                Guide candidate;
                try {
                    candidate = completed.get();
                } catch (ExecutionException failure) {
                    Diagnostics.log(context, "public_guide_error", "error=" + failure.getCause().getClass().getSimpleName());
                    continue;
                }
                if (candidate == null) continue;
                hasSchedule |= !candidate.schedules.isEmpty();
                previewOnce.accept(candidate);
                covered |= candidate.covers(channels, now);
                ranked.add(new java.util.AbstractMap.SimpleImmutableEntry<>(candidate, candidate.publicQuality(channels, now)));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            for (Future<Guide> task : pending) if (!task.isDone()) task.cancel(true);
        }
        ranked.sort((first, second) -> Long.compare(second.getValue(), first.getValue()));
        List<Guide> guides = new ArrayList<>(ranked.size());
        for (Map.Entry<Guide, Long> entry : ranked) guides.add(entry.getKey());
        return guides;
    }

    private Guide epgOneSupplement(Catalog catalog, long now, boolean trustNumericIds,
                                       boolean primaryTried, BooleanSupplier cancelled) {
        AtomicFile file = epgOneFile(catalog.source);
        GuideCache.Snapshot cached;
        synchronized (GUIDE_LOCK) {
            cached = readGuideFile(file, now);
        }
        if (cached.checkedAt >= catalog.source.updatedAt && now - cached.checkedAt < EPG_ONE_CACHE_AGE) return cached.guide;
        Guide loaded = primaryTried ? null : downloadGuide(EPG_ONE, catalog.playlist.channels, now, trustNumericIds, cancelled);
        if (loaded == null) loaded = downloadGuide(EPG_ONE_MIRROR, catalog.playlist.channels, now, trustNumericIds, cancelled);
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
                : hasHost(address, "gabbarit.page.link") || hasHost(address, "gabbarit.drm-play.com") ? "gabbarit"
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
