package ru.mehanik88.efir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class TmdbToken {
    private static final Pattern ACCESS_TOKEN = Pattern.compile("[A-Za-z0-9._~-]{60,4096}");
    private static final int MAX_FILE_BYTES = 8192;

    private TmdbToken() { }

    static String parse(String text) {
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String token = text.trim();
        return ACCESS_TOKEN.matcher(token).matches() ? token : "";
    }

    static String fromFile(InputStream input) throws IOException {
        byte[] bytes = new byte[MAX_FILE_BYTES + 1];
        int length = 0;
        while (length < bytes.length) {
            int count = input.read(bytes, length, bytes.length - length);
            if (count < 0) break;
            length += count;
        }
        return length > MAX_FILE_BYTES ? "" : parse(new String(bytes, 0, length, StandardCharsets.UTF_8));
    }
}
