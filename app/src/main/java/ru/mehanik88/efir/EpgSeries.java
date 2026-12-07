package ru.mehanik88.efir;

import java.util.HashMap;
import java.util.Map;

/** Some themed channels put the episode title in XMLTV and the series synopsis in desc. */
final class EpgSeries {
    private static final Map<String, EpgSeries> CHANNELS = new HashMap<>();
    static {
        add("Доктор Хаус", "команде врачей", "tt0412142", "178710", 2004);
        add("The X-Files", "дане скалли", "tt0106179", "77046", 1993);
        add("Американская история ужасов", "хоррор-антология", "tt1844624", "589167", 2011);
        add("Бесстыжие", "американский ремейк британского сериала", "tt1586680", "571335", 2011);
        add("Два с половиной человека", "особняке на побережье", "tt0369179", "232247", 2003);
        add("Друзья", "рейчел, моника", "tt0108778", "77044", 1994);
        add("Карточный домик", "в шестом сезоне главный политический сериал", "tt1856010", "581937", 2013);
        add("Сверхъестественное", "братьев сэма и дина", "tt0460681", "178707", 2005);
        add("Секс в большом городе", "кэрри брэдшоу", "tt0159206", "77042", 1998);
        add("След", "федеральной экспертной службе", "tt1360087", "411733", 2007);
        add("Тайны следствия", "мария сергеевна швецова", "tt0442730", "94106", 2000);
        add("Теория большого взрыва", "леонард и шелдон", "tt0898266", "306084", 2007);
    }

    private final String title, synopsis, imdb, kp;
    private final int year;

    private EpgSeries(String title, String synopsis, String imdb, String kp, int year) {
        this.title = title;
        this.synopsis = synopsis;
        this.imdb = imdb;
        this.kp = kp;
        this.year = year;
    }

    private static void add(String title, String synopsis, String imdb, String kp, int year) {
        CHANNELS.put(Playlist.searchKey("VF " + title), new EpgSeries(title, synopsis, imdb, kp, year));
    }

    static Airing.Info resolve(String channel, Airing.Info info) {
        if (info.kind != Airing.Kind.SERIES || !channel.regionMatches(true, 0, "VF ", 0, 3)) return info;
        EpgSeries series = CHANNELS.get(Playlist.searchKey(channel).replaceFirst(" (?:fhd|hd|4k)$", ""));
        if (series == null || !Playlist.searchKey(info.description).contains(series.synopsis)
                || !info.imdbId.isEmpty() && !info.imdbId.equals(series.imdb)
                || !info.kpId.isEmpty() && !info.kpId.equals(series.kp)) return info;
        return new Airing.Info(info.kind, series.title, info.description, info.poster, series.year, series.imdb,
                series.kp, info.imdb, info.kp, info.source);
    }
}
