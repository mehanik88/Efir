package ru.mehanik88.efir;

import android.content.Context;
import android.net.Uri;
import android.util.AtomicFile;

import java.io.BufferedReader;
import java.io.File;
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
    private static final int LIMIT = 1600;
    private static final ArrayDeque<String> pending = new ArrayDeque<>();
    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private static boolean scheduled;

    private Diagnostics() { }

    // Callers supply event types, counters, durations and exception classes only.
    static synchronized void log(Context context, String event, String details) {
        append(pending, Instant.now() + " " + event + " " + details);
        if (scheduled) return;
        scheduled = true;
        File destination = new File(context.getFilesDir(), "efir-diagnostics.txt");
        worker.schedule(() -> {
            synchronized (Diagnostics.class) { scheduled = false; }
            try { flush(new AtomicFile(destination)); }
            catch (IOException ignored) { }
        }, 500, TimeUnit.MILLISECONDS);
    }

    static void export(Context context, Uri uri, Consumer<Boolean> complete) {
        Context app = context.getApplicationContext();
        log(app, "export", "format=txt");
        worker.execute(() -> {
            AtomicFile file = new AtomicFile(new File(app.getFilesDir(), "efir-diagnostics.txt"));
            try {
                flush(file);
                try (OutputStream output = app.getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new IOException("No export stream");
                    output.write(file.readFully());
                }
                complete.accept(true);
            } catch (IOException | SecurityException ignored) {
                complete.accept(false);
            }
        });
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
