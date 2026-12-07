package ru.mehanik88.efir;

import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Airing {
    static final int TIME_INTERVAL_MINUTES = 30;
    private static final long TIME_INTERVAL = TIME_INTERVAL_MINUTES * 60_000L;
    enum Kind { FILM, SERIES, OTHER }

    enum Sort {
        NEWEST("Только начались"), LONGEST("Дольше в эфире"), ENDING("Скоро закончатся"),
        IMDB("Рейтинг IMDb"), KINOPOISK("Рейтинг Кинопоиска");

        final String label;

        Sort(String label) { this.label = label; }

        double score(Info info) { return this == IMDB ? info.imdb : info.kp; }
    }

    private static final String SERIES_PREFIX = "(?:т\\s*[./]\\s*с|сериал|телесериал|мультсериал|д\\s*[./]\\s*с|м\\s*[./]\\s*с|tv series)";
    private static final String FILM_PREFIX = "(?:[хдм]\\s*[./]\\s*ф|художественный фильм|документальный фильм|мультфильм|кинофильм|фильм|feature film|movie)";
    private static final Pattern LEADING_SERIES = Pattern.compile("(?iu)^" + SERIES_PREFIX + "(?=[.\\s:«\"—-]|$)");
    private static final Pattern LEADING_FILM = Pattern.compile("(?iu)^" + FILM_PREFIX + "(?=[.\\s:«\"—-]|$)");
    private static final Pattern EPISODE = Pattern.compile("(?iu)(?:\\bS\\d{1,3}[ ._-]*E\\d{1,4}\\b|\\b\\d{1,3}x\\d{1,4}\\b|(?:^|[,.\\s\\-–])(?:сезон|серия|эпизод)\\s*\\d|\\d+[-яй ]+\\s*(?:серия|эпизод)\\b)");
    private static final Pattern EPISODE_SUFFIX = Pattern.compile("[│┊|]\\s*\\d{1,5}\\s*$");
    private static final Pattern GENRE_SERIES = Pattern.compile("(?iu)(?:телесериал|мультсериал|(?<![а-яa-z])сериал(?:ы|ьные)?(?![а-яa-z])|(?<![a-z])(?:tv series|series|soap opera)(?![a-z]))");
    private static final Pattern GENRE_FILM = Pattern.compile("(?iu)(?:кино(?:фильм|театр|зал)?|мультфильм|(?<![а-яa-z])фильм(?:ы|ов)?(?![а-яa-z])|(?<![a-z])(?:movies?|films?|cinema)(?![a-z]))");
    private static final Pattern NON_FICTION = Pattern.compile("(?iu)(?:новости|новост[ин]|телемагазин|реклама|профилактика|перерыв|инфоканал|концерт|спорт|ток-шоу|(?<![a-z])(?:news|sports?|shopping|talk show)(?![a-z]))");
    private static final Pattern YEAR = Pattern.compile("(?:^|\\(|\\[|,\\s*)(18[89]\\d|19\\d\\d|20\\d\\d)(?:\\s*(?:г\\.?|год))?(?=\\)|\\]|$)");
    private static final Pattern IMDB_ID = Pattern.compile("(?i)\\btt[0-9]{5,12}\\b");
    private static final Pattern KP_ID = Pattern.compile("(?:/(?:film|series)/)?([0-9]{1,10})/?$");

    private static final Pattern POSTER_KP = Pattern.compile(
            "https?://kinopoiskapiunofficial\\.tech/images/posters/kp(?:_small)?/([0-9]{1,10})\\.(?:jpg|jpeg|png|webp)(?:[?#].*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBERED_EPISODE = Pattern.compile(
            "(?iu)(?:\\b\\d{1,3}\\s*сезон\\s*[,.:–— -]*\\s*\\d{1,4}\\s*(?:серия|эпизод)|сезон\\s*\\d{1,3}\\s*[,.:–— -]*\\s*(?:серия|эпизод)\\s*\\d{1,4})");

    static final class Info {
        final Kind kind;
        final String name, description, poster, imdbId, kpId, source, originalTitle;
        final int year;
        final double imdb, kp;
        private String lookupKey;

        Info(Kind kind, String name, String description, String poster, int year, String imdbId,
             String kpId, double imdb, double kp, String source) {
            this(kind, name, description, poster, year, imdbId, kpId, imdb, kp, source, "");
        }

        private Info(Kind kind, String name, String description, String poster, int year, String imdbId,
                     String kpId, double imdb, double kp, String source, String originalTitle) {
            this.kind = kind;
            this.name = name;
            this.description = description;
            this.poster = poster;
            this.year = year;
            this.imdbId = imdbId;
            this.kpId = kpId;
            this.imdb = imdb;
            this.kp = kp;
            this.source = source;
            this.originalTitle = originalTitle;
        }

        Info withKind(Kind value) {
            return new Info(value, name, description, poster, year, imdbId, kpId, imdb, kp, source, originalTitle);
        }

        Info fill(Info fallback) {
            return new Info(kind == Kind.OTHER ? fallback.kind : kind, prefer(name, fallback.name),
                    prefer(description, fallback.description), prefer(poster, fallback.poster), year > 0 ? year : fallback.year,
                    prefer(imdbId, fallback.imdbId), prefer(kpId, fallback.kpId), imdb > 0 ? imdb : fallback.imdb,
                    kp > 0 ? kp : fallback.kp,
                    source.isEmpty() && (description.isEmpty() || poster.isEmpty()) ? fallback.source : source,
                    prefer(originalTitle, fallback.originalTitle));
        }

        Info withIds(String imdbId, String kpId) {
            return new Info(kind, name, description, poster, year, imdbId, kpId, imdb, kp, source, originalTitle);
        }

        Info withPoster(String value) {
            return new Info(kind, name, description, value, year, imdbId, kpId, imdb, kp, source, originalTitle);
        }

        Info withRatings(double imdb, double kp) {
            return new Info(kind, name, description, poster, year, imdbId, kpId, imdb, kp, source, originalTitle);
        }

        Info withOriginalTitle(String value) {
            return value.isEmpty() || normalizedTitle(value).equals(normalizedTitle(name)) ? this
                    : new Info(kind, name, description, poster, year, imdbId, kpId, imdb, kp, source, value);
        }

        String lookupKey() {
            if (lookupKey == null) lookupKey = normalizedTitle(name) + "\n" + year + "\n" + kind + "\n" + imdbId + "\n" + kpId + (originalTitle.isEmpty() ? "" : "\n" + normalizedTitle(originalTitle));
            return lookupKey;
        }
    }

    static final class Entry {
        final Playlist.Entry channel;
        final Guide.Programme programme;
        final Info info, original;

        Entry(Playlist.Entry channel, Guide.Programme programme, Info info) {
            this(channel, programme, info, info);
        }

        private Entry(Playlist.Entry channel, Guide.Programme programme, Info info, Info original) {
            this.channel = channel;
            this.programme = programme;
            this.info = info;
            this.original = original;
        }

        Entry withInfo(Info updated) { return new Entry(channel, programme, updated, original); }

        String rowKey() { return Guide.key(channel) + "\n" + programme.start; }
    }

    private static final Pattern DESCRIPTION_YEAR = Pattern.compile(
            "(?iu)^\\s*(?:год\\s*:\\s*((?:18|19|20)\\d{2})(?=\\s*[|.,;\\n]|\\s*$)|((?:18|19|20)\\d{2})(?:\\s+г\\.(?=\\s|$)|\\.\\s*страна\\s*:))");
    private static final Pattern GUIDE_PLACEHOLDER = Pattern.compile(
            "(?iu)^(?:нет названия|телепрограмма отсутствует|программа передач отсутствует|перерыв(?: в вещании)?|"
                    + "(?:музыка|мультфильмы) non[- ]stop|новинки (?:мирового|российского) кино)[.! ]*$");

    static Info describe(Playlist.Entry channel, Guide.Programme programme) {
        Info info = programme.info;
        if (GUIDE_PLACEHOLDER.matcher(info.name).matches()) return info.withKind(Kind.OTHER);
        String seriesName = seriesTitle(info.name);
        int year = info.year;
        if (year == 0) {
            Matcher declared = DESCRIPTION_YEAR.matcher(info.description);
            if (declared.find()) year = Integer.parseInt(declared.group(1) != null ? declared.group(1) : declared.group(2));
        }
        if (!seriesName.equals(info.name) || year != info.year) {
            info = new Info(seriesName.equals(info.name) ? info.kind : Kind.SERIES, seriesName, info.description,
                    info.poster, year, info.imdbId, info.kpId, info.imdb, info.kp, info.source, info.originalTitle);
        }
        info = EpgSeries.resolve(channel.title, info);
        String base = normalizedTitle(info.name.split("[│┊|]", 2)[0]);
        info = identifyProgramme(channel, info, base);
        if (base.equals("решала") && (normalizedTitle(channel.title).matches("че(?: hd)?")
                || channel.id.equalsIgnoreCase("che")
                || info.description.startsWith("Каждый день тысячи россиян становятся жертвами аферистов"))) {
            return info.withKind(Kind.OTHER);
        }
        if (base.equals("футурама") || base.equals("futurama")) {
            String description = Playlist.searchKey(info.description);
            boolean episode = programme.end - programme.start <= 45 * 60_000L && description.contains("фрай")
                    && (description.contains("3000") || description.contains("бендер"));
            if (info.kind == Kind.SERIES || episode) info = identify(info, Kind.SERIES, 1999, "tt0149460", "79920");
        } else if (info.kind != Kind.SERIES && (base.equals("троя") || base.equals("troy"))) {
            String description = Playlist.searchKey(info.description);
            boolean feature = programme.end - programme.start >= 120 * 60_000L && description.contains("парис")
                    && description.contains("елен") && (description.contains("украл") || description.contains("похитил"));
            if (info.year == 2004 || info.year == 0 && feature) info = identify(info, Kind.FILM, 2004, "tt0332452", "3442");
        }
        if (info.kpId.isEmpty()) info = info.withIds(info.imdbId, posterId(info.poster));
        if (info.kind == Kind.OTHER && programme.end - programme.start >= 20 * 60_000L && !NON_FICTION.matcher(info.name).find()) {
            Kind inferred = category(channel.group, false);
            if (inferred != Kind.OTHER) return info.withKind(inferred);
        }
        return info;
    }

    private static Info identifyProgramme(Playlist.Entry channel, Info info, String title) {
        if (title.equals("ведьмак") && info.kind == Kind.SERIES && (info.year == 2002
                || info.year == 0 && Playlist.searchKey(info.description).startsWith("сказочное средневековье."))) {
            return identify(info, Kind.SERIES, 2002, "tt1070742", "416830").withOriginalTitle("The Hexer");
        }
        if (title.equals("командная игра") && normalizedTitle(channel.title).matches("(?:vf )?доктор хаус(?: (?:hd|fhd|4k))?")
                && (info.kind == Kind.SERIES || info.kind == Kind.OTHER)) {
            return identify(info, Kind.SERIES, 2004, "tt0412142", "178710").withOriginalTitle("House");
        }
        if (info.kind == Kind.SERIES && (title.equals("симпсоны")
                || title.startsWith("симпсоны ") && title.matches("симпсоны [1-9][0-9]?") && normalizedTitle(channel.title).matches("(?:cineman |vf )?симпсоны(?: (?:hd|fhd|4k))?"))
                && info.year == 0) {
            return identify(info, Kind.SERIES, 1989, "tt0096697", "").withOriginalTitle("The Simpsons");
        }
        if (title.equals("сказка на острове") && (info.year == 0 || info.year == 2021)
                && (info.kind == Kind.SERIES || normalizedTitle(channel.title).matches(".*(?:турк|turk) фильм.*"))) {
            return identify(info, Kind.SERIES, 2021, "tt14411808", "").withOriginalTitle("Be My Sunshine");
        }
        return info;
    }

    private static Info identify(Info info, Kind kind, int year, String imdbId, String kpId) {
        if (!info.imdbId.isEmpty() && !info.imdbId.equals(imdbId) || !kpId.isEmpty() && !info.kpId.isEmpty() && !info.kpId.equals(kpId)) return info;
        return new Info(kind, info.name, info.description, info.poster, year, imdbId,
                kpId.isEmpty() ? info.kpId : kpId, info.imdb, info.kp, info.source, info.originalTitle);
    }

    private static String posterId(String poster) {
        Matcher match = POSTER_KP.matcher(poster);
        return match.matches() ? match.group(1) : "";
    }

    private static final Pattern DASHED_EPISODE = Pattern.compile("\\s*[-–—]{1,2}\\s*\\d{1,2}\\s*[-–—_]\\s*\\d{1,3}\\s*$");

    static String seriesTitle(String name) {
        String base = DASHED_EPISODE.matcher(name).replaceFirst("");
        return base.length() >= 3 ? base : name;
    }

    static boolean hasNumberedEpisode(String value) { return EPISODE.matcher(value).find() || NUMBERED_EPISODE.matcher(value).find(); }

    static Comparator<Entry> order(Sort time, Sort source, long now) {
        Comparator<Entry> newest = Comparator.comparingLong((Entry entry) -> entry.programme.start).reversed();
        Comparator<Entry> byTime = time == Sort.LONGEST ? Comparator.comparingLong(entry -> entry.programme.start)
                : time == Sort.ENDING ? Comparator.comparingLong(entry -> entry.programme.end) : newest;
        return Comparator.comparingLong((Entry entry) -> {
                    if (time == Sort.ENDING) return (entry.programme.end - now) / TIME_INTERVAL;
                    long elapsed = (now - entry.programme.start) / TIME_INTERVAL;
                    return time == Sort.LONGEST ? -elapsed : elapsed;
                }).thenComparing(Comparator.comparingDouble((Entry entry) -> source.score(entry.info)).reversed())
                .thenComparing(byTime).thenComparing(newest)
                .thenComparing(entry -> entry.info.name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(entry -> entry.channel.title, String.CASE_INSENSITIVE_ORDER);
    }

    static Info describe(String title, String categories, boolean episodic, String description, String poster,
                         int year, String imdbId, String kpId, double imdb, double kp) {
        Kind kind = category(categories, true);
        boolean suffixEpisode = EPISODE_SUFFIX.matcher(title).find();
        if (LEADING_SERIES.matcher(title).find() || (!NON_FICTION.matcher(categories + " " + title).find()
                && (suffixEpisode || (kind == Kind.OTHER && (hasNumberedEpisode(title) || episodic))))) kind = Kind.SERIES;
        else if (kind == Kind.OTHER && LEADING_FILM.matcher(title).find()) kind = Kind.FILM;
        String name = LEADING_FILM.matcher(LEADING_SERIES.matcher(title).replaceFirst("")).replaceFirst("")
                .replaceFirst("^[\\s.:'\"«—–-]+", "");
        if (kind == Kind.SERIES) {
            name = NUMBERED_EPISODE.split(name.split("[│┊|]", 2)[0], 2)[0];
            name = EPISODE.split(name, 2)[0].replaceFirst("[\\s.,:—–(-]+$", "");
        }
        Matcher yearInTitle = YEAR.matcher(name);
        if (yearInTitle.find()) {
            if (year == 0) year = Integer.parseInt(yearInTitle.group(1));
            name = name.substring(0, yearInTitle.start()).trim();
        }
        name = name.replaceAll("^[\\s'\"«“]+|[\\s'\"»”]+$", "");
        if (kpId.isEmpty()) kpId = posterId(poster);
        String summary = kind == Kind.OTHER && description.length() > 350 ? description.substring(0, 350) : description;
        return new Info(kind, name.isEmpty() ? title : name, summary, poster, year, imdbId, kpId, imdb, kp, "");
    }

    static String normalizedTitle(String name) {
        return Playlist.searchKey(name).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    static String imdbId(String value) {
        Matcher id = IMDB_ID.matcher(value);
        return id.find() ? id.group().toLowerCase(Locale.ROOT) : "";
    }

    static String kpId(String value) {
        Matcher id = KP_ID.matcher(value.trim());
        return id.find() ? id.group(1) : "";
    }

    static int year(String value) {
        if (value.length() < 4 || !value.substring(0, 4).matches("(?:18|19|20)[0-9]{2}")) return 0;
        return Integer.parseInt(value.substring(0, 4));
    }

    static double rating(String value) {
        try {
            String[] parts = value.trim().replace(',', '.').split("/", 2);
            double score = Double.parseDouble(parts[0].trim());
            if (parts.length == 2) score = score * 10 / Double.parseDouble(parts[1].trim());
            return score > 0 && score <= 10 ? score : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static Kind category(String value, boolean excludeOther) {
        if (GENRE_SERIES.matcher(value).find()) return Kind.SERIES;
        if (GENRE_FILM.matcher(value).find() && (!excludeOther || !NON_FICTION.matcher(value).find())) return Kind.FILM;
        return Kind.OTHER;
    }

    private static String prefer(String first, String fallback) { return first.isEmpty() ? fallback : first; }
}
