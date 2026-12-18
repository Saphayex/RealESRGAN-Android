package com.resonance.realesrgan;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Test-only instrument. Never compiled into a shipping APK. */
public final class EsrgQa extends Instrumentation {
    private static final String TAG = "ESR-QA";
    private static final String OK = "已完成";
    private static final String FAIL = "失败";
    private static final String STOP = "已取消";
    private final StringBuilder history = new StringBuilder();
    private Context app;
    private File inputs;
    private File outputs;
    private String suite;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        suite = args == null ? "core" : args.getString("suite", "core");
        start();
    }

    @Override public void onStart() {
        super.onStart();
        Bundle result = new Bundle();
        try {
            app = getTargetContext();
            File base = app.getExternalFilesDir("esr-qa-only");
            require(base != null, "Emulator external files are unavailable");
            inputs = new File(base, "inputs");
            outputs = new File(base, "outputs");
            require(inputs.isDirectory() || inputs.mkdirs(), "Cannot create QA input directory");
            require(outputs.isDirectory() || outputs.mkdirs(), "Cannot create QA output directory");
            for (String name : new String[] {"esr-color.png", "esr-exif6.jpg", "esr-alpha.png",
                    "esr-bad.png", "esr-large.png", "esr-tile.png", "esr-min.png"}) copyFixture(name);
            require(app.checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_DENIED,
                    "Unexpected INTERNET permission");
            pass("INTERNET permission absent");
            switch (suite) {
                case "core": core(); break;
                case "photo": reference(false, 4, "esr-color.png"); reference(false, 2, "esr-color.png"); break;
                case "tile": reference(true, 4, "esr-tile.png"); break;
                case "tiny": reference(true, 2, "esr-min.png"); break;
                case "photo-tiny":
                    reference(false, 4, "esr-min.png");
                    reference(false, 2, "esr-min.png");
                    break;
                case "quick": decodeExifAndRejectBadSizes(); break;
                case "ui": ui(); break;
                default: throw new AssertionError("Unknown suite " + suite);
            }
            log("QA_PASS suite=" + suite);
            result.putString("stream", "\n" + history);
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            StringWriter stack = new StringWriter();
            failure.printStackTrace(new PrintWriter(stack));
            log("QA_FAIL suite=" + suite + " " + stack);
            result.putString("stream", "\n" + history);
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void ui() throws Exception {
        Intent intent = new Intent().setClassName(app.getPackageName(),
                app.getPackageName() + ".MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = startActivitySync(intent);
        require(activity != null && !activity.isFinishing(), "Native MainActivity did not create");
        waitForIdleSync();
        screenshot("ui-home.png");
        BatchRunner runner = BatchRunner.get(app);
        runner.start(Collections.singletonList(input("esr-color.png")), true, 2, false);
        List<BatchRunner.Item> one = await(runner, 180_000);
        require(one.size() == 1 && OK.equals(one.get(0).status), detail(one));
        // Use the app's real clickable result row, not its private preview method.
        SystemClock.sleep(400);
        runOnMainSync(() -> {
            View text = findText(activity.getWindow().getDecorView(), "查看对比");
            require(text != null, "No app result-row preview link");
            View parent = text;
            while (!parent.isClickable() && parent.getParent() instanceof View) {
                parent = (View) parent.getParent();
            }
            require(parent.isClickable() && parent.performClick(), "Unable to invoke result row");
        });
        waitForIdleSync();
        long until = SystemClock.elapsedRealtime() + 18_000;
        boolean loaded = false;
        do {
            AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
            if (root != null) {
                try {
                    loaded = !root.findAccessibilityNodeInfosByText("双指缩放").isEmpty();
                } finally { root.recycle(); }
            }
            if (!loaded) SystemClock.sleep(150);
        } while (!loaded && SystemClock.elapsedRealtime() < until);
        require(loaded, "Preview did not load both images");
        screenshot("ui-preview.png");
        pass("Native activity started; tapping actual result row loads before/after preview. Picker grant is not covered here.");
    }

    private static View findText(View view, String match) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(match)) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findText(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void screenshot(String name) throws IOException {
        Bitmap captured = getUiAutomation().takeScreenshot();
        require(captured != null, "Screenshot is unavailable");
        try (FileOutputStream file = new FileOutputStream(new File(outputs, name))) {
            require(captured.compress(Bitmap.CompressFormat.PNG, 100, file), "Could not save screenshot");
        } finally { captured.recycle(); }
    }

    private void core() throws Exception {
        decodeExifAndRejectBadSizes();
        BatchRunner runner = BatchRunner.get(app);
        Runnable stages = new Runnable() {
            private String last = "";
            @Override public void run() {
                StringBuilder current = new StringBuilder();
                for (BatchRunner.Item item : runner.snapshot()) {
                    current.append('[').append(item.status).append(':').append(item.detail)
                            .append(item.total > 0 && item.done > 0 ? ":first-tile-done" : "").append(']');
                }
                String line = current.toString();
                if (!line.equals(last)) Log.i(TAG, "BATCH stage " + line);
                last = line;
            }
        };
        runner.addListener(stages);
        try { batchCases(runner); }
        finally { runner.removeListener(stages); }
    }

    private void batchCases(BatchRunner runner) throws Exception {
        String [] identity = new String[] {"esr-bad.png", "esr-alpha.png", "esr-exif6.jpg"};
        String [] before = new String[identity.length];
        for (int i = 0; i < identity.length; i++) before[i] = fileHash(new File(inputs, identity[i]));
        // Auto deliberately requested; this fixture tests honest fallback under the no-Vulkan AVD.
        runner.start(Arrays.asList(input(identity[0]), input(identity[1]), input(identity[2])),
                true, 2, true);
        List<BatchRunner.Item> items = await(runner, 300_000);
        require(items.size() == 3, detail(items));
        require(FAIL.equals(items.get(0).status) && items.get(0).output == null, detail(items));
        require(OK.equals(items.get(1).status) && OK.equals(items.get(2).status), detail(items));
        require(items.get(1).detail.startsWith("CPU") && items.get(1).detail.contains("自动回退"),
                "No-Vulkan AVD must report actual CPU fallback: " + detail(items));
        verifyExport(items.get(1).output, "image/png", 158, 118, true);
        verifyExport(items.get(2).output, "image/jpeg", 106, 142, false);
        for (int i = 0; i < identity.length; i++) {
            require(before[i].equals(fileHash(new File(inputs, identity[i]))),
                    "Source modified: " + identity[i]);
        }
        pass("BatchRunner: invalid input failed, PNG and JPEG exported, CPU fallback; source hashes unchanged");
        cancelAndRestart(runner);
        reference(true, 2, "esr-color.png");
        reference(true, 4, "esr-color.png");
    }

    private void decodeExifAndRejectBadSizes() throws Exception {
        Bitmap oriented = ImageIo.decode(app, input("esr-exif6.jpg"), 4);
        try {
            require(oriented.getWidth() == 53 && oriented.getHeight() == 71, "EXIF orientation size");
            int tl = oriented.getPixel(16, 5);
            int tr = oriented.getPixel(42, 12);
            int bl = oriented.getPixel(12, 51);
            int br = oriented.getPixel(39, 62);
            require(channel(tl, 8) > 160 && channel(tl, 16) < 80, "EXIF top-left green");
            require(channel(tr, 16) > 170 && channel(tr, 8) < 90, "EXIF top-right red");
            require(channel(bl, 16) > 175 && channel(bl, 8) > 175, "EXIF bottom-left yellow");
            require(channel(br, 0) > 170 && channel(br, 16) < 90, "EXIF bottom-right blue");
        } finally { oriented.recycle(); }
        try {
            Bitmap invalid = ImageIo.decode(app, input("esr-bad.png"), 2);
            invalid.recycle();
            throw new AssertionError("Truncated PNG unexpectedly accepted");
        } catch (IOException expected) { pass("truncated PNG rejected"); }
        try {
            Bitmap big = ImageIo.decode(app, input("esr-large.png"), 4);
            big.recycle();
            throw new AssertionError("Oversized input allocated instead of refused");
        } catch (IOException expected) {
            require(expected.getMessage().contains("超出当前内存预算"), "Wrong size rejection: " + expected);
            pass("oversized x4 rejected before pixel decode (" + expected.getMessage() + ")");
        }
        pass("EXIF6 upright pixels + dimensions 53x71");
    }

    private void cancelAndRestart(BatchRunner runner) throws Exception {
        runner.start(Arrays.asList(input("esr-tile.png"), input("esr-color.png")), true, 2, false);
        long limit = SystemClock.elapsedRealtime() + 120_000;
        boolean reachedTile = false;
        while (runner.isRunning() && SystemClock.elapsedRealtime() < limit) {
            List<BatchRunner.Item> observed = runner.snapshot();
            if (observed.size() == 2 && observed.get(0).done > 0 && observed.get(0).total > 1
                    && observed.get(0).total > observed.get(0).done) {
                reachedTile = true;
                runner.cancel();
                break;
            }
            SystemClock.sleep(10);
        }
        if (!reachedTile) runner.cancel();
        List<BatchRunner.Item> cancelled = await(runner, 120_000);
        require(reachedTile, "did not observe a genuinely in-flight multi-tile inference: " + detail(cancelled));
        require(cancelled.size() == 2 && STOP.equals(cancelled.get(0).status)
                && STOP.equals(cancelled.get(1).status) && cancelled.get(0).output == null
                && cancelled.get(1).output == null, detail(cancelled));
        pass("in-flight multi-tile cancel: current and queued item cancelled with no exposed output");
        runner.start(Collections.singletonList(input("esr-alpha.png")), true, 2, false);
        List<BatchRunner.Item> restarted = await(runner, 180_000);
        require(restarted.size() == 1 && OK.equals(restarted.get(0).status), detail(restarted));
        verifyExport(restarted.get(0).output, "image/png", 158, 118, true);
        pass("fresh job after cancellation can finish and export");
    }

    private void verifyExport(Uri uri, String mime, int width, int height, boolean alpha) throws Exception {
        require(uri != null && "content".equals(uri.getScheme()), "Expected real MediaStore content URI");
        require(mime.equals(app.getContentResolver().getType(uri)), "MIME: " + uri);
        try (Cursor cursor = app.getContentResolver().query(uri, new String[] {
                MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.SIZE}, null, null, null)) {
            require(cursor != null && cursor.moveToNext(), "Missing MediaStore row");
            String name = cursor.getString(0);
            require(name.matches(".+_RealESRGAN_[24]x_[0-9a-f]{12}\\.(png|jpg)"), "Unsafe export name");
            require("Pictures/RealESRGAN/".equals(cursor.getString(1)), "Wrong output directory");
            require(cursor.getInt(2) == 0 && cursor.getLong(3) > 0L, "Incomplete published media");
        }
        Bitmap result = ImageIo.preview(app, uri, 1024);
        try {
            require(result.getWidth() == width && result.getHeight() == height,
                    "Export size " + result.getWidth() + "x" + result.getHeight());
            if (alpha) {
                require(result.hasAlpha(), "PNG alpha lost");
                require(channel(result.getPixel(1, 1), 24) == 0, "Transparent corner lost");
                int middle = channel(result.getPixel(40, 56), 24);
                require(middle >= 110 && middle <= 145, "Semitranslucent alpha lost: " + middle);
                require(channel(result.getPixel(80, 66), 24) >= 245, "Opaque center lost");
            }
        } finally { result.recycle(); }
    }

    private void reference(boolean anime, int scale, String fixture) throws Exception {
        final String mode = anime ? "anime" : "photo";
        final String token = fixture.replaceFirst("\\.[^.]+$", "");
        final File png = new File(outputs, mode + "-" + scale + "x-" + token + ".png");
        String root = anime ? "models/realesr-animevideov3-x" : "models/realesrgan-x4plus";
        String param = anime ? root + scale + ".param" : root + ".param";
        String weights = anime ? root + "4.bin" : root + ".bin";
        Bitmap decoded = ImageIo.decode(app, input(fixture), scale);
        Bitmap out = Bitmap.createBitmap(decoded.getWidth() * scale, decoded.getHeight() * scale,
                Bitmap.Config.ARGB_8888);
        out.setHasAlpha(decoded.hasAlpha());
        long handle = 0;
        try {
            long start = SystemClock.elapsedRealtime();
            handle = NativeBridge.open(app.getAssets(), param, weights, anime ? scale : 4, scale, false);
            String engine = NativeBridge.backend(handle);
            require(engine.startsWith("CPU"), "Native reference expected forced CPU");
            long loaded = SystemClock.elapsedRealtime();
            final int[] progress = new int[2];
            log(String.format(Locale.ROOT, "JNI process start mode=%s scale=%d fixture=%s dimensions=%dx%d",
                    mode, scale, fixture, decoded.getWidth(), decoded.getHeight()));
            NativeBridge.process(handle, decoded, out, new NativeBridge.Callback() {
                @Override public boolean isCancelled() { return false; }
                @Override public void onProgress(int done, int total) {
                    require(total > 0 && done >= progress[0] && done <= total, "Invalid progress callback");
                    if (done == 0 || (done == 1 && total != 1) || done == total) {
                        Log.i(TAG, "JNI tile " + done + "/" + total);
                    }
                    progress[0] = done;
                    progress[1] = total;
                }
            });
            final long inferred = SystemClock.elapsedRealtime();
            require(progress[0] > 0 && progress[0] == progress[1], "Incomplete native tile progress");
            if (fixture.contains("tile")) require(progress[1] > 1, "Tile boundary fixture used one tile");
            try (FileOutputStream destination = new FileOutputStream(png)) {
                require(out.compress(Bitmap.CompressFormat.PNG, 100, destination), "PNG encode failed");
            }
            long saved = SystemClock.elapsedRealtime();
            if (fixture.contains("color") || fixture.contains("min")) {
                int color = out.getPixel(Math.min(12, decoded.getWidth() / 3) * scale,
                        Math.min(8, decoded.getHeight() / 3) * scale);
                require(channel(color, 16) > channel(color, 0) + 30, "Color swap or black output: " + color);
            }
            pass(String.format(Locale.ROOT, "%s %dx %s %dx%d backend=%s tiles=%d load_ms=%d inference_ms=%d png_ms=%d",
                    mode, scale, fixture, out.getWidth(), out.getHeight(), engine, progress[1],
                    loaded - start, inferred - loaded, saved - inferred));
        } finally {
            if (handle != 0) NativeBridge.close(handle);
            decoded.recycle();
            out.recycle();
        }
    }

    private void copyFixture(String name) throws IOException {
        try (InputStream input = getContext().getAssets().open(name);
             FileOutputStream output = new FileOutputStream(new File(inputs, name))) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) > 0; ) output.write(buffer, 0, n);
        }
    }

    private Uri input(String fixture) { return Uri.fromFile(new File(inputs, fixture)); }

    private static List<BatchRunner.Item> await(BatchRunner runner, long maxMs) {
        long limit = SystemClock.elapsedRealtime() + maxMs;
        while (runner.isRunning() && SystemClock.elapsedRealtime() < limit) SystemClock.sleep(25);
        require(!runner.isRunning(), "Model timed out: " + detail(runner.snapshot()));
        return runner.snapshot();
    }

    private static String detail(List<BatchRunner.Item> items) {
        StringBuilder summary = new StringBuilder();
        for (BatchRunner.Item item : items) summary.append('[').append(item.status).append(' ')
                .append(item.detail).append(' ').append(item.done).append('/').append(item.total).append(']');
        return summary.toString();
    }

    private static String fileHash(File file) throws Exception {
        byte[] value = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        StringBuilder coded = new StringBuilder();
        for (byte b : value) coded.append(String.format(Locale.ROOT, "%02x", b & 255));
        return coded.toString();
    }

    private static int channel(int argb, int shift) { return argb >>> shift & 255; }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }

    private void pass(String detail) { log("PASS " + detail); }

    private void log(String value) {
        Log.i(TAG, value);
        history.append(value).append('\n');
    }
}
