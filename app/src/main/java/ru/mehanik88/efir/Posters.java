package ru.mehanik88.efir;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class Posters {
    private static final int IMAGE_LIMIT = 6 * 1024 * 1024;
    private static final Object DISK_LOCK = new Object();
    private final boolean logos;
    private final long diskLimit;
    private final int fileLimit, imageSize;
    private final ExecutorService worker = Executors.newFixedThreadPool(5);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File cache;
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap image) { return image.getAllocationByteCount(); }
    };
    private final Map<String, List<Target>> pending = new HashMap<>();
    private final LruCache<String, Long> failed = new LruCache<>(512);

    private static final class Target {
        final WeakReference<ImageView> view;
        final Runnable unavailable, ready;

        Target(ImageView view, Runnable unavailable, Runnable ready) {
            this.view = new WeakReference<>(view);
            this.unavailable = unavailable;
            this.ready = ready;
        }
    }

    Posters(Context context) { this(context, false); }

    static Posters channelLogos(Context context) { return new Posters(context, true); }

    private Posters(Context context, boolean logos) {
        this.logos = logos;
        cache = new File(context.getCacheDir(), logos ? "channel-logos" : "covers");
        diskLimit = (logos ? 48L : 36L) * 1024 * 1024;
        fileLimit = logos ? 4096 : 640;
        imageSize = logos ? 160 : 640;
    }

    void load(String url, ImageView view) { load(url, view, null); }

    void load(String url, ImageView view, Runnable unavailable) { load(url, view, unavailable, null); }

    void load(String url, ImageView view, Runnable unavailable, Runnable ready) {
        if (!url.equals(view.getTag())) {
            view.setTag(url);
            view.setImageDrawable(null);
        } else if (view.getDrawable() != null) {
            if (ready != null) ready.run();
            return;
        }
        if (url.isEmpty()) return;
        Bitmap previous = images.get(url);
        if (previous != null) {
            display(view, previous);
            if (ready != null) ready.run();
            return;
        }
        Long retryAt = failed.get(url);
        if (retryAt != null && retryAt > System.currentTimeMillis()) {
            if (unavailable != null) main.post(() -> {
                if (url.equals(view.getTag())) unavailable.run();
            });
            return;
        }
        List<Target> waiting = pending.get(url);
        if (waiting != null) {
            for (Target target : waiting) if (target.view.get() == view) return;
            waiting.add(new Target(view, unavailable, ready));
            return;
        }
        waiting = new ArrayList<>();
        waiting.add(new Target(view, unavailable, ready));
        pending.put(url, waiting);
        worker.execute(() -> {
            Bitmap image = loadImage(url);
            main.post(() -> {
                List<Target> targets = pending.remove(url);
                if (targets == null) return;
                if (image == null) failed.put(url, System.currentTimeMillis() + 120_000L);
                else images.put(url, image);
                for (Target target : targets) {
                    ImageView picture = target.view.get();
                    if (picture == null || !url.equals(picture.getTag())) continue;
                    if (image != null) {
                        display(picture, image);
                        if (target.ready != null) target.ready.run();
                    } else if (target.unavailable != null) target.unavailable.run();
                }
            });
        });
    }

    private static void display(ImageView view, Bitmap bitmap) {
        view.setImageBitmap(bitmap);
        view.setVisibility(View.VISIBLE);
    }

    private Bitmap loadImage(String url) {
        File destination = new File(cache, FilmCatalog.digest(url) + ".img");
        if (destination.isFile()) {
            try (FileInputStream input = new FileInputStream(destination)) {
                Bitmap cached = decode(read(input));
                if (cached != null) {
                    destination.setLastModified(System.currentTimeMillis());
                    return cached;
                }
            } catch (IOException ignored) { }
        }
        try (Network.Response response = Network.open(url, IMAGE_LIMIT, 3500, "image/*")) {
            byte[] data = read(response.input);
            Bitmap image = decode(data);
            if (image != null) save(destination, data, image);
            return image;
        } catch (IOException ignored) {
            return null;
        }
    }

    private void save(File destination, byte[] data, Bitmap image) {
        synchronized (DISK_LOCK) {
            cache.mkdirs();
            AtomicFile file = new AtomicFile(destination);
            FileOutputStream output = null;
            try {
                output = file.startWrite();
                // Store small, decoded logos so source images never crowd out the channel catalogue.
                if (logos) {
                    if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw new IOException("Logo encoding failed");
                } else output.write(data);
                file.finishWrite(output);
            } catch (IOException ignored) {
                if (output != null) file.failWrite(output);
            }
            prune();
        }
    }

    private void prune() {
        File[] entries = cache.listFiles((folder, name) -> name.endsWith(".img"));
        if (entries == null) return;
        long used = 0;
        for (File entry : entries) used += entry.length();
        if (used <= diskLimit && entries.length <= fileLimit) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        int remaining = entries.length;
        for (File entry : entries) {
            if (used <= diskLimit && remaining <= fileLimit * 4 / 5) break;
            long length = entry.length();
            if (entry.delete()) {
                used -= length;
                remaining--;
            }
        }
    }

    private static byte[] read(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (bytes.size() + count > IMAGE_LIMIT) throw new IOException("Image exceeds limit");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    private Bitmap decode(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth < 1 || options.outHeight < 1) return null;
        options.inSampleSize = 1;
        while (options.outWidth / options.inSampleSize > imageSize || options.outHeight / options.inSampleSize > imageSize) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    void close() {
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        pending.clear();
        images.evictAll();
    }
}
