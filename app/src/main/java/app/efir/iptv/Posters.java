package app.efir.iptv;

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
    private static final long DISK_LIMIT = 36L * 1024 * 1024;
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
        final Runnable unavailable;

        Target(ImageView view, Runnable unavailable) {
            this.view = new WeakReference<>(view);
            this.unavailable = unavailable;
        }
    }

    Posters(Context context) { cache = new File(context.getCacheDir(), "covers"); }

    void load(String url, ImageView view) { load(url, view, null); }

    void load(String url, ImageView view, Runnable unavailable) {
        if (!url.equals(view.getTag())) {
            view.setTag(url);
            view.setImageDrawable(null);
        } else if (view.getDrawable() != null) return;
        if (url.isEmpty()) return;
        Bitmap previous = images.get(url);
        if (previous != null) {
            display(view, previous);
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
            waiting.add(new Target(view, unavailable));
            return;
        }
        waiting = new ArrayList<>();
        waiting.add(new Target(view, unavailable));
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
                    if (image != null) display(picture, image);
                    else if (target.unavailable != null) target.unavailable.run();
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
            if (image != null) save(destination, data);
            return image;
        } catch (IOException ignored) {
            return null;
        }
    }

    private synchronized void save(File destination, byte[] data) {
        cache.mkdirs();
        AtomicFile file = new AtomicFile(destination);
        FileOutputStream output = null;
        try {
            output = file.startWrite();
            output.write(data);
            file.finishWrite(output);
        } catch (IOException ignored) {
            if (output != null) file.failWrite(output);
        }
        File[] entries = cache.listFiles((folder, name) -> name.endsWith(".img"));
        if (entries == null) return;
        long used = 0;
        for (File entry : entries) used += entry.length();
        if (used <= DISK_LIMIT && entries.length <= 640) return;
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < entries.length && (used > DISK_LIMIT || entries.length - i > 512); i++) {
            long length = entries[i].length();
            if (entries[i].delete()) used -= length;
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

    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth < 1 || options.outHeight < 1) return null;
        options.inSampleSize = 1;
        while (options.outWidth / options.inSampleSize > 640 || options.outHeight / options.inSampleSize > 640) {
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
