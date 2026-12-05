package ru.mehanik88.efir;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.AtomicFile;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class Diagnostics {
    static final String DOWNLOAD_NAME = "Efir-diagnostics.txt";
    private static final int LIMIT = 1600;
    private static final ArrayDeque<String> pending = new ArrayDeque<>();
    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private static boolean scheduled;
    private static boolean downloadScheduled;

    private Diagnostics() { }

    // Callers supply event types, counters, durations and exception classes only.
    static synchronized void log(Context context, String event, String details) {
        append(pending, Instant.now() + " " + event + " " + details);
        if (scheduled) return;
        scheduled = true;
        Context app = context.getApplicationContext();
        worker.schedule(() -> {
            synchronized (Diagnostics.class) { scheduled = false; }
            try {
                flush(privateFile(app));
                if (!downloadScheduled) {
                    downloadScheduled = true;
                    worker.schedule(() -> {
                        downloadScheduled = false;
                        try { copyToDownloads(app); }
                        catch (IOException | SecurityException ignored) { }
                    }, 3, TimeUnit.SECONDS);
                }
            } catch (IOException ignored) { }
        }, 500, TimeUnit.MILLISECONDS);
    }

    static void exportToDownloads(Context context, Consumer<Boolean> complete) {
        Context app = context.getApplicationContext();
        worker.execute(() -> {
            try {
                flush(privateFile(app));
                copyToDownloads(app);
                complete.accept(true);
            } catch (IOException | SecurityException ignored) {
                complete.accept(false);
            }
        });
    }

    private static AtomicFile privateFile(Context app) {
        return new AtomicFile(new File(app.getFilesDir(), "efir-diagnostics.txt"));
    }

    private static void copyToDownloads(Context app) throws IOException {
        byte[] report = privateFile(app).readFully();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!downloads.isDirectory() && !downloads.mkdirs()) throw new IOException("Downloads unavailable");
            AtomicFile destination = new AtomicFile(new File(downloads, DOWNLOAD_NAME));
            FileOutputStream stream = destination.startWrite();
            try {
                stream.write(report);
                destination.finishWrite(stream);
            } catch (IOException error) {
                destination.failWrite(stream);
                throw error;
            }
            return;
        }
        SharedPreferences preferences = app.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
        ContentResolver resolver = app.getContentResolver();
        String previous = preferences.getString("download", "");
        if (!previous.isEmpty()) {
            try {
                writeReport(resolver, Uri.parse(previous), report);
                return;
            } catch (FileNotFoundException | SecurityException ignored) {
                preferences.edit().remove("download").apply();
            }
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, DOWNLOAD_NAME);
        values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (destination == null) throw new IOException("Cannot create report");
        try {
            writeReport(resolver, destination, report);
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) == 0) throw new IOException("Cannot publish report");
            preferences.edit().putString("download", destination.toString()).apply();
        } catch (IOException | SecurityException error) {
            resolver.delete(destination, null, null);
            throw error;
        }
    }

    private static void writeReport(ContentResolver resolver, Uri destination, byte[] report) throws IOException {
        try (OutputStream output = resolver.openOutputStream(destination, "wt")) {
            if (output == null) throw new IOException("Cannot open report");
            output.write(report);
        }
    }

    private static void flush(AtomicFile file) throws IOException {
        ArrayDeque<String> lines = new ArrayDeque<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.openRead(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) append(lines, line);
        } catch (java.io.FileNotFoundException ignored) { }
        synchronized (Diagnostics.class) {
            if (pending.isEmpty()) return;
            FileOutputStream output = file.startWrite();
            try {
                pending.forEach(line -> append(lines, line));
                output.write((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
                file.finishWrite(output);
                pending.clear();
            } catch (IOException error) {
                file.failWrite(output);
                throw error;
            }
        }
    }

    private static void append(ArrayDeque<String> lines, String line) {
        if (lines.size() >= LIMIT) lines.removeFirst();
        lines.addLast(line);
    }

    static String elapsed(long started) { return " ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }
}
