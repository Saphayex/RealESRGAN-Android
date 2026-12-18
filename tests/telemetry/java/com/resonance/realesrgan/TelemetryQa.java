package com.resonance.realesrgan;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** UI-only test. Does not modify the frozen QA suite or production sources. */
public final class TelemetryQa extends Instrumentation {
    private static final String TAG = "ESR-TELEMETRY-QA";
    private static final Pattern TELEMETRY = Pattern.compile(
            "^已耗时 (\\d+):(\\d{2})\\s+·\\s+本应用 CPU (采样中|([0-9]{1,3})%)$");
    private final StringBuilder log = new StringBuilder();
    private String version;
    private Activity activity;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        version = args == null ? "1.0.1" : args.getString("candidateVersion", "1.0.1");
        start();
    }

    @Override public void onStart() {
        super.onStart();
        Bundle result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        try {
            Context app = getTargetContext();
            String installed = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            require(version.equals(installed), "Refusing to exercise noncandidate install: " + installed);
            activity = startActivitySync(new Intent().setClassName(app.getPackageName(),
                    app.getPackageName() + ".MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitForIdleSync();
            require(!any(readTexts(), "^已耗时 ").matches, "Idle screen has running telemetry");
            File work = app.getExternalFilesDir("esr-telemetry-qa-only");
            require(work != null && (work.isDirectory() || work.mkdirs()), "No QA files directory");
            File fixture = new File(work, "synthetic-tile-fixture.png");
            try (InputStream in = getContext().getAssets().open("esr-telemetry.png");
                 FileOutputStream out = new FileOutputStream(fixture)) {
                byte[] buf = new byte[8192];
                for (int count; (count = in.read(buf)) > 0; ) out.write(buf, 0, count);
            }
            AtomicReference<List<String>> initial = new AtomicReference<>();
            AtomicReference<Throwable> injected = new AtomicReference<>();
            runOnMainSync(() -> {
                try {
                    click("动漫");
                    click("2×");
                    click("强制 CPU");
                    injectSyntheticSelection(Uri.fromFile(fixture));
                    click("开始超分");
                    initial.set(textsOnMain());
                } catch (Throwable failure) { injected.set(failure); }
            });
            if (injected.get() != null) throw new AssertionError("Cannot start telemetry UI", injected.get());
            require(any(initial.get(), "^已耗时 .*本应用 CPU 采样中$").matches, "Initial state fabricated a CPU reading");
            note("PASS idle panel hidden; user-facing start enters measuring state");
            long end = SystemClock.elapsedRealtime() + 22_000;
            int firstSecond = -1;
            int secondSecond = -1;
            boolean cpuOnlyBackend = false;
            boolean measuredProgress = false;
            while (SystemClock.elapsedRealtime() < end) {
                List<String> texts = readTexts();
                cpuOnlyBackend |= texts.contains("后端：CPU（当前推理未使用 GPU）");
                measuredProgress |= any(texts, "^第 1 / 1 张 · 超分中 · [0-9]+/[1-9][0-9]* 块$").matches;
                require(!any(texts, "^后端：.*GPU.*[0-9]+%").matches, "Unexpected fabricated GPU utilization");
                for (String line : texts) {
                    Matcher m = TELEMETRY.matcher(line);
                    if (!m.matches() || m.group(4) == null) continue;
                    int secs = 60 * Integer.parseInt(m.group(1)) + Integer.parseInt(m.group(2));
                    int cpu = Integer.parseInt(m.group(4));
                    require(0 <= cpu && cpu <= 100, "Invalid normalized process CPU percent");
                    if (firstSecond < 0) {
                        firstSecond = secs;
                        note("SAMPLE1 " + line);
                    } else if (secs > firstSecond && secondSecond < 0) {
                        secondSecond = secs;
                        note("SAMPLE2 " + line);
                    }
                }
                if (secondSecond >= 0 && cpuOnlyBackend && measuredProgress) break;
                SystemClock.sleep(180);
            }
            require(firstSecond >= 0 && secondSecond > firstSecond, "No two real elapsed/CPU samples");
            require(cpuOnlyBackend, "Forced CPU was not identified, or GPU use was misrepresented");
            require(measuredProgress, "No stage with a native tile total appeared");
            require(readTexts().contains("CPU 按应用可用的逻辑核心数归一，不是整机占用。"),
                    "Missing CPU denominator definition");
            note("PASS timer advanced, real app CPU label and native stage/max observed, CPU backend is explicit");
            try {
                Bitmap view = getUiAutomation().takeScreenshot();
                if (view != null) {
                    try (FileOutputStream out = new FileOutputStream(new File(work, "telemetry-active.png"))) {
                        view.compress(Bitmap.CompressFormat.PNG, 100, out);
                    } finally { view.recycle(); }
                }
            } catch (RuntimeException screenshotUnavailable) { note("Screenshot unavailable"); }
            runOnMainSync(() -> click("停止本批"));
            long stop = SystemClock.elapsedRealtime() + 50_000;
            boolean hidden = false;
            while (SystemClock.elapsedRealtime() < stop) {
                List<String> texts = readTexts();
                hidden = texts.contains("已取消") && !any(texts, "^已耗时 ").matches;
                if (hidden) break;
                SystemClock.sleep(180);
            }
            require(hidden, "Timer did not hide after cancelling the actual job");
            note("PASS after stopping, cancelled status appears and the liveness panel is hidden");
            note("TELEMETRY_PASS");
            status = Activity.RESULT_OK;
        } catch (Throwable failure) {
            note("TELEMETRY_FAIL " + Log.getStackTraceString(failure));
        }
        result.putString("stream", "\n" + log);
        finish(status, result);
    }

    @SuppressWarnings("unchecked")
    private void injectSyntheticSelection(Uri input) throws Exception {
        // Replaces picker delivery only; the running/cancel buttons are the real app actions.
        Field state = activity.getClass().getDeclaredField("state");
        state.setAccessible(true);
        Object s = state.get(activity);
        Field pending = s.getClass().getDeclaredField("pending");
        pending.setAccessible(true);
        ((List<Uri>) pending.get(s)).add(input);
        Method render = activity.getClass().getDeclaredMethod("render");
        render.setAccessible(true);
        render.invoke(activity);
    }

    private void click(String label) {
        View found = find(activity.getWindow().getDecorView(), label);
        require(found != null && found.isEnabled() && found.performClick(), "Missing enabled button: " + label);
    }

    private View find(View view, String label) {
        if (view instanceof TextView && ((TextView) view).getText().toString().equals(label) && view.isClickable()) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private List<String> readTexts() {
        AtomicReference<List<String>> copy = new AtomicReference<>();
        runOnMainSync(() -> copy.set(textsOnMain()));
        return copy.get();
    }

    private List<String> textsOnMain() {
        List<String> copy = new ArrayList<>();
        collect(activity.getWindow().getDecorView(), copy);
        return copy;
    }

    private static void collect(View view, List<String> output) {
        if (!view.isShown()) return;
        if (view instanceof TextView) output.add(((TextView) view).getText().toString());
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), output);
        }
    }

    private static final class Match {
        final boolean matches;
        Match(boolean exists) { matches = exists; }
    }

    private static Match any(List<String> texts, String regex) {
        Pattern expression = Pattern.compile(regex);
        for (String text : texts) if (expression.matcher(text).find()) return new Match(true);
        return new Match(false);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private void note(String message) {
        Log.i(TAG, message);
        log.append(message).append('\n');
    }
}
