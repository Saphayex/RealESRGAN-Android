package com.resonance.realesrgan;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Retains batch state across Activity recreation, without retaining any images. */
final class BatchRunner {
    private static final long PROGRESS_INTERVAL_MS = 90L;
    private static final String QUEUED = "排队中";
    private static final String READING = "读取中";
    private static final String PROCESSING = "超分中";
    private static final String SAVING = "保存中";
    private static final String SUCCESS = "已完成";
    private static final String FAILED = "失败";
    private static final String CANCELLED = "已取消";

    private static BatchRunner singleton;

    static synchronized BatchRunner get(Context context) {
        if (singleton == null) singleton = new BatchRunner(context.getApplicationContext());
        return singleton;
    }

    static final class Item {
        final Uri input;
        final Uri output;
        final String name;
        final String status;
        final String detail;
        final int done;
        final int total;

        Item(Uri input, Uri output, String name, String status, String detail, int done, int total) {
            this.input = input;
            this.output = output;
            this.name = name;
            this.status = status;
            this.detail = detail;
            this.done = done;
            this.total = total;
        }
    }

    private static final class Run {
        final boolean anime;
        final int scale;
        final boolean preferVulkan;
        final List<Uri> sources;
        final AtomicBoolean cancelled = new AtomicBoolean();

        Run(List<Uri> sources, boolean anime, int scale, boolean preferVulkan) {
            this.sources = sources;
            this.anime = anime;
            this.scale = scale;
            this.preferVulkan = preferVulkan;
        }
    }

    /** Only the worker accesses this object and its JNI handle. */
    private final class Session implements AutoCloseable {
        final Run run;
        long handle;
        String actual = "未报告后端";
        boolean fellBack;

        Session(Run run) { this.run = run; }

        void ensureOpen() {
            if (handle != 0) return;
            if (!run.preferVulkan || fellBack) {
                open(false);
                return;
            }
            try {
                open(true);
                // Native may already have selected CPU if Vulkan is unavailable.
                fellBack = isCpu(actual);
            } catch (RuntimeException | OutOfMemoryError failure) {
                if (isCancellation(failure)) throw new CancellationException();
                switchToCpu();
            }
        }

        void open(boolean preferVulkan) {
            checkCancelled(run);
            final String param;
            final String weights;
            final int graphScale;
            if (run.anime) {
                param = "models/realesr-animevideov3-x" + run.scale + ".param";
                weights = "models/realesr-animevideov3-x4.bin";
                graphScale = run.scale;
            } else {
                param = "models/realesrgan-x4plus.param";
                weights = "models/realesrgan-x4plus.bin";
                graphScale = 4;
            }
            long opened = NativeBridge.open(context.getAssets(), param, weights, graphScale,
                    run.scale, preferVulkan);
            if (opened == 0) throw new IllegalStateException("模型未初始化");
            handle = opened;
            try {
                String found = NativeBridge.backend(handle);
                actual = found == null || found.isEmpty() ? "未报告后端" : found;
            } catch (RuntimeException | LinkageError | OutOfMemoryError failure) {
                close();
                throw failure;
            }
        }

        boolean canRetryCpu() { return run.preferVulkan && !fellBack && !isCpu(actual); }

        void switchToCpu() {
            close();
            checkCancelled(run);
            fellBack = true;
            open(false);
        }

        String description() {
            return fellBack && isCpu(actual) ? actual + "（自动回退）" : actual;
        }

        @Override public void close() {
            long previous = handle;
            handle = 0;
            if (previous != 0) NativeBridge.close(previous);
        }

        void discard() {
            try {
                close();
            } catch (RuntimeException | LinkageError ignored) {
                // The handle was detached; never reuse it after a native error.
            }
        }
    }

    private final Context context;
    private final Object lock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "realesrgan-batch"));
    private final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
    private final AtomicBoolean notificationEnqueued = new AtomicBoolean();
    private volatile Runnable singleListener;
    private final ArrayList<Item> items = new ArrayList<>();
    private Run active;

    private BatchRunner(Context applicationContext) { context = applicationContext; }

    void addListener(Runnable listener) {
        if (listener != null) listeners.add(listener);
    }

    void removeListener(Runnable listener) {
        if (listener != null) listeners.remove(listener);
    }

    void setListener(Runnable listener) { singleListener = listener; }

    List<Item> snapshot() {
        synchronized (lock) { return new ArrayList<>(items); }
    }

    boolean isRunning() {
        synchronized (lock) { return active != null; }
    }

    void start(List<Uri> images, boolean anime, int scale, boolean preferVulkan) {
        if (scale != 2 && scale != 4) throw new IllegalArgumentException("倍率仅支持 2× 或 4×");
        ArrayList<Uri> unique = new ArrayList<>(new LinkedHashSet<>(images));
        unique.remove(null);
        if (unique.isEmpty()) return;
        Run run = new Run(unique, anime, scale, preferVulkan);
        synchronized (lock) {
            if (active != null) return;
            active = run;
            items.clear();
            for (int i = 0; i < unique.size(); i++) {
                items.add(new Item(unique.get(i), null, "图片 " + (i + 1), QUEUED, "等待处理", 0, 0));
            }
        }
        notifyListeners();
        worker.execute(() -> execute(run));
    }

    void cancel() {
        synchronized (lock) {
            if (active == null || !active.cancelled.compareAndSet(false, true)) return;
            for (int i = 0; i < items.size(); i++) {
                Item item = items.get(i);
                if (QUEUED.equals(item.status)) {
                    items.set(i, new Item(item.input, null, item.name, CANCELLED, "未处理", 0, 0));
                } else if (!isTerminal(item.status)) {
                    items.set(i, new Item(item.input, null, item.name, item.status,
                            "正在取消，请等待当前步骤结束", item.done, item.total));
                }
            }
        }
        notifyListeners();
    }

    private void execute(Run run) {
        Session session = new Session(run);
        try {
            for (int i = 0; i < run.sources.size() && !run.cancelled.get(); i++) {
                processItem(run, session, i);
            }
        } finally {
            session.discard();
            synchronized (lock) {
                if (active == run) {
                    for (int i = 0; i < items.size(); i++) {
                        Item item = items.get(i);
                        if (!isTerminal(item.status)) {
                            boolean cancelled = run.cancelled.get();
                            items.set(i, new Item(item.input, null, item.name,
                                    cancelled ? CANCELLED : FAILED,
                                    cancelled ? "未处理" : "任务意外结束，未保存", 0, 0));
                        }
                    }
                    active = null;
                }
            }
            notifyListeners();
        }
    }

    private void processItem(Run run, Session session, int index) {
        final Uri source = run.sources.get(index);
        String name = "图片 " + (index + 1);
        String stage = READING;
        Bitmap input = null;
        Bitmap output = null;
        try {
            checkCancelled(run);
            name = safeName(ImageIo.displayName(context, source), name);
            update(run, index, name, stage, "正在读取原图", 0, 0, null);
            input = ImageIo.decode(context, source, run.scale);
            checkCancelled(run);
            stage = PROCESSING;
            update(run, index, name, stage, "正在加载超分模型", 0, 0, null);
            session.ensureOpen();
            checkCancelled(run);
            output = createOutput(input, run.scale);
            try {
                process(run, session, index, name, input, output);
            } catch (RuntimeException | OutOfMemoryError failure) {
                if (run.cancelled.get() || isCancellation(failure)) throw new CancellationException();
                if (!session.canRetryCpu()) throw failure;
                output.recycle();
                output = null;
                update(run, index, name, stage, "Vulkan 处理失败，正在用 CPU 从头重试", 0, 0, null);
                session.switchToCpu();
                checkCancelled(run);
                output = createOutput(input, run.scale);
                process(run, session, index, name, input, output);
            }
            checkCancelled(run);
            final String engine = session.description();
            output.setHasAlpha(input.hasAlpha());
            input.recycle();
            input = null;
            stage = SAVING;
            update(run, index, name, stage, "正在导出 · " + engine, 0, 0, null);
            Uri saved = ImageIo.save(context, source, output, run.scale, run.cancelled::get);
            if (saved == null) throw new IOException("未返回导出位置");
            // A result already committed through MediaStore remains successful if cancel races it.
            update(run, index, name, SUCCESS, engine, 1, 1, saved);
        } catch (CancellationException cancelled) {
            update(run, index, name, CANCELLED, "未保存", 0, 0, null);
        } catch (OutOfMemoryError exhausted) {
            if (PROCESSING.equals(stage)) session.discard();
            endFailed(run, index, name, "内存不足，试试 2× 或尺寸较小的图片");
        } catch (IOException | RuntimeException failure) {
            if (PROCESSING.equals(stage)) session.discard();
            if (isCancellation(failure)) {
                update(run, index, name, CANCELLED, "未保存", 0, 0, null);
            } else {
                endFailed(run, index, name, userError(stage, failure));
            }
        } catch (LinkageError failure) {
            session.discard();
            endFailed(run, index, name, "本机无法加载原生超分引擎");
        } finally {
            if (output != null) output.recycle();
            if (input != null) input.recycle();
        }
    }

    private void process(Run run, Session session, int index, String name, Bitmap input, Bitmap output) {
        final String detail = session.description();
        update(run, index, name, PROCESSING, detail, 0, 0, null);
        NativeBridge.process(session.handle, input, output, new NativeBridge.Callback() {
            private long last;

            @Override public boolean isCancelled() { return run.cancelled.get(); }

            @Override public void onProgress(int done, int total) {
                if (isCancelled() || total <= 0) return;
                int finished = Math.min(total, Math.max(0, done));
                long now = SystemClock.uptimeMillis();
                if (finished <= 1 || finished == total || now - last >= PROGRESS_INTERVAL_MS) {
                    last = now;
                    update(run, index, name, PROCESSING, detail, finished, total, null);
                }
            }
        });
    }

    private void endFailed(Run run, int index, String name, String detail) {
        boolean cancelled = run.cancelled.get();
        update(run, index, name, cancelled ? CANCELLED : FAILED, cancelled ? "未保存" : detail,
                0, 0, null);
    }

    private void update(Run run, int index, String name, String status, String detail,
                        int done, int total, Uri output) {
        synchronized (lock) {
            if (active != run) return;
            if (run.cancelled.get() && !isTerminal(status)) return;
            items.set(index, new Item(run.sources.get(index), output, name, status, detail, done, total));
        }
        notifyListeners();
    }

    private void notifyListeners() {
        if (!notificationEnqueued.compareAndSet(false, true)) return;
        main.post(() -> {
            notificationEnqueued.set(false);
            Runnable current = singleListener;
            if (current != null && !listeners.contains(current)) current.run();
            for (Runnable listener : listeners) listener.run();
        });
    }

    private static Bitmap createOutput(Bitmap input, int scale) {
        long width = (long) input.getWidth() * scale;
        long height = (long) input.getHeight() * scale;
        if (width <= 0 || height <= 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE
                || width > (Integer.MAX_VALUE / 4L) / height) {
            throw new IllegalArgumentException("输出尺寸过大");
        }
        Bitmap bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
        bitmap.setHasAlpha(input.hasAlpha());
        return bitmap;
    }

    private static boolean isCpu(String actual) {
        return actual.toUpperCase(Locale.ROOT).startsWith("CPU");
    }

    private static boolean isTerminal(String status) {
        return SUCCESS.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    private static boolean isCancellation(Throwable error) {
        return error instanceof CancellationException || "CANCELLED".equals(error.getMessage());
    }

    private static void checkCancelled(Run run) {
        if (run.cancelled.get()) throw new CancellationException();
    }

    private static String userError(String stage, Throwable failure) {
        String message = failure.getMessage();
        if (failure instanceof SecurityException) {
            return READING.equals(stage) ? "没有原图读取权限，请重新选择" : "没有保存权限";
        }
        // ImageIo's checked messages are intentionally localized and contain no provider paths.
        if (failure instanceof IOException && message != null && !message.isEmpty()) return message;
        if (message != null && (message.contains("过大") || message.contains("内存"))) {
            return "图片或输出尺寸超过内存限制，可试试 2× 或更小的原图";
        }
        if (READING.equals(stage)) return "无法读取图片：格式不支持、文件损坏或原图不可访问";
        if (SAVING.equals(stage)) return "无法导出，请检查存储空间后重试";
        return "超分引擎处理失败，未保存此图";
    }

    private static String safeName(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder name = new StringBuilder(Math.min(raw.length(), 160));
        for (int i = 0; i < raw.length() && name.length() < 160;) {
            int codePoint = raw.codePointAt(i);
            if (!Character.isISOControl(codePoint) && Character.getType(codePoint) != Character.FORMAT) {
                name.appendCodePoint(codePoint);
            }
            i += Character.charCount(codePoint);
        }
        String value = name.toString().trim();
        return value.isEmpty() ? fallback : value;
    }
}
