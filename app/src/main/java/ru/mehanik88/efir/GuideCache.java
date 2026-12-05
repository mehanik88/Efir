package ru.mehanik88.efir;

import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class GuideCache {
    private static final int VERSION = 6;
    private static final long HOUR = 3_600_000L;

    static final class Snapshot {
        final Guide guide;
        final long checkedAt;

        Snapshot(Guide guide, long checkedAt) {
            this.guide = guide;
            this.checkedAt = checkedAt;
        }
    }

    private GuideCache() { }

    static Snapshot read(Reader source, long now) throws IOException {
        JsonReader reader = new JsonReader(source);
        Guide guide = new Guide();
        int version = 0;
        long checkedAt = 0;
        boolean hasProgrammes = false;
        reader.beginObject();
        while (reader.hasNext()) {
            switch (reader.nextName()) {
                case "version": version = reader.nextInt(); break;
                case "checked": checkedAt = reader.nextLong(); break;
                case "programmes": readProgrammes(reader, guide, now - HOUR); hasProgrammes = true; break;
                case "channels": readChannels(reader, guide); break;
                default: reader.skipValue();
            }
        }
        reader.endObject();
        if (!hasProgrammes || reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Incomplete guide cache");
        return new Snapshot(guide, version == VERSION ? checkedAt : 0);
    }

    private static void readProgrammes(JsonReader reader, Guide guide, long keepSince) throws IOException {
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            List<Guide.Programme> schedule = new ArrayList<>();
            reader.beginArray();
            while (reader.hasNext()) {
                reader.beginArray();
                long start = reader.nextLong();
                long end = reader.nextLong();
                if (end > keepSince && end > start) {
                    String title = reader.nextString();
                    Airing.Info info = reader.hasNext() && reader.peek() == JsonToken.BEGIN_OBJECT ? readInfo(reader, title) : null;
                    schedule.add(info == null ? new Guide.Programme(start, end, title) : new Guide.Programme(start, end, title, info));
                }
                finishArray(reader);
            }
            reader.endArray();
            if (!schedule.isEmpty()) guide.schedules.put(key, schedule);
        }
        reader.endObject();
    }

    private static Airing.Info readInfo(JsonReader reader, String title) throws IOException {
        Airing.Kind kind = Airing.Kind.OTHER;
        String name = title, description = "", poster = "", imdbId = "", kpId = "", originalTitle = "";
        int year = 0;
        double imdb = 0, kp = 0;
        reader.beginObject();
        while (reader.hasNext()) {
            switch (reader.nextName()) {
                case "kind": kind = Airing.Kind.valueOf(reader.nextString()); break;
                case "name": name = reader.nextString(); break;
                case "description": description = reader.nextString(); break;
                case "poster": poster = reader.nextString(); break;
                case "year": year = reader.nextInt(); break;
                case "imdbId": imdbId = reader.nextString(); break;
                case "kpId": kpId = reader.nextString(); break;
                case "imdb": imdb = reader.nextDouble(); break;
                case "kp": kp = reader.nextDouble(); break;
                case "originalTitle": originalTitle = reader.nextString(); break;
                default: reader.skipValue();
            }
        }
        reader.endObject();
        return new Airing.Info(kind, name, description, poster, year, imdbId, kpId, imdb, kp, "").withOriginalTitle(originalTitle);
    }

    private static void readChannels(JsonReader reader, Guide guide) throws IOException {
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            reader.beginArray();
            String logo = reader.hasNext() ? reader.nextString() : "";
            String description = reader.hasNext() ? reader.nextString() : "";
            guide.channelInfo.put(key, new Guide.ChannelInfo(Playlist.resolve("", logo), description));
            finishArray(reader);
        }
        reader.endObject();
    }

    private static void finishArray(JsonReader reader) throws IOException {
        while (reader.hasNext()) reader.skipValue();
        reader.endArray();
    }

    static void write(Writer destination, Guide guide, long checkedAt, long now, boolean startup) throws IOException {
        JsonWriter writer = new JsonWriter(destination);
        writer.beginObject();
        writer.name("version").value(VERSION);
        writer.name("checked").value(checkedAt);
        writer.name("programmes").beginObject();
        for (Map.Entry<String, List<Guide.Programme>> entry : guide.schedules.entrySet()) {
            writer.name(entry.getKey()).beginArray();
            for (Guide.Programme programme : entry.getValue()) {
                if (programme.end <= now - HOUR || startup && programme.start >= now + 25 * HOUR) continue;
                writer.beginArray().value(programme.start).value(programme.end).value(programme.title);
                writeInfo(writer, programme.info, !startup || programme.start < now + HOUR);
                writer.endArray();
            }
            writer.endArray();
        }
        writer.endObject();
        writer.name("channels").beginObject();
        for (Map.Entry<String, Guide.ChannelInfo> entry : guide.channelInfo.entrySet()) {
            Guide.ChannelInfo info = entry.getValue();
            writer.name(entry.getKey()).beginArray().value(info.logo).value(info.description).endArray();
        }
        writer.endObject();
        writer.endObject();
        writer.flush();
    }

    private static void writeInfo(JsonWriter writer, Airing.Info info, boolean includeDetails) throws IOException {
        boolean details = includeDetails && (!info.description.isEmpty() || !info.poster.isEmpty());
        if (info.kind == Airing.Kind.OTHER && !details && info.year == 0 && info.originalTitle.isEmpty()
                && info.imdbId.isEmpty() && info.kpId.isEmpty() && info.imdb <= 0 && info.kp <= 0) return;
        writer.beginObject();
        writer.name("kind").value(info.kind.name());
        writer.name("name").value(info.name);
        if (includeDetails) {
            writeString(writer, "description", info.description);
            writeString(writer, "poster", info.poster);
        }
        if (info.year > 0) writer.name("year").value(info.year);
        writeString(writer, "originalTitle", info.originalTitle);
        writeString(writer, "imdbId", info.imdbId);
        writeString(writer, "kpId", info.kpId);
        if (info.imdb > 0) writer.name("imdb").value(info.imdb);
        if (info.kp > 0) writer.name("kp").value(info.kp);
        writer.endObject();
    }

    private static void writeString(JsonWriter writer, String key, String value) throws IOException {
        if (!value.isEmpty()) writer.name(key).value(value);
    }
}
