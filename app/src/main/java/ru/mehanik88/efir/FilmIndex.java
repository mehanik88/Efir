package ru.mehanik88.efir;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteStatement;
import android.util.AtomicFile;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

final class FilmIndex {
    private static final String TITLES = "wikidata-titles-20261203-r2.sqlite";
    private static final String TITLES_SOURCE = "https://raw.githubusercontent.com/mehanik88/Efir/title-index/titles-v1";
    private static final String DATASET = "https://datasets.imdbws.com/title.ratings.tsv.gz";
    private static final long DAY = 86_400_000L;
    private static final Object TITLES_LOCK = new Object(), RATINGS_LOCK = new Object();
    private static final Pattern EPISODE_SUFFIX = Pattern.compile("\\s*[-–—]{1,2}\\s*\\d{1,2}\\s*[-–—_]\\s*\\d{1,3}\\s*$");
    private final Context context;
    private final File titles, downloadedTitles, scores, legacy;
    private final SharedPreferences titleState;
    private long nextRefresh;

    FilmIndex(Context context) {
        this.context = context.getApplicationContext();
        titles = new File(this.context.getFilesDir(), TITLES);
        downloadedTitles = new File(this.context.getFilesDir(), "titles-v1.sqlite");
        titleState = this.context.getSharedPreferences("title-index", Context.MODE_PRIVATE);
        scores = new File(this.context.getFilesDir(), "imdb-scores.sqlite");
        legacy = new File(this.context.getCacheDir(), "film-info/imdb-ratings.tsv.gz");
    }

    Map<String, Airing.Info> titles(Map<String, Airing.Info> batch) {
        long started = System.nanoTime();
        Map<String, Airing.Info> result = new LinkedHashMap<>();
        try {
            File source;
            synchronized (TITLES_LOCK) {
                source = downloadedTitles.isFile() ? downloadedTitles : titles;
                if (!source.isFile()) extractTitles();
            }
            try (SQLiteDatabase db = open(source)) {
                for (Map.Entry<String, Airing.Info> entry : batch.entrySet()) {
                    Airing.Info match = findTitle(db, entry.getValue());
                    if (match != null) result.put(entry.getKey(), match);
                }
            }
        } catch (IOException | SQLiteException error) {
            Diagnostics.log(context, "local_titles_error", "error=" + error.getClass().getSimpleName());
        }
        Diagnostics.log(context, "local_titles_lookup", "requested=" + batch.size() + " matched=" + result.size() + Diagnostics.elapsed(started));
        return result;
    }

    enum TitleRefresh { UPDATED, CURRENT, RETRY }

    TitleRefresh refreshTitles() {
        long now = System.currentTimeMillis();
        if (downloadedTitles.isFile() && now - titleState.getLong("checked", 0) < DAY) return TitleRefresh.CURRENT;
        long started = System.nanoTime();
        try {
            String revision;
            try (Network.Response response = Network.open(TITLES_SOURCE + ".sha256", 128, 5000, "text/plain");
                 BufferedReader reader = new BufferedReader(new InputStreamReader(response.input, StandardCharsets.US_ASCII))) {
                revision = reader.readLine();
            }
            if (revision == null || !revision.matches("[0-9a-f]{64}")) throw new IOException("Invalid title index revision");
            boolean changed = !downloadedTitles.isFile() || !revision.equals(titleState.getString("revision", ""));
            if (changed) downloadTitles(revision);
            titleState.edit().putString("revision", revision).putLong("checked", now).apply();
            Diagnostics.log(context, "local_titles_refresh", "result=" + (changed ? "updated" : "current") + Diagnostics.elapsed(started));
            return changed ? TitleRefresh.UPDATED : TitleRefresh.CURRENT;
        } catch (IOException | SQLiteException | NoSuchAlgorithmException error) {
            Diagnostics.log(context, "local_titles_refresh", "result=retry error=" + error.getClass().getSimpleName()
                    + Diagnostics.elapsed(started));
            return TitleRefresh.RETRY;
        }
    }

    private void downloadTitles(String revision) throws IOException, NoSuchAlgorithmException {
        File temp = File.createTempFile("titles-", ".sqlite", titles.getParentFile());
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (Network.Response response = Network.open(TITLES_SOURCE + ".sqlite.gz", 64L * 1024 * 1024,
                    10_000, "application/gzip, */*")) {
                Files.copy(new DigestInputStream(response.input, digest), temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            String actual = String.format(Locale.ROOT, "%064x", new BigInteger(1, digest.digest()));
            if (!revision.equals(actual)) throw new IOException("Title index checksum mismatch");
            try (SQLiteDatabase db = open(temp);
                 Cursor names = db.rawQuery("SELECT name, kind, year, imdb, kp FROM titles LIMIT 1", null);
                 Cursor links = db.rawQuery("SELECT kp, imdb FROM kp_ids LIMIT 1", null);
                 Cursor integrity = db.rawQuery("PRAGMA quick_check", null)) {
                if (db.getVersion() != 1 || !names.moveToFirst() || !links.moveToFirst()
                        || !integrity.moveToFirst() || !"ok".equals(integrity.getString(0))) {
                    throw new IOException("Invalid title index");
                }
            }
            synchronized (TITLES_LOCK) {
                Files.move(temp.toPath(), downloadedTitles.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { temp.delete(); }
    }

    private void extractTitles() throws IOException {
        AtomicFile file = new AtomicFile(titles);
        try (InputStream input = new GZIPInputStream(context.getAssets().open(TITLES + ".bin"))) {
            FileOutputStream output = file.startWrite();
            try {
                byte[] buffer = new byte[32 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
                    output.write(buffer, 0, count);
                }
                file.finishWrite(output);
            } catch (IOException error) {
                file.failWrite(output);
                throw error;
            }
        }
    }

    private static Airing.Info findTitle(SQLiteDatabase db, Airing.Info info) {
        String kind = info.kind == Airing.Kind.FILM ? "1" : "2";
        String year = Integer.toString(info.year);
        if (!info.kpId.isEmpty()) {
            Airing.Info match = titleQuery(db, info, "kp > 0 AND kp = ? AND kind = ? AND (? = '0' OR year = ? OR year = 0)",
                    info.kpId, kind, year, year);
            if (match != null) return match;
            try (Cursor rows = db.rawQuery("SELECT imdb, kp FROM kp_ids WHERE kp = ? "
                    + "AND NOT EXISTS (SELECT 1 FROM titles WHERE kp > 0 AND kp = ?) LIMIT 2", new String[]{info.kpId, info.kpId})) {
                return unique(rows, info);
            }
        }
        Airing.Info match = byName(db, info, info.name, kind, year);
        if (match == null && !info.originalTitle.isEmpty()) match = byName(db, info, info.originalTitle, kind, year);
        if (match == null && info.kind == Airing.Kind.SERIES) {
            String base = EPISODE_SUFFIX.matcher(info.name).replaceFirst("");
            if (!base.equals(info.name) && base.length() >= 3) match = byName(db, info, base, kind, year);
        }
        return match;
    }

    private static Airing.Info byName(SQLiteDatabase db, Airing.Info info, String name, String kind, String year) {
        String normalized = Airing.normalizedTitle(name);
        if (info.year == 0) return titleQuery(db, info, "name = ? AND kind = ?", normalized, kind);
        Airing.Info dated = titleQuery(db, info, "name = ? AND kind = ? AND year = ?", normalized, kind, year);
        if (dated != null) return dated;
        return titleQuery(db, info, "name = ? AND kind = ? AND year = 0 AND NOT EXISTS "
                        + "(SELECT 1 FROM titles t WHERE t.name = ? AND t.kind = ? AND t.year > 0)",
                normalized, kind, normalized, kind);
    }

    private static Airing.Info titleQuery(SQLiteDatabase db, Airing.Info info, String filter, String... args) {
        try (Cursor rows = db.rawQuery("SELECT imdb, CASE WHEN COUNT(DISTINCT NULLIF(kp,0)) = 1 THEN MAX(kp) ELSE 0 END "
                + "FROM titles WHERE " + filter + " GROUP BY imdb LIMIT 2", args)) {
            return unique(rows, info);
        }
    }

    private static Airing.Info unique(Cursor rows, Airing.Info info) {
        if (!rows.moveToFirst()) return null;
        String imdb = String.format(Locale.ROOT, "tt%07d", rows.getLong(0));
        long kp = rows.getLong(1);
        if (rows.moveToNext() || (!info.imdbId.isEmpty() && !info.imdbId.equals(imdb))) return null;
        if (kp > 0 && !info.kpId.isEmpty() && !info.kpId.equals(Long.toString(kp))) return null;
        return info.withIds(imdb, kp > 0 ? Long.toString(kp) : info.kpId);
    }

    static final class RatingBatch {
        final Map<String, Double> scores;
        final boolean fresh;

        RatingBatch(Map<String, Double> scores, boolean fresh) {
            this.scores = scores;
            this.fresh = fresh;
        }
    }

    RatingBatch ratings(Set<String> ids) {
        synchronized (RATINGS_LOCK) {
            if (!ensureRatings()) return null;
            long started = System.nanoTime();
            Map<String, Double> result = new HashMap<>();
            try (SQLiteDatabase db = open(scores)) {
                List<String> batch = new ArrayList<>(ids);
                for (int offset = 0; offset < batch.size(); offset += 400) {
                    List<String> slice = batch.subList(offset, Math.min(batch.size(), offset + 400));
                    Map<Long, String> originalIds = new HashMap<>();
                    for (String id : slice) originalIds.put(Long.parseLong(id.substring(2)), id);
                    String[] args = originalIds.keySet().stream().map(String::valueOf).toArray(String[]::new);
                    String placeholders = String.join(",", java.util.Collections.nCopies(args.length, "?"));
                    try (Cursor rows = db.rawQuery("SELECT id, score FROM ratings WHERE id IN (" + placeholders + ")", args)) {
                        while (rows.moveToNext()) result.put(originalIds.get(rows.getLong(0)), rows.getInt(1) / 10.0);
                    }
                }
            } catch (SQLiteException error) {
                Diagnostics.log(context, "imdb_index_error", "error=" + error.getClass().getSimpleName());
                return null;
            }
            Diagnostics.log(context, "imdb_index_lookup", "requested=" + ids.size() + " matched=" + result.size() + Diagnostics.elapsed(started));
            return new RatingBatch(result, System.currentTimeMillis() - scores.lastModified() < DAY);
        }
    }

    private boolean ensureRatings() {
        long now = System.currentTimeMillis();
        if (scores.isFile() && now - scores.lastModified() < DAY) return true;
        if (now < nextRefresh) return scores.isFile();
        nextRefresh = now + 120_000L;
        if (!scores.isFile() && legacy.isFile()) {
            try (InputStream input = Network.decoded(new FileInputStream(legacy), 100L * 1024 * 1024)) {
                importRatings(input, "legacy");
                scores.setLastModified(legacy.lastModified());
                if (now - legacy.lastModified() < DAY) return true;
            } catch (IOException | SQLiteException error) {
                Diagnostics.log(context, "imdb_import_error", "source=legacy error=" + error.getClass().getSimpleName());
            }
        }
        Diagnostics.log(context, "imdb_refresh_start", "has_local=" + scores.isFile());
        try (Network.Response response = Network.open(DATASET, 100L * 1024 * 1024, 12_000, "application/gzip, */*")) {
            importRatings(response.input, "imdb");
        } catch (IOException | SQLiteException error) {
            Diagnostics.log(context, "imdb_refresh_error", "error=" + error.getClass().getSimpleName());
        }
        return scores.isFile();
    }

    private void importRatings(InputStream input, String source) throws IOException {
        long started = System.nanoTime();
        File temp = File.createTempFile("imdb-scores-", ".sqlite", scores.getParentFile());
        int count = 0;
        try {
            try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(temp, null);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8), 32 * 1024)) {
                db.execSQL("CREATE TABLE ratings (id INTEGER PRIMARY KEY, score INTEGER NOT NULL)");
                if (!"tconst\taverageRating\tnumVotes".equals(reader.readLine())) throw new IOException("Invalid rating dataset header");
                db.beginTransaction();
                try (SQLiteStatement insert = db.compileStatement("INSERT INTO ratings VALUES (?, ?)")) {
                    for (String line; (line = reader.readLine()) != null;) {
                        if (Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
                        int first = line.indexOf('\t');
                        int second = line.indexOf('\t', first + 1);
                        if (!line.startsWith("tt") || first < 3 || second < 0) throw new IOException("Invalid rating row");
                        long id;
                        try { id = Long.parseLong(line.substring(2, first)); }
                        catch (NumberFormatException error) { throw new IOException("Invalid rating ID", error); }
                        long score = Math.round(Airing.rating(line.substring(first + 1, second)) * 10);
                        if (id <= 0 || score <= 0) throw new IOException("Invalid rating row");
                        insert.bindLong(1, id);
                        insert.bindLong(2, score);
                        insert.executeInsert();
                        count++;
                    }
                    if (count < 1000) throw new IOException("Incomplete rating dataset");
                    db.setTransactionSuccessful();
                } finally { db.endTransaction(); }
            }
            Files.move(temp.toPath(), scores.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Diagnostics.log(context, "imdb_index_ready", "source=" + source + " rows=" + count + Diagnostics.elapsed(started));
        } finally { temp.delete(); }
    }

    private static SQLiteDatabase open(File file) {
        return SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
    }
}
