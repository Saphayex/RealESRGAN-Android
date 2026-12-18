package com.resonance.realesrgan;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One offline native screen; no image-sized work or filesystem I/O on the main thread. */
public final class MainActivity extends Activity {
    private static final int PICK = 31;
    private static final int MAX_BATCH = 100;
    private static final long TELEMETRY_INTERVAL_MS = 1000L;
    private static final int BG = 0xFFF2F6F5, WHITE = 0xFFFFFFFF, INK = 0xFF162C2B;
    private static final int MUTED = 0xFF465E5C, LINE = 0xFFD5E2DD, ACCENT = 0xFF186357;
    private static final int PALE = 0xFFDCEFE9, HERO = 0xFF143A37, HERO_MID = 0xFF22504A;
    private static final int GOOD = 0xFF216240, GOOD_BG = 0xFFE0F0E4;
    private static final int WARN = 0xFF8B3E1C, WARN_BG = 0xFFF8E8DE;
    private static final int QUIET = 0xFFEAF1EF;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService METADATA = Executors.newSingleThreadExecutor();
    private static final ExecutorService PREVIEWS = Executors.newSingleThreadExecutor();

    private static final class ScreenState {
        final ArrayList<Uri> pending = new ArrayList<>();
        final Map<Uri, String> names = new HashMap<>();
        final Set<Uri> naming = new HashSet<>();
        WeakReference<MainActivity> owner = new WeakReference<>(null);
        boolean anime = false, preferVulkan = true;
        int scale = 4;
        boolean cancelling, interrupted;
        long batchStartElapsed;
    }

    private ScreenState state;
    private BatchRunner runner;
    private LinearLayout column, pendingCard, pendingList, resultCard, resultList;
    private TextView modelHint, selectedCount, resultCount;
    private LinearLayout livePanel;
    private TextView livePhase, liveTelemetry, liveBackend;
    private ProgressBar liveProgress;
    private Button photo, anime, two, four, auto, cpu, choose, clear, run, cancel;
    private final ArrayList<RowBinding> resultBindings = new ArrayList<>();
    private final ArrayList<PendingBinding> pendingBindings = new ArrayList<>();
    private final Runnable refreshView = this::render;
    private final Runnable observer = () -> {
        // Merge tile updates while ensuring the latest snapshot gets painted.
        if (!MAIN.hasCallbacks(refreshView)) MAIN.postDelayed(refreshView, 64);
    };
    private boolean watching;
    private boolean resumed;
    private boolean screenKeptOn;
    private boolean samplingTelemetry;
    private long sampleWall, sampleCpu, observedBatchStart;
    private int sampledCpuPercent = -1;
    private final Runnable telemetryTick = this::sampleTelemetry;
    private android.window.OnBackInvokedCallback windowBack;
    private PreviewSession preview;

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        runner = BatchRunner.get(this);
        Object previous = getLastNonConfigurationInstance();
        if (previous instanceof ScreenState) {
            state = (ScreenState) previous;
        } else {
            state = new ScreenState();
            if (bundle != null) {
                state.anime = bundle.getBoolean("anime");
                state.preferVulkan = bundle.getBoolean("auto", true);
                state.scale = bundle.getInt("scale", 4) == 2 ? 2 : 4;
                ArrayList<Uri> pending = bundle.getParcelableArrayList("pending");
                if (pending != null) state.pending.addAll(pending);
                long savedStart = bundle.getLong("batch_start_elapsed");
                if (runner.isRunning() && savedStart > 0 && savedStart <= SystemClock.elapsedRealtime()) {
                    state.batchStartElapsed = savedStart;
                }
                state.interrupted = bundle.getBoolean("interrupted")
                        || (bundle.getBoolean("running") && !runner.isRunning()
                        && runner.snapshot().isEmpty());
            }
        }
        buildUi();
        if (Build.VERSION.SDK_INT >= 33) {
            windowBack = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, windowBack);
        }
        render();
    }

    @Override public Object onRetainNonConfigurationInstance() { return state; }

    @Override public void onSaveInstanceState(Bundle out) {
        out.putBoolean("anime", state.anime);
        out.putBoolean("auto", state.preferVulkan);
        out.putInt("scale", state.scale);
        out.putParcelableArrayList("pending", new ArrayList<>(state.pending));
        out.putBoolean("running", runner.isRunning());
        out.putLong("batch_start_elapsed", state.batchStartElapsed);
        out.putBoolean("interrupted", state.interrupted);
        super.onSaveInstanceState(out);
    }

    @Override public void onStart() {
        super.onStart();
        watching = true;
        state.owner = new WeakReference<>(this);
        runner.addListener(observer);
        render();
    }

    @Override public void onResume() {
        super.onResume();
        resumed = true;
        refreshTelemetryTimer();
    }

    @Override public void onPause() {
        resumed = false;
        stopTelemetryTimer();
        super.onPause();
    }

    @Override public void onStop() {
        watching = false;
        if (state.owner.get() == this) state.owner.clear();
        runner.removeListener(observer);
        MAIN.removeCallbacks(refreshView);
        stopTelemetryTimer();
        super.onStop();
    }

    @Override public void onDestroy() {
        if (preview != null) preview.dialog.dismiss();
        if (Build.VERSION.SDK_INT >= 33 && windowBack != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(windowBack);
        }
        super.onDestroy();
    }

    @Override public void onBackPressed() { handleBack(); }

    private void handleBack() {
        if (!runner.isRunning()) {
            super.onBackPressed();
            return;
        }
        new AlertDialog.Builder(this).setTitle("正在批量超分")
                .setMessage("退出会停止本批尚未完成的图片，已经保存的结果不会删除。")
                .setNegativeButton("继续处理", null)
                .setPositiveButton("停止并退出", (d, w) -> {
                    runner.cancel();
                    finish();
                }).show();
    }

    private void buildUi() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(BG);
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            // API 35+/37 enforces edge-to-edge for current targetSDKs; keep all controls clear.
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sides = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                v.setPadding(sides.left, sides.top, sides.right, sides.bottom);
                return WindowInsets.CONSUMED;
            }
            // API 29 normally already lays out inside system bars with this flags combination.
            int left = insets.getDisplayCutout() == null ? 0 : insets.getDisplayCutout().getSafeInsetLeft();
            int right = insets.getDisplayCutout() == null ? 0 : insets.getDisplayCutout().getSafeInsetRight();
            v.setPadding(left, 0, right, 0);
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        frame.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout center = new FrameLayout(this);
        scroll.addView(center, new ScrollView.LayoutParams(-1, -2));
        int max = Math.min(dp(660), getResources().getDisplayMetrics().widthPixels);
        column = stack();
        column.setPadding(dp(16), dp(12), dp(16), dp(24));
        center.addView(column, new FrameLayout.LayoutParams(max, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        LinearLayout hero = stack();
        roundedGradient(hero, HERO, HERO_MID, 23);
        hero.setPadding(dp(20), dp(16), dp(20), dp(21));
        TextView eyebrow = text("REAL-ESRGAN   /   本地工作台", 12, 0xFFB3E6D5, true);
        eyebrow.setLetterSpacing(0.08f);
        add(hero, eyebrow, 0);
        add(hero, text("图片超分", 34, WHITE, true), 6);
        add(hero, text("让照片与插画变清晰。可批量处理，图片不上传。", 14, 0xFFD4ECE6, false), 6);
        add(column, hero, 0);

        LinearLayout settings = card();
        add(settings, section("01", "处理设置"), 0);
        add(settings, text("图片类型", 14, INK, true), 14);
        photo = button("照片"); anime = button("动漫");
        add(settings, pair(photo, anime), 5);
        add(settings, text("放大倍率", 14, INK, true), 12);
        two = button("2×"); four = button("4×");
        two.setContentDescription("2×，放大 2 倍");
        four.setContentDescription("4×，放大 4 倍");
        add(settings, pair(two, four), 5);
        add(settings, text("计算方式", 14, INK, true), 12);
        auto = button("自动"); cpu = button("强制 CPU");
        add(settings, pair(auto, cpu), 5);
        modelHint = text("", 12, MUTED, false);
        add(settings, modelHint, 9);
        add(column, settings, 12);

        photo.setOnClickListener(v -> { state.anime = false; render(); });
        anime.setOnClickListener(v -> { state.anime = true; render(); });
        two.setOnClickListener(v -> { state.scale = 2; render(); });
        four.setOnClickListener(v -> { state.scale = 4; render(); });
        auto.setOnClickListener(v -> { state.preferVulkan = true; render(); });
        cpu.setOnClickListener(v -> { state.preferVulkan = false; render(); });

        pendingCard = card();
        add(pendingCard, section("02", "选择与处理"), 0);
        selectedCount = text("", 14, MUTED, false);
        add(pendingCard, selectedCount, 7);
        choose = button("选择图片"); clear = button("清空待处理");
        add(pendingCard, pair(choose, clear), 8);
        choose.setOnClickListener(v -> pick());
        clear.setOnClickListener(v -> {
            state.pending.clear(); state.names.clear(); state.naming.clear(); render();
        });
        pendingList = stack();
        add(pendingCard, pendingList, 7);
        run = button("开始超分");
        run.setOnClickListener(v -> start());
        add(pendingCard, run, 8);
        add(column, pendingCard, 12);

        resultCard = card();
        add(resultCard, section("03", "处理进度"), 0);
        resultCount = text("", 14, MUTED, false);
        resultCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(resultCard, resultCount, 7);
        livePanel = stack();
        livePanel.setPadding(dp(11), dp(9), dp(11), dp(9));
        livePanel.setBackground(shape(BG, LINE, 13));
        livePanel.setVisibility(View.GONE);
        livePanel.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { refreshTelemetryTimer(); }
            @Override public void onViewDetachedFromWindow(View view) { stopTelemetryTimer(); }
        });
        livePhase = text("", 14, INK, true);
        add(livePanel, livePhase, 0);
        liveProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        liveProgress.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        liveProgress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        liveProgress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        liveProgress.setContentDescription("当前图片处理进度");
        LinearLayout.LayoutParams liveBarSize = new LinearLayout.LayoutParams(-1, dp(8));
        liveBarSize.topMargin = dp(7);
        livePanel.addView(liveProgress, liveBarSize);
        liveTelemetry = text("", 12, MUTED, false);
        // Readable on focus but not a live region: screen readers must not announce every tick.
        add(livePanel, liveTelemetry, 7);
        liveBackend = text("", 12, MUTED, false);
        add(livePanel, liveBackend, 2);
        add(livePanel, text("CPU 按应用可用的逻辑核心数归一，不是整机占用。", 11, MUTED, false), 4);
        add(resultCard, livePanel, 8);
        cancel = button("停止本批");
        cancel.setOnClickListener(v -> {
            if (!runner.isRunning() || state.cancelling) return;
            state.cancelling = true;
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            runner.cancel();
            render();
        });
        add(resultCard, cancel, 8);
        resultList = stack();
        add(resultCard, resultList, 6);
        add(column, resultCard, 12);

        TextView privacyNote = text("结果自动保存到相册（Pictures/RealESRGAN）。\n带透明度的图片保留为 PNG；原图不会被改动。", 12, MUTED, false);
        privacyNote.setGravity(Gravity.CENTER);
        add(column, privacyNote, 15);
        setContentView(frame);
        frame.requestApplyInsets();
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, PICK);
        } catch (android.content.ActivityNotFoundException e) {
            toast("系统中没有可用的图片选择器。");
        }
    }

    @Override public void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null) return;
        Set<Uri> unique = new HashSet<>(state.pending);
        ArrayList<Uri> incoming = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) for (int k = 0; k < clip.getItemCount(); k++) {
            ClipData.Item item = clip.getItemAt(k);
            if (item != null) incoming.add(item.getUri());
        }
        if (data.getData() != null) incoming.add(data.getData());
        int rejected = 0;
        for (Uri uri : incoming) {
            if (uri == null || !"content".equals(uri.getScheme()) || !unique.add(uri)) continue;
            if (state.pending.size() >= MAX_BATCH) { rejected++; continue; }
            state.pending.add(uri);
        }
        if (rejected > 0) toast("每批最多 " + MAX_BATCH + " 张，未添加 " + rejected + " 张。");
        render();
    }

    private void start() {
        if (state.pending.isEmpty() || runner.isRunning()) return;
        ArrayList<Uri> inputs = new ArrayList<>(state.pending);
        try {
            long requestedAt = SystemClock.elapsedRealtime();
            runner.start(inputs, state.anime, state.scale, state.preferVulkan);
            state.batchStartElapsed = requestedAt;
            state.pending.clear();
            state.names.clear();
            state.naming.clear();
            state.cancelling = false;
            state.interrupted = false;
        } catch (RuntimeException ignored) {
            toast("暂时无法启动超分，图片已保留，可重新开始。");
        }
        render();
        resultCard.post(() -> resultCard.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, resultCard.getWidth(), dp(238)), false));
    }

    private void render() {
        if (isDestroyed() || state == null) return;
        boolean active = runner.isRunning();
        if (active != screenKeptOn) {
            screenKeptOn = active;
            if (active) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if (!active) state.cancelling = false;
        paintButton(photo, active, !state.anime, false);
        paintButton(anime, active, state.anime, false);
        paintButton(two, active, state.scale == 2, false);
        paintButton(four, active, state.scale == 4, false);
        paintButton(auto, active, state.preferVulkan, false);
        paintButton(cpu, active, !state.preferVulkan, false);
        setText(modelHint,
                (!state.anime && state.scale == 2 ? "照片 2×：先进行 AI 超分，再缩到 2 倍。\n" : "")
                + (state.preferVulkan ? "自动优先尝试 GPU，无法运行时改用 CPU。" : "仅使用 CPU；大图可能需要较长时间。"));
        for (Button b : new Button[]{photo, anime, two, four, auto, cpu}) {
            b.setSelected((b == photo && !state.anime) || (b == anime && state.anime)
                    || (b == two && state.scale == 2) || (b == four && state.scale == 4)
                    || (b == auto && state.preferVulkan) || (b == cpu && !state.preferVulkan));
            if (Build.VERSION.SDK_INT >= 30) b.setStateDescription(b.isSelected() ? "已选择" : "未选择");
        }
        paintButton(choose, active, false, false);
        paintButton(clear, active || state.pending.isEmpty(), false, false);
        paintButton(run, active || state.pending.isEmpty(), true, true);
        setText(run, active ? "本批处理中" : "开始超分");
        setText(selectedCount, state.pending.isEmpty() ? "支持一次选多张，逐张处理。"
                : "已选 " + state.pending.size() + " 张");
        bindPending();

        List<BatchRunner.Item> items = runner.snapshot();
        if (items == null) items = Collections.emptyList();
        resultCard.setVisibility(!items.isEmpty() || active || state.interrupted ? View.VISIBLE : View.GONE);
        int ok = 0, failed = 0, skipped = 0;
        for (BatchRunner.Item i : items) {
            if (i.output != null) ok++;
            else if ("已取消".equals(i.status)) skipped++;
            else if ("失败".equals(i.status)) failed++;
        }
        int left = items.size() - ok - failed - skipped;
        String stats = ok + " 成功 · " + failed + " 失败";
        if (skipped > 0) stats += " · " + skipped + " 已取消";
        if (left > 0) stats += " · " + left + " 待完成";
        if (items.isEmpty() && state.interrupted) stats = "上批任务因应用进程结束而中断，可重新选择图片。已保存的图片仍在相册。";
        else if (active && items.isEmpty()) stats = "正在准备本批任务…";
        else if (ok > 0) stats += "\n点击成功的图片，对照原图与超分结果。";
        setText(resultCount, stats);
        cancel.setVisibility(active ? View.VISIBLE : View.GONE);
        setText(cancel, state.cancelling ? "正在停止…" : "停止本批");
        paintButton(cancel, state.cancelling, false, false);
        renderLiveProgress(active, items);
        bindResults(items);
    }

    private void renderLiveProgress(boolean active, List<BatchRunner.Item> items) {
        livePanel.setVisibility(active ? View.VISIBLE : View.GONE);
        if (!active) {
            state.batchStartElapsed = 0;
            observedBatchStart = 0;
            stopTelemetryTimer();
            return;
        }
        if (observedBatchStart == 0) observedBatchStart = SystemClock.elapsedRealtime();
        int row = -1;
        BatchRunner.Item current = null;
        for (int i = 0; i < items.size(); i++) {
            BatchRunner.Item item = items.get(i);
            if ("读取中".equals(item.status) || "超分中".equals(item.status) || "保存中".equals(item.status)) {
                row = i;
                current = item;
                break;
            }
        }
        boolean stopping = state.cancelling || (current != null && current.detail != null
                && current.detail.startsWith("正在取消"));
        boolean knownProgress = !stopping && current != null && "超分中".equals(current.status)
                && current.total > 0;
        String phase = stopping ? "正在停止" : current == null ? "准备中" : current.status;
        if (row >= 0) phase = "第 " + (row + 1) + " / " + items.size() + " 张 · " + phase;
        if (knownProgress) phase += " · " + current.done + "/" + current.total + " 块";
        setText(livePhase, phase);
        boolean indeterminate = !knownProgress;
        if (liveProgress.isIndeterminate() != indeterminate) liveProgress.setIndeterminate(indeterminate);
        if (knownProgress) {
            if (liveProgress.getMax() != current.total) liveProgress.setMax(current.total);
            if (liveProgress.getProgress() != current.done) liveProgress.setProgress(current.done);
        }
        String detail = current == null || current.detail == null ? "" : current.detail;
        String backend;
        if (stopping) backend = "后端：正在结束";
        else if (detailsBackend(detail, "Vulkan")) backend = "后端：Vulkan GPU · GPU 利用率不可读取";
        else if (detailsBackend(detail, "CPU")) backend = "后端：CPU" + (detail.contains("自动回退") ? "（自动回退）" : "（当前推理未使用 GPU）");
        else if (detail.startsWith("Vulkan 处理失败")) backend = "后端：正在切换到 CPU";
        else if ("超分中".equals(current == null ? null : current.status) && "未报告后端".equals(detail)) backend = "后端：未报告";
        else backend = "后端：准备中";
        setText(liveBackend, backend);
        refreshTelemetryTimer();
    }

    private static boolean detailsBackend(String detail, String backend) {
        return detail.equals(backend) || detail.startsWith(backend + "（")
                || detail.equals("正在导出 · " + backend) || detail.startsWith("正在导出 · " + backend + "（");
    }

    private void refreshTelemetryTimer() {
        if (livePanel == null || !resumed || !watching || !runner.isRunning()
                || livePanel.getVisibility() != View.VISIBLE || !livePanel.isAttachedToWindow()) {
            stopTelemetryTimer();
            return;
        }
        if (samplingTelemetry) return;
        samplingTelemetry = true;
        sampleWall = SystemClock.elapsedRealtime();
        sampleCpu = android.os.Process.getElapsedCpuTime();
        sampledCpuPercent = -1;
        paintTelemetry(sampleWall);
        MAIN.postDelayed(telemetryTick, TELEMETRY_INTERVAL_MS);
    }

    private void stopTelemetryTimer() {
        samplingTelemetry = false;
        sampledCpuPercent = -1;
        MAIN.removeCallbacks(telemetryTick);
    }

    private void sampleTelemetry() {
        if (!samplingTelemetry || !resumed || !watching || !runner.isRunning()
                || !livePanel.isAttachedToWindow() || livePanel.getVisibility() != View.VISIBLE) {
            stopTelemetryTimer();
            return;
        }
        final long wall = SystemClock.elapsedRealtime();
        final long cpu = android.os.Process.getElapsedCpuTime();
        final long wallDelta = wall - sampleWall, cpuDelta = cpu - sampleCpu;
        final int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        sampledCpuPercent = wallDelta > 0 && cpuDelta >= 0 && cpu >= 0 && sampleCpu >= 0
                ? (int) Math.round(Math.min(100.0, cpuDelta * 100.0 / (wallDelta * (double) cores))) : -1;
        sampleWall = wall;
        sampleCpu = cpu;
        // The heartbeat never snapshots the runner or rebinds the queue.
        paintTelemetry(wall);
        MAIN.postDelayed(telemetryTick, TELEMETRY_INTERVAL_MS);
    }

    private void paintTelemetry(long now) {
        boolean knownStart = state.batchStartElapsed > 0;
        long start = knownStart ? state.batchStartElapsed : observedBatchStart;
        long seconds = Math.max(0, now - start) / 1000;
        String time = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
        String cpu = sampledCpuPercent >= 0 ? sampledCpuPercent + "%" : "采样中";
        setText(liveTelemetry, (knownStart ? "已耗时 " : "已观察 ") + time + "  ·  本应用 CPU " + cpu);
    }

    private void bindPending() {
        while (pendingBindings.size() > state.pending.size()) {
            int i = pendingBindings.size() - 1;
            pendingList.removeView(pendingBindings.remove(i).row);
        }
        for (int i = 0; i < state.pending.size(); i++) {
            Uri uri = state.pending.get(i);
            if (i == pendingBindings.size()) {
                PendingBinding b = new PendingBinding(this);
                pendingBindings.add(b);
                add(pendingList, b.row, 3);
            }
            PendingBinding row = pendingBindings.get(i);
            String name = state.names.get(uri);
            setText(row.label, (i + 1) + "  " + (name != null ? name : "待处理图片"));
            if (name == null && state.naming.add(uri)) nameInBackground(uri);
        }
        pendingList.setVisibility(state.pending.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void nameInBackground(Uri uri) {
        Context context = getApplicationContext();
        ScreenState captured = state;
        METADATA.execute(() -> {
            String label;
            try { label = ImageIo.displayName(context, uri); }
            catch (RuntimeException e) { label = null; }
            final String name = label;
            MAIN.post(() -> {
                captured.naming.remove(uri);
                if (captured.pending.contains(uri)) captured.names.put(uri,
                        name == null || name.trim().isEmpty() ? "图片" : name);
                MainActivity a = captured.owner.get();
                if (a != null && a.watching) a.render();
            });
        });
    }

    private void bindResults(List<BatchRunner.Item> items) {
        while (resultBindings.size() > items.size()) {
            int i = resultBindings.size() - 1;
            resultList.removeView(resultBindings.remove(i).card);
        }
        for (int i = 0; i < items.size(); i++) {
            BatchRunner.Item item = items.get(i);
            if (i == resultBindings.size()) {
                RowBinding binding = new RowBinding(this);
                resultBindings.add(binding);
                add(resultList, binding.card, 7);
            }
            RowBinding b = resultBindings.get(i);
            setText(b.name, item.name == null || item.name.trim().isEmpty() ? "图片 " + (i + 1) : item.name);
            setText(b.status, item.status == null || item.status.isEmpty() ? "排队中" : item.status);
            String detail = item.detail == null ? "" : item.detail;
            if (item.output != null) detail = detail.isEmpty() ? "已保存 · 查看对比" : detail + " · 查看对比";
            boolean count = item.total > 0 && ("超分中".equals(item.status) || "读取中".equals(item.status));
            if (count) detail += (detail.isEmpty() ? "" : " · ") + item.done + "/" + item.total + " 块";
            setText(b.detail, detail);
            b.detail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
            b.progress.setVisibility(count ? View.VISIBLE : View.GONE);
            if (count) {
                if (b.progress.getMax() != item.total) b.progress.setMax(item.total);
                if (b.progress.getProgress() != item.done) b.progress.setProgress(item.done);
            }
            int kind = item.output != null ? 1 : "失败".equals(item.status) ? 2
                    : "已取消".equals(item.status) ? 3 : 0;
            if (b.kind != kind) {
                b.kind = kind;
                b.status.setTextColor(kind == 1 ? GOOD : kind == 2 ? WARN : MUTED);
                b.status.setBackground(shape(kind == 1 ? GOOD_BG : kind == 2 ? WARN_BG : QUIET, Color.TRANSPARENT, 8));
            }
            if (!same(b.output, item.output) || !same(b.input, item.input)) {
                b.output = item.output;
                b.input = item.input;
                if (item.output == null) {
                    b.card.setBackground(shape(BG, LINE, 13));
                    b.card.setOnClickListener(null);
                    b.card.setClickable(false);
                    b.card.setFocusable(false);
                } else {
                    b.card.setBackground(ripple(BG, ACCENT, 13));
                    b.card.setFocusable(true);
                    b.card.setOnClickListener(v -> showPreview(b.input, b.output, b.name.getText().toString()));
                }
            }
        }
    }

    private void showPreview(Uri input, Uri output, String title) {
        if (input == null || output == null || isFinishing() || isDestroyed()) return;
        if (preview != null) preview.dialog.dismiss();
        LinearLayout content = stack();
        content.setPadding(dp(16), dp(10), dp(16), dp(8));
        CompareView picture = new CompareView(this);
        int height = getResources().getDisplayMetrics().heightPixels;
        picture.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(dp(132), Math.min(dp(448), (int)(height * 0.44f)))));
        content.addView(picture);
        ProgressBar busy = new ProgressBar(this);
        LinearLayout.LayoutParams busySize = new LinearLayout.LayoutParams(dp(28), dp(28));
        busySize.gravity = Gravity.CENTER_HORIZONTAL;
        busySize.topMargin = dp(8);
        busy.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        content.addView(busy, busySize);
        Button before = button("原图");
        Button after = button("超分图");
        add(content, pair(before, after), 8);
        TextView help = text("正在加载对比预览…", 12, MUTED, false);
        add(content, help, 7);
        paintButton(before, true, false, false);
        paintButton(after, true, true, false);
        AlertDialog d = new AlertDialog.Builder(this).setTitle(title).setView(content)
                .setPositiveButton("关闭", null).create();
        PreviewSession s = new PreviewSession(d, picture, before, after, busy, help);
        preview = s;
        before.setOnClickListener(v -> setPreviewSide(s, false));
        after.setOnClickListener(v -> setPreviewSide(s, true));
        d.setOnDismissListener(dialog -> {
            s.alive = false;
            picture.setBitmap(null);
            // Let the platform collect displayed Bitmaps after any RenderThread references finish.
            s.original = null;
            s.result = null;
            if (preview == s) preview = null;
        });
        d.show();
        Context context = getApplicationContext();
        WeakReference<MainActivity> owner = new WeakReference<>(this);
        WeakReference<PreviewSession> weak = new WeakReference<>(s);
        PREVIEWS.execute(() -> {
            PreviewSession current = weak.get();
            if (current == null || !current.alive) return;
            // Do not keep the dialog or Activity reachable from a long-running provider decode.
            current = null;
            Bitmap raw = loadPreview(context, input);
            PreviewSession afterRaw = weak.get();
            if (afterRaw == null || !afterRaw.alive) {
                if (raw != null) raw.recycle();
                return;
            }
            afterRaw = null;
            Bitmap enhanced = loadPreview(context, output);
            MAIN.post(() -> {
                MainActivity a = owner.get();
                PreviewSession q = weak.get();
                if (a == null || q == null || !q.alive || a.isDestroyed()) {
                    if (raw != null) raw.recycle();
                    if (enhanced != null) enhanced.recycle();
                    return;
                }
                q.original = raw;
                q.result = enhanced;
                q.busy.setVisibility(View.GONE);
                if (raw == null && enhanced == null) {
                    setText(q.help, "无法读取预览。可到系统相册查看已保存的文件。");
                } else if (raw == null || enhanced == null) {
                    setText(q.help, raw == null ? "原图暂不可读取。" : "超分图暂不可读取。");
                } else {
                    setText(q.help, "双指缩放，拖动查看，双击复位。预览不改变导出尺寸。");
                }
                a.setPreviewSide(q, enhanced != null);
            });
        });
    }

    private static Bitmap loadPreview(Context context, Uri uri) {
        try { return ImageIo.preview(context, uri, 1536); }
        catch (IOException | RuntimeException | OutOfMemoryError e) { return null; }
    }

    private void setPreviewSide(PreviewSession s, boolean enhanced) {
        s.picture.setBitmap(enhanced ? s.result : s.original);
        s.picture.setContentDescription(enhanced ? "超分结果预览" : "原图预览");
        paintButton(s.before, s.original == null, !enhanced, false);
        paintButton(s.after, s.result == null, enhanced, false);
        s.before.setSelected(!enhanced);
        s.after.setSelected(enhanced);
    }

    private static final class PreviewSession {
        final AlertDialog dialog;
        final CompareView picture;
        final Button before, after;
        final ProgressBar busy;
        final TextView help;
        Bitmap original, result;
        volatile boolean alive = true;
        PreviewSession(AlertDialog dialog, CompareView picture, Button before, Button after,
                       ProgressBar busy, TextView help) {
            this.dialog = dialog; this.picture = picture; this.before = before; this.after = after;
            this.busy = busy; this.help = help;
        }
    }

    /** Zoom/pan state is normalized so switching from input to output preserves the view. */
    private static final class CompareView extends View {
        private final Paint image = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint checker = new Paint();
        private final RectF destination = new RectF();
        private final GestureDetector tapDrag;
        private final ScaleGestureDetector pinch;
        private final int cell;
        private Bitmap bitmap;
        private float zoom = 1f, x = 0.5f, y = 0.5f;
        private boolean isPinching;

        CompareView(Context context) {
            super(context);
            setBackgroundColor(0xFF152723);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            cell = Math.max(6, Math.round(12 * getResources().getDisplayMetrics().density));
            tapDrag = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }
                @Override public boolean onDoubleTap(MotionEvent e) {
                    zoom = 1f; x = y = 0.5f; invalidate(); performClick(); return true;
                }
                @Override public boolean onScroll(MotionEvent first, MotionEvent last, float dx, float dy) {
                    if (bitmap == null || isPinching || last.getPointerCount() != 1) return false;
                    updateDestination();
                    if (destination.width() <= 0 || destination.height() <= 0) return false;
                    x += dx / destination.width(); y += dy / destination.height();
                    invalidate(); return true;
                }
            });
            pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                    isPinching = bitmap != null;
                    return isPinching;
                }
                @Override public void onScaleEnd(ScaleGestureDetector detector) { isPinching = false; }
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    if (bitmap == null) return false;
                    updateDestination();
                    if (destination.width() <= 0 || destination.height() <= 0) return false;
                    float focusX = detector.getFocusX(), focusY = detector.getFocusY();
                    float sourceX = (focusX - destination.left) / destination.width();
                    float sourceY = (focusY - destination.top) / destination.height();
                    zoom = Math.max(1f, Math.min(8f, zoom * detector.getScaleFactor()));
                    updateDestination();
                    x = sourceX - (focusX - getWidth() * 0.5f) / destination.width();
                    y = sourceY - (focusY - getHeight() * 0.5f) / destination.height();
                    invalidate(); return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
        }

        void setBitmap(Bitmap value) { bitmap = value; invalidate(); }
        @Override public boolean performClick() { super.performClick(); return true; }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (bitmap == null) return false;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            pinch.onTouchEvent(event);
            tapDrag.onTouchEvent(event);
            return true;
        }

        private void updateDestination() {
            int vw = getWidth(), vh = getHeight();
            if (bitmap == null || vw == 0 || vh == 0) { destination.setEmpty(); return; }
            float scale = Math.min(vw / (float)bitmap.getWidth(), vh / (float)bitmap.getHeight()) * zoom;
            float w = bitmap.getWidth() * scale, h = bitmap.getHeight() * scale;
            float minX = Math.min(0.5f, vw / (2f * w));
            float minY = Math.min(0.5f, vh / (2f * h));
            x = Math.max(minX, Math.min(1f - minX, x));
            y = Math.max(minY, Math.min(1f - minY, y));
            float l = vw * 0.5f - w * x, t = vh * 0.5f - h * y;
            destination.set(l, t, l + w, t + h);
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            if (bitmap == null) return;
            updateDestination();
            if (destination.isEmpty()) return;
            if (bitmap.hasAlpha()) {
                c.save();
                if (c.clipRect(destination)) {
                    int sx = Math.max(0, (int)destination.left / cell), sy = Math.max(0, (int)destination.top / cell);
                    int ex = Math.min(getWidth() / cell + 1, (int)Math.ceil(destination.right / cell));
                    int ey = Math.min(getHeight() / cell + 1, (int)Math.ceil(destination.bottom / cell));
                    for (int yy = sy; yy < ey; yy++) for (int xx = sx; xx < ex; xx++) {
                        checker.setColor(((xx + yy) & 1) == 0 ? 0xFFECF0EC : 0xFFCFDAD3);
                        c.drawRect(xx * cell, yy * cell, (xx + 1) * cell, (yy + 1) * cell, checker);
                    }
                }
                c.restore();
            }
            c.drawBitmap(bitmap, null, destination, image);
        }
    }

    private static final class PendingBinding {
        final LinearLayout row;
        final TextView label;
        PendingBinding(MainActivity a) {
            row = a.stack();
            row.setPadding(a.dp(9), a.dp(5), a.dp(9), a.dp(5));
            row.setBackground(a.shape(BG, Color.TRANSPARENT, 7));
            label = a.text("", 13, INK, false);
            label.setMaxLines(1);
            label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            a.add(row, label, 0);
        }
    }

    private static final class RowBinding {
        final LinearLayout card;
        final TextView name, status, detail;
        final ProgressBar progress;
        int kind = -1;
        Uri input, output;
        RowBinding(MainActivity a) {
            card = a.stack();
            card.setBackground(a.shape(BG, LINE, 13));
            card.setPadding(a.dp(11), a.dp(10), a.dp(11), a.dp(10));
            LinearLayout top = new LinearLayout(a);
            top.setGravity(Gravity.CENTER_VERTICAL);
            name = a.text("", 14, INK, true);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            status = a.text("", 12, MUTED, true);
            status.setPadding(a.dp(8), a.dp(4), a.dp(8), a.dp(4));
            LinearLayout.LayoutParams chip = new LinearLayout.LayoutParams(-2, -2);
            chip.leftMargin = a.dp(7);
            top.addView(status, chip);
            a.add(card, top, 0);
            detail = a.text("", 12, MUTED, false);
            a.add(card, detail, 4);
            progress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
            progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
            LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, a.dp(5));
            bar.topMargin = a.dp(7);
            card.addView(progress, bar);
        }
    }

    private static boolean same(Object a, Object b) { return a == b || (a != null && a.equals(b)); }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private static void setText(TextView target, String val) {
        if (!TextUtils.equals(target.getText(), val)) target.setText(val);
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private LinearLayout stack() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private void add(LinearLayout parent, View view, int margin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(margin);
        parent.addView(view, p);
    }

    private LinearLayout card() {
        LinearLayout l = stack();
        l.setBackground(shape(WHITE, LINE, 19));
        l.setPadding(dp(14), dp(13), dp(14), dp(15));
        return l;
    }

    private TextView section(String no, String label) {
        TextView tv = text(no + "  " + label, 18, INK, true);
        tv.setAccessibilityHeading(true);
        return tv;
    }

    private TextView text(String value, int size, int foreground, boolean strong) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextColor(foreground);
        t.setTextSize(size);
        t.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        t.setLineSpacing(dp(1), 1.0f);
        return t;
    }

    private Button button(String value) {
        Button b = new Button(this);
        b.setText(value);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setMinWidth(0);
        b.setPadding(dp(8), dp(7), dp(8), dp(7));
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setStateListAnimator(null);
        b.setBackgroundTintList(null);
        return b;
    }

    private LinearLayout pair(View first, View second) {
        LinearLayout row = new LinearLayout(this);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, -1, 1f);
        LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(0, -1, 1f);
        b.leftMargin = dp(7);
        row.addView(first, a);
        row.addView(second, b);
        return row;
    }

    private void paintButton(Button b, boolean disabled, boolean selected, boolean primary) {
        int mask = (disabled ? 1 : 0) | (selected ? 2 : 0) | (primary ? 4 : 0);
        if (Integer.valueOf(mask).equals(b.getTag())) return;
        b.setTag(mask);
        int bg = disabled ? QUIET : primary ? ACCENT : selected ? PALE : WHITE;
        int ink = disabled ? 0xFF566C68 : primary ? WHITE : selected ? ACCENT : INK;
        b.setEnabled(!disabled);
        b.setTextColor(ink);
        if (disabled) b.setBackground(shape(bg, LINE, 11));
        else b.setBackground(ripple(bg, primary ? WHITE : ACCENT, 11));
    }

    private GradientDrawable shape(int bg, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) d.setStroke(dp(1), stroke);
        return d;
    }

    private RippleDrawable ripple(int bg, int tint, int radius) {
        int alphaTint = (tint & 0x00FFFFFF) | 0x33000000;
        return new RippleDrawable(ColorStateList.valueOf(alphaTint),
                shape(bg, bg == ACCENT ? Color.TRANSPARENT : LINE, radius),
                shape(WHITE, Color.TRANSPARENT, radius));
    }

    private void roundedGradient(View view, int a, int b, int radius) {
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{a, b});
        bg.setCornerRadius(dp(radius));
        view.setBackground(bg);
    }
}
