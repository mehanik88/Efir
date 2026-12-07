package ru.mehanik88.efir;

import org.json.JSONArray;
import org.json.JSONObject;

final class TmdbMetadata {
    private TmdbMetadata() { }

    static JSONObject exact(JSONArray rows, Airing.Info wanted, String name) {
        String query = Airing.normalizedTitle(name);
        if (query.isEmpty()) return null;
        boolean series = wanted.kind == Airing.Kind.SERIES;
        JSONObject match = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.optInt("id") <= 0) continue;
            String localized = row.optString(series ? "name" : "title");
            String original = row.optString(series ? "original_name" : "original_title");
            if (!query.equals(Airing.normalizedTitle(localized)) && !query.equals(Airing.normalizedTitle(original))) continue;
            int year = Airing.year(row.optString(series ? "first_air_date" : "release_date"));
            if (wanted.year > 0 && year != wanted.year) continue;
            if (match != null && match.optInt("id") != row.optInt("id")) return null;
            match = row;
        }
        return match;
    }

    static boolean hasAlias(JSONObject details, boolean series, String name) {
        JSONObject aliases = details.optJSONObject("alternative_titles");
        JSONArray rows = aliases == null ? null : aliases.optJSONArray(series ? "results" : "titles");
        String query = Airing.normalizedTitle(name);
        if (query.isEmpty()) return false;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject alias = rows.optJSONObject(i);
            if (alias != null && query.equals(Airing.normalizedTitle(alias.optString("title")))) return true;
        }
        return false;
    }

    static Airing.Info info(JSONObject row, Airing.Kind kind, String imdbId) {
        boolean series = kind == Airing.Kind.SERIES;
        String year = row.optString(series ? "first_air_date" : "release_date");
        String description = row.optString("overview").trim();
        if (description.length() > 750) description = description.substring(0, 747).trim() + "…";
        String path = row.optString("poster_path");
        String poster = path.matches("/[a-zA-Z0-9._-]+") ? "https://image.tmdb.org/t/p/w342" + path : "";
        String link = "https://www.themoviedb.org/" + (series ? "tv/" : "movie/") + row.optInt("id");
        return new Airing.Info(kind, "", description, poster, Airing.year(year), imdbId, "", 0, 0, link);
    }
}
