package ru.mehanik88.efir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Playlist {
    enum Kind { LIVE, MOVIE, SERIES }

    private static final Pattern ATTRIBUTE = Pattern.compile("([\\w-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");
    private static final Pattern EPISODE = Pattern.compile(
            "(?iu)(?:\\bS(\\d{1,3})[ ._-]*E(\\d{1,4})\\b|\\b(\\d{1,3})x(\\d{1,4})\\b|"
                    + "(?:сезон\\s*(\\d{1,4})\\s*[,.:–— -]*\\s*(?:серия|эпизод)\\s*(\\d{1,4}))|"
                    + "(?:(\\d{1,3})\\s*сезон\\s*[,.:–— -]*\\s*(\\d{1,4})\\s*(?:серия|эпизод)))");
    private static final Pattern SERIES_GROUP = Pattern.compile("(?iu)serial|series|сериал|сезон|эпизод|аниме|anime|ситком");
    private static final Pattern VOD_GROUP = Pattern.compile("(?iu)^(?:vod|видео по запросу)(?=$|[\\s:|/–—-])");
    private static final Pattern DURATION = Pattern.compile("^#EXTINF:\\s*([0-9]+(?:\\.[0-9]+)?)(?=$|[\\s,])", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIVE_GROUP = Pattern.compile("(?iu)канал|channel|(?:^|\\W)(?:live|тв|tv)(?:$|\\W)");
    private static final Pattern COUNTRY_CODE = Pattern.compile("\\.([a-zA-Z]{2})(?:@.*)?$");
    private static final Pattern CYRILLIC = Pattern.compile("[А-Яа-яЁё]");
    private static final Pattern VIDEO_EXTENSION = Pattern.compile("(?i)\\.(?:mp4|mkv|avi|m4v|mov|webm|mpg|mpeg)$");

    final List<Entry> movies = new ArrayList<>();
    final List<Entry> series = new ArrayList<>();
    final List<Entry> channels = new ArrayList<>();
    final Set<String> guides = new LinkedHashSet<>();
    private final Set<String> languages = new LinkedHashSet<>();
    private final Map<String, Entry> channelReplacements = new HashMap<>();
    private int entryCount;

    static final class Entry {
        final String title;
        final String id;
        final String tvName;
        final String group;
        final String logo;
        final String description;
        final String url;
        final String userAgent;
        final String referer;
        final String type;
        final Kind kind;
        final String seriesTitle;
        final String episodeLabel;
        final int season;
        final int episode;
        final String searchText;
        final String guideKey;
        final ChannelQuality quality;
        List<Entry> lowerQuality = Collections.emptyList();

        Entry(String title, Map<String, String> attributes, String group, String logo, String url,
              String userAgent, String referer, Kind kind) {
            this.title = title;
            this.id = attributes.getOrDefault("tvg-id", "");
            this.tvName = attributes.getOrDefault("tvg-name", "");
            this.group = group;
            this.logo = logo;
            String summary = attributes.getOrDefault("tvg-description", attributes.getOrDefault("description", ""));
            this.description = summary.length() <= 850 ? summary : summary.substring(0, 850);
            this.url = url;
            this.userAgent = userAgent;
            this.referer = referer;
            this.kind = kind;
            this.type = attributes.getOrDefault("type", "");
            Matcher match = EPISODE.matcher(title);
            if (kind == Kind.SERIES && match.find()) {
                String show = title.substring(0, match.start()).replaceFirst("[\\s:._|–—-]+$", "").trim();
                seriesTitle = show.isEmpty() ? title : show;
                int pair = match.group(1) != null ? 1 : match.group(3) != null ? 3 : match.group(5) != null ? 5 : 7;
                season = Integer.parseInt(match.group(pair));
                episode = Integer.parseInt(match.group(pair + 1));
                episodeLabel = "Сезон " + season + " · Серия " + episode;
            } else {
                seriesTitle = title;
                episodeLabel = "";
                season = 0;
                episode = 0;
            }
            searchText = searchKey(title + " " + tvName + " " + group);
            guideKey = kind == Kind.LIVE ? searchKey(id) + "\n" + searchKey(title) : "";
            quality = kind == Kind.LIVE ? ChannelQuality.read(title, tvName, attributes) : null;
        }

        String channelKey() { return guideKey + "\n" + group; }
    }

    String preferredChannelKey(String key) {
        Entry replacement = channelReplacements.get(key);
        return replacement == null ? key : replacement.channelKey();
    }

    int size() { return entryCount; }

    Set<String> guideRegions() {
        Set<String> regions = new LinkedHashSet<>();
        for (String country : languages) addRegion(regions, country);
        addRegion(regions, Locale.getDefault().getCountry());
        if (regions.isEmpty()) regions.add("RU");
        return regions;
    }

    private static void addRegion(Set<String> regions, String country) {
        if (regions.size() >= 5) return;
        String code = country.toUpperCase(Locale.ROOT);
        if (code.matches("[A-Z]{2}") && !code.equals("UN") && !code.equals("EU")) regions.add(code);
    }

    private void add(Entry entry) throws IOException {
        if (++entryCount > 60_000) throw new IOException("В плейлисте больше 60 000 записей.");
        switch (entry.kind) {
            case MOVIE: movies.add(entry); break;
            case SERIES: series.add(entry); break;
            case LIVE:
                channels.add(entry);
                Matcher country = COUNTRY_CODE.matcher(entry.id);
                if (country.find()) languages.add(country.group(1));
                if (CYRILLIC.matcher(entry.title).find()) languages.add("RU");
                break;
        }
    }

    static Playlist read(InputStream input, String base) throws IOException {
        Playlist playlist = new Playlist();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            Map<String, String> attributes = Collections.emptyMap();
            String title = "", group = "", sectionGroup = "", userAgent = "", referer = "";
            boolean hasEntry = false;
            boolean finite = false;
            for (String raw; (raw = reader.readLine()) != null; ) {
                if (raw.length() > 262_144) throw new IOException("Слишком длинная строка в плейлисте.");
                String line = raw.trim();
                if (line.startsWith("\ufeff")) line = line.substring(1).trim();
                if (line.isEmpty()) continue;
                if (line.regionMatches(true, 0, "#EXTM3U", 0, 7)) {
                    Map<String, String> header = attributes(line);
                    for (String name : new String[]{"url-tvg", "x-tvg-url", "tvg-url"}) {
                        for (String candidate : header.getOrDefault(name, "").split("[,;]")) {
                            String guide = resolve(base, candidate.trim());
                            if (!guide.isEmpty() && playlist.guides.size() < 12) playlist.guides.add(guide);
                        }
                    }
                } else if (line.regionMatches(true, 0, "#EXTINF:", 0, 8)) {
                    int comma = titleSeparator(line);
                    attributes = attributes(comma < 0 ? line : line.substring(0, comma));
                    title = comma < 0 ? "" : line.substring(comma + 1).trim();
                    group = attributes.getOrDefault("group-title", "");
                    Matcher duration = DURATION.matcher(line);
                    finite = duration.find() && Double.parseDouble(duration.group(1)) > 0;
                    userAgent = "";
                    referer = "";
                    hasEntry = true;
                } else if (line.regionMatches(true, 0, "#EXTGRP:", 0, 8)) {
                    String declared = line.substring(8).trim();
                    if (!hasEntry) sectionGroup = declared;
                    else if (group.isEmpty()) group = declared;
                } else if (hasEntry && line.regionMatches(true, 0, "#EXTVLCOPT:", 0, 11)) {
                    int equals = line.indexOf('=');
                    if (equals > 11) {
                        String key = line.substring(11, equals).trim().toLowerCase(Locale.ROOT);
                        String value = line.substring(equals + 1).trim();
                        if (key.equals("http-user-agent")) userAgent = value;
                        if (key.equals("http-referrer") || key.equals("http-referer")) referer = value;
                    }
                } else if (!line.startsWith("#")) {
                    if (!hasEntry) continue;
                    hasEntry = false;
                    String[] address = line.split("\\|", 2);
                    String url = resolve(base, address[0].trim());
                    if (url.isEmpty()) continue;
                    if (address.length == 2) {
                        for (String header : address[1].split("&")) {
                            int equals = header.indexOf('=');
                            if (equals < 0) continue;
                            String value;
                            try {
                                value = java.net.URLDecoder.decode(header.substring(equals + 1), StandardCharsets.UTF_8.name());
                            } catch (IllegalArgumentException ignored) {
                                continue;
                            }
                            String key = header.substring(0, equals);
                            if (key.equalsIgnoreCase("User-Agent")) userAgent = value;
                            if (key.equalsIgnoreCase("Referer")) referer = value;
                        }
                    }
                    if (title.isEmpty()) title = attributes.getOrDefault("tvg-name", "");
                    if (title.isEmpty()) title = "Без названия";
                    String logo = resolve(base, attributes.getOrDefault("tvg-logo", ""));
                    String channelGroup = group.isEmpty() ? sectionGroup : group;
                    Kind kind = kind(title, channelGroup, url, attributes.getOrDefault("type", ""), finite);
                    playlist.add(new Entry(title, attributes, channelGroup, logo, url, safeHeader(userAgent), safeHeader(referer), kind));
                }
            }
        }
        if (playlist.size() == 0) throw new IOException("В M3U нет записей с поддерживаемыми HTTP или HTTPS ссылками.");
        ChannelQuality.hideLowerQuality(playlist.channels, playlist.channelReplacements);
        return playlist;
    }

    static String resolve(String base, String candidate) {
        if (candidate == null || candidate.trim().isEmpty()) return "";
        try {
            URI uri = URI.create(candidate.replace(" ", "%20"));
            if (!uri.isAbsolute() && base != null && !base.isEmpty()) uri = URI.create(base).resolve(uri);
            String scheme = uri.getScheme();
            if (scheme != null && (scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
                    && uri.getHost() != null) return uri.toASCIIString();
        } catch (IllegalArgumentException ignored) { }
        return "";
    }

    static String searchKey(String value) {
        return value.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    private static Kind kind(String title, String group, String url, String declaredType, boolean finite) {
        String type = declaredType.toLowerCase(Locale.ROOT);
        if (type.equals("live") || type.equals("tv") || type.equals("channel")) return Kind.LIVE;
        if (type.equals("series")) return Kind.SERIES;
        if (type.equals("movie")) return Kind.MOVIE;

        String path = URI.create(url).getPath().toLowerCase(Locale.ROOT);
        if (path.contains("/live/")) return Kind.LIVE;
        if (path.contains("/series/") || EPISODE.matcher(title).find()) return Kind.SERIES;
        if (path.contains("/movie/")) return Kind.MOVIE;

        boolean onDemand = type.equals("vod") || path.contains("/vod/") || VOD_GROUP.matcher(group).find();
        if (!onDemand && !LIVE_GROUP.matcher(group).find()) onDemand = finite || VIDEO_EXTENSION.matcher(path).find();
        if (onDemand) return SERIES_GROUP.matcher(group).find() ? Kind.SERIES : Kind.MOVIE;
        return Kind.LIVE;
    }

    private static int titleSeparator(String line) {
        char quote = 0;
        for (int i = 8; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == quote) quote = 0;
            else if (quote == 0 && ch == ',') return i;
            else if (quote == 0 && (ch == '"' || ch == '\'') && i > 0) {
                int previous = i - 1;
                while (previous > 0 && Character.isWhitespace(line.charAt(previous))) previous--;
                if (line.charAt(previous) == '=') quote = ch;
            }
        }
        return -1;
    }

    private static Map<String, String> attributes(String line) {
        Map<String, String> result = new HashMap<>();
        Matcher matcher = ATTRIBUTE.matcher(line);
        while (matcher.find()) {
            String value = matcher.group(2) != null ? matcher.group(2) : matcher.group(3) != null ? matcher.group(3) : matcher.group(4);
            result.put(matcher.group(1).toLowerCase(Locale.ROOT), value.trim());
        }
        return result;
    }

    private static String safeHeader(String header) {
        return header.indexOf('\r') >= 0 || header.indexOf('\n') >= 0 ? "" : header;
    }
}
