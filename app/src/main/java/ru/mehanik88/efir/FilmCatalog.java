package ru.mehanik88.efir;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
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

final class FilmCatalog {
    private static final long HOUR = 3_600_000L;
    private static final long RETRY_DELAY = 120_000L;
    private static final long WIKIMEDIA_PAUSE = 5 * 60_000L;
    private static final long RATING_WORK_DELAY = 200L;
    private static final int TMDB_CONCURRENCY = 5;
    private static final String METADATA_AGENT = "Efir (https://github.com/mehanik88/Efir)";
    private static final MetadataThrottle WIKIMEDIA = new MetadataThrottle(900);
    private static final long RUTUBE_CACHE_AGE = 7 * 24 * HOUR;
    private static final long TMDB_CACHE_AGE = 7 * 24 * HOUR;
    private static final String RUTUBE_SEARCH = "https://rutube.ru/api/search/video/?format=json&query=";
    private static final Set<String> FILM_TYPES = new HashSet<>(Arrays.asList("Q11424", "Q202866", "Q506240", "Q226730", "Q20650540", "Q229390", "Q24862"));
    private static final Set<String> SERIES_TYPES = new HashSet<>(Arrays.asList("Q5398426", "Q526877", "Q1259759", "Q1366112", "Q581714", "Q21191270"));
    private static final Pattern CYRILLIC = Pattern.compile("[А-Яа-яЁё]");
    private static final Pattern SERIES = Pattern.compile("(?iu)телесериал|сериал|tv series|television series|miniseries|animated series");
    private static final Pattern FILM = Pattern.compile("(?iu)фильм|(?<![a-z])(?:film|movie)(?![a-z])");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?:18|19|20)[0-9]{2}(?!\\d)");
    private static final Pattern KP_SCORE = Pattern.compile("<kp_rating\\b[^>]*>\\s*([0-9.,]+)\\s*</kp_rating>");
    private static final Pattern IMDB_SCORE = Pattern.compile("<imdb_rating\\b[^>]*>\\s*([0-9.,]+)\\s*</imdb_rating>");
    private final Context context;
    private final File cache;
    private final LruCache<String, Cached> diskResults = new LruCache<>(2048);
    private int writesSincePrune;
    private int loggedTitleMisses;
    private final FilmIndex index;
    private final Store store;
    private volatile long tmdbRetryAt, tvmazeRetryAt;
    private volatile String tmdbProblem = "";
    private int tmdbFailures;
    private final RatingHistory history;
    private static final ExecutorService HISTORY_WORKER = Executors.newSingleThreadExecutor();
    private Map<String, Airing.Info> airing = new LinkedHashMap<>();
    private final Map<String, Airing.Info> ratingQueue = new LinkedHashMap<>();
    private final Map<String, RatingHistory.Result> savedRatings = new HashMap<>();
    private final Set<String> loadingRatings = new HashSet<>();
    private final Runnable ratingWork = this::pumpRatings;
    private long nextRatingWork;
    private long lastRatingWork;
    private boolean metadataChangeQueued;
    private final Runnable publishMetadataChange = this::notifyMetadataChanged;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService lookups = Executors.newFixedThreadPool(4);
    private final ExecutorService artwork = Executors.newFixedThreadPool(3);
    private final ExecutorService tmdbWorker = Executors.newFixedThreadPool(TMDB_CONCURRENCY);
    private final ExecutorService widgets = Executors.newFixedThreadPool(5);
    private final ExecutorService ratings = Executors.newSingleThreadExecutor();
    private final ExecutorService titleWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService titleBatches = Executors.newSingleThreadExecutor();
    private final ExecutorService indexRefresh = Executors.newSingleThreadExecutor();
    private final ExecutorService rutubeWorker = Executors.newSingleThreadExecutor();
    private final Set<String> pendingRutube = new HashSet<>();
    private final LruCache<String, Cached> rutubeResults = new LruCache<>(1024);
    private final LruCache<String, String> episodeKeys = new LruCache<>(1024);
    private volatile long rutubeBlockedUntil;
    private final Set<String> pending = new HashSet<>();
    private final Set<String> localPending = new HashSet<>(), titlePending = new HashSet<>();
    private final Set<String> localChecked = new HashSet<>(), titleChecked = new HashSet<>();
    private final Set<String> imdbSettled = new HashSet<>(), kpSettled = new HashSet<>();
    private final LruCache<String, Airing.Info> indexMatches = new LruCache<>(2048);
    private final LruCache<String, Long> titleRetry = new LruCache<>(2048);
    private long nextTitleBatch, imdbRetry;
    private final Set<String> pendingArtwork = new HashSet<>();
    private final Set<String> pendingTmdb = new HashSet<>();
    private final LruCache<String, Cached> tmdbResults = new LruCache<>(1024);
    private final Set<String> pendingWidgets = new HashSet<>();
    private final LruCache<String, Cached> found = new LruCache<>(1024);
    private final LruCache<String, Cached> alternatives = new LruCache<>(2048);
    private final LruCache<String, Scores> widgetScores = new LruCache<>(1024);
    private final LruCache<String, Double> imdbScores = new LruCache<>(1024);
    private final Set<String> imdbMisses = new HashSet<>();
    private final LruCache<String, Long> rejected = new LruCache<>(512);
    private final Set<String> waitingForImdb = new HashSet<>();
    private final Set<String> checkingImdb = new HashSet<>();
    private final Runnable ratingBatch = this::runRatingBatch;
    private final Runnable titleRefresh = this::refreshTitleIndex;
    private static FilmCatalog shared;
    private final Set<Runnable> listeners = new HashSet<>();
    private boolean closed, batchScheduled;

    private static final class Cached {
        final Airing.Info info;
        final String alias;
        final long expires;
        final boolean retry;

        Cached(Airing.Info info, String alias, long expires) { this(info, alias, expires, false); }

        Cached(Airing.Info info, String alias, long expires, boolean retry) {
            this.info = info;
            this.alias = alias;
            this.expires = expires;
            this.retry = retry;
        }
    }

    private static final class Scores {
        final double imdb, kp;
        final long expires;
        final boolean retry;
        Scores(double imdb, double kp, long expires, boolean retry) {
            this.imdb = imdb;
            this.kp = kp;
            this.expires = expires;
            this.retry = retry;
        }
    }

    private static final class ProviderCoolingDown extends IOException {
        final long until;

        ProviderCoolingDown(long until) {
            super("Metadata provider requested a pause");
            this.until = until;
        }
    }

    private static final class LookupAttempt {
        boolean retry;
        long retryAfter;
        String titleOutcome = "";

        void failed(Exception error) {
            if (!(error instanceof Network.HttpError) || ((Network.HttpError) error).status != 404) retry = true;
            if (error instanceof ProviderCoolingDown) retryAfter = Math.max(retryAfter, ((ProviderCoolingDown) error).until);
        }
    }

    static FilmCatalog acquire(Context context, Runnable listener) {
        if (shared == null) shared = new FilmCatalog(context);
        shared.listeners.add(listener);
        return shared;
    }

    void release(Runnable listener) {
        listeners.remove(listener);
        if (!listeners.isEmpty()) return;
        close();
        shared = null;
    }

    private FilmCatalog(Context context) {
        this.context = context.getApplicationContext();
        cache = new File(this.context.getCacheDir(), "film-info");
        index = new FilmIndex(this.context);
        store = new Store(this.context);
        history = new RatingHistory(this.context);
        main.postDelayed(titleRefresh, 10_000);
    }

    Airing.Info enrich(Airing.Info original) {
        String key = original.lookupKey();
        Airing.Info combined = usablePoster(key, original);
        RatingHistory.Result saved = savedRatings.get(key);
        if (saved != null) combined = combined.fill(saved.info);
        Airing.Info identified = indexMatches.get(key);
        if (identified != null) combined = combined.fill(identified);
        Cached cached = found.get(key);
        if (cached != null) combined = combined.fill(usablePoster(key, cached.info));
        Cached tmdb = tmdbResults.get(key);
        if (tmdb != null && (combined.imdbId.isEmpty() || tmdb.info.imdbId.isEmpty()
                || combined.imdbId.equals(tmdb.info.imdbId))) {
            combined = combined.fill(usablePoster(key, tmdb.info));
        }
        Cached alternate = alternatives.get(key);
        if (alternate != null) combined = combined.fill(usablePoster(key, alternate.info));
        Scores widget = widgetScores.get(combined.kpId);
        Double imdb = imdbScores.get(combined.imdbId);
        double imdbScore = combined.imdb > 0 ? combined.imdb : widget != null && widget.imdb > 0 ? widget.imdb : imdb == null ? 0 : imdb;
        double kpScore = combined.kp > 0 ? combined.kp : widget == null ? 0 : widget.kp;
        Airing.Info rated = imdbScore == combined.imdb && kpScore == combined.kp
                ? combined : combined.withRatings(imdbScore, kpScore);
        Cached rutube = rutubeResults.get(rutubeKey(original, ""));
        return rutube == null ? rated : rated.fill(usablePoster(key, rutube.info));
    }

    Airing.Info enrich(Airing.Entry entry) {
        Airing.Info info = enrich(entry.original);
        if (info.kind != Airing.Kind.SERIES) return info;
        String episode = episodeKey(entry.programme.title);
        if (episode.isEmpty()) return info;
        Cached rutube = rutubeResults.get(rutubeKey(entry.original, episode));
        return rutube == null ? info : info.fill(usablePoster(entry.original.lookupKey(), rutube.info));
    }

    private String episodeKey(String title) {
        String known = episodeKeys.get(title);
        if (known != null) return known;
        String episode = RutubeMetadata.episodeKey(title);
        episodeKeys.put(title, episode);
        return episode;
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
        queueMetadataChanged();
    }

    void setAiring(List<Airing.Entry> entries) {
        Map<String, Airing.Info> current = new LinkedHashMap<>();
        for (Airing.Entry entry : entries) current.merge(entry.original.lookupKey(), entry.original, Airing.Info::fill);
        if (airing.isEmpty() && current.isEmpty()) return;
        airing = current;
        ratingQueue.keySet().retainAll(current.keySet());
        savedRatings.keySet().retainAll(current.keySet());
        localChecked.retainAll(current.keySet());
        titleChecked.retainAll(current.keySet());
        imdbSettled.retainAll(current.keySet());
        kpSettled.retainAll(current.keySet());
        Map<String, Airing.Info> added = new LinkedHashMap<>();
        current.forEach((key, info) -> {
            if (ratingQueue.containsKey(key)) ratingQueue.put(key, info);
            else if (!savedRatings.containsKey(key) && loadingRatings.add(key)) added.put(key, info);
        });
        if (added.isEmpty()) {
            if (!ratingQueue.isEmpty()) scheduleRatingWork(System.currentTimeMillis());
            else {
                main.removeCallbacks(ratingWork);
                nextRatingWork = 0;
            }
            return;
        }
        HISTORY_WORKER.execute(() -> {
            Map<String, RatingHistory.Result> saved = history.read(added);
            main.post(() -> {
                if (closed) return;
                loadingRatings.removeAll(added.keySet());
                int restored = 0, queued = 0;
                for (String key : added.keySet()) {
                    Airing.Info info = airing.get(key);
                    if (info == null) continue;
                    RatingHistory.Result previous = saved.get(key);
                    if (previous != null) savedRatings.put(key, previous);
                    if (previous == null || !previous.complete) {
                        ratingQueue.put(key, info);
                        queued++;
                    } else restored++;
                }
                Diagnostics.log(context, "rating_queue", "restored=" + restored + " added=" + queued + " pending=" + ratingQueue.size());
                ratingChanged();
            });
        });
        if (!ratingQueue.isEmpty()) scheduleRatingWork(System.currentTimeMillis());
    }

    private synchronized void resetTmdbPause() {
        tmdbRetryAt = 0;
        tmdbProblem = "";
        tmdbFailures = 0;
    }

    void metadataSettingsChanged() {
        resetTmdbPause();
        imdbSettled.clear();
        airing.forEach((key, original) -> {
            Airing.Info info = enrich(original);
            if (!loadingRatings.contains(key) && (info.imdb == 0 || info.kp == 0)) ratingQueue.putIfAbsent(key, original);
        });
        ratingChanged();
    }

    void requestArtwork(List<Airing.Entry> visible) {
        long now = System.currentTimeMillis();
        for (Airing.Entry entry : visible) {
            Airing.Info info = entry.info;
            String key = entry.original.lookupKey();
            if (info.poster.isEmpty() || info.description.isEmpty() || info.imdb == 0 && info.imdbId.isEmpty()) {
                queueArtwork(entry.original, info, now, info.imdb == 0, true);
            }
            if (info.poster.isEmpty() || info.description.isEmpty()) {
                String episode = info.kind == Airing.Kind.SERIES ? episodeKey(entry.programme.title) : "";
                if (info.kind == Airing.Kind.FILM || !episode.isEmpty()) queueRutube(entry.original, episode, now);
            }
            if ((info.poster.isEmpty() || info.description.isEmpty()) && !ratingQueue.containsKey(key) && !loadingRatings.contains(key)) {
                queueFacts(key, info, now);
            }
        }
    }

    private void ratingChanged() {
        if (!ratingQueue.isEmpty()) scheduleRatingWork(System.currentTimeMillis());
        queueMetadataChanged();
    }

    private void queueMetadataChanged() {
        if (closed || metadataChangeQueued) return;
        metadataChangeQueued = true;
        main.postDelayed(publishMetadataChange, 600);
    }

    private void notifyMetadataChanged() {
        metadataChangeQueued = false;
        listeners.forEach(Runnable::run);
    }

    private void scheduleRatingWork(long when) {
        when = Math.max(when, lastRatingWork + RATING_WORK_DELAY);
        if (closed || nextRatingWork != 0 && nextRatingWork <= when) return;
        main.removeCallbacks(ratingWork);
        nextRatingWork = when;
        main.postDelayed(ratingWork, Math.max(0, when - System.currentTimeMillis()));
    }

    private void pumpRatings() {
        nextRatingWork = 0;
        if (closed || ratingQueue.isEmpty()) return;
        long now = System.currentTimeMillis();
        lastRatingWork = now;
        Map<String, Airing.Info> local = new LinkedHashMap<>(), remote = new LinkedHashMap<>(), facts = new LinkedHashMap<>();
        Map<String, RatingHistory.Result> changes = new LinkedHashMap<>();
        java.util.Iterator<Map.Entry<String, Airing.Info>> it = ratingQueue.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Airing.Info> entry = it.next();
            String key = entry.getKey();
            Airing.Info original = entry.getValue(), info = enrich(original);
            RatingHistory.Result previous = savedRatings.get(key);
            boolean previouslyComplete = previous != null && previous.complete;
            boolean complete = previouslyComplete
                    ? revisitMissingRatings(key, original, info, now, local)
                    : processRating(key, original, info, now, local, remote, facts);
            if ((complete && !previouslyComplete) || hasProgress(original, info, previous)) {
                Airing.Info scores = metadata(info.kind, "", "", 0, info.imdbId, info.kpId, "").withRatings(info.imdb, info.kp);
                RatingHistory.Result result = new RatingHistory.Result(scores, complete);
                savedRatings.put(key, result);
                changes.put(key, result);
            }
            if (complete) it.remove();
        }
        if (!changes.isEmpty()) {
            HISTORY_WORKER.execute(() -> history.save(changes));
            queueMetadataChanged();
        }
        queueLocalTitles(local);
        queueNetworkTitles(remote, now);
        // Give batches the Wikimedia slot first. One detailed query can make several calls.
        int detailLimit = remote.isEmpty() && titlePending.isEmpty() ? 4 : 1;
        for (Map.Entry<String, Airing.Info> detail : facts.entrySet()) {
            if (pending.size() >= detailLimit) break;
            queueFacts(detail.getKey(), detail.getValue(), now);
        }
        if (ratingQueue.isEmpty()) {
            main.removeCallbacks(ratingWork);
            nextRatingWork = 0;
            Diagnostics.log(context, "rating_queue_idle", "titles=" + airing.size());
        }
    }

    private static boolean hasProgress(Airing.Info original, Airing.Info info, RatingHistory.Result previous) {
        Airing.Info baseline = previous == null ? original : previous.info;
        return !baseline.imdbId.equals(info.imdbId) || !baseline.kpId.equals(info.kpId)
                || baseline.imdb != info.imdb || baseline.kp != info.kp;
    }

    private boolean revisitMissingRatings(String key, Airing.Info original, Airing.Info info, long now,
                                          Map<String, Airing.Info> local) {
        if (missingIdentity(info) && !localChecked.contains(key)) {
            if (!localPending.contains(key)) local.put(key, info);
            return false;
        }
        queueRatings(info, now);
        Scores widget = widgetScores.get(info.kpId);
        if (widget != null && widget.retry) retryAt(widget.expires, now);
        boolean widgetDone = info.kpId.isEmpty() || widget != null && !widget.retry && !pendingWidgets.contains(info.kpId);
        boolean kpDone = info.kp > 0 || widgetDone && rutubeRatingChecked(original, now);
        markSettled(kpSettled, key, kpDone);
        if (info.imdb > 0) return kpDone;
        if (!info.imdbId.isEmpty() && !imdbMisses.contains(info.imdbId) && imdbRetry <= now) return false;
        Cached alternate = queueArtwork(original, info, now, true);
        if (alternate != null && alternate.retry) retryAt(alternate.expires, now);
        if (imdbRetry > now) retryAt(imdbRetry, now);
        boolean imdbDone = alternate != null && !alternate.retry && (info.imdbId.isEmpty() || imdbMisses.contains(info.imdbId));
        markSettled(imdbSettled, key, imdbDone);
        return kpDone && imdbDone;
    }

    private boolean processRating(String key, Airing.Info original, Airing.Info info, long now,
                                  Map<String, Airing.Info> local, Map<String, Airing.Info> remote,
                                  Map<String, Airing.Info> details) {
        if (info.imdb > 0 && info.kp > 0) return true;
        queueRatings(info, now);
        boolean needIds = missingIdentity(info);
        boolean idsChecked = !needIds;
        if (needIds) {
            queueTitleCandidate(key, info, now, local, remote);
            if (localChecked.contains(key) && (titleChecked.contains(key) || titleRetry.get(key) != null)
                    && !titlePending.contains(key)) {
                Cached facts = found.get(key);
                if (facts != null && facts.retry) retryAt(facts.expires, now);
                if (facts == null || facts.retry) details.put(key, info);
                idsChecked = titleChecked.contains(key) && facts != null && !facts.retry && !pending.contains(key);
            }
        }
        Scores widget = widgetScores.get(info.kpId);
        if (widget != null && widget.retry) retryAt(widget.expires, now);
        boolean widgetDone = info.kpId.isEmpty() || widget != null && !widget.retry && !pendingWidgets.contains(info.kpId);
        boolean rutubeDone = info.kp > 0 || !widgetDone
                || info.kpId.isEmpty() && !localChecked.contains(key) || rutubeRatingChecked(original, now);
        boolean kpDone = info.kp > 0 || (info.kpId.isEmpty() ? idsChecked : widgetDone) && rutubeDone;
        markSettled(kpSettled, key, kpDone);
        if (info.imdb > 0) return kpDone;
        if (imdbRetry > now && !info.imdbId.isEmpty()) retryAt(imdbRetry, now);
        boolean imdbIndexed = info.imdbId.isEmpty() ? idsChecked : imdbMisses.contains(info.imdbId);
        boolean alternateDone = false;
        boolean seekAlternate = info.imdbId.isEmpty() && localChecked.contains(key);
        if (imdbIndexed || seekAlternate || !info.imdbId.isEmpty() && imdbRetry > now) {
            Cached alternate = queueArtwork(original, info, now, true);
            if (alternate != null && alternate.retry) retryAt(alternate.expires, now);
            alternateDone = alternate != null && !alternate.retry;
        }
        boolean imdbDone = imdbIndexed && alternateDone && (info.kpId.isEmpty() || widgetDone);
        markSettled(imdbSettled, key, imdbDone);
        return kpDone && imdbDone;
    }

    private static void markSettled(Set<String> settled, String key, boolean done) {
        if (done) settled.add(key);
        else settled.remove(key);
    }

    private static boolean missingIdentity(Airing.Info info) {
        return info.imdbId.isEmpty() && info.imdb == 0 || info.kpId.isEmpty() && info.kp == 0;
    }

    private void refreshTitleIndex() {
        indexRefresh.execute(() -> {
            FilmIndex.TitleRefresh result = index.refreshTitles();
            main.post(() -> {
                if (closed) return;
                if (result == FilmIndex.TitleRefresh.UPDATED) {
                    // Finish any queries on the old snapshot before rechecking unresolved titles.
                    titleWorker.execute(() -> main.post(this::titlesUpdated));
                }
                main.postDelayed(titleRefresh, result == FilmIndex.TitleRefresh.RETRY ? HOUR : 24 * HOUR);
            });
        });
    }

    private void titlesUpdated() {
        if (closed) return;
        airing.forEach((key, original) -> {
            if (missingIdentity(enrich(original))) {
                localChecked.remove(key);
                imdbSettled.remove(key);
                kpSettled.remove(key);
                if (!loadingRatings.contains(key)) ratingQueue.putIfAbsent(key, original);
            }
        });
        ratingChanged();
    }

    private void retryAt(long at, long now) {
        if (at > now) scheduleRatingWork(at);
    }

    private void queueTitleCandidate(String key, Airing.Info info, long now, Map<String, Airing.Info> local,
                                     Map<String, Airing.Info> remote) {
        if (!localChecked.contains(key)) {
            if (!localPending.contains(key)) local.put(key, info);
            return;
        }
        int titleLength = queryTitle(info).trim().length();
        if (titleLength < 2 || titleLength > 150) {
            titleChecked.add(key);
            return;
        }
        Long retry = titleRetry.get(key);
        if (retry != null && retry > now) retryAt(retry, now);
        if (!titlePending.contains(key) && !titleChecked.contains(key) && (retry == null || retry <= now)) {
            remote.put(key, info);
        }
    }

    private void queueLocalTitles(Map<String, Airing.Info> batch) {
        if (batch.isEmpty()) return;
        localPending.addAll(batch.keySet());
        titleWorker.execute(() -> {
            Map<String, Airing.Info> result = index.titles(batch);
            main.post(() -> {
                if (closed) return;
                for (String key : batch.keySet()) if (airing.containsKey(key)) localChecked.add(key);
                localPending.removeAll(batch.keySet());
                result.forEach(indexMatches::put);
                ratingChanged();
            });
        });
    }

    private void queueNetworkTitles(Map<String, Airing.Info> candidates, long now) {
        if (candidates.isEmpty() || !titlePending.isEmpty()) return;
        long nextBatch = Math.max(nextTitleBatch, WIKIMEDIA.blockedUntil());
        if (nextBatch > now) {
            scheduleRatingWork(nextBatch);
            return;
        }
        String firstKey = candidates.keySet().iterator().next();
        for (String key : candidates.keySet()) {
            if (titleRetry.get(key) == null) {
                firstKey = key;
                break;
            }
        }
        String language = titleLanguage(candidates.get(firstKey));
        boolean firstAttempt = titleRetry.get(firstKey) == null;
        Map<String, Airing.Info> batch = new LinkedHashMap<>();
        int encodedLength = 0, nameCount = 0;
        for (Map.Entry<String, Airing.Info> entry : candidates.entrySet()) {
            if (firstAttempt && titleRetry.get(entry.getKey()) != null) continue;
            Airing.Info info = entry.getValue();
            if (!titleLanguage(info).equals(language)) continue;
            List<String> names = wikiTitles(info, language);
            int candidateLength = Uri.encode(String.join("|", names)).length() + 3;
            if (!batch.isEmpty() && (encodedLength + candidateLength > 6_000 || nameCount + names.size() > 50)) break;
            batch.put(entry.getKey(), info);
            encodedLength += candidateLength;
            nameCount += names.size();
        }
        titlePending.addAll(batch.keySet());
        titleBatches.execute(() -> {
            long started = System.nanoTime();
            Map<String, Airing.Info> result = new LinkedHashMap<>();
            boolean unavailable = false;
            int httpStatus = 0;
            long providerDelay = 0;
            try { result.putAll(networkTitles(batch, language)); }
            catch (ProviderCoolingDown error) {
                unavailable = true;
                providerDelay = Math.max(0, error.until - System.currentTimeMillis());
            } catch (Network.HttpError error) {
                unavailable = true;
                httpStatus = error.status;
                providerDelay = error.status == 429 ? Math.max(RETRY_DELAY, error.retryAfter) : error.retryAfter;
            } catch (IOException | JSONException error) { unavailable = true; }
            Diagnostics.log(context, "title_batch", "language=" + language + " requested=" + batch.size()
                    + " matched=" + result.size() + " unavailable=" + unavailable + " http=" + httpStatus + Diagnostics.elapsed(started));
            boolean failed = unavailable;
            long batchDelay = providerDelay;
            main.post(() -> {
                if (closed) return;
                long finished = System.currentTimeMillis();
                nextTitleBatch = after(finished, Math.max(batchDelay, 400));
                for (String key : batch.keySet()) {
                    if (failed) titleRetry.put(key, after(finished, Math.max(RETRY_DELAY, batchDelay)));
                    else {
                        if (airing.containsKey(key)) titleChecked.add(key);
                        titleRetry.remove(key);
                    }
                }
                result.forEach((key, value) -> {
                    Airing.Info local = indexMatches.get(key);
                    indexMatches.put(key, local == null ? value : local.fill(value));
                });
                titlePending.removeAll(batch.keySet());
                ratingChanged();
            });
        });
    }

    private static String titleLanguage(Airing.Info info) {
        return CYRILLIC.matcher(queryTitle(info)).find() ? "ru" : "en";
    }

    private static String queryTitle(Airing.Info info) {
        return info.originalTitle.isEmpty() || CYRILLIC.matcher(info.name).find() ? info.name : info.originalTitle;
    }

    private Map<String, Airing.Info> networkTitles(Map<String, Airing.Info> batch, String language)
            throws IOException, JSONException {
        Set<String> names = new java.util.LinkedHashSet<>();
        batch.values().forEach(info -> names.addAll(wikiTitles(info, language)));
        String site = language + "wiki";
        JSONObject response = json("https://www.wikidata.org/w/api.php?action=wbgetentities&redirects=yes&format=json"
                + "&props=claims%7Csitelinks&sites=" + site + "&sitefilter=" + site + "&titles=" + Uri.encode(String.join("|", names)));
        JSONObject entities = response.getJSONObject("entities");
        Map<String, Airing.Info> result = new LinkedHashMap<>();
        for (Map.Entry<String, Airing.Info> entry : batch.entrySet()) {
            Airing.Info wanted = entry.getValue(), match = null;
            for (java.util.Iterator<String> keys = entities.keys(); keys.hasNext();) {
                Airing.Info candidate = matchTitle(entities.optJSONObject(keys.next()), site, wanted);
                if (candidate == null) continue;
                if (match != null && (!match.imdbId.equals(candidate.imdbId) || !match.kpId.equals(candidate.kpId))) {
                    match = null;
                    break;
                }
                match = candidate;
            }
            if (match != null) result.put(entry.getKey(), match);
        }
        return result;
    }

    private static List<String> wikiTitles(Airing.Info info, String language) {
        String title = queryTitle(info).replace('|', ' ').trim();
        boolean series = info.kind == Airing.Kind.SERIES;
        boolean russian = language.equals("ru");
        String type = russian ? (series ? "телесериал" : "фильм") : (series ? "TV series" : "film");
        List<String> names = new ArrayList<>();
        names.add(title);
        names.add(title + " (" + type + ")");
        if (russian) names.add(title + (series ? " (мультсериал)" : " (мультфильм)"));
        if (info.year > 0) {
            names.add(title + (russian ? " (" + type + ", " + info.year : " (" + info.year + " " + type) + ")");
        }
        return names;
    }

    private static Airing.Info matchTitle(JSONObject entity, String site, Airing.Info wanted) {
        if (entity == null || entity.has("missing")) return null;
        JSONObject claims = entity.optJSONObject("claims"), links = entity.optJSONObject("sitelinks");
        JSONObject page = links == null ? null : links.optJSONObject(site);
        if (page == null || claims == null) return null;
        String title = page.optString("title");
        String name = Airing.normalizedTitle(queryTitle(wanted));
        if (!name.equals(Airing.normalizedTitle(title))
                && !name.equals(Airing.normalizedTitle(title.replaceFirst("\\s*\\([^()]*\\)$", "")))) return null;
        JSONArray types = claims.optJSONArray("P31");
        boolean kindMatches = false;
        Set<String> allowedTypes = wanted.kind == Airing.Kind.SERIES ? SERIES_TYPES : FILM_TYPES;
        for (int i = 0; types != null && i < types.length(); i++) {
            JSONObject value = statementValue(types.optJSONObject(i));
            JSONObject type = value == null ? null : value.optJSONObject("value");
            if (type != null && allowedTypes.contains(type.optString("id"))) kindMatches = true;
        }
        if (!kindMatches) return null;
        if (wanted.year > 0) {
            JSONArray dates = wanted.kind == Airing.Kind.SERIES ? claims.optJSONArray("P580") : null;
            if (dates == null || dates.length() == 0) dates = claims.optJSONArray("P577");
            if (!matchingYear(dates, wanted.year)) return null;
        }
        String imdb = Airing.imdbId(claim(claims, "P345"));
        String kp = Airing.kpId(claim(claims, "P2603"));
        if (imdb.isEmpty() && kp.isEmpty()) return null;
        if (!imdb.isEmpty() && !wanted.imdbId.isEmpty() && !imdb.equals(wanted.imdbId)
                || !kp.isEmpty() && !wanted.kpId.isEmpty() && !kp.equals(wanted.kpId)) return null;
        return wanted.withIds(imdb.isEmpty() ? wanted.imdbId : imdb, kp.isEmpty() ? wanted.kpId : kp);
    }

    private static boolean matchingYear(JSONArray dates, int year) {
        for (int i = 0; dates != null && i < dates.length(); i++) {
            JSONObject row = dates.optJSONObject(i);
            if (row == null || "deprecated".equals(row.optString("rank"))) continue;
            JSONObject value = statementValue(row);
            JSONObject date = value == null ? null : value.optJSONObject("value");
            if (date != null && Airing.year(date.optString("time").replaceFirst("^\\+", "")) == year) return true;
        }
        return false;
    }

    private static JSONObject statementValue(JSONObject statement) {
        JSONObject snak = statement == null ? null : statement.optJSONObject("mainsnak");
        return snak == null ? null : snak.optJSONObject("datavalue");
    }

    enum RatingState { SCORED, ACTIVE, QUEUED, RETRY, UNAVAILABLE, MISSING }

    RatingState ratingState(Airing.Entry entry, Airing.Sort source, long now) {
        Airing.Info info = entry.info;
        if (source.score(info) > 0) return RatingState.SCORED;
        String key = entry.original.lookupKey();
        if (loadingRatings.contains(key)) return RatingState.QUEUED;
        if (!ratingQueue.containsKey(key)) return RatingState.MISSING;
        boolean imdb = source == Airing.Sort.IMDB;
        if ((imdb ? imdbSettled : kpSettled).contains(key)) return RatingState.MISSING;
        String externalId = imdb ? info.imdbId : info.kpId;
        if (externalId.isEmpty() && (localPending.contains(key) || titlePending.contains(key) || pending.contains(key))
                || pendingWidgets.contains(info.kpId)
                || imdb && (pendingArtwork.contains(key) || pendingTmdb.contains(key) || checkingImdb.contains(info.imdbId))
                || !imdb && pendingRutube.contains(rutubeKey(entry.original, ""))) return RatingState.ACTIVE;
        if (imdb && imdbRetry > now && !info.imdbId.isEmpty() && !imdbMisses.contains(info.imdbId)) return RatingState.UNAVAILABLE;
        if (retryTime(key, info, imdb, now) != Long.MAX_VALUE) return RatingState.RETRY;
        return RatingState.QUEUED;
    }

    long nextRatingAttempt(Airing.Entry entry, Airing.Sort source, long now) {
        long next = retryTime(entry.original.lookupKey(), entry.info, source == Airing.Sort.IMDB, now);
        return next == Long.MAX_VALUE ? 0 : next;
    }

    private long retryTime(String key, Airing.Info info, boolean imdb, long now) {
        long next = Long.MAX_VALUE;
        boolean missingId = imdb ? info.imdbId.isEmpty() : info.kpId.isEmpty();
        if (missingId) {
            long blocked = WIKIMEDIA.blockedUntil();
            if (blocked > now) next = Math.min(next, blocked);
            Long title = titleRetry.get(key);
            if (title != null && title > now) next = Math.min(next, title);
            Cached facts = found.get(key);
            if (facts != null && facts.retry && facts.expires > now) next = Math.min(next, facts.expires);
        }
        Scores widget = widgetScores.get(info.kpId);
        if (widget != null && widget.retry && widget.expires > now && (!imdb || info.imdbId.isEmpty())) {
            next = Math.min(next, widget.expires);
        }
        if (!imdb && info.kp == 0) {
            Cached rutube = rutubeResults.get(rutubeKey(key, ""));
            if (rutube == null && rutubeBlockedUntil > now) next = Math.min(next, rutubeBlockedUntil);
            if (rutube != null && rutube.retry && rutube.expires > now) next = Math.min(next, rutube.expires);
        }
        if (imdb) {
            if (imdbRetry > now && !info.imdbId.isEmpty() && !imdbMisses.contains(info.imdbId)) next = Math.min(next, imdbRetry);
            Cached art = alternatives.get(key);
            Cached facts = found.get(key);
            RatingHistory.Result saved = savedRatings.get(key);
            boolean wikimediaDone = titleChecked.contains(key) && facts != null && !facts.retry;
            long tmdbPause = tmdbRetryAt;
            if (info.imdbId.isEmpty() && tmdbPause > now && !store.tmdbToken().isEmpty()
                    && (wikimediaDone || saved != null && saved.complete) && art != null && !art.retry && art.expires > now) {
                next = Math.min(next, tmdbPause);
            }
            if (art != null && art.retry && art.expires > now) next = Math.min(next, art.expires);
        }
        return next;
    }

    private static long after(long now, long delay) {
        return delay > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + delay;
    }

    private static String rutubeKey(Airing.Info original, String episode) {
        return rutubeKey(original.lookupKey(), episode);
    }

    private static String rutubeKey(String titleKey, String episode) {
        return "rutube\n" + titleKey + "\n" + episode;
    }

    private boolean rutubeRatingChecked(Airing.Info original, long now) {
        Cached result = queueRutube(original, "", now);
        return result != null && !result.retry;
    }

    private Cached queueRutube(Airing.Info original, String episode, long now) {
        String key = rutubeKey(original, episode);
        Cached previous = rutubeResults.get(key);
        if (previous != null && previous.expires > now) {
            if (previous.retry) retryAt(previous.expires, now);
            return previous;
        }
        String title = original.name.trim();
        if (original.kind == Airing.Kind.OTHER || title.length() < 2 || title.length() > 150) {
            return new Cached(RutubeMetadata.empty(original.kind), "", Long.MAX_VALUE);
        }
        if (rutubeBlockedUntil > now) {
            retryAt(rutubeBlockedUntil, now);
            return null;
        }
        if (pendingRutube.size() >= 3 || !pendingRutube.add(key)) return null;
        rutubeWorker.execute(() -> {
            Cached cached = readCached(key, original.kind);
            if (cached == null) {
                cached = lookupRutube(original, episode);
                if (!cached.retry) writeCached(key, cached);
            }
            Cached result = cached;
            main.post(() -> {
                if (closed) return;
                rutubeResults.put(key, result);
                pendingRutube.remove(key);
                ratingChanged();
            });
        });
        return null;
    }

    private Cached lookupRutube(Airing.Info original, String episode) {
        long now = System.currentTimeMillis();
        if (rutubeBlockedUntil > now) {
            return new Cached(RutubeMetadata.empty(original.kind), "", rutubeBlockedUntil, true);
        }
        String query = original.name;
        if (original.kind == Airing.Kind.FILM && original.year > 0) query += " " + original.year;
        if (!episode.isEmpty()) {
            String[] parts = episode.split(":", 2);
            query += ", " + parts[0] + " сезон, " + parts[1] + " серия";
        }
        try {
            JSONObject response = json(RUTUBE_SEARCH + Uri.encode(query));
            Airing.Info matched = RutubeMetadata.match(response.optJSONArray("results"), original, episode);
            Diagnostics.log(context, "rutube_match", "kind=" + original.kind + " episode=" + !episode.isEmpty()
                    + " kp=" + (matched.kp > 0) + " poster=" + !matched.poster.isEmpty()
                    + " description=" + !matched.description.isEmpty());
            return new Cached(matched, "", System.currentTimeMillis() + RUTUBE_CACHE_AGE);
        } catch (Network.HttpError error) {
            now = System.currentTimeMillis();
            long until = after(now, Math.max(RETRY_DELAY, error.retryAfter));
            if (error.status == 429 || error.status == 403 || error.retryAfter > 0) rutubeBlockedUntil = until;
            return new Cached(RutubeMetadata.empty(original.kind), "", until, true);
        } catch (IOException | JSONException error) {
            return new Cached(RutubeMetadata.empty(original.kind), "", System.currentTimeMillis() + RETRY_DELAY, true);
        }
    }

    private void queueFacts(String key, Airing.Info original, long now) {
        long blocked = WIKIMEDIA.blockedUntil();
        if (blocked > now) {
            retryAt(blocked, now);
            return;
        }
        Cached previous = found.get(key);
        if (pending.size() >= 12 || pending.contains(key) || (previous != null && previous.expires > now)) return;
        pending.add(key);
        Airing.Info usable = usablePoster(key, original);
        lookups.execute(() -> {
            Cached value = load(key, usable, partial -> main.post(() -> {
                if (closed) return;
                found.put(key, partial);
                ratingChanged();
            }));
            main.post(() -> {
                if (closed) return;
                pending.remove(key);
                found.put(key, value);
                ratingChanged();
            });
        });
    }

    private Cached queueArtwork(Airing.Info original, Airing.Info combined, long now, boolean forRatings) {
        return queueArtwork(original, combined, now, forRatings, false);
    }

    private Cached queueArtwork(Airing.Info original, Airing.Info combined, long now, boolean forRatings, boolean visible) {
        String key = original.lookupKey();
        boolean registered = !combined.imdbId.isEmpty();
        Cached tmdb = null;
        String token = store.tmdbToken();
        int titleLength = combined.name.trim().length();
        boolean useTmdb = !token.isEmpty() && (registered ? visible : titleLength >= 2 && titleLength <= 150);
        if (useTmdb) {
            tmdb = queueTmdb(key, combined, token, now);
            if (tmdb != null && tmdb.retry) retryAt(tmdb.expires, now);
        }
        Cached facts = found.get(key);
        String alias = !original.originalTitle.isEmpty() ? original.originalTitle : facts == null ? "" : facts.alias;
        Long cineRetryAt = rejected.get("cinemeta\n" + key);
        boolean useCinemeta = forRatings || cineRetryAt == null || cineRetryAt <= now;
        String route = (registered ? "art\n" : "art-imdb\n") + key + "\n" + combined.imdbId + "\n" + alias + "\n" + useCinemeta;
        Cached previous = alternatives.get(key);
        if (previous != null && route.equals(previous.alias) && previous.expires > now) {
            return !registered && useTmdb && !previous.retry && (tmdb == null || tmdb.retry) ? tmdb : previous;
        }
        if (pendingArtwork.size() >= (visible ? 9 : 6) || !pendingArtwork.add(key)) return null;
        artwork.execute(() -> {
            String cacheKey = "checked\n" + route;
            Cached result = readCached(cacheKey, combined.kind);
            if (result == null) {
                LookupAttempt attempt = new LookupAttempt();
                Airing.Info candidate = alternateArt(combined, alias, useCinemeta, attempt, identified -> main.post(() -> {
                    if (closed) return;
                    Airing.Info known = indexMatches.get(key);
                    indexMatches.put(key, known == null ? identified : known.fill(identified));
                    ratingChanged();
                }));
                if (!registered) Diagnostics.log(context, "alternate_title", "result=" + (attempt.retry ? "unavailable"
                        : candidate.imdbId.isEmpty() ? "no_match" : "matched"));
                long age = attempt.retry ? RETRY_DELAY : candidate.poster.isEmpty() && candidate.imdb == 0 ? HOUR : 24 * HOUR;
                result = new Cached(candidate, route, Math.max(System.currentTimeMillis() + age, attempt.retryAfter), attempt.retry);
                if (!attempt.retry) writeCached(cacheKey, result);
            }
            Cached value = result;
            main.post(() -> {
                if (closed) return;
                pendingArtwork.remove(key);
                alternatives.put(key, value);
                if (value.info.imdb > 0 && !value.info.imdbId.isEmpty()) imdbScores.put(value.info.imdbId, value.info.imdb);
                ratingChanged();
            });
        });
        return null;
    }

    private Cached queueTmdb(String key, Airing.Info info, String token, long now) {
        String imdb = info.imdbId;
        Cached previous = tmdbResults.get(key);
        if (previous != null && previous.expires > now
                && (previous.alias.equals(imdb) || !imdb.isEmpty() && imdb.equals(previous.info.imdbId))) return previous;
        long blocked = tmdbRetryAt;
        if (blocked > now) return new Cached(metadata(info.kind, "", "", 0, "", "", ""), imdb, blocked, true);
        int concurrency = tmdbProblem.isEmpty() ? TMDB_CONCURRENCY : 1;
        if (pendingTmdb.size() >= concurrency || !pendingTmdb.add(key)) return null;
        tmdbWorker.execute(() -> {
            String cacheKey = "tmdb-v2\n" + key + "\n" + imdb;
            Cached result = readCached(cacheKey, info.kind);
            if (result == null) {
                Cached legacy = readCached("tmdb\n" + key + "\n" + imdb, info.kind);
                if (legacy != null && !legacy.info.imdbId.isEmpty()) result = legacy;
            }
            if (result == null) {
                long started = System.nanoTime();
                LookupAttempt attempt = new LookupAttempt();
                Airing.Info match = findTmdb(info, token, attempt);
                if (!attempt.retry) tmdbRecovered(token);
                long age = attempt.retry ? RETRY_DELAY : match.imdbId.isEmpty() ? 24 * HOUR : TMDB_CACHE_AGE;
                long expires = Math.max(after(System.currentTimeMillis(), age), attempt.retryAfter);
                result = new Cached(match, imdb, expires, attempt.retry);
                if (!attempt.retry) writeCached(cacheKey, result);
                Diagnostics.log(context, "tmdb_lookup", "kind=" + info.kind + " result="
                        + (attempt.retry ? "retry" : match.imdbId.isEmpty() ? "no_id" : "matched") + " lookup=" + attempt.titleOutcome
                        + (!attempt.retry && match.imdbId.isEmpty() ? missingTitleSample(info) : "") + Diagnostics.elapsed(started));
            }
            Cached value = result;
            main.post(() -> {
                if (closed) return;
                pendingTmdb.remove(key);
                if (!value.retry) tmdbResults.put(key, value);
                ratingChanged();
            });
        });
        return null;
    }

    private synchronized String missingTitleSample(Airing.Info info) {
        if (loggedTitleMisses >= 20 || info.name.contains("://")) return "";
        loggedTitleMisses++;
        String name = info.name.substring(0, Math.min(80, info.name.length())).replaceAll("[\\p{Cntrl}]+", " ");
        return " year=" + info.year + " title=" + name;
    }

    private void queueRatings(Airing.Info info, long now) {
        if ((info.imdb == 0 || info.kp == 0) && !info.kpId.isEmpty() && pendingWidgets.size() < 15
                && widgetDue(info.kpId, now) && pendingWidgets.add(info.kpId)) {
            widgets.execute(() -> {
                Scores result = readWidget(info.kpId);
                main.post(() -> {
                    if (closed) return;
                    pendingWidgets.remove(info.kpId);
                    widgetScores.put(info.kpId, result);
                    ratingChanged();
                });
            });
        }
        if (info.imdb == 0 && !info.imdbId.isEmpty()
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
        return imdbRetry <= now && imdbScores.get(id) == null && !imdbMisses.contains(id);
    }

    private void scheduleRatingBatch() {
        if (waitingForImdb.isEmpty() || batchScheduled || !checkingImdb.isEmpty()) return;
        batchScheduled = true;
        main.postDelayed(ratingBatch, 400);
    }

    private Scores readWidget(String id) {
        String key = "kp-checked\n" + id;
        Cached cached = readCached(key, Airing.Kind.OTHER);
        if (cached == null) {
            Cached legacy = readCached("kp\n" + id, Airing.Kind.OTHER);
            if (legacy != null && (legacy.info.imdb > 0 || legacy.info.kp > 0)) cached = legacy;
        }
        if (cached != null) return new Scores(cached.info.imdb, cached.info.kp, cached.expires, false);
        double kp = 0, imdb = 0;
        long started = System.nanoTime();
        String status = "ok";
        LookupAttempt attempt = new LookupAttempt();
        try (Network.Response response = Network.open("https://rating.kinopoisk.ru/" + id + ".xml", 8192, 6000, "application/xml, text/xml")) {
            String xml = readText(response.input, 8192);
            kp = score(KP_SCORE, xml);
            imdb = score(IMDB_SCORE, xml);
        } catch (IOException error) {
            status = error.getClass().getSimpleName();
            attempt.failed(error);
        }
        Diagnostics.log(context, "rating_widget", "source=kinopoisk status=" + status + " imdb=" + (imdb > 0)
                + " kp=" + (kp > 0) + Diagnostics.elapsed(started));
        long expires = System.currentTimeMillis() + (attempt.retry ? RETRY_DELAY : 24 * HOUR);
        if (!attempt.retry) writeCached(key, new Cached(metadata(Airing.Kind.OTHER, "", "", 0, "", id, "").withRatings(imdb, kp), "", expires));
        return new Scores(imdb, kp, expires, attempt.retry);
    }

    private void close() {
        closed = true;
        main.removeCallbacksAndMessages(null);
        lookups.shutdownNow();
        artwork.shutdownNow();
        tmdbWorker.shutdownNow();
        widgets.shutdownNow();
        ratings.shutdownNow();
        titleWorker.shutdownNow();
        titleBatches.shutdownNow();
        indexRefresh.shutdownNow();
        rutubeWorker.shutdownNow();
        HISTORY_WORKER.execute(history::close);
    }

    private Cached load(String key, Airing.Info original, Consumer<Cached> publish) {
        String cacheKey = "checked\n" + key;
        Cached cached = readCached(cacheKey, original.kind);
        if (cached != null) return cached;
        Cached legacy = readCached(key, original.kind);
        Airing.Info known = legacy == null ? original : original.fill(legacy.info);
        if (legacy != null && !known.imdbId.isEmpty() && !known.kpId.isEmpty()
                && !known.poster.isEmpty() && !known.description.isEmpty()) return legacy;
        Cached checked = online(known, publish);
        Cached result = legacy == null ? checked : new Cached(checked.info.fill(legacy.info),
                checked.alias.isEmpty() ? legacy.alias : checked.alias, checked.expires, checked.retry);
        if (!result.retry) writeCached(cacheKey, result);
        return result;
    }

    private Cached readCached(String key, Airing.Kind kind) {
        Cached resident = diskResults.get(key);
        if (resident != null && resident.expires > System.currentTimeMillis()) return resident;
        File destination = new File(cache, digest(key) + ".json");
        if (!destination.isFile()) return null;
        try (InputStream input = new FileInputStream(destination)) {
            JSONObject row = new JSONObject(readText(input, 8192));
            if (!key.equals(row.optString("key")) || row.optLong("expires") <= System.currentTimeMillis()) return null;
            Cached value = new Cached(new Airing.Info(kind, "", row.optString("description"), row.optString("poster"),
                    row.optInt("year"), row.optString("imdbId"), row.optString("kpId"), row.optDouble("imdb", 0),
                    row.optDouble("kp", 0), row.optString("source")), row.optString("alias"), row.optLong("expires"));
            diskResults.put(key, value);
            return value;
        } catch (IOException | JSONException ignored) { return null; }
    }

    private void writeCached(String key, Cached value) {
        diskResults.put(key, value);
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
        if (++writesSincePrune < 128) return;
        writesSincePrune = 0;
        File[] entries = cache.listFiles((directory, name) -> name.endsWith(".json"));
        if (entries == null || entries.length <= 8192) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < entries.length - 7168; i++) entries[i].delete();
    }

    private Cached online(Airing.Info original, Consumer<Cached> publish) {
        LookupAttempt attempt = new LookupAttempt();
        String imdbId = original.imdbId, kpId = original.kpId;
        String poster = "", description = "", source = "", alias = original.originalTitle, wikidataId = "";
        int year = 0;
        if (original.name.length() >= 2 && original.name.length() <= 150) {
            String language = CYRILLIC.matcher(original.name).find() ? "ru" : "en";
            JSONObject page = wiki(original, language, original.name, attempt);
            if (page == null && (!alias.isEmpty() || language.equals("en"))) {
                language = alias.isEmpty() ? "ru" : "en";
                page = wiki(original, language, alias.isEmpty() ? original.name : alias, attempt);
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
            if (wikidataId.isEmpty() && (imdbId.isEmpty() || kpId.isEmpty())) wikidataId = findEntity(original, language, attempt);
        }
        if (wikidataId.matches("Q[0-9]{1,14}") && (imdbId.isEmpty() || kpId.isEmpty() || poster.isEmpty())) {
            JSONObject entity = entity(wikidataId, attempt);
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
        long expires = System.currentTimeMillis() + (attempt.retry ? RETRY_DELAY : useful ? 24 * HOUR : HOUR);
        return new Cached(metadata(original.kind, description, poster, year, imdbId, kpId, source), alias,
                Math.max(expires, attempt.retryAfter), attempt.retry);
    }

    private static Airing.Info metadata(Airing.Kind kind, String description, String poster, int year, String imdbId, String kpId, String source) {
        return new Airing.Info(kind, "", description, poster, year, imdbId, kpId, 0, 0, source);
    }

    private String findEntity(Airing.Info info, String language, LookupAttempt attempt) {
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
        } catch (IOException | JSONException error) {
            attempt.failed(error);
            return "";
        }
    }

    private Airing.Info alternateArt(Airing.Info original, String alias, boolean useCinemeta,
                                    LookupAttempt attempt, Consumer<Airing.Info> identified) {
        Airing.Info movie = metadata(original.kind, "", "", 0, "", "", "");
        if (original.imdbId.isEmpty()) {
            String id = findImdbSuggestion(original, alias, attempt);
            if (!id.isEmpty()) {
                movie = movie.withIds(id, "");
                identified.accept(movie);
                original = original.withIds(id, original.kpId);
            }
        }
        if (useCinemeta) {
            try {
                JSONObject item = cinemeta(original, alias);
                if (item != null) {
                    String id = Airing.imdbId(item.optString("id"));
                    String poster = Playlist.resolve("", item.optString("poster"));
                    String description = shortDescription(item.optString("description", ""));
                    movie = movie.fill(metadata(original.kind, description, poster, Airing.year(item.optString("releaseInfo")),
                            id, "", "https://www.stremio.com/").withRatings(Airing.rating(item.optString("imdbRating")), 0));
                    if (!movie.poster.isEmpty() && !movie.description.isEmpty()) return movie;
                }
            } catch (IOException | JSONException error) { attempt.failed(error); }
        }
        if (original.kind == Airing.Kind.SERIES && (!original.imdbId.isEmpty()
                || !CYRILLIC.matcher(alias.isEmpty() ? original.name : alias).find())) {
            if (tvmazeRetryAt > System.currentTimeMillis()) {
                attempt.failed(new ProviderCoolingDown(tvmazeRetryAt));
                return movie;
            }
            try { return movie.fill(tvmaze(original, alias)); }
            catch (IOException | JSONException error) {
                if (error instanceof java.net.SocketException || error instanceof java.net.SocketTimeoutException
                        || error instanceof javax.net.ssl.SSLException || error instanceof Network.HttpError
                        && ((Network.HttpError) error).status == 429) tvmazeRetryAt = System.currentTimeMillis() + RETRY_DELAY;
                attempt.failed(error);
            }
        }
        return movie;
    }

    private Airing.Info findTmdb(Airing.Info original, String token, LookupAttempt attempt) {
        Airing.Info empty = metadata(original.kind, "", "", 0, "", "", "");
        if (tmdbRetryAt > System.currentTimeMillis()) {
            attempt.failed(new ProviderCoolingDown(tmdbRetryAt));
            return empty;
        }
        boolean series = original.kind == Airing.Kind.SERIES;
        String type = series ? "tv" : "movie";
        try {
            if (!original.imdbId.isEmpty()) {
                JSONArray rows = tmdbJson("find/" + original.imdbId + "?external_source=imdb_id&language=ru-RU", token)
                        .getJSONArray(series ? "tv_results" : "movie_results");
                JSONObject result = rows != null && rows.length() == 1 ? rows.optJSONObject(0) : null;
                return result == null ? empty : TmdbMetadata.info(result, original.kind, original.imdbId);
            }
            List<String> names = new ArrayList<>();
            names.add(original.name.trim());
            String base = series ? Airing.seriesTitle(original.name) : original.name;
            if (!base.equals(original.name)) names.add(base);
            if (!original.originalTitle.isEmpty()) names.add(original.originalTitle);
            for (String name : names) {
                if (name.length() < 2 || name.length() > 150) continue;
                String year = original.year == 0 ? "" : (series ? "&first_air_date_year=" : "&year=") + original.year;
                JSONArray rows = tmdbJson("search/" + type + "?language=ru-RU&include_adult=false&query=" + Uri.encode(name) + year, token)
                        .getJSONArray("results");
                JSONObject result = TmdbMetadata.exact(rows, original, name);
                String imdb;
                if (result != null) {
                    imdb = Airing.imdbId(tmdbJson(type + "/" + result.optInt("id") + "/external_ids", token).optString("imdb_id"));
                    attempt.titleOutcome = name.equals(names.get(0)) ? "title" : "alternate_name";
                } else {
                    attempt.titleOutcome = rows.length() == 0 ? "empty_search" : "no_exact_title";
                    if (rows.length() != 1) continue;
                    result = rows.optJSONObject(0);
                    if (result == null || result.optInt("id") <= 0 || original.year > 0
                            && original.year != Airing.year(result.optString(series ? "first_air_date" : "release_date"))) continue;
                    JSONObject details = tmdbJson(type + "/" + result.optInt("id")
                            + "?append_to_response=alternative_titles,external_ids&language=ru-RU", token);
                    if (!TmdbMetadata.hasAlias(details, series, name)) continue;
                    JSONObject ids = details.optJSONObject("external_ids");
                    imdb = ids == null ? "" : Airing.imdbId(ids.optString("imdb_id"));
                    attempt.titleOutcome = "catalog_alias";
                }
                if (imdb.isEmpty()) attempt.titleOutcome = "no_external_id";
                return TmdbMetadata.info(result, original.kind, imdb);
            }
            return empty;
        } catch (IOException | JSONException error) {
            attempt.failed(error);
            if (attempt.retry && !Thread.currentThread().isInterrupted()) attempt.retryAfter = pauseTmdb(token, error);
            return empty;
        }
    }

    private synchronized long pauseTmdb(String token, Exception error) {
        if (!token.equals(store.tmdbToken())) return 0;
        long now = System.currentTimeMillis();
        if (tmdbRetryAt > now) return tmdbRetryAt;
        Network.HttpError http = error instanceof Network.HttpError ? (Network.HttpError) error : null;
        long delay = 30_000L << Math.min(tmdbFailures++, 4);
        if (http != null && (http.status == 401 || http.status == 403)) delay = 15 * 60_000L;
        if (http != null && http.status == 429) delay = Math.max(RETRY_DELAY, delay);
        if (http != null) delay = Math.max(delay, http.retryAfter);
        tmdbProblem = http == null ? error.getClass().getSimpleName() : "http_" + http.status;
        tmdbRetryAt = after(now, delay);
        Diagnostics.log(context, "metadata_pause", "source=tmdb status=" + tmdbProblem + " retry_s=" + delay / 1000);
        return tmdbRetryAt;
    }

    private synchronized void tmdbRecovered(String token) {
        if (!tmdbProblem.isEmpty() && token.equals(store.tmdbToken()) && tmdbRetryAt <= System.currentTimeMillis()) {
            resetTmdbPause();
            Diagnostics.log(context, "metadata_recovered", "source=tmdb");
        }
    }

    String tmdbStatus() {
        String problem = tmdbProblem;
        if (problem.isEmpty()) return "";
        if (problem.equals("http_401") || problem.equals("http_403")) return "TMDB отклоняет доступ. Проверьте API Read Access Token.";
        if (problem.equals("http_429")) return "TMDB ограничил частоту запросов. Поиск продолжается по другим источникам.";
        return "TMDB временно недоступен. Поиск продолжается по другим источникам.";
    }

    private JSONObject tmdbJson(String path, String token) throws IOException, JSONException {
        try (Network.Response response = Network.open("https://api.themoviedb.org/3/" + path,
                2 * 1024 * 1024, 3500, "application/json", METADATA_AGENT, token)) {
            return new JSONObject(readText(response.input, 2 * 1024 * 1024));
        } catch (Network.HttpError error) {
            Diagnostics.log(context, "metadata_request", "source=tmdb status=http_" + error.status);
            throw error;
        }
    }

    private String findImdbSuggestion(Airing.Info original, String alias, LookupAttempt attempt) {
        String name = alias.isEmpty() ? original.name.trim() : alias.trim();
        if (name.length() < 2 || name.length() > 150) return "";
        try {
            JSONObject data = json("https://v3.sg.media-imdb.com/suggestion/x/" + Uri.encode(name) + ".json");
            String id = ImdbSuggestions.match(data.optJSONArray("d"), original, name);
            Diagnostics.log(context, "imdb_title_match", "kind=" + original.kind + " matched=" + !id.isEmpty());
            return id;
        } catch (IOException | JSONException error) {
            attempt.failed(error);
            return "";
        }
    }

    private JSONObject cinemeta(Airing.Info info, String alias) throws IOException, JSONException {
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

    private Airing.Info tvmaze(Airing.Info original, String alias) throws IOException, JSONException {
        JSONObject show = null;
        if (!original.imdbId.isEmpty()) {
            try {
                show = json("https://api.tvmaze.com/lookup/shows?imdb=" + original.imdbId);
            } catch (Network.HttpError error) {
                if (error.status != 404) throw error;
            }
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

    private JSONObject wiki(Airing.Info original, String language, String queryName, LookupAttempt attempt) {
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
        } catch (IOException | JSONException error) {
            attempt.failed(error);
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

    private JSONObject entity(String id, LookupAttempt attempt) {
        try {
            JSONObject entities = json("https://www.wikidata.org/w/api.php?action=wbgetentities&props=claims%7Clabels&languages=en&format=json&ids=" + id).optJSONObject("entities");
            return entities == null ? null : entities.optJSONObject(id);
        } catch (IOException | JSONException error) {
            attempt.failed(error);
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

    private JSONObject json(String address) throws IOException, JSONException {
        JSONObject response = new JSONObject(fetchText(address));
        if (response.has("error")) throw new IOException("Metadata source returned an error");
        return response;
    }

    private String fetchText(String address) throws IOException {
        long started = System.nanoTime();
        String host = Uri.parse(address).getHost();
        String source = "www.wikidata.org".equals(host) ? "wikidata" : "v3-cinemeta.strem.io".equals(host) ? "cinemeta"
                : "api.tvmaze.com".equals(host) ? "tvmaze" : "rutube.ru".equals(host) ? "rutube" : "v3.sg.media-imdb.com".equals(host) ? "imdb_search" : "wikipedia";
        boolean wikimedia = "www.wikidata.org".equals(host) || host != null && host.endsWith(".wikipedia.org");
        if (!wikimedia) return fetchText(address, source, Network.AGENT);
        WIKIMEDIA.acquire();
        try {
            long blocked = WIKIMEDIA.blockedUntil();
            if (blocked > System.currentTimeMillis()) throw new ProviderCoolingDown(blocked);
            return fetchText(address, source, METADATA_AGENT);
        } catch (Network.HttpError error) {
            if (error.status != 429 && error.retryAfter == 0) throw error;
            long pause = error.status == 429 ? Math.max(WIKIMEDIA_PAUSE, error.retryAfter) : error.retryAfter;
            long until = after(System.currentTimeMillis(), pause);
            WIKIMEDIA.blockUntil(until);
            Diagnostics.log(context, "metadata_pause", "source=wikimedia status=" + error.status
                    + " retry_s=" + pause / 1000 + Diagnostics.elapsed(started));
            throw new ProviderCoolingDown(until);
        } finally {
            WIKIMEDIA.release();
        }
    }

    private String fetchText(String address, String source, String agent) throws IOException {
        long started = System.nanoTime();
        try (Network.Response response = Network.open(address, 2 * 1024 * 1024, 3500, "application/json", agent)) {
            String result = readText(response.input, 2 * 1024 * 1024);
            Diagnostics.log(context, "metadata_request", "source=" + source + " status=ok" + Diagnostics.elapsed(started));
            return result;
        } catch (IOException error) {
            String status = error instanceof Network.HttpError ? "http_" + ((Network.HttpError) error).status : error.getClass().getSimpleName();
            Diagnostics.log(context, "metadata_request", "source=" + source + " status=" + status + Diagnostics.elapsed(started));
            throw error;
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
            FilmIndex.RatingBatch result = index.ratings(batch);
            main.post(() -> {
                if (closed) return;
                checkingImdb.clear();
                long now = System.currentTimeMillis();
                if (result == null) {
                    imdbRetry = now + RETRY_DELAY;
                    waitingForImdb.clear();
                    ratingChanged();
                    return;
                }
                imdbRetry = result.fresh || result.scores.size() == batch.size() ? 0 : now + RETRY_DELAY;
                for (String id : batch) {
                    double score = result.scores.getOrDefault(id, 0.0);
                    if (score > 0) imdbScores.put(id, score);
                    else if (result.fresh) imdbMisses.add(id);
                }
                if (imdbRetry > now) waitingForImdb.clear();
                ratingChanged();
                scheduleRatingBatch();
            });
        });
    }
}
