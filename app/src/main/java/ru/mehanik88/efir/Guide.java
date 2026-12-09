package ru.mehanik88.efir;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

final class Guide {
    private static final DateTimeFormatter XML_TIME = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final long HOUR = 3_600_000L;
    private static final int MAX_PROGRAMMES = 80_000;

    static final class Programme {
        final long start;
        final long end;
        final String title;
        final Airing.Info info;

        Programme(long start, long end, String title) {
            this(start, end, title, Airing.describe(title, "", false, "", "", 0, "", "", 0, 0));
        }

        Programme(long start, long end, String title, Airing.Info info) {
            this.start = start;
            this.end = end;
            this.title = title;
            this.info = info;
        }

        boolean isOn(long time) { return start <= time && time < end; }
    }

    final Map<String, List<Programme>> schedules = new HashMap<>();
    final Map<String, ChannelInfo> channelInfo = new HashMap<>();

    static final class ChannelInfo {
        final String logo, description;

        ChannelInfo(String logo, String description) {
            this.logo = logo;
            this.description = description;
        }

        ChannelInfo fill(ChannelInfo fallback) {
            return new ChannelInfo(logo.isEmpty() ? fallback.logo : logo, description.isEmpty() ? fallback.description : description);
        }
    }

    private final Map<String, Airing.Info> titleIds = new HashMap<>();
    private final Set<String> ambiguousTitles = new HashSet<>();

    void indexTitles(List<Playlist.Entry> channels) {
        titleIds.clear();
        ambiguousTitles.clear();
        for (Playlist.Entry channel : channels) {
            for (Programme programme : schedule(channel)) {
                Airing.Info info = Airing.describe(channel, programme);
                if (info.kind == Airing.Kind.OTHER) continue;
                if (info.imdb > 0 || info.kp > 0) {
                    if (!info.imdbId.isEmpty()) indexTitle("imdb:" + info.imdbId, info);
                    if (!info.kpId.isEmpty()) indexTitle("kp:" + info.kpId, info);
                } else if (info.imdbId.isEmpty() && info.kpId.isEmpty()) continue;
                String key = titleKey(info);
                if (info.year > 0) indexTitle(key + info.year, info);
                if (info.description.length() >= 60) indexTitle(key + info.description, info);
            }
        }
    }

    private void indexTitle(String key, Airing.Info info) {
        if (ambiguousTitles.contains(key)) return;
        Airing.Info previous = titleIds.get(key);
        if (previous != null && !compatibleIds(previous, info)) {
            titleIds.remove(key);
            ambiguousTitles.add(key);
        } else titleIds.put(key, previous == null ? info : previous.fill(info));
    }

    Airing.Info metadata(Playlist.Entry channel, Programme programme) {
        Airing.Info info = Airing.describe(channel, programme);
        if (info.kind == Airing.Kind.OTHER) return info;
        if (!info.imdbId.isEmpty()) info = fillRatings(info, titleIds.get("imdb:" + info.imdbId));
        if (!info.kpId.isEmpty()) info = fillRatings(info, titleIds.get("kp:" + info.kpId));
        if (info.imdb > 0 && info.kp > 0 && !info.imdbId.isEmpty() && !info.kpId.isEmpty()) return info;
        String key = titleKey(info);
        Airing.Info byDescription = info.description.length() >= 60 ? titleIds.get(key + info.description) : null;
        Airing.Info byYear = info.year > 0 ? titleIds.get(key + info.year) : null;
        if (byDescription != null && byYear != null && !compatibleIds(byDescription, byYear)) return info;
        Airing.Info match = byDescription != null ? byDescription : byYear;
        if (match == null || !compatibleIds(info, match)) return info;
        if (info.year > 0 && match.year > 0 && info.year != match.year) return info;
        return fillRatings(info.withIds(info.imdbId.isEmpty() ? match.imdbId : info.imdbId,
                info.kpId.isEmpty() ? match.kpId : info.kpId), match);
    }

    private static Airing.Info fillRatings(Airing.Info info, Airing.Info match) {
        if (match == null || !compatibleIds(info, match)) return info;
        double imdb = info.imdb > 0 ? info.imdb : match.imdb;
        double kp = info.kp > 0 ? info.kp : match.kp;
        return imdb == info.imdb && kp == info.kp ? info : info.withRatings(imdb, kp);
    }

    private static boolean compatibleIds(Airing.Info a, Airing.Info b) {
        return (a.imdbId.isEmpty() || b.imdbId.isEmpty() || a.imdbId.equals(b.imdbId))
                && (a.kpId.isEmpty() || b.kpId.isEmpty() || a.kpId.equals(b.kpId));
    }

    private static String titleKey(Airing.Info info) {
        return info.kind + "\n" + Airing.normalizedTitle(info.name) + "\n";
    }

    static String key(Playlist.Entry channel) {
        return channel.guideKey;
    }

    String logo(Playlist.Entry channel) {
        ChannelInfo info = channelInfo(channel);
        return info == null ? "" : info.logo;
    }

    String description(Playlist.Entry channel) {
        ChannelInfo info = channelInfo(channel);
        return info == null || info.description.isEmpty() ? channel.description : info.description;
    }

    private ChannelInfo channelInfo(Playlist.Entry channel) {
        ChannelInfo info = channelInfo.get(key(channel));
        for (Playlist.Entry alternate : channel.lowerQuality) {
            ChannelInfo fallback = channelInfo.get(key(alternate));
            if (fallback != null) info = info == null ? fallback : info.fill(fallback);
            if (info != null && !info.logo.isEmpty() && !info.description.isEmpty()) break;
        }
        return info;
    }

    List<Programme> schedule(Playlist.Entry channel) {
        List<Programme> primary = schedules.get(key(channel));
        if (primary != null && !primary.isEmpty()) return primary;
        for (Playlist.Entry alternate : channel.lowerQuality) {
            List<Programme> fallback = schedules.get(key(alternate));
            if (fallback != null && !fallback.isEmpty()) return fallback;
        }
        return Collections.emptyList();
    }

    String scheduleStatus(Playlist.Entry channel, long now, boolean loading, boolean checked) {
        if (loading) return "Загружаем расписание…";
        if (!checked && schedule(channel).isEmpty()) return "Расписание ещё не проверялось";
        for (Programme programme : schedule(channel)) {
            if (programme.end > now) return "Сейчас для канала нет передачи в расписании";
        }
        return "У проверенных источников нет расписания для канала";
    }

    Programme current(Playlist.Entry channel, long now) {
        for (Programme programme : schedule(channel)) {
            if (programme.isOn(now)) return programme;
            if (programme.start > now) break;
        }
        return null;
    }

    static final class AiringSnapshot {
        final List<Airing.Entry> entries = new ArrayList<>();
        long nextChange = Long.MAX_VALUE;
    }

    AiringSnapshot airing(List<Playlist.Entry> channels, long now) {
        AiringSnapshot result = new AiringSnapshot();
        for (Playlist.Entry channel : channels) {
            for (Programme programme : schedule(channel)) {
                if (programme.end <= now) continue;
                if (programme.start > now) {
                    result.nextChange = Math.min(result.nextChange, programme.start);
                    break;
                }
                result.nextChange = Math.min(result.nextChange, programme.end);
                Airing.Info info = metadata(channel, programme);
                if (info.kind != Airing.Kind.OTHER) result.entries.add(new Airing.Entry(channel, programme, info));
                break;
            }
        }
        return result;
    }

    boolean covers(List<Playlist.Entry> channels, long now) {
        for (Playlist.Entry channel : channels) if (current(channel, now) == null) return false;
        return true;
    }

    long publicQuality(List<Playlist.Entry> channels, long now) {
        long score = 0;
        for (Playlist.Entry channel : channels) {
            for (Programme programme : schedule(channel)) {
                if (programme.start > now + 4 * HOUR) break;
                if (programme.end <= now) continue;
                if (programme.isOn(now)) score += 12;
                if (!programme.info.description.isEmpty()) score += 2;
                if (!programme.info.poster.isEmpty()) score += 4;
            }
        }
        return score;
    }

    void fillGaps(Guide fallback, long now) {
        fallback.channelInfo.forEach((key, value) -> channelInfo.merge(key, value, ChannelInfo::fill));
        for (Map.Entry<String, List<Programme>> entry : fallback.schedules.entrySet()) {
            List<Programme> existing = schedules.computeIfAbsent(entry.getKey(), unused -> new ArrayList<>());
            List<Programme> missing = new ArrayList<>();
            int cursor = 0;
            long lastMissingEnd = Long.MIN_VALUE;
            for (Programme programme : entry.getValue()) {
                if (programme.end <= now - HOUR || programme.start < lastMissingEnd) continue;
                while (cursor < existing.size() && existing.get(cursor).end <= programme.start) cursor++;
                if (cursor < existing.size() && existing.get(cursor).start < programme.end) {
                    for (int i = cursor; i < existing.size() && existing.get(i).start < programme.end; i++) {
                        Programme earlier = existing.get(i);
                        if (sameBroadcast(earlier, programme)) {
                            existing.set(i, new Programme(earlier.start, earlier.end, earlier.title, earlier.info.fill(programme.info)));
                            break;
                        }
                    }
                    continue;
                }
                missing.add(programme);
                lastMissingEnd = programme.end;
            }
            existing.addAll(missing);
            existing.sort(Comparator.comparingLong(p -> p.start));
        }
    }

    private static boolean sameBroadcast(Programme first, Programme second) {
        Airing.Info a = first.info, b = second.info;
        return Math.abs(first.start - second.start) <= 8 * 60_000L
                && Math.abs(first.end - second.end) <= 12 * 60_000L
                && (a.year == 0 || b.year == 0 || a.year == b.year)
                && (a.imdbId.isEmpty() || b.imdbId.isEmpty() || a.imdbId.equals(b.imdbId))
                && (a.kpId.isEmpty() || b.kpId.isEmpty() || a.kpId.equals(b.kpId))
                && (a.name.equalsIgnoreCase(b.name) || Airing.normalizedTitle(a.name).equals(Airing.normalizedTitle(b.name)));
    }

    static Guide read(InputStream input, List<Playlist.Entry> channels, long now)
            throws IOException, XmlPullParserException {
        return read(input, channels, now, "");
    }

    static Guide read(InputStream input, List<Playlist.Entry> channels, long now, String base)
            throws IOException, XmlPullParserException {
        return read(input, channels, now, base, true, () -> false);
    }

    static Guide read(InputStream input, List<Playlist.Entry> channels, long now, String base,
                      boolean trustNumericIds, BooleanSupplier cancelled) throws IOException, XmlPullParserException {
        Set<String> wantedIds = new HashSet<>();
        Set<String> wantedNames = new HashSet<>(), wantedExactNames = new HashSet<>();
        for (Playlist.Entry channel : channels) {
            rememberGuideChannel(channel, wantedIds, wantedNames, wantedExactNames, trustNumericIds);
            for (Playlist.Entry alternate : channel.lowerQuality) {
                rememberGuideChannel(alternate, wantedIds, wantedNames, wantedExactNames, trustNumericIds);
            }
        }
        wantedNames.remove("");
        wantedExactNames.remove("");
        Set<String> selected = new HashSet<>(wantedIds);
        Map<String, String> aliases = new HashMap<>(), exactAliases = new HashMap<>();
        Map<String, List<Programme>> data = new HashMap<>();
        Map<String, ChannelInfo> metadata = new HashMap<>();
        XmlPullParser parser = Xml.newPullParser();
        if (parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        }
        parser.setInput(input, null);
        if (parser.nextTag() != XmlPullParser.START_TAG || !parser.getName().equals("tv")) {
            throw new IOException("Ожидался файл телепрограммы XMLTV.");
        }
        int accepted = 0, events = 0, channelLimit = 0;
        for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if ((++events & 2047) == 0 && cancelled.getAsBoolean()) throw new IOException("Загрузка отменена.");
            if (event != XmlPullParser.START_TAG || parser.getDepth() != 2) continue;
            if (parser.getName().equals("channel")) {
                String id = attribute(parser, "id");
                String icon = "", description = "";
                int depth = parser.getDepth();
                while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) break;
                    if (event != XmlPullParser.START_TAG || parser.getDepth() != depth + 1 || id.isEmpty()) continue;
                    if (parser.getName().equals("display-name")) {
                        String name = parser.nextText();
                        addAlias(wantedExactNames, exactAliases, selected, Playlist.searchKey(name), id);
                        addAlias(wantedNames, aliases, selected, normalizeName(name), id);
                    } else if (parser.getName().equals("icon") && icon.isEmpty()) {
                        icon = Playlist.resolve(base, parser.getAttributeValue(null, "src"));
                    } else if (description.isEmpty() && (parser.getName().equals("desc") || parser.getName().equals("description"))) {
                        description = channelDescription(parser);
                    }
                }
                if (selected.contains(id) && (!icon.isEmpty() || !description.isEmpty())) {
                    metadata.merge(id, new ChannelInfo(icon, description), ChannelInfo::fill);
                }
            } else if (parser.getName().equals("programme")) {
                String id = attribute(parser, "channel");
                if (!selected.contains(id) || accepted >= MAX_PROGRAMMES) continue;
                if (channelLimit == 0) channelLimit = Math.min(240, Math.max(2, MAX_PROGRAMMES / selected.size()));
                long start = timestamp(parser.getAttributeValue(null, "start"));
                long end = timestamp(parser.getAttributeValue(null, "stop"));
                if (start == 0 || start > now + 48 * HOUR) continue;
                long keepSince = channelLimit < 48 ? now : now - HOUR;
                if (end == 0 ? start < now - 8 * HOUR : end <= start || end <= keepSince) continue;
                List<Programme> schedule = data.computeIfAbsent(id, unused -> new ArrayList<>());
                if (schedule.size() >= channelLimit) continue;
                Programme programme = readProgramme(parser, start, end, now, base);
                if (programme != null) {
                    schedule.add(programme);
                    accepted++;
                }
            }
        }
        for (List<Programme> schedule : data.values()) completeSchedule(schedule, now);
        data.values().removeIf(List::isEmpty);
        Guide guide = new Guide();
        for (Playlist.Entry channel : channels) {
            List<Programme> match = matchChannelVariants(data, channel, trustNumericIds, exactAliases, aliases);
            if (match != null) guide.schedules.put(key(channel), new ArrayList<>(match));
            ChannelInfo info = matchChannelVariants(metadata, channel, trustNumericIds, exactAliases, aliases);
            if (info != null) guide.channelInfo.put(key(channel), info);
        }
        return guide;
    }

    private static String channelDescription(XmlPullParser parser) throws IOException, XmlPullParserException {
        StringBuilder text = new StringBuilder();
        int depth = parser.getDepth();
        for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) break;
            if (event == XmlPullParser.TEXT && text.length() < 850) {
                text.append(clipped(parser.getText(), 850 - text.length()));
            }
        }
        return text.toString().trim();
    }

    private static void rememberGuideChannel(Playlist.Entry channel, Set<String> ids, Set<String> names,
                                             Set<String> exactNames, boolean trustNumericIds) {
        String id = Playlist.searchKey(channel.id);
        if (trustedId(id, trustNumericIds)) ids.add(id);
        if (!channel.tvName.isEmpty()) names.add(normalizeName(channel.tvName));
        names.add(normalizeName(channel.title));
        exactNames.add(Playlist.searchKey(channel.tvName));
        exactNames.add(Playlist.searchKey(channel.title));
    }

    private static <T> T matchChannelVariants(Map<String, T> data, Playlist.Entry channel, boolean trustNumericIds,
                                              Map<String, String> exactAliases, Map<String, String> aliases) {
        T match = matchChannel(data, channel, trustNumericIds, exactAliases, aliases);
        if (match != null) return match;
        for (Playlist.Entry alternate : channel.lowerQuality) {
            match = matchChannel(data, alternate, trustNumericIds, exactAliases, aliases);
            if (match != null) return match;
        }
        return null;
    }

    private static <T> T matchChannel(Map<String, T> data, Playlist.Entry channel, boolean trustNumericIds,
                                      Map<String, String> exactAliases, Map<String, String> aliases) {
        String id = Playlist.searchKey(channel.id);
        T match = trustedId(id, trustNumericIds) ? data.get(id) : null;
        if (match == null) match = data.get(exactAliases.get(Playlist.searchKey(channel.tvName)));
        if (match == null) match = data.get(exactAliases.get(Playlist.searchKey(channel.title)));
        if (match == null) match = data.get(aliases.get(normalizeName(channel.tvName)));
        if (match == null) match = data.get(aliases.get(normalizeName(channel.title)));
        return match;
    }

    private static boolean trustedId(String id, boolean trustNumericIds) {
        return !id.isEmpty() && (trustNumericIds || !id.matches("[0-9]+"));
    }

    private static void addAlias(Set<String> wanted, Map<String, String> aliases, Set<String> selected, String name, String id) {
        if (!wanted.contains(name)) return;
        selected.add(id);
        String old = aliases.putIfAbsent(name, id);
        if (old != null && !old.equals(id)) aliases.put(name, "");
    }

    private static void completeSchedule(List<Programme> schedule, long now) {
        schedule.sort(Comparator.comparingLong(p -> p.start));
        int next = 0;
        for (int i = 0; i < schedule.size(); i++) {
            Programme programme = schedule.get(i);
            if (programme.end != 0) continue;
            next = Math.max(i + 1, next);
            while (next < schedule.size() && schedule.get(next).start <= programme.start) next++;
            if (next >= schedule.size()) continue;
            long end = schedule.get(next).start;
            if (end > now - HOUR) schedule.set(i, new Programme(programme.start, end, programme.title, programme.info));
        }
        schedule.removeIf(programme -> programme.end == 0);
    }

    private static Programme readProgramme(XmlPullParser parser, long start, long end, long now, String base)
            throws IOException, XmlPullParserException {
        String title = "", originalTitle = "", description = "", poster = "", imdbId = "", kpId = "";
        StringBuilder categories = new StringBuilder();
        String language = Locale.getDefault().getLanguage();
        boolean episodic = false;
        int year = 0;
        double imdb = 0, kp = 0;
        int depth = parser.getDepth();
        for (int event; (event = parser.next()) != XmlPullParser.END_DOCUMENT; ) {
            if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) break;
            if (event != XmlPullParser.START_TAG || parser.getDepth() != depth + 1) continue;
            switch (parser.getName()) {
                case "title": {
                    String lang = parser.getAttributeValue(null, "lang");
                    String text = clipped(parser.nextText().trim(), 350);
                    if (!text.isEmpty() && (title.isEmpty() || language.equalsIgnoreCase(lang))) title = text;
                    if (!text.isEmpty() && lang != null && (lang.equalsIgnoreCase("en") || lang.regionMatches(true, 0, "en-", 0, 3))) originalTitle = text;
                    break;
                }
                case "desc": {
                    if (start > now + 24 * HOUR) break;
                    String lang = parser.getAttributeValue(null, "lang");
                    String text = clipped(parser.nextText().trim(), 850);
                    if (!text.isEmpty() && (description.isEmpty() || language.equalsIgnoreCase(lang))) description = text;
                    break;
                }
                case "category":
                    if (categories.length() < 350) categories.append(' ').append(clipped(parser.nextText(), 100));
                    break;
                case "original-title":
                    originalTitle = clipped(parser.nextText().trim(), 150);
                    break;
                case "date":
                case "year":
                    if (year == 0) year = Airing.year(parser.nextText().trim());
                    break;
                case "icon":
                    if (poster.isEmpty() && start <= now + 24 * HOUR) {
                        poster = Playlist.resolve(base, parser.getAttributeValue(null, "src"));
                    }
                    break;
                case "episode-num": {
                    String system = attribute(parser, "system");
                    String value = parser.nextText();
                    if (system.contains("imdb")) imdbId = Airing.imdbId(value);
                    else if (system.contains("kinopoisk") || system.contains("кинопоиск")) kpId = Airing.kpId(value);
                    else if (Airing.hasNumberedEpisode(value)) episodic = true;
                    else if (system.equals("xmltv_ns") && value.matches("\\s*\\d+(/\\d+)?\\s*\\.\\s*\\d+.*")) episodic = true;
                    break;
                }
                case "url": {
                    String value = parser.nextText();
                    if (imdbId.isEmpty() && value.contains("imdb.com/")) imdbId = Airing.imdbId(value);
                    if (kpId.isEmpty() && value.contains("kinopoisk.ru/")) kpId = Airing.kpId(value);
                    if (value.contains("kinopoisk.ru/series/")) episodic = true;
                    break;
                }
                case "star-rating":
                case "rating": {
                    String system = attribute(parser, "system");
                    if (system.contains("imdb")) imdb = readRating(parser);
                    else if (system.contains("kinopoisk") || system.contains("кинопоиск") || system.equals("kp")) kp = readRating(parser);
                    break;
                }
                default:
                    break;
            }
        }
        if (title.isEmpty()) return null;
        Airing.Info info = Airing.describe(title, categories.toString(), episodic, description, poster, year, imdbId, kpId, imdb, kp);
        if (!originalTitle.isEmpty() && info.kind != Airing.Kind.OTHER) {
            String translated = Airing.describe(originalTitle, categories.toString(), episodic, "", "", 0, "", "", 0, 0).name;
            info = info.withOriginalTitle(translated);
        }
        return new Programme(start, end, title, info);
    }

    private static double readRating(XmlPullParser parser) throws IOException, XmlPullParserException {
        int depth = parser.getDepth();
        double value = 0;
        for (int event; (event = parser.next()) != XmlPullParser.END_DOCUMENT; ) {
            if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) break;
            if (event == XmlPullParser.START_TAG && parser.getDepth() == depth + 1 && parser.getName().equals("value")) {
                value = Airing.rating(parser.nextText());
            }
        }
        return value;
    }

    private static String clipped(String value, int limit) {
        return value.length() > limit ? value.substring(0, limit) : value;
    }

    private static String attribute(XmlPullParser parser, String name) {
        String value = parser.getAttributeValue(null, name);
        return value == null ? "" : Playlist.searchKey(value);
    }

    private static String normalizeName(String input) {
        String normalized = Normalizer.normalize(Playlist.searchKey(input), Normalizer.Form.NFKC);
        return normalized.replaceFirst("(?:[\\s_-]+(?:fhd|uhd|hd|sd|4k))+$", "")
                .replaceAll("[−–](?=\\s*\\d)", "-").replaceAll("[-](?!\\s*\\d)", "")
                .replaceAll("[^\\p{L}\\p{N}+-]", "");
    }

    private static long timestamp(String value) {
        if (value == null || value.length() < 12) return 0;
        try {
            String input = value.trim();
            int separator = 0;
            while (separator < input.length() && Character.isDigit(input.charAt(separator))) separator++;
            String digits = input.substring(0, separator);
            if (digits.length() == 12) digits += "00";
            if (digits.length() != 14) return 0;
            String timezone = input.substring(separator).trim();
            ZoneOffset offset = timezone.isEmpty() || timezone.equalsIgnoreCase("UTC") || timezone.equalsIgnoreCase("GMT")
                    ? ZoneOffset.UTC : ZoneOffset.of(timezone);
            return LocalDateTime.parse(digits, XML_TIME).toInstant(offset).toEpochMilli();
        } catch (DateTimeException | IndexOutOfBoundsException ignored) {
            return 0;
        }
    }
}
