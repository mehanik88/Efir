package ru.mehanik88.efir;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.HashMap;
import java.util.Map;

final class RatingHistory extends SQLiteOpenHelper {
    static final class Result {
        final Airing.Info info;
        final boolean complete;

        Result(Airing.Info info, boolean complete) {
            this.info = info;
            this.complete = complete;
        }
    }

    private final Context context;

    RatingHistory(Context context) {
        super(context, "rating-history.sqlite", null, 3);
        this.context = context;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE results (title_key TEXT PRIMARY KEY, imdb_id TEXT NOT NULL, kp_id TEXT NOT NULL,"
                + " imdb REAL NOT NULL, kp REAL NOT NULL, complete INTEGER NOT NULL, checked_at INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID");
        createIndexes(db);
    }

    private static void createIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS results_imdb_id ON results(imdb_id) WHERE imdb_id <> ''");
        db.execSQL("CREATE INDEX IF NOT EXISTS results_kp_id ON results(kp_id) WHERE kp_id <> ''");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) createIndexes(db);
        if (oldVersion < 3) db.execSQL("ALTER TABLE results ADD COLUMN checked_at INTEGER NOT NULL DEFAULT 0");
    }

    Map<String, Result> read(Map<String, Airing.Info> titles) {
        Map<String, Result> result = new HashMap<>();
        try {
            SQLiteDatabase db = getReadableDatabase();
            String[] args = new String[1];
            for (Map.Entry<String, Airing.Info> title : titles.entrySet()) {
                args[0] = title.getKey();
                try (Cursor row = db.rawQuery("SELECT imdb_id, kp_id, imdb, kp, complete, checked_at FROM results WHERE title_key = ?", args)) {
                    Airing.Info known = title.getValue();
                    boolean existing = row.moveToFirst();
                    boolean complete = existing && row.getInt(4) != 0
                            && (row.getDouble(2) > 0 && row.getDouble(3) > 0
                            || row.getLong(5) > System.currentTimeMillis() - 86_400_000L);
                    if (existing) known = known.fill(new Airing.Info(known.kind, "", "", "", 0, row.getString(0),
                            row.getString(1), row.getDouble(2), row.getDouble(3), ""));
                    Airing.Info recovered = known;
                    if (known.imdb == 0 || known.kp == 0) {
                        if (!known.imdbId.isEmpty()) recovered = recoverById(db, known, true);
                        if (!recovered.kpId.isEmpty() && (recovered.imdb == 0 || recovered.kp == 0)) {
                            recovered = recoverById(db, recovered, false);
                        }
                    }
                    if (existing || recovered != known) {
                        Airing.Info scores = new Airing.Info(known.kind, "", "", "", 0, recovered.imdbId,
                                recovered.kpId, recovered.imdb, recovered.kp, "");
                        result.put(args[0], new Result(scores, complete));
                    }
                }
            }
        } catch (SQLiteException error) {
            Diagnostics.log(context, "rating_history_error", "operation=read error=" + error.getClass().getSimpleName());
        }
        return result;
    }

    private Airing.Info recoverById(SQLiteDatabase db, Airing.Info info, boolean byImdb) {
        String column = byImdb ? "imdb_id" : "kp_id";
        String id = byImdb ? info.imdbId : info.kpId;
        // A provider ID identifies the same work across differently named broadcasts.
        String query = "SELECT DISTINCT imdb_id, kp_id, imdb, kp FROM results WHERE " + column
                + " <> '' AND " + column + " = ? ORDER BY imdb_id, kp_id";
        Airing.Info merged = info;
        try (Cursor rows = db.rawQuery(query, new String[]{id})) {
            while (rows.moveToNext()) {
                String imdb = rows.getString(0), kp = rows.getString(1);
                if (!imdb.isEmpty() && !merged.imdbId.isEmpty() && !imdb.equals(merged.imdbId)
                        || !kp.isEmpty() && !merged.kpId.isEmpty() && !kp.equals(merged.kpId)) return info;
                merged = merged.fill(new Airing.Info(info.kind, "", "", "", 0, imdb, kp,
                        rows.getDouble(2), rows.getDouble(3), ""));
            }
        }
        return merged;
    }

    void save(Map<String, Result> results) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (Map.Entry<String, Result> result : results.entrySet()) {
                    Airing.Info info = result.getValue().info;
                    ContentValues row = new ContentValues();
                    row.put("title_key", result.getKey());
                    row.put("imdb_id", info.imdbId);
                    row.put("kp_id", info.kpId);
                    row.put("imdb", info.imdb);
                    row.put("kp", info.kp);
                    row.put("complete", result.getValue().complete ? 1 : 0);
                    row.put("checked_at", result.getValue().complete ? System.currentTimeMillis() : 0);
                    if (db.insertWithOnConflict("results", null, row, SQLiteDatabase.CONFLICT_REPLACE) < 0)
                        throw new SQLiteException("Could not save rating result");
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        } catch (SQLiteException error) {
            Diagnostics.log(context, "rating_history_error", "operation=save error=" + error.getClass().getSimpleName());
        }
    }
}
