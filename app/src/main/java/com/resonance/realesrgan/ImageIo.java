package com.resonance.realesrgan;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Size;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

final class ImageIo {
    private static final String DIRECTORY = Environment.DIRECTORY_PICTURES + "/RealESRGAN/";
    private static final String FALLBACK_NAME = "图片";
    private static final long MIB = 1024L * 1024L;
    private static final long HARD_PIXEL_BUDGET = 1024L * MIB;
    private static final int MAX_RESULT_EDGE = 32768;
    private static final int MAX_PREVIEW_EDGE = 2048;
    private static final ColorSpace SRGB = ColorSpace.get(ColorSpace.Named.SRGB);

    private ImageIo() {}

    static String displayName(Context c, Uri src) {
        if (c == null || src == null) return FALLBACK_NAME;
        try (Cursor row = c.getContentResolver().query(src,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int column = row.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0 && !row.isNull(column)) {
                    return safeComponent(row.getString(column), 180);
                }
            }
        } catch (RuntimeException ignored) {
            // A missing/provider-private display name is not an input failure.
        }
        return FALLBACK_NAME;
    }

    static Bitmap decode(Context c, Uri src, int targetScale) throws IOException {
        if (targetScale != 2 && targetScale != 4) {
            throw new IOException("只支持 2× 或 4× 放大。");
        }
        return read(c, src, targetScale, 0);
    }

    static Bitmap preview(Context c, Uri src, int maxEdge) throws IOException {
        if (maxEdge < 1) throw new IOException("预览尺寸无效。");
        return read(c, src, 0, Math.min(maxEdge, MAX_PREVIEW_EDGE));
    }

    private static Bitmap read(Context c, Uri src, int scale, int previewEdge) throws IOException {
        if (c == null || src == null) throw new IOException("没有可读取的图片。");
        Bitmap bitmap = null;
        try {
            final long budget = scale == 0 ? 0 : pixelBudget(c);
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), src),
                    (decoder, info, source) -> {
                        Size size = info.getSize();
                        int w = size.getWidth();
                        int h = size.getHeight();
                        if (w < 1 || h < 1) throw new ImageRejected("无法识别图片尺寸。");
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setTargetColorSpace(SRGB);
                        if (scale != 0) {
                            if (info.isAnimated()) {
                                throw new ImageRejected("暂不支持动图，请选静态图片。");
                            }
                            checkSize(w, h, scale, budget);
                            // ImageDecoder has already accounted for EXIF orientation in getSize().
                            // Applying a second matrix would rotate/mirror the decoded pixels twice.
                        } else {
                            int longest = Math.max(w, h);
                            if (longest > previewEdge) {
                                int targetW = Math.max(1, (int) Math.round((double) w * previewEdge / longest));
                                int targetH = Math.max(1, (int) Math.round((double) h * previewEdge / longest));
                                decoder.setTargetSize(targetW, targetH);
                            }
                        }
                    });
            if (bitmap == null) throw new IOException("没有读取到图片像素。");
            if (bitmap.getConfig() == Bitmap.Config.ARGB_8888) {
                Bitmap result = bitmap;
                bitmap = null;
                return result;
            }
            Bitmap converted = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (converted == null) throw new IOException("无法将图片转换为可处理的像素格式。");
            return converted;
        } catch (ImageRejected e) {
            throw new IOException(e.getMessage(), e);
        } catch (SecurityException e) {
            throw new IOException("没有这张图片的读取权限，请重新选择。", e);
        } catch (OutOfMemoryError e) {
            throw new IOException("可用内存不足。可以关闭其他应用，或改用较小的图片。", e);
        } catch (IOException | RuntimeException e) {
            throw new IOException("无法读取这张图片。文件可能已损坏、不在本机，或格式不受支持。", e);
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static void checkSize(int w, int h, int scale, long budget) {
        long outW = (long) w * scale;
        long outH = (long) h * scale;
        if (outW > MAX_RESULT_EDGE || outH > MAX_RESULT_EDGE) {
            throw new ImageRejected("输出尺寸超过上限（" + outW + "×" + outH
                    + "）。请选择 2× 或较小的图片。");
        }
        long inputPixels = (long) w * h;
        // Bitmap pixels may live outside the managed heap. Reserve room for an uncommon
        // RGBA_F16-to-ARGB_8888 decode conversion and for encoder/row overhead, not a 4x
        // full intermediate for 2x mode (the native engine uses bounded tiles).
        long estimatedBytes = inputPixels * 12L + outW * outH * 4L + 24L * MIB;
        if (estimatedBytes > budget) {
            throw new ImageRejected("放大后为 " + outW + "×" + outH + "，超出当前内存预算（预计需约 "
                    + ((estimatedBytes + MIB - 1) / MIB) + " MiB 像素内存，当前可用预算 "
                    + (budget / MIB) + " MiB）。请选择较小倍率或图片；不会自动缩小原图。");
        }
    }

    private static long pixelBudget(Context c) {
        ActivityManager manager = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null) {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            if (info.totalMem > 0 && info.availMem > 0) {
                long reserve = Math.max(info.threshold, Math.min(384L * MIB, info.totalMem / 6L));
                long available = Math.max(0L, info.availMem - reserve);
                // Keep another quarter of the remainder free for native ncnn, Vulkan driver,
                // compressed input and concurrent system activity. This is a guard, not a guarantee.
                return Math.min(HARD_PIXEL_BUDGET, available - available / 4L);
            }
        }
        return Math.min(256L * MIB, Math.max(0L, Runtime.getRuntime().maxMemory() / 2L));
    }

    static Uri save(Context c, Uri src, Bitmap output, int scale, BooleanSupplier cancelled)
            throws IOException {
        checkCancelled(cancelled);
        if (c == null || output == null || output.isRecycled()) {
            throw new IOException("没有可保存的超分结果。");
        }
        if (scale != 2 && scale != 4) throw new IOException("输出倍率无效。");
        boolean alpha = output.hasAlpha();
        String extension = alpha ? ".png" : ".jpg";
        String stem = displayName(c, src);
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        stem = safeComponent(stem, 96);
        // Separate MediaStore row + random suffix: never overwrite a prior output or input.
        String unique = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String name = String.format(Locale.ROOT, "%s_RealESRGAN_%dx_%s%s", stem, scale, unique, extension);
        ContentValues entry = new ContentValues();
        entry.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        entry.put(MediaStore.Images.Media.MIME_TYPE, alpha ? "image/png" : "image/jpeg");
        entry.put(MediaStore.Images.Media.RELATIVE_PATH, DIRECTORY);
        entry.put(MediaStore.Images.Media.IS_PENDING, 1);

        ContentResolver resolver = c.getContentResolver();
        Uri result = null;
        boolean published = false;
        try {
            checkCancelled(cancelled);
            result = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    entry);
            if (result == null) throw new ExportFailed("无法在相册中创建输出文件。");
            OutputStream opened = resolver.openOutputStream(result, "w");
            if (opened == null) throw new ExportFailed("无法打开相册中的输出文件。");
            try (BufferedOutputStream destination = new BufferedOutputStream(opened, 64 * 1024)) {
                OutputStream guarded = new OutputStream() {
                    @Override public void write(int value) throws IOException {
                        checkDuringWrite(cancelled);
                        destination.write(value);
                    }

                    @Override public void write(byte[] buffer, int start, int count) throws IOException {
                        checkDuringWrite(cancelled);
                        destination.write(buffer, start, count);
                    }
                };
                boolean ok = output.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                        alpha ? 100 : 95, guarded);
                checkCancelled(cancelled);
                if (!ok) throw new ExportFailed("系统没有完成图片编码，请检查剩余存储空间后重试。");
                destination.flush();
            }
            checkCancelled(cancelled);
            ContentValues finished = new ContentValues();
            finished.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(result, finished, null, null) != 1) {
                throw new ExportFailed("图片已编码，但无法发布到相册。");
            }
            // Commit point. A cancel arriving after this does not remove the completed result.
            published = true;
            return result;
        } catch (CancellationException e) {
            throw e;
        } catch (ExportFailed e) {
            checkCancelled(cancelled);
            throw e;
        } catch (IOException | RuntimeException e) {
            checkCancelled(cancelled);
            throw new IOException("无法保存到相册。请检查剩余存储空间后重试。", e);
        } catch (OutOfMemoryError e) {
            throw new IOException("编码结果时内存不足。请选择较小倍率或图片。", e);
        } finally {
            if (!published && result != null) {
                try {
                    resolver.delete(result, null, null);
                } catch (RuntimeException ignored) {
                    // If unavailable the unfinished row stays pending (hidden); we do not
                    // accidentally expose it or remove any URI owned by the source provider.
                }
            }
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (isCancelled(cancelled)) throw new CancellationException("已取消。");
    }

    private static void checkDuringWrite(BooleanSupplier cancelled) throws InterruptedIOException {
        if (isCancelled(cancelled)) throw new InterruptedIOException("已取消。");
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean());
    }

    private static String safeComponent(String original, int maxBytes) {
        if (original == null) return FALLBACK_NAME;
        StringBuilder safe = new StringBuilder();
        int bytesUsed = 0;
        for (int i = 0; i < original.length(); ) {
            int cp = original.codePointAt(i);
            i += Character.charCount(cp);
            int kind = Character.getType(cp);
            if (Character.isISOControl(cp) || kind == Character.FORMAT || kind == Character.SURROGATE
                    || "/\\:*?\"<>|".indexOf(cp) >= 0) {
                cp = '_';
            }
            int length = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytesUsed + length > maxBytes) break;
            safe.appendCodePoint(cp);
            bytesUsed += length;
        }
        int start = 0;
        int end = safe.length();
        while (start < end && (safe.charAt(start) == '.' || Character.isWhitespace(safe.charAt(start)))) start++;
        while (end > start && (safe.charAt(end - 1) == '.' || Character.isWhitespace(safe.charAt(end - 1)))) end--;
        return start < end ? safe.substring(start, end) : FALLBACK_NAME;
    }

    private static final class ImageRejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ImageRejected(String message) { super(message); }
    }

    private static final class ExportFailed extends IOException {
        private static final long serialVersionUID = 1L;
        ExportFailed(String message) { super(message); }
    }
}
