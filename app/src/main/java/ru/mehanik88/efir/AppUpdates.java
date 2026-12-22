package ru.mehanik88.efir;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeMap;

final class AppUpdates {
    private static final String RELEASE_API = "https://api.github.com/repos/mehanik88/Efir/releases/latest";
    private static final String HISTORY_API = "https://api.github.com/repos/mehanik88/Efir/contents/docs/DEVELOPMENT.md?ref=v";
    private static final String DOWNLOAD_BASE = "https://github.com/mehanik88/Efir/releases/download/";
    private static final long APK_LIMIT = 64L * 1024 * 1024;
    private static final String VERSION = "\\d{1,5}\\.\\d{1,5}\\.\\d{1,5}";

    static final class Release {
        final String version, url, digest, notes;
        final long size;

        Release(String version, String url, String digest, long size, String notes) {
            this.version = version;
            this.url = url;
            this.digest = digest;
            this.size = size;
            this.notes = notes;
        }
    }

    static Release latest(String current) throws IOException {
        return parseRelease(readText(RELEASE_API, "application/vnd.github+json"), current);
    }

    private static String readText(String url, String accept) throws IOException {
        try (Network.Response response = Network.openUpdate(url, 512 * 1024, accept)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int count; (count = response.input.read(buffer)) != -1;) bytes.write(buffer, 0, count);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static String changesSince(String installed, Release release) throws IOException {
        return changesBetween(readText(HISTORY_API + release.version, "application/vnd.github.raw+json"),
                installed, release.version);
    }

    static String changesBetween(String history, String installed, String latest) {
        if (!installed.matches(VERSION) || !latest.matches(VERSION)) return "";
        Map<String, StringBuilder> versions = new TreeMap<>(AppUpdates::compareVersions);
        StringBuilder section = null;
        for (String line : history.split("\\r?\\n")) {
            if (line.startsWith("## ")) {
                String version = line.substring(3).trim().replaceFirst("^Что добавилось к ", "");
                section = version.matches(VERSION) && compareVersions(version, installed) > 0
                        && compareVersions(version, latest) <= 0
                        ? versions.computeIfAbsent(version, key -> new StringBuilder()) : null;
            } else if (section != null) {
                section.append(line).append('\n');
            }
        }
        StringBuilder result = new StringBuilder();
        for (Map.Entry<String, StringBuilder> version : versions.entrySet()) {
            String notes = plainNotes(version.getValue().toString());
            if (notes.isEmpty()) continue;
            if (result.length() > 0) result.append("\n\n");
            result.append(version.getKey()).append('\n').append(notes);
        }
        return result.toString();
    }

    private static String plainNotes(String markdown) {
        return markdown.trim().replaceAll("(?m)^- ", "• ").replace("**", "").replace("`", "");
    }

    static Release parseRelease(String body, String current) throws IOException {
        try {
            JSONObject json = new JSONObject(body);
            String tag = json.optString("tag_name");
            if (json.optBoolean("draft") || json.optBoolean("prerelease") || !tag.matches("v" + VERSION)) return null;
            String version = tag.substring(1);
            if (!current.matches(VERSION) || compareVersions(version, current) <= 0) return null;
            String filename = "Efir-" + version + ".apk";
            String expectedUrl = DOWNLOAD_BASE + tag + "/" + filename;
            JSONArray assets = json.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                if (!filename.equals(asset.optString("name")) || !expectedUrl.equals(asset.optString("browser_download_url"))) continue;
                long size = asset.optLong("size");
                String digest = asset.optString("digest");
                if (size > 0 && size <= APK_LIMIT && digest.matches("sha256:[0-9a-f]{64}")) {
                    return new Release(version, expectedUrl, digest.substring(7), size, plainNotes(json.optString("body")));
                }
            }
            throw new IOException("В выпуске GitHub нет APK с контрольной суммой.");
        } catch (JSONException invalid) {
            throw new IOException("Не удалось прочитать данные выпуска GitHub.", invalid);
        }
    }

    private static int compareVersions(String first, String second) {
        String[] parts = first.split("\\."), installed = second.split("\\.");
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(Integer.parseInt(parts[i]), Integer.parseInt(installed[i]));
            if (order != 0) return order;
        }
        return 0;
    }

    static synchronized File download(Context context, Release release) throws IOException {
        File directory = new File(context.getCacheDir(), "updates");
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("Не удалось подготовить папку обновлений.");
        File destination = new File(directory, "Efir-" + release.version + ".apk");
        if (destination.isFile() && destination.length() == release.size) {
            try {
                verify(context, destination, release);
                return destination;
            } catch (IOException ignored) {
                destination.delete();
            }
        }
        File partial = File.createTempFile("update-", ".apk", directory);
        try {
            try (Network.Response response = Network.openUpdate(release.url, release.size, "application/octet-stream");
                 FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[32768];
                for (int bytes; (bytes = response.input.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Загрузка отменена.");
                    output.write(buffer, 0, bytes);
                }
            }
            verify(context, partial, release);
            if (!partial.renameTo(destination)) throw new IOException("Не удалось сохранить APK.");
            File[] old = directory.listFiles(file -> file.getName().startsWith("Efir-") && file.getName().endsWith(".apk") && !file.equals(destination));
            if (old != null) for (File file : old) file.delete();
            return destination;
        } finally {
            partial.delete();
        }
    }

    static void verify(Context context, File apk, Release release) throws IOException {
        if (apk.length() != release.size) throw new IOException("APK загружен не полностью.");
        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (InputStream input = new DigestInputStream(new FileInputStream(apk), sha256)) {
            byte[] bytes = new byte[32768];
            while (input.read(bytes) != -1) { }
        }
        StringBuilder actual = new StringBuilder(64);
        for (byte value : sha256.digest()) {
            actual.append(Character.forDigit((value & 0xff) >>> 4, 16)).append(Character.forDigit(value & 15, 16));
        }
        if (!release.digest.contentEquals(actual)) throw new IOException("Контрольная сумма APK не совпала.");

        PackageManager manager = context.getPackageManager();
        // Android 9 only verifies archive certificates when GET_SIGNATURES is also requested.
        int archiveFlags = PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
        PackageInfo archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), archiveFlags);
        PackageInfo current;
        try {
            current = manager.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException missing) {
            throw new IOException("Не удалось прочитать установленную версию.", missing);
        }
        if (archive == null || !current.packageName.equals(archive.packageName)
                || !release.version.equals(archive.versionName) || archive.getLongVersionCode() <= current.getLongVersionCode()
                || !sameSigners(current, archive)) {
            throw new IOException("Пакет, версия или подпись APK не совпадают с установленным «Эфиром».");
        }
    }

    private static boolean sameSigners(PackageInfo current, PackageInfo archive) {
        if (current.signingInfo == null || archive.signingInfo == null) return false;
        Signature[] installed = current.signingInfo.getApkContentsSigners();
        Signature[] incoming = archive.signingInfo.getApkContentsSigners();
        return installed != null && incoming != null && installed.length > 0
                && new HashSet<>(Arrays.asList(installed)).equals(new HashSet<>(Arrays.asList(incoming)));
    }

    static Intent installer(Context context, File apk) {
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".updates", apk);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    private AppUpdates() { }
}
