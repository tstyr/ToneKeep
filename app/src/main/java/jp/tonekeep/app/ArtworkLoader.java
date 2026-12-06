package jp.tonekeep.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class ArtworkLoader {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final ThreadPoolExecutor worker = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final LruCache<String, Bitmap> cache = new LruCache<>(16 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private static final LruCache<String, Boolean> noLocalArtwork = new LruCache<>(256);

    static void search(ImageView view, String thumbnail, int size) {
        if (!MediaInfo.isSearchThumbnail(thumbnail)) return;
        Context context = view.getContext().getApplicationContext();
        bind(view, thumbnail + "@" + size, () -> decode(null,
                MetadataHttp.get(context, thumbnail, MAX_BYTES, "image/*"), size), b -> { });
    }

    static void saved(ImageView view, String path, String uri, int size, Consumer<Bitmap> ready) {
        Context context = view.getContext().getApplicationContext();
        bind(view, savedKey(path, uri, size), () -> readSaved(context, path, uri, size), ready);
    }

    static String savedKey(String path, String uri, int size) { return path + "|" + uri + "@" + size; }

    private interface ImageSource { Bitmap read() throws Exception; }
    private static void bind(ImageView view, String key, ImageSource source, Consumer<Bitmap> ready) {
        view.setTag(key);
        Bitmap hit = cache.get(key);
        if (hit != null) {
            view.setImageBitmap(hit);
            ready.accept(hit);
            return;
        }
        WeakReference<ImageView> target = new WeakReference<>(view);
        worker.execute(() -> {
            if (target.get() == null) return;
            try {
                Bitmap bitmap = cache.get(key);
                if (bitmap == null) bitmap = source.read();
                if (bitmap == null) return;
                cache.put(key, bitmap);
                Bitmap decoded = bitmap;
                ImageView image = target.get();
                if (image != null) image.post(() -> {
                    if (key.equals(image.getTag())) {
                        image.setImageBitmap(decoded);
                        ready.accept(decoded);
                    }
                });
            } catch (Exception ignored) {
                // Artwork is optional. Keep the placeholder on a failed lookup or decode.
            }
        });
    }

    static Bitmap readSaved(Context context, String path, String uri, int size) {
        Bitmap bitmap = cache.get(savedKey(path, uri, size));
        if (bitmap != null) return bitmap;
        if (!path.isBlank()) {
            File file = new File(path);
            if (file.isFile() && file.length() <= MAX_BYTES) bitmap = decode(path, null, size);
        }
        if (bitmap != null || uri.isBlank() || noLocalArtwork.get(uri) != null) return bitmap;
        Uri media = Uri.parse(uri);
        if (!"content".equals(media.getScheme())) return null;
        try (MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
            retriever.setDataSource(context, media);
            byte[] image = retriever.getEmbeddedPicture();
            if (image != null && image.length <= MAX_BYTES) bitmap = decode(null, image, size);
            if (bitmap == null) noLocalArtwork.put(uri, true);
            return bitmap;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Bitmap decode(String path, byte[] data, int size) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        readBitmap(path, data, options);
        if (options.outWidth < 1 || options.outHeight < 1
                || options.outWidth > 12000 || options.outHeight > 12000) return null;
        options.inSampleSize = 1;
        while (options.outWidth / (options.inSampleSize * 2) >= size
                || options.outHeight / (options.inSampleSize * 2) >= size) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        return readBitmap(path, data, options);
    }

    private static Bitmap readBitmap(String path, byte[] data, BitmapFactory.Options options) {
        return path == null ? BitmapFactory.decodeByteArray(data, 0, data.length, options)
                : BitmapFactory.decodeFile(path, options);
    }
}
