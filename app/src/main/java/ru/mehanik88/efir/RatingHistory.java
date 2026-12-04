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
        super(context, "rating-history.sqlite", null, 1);
        this.context = context;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE results (title_key TEXT PRIMARY KEY, imdb_id TEXT NOT NULL, kp_id TEXT NOT NULL,"
                + " imdb REAL NOT NULL, kp REAL NOT NULL, complete INTEGER NOT NULL) WITHOUT ROWID");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { }

    Map<String, Result> read(Map<String, Airing.Info> titles) {
        Map<String, Result> result = new HashMap<>();
        try {
            SQLiteDatabase db = getReadableDatabase();
            String[] args = new String[1];
            for (Map.Entry<String, Airing.Info> title : titles.entrySet()) {
                args[0] = title.getKey();
                try (Cursor row = db.rawQuery("SELECT imdb_id, kp_id, imdb, kp, complete FROM results WHERE title_key = ?", args)) {
                    if (row.moveToFirst()) result.put(args[0], new Result(new Airing.Info(title.getValue().kind, "", "", "", 0, row.getString(0), row.getString(1),
                            row.getDouble(2), row.getDouble(3), ""), row.getInt(4) != 0));
                }
            }
        } catch (SQLiteException error) {
            Diagnostics.log(context, "rating_history_error", "operation=read error=" + error.getClass().getSimpleName());
        }
        return result;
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
