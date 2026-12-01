package app.efir.iptv;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.function.Consumer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class FilmCatalog {
    private static final long HOUR = 3_600_000L;
    private static final String IMDB_DATA = "https://datasets.imdbws.com/title.ratings.tsv.gz";
    private static final Pattern CYRILLIC = Pattern.compile("[А-Яа-яЁё]");
    private static final Pattern SERIES = Pattern.compile("(?iu)телесериал|сериал|tv series|television series|miniseries|animated series");
    private static final Pattern FILM = Pattern.compile("(?iu)фильм|(?<![a-z])(?:film|movie)(?![a-z])");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?:18|19|20)[0-9]{2}(?!\\d)");
    private static final Pattern KP_SCORE = Pattern.compile("<kp_rating\\b[^>]*>\\s*([0-9.,]+)\\s*</kp_rating>");
    private static final Pattern IMDB_SCORE = Pattern.compile("<imdb_rating\\b[^>]*>\\s*([0-9.,]+)\\s*</imdb_rating>");
    private final File cache;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService lookups = Executors.newFixedThreadPool(4);
    private final ExecutorService artwork = Executors.newFixedThreadPool(3);
    private final ExecutorService widgets = Executors.newFixedThreadPool(5);
    private final ExecutorService ratings = Executors.newSingleThreadExecutor();
    private final Set<String> pending = new HashSet<>();
    private final Set<String> pendingArtwork = new HashSet<>();
    private final Set<String> pendingWidgets = new HashSet<>();
    private final LruCache<String, Cached> found = new LruCache<>(1024);
    private final LruCache<String, Cached> alternatives = new LruCache<>(512);
    private final LruCache<String, Scores> widgetScores = new LruCache<>(1024);
    private final LruCache<String, Double> imdbScores = new LruCache<>(1024);
    private final LruCache<String, Long> imdbMisses = new LruCache<>(512);
    private final LruCache<String, Long> rejected = new LruCache<>(512);
    private final Set<String> waitingForImdb = new HashSet<>();
    private final Set<String> checkingImdb = new HashSet<>();
    private final Runnable ratingBatch = this::runRatingBatch;
    private final Runnable listener;
    private boolean closed, batchScheduled;

    private static final class Cached {
        final Airing.Info info;
        final String alias;
        final long expires;
        Cached(Airing.Info info, String alias, long expires) { this.info = info; this.alias = alias; this.expires = expires; }
    }

    private static final class Scores {
        final double imdb, kp;
        final long expires;
        Scores(double imdb, double kp, long expires) { this.imdb = imdb; this.kp = kp; this.expires = expires; }
    }

    FilmCatalog(Context context, Runnable listener) {
        cache = new File(context.getCacheDir(), "film-info");
        this.listener = listener;
    }

    Airing.Info enrich(Airing.Info original) {
        String key = original.lookupKey();
        Airing.Info combined = usablePoster(key, original);
        Cached cached = found.get(key);
        if (cached != null) combined = combined.fill(usablePoster(key, cached.info));
        Cached alternate = alternatives.get(key);
        if (alternate != null) combined = combined.fill(usablePoster(key, alternate.info));
        Scores widget = widgetScores.get(combined.kpId);
        Double imdb = imdbScores.get(combined.imdbId);
        double imdbScore = combined.imdb > 0 ? combined.imdb : widget != null && widget.imdb > 0 ? widget.imdb : imdb == null ? 0 : imdb;
        double kpScore = combined.kp > 0 ? combined.kp : widget == null ? 0 : widget.kp;
        return imdbScore == combined.imdb && kpScore == combined.kp ? combined : combined.withRatings(imdbScore, kpScore);
    }

    private Airing.Info usablePoster(String key, Airing.Info info) {
        Long retryAt = info.poster.isEmpty() ? null : rejected.get(key + "\n" + info.poster);
        return retryAt != null && retryAt > System.currentTimeMillis() ? info.withPoster("") : info;
    }

    void posterFailed(Airing.Info original, String url) {
        if (closed || url.isEmpty()) return;
        String key = original.lookupKey();
        String rejectedKey = key + "\n" + url;
        long now = System.currentTimeMillis();
        Long previous = rejected.get(rejectedKey);
        if (previous != null && previous > now) return;
        long expires = now + 5 * 60_000L;
        rejected.put(rejectedKey, expires);
        if (url.startsWith("https://images.metahub.space/")) rejected.put("cinemeta\n" + key, expires);
        listener.run();
    }

    void request(List<Airing.Entry> visible, List<Airing.Entry> rated, Airing.Sort sort) {
        if (closed) return;
        long now = System.currentTimeMillis();
        Map<String, Airing.Info> facts = new LinkedHashMap<>();
        for (Airing.Entry entry : rated) {
            Airing.Info original = entry.original;
            Airing.Info combined = entry.info;
            if (combined.imdb == 0 && combined.kpId.isEmpty() && !combined.imdbId.isEmpty()) queueArtwork(original, combined, now);
            queueRatings(original, combined, now);
            if (needsRatingFacts(combined, sort)) facts.put(original.lookupKey(), original);
        }
        for (Airing.Entry entry : visible) {
            Airing.Info original = entry.original;
            Airing.Info combined = entry.info;
            if (combined.poster.isEmpty()) queueArtwork(original, combined, now);
            if (combined.poster.isEmpty() || combined.description.isEmpty() ||
                    needsRatingFacts(combined, Airing.Sort.IMDB) || needsRatingFacts(combined, Airing.Sort.KINOPOISK)) {
                facts.put(original.lookupKey(), original);
            }
        }
        for (Map.Entry<String, Airing.Info> entry : facts.entrySet()) {
            if (pending.size() >= 12) break;
            queueFacts(entry.getKey(), entry.getValue(), now);
        }
    }

    boolean checkingRating(Airing.Entry entry, Airing.Sort source, long now) {
        Airing.Info info = entry.info;
        if (source.score(info) > 0 || now >= entry.programme.end) return false;
        if (!info.kpId.isEmpty() && (pendingWidgets.contains(info.kpId) || widgetDue(info.kpId, now))) return true;
        String key = entry.original.lookupKey();
        if (source == Airing.Sort.IMDB && (!info.imdbId.isEmpty() && imdbDue(info.imdbId, now)
                || pendingArtwork.contains(key))) return true;
        Cached previous = found.get(key);
        return needsRatingFacts(info, source) && (pending.contains(key) || previous == null || previous.expires <= now);
    }

    private boolean needsRatingFacts(Airing.Info info, Airing.Sort source) {
        if (source.score(info) > 0) return false;
        if (source == Airing.Sort.KINOPOISK) return info.kpId.isEmpty();
        return info.imdbId.isEmpty() && (info.kpId.isEmpty() || widgetScores.get(info.kpId) != null);
    }

    private void queueFacts(String key, Airing.Info original, long now) {
        Cached previous = found.get(key);
        if (pending.contains(key) || (previous != null && previous.expires > now)) return;
        pending.add(key);
        Airing.Info usable = usablePoster(key, original);
        lookups.execute(() -> {
            Cached value = load(key, usable, partial -> main.post(() -> {
                if (closed) return;
                found.put(key, partial);
                listener.run();
            }));
            main.post(() -> {
                if (closed) return;
                pending.remove(key);
                found.put(key, value);
                listener.run();
            });
        });
    }

    private void queueArtwork(Airing.Info original, Airing.Info combined, long now) {
        String key = original.lookupKey();
        if (pendingArtwork.size() >= 9 || pendingArtwork.contains(key)) return;
        Cached facts = found.get(key);
        String alias = !original.originalTitle.isEmpty() ? original.originalTitle : facts == null ? "" : facts.alias;
        boolean registered = !combined.imdbId.isEmpty();
        if (!registered && alias.isEmpty() && facts == null && CYRILLIC.matcher(combined.name).find()) return;
        Long cineRetryAt = rejected.get("cinemeta\n" + key);
        boolean useCinemeta = cineRetryAt == null || cineRetryAt <= now;
        String route = "art\n" + key + "\n" + combined.imdbId + "\n" + alias + "\n" + useCinemeta;
        Cached previous = alternatives.get(key);
        if (previous != null && route.equals(previous.alias) && previous.expires > now) return;
        pendingArtwork.add(key);
        artwork.execute(() -> {
            Cached result = readCached(route, combined.kind);
            if (result == null) {
                Airing.Info candidate = alternateArt(combined, alias, useCinemeta);
                result = new Cached(candidate, route, System.currentTimeMillis() + (candidate.poster.isEmpty() && candidate.imdb == 0 ? HOUR : 24 * HOUR));
                writeCached(route, result);
            }
            Cached value = result;
            main.post(() -> {
                if (closed) return;
                pendingArtwork.remove(key);
                alternatives.put(key, value);
                if (value.info.imdb > 0 && !value.info.imdbId.isEmpty()) imdbScores.put(value.info.imdbId, value.info.imdb);
                listener.run();
            });
        });
    }

    private void queueRatings(Airing.Info original, Airing.Info info, long now) {
        if ((info.imdb == 0 || info.kp == 0) && !info.kpId.isEmpty() && pendingWidgets.size() < 15
                && widgetDue(info.kpId, now) && pendingWidgets.add(info.kpId)) {
            widgets.execute(() -> {
                Scores result = readWidget(info.kpId);
                main.post(() -> {
                    if (closed) return;
                    pendingWidgets.remove(info.kpId);
                    widgetScores.put(info.kpId, result);
                    listener.run();
                });
            });
        }
        boolean firstSourceFinished = info.kpId.isEmpty() ? alternatives.get(original.lookupKey()) != null : widgetScores.get(info.kpId) != null;
        if (info.imdb == 0 && !info.imdbId.isEmpty() && firstSourceFinished
                && imdbDue(info.imdbId, now) && !checkingImdb.contains(info.imdbId)) {
            waitingForImdb.add(info.imdbId);
            scheduleRatingBatch();
        }
    }

    private boolean widgetDue(String id, long now) {
        Scores scores = widgetScores.get(id);
        return scores == null || scores.expires <= now;
    }

    private boolean imdbDue(String id, long now) {
        Long retryAt = imdbMisses.get(id);
        return imdbScores.get(id) == null && (retryAt == null || retryAt <= now);
    }

    private void scheduleRatingBatch() {
        if (waitingForImdb.isEmpty() || batchScheduled || !checkingImdb.isEmpty()) return;
        batchScheduled = true;
        main.postDelayed(ratingBatch, 400);
    }

    private Scores readWidget(String id) {
        String key = "kp\n" + id;
        Cached cached = readCached(key, Airing.Kind.OTHER);
        if (cached != null) return new Scores(cached.info.imdb, cached.info.kp, cached.expires);
        double kp = 0, imdb = 0;
        try (Network.Response response = Network.open("https://rating.kinopoisk.ru/" + id + ".xml", 8192, 3500, "application/xml, text/xml")) {
            String xml = readText(response.input, 8192);
            kp = score(KP_SCORE, xml);
            imdb = score(IMDB_SCORE, xml);
        } catch (IOException ignored) { }
        long expires = System.currentTimeMillis() + (imdb > 0 || kp > 0 ? 24 * HOUR : HOUR / 6);
        writeCached(key, new Cached(metadata(Airing.Kind.OTHER, "", "", 0, "", id, "").withRatings(imdb, kp), "", expires));
        return new Scores(imdb, kp, expires);
    }

    void close() {
        closed = true;
        main.removeCallbacksAndMessages(null);
        lookups.shutdownNow();
        artwork.shutdownNow();
        widgets.shutdownNow();
        ratings.shutdownNow();
    }

    private Cached load(String key, Airing.Info original, Consumer<Cached> publish) {
        Cached cached = readCached(key, original.kind);
        if (cached != null) return cached;
        Cached result = online(original, publish);
        writeCached(key, result);
        return result;
    }

    private Cached readCached(String key, Airing.Kind kind) {
        File destination = new File(cache, digest(key) + ".json");
        if (!destination.isFile()) return null;
        try (InputStream input = new FileInputStream(destination)) {
            JSONObject row = new JSONObject(readText(input, 8192));
            if (!key.equals(row.optString("key")) || row.optLong("expires") <= System.currentTimeMillis()) return null;
            return new Cached(new Airing.Info(kind, "", row.optString("description"), row.optString("poster"),
                    row.optInt("year"), row.optString("imdbId"), row.optString("kpId"), row.optDouble("imdb", 0),
                    row.optDouble("kp", 0), row.optString("source")), row.optString("alias"), row.optLong("expires"));
        } catch (IOException | JSONException ignored) { return null; }
    }

    private void writeCached(String key, Cached value) {
        cache.mkdirs();
        AtomicFile file = new AtomicFile(new File(cache, digest(key) + ".json"));
        FileOutputStream output = null;
        try {
            Airing.Info info = value.info;
            JSONObject row = new JSONObject().put("key", key).put("expires", value.expires).put("description", info.description)
                    .put("poster", info.poster).put("year", info.year).put("imdbId", info.imdbId).put("kpId", info.kpId)
                    .put("imdb", info.imdb).put("kp", info.kp).put("source", info.source).put("alias", value.alias);
            output = file.startWrite();
            output.write(row.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException | JSONException ignored) {
            if (output != null) file.failWrite(output);
        }
        pruneCache();
    }

    static String digest(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(64);
            for (byte item : digest) name.append(Character.forDigit((item & 255) >>> 4, 16)).append(Character.forDigit(item & 15, 16));
            return name.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private synchronized void pruneCache() {
        File[] entries = cache.listFiles((directory, name) -> name.endsWith(".json"));
        if (entries == null || entries.length <= 960) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < entries.length - 768; i++) entries[i].delete();
    }

    private static Cached online(Airing.Info original, Consumer<Cached> publish) {
        String imdbId = original.imdbId, kpId = original.kpId;
        String poster = "", description = "", source = "", alias = original.originalTitle, wikidataId = "";
        int year = 0;
        if (original.name.length() >= 2 && original.name.length() <= 150) {
            String language = CYRILLIC.matcher(original.name).find() ? "ru" : "en";
            JSONObject page = wiki(original, language, original.name);
            if (page == null && (!alias.isEmpty() || language.equals("en"))) {
                language = alias.isEmpty() ? "ru" : "en";
                page = wiki(original, language, alias.isEmpty() ? original.name : alias);
            }
            if (page != null) {
                JSONObject props = page.optJSONObject("pageprops");
                wikidataId = props == null ? "" : props.optString("wikibase_item");
                JSONObject image = page.optJSONObject("thumbnail");
                if (original.poster.isEmpty() && image != null) poster = Playlist.resolve("https://" + language + ".wikipedia.org", image.optString("source"));
                if (original.description.isEmpty()) description = page.optString("extract").trim();
                if (!poster.isEmpty() || !description.isEmpty()) {
                    source = "https://" + language + ".wikipedia.org/wiki/" + Uri.encode(page.optString("title").replace(' ', '_'));
                    publish.accept(new Cached(metadata(original.kind, description, poster, 0, imdbId, kpId, source), "", 0));
                }
            }
            if (wikidataId.isEmpty() && (imdbId.isEmpty() || kpId.isEmpty())) wikidataId = findEntity(original, language);
        }
        if (wikidataId.matches("Q[0-9]{1,14}") && (imdbId.isEmpty() || kpId.isEmpty() || poster.isEmpty())) {
            JSONObject entity = entity(wikidataId);
            JSONObject claims = entity == null ? null : entity.optJSONObject("claims");
            if (imdbId.isEmpty()) imdbId = Airing.imdbId(claim(claims, "P345"));
            if (kpId.isEmpty()) kpId = Airing.kpId(claim(claims, "P2603"));
            JSONObject date = claimValue(claims, "P577");
            if (date != null) year = Airing.year(date.optString("time").replaceFirst("^\\+", ""));
            JSONObject labels = entity == null ? null : entity.optJSONObject("labels");
            JSONObject english = labels == null ? null : labels.optJSONObject("en");
            if (alias.isEmpty() && english != null) alias = english.optString("value");
            String commons = claim(claims, "P18");
            if (original.poster.isEmpty() && poster.isEmpty() && !commons.isEmpty()) {
                poster = "https://commons.wikimedia.org/wiki/Special:FilePath/" + Uri.encode(commons.replace(' ', '_')) + "?width=320";
                if (source.isEmpty()) source = "https://commons.wikimedia.org/wiki/File:" + Uri.encode(commons.replace(' ', '_'));
            }
        }
        boolean useful = !poster.isEmpty() || !description.isEmpty() || !imdbId.equals(original.imdbId) || !kpId.equals(original.kpId);
        return new Cached(metadata(original.kind, description, poster, year, imdbId, kpId, source), alias,
                System.currentTimeMillis() + (useful ? 24 * HOUR : HOUR));
    }

    private static Airing.Info metadata(Airing.Kind kind, String description, String poster, int year, String imdbId, String kpId, String source) {
        return new Airing.Info(kind, "", description, poster, year, imdbId, kpId, 0, 0, source);
    }

    private static String findEntity(Airing.Info info, String language) {
        String title = Airing.normalizedTitle(info.name);
        try {
            JSONArray rows = json("https://www.wikidata.org/w/api.php?action=wbsearchentities&limit=6&format=json&language="
                    + language + "&search=" + Uri.encode(info.name)).optJSONArray("search");
            String match = "";
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject matched = row.optJSONObject("match");
                if (!title.equals(Airing.normalizedTitle(row.optString("label")))
                        && (matched == null || !title.equals(Airing.normalizedTitle(matched.optString("text"))))) continue;
                String description = row.optString("description");
                if (!(info.kind == Airing.Kind.SERIES ? SERIES : FILM).matcher(description).find()) continue;
                Matcher years = YEAR.matcher(description);
                if (info.year > 0 && years.find() && Airing.year(years.group()) != info.year) continue;
                if (!match.isEmpty()) return "";
                match = row.optString("id");
            }
            return match;
        } catch (IOException | JSONException ignored) { return ""; }
    }

    private static Airing.Info alternateArt(Airing.Info original, String alias, boolean useCinemeta) {
        Airing.Info movie = metadata(original.kind, "", "", 0, "", "", "");
        if (useCinemeta) {
            try {
                JSONObject item = cinemeta(original, alias);
                if (item != null) {
                    String id = Airing.imdbId(item.optString("id"));
                    String poster = Playlist.resolve("", item.optString("poster"));
                    String description = shortDescription(item.optString("description", ""));
                    movie = metadata(original.kind, description, poster, Airing.year(item.optString("releaseInfo")),
                            id, "", "https://www.stremio.com/").withRatings(Airing.rating(item.optString("imdbRating")), 0);
                    if (!poster.isEmpty()) return movie;
                }
            } catch (IOException | JSONException ignored) { }
        }
        if (original.kind == Airing.Kind.SERIES) {
            try { return movie.fill(tvmaze(original, alias)); }
            catch (IOException | JSONException ignored) { }
        }
        return movie;
    }

    private static JSONObject cinemeta(Airing.Info info, String alias) throws IOException, JSONException {
        String type = info.kind == Airing.Kind.SERIES ? "series" : "movie";
        String host = "https://v3-cinemeta.strem.io";
        if (!info.imdbId.isEmpty()) {
            JSONObject item = json(host + "/meta/" + type + "/" + info.imdbId + ".json").optJSONObject("meta");
            return item != null && info.imdbId.equals(item.optString("id")) ? item : null;
        }
        String name = alias.isEmpty() ? info.name : alias;
        JSONArray matches = json(host + "/catalog/" + type + "/top/search=" + Uri.encode(name) + ".json").optJSONArray("metas");
        String normalized = Airing.normalizedTitle(name);
        JSONObject exact = null;
        for (int i = 0; matches != null && i < matches.length(); i++) {
            JSONObject candidate = matches.optJSONObject(i);
            if (candidate == null || !normalized.equals(Airing.normalizedTitle(candidate.optString("name")))
                    || Airing.imdbId(candidate.optString("id")).isEmpty()) continue;
            int year = Airing.year(candidate.optString("releaseInfo", candidate.optString("year")));
            if (info.year > 0 && year != info.year) continue;
            if (exact != null && !exact.optString("id").equals(candidate.optString("id"))) return null;
            exact = candidate;
        }
        return exact;
    }

    private static String shortDescription(String value) {
        return value.length() > 620 ? value.substring(0, 620) + "…" : value;
    }

    private static Airing.Info tvmaze(Airing.Info original, String alias) throws IOException, JSONException {
        JSONObject show = null;
        if (!original.imdbId.isEmpty()) {
            try {
                show = json("https://api.tvmaze.com/lookup/shows?imdb=" + original.imdbId);
            } catch (IOException ignored) { }
        }
        if (show == null) {
            String name = alias.isEmpty() ? original.name : alias;
            JSONArray results = new JSONArray(fetchText("https://api.tvmaze.com/search/shows?q=" + Uri.encode(name)));
            for (int i = 0; i < results.length(); i++) {
                JSONObject row = results.optJSONObject(i);
                JSONObject candidate = row == null ? null : row.optJSONObject("show");
                if (candidate == null || !Airing.normalizedTitle(name).equals(Airing.normalizedTitle(candidate.optString("name")))) continue;
                int year = Airing.year(candidate.optString("premiered"));
                if (original.year > 0 && year > 0 && original.year != year) continue;
                JSONObject external = candidate.optJSONObject("externals");
                if (!original.imdbId.isEmpty() && (external == null || !original.imdbId.equals(external.optString("imdb")))) continue;
                if (show != null) return metadata(original.kind, "", "", 0, "", "", "");
                show = candidate;
            }
        }
        if (show == null) return metadata(original.kind, "", "", 0, "", "", "");
        JSONObject image = show.optJSONObject("image");
        JSONObject external = show.optJSONObject("externals");
        String poster = image == null ? "" : Playlist.resolve("", image.optString("medium"));
        String imdb = external == null ? "" : Airing.imdbId(external.optString("imdb"));
        String description = show.optString("summary", "").replaceAll("<[^>]+>", "").trim();
        description = shortDescription(description);
        return metadata(original.kind, description, poster, Airing.year(show.optString("premiered")), imdb, "",
                Playlist.resolve("", show.optString("url")));
    }

    private static JSONObject wiki(Airing.Info original, String language, String queryName) {
        String type = language.equals("ru") ? original.kind == Airing.Kind.SERIES ? " телесериал" : " фильм"
                : original.kind == Airing.Kind.SERIES ? " television series" : " film";
        String name = queryName.replace('"', ' ').trim();
        String search = "\"" + name + "\"" + type + (original.year > 0 ? " " + original.year : "");
        String api = "https://" + language + ".wikipedia.org/w/api.php?action=query&generator=search&gsrnamespace=0"
                + "&gsrlimit=6&prop=extracts%7Cpageimages%7Cpageprops&exintro=1&explaintext=1&exchars=620&exlimit=max"
                + "&pithumbsize=400&pilicense=any&format=json&formatversion=2&gsrsearch=" + Uri.encode(search);
        try {
            JSONObject query = json(api).optJSONObject("query");
            return bestPage(query == null ? null : query.optJSONArray("pages"), original, queryName);
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    static JSONObject bestPage(JSONArray pages, Airing.Info original, String queryName) {
        if (pages == null) return null;
        String name = Airing.normalizedTitle(queryName);
        Pattern expected = original.kind == Airing.Kind.SERIES ? SERIES : FILM;
        JSONObject best = null;
        int bestScore = 0;
        boolean tied = false;
        for (int i = 0; i < pages.length(); i++) {
            JSONObject page = pages.optJSONObject(i);
            if (page == null) continue;
            String title = page.optString("title");
            String shortTitle = title.replaceFirst("\\s*\\([^()]*\\)$", "");
            if (!name.equals(Airing.normalizedTitle(title)) && !name.equals(Airing.normalizedTitle(shortTitle))) continue;
            JSONObject props = page.optJSONObject("pageprops");
            if (props != null && props.has("disambiguation")) continue;
            String suffix = title.substring(shortTitle.length());
            String extract = page.optString("extract");
            String intro = extract.substring(0, Math.min(290, extract.length()));
            boolean explicit = expected.matcher(suffix).find();
            if (!explicit && !expected.matcher(intro).find()) continue;
            if (original.kind == Airing.Kind.FILM && !explicit && SERIES.matcher(suffix).find()) continue;
            int score = explicit ? 6 : 5;
            if (original.year > 0) {
                Matcher suffixYear = YEAR.matcher(suffix);
                if (suffixYear.find() && Airing.year(suffixYear.group()) != original.year) continue;
                if ((suffix + " " + intro).contains(Integer.toString(original.year))) score += 12;
            }
            if (score > bestScore) {
                best = page;
                bestScore = score;
                tied = false;
            } else if (score == bestScore) tied = true;
        }
        return tied ? null : best;
    }

    private static JSONObject entity(String id) {
        try {
            JSONObject entities = json("https://www.wikidata.org/w/api.php?action=wbgetentities&props=claims%7Clabels&languages=en&format=json&ids=" + id).optJSONObject("entities");
            return entities == null ? null : entities.optJSONObject(id);
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    private static String claim(JSONObject claims, String field) {
        JSONObject value = claimData(claims, field);
        return value == null ? "" : value.optString("value");
    }

    private static JSONObject claimValue(JSONObject claims, String field) {
        JSONObject value = claimData(claims, field);
        return value == null ? null : value.optJSONObject("value");
    }

    private static JSONObject claimData(JSONObject claims, String field) {
        JSONArray rows = claims == null ? null : claims.optJSONArray(field);
        JSONObject preferred = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || "deprecated".equals(row.optString("rank"))) continue;
            JSONObject snak = row.optJSONObject("mainsnak");
            JSONObject value = snak == null ? null : snak.optJSONObject("datavalue");
            if (value == null) continue;
            if ("preferred".equals(row.optString("rank"))) return value;
            if (preferred == null) preferred = value;
        }
        return preferred;
    }

    private static double score(Pattern pattern, String xml) {
        Matcher value = pattern.matcher(xml);
        return value.find() ? Airing.rating(value.group(1)) : 0;
    }

    private static JSONObject json(String address) throws IOException, JSONException { return new JSONObject(fetchText(address)); }

    private static String fetchText(String address) throws IOException {
        try (Network.Response response = Network.open(address, 2 * 1024 * 1024, 3500, "application/json")) {
            return readText(response.input, 2 * 1024 * 1024);
        }
    }

    private static String readText(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int size; (size = input.read(buffer)) != -1;) {
            if (stream.size() + size > limit) throw new IOException("Response exceeds limit");
            stream.write(buffer, 0, size);
        }
        return new String(stream.toByteArray(), StandardCharsets.UTF_8);
    }

    private void runRatingBatch() {
        batchScheduled = false;
        if (closed || waitingForImdb.isEmpty() || !checkingImdb.isEmpty()) return;
        Set<String> batch = new HashSet<>(waitingForImdb);
        waitingForImdb.clear();
        checkingImdb.addAll(batch);
        ratings.execute(() -> {
            Map<String, Double> result = scanRatings(batch);
            main.post(() -> {
                if (closed) return;
                checkingImdb.clear();
                long retryAt = System.currentTimeMillis() + HOUR / 6;
                for (String id : batch) {
                    double score = result.getOrDefault(id, 0.0);
                    if (score > 0) imdbScores.put(id, score);
                    else imdbMisses.put(id, retryAt);
                }
                listener.run();
                scheduleRatingBatch();
            });
        });
    }

    private Map<String, Double> scanRatings(Set<String> ids) {
        Map<String, Double> result = new HashMap<>();
        for (String id : ids) {
            Cached cached = readCached("imdb\n" + id, Airing.Kind.OTHER);
            if (cached != null) result.put(id, cached.info.imdb);
        }
        if (result.size() == ids.size()) return result;
        File dataset = new File(cache, "imdb-ratings.tsv.gz");
        if (!dataset.isFile() || System.currentTimeMillis() - dataset.lastModified() > 24 * HOUR) {
            writeRatings(dataset);
        }
        try (BufferedReader input = new BufferedReader(new InputStreamReader(new GZIPInputStream(new FileInputStream(dataset)), StandardCharsets.UTF_8))) {
            for (String line; !Thread.currentThread().isInterrupted() && (line = input.readLine()) != null;) {
                int first = line.indexOf('\t');
                if (first < 1) continue;
                String id = line.substring(0, first);
                if (!ids.contains(id) || result.containsKey(id)) continue;
                int second = line.indexOf('\t', first + 1);
                if (second > first) {
                    double value = Airing.rating(line.substring(first + 1, second));
                    result.put(id, value);
                    Airing.Info info = metadata(Airing.Kind.OTHER, "", "", 0, id, "", "").withRatings(value, 0);
                    writeCached("imdb\n" + id, new Cached(info, "", System.currentTimeMillis() + 24 * HOUR));
                }
                if (result.size() == ids.size()) break;
            }
        } catch (IOException ignored) { }
        return result;
    }

    private void writeRatings(File dataset) {
        cache.mkdirs();
        AtomicFile file = new AtomicFile(dataset);
        FileOutputStream output = null;
        try (Network.Response response = Network.open(IMDB_DATA, 100L * 1024 * 1024, 12_000, "*/*")) {
            output = file.startWrite();
            try (GZIPOutputStream zip = new GZIPOutputStream(new FilterOutputStream(output) {
                @Override public void close() throws IOException { flush(); }
            }, 16_384)) {
                byte[] buffer = new byte[16_384];
                for (int size; (size = response.input.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted");
                    zip.write(buffer, 0, size);
                }
            }
            file.finishWrite(output);
        } catch (IOException ignored) {
            if (output != null) file.failWrite(output);
        }
    }
}
