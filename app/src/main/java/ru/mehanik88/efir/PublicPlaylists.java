package ru.mehanik88.efir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

final class PublicPlaylists {
    private static final String IPTV_ORG = "https://iptv-org.github.io/iptv/";
    private static final int CATALOG_LIMIT = 4 * 1024 * 1024;
    private static final int MANIFEST_LIMIT = 192 * 1024;
    private static final int SAMPLE_SIZE = 6;
    private static final int STREAM_TIMEOUT = 2500;

    static final Source[] SOURCES = {
            new Source("Россия · IPTV-org", IPTV_ORG + "countries/ru.m3u"),
            new Source("Русскоязычные каналы · IPTV-org", IPTV_ORG + "languages/rus.m3u"),
            new Source("Мировые новости · IPTV-org", IPTV_ORG + "categories/news.m3u"),
            new Source("Международное ТВ · Free-TV", "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8"),
            new Source("Российское ТВ · CATIOR", "https://raw.githubusercontent.com/CATIOR/IPTV-RU-merged/main/merged_jellyfin.m3u"),
            new Source("Российское ТВ · AvedEd", "https://raw.githubusercontent.com/AvedEd/russia-iptv/main/output/russia-best.m3u"),
            new Source("Русскоязычные каналы · IPTVru", "https://raw.githubusercontent.com/iptvru/iptv/main/ru(ver48.0).m3u"),
            new Source("ВГТРК", "https://raw.githubusercontent.com/nodir789/IPTV-VGTRK/main/63.m3u"),
            new Source("Plex US", "https://raw.githubusercontent.com/BuddyChewChew/app-m3u-generator/main/playlists/plex_us.m3u"),
            new Source("Россия · dearbulut", "https://dearbulut.github.io/iptv/playlists/country/ru.m3u")
    };

    static final class Source {
        final String name, url;

        Source(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    static final class Checked {
        final Source source;
        final byte[] original;
        final String base;
        final int channels, tested, available;

        Checked(Source source, byte[] original, String base, int channels, int tested, int available) {
            this.source = source;
            this.original = original;
            this.base = base;
            this.channels = channels;
            this.tested = tested;
            this.available = available;
        }
    }

    static Source find(String url) {
        for (Source source : SOURCES) if (source.url.equals(url)) return source;
        return null;
    }

    static Checked check(Source source) throws IOException {
        byte[] bytes;
        String base;
        try (Network.Response response = Network.open(source.url, CATALOG_LIMIT, 7000, "*/*")) {
            base = response.url;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            for (int size; (size = response.input.read(chunk)) != -1;) buffer.write(chunk, 0, size);
            bytes = buffer.toByteArray();
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
            String first = reader.readLine();
            if (first == null || !first.replace("\uFEFF", "").trim().startsWith("#EXTM3U")) {
                throw new IOException("Сервер не вернул плейлист M3U.");
            }
        }
        Playlist playlist = Playlist.read(new ByteArrayInputStream(bytes), base);
        if (playlist.channels.isEmpty()) throw new IOException("В открытом плейлисте нет телеканалов.");
        List<Callable<Boolean>> probes = sample(playlist.channels);
        return new Checked(source, bytes, base, playlist.channels.size(), probes.size(), countAvailable(probes));
    }

    private static List<Callable<Boolean>> sample(List<Playlist.Entry> channels) {
        List<Callable<Boolean>> probes = new ArrayList<>();
        Set<String> hosts = new HashSet<>();
        int count = channels.size();
        for (int step = 0; step < Math.min(count, SAMPLE_SIZE); step++) {
            int from = step * count / SAMPLE_SIZE;
            int to = Math.max(from + 1, (step + 1) * count / SAMPLE_SIZE);
            // Small playlists still need one probe per entry.
            if (count < SAMPLE_SIZE) { from = step; to = step + 1; }
            for (int i = from; i < to; i++) {
                Playlist.Entry channel = channels.get(i);
                URI url = URI.create(channel.url);
                if (url.getHost() == null || !hosts.add(url.getHost().toLowerCase(Locale.ROOT))) continue;
                probes.add(() -> {
                    if (probe(channel, channel.url, 0, false)) return true;
                    return !channel.lowerQuality.isEmpty()
                            && probe(channel.lowerQuality.get(0), channel.lowerQuality.get(0).url, 0, false);
                });
                break;
            }
        }
        return probes;
    }

    private static int countAvailable(List<Callable<Boolean>> probes) throws IOException {
        if (probes.isEmpty()) return 0;
        ExecutorService workers = Executors.newFixedThreadPool(probes.size());
        try {
            int available = 0;
            for (Future<Boolean> result : workers.invokeAll(probes, 10, TimeUnit.SECONDS)) {
                if (result.isCancelled()) continue;
                try {
                    if (result.get()) available++;
                } catch (ExecutionException ignored) { }
            }
            return available;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Проверка прервана.", stopped);
        } finally {
            workers.shutdownNow();
        }
    }

    static boolean probe(Playlist.Entry channel, String address, int depth, boolean segment) {
        if (depth > 3 || Thread.currentThread().isInterrupted()) return false;
        String next = "";
        boolean mediaSegment = false;
        try (Network.Response response = Network.openMediaProbe(address, MANIFEST_LIMIT, STREAM_TIMEOUT,
                channel.userAgent, channel.referer)) {
            InputStream data = response.input;
            byte[] prefix = new byte[12];
            int length = 0;
            while (length < prefix.length) {
                int read = data.read(prefix, length, prefix.length - length);
                if (read < 0) break;
                length += read;
            }
            if (length == 0) return false;
            String head = new String(prefix, 0, length, StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
            if (!head.startsWith("#EXTM3U")) {
                if (head.startsWith("<") || head.startsWith("{") || head.startsWith("[")) return false;
                String type = response.contentType == null ? "" : response.contentType.toLowerCase(Locale.ROOT);
                boolean recognizable = length >= 8 && ((prefix[0] & 0xff) == 0x47
                        || new String(prefix, 4, 4, StandardCharsets.US_ASCII).matches("ftyp|styp|moof")
                        || head.startsWith("FLV") || head.startsWith("ID3"));
                return recognizable || type.startsWith("video/") || type.startsWith("audio/")
                        || segment && type.startsWith("application/octet-stream") && length == prefix.length;
            }
            // Rejoin the prefix so tags split across the initial read remain intact.
            try (BufferedReader manifest = new BufferedReader(new InputStreamReader(
                    new java.io.SequenceInputStream(new ByteArrayInputStream(prefix, 0, length), data), StandardCharsets.UTF_8))) {
                int kind = 0;
                boolean hls = false;
                for (String line; (line = manifest.readLine()) != null;) {
                    if (Thread.currentThread().isInterrupted()) return false;
                    line = line.trim();
                    if (line.startsWith("#EXT-X-STREAM-INF:")) kind = 1;
                    else if (line.startsWith("#EXT-X-TARGETDURATION:")) hls = true;
                    else if (hls && line.startsWith("#EXTINF:")) kind = 2;
                    else if (!line.isEmpty() && !line.startsWith("#") && kind != 0) {
                        next = Playlist.resolve(response.url, line);
                        mediaSegment = kind == 2;
                        if (!mediaSegment) break;
                        kind = 0;
                    }
                }
            }
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            return false;
        }
        return !next.isEmpty() && probe(channel, next, depth + 1, mediaSegment);
    }

    private PublicPlaylists() { }
}
