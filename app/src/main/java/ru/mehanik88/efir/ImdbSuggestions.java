package ru.mehanik88.efir;

import org.json.JSONArray;
import org.json.JSONObject;

final class ImdbSuggestions {
    private ImdbSuggestions() { }

    static String match(JSONArray results, Airing.Info wanted, String query) {
        String title = Airing.normalizedTitle(query);
        if (title.isEmpty()) return "";
        String match = "";
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject row = results.optJSONObject(i);
            if (row == null || !title.equals(Airing.normalizedTitle(row.optString("l")))) continue;
            String type = row.optString("qid");
            boolean series = type.equals("tvSeries") || type.equals("tvMiniSeries");
            boolean film = type.equals("movie") || type.equals("tvMovie");
            if (wanted.kind == Airing.Kind.SERIES ? !series : wanted.kind != Airing.Kind.FILM || !film) continue;
            if (wanted.year > 0 && row.optInt("y") != wanted.year) continue;
            String id = Airing.imdbId(row.optString("id"));
            if (id.isEmpty()) continue;
            if (!match.isEmpty() && !match.equals(id)) return "";
            match = id;
        }
        return match;
    }
}
