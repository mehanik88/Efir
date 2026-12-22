package ru.mehanik88.efir;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

final class Network {
    static final String AGENT = "EfirIPTV/1.2 (Android application)";

    static final class HttpError extends IOException {
        final int status;
        final long retryAfter;

        HttpError(int status, String retryAfter) {
            super("Источник вернул HTTP " + status + ".");
            this.status = status;
            this.retryAfter = retryDelay(retryAfter);
        }
    }

    private static long retryDelay(String value) {
        if (value == null) return 0;
        try {
            return TimeUnit.SECONDS.toMillis(Math.max(0, Long.parseLong(value.trim())));
        } catch (NumberFormatException ignored) {
            try {
                long time = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return Math.max(0, time - System.currentTimeMillis());
            } catch (DateTimeParseException ignoredDate) {
                return 0;
            }
        }
    }

    static final class Response implements AutoCloseable {
        private final HttpURLConnection connection;
        final InputStream input;
        final String url;
        final String contentType;

        Response(HttpURLConnection connection, InputStream input) {
            this.connection = connection;
            this.input = input;
            this.url = connection.getURL().toExternalForm();
            this.contentType = connection.getContentType();
        }

        @Override public void close() throws IOException {
            try { input.close(); } finally { connection.disconnect(); }
        }
    }

    static Response open(String address, long limit, int timeout, String accept) throws IOException {
        return open(address, limit, timeout, accept, AGENT);
    }

    static Response open(String address, long limit, int timeout, String accept, String agent) throws IOException {
        return open(address, limit, timeout, accept, agent, "");
    }

    static Response open(String address, long limit, int timeout, String accept, String agent, String bearer) throws IOException {
        return open(address, limit, timeout, accept, agent, bearer, "", false, null);
    }

    static Response openMediaProbe(String address, long limit, int timeout, String agent, String referer) throws IOException {
        return open(address, limit, timeout, "*/*", agent.isEmpty() ? AGENT : agent, "", referer, false, null);
    }

    interface ConnectionObserver {
        void opened(HttpURLConnection connection) throws IOException;
    }

    static Response openUpdate(String address, long limit, String accept) throws IOException {
        return openUpdate(address, limit, accept, null);
    }

    static Response openUpdate(String address, long limit, String accept, ConnectionObserver observer) throws IOException {
        return open(address, limit, 12_000, accept, AGENT, "", "", true, observer);
    }

    private static Response open(String address, long limit, int timeout, String accept, String agent, String bearer,
                                 String referer, boolean githubUpdate, ConnectionObserver observer) throws IOException {
        for (int redirects = 0; redirects < 6; redirects++) {
            URL url = new URL(address);
            if (githubUpdate && (!url.getProtocol().equals("https") || !java.util.Arrays.asList("github.com", "api.github.com",
                    "release-assets.githubusercontent.com", "objects.githubusercontent.com").contains(url.getHost())
                    || (url.getPort() != -1 && url.getPort() != 443))) {
                throw new IOException("Недопустимый адрес обновления.");
            }
            if (!bearer.isEmpty() && (!"https".equals(url.getProtocol())
                    || !"api.themoviedb.org".equalsIgnoreCase(url.getHost()) || url.getPort() != -1 && url.getPort() != 443)) {
                throw new IOException("Unexpected metadata API address");
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            connection.setRequestProperty("User-Agent", agent);
            connection.setRequestProperty("Accept", accept);
            if (githubUpdate && url.getHost().equals("api.github.com")) {
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            }
            if (!bearer.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + bearer);
            if (!referer.isEmpty()) connection.setRequestProperty("Referer", referer);
            boolean success = false;
            try {
                if (observer != null) observer.opened(connection);
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String next = Playlist.resolve(address, connection.getHeaderField("Location"));
                    if (next.isEmpty()) throw new IOException("Некорректный адрес перенаправления.");
                    address = next;
                    continue;
                }
                if (status < 200 || status >= 300) throw new HttpError(status, connection.getHeaderField("Retry-After"));
                InputStream stream = decoded(connection.getInputStream(), limit);
                success = true;
                return new Response(connection, stream);
            } finally {
                if (!success) connection.disconnect();
            }
        }
        throw new IOException("Слишком много перенаправлений.");
    }

    static InputStream decoded(InputStream source, long limit) throws IOException {
        BufferedInputStream stream = new BufferedInputStream(source);
        try {
            stream.mark(2);
            int first = stream.read(), second = stream.read();
            stream.reset();
            return new FilterInputStream(first == 0x1f && second == 0x8b ? new GZIPInputStream(stream) : stream) {
                private long remaining = limit;

                @Override public int read() throws IOException {
                    int byteRead = in.read();
                    if (byteRead >= 0 && --remaining < 0) throw new IOException("Источник превышает допустимый размер.");
                    return byteRead;
                }

                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    int count = in.read(bytes, offset, (int) Math.min(length, remaining + 1));
                    if (count > 0 && (remaining -= count) < 0) throw new IOException("Источник превышает допустимый размер.");
                    return count;
                }
            };
        } catch (IOException e) {
            stream.close();
            throw e;
        }
    }
}
