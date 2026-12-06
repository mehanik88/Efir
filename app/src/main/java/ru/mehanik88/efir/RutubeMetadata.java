package ru.mehanik88.efir;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RutubeMetadata {
    private static final Pattern QUALIFIED_TITLE = Pattern.compile("^(.+?)\\s*\\(([^()]*)\\)\\s*$");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:18|19|20)[0-9]{2}(?![0-9])");
    private static final Pattern EPISODE = Pattern.compile(
            "(?iu)^(.+?)\\s*[,|│┊:—–-]*\\s*(?:(\\d{1,3})\\s*сезон\\s*[,.:–— -]*"
                    + "(\\d{1,4})\\s*(?:серия|эпизод)|сезон\\s*(\\d{1,3})\\s*[,.:–— -]*"
                    + "(?:серия|эпизод)\\s*(\\d{1,4})|S(\\d{1,3})[ ._-]*E(\\d{1,4}))\\s*$");

    private RutubeMetadata() { }

    static String episodeKey(String title) {
        Matcher episode = EPISODE.matcher(title);
        if (!episode.matches()) return "";
        for (int group = 2; group <= 6; group += 2) {
            if (episode.group(group) != null) {
                int season = Integer.parseInt(episode.group(group));
                int number = Integer.parseInt(episode.group(group + 1));
                return season + ":" + number;
            }
        }
        return "";
    }

    static Airing.Info match(JSONArray results, Airing.Info wanted, String episodeKey) {
        String title = Airing.normalizedTitle(wanted.name);
        String alias = Airing.normalizedTitle(wanted.originalTitle);
        Candidate chosen = null;
        int knownYear = 0;
        double rating = 0;
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject row = results.optJSONObject(i);
            Candidate match = row == null ? null : candidate(row, wanted, title, alias, episodeKey);
            if (match == null) continue;
            if (knownYear > 0 && match.year > 0 && knownYear != match.year
                    || rating > 0 && match.rating > 0 && Double.compare(rating, match.rating) != 0) return empty(wanted.kind);
            if (match.year > 0) knownYear = match.year;
            if (match.rating > 0) rating = match.rating;
            if (chosen == null || match.artworkCount() > chosen.artworkCount()) chosen = match;
        }
        if (chosen == null) return empty(wanted.kind);
        return new Airing.Info(wanted.kind, "", chosen.description, chosen.poster, knownYear,
                "", "", 0, rating, chosen.source);
    }

    private static Candidate candidate(JSONObject row, Airing.Info wanted, String title, String alias, String requestedEpisode) {
        if (!row.optBoolean("is_official") || row.optBoolean("is_hidden") || row.optBoolean("is_deleted")
                || row.optBoolean("is_livestream") || row.optBoolean("is_audio")) return null;
        JSONObject metadata = row.optJSONObject("movie_meta");
        if (metadata == null) return null;
        String type = Airing.normalizedTitle(metadata.optString("content_type"));
        boolean series = wanted.kind == Airing.Kind.SERIES;
        if (series ? !type.equals("сериал") && !type.equals("мультсериал") && !type.equals("телесериал")
                : wanted.kind != Airing.Kind.FILM || !type.equals("фильм") && !type.equals("мультфильм")) return null;

        String name = row.optString("title").trim();
        boolean includeArtwork = !series;
        int year = metadata.optInt("release_year", metadata.optInt("year"));
        if (series) {
            Matcher episode = EPISODE.matcher(name);
            if (episode.matches()) {
                includeArtwork = !requestedEpisode.isEmpty() && requestedEpisode.equals(episodeKey(name));
                if (!requestedEpisode.isEmpty() && !includeArtwork) return null;
                name = episode.group(1).trim();
            } else if (!requestedEpisode.isEmpty()) return null;
        } else {
            if (row.optInt("duration") < 45 * 60) return null;
            Matcher suffix = QUALIFIED_TITLE.matcher(name);
            if (suffix.matches()) {
                Matcher yearInTitle = YEAR.matcher(suffix.group(2));
                if (yearInTitle.find()) {
                    int parsedYear = Airing.year(yearInTitle.group());
                    if (year > 0 && year != parsedYear) return null;
                    year = parsedYear;
                    name = suffix.group(1);
                }
            }
        }
        String exact = Airing.normalizedTitle(name);
        if (exact.isEmpty() || !exact.equals(title) && !exact.equals(alias)) return null;
        if (wanted.year > 0 && (!series || year > 0) && wanted.year != year) return null;
        String description = includeArtwork ? description(row.optString("description")) : "";
        String poster = includeArtwork ? rutubeUrl(row.optString("thumbnail_url")) : "";
        String source = description.isEmpty() && poster.isEmpty() ? "" : rutubeUrl(row.optString("video_url"));
        double rating = Airing.rating(metadata.optString("kinopoisk_rating"));
        return new Candidate(year, rating, description, poster, source);
    }

    static Airing.Info empty(Airing.Kind kind) {
        return new Airing.Info(kind, "", "", "", 0, "", "", 0, 0, "");
    }

    private static String description(String raw) {
        String cleaned = raw.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        return cleaned.length() > 750 ? cleaned.substring(0, 747).trim() + "…" : cleaned;
    }

    private static String rutubeUrl(String value) {
        String resolved = Playlist.resolve("", value);
        if (resolved.isEmpty()) return "";
        URI uri = URI.create(resolved);
        String host = uri.getHost();
        return "https".equals(uri.getScheme()) && host != null
                && (host.equalsIgnoreCase("rutube.ru") || host.equalsIgnoreCase("pic.rutube.ru")
                    || host.equalsIgnoreCase("pic.rtbcdn.ru"))
                ? resolved : "";
    }

    private static final class Candidate {
        final int year;
        final double rating;
        final String description, poster, source;

        Candidate(int year, double rating, String description, String poster, String source) {
            this.year = year;
            this.rating = rating;
            this.description = description;
            this.poster = poster;
            this.source = source;
        }

        int artworkCount() { return (poster.isEmpty() ? 0 : 1) + (description.isEmpty() ? 0 : 1); }
    }
}
