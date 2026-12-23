// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.updater;

import ai.sol.next.os.SolPatchTransfer;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Optional, user-initiated migration for public installations that predate in-app patches. */
@SuppressWarnings("deprecation")
public final class UpdateActivity extends Activity {
    private static final String TARGET = "ai.sol.next";
    private static final int FIRST_PATCH_BUILD = 1064;
    private static final int INK = 0xff122a28, MUTED = 0xff536961, GREEN = 0xff00694e;
    private static final int BG = 0xfff4f7f5, ERROR = 0xffaa3820, WHITE = 0xffffffff;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private TextView version, status, detail;
    private Button action, cancel;
    private ProgressBar indicator;
    private File ready;
    private boolean busy, requestingPermission, installing;
    private volatile boolean cancelled, closed;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ready = UpdateProvider.verified(this);
        buildLayout();
        check(false);
    }

    @Override protected void onResume() {
        super.onResume();
        if (busy) return;
        if (requestingPermission || installing) {
            requestingPermission = false;
            installing = false;
            // Always require a fresh tap before starting the system installer.
            check(false);
        }
    }

    @Override protected void onDestroy() {
        closed = cancelled = true;
        super.onDestroy();
    }

    private static void require(boolean valid, String message) throws IOException {
        if (!valid) throw new IOException(message);
    }

    private static Signature signer(PackageInfo info) throws IOException {
        require(info != null && info.signingInfo != null && !info.signingInfo.hasMultipleSigners(),
                "无法验证应用签名，已停止更新。");
        Signature[] signers = info.signingInfo.getApkContentsSigners();
        require(signers != null && signers.length == 1, "未找到有效的发布签名。");
        return signers[0];
    }

    private static boolean lineageIncludes(PackageInfo info, Signature expected) throws IOException {
        if (signer(info).equals(expected)) return true;
        Signature[] history = info.signingInfo.getSigningCertificateHistory();
        return history != null && Arrays.asList(history).contains(expected);
    }

    private static void checkPackage(PackageInfo info) throws IOException {
        require(info != null && TARGET.equals(info.packageName) && info.applicationInfo != null &&
                (info.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0,
                "仅支持 codex go 公开正式版，请核对来源。");
    }

    private static void requireArm64(File apk) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith("lib/arm64-v8a/") && name.endsWith(".so")) return;
            }
        }
        throw new IOException("未检测到 ARM64 组件，请使用与设备匹配的正式安装包。");
    }

    private PackageInfo installed() throws IOException {
        require(Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a"),
                "此助手仅适用于支持 ARM64 的安卓手机。");
        try {
            PackageManager pm = getPackageManager();
            PackageInfo current = pm.getPackageInfo(TARGET, PackageManager.GET_SIGNING_CERTIFICATES);
            PackageInfo helper = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            checkPackage(current);
            require(lineageIncludes(helper, signer(current)), "当前应用与更新助手的签名不匹配，已停止更新。");
            require(current.getLongVersionCode() > 0 && current.getLongVersionCode() <= Integer.MAX_VALUE,
                    "无法识别当前版本。");
            requireArm64(new File(current.applicationInfo.publicSourceDir));
            return current;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException("未找到 codex go 公开正式版。私测版和开发版请沿用原渠道更新。");
        }
    }

    private PackageInfo verify(File file, PackageInfo current) throws IOException {
        PackageManager pm = getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        checkPackage(archive);
        try {
            PackageInfo helper = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            require(signer(archive).equals(signer(helper)) && lineageIncludes(archive, signer(current)),
                    "更新签名不匹配，已拒绝安装。");
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException("无法验证助手签名。");
        }
        require(archive.getLongVersionCode() >= FIRST_PATCH_BUILD &&
                archive.getLongVersionCode() > current.getLongVersionCode(), "更新包版本过旧，请重新检查。");
        requireArm64(file);
        return archive;
    }

    private void check(boolean openInstaller) {
        busy = true;
        show("正在核对版本", "仅检查本机的 codex go 公开正式版。", false, null, null);
        WORKER.execute(() -> {
            try {
                PackageInfo current = installed();
                int code = (int) current.getLongVersionCode();
                runOnUiThread(() -> version.setText("已安装   " + current.versionName + "   ·   " + code));
                if (ready.isFile()) {
                    PackageInfo next = null;
                    try {
                        next = verify(ready, current);
                    } catch (IOException | RuntimeException invalid) {
                        ready.delete();
                        if (openInstaller) throw invalid;
                    }
                    if (next != null) {
                        long target = next.getLongVersionCode();
                        result(() -> installCard(target, openInstaller));
                        return;
                    }
                }
                if (code >= FIRST_PATCH_BUILD) {
                    result(() -> show("已支持应用内补丁更新", "后续直接在 codex go 内检查更新即可。现在可以卸载本助手。",
                            false, "完成", v -> finish()));
                } else {
                    result(() -> show("直接升级到 codex go",
                            "若旧版已在自动下载，请先暂停，避免重复消耗流量。跨版较大时可能接近完整包大小，建议先切换到 Wi-Fi。",
                            false, "检查并下载补丁", v -> fetch()));
                }
            } catch (Exception e) {
                failure(e);
            }
        });
    }

    private void fetch() {
        busy = true;
        cancelled = false;
        show("正在准备", "正在检查本机安装包。", false, null, null);
        indicator.setIndeterminate(true);
        indicator.setVisibility(View.VISIBLE);
        cancel.setText("取消更新");
        cancel.setEnabled(true);
        cancel.setVisibility(View.VISIBLE);
        WORKER.execute(() -> {
            File output = null;
            try {
                PackageInfo current = installed();
                File directory = new File(getCacheDir(), "transfer");
                require(directory.isDirectory() || directory.mkdirs(), "无法创建缓存，请检查可用空间。");
                output = SolPatchTransfer.fetch(new File(current.applicationInfo.publicSourceDir),
                        (int) current.getLongVersionCode(), directory, new Progress());
                require(!cancelled, "已取消。");
                require(output != null && output.isFile() &&
                        output.getCanonicalPath().startsWith(directory.getCanonicalPath() + File.separator),
                        "未找到生成的更新包，请重新检查。");
                PackageInfo latest = installed();
                require(latest.getLongVersionCode() == current.getLongVersionCode(),
                        "手机上的版本已经变化，请重新检查。");
                long target = verify(output, latest).getLongVersionCode();
                require(!cancelled, "已取消。");
                require(output.renameTo(ready), "无法保存更新包，请检查可用空间。");
                result(() -> {
                    if (cancelled) {
                        ready.delete();
                        check(false);
                    } else {
                        installCard(target, false);
                    }
                });
            } catch (Exception e) {
                if (cancelled) result(() -> check(false));
                else failure(e);
            } finally {
                if (output != null) output.delete();
            }
        });
    }

    private final class Progress implements SolPatchTransfer.Listener {
        private String lastPhase = "";
        private long last;
        @Override public boolean cancelled() { return cancelled || closed; }
        @Override public void progress(String phase, long bytes, long total) {
            long now = SystemClock.elapsedRealtime();
            if (phase.equals(lastPhase) && now - last < 120 && bytes != total) return;
            last = now;
            lastPhase = phase;
            runOnUiThread(() -> {
                if (cancelled() || !busy) return;
                status.setText(phase);
                boolean working = "合成安装包".equals(phase) || "校验更新".equals(phase);
                indicator.setIndeterminate(total <= 0 || working);
                if (working) {
                    detail.setText("正在手机上处理，请保持本页打开。");
                } else if (total > 0) {
                    int percent = (int) Math.max(0, Math.min(100, bytes * 100.0 / total));
                    indicator.setProgress(percent);
                    detail.setText(String.format(Locale.CHINA, "%.1f / %.1f MiB    ·    %d%%",
                            bytes / 1048576.0, total / 1048576.0, percent));
                } else {
                    detail.setText("请保持本页打开，完成后将由你确认安装。");
                }
            });
        }
    }

    private void result(Runnable task) {
        runOnUiThread(() -> {
            if (closed) return;
            busy = false;
            task.run();
        });
    }

    private void failure(Exception e) {
        String raw = e.getMessage();
        String hint = e instanceof IOException && raw != null && raw.length() <= 130
                && raw.matches(".*[\\u4e00-\\u9fff].*") && !raw.contains("/") ? raw
                : "请检查网络和手机的可用空间，再试一次。也可以从官网获取完整安装包。";
        result(() -> show("暂时无法更新", hint, true, "重新检查", v -> check(false)));
    }

    private void installCard(long code, boolean openInstaller) {
        boolean granted = getPackageManager().canRequestPackageInstalls();
        show("版本 " + code + " 已通过校验",
                granted ? "点击下方按钮，在 Android 安装界面确认更新。"
                        : "请在系统设置中允许此助手安装应用，返回后再确认安装。更新完成后可关闭授权或卸载助手。",
                false, granted ? "前往系统安装" : "允许安装应用", v -> {
                    if (getPackageManager().canRequestPackageInstalls()) {
                        check(true);
                    } else {
                        try {
                            requestingPermission = true;
                            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (RuntimeException e) {
                            requestingPermission = false;
                            failure(new IOException("请打开系统设置，在“安装未知应用”中允许 codex go 更新助手。"));
                        }
                    }
                });
        if (granted && openInstaller) {
            try {
                installing = true;
                startActivity(new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(UpdateProvider.URI, UpdateProvider.MIME)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (RuntimeException e) {
                installing = false;
                failure(new IOException("未能打开系统安装器，请检查设备的安装限制。"));
            }
        }
    }

    private void show(String heading, String hint, boolean error, String button, View.OnClickListener click) {
        status.setText(heading);
        status.setTextColor(error ? ERROR : INK);
        detail.setText(hint);
        action.setVisibility(button == null ? View.GONE : View.VISIBLE);
        action.setText(button);
        action.setOnClickListener(click);
        cancel.setVisibility(View.GONE);
        indicator.setVisibility(View.GONE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(margin);
        parent.addView(child, p);
    }

    private TextView label(LinearLayout parent, String value, int size, int color, boolean bold, int margin) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setLineSpacing(dp(3), 1f);
        label.setIncludeFontPadding(false);
        add(parent, label, margin);
        return label;
    }

    private Button button(LinearLayout parent, boolean primary) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(primary ? WHITE : GREEN);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x336ecfac),
                rounded(primary ? GREEN : BG, 17), null));
        button.setStateListAnimator(null);
        button.setPadding(dp(12), dp(14), dp(12), dp(14));
        button.setMinHeight(dp(54));
        add(parent, button, 20);
        return button;
    }

    private void buildLayout() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(36), dp(22), dp(32));
        // Limit line length on tablets and landscape displays.
        FrameLayout frame = new FrameLayout(this);
        frame.addView(page, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        frame.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int padding = Math.max(dp(22), (r - l - dp(480)) / 2);
            if (page.getPaddingLeft() != padding)
                page.setPadding(padding, dp(36), padding, dp(32));
        });
        scroll.addView(frame);

        LinearLayout banner = new LinearLayout(this);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView icon = new android.widget.ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        banner.addView(icon, new LinearLayout.LayoutParams(dp(37), dp(37)));
        TextView name = label(banner, "codex go", 21, INK, true, 0);
        name.setPadding(dp(11), 0, 0, 0);
        add(page, banner, 0);
        label(page, "补丁更新助手", 29, INK, true, 32);
        label(page, "复用手机里现有的安装包，只下载需要补充的内容。",
                15, MUTED, false, 10);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(WHITE, 23));
        card.setPadding(dp(20), dp(22), dp(20), dp(21));
        add(page, card, 24);
        version = label(card, "codex go   ·   ARM64", 14, GREEN, true, 0);
        status = label(card, "", 20, INK, true, 12);
        indicator = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        indicator.setProgressTintList(android.content.res.ColorStateList.valueOf(GREEN));
        indicator.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(GREEN));
        add(card, indicator, 14);
        detail = label(card, "", 15, MUTED, false, 10);
        action = button(card, true);
        cancel = button(card, false);
        cancel.setOnClickListener(v -> {
            cancelled = true;
            cancel.setEnabled(false);
            cancel.setText("正在取消…");
            detail.setText("正在停止更新，不会安装。");
        });
        label(page, "下载与隐私", 15, INK, true, 24);
        label(page, "移动数据可能产生费用。请预留存放完整安装包的空间，下载后由你确认安装。"
                + "\n\n只使用应用安装包进行比对，不读取聊天、账号或个人文件。更新后可卸载此助手。",
                14, MUTED, false, 8);
        setContentView(scroll);
    }
}
