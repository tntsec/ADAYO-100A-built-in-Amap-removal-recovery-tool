package com.apt90.navremove;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * 华阳100A内置高德地图移除恢复工具 2.1
 *
 * <p>打开 → 自动检测 ADB 连接 / /system/app/Navigation / 内部存储 amapauto9 是否存在；
 * 点「一键移除」→ 5 秒倒计时确认 → 走 adbd 通道（必要时用德赛方式开启无线 ADB）
 * → adb root → remount rw → 删除两处目录 → 提示是否重启。
 */
public class MainActivity extends Activity {

    private static final int REQ_STORAGE = 100;
    private static final String AMAP_PACKAGE = "com.autonavi.amapauto";
    /** 运行日志落盘文件（cache 目录）：闪退/被杀后下次启动仍能回看上次日志。 */
    private static final String LOG_FILE = "navremove_last.log";
    /** 内存里保留的最近日志（同步写入，不依赖 UI 线程）。 */
    private static final StringBuilder LOG_BUF = new StringBuilder();
    private static final int LOG_BUF_MAX = 256 * 1024;
    private static final Object LOG_LOCK = new Object();
    /** 上次/本次运行的日志文件（cache 目录）。 */
    private static File lastLogFile;
    private static final int CONFIRM_SECONDS = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView tvAdbState;
    private TextView tvPkgState;
    private TextView tvPkgPath;
    private TextView tvNavState;
    private TextView tvAmapState;
    private TextView tvLog;
    private TextView btnRemove;
    private TextView btnRefresh;
    private TextView btnRestore;
    private TextView btnExit;
    private TextView btnReboot;

    private CountDownTimer confirmTimer;
    private boolean running;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        installCrashLogger();
        setContentView(R.layout.activity_main);

        tvAdbState = findViewById(R.id.tv_adb_state);
        tvPkgState = findViewById(R.id.tv_pkg_state);
        tvPkgPath = findViewById(R.id.tv_pkg_path);
        tvNavState = findViewById(R.id.tv_nav_state);
        tvAmapState = findViewById(R.id.tv_amap_state);
        tvLog = findViewById(R.id.tv_log);
        btnRemove = findViewById(R.id.btn_remove);
        btnRefresh = findViewById(R.id.btn_refresh);
        btnRestore = findViewById(R.id.btn_restore);
        btnExit = findViewById(R.id.btn_exit);
        btnReboot = findViewById(R.id.btn_reboot);

        tvLog.setMovementMethod(new android.text.method.ScrollingMovementMethod());

        btnRemove.setOnClickListener(v -> showConfirm());
        btnRestore.setOnClickListener(v -> showRestoreConfirm());
        btnRefresh.setOnClickListener(v -> refreshStatus());
        btnExit.setOnClickListener(v -> exitApp());
        btnReboot.setOnClickListener(v -> confirmReboot());

        requestStorageIfNeeded();
        refreshStatus();
        showLastLogIfAny();
    }

    /** 把「上次运行的日志」显示出来：如果是中途闪退，这里能看到挂在哪一步。 */
    private void showLastLogIfAny() {
        try {
            File f = new File(getCacheDir(), LOG_FILE);
            if (f.isFile() && f.length() > 0) {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] b = new byte[(int) Math.min(f.length(), LOG_BUF_MAX)];
                int off = 0;
                int n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) {
                    off += n;
                }
                in.close();
                if (off > 0) {
                    String text = "[上次运行日志]\n" + new String(b, 0, off, "UTF-8");
                    synchronized (LOG_LOCK) {
                        LOG_BUF.setLength(0);
                        LOG_BUF.append(text);
                    }
                    tvLog.setTextColor(getResources().getColor(R.color.muted));
                    refreshLogView();
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 未捕获异常记录到内存+文件，方便定位是哪一步导致闪退。 */
    private void installCrashLogger() {
        lastLogFile = new File(getCacheDir(), LOG_FILE);
        lastLogFile.delete();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                synchronized (LOG_LOCK) {
                    LOG_BUF.append("\n!!! 未捕获异常 ").append(t.getName()).append(": ").append(e).append("\n");
                    for (StackTraceElement el : e.getStackTrace()) {
                        LOG_BUF.append("    at ").append(el).append("\n");
                    }
                    writeLogFileLocked();
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) {
                prev.uncaughtException(t, e);
            }
        });
    }

    /** 追加一行日志：同步写内存与文件，并异步刷新界面（不依赖 UI 线程存活）。 */
    private void appendLog(String line) {
        synchronized (LOG_LOCK) {
            LOG_BUF.append(line).append('\n');
            if (LOG_BUF.length() > LOG_BUF_MAX) {
                LOG_BUF.delete(0, LOG_BUF.length() - LOG_BUF_MAX);
            }
            try {
                if (lastLogFile != null) {
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(lastLogFile, true);
                    fos.write((line + "\n").getBytes("UTF-8"));
                    fos.close();
                }
            } catch (Throwable ignored) {
            }
        }
        refreshLogView();
    }

    private void writeLogFileLocked() {
        try {
            if (lastLogFile != null) {
                java.io.FileOutputStream fos = new java.io.FileOutputStream(lastLogFile, false);
                fos.write(LOG_BUF.toString().getBytes("UTF-8"));
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private void refreshLogView() {
        final String text;
        synchronized (LOG_LOCK) {
            text = LOG_BUF.toString();
        }
        ui.post(() -> {
            tvLog.setTextColor(getResources().getColor(R.color.text));
            tvLog.setText(text);
        });
    }

    private static final class LogSink implements Log {
        private final MainActivity a;

        LogSink(MainActivity a) {
            this.a = a;
        }

        @Override
        public void line(String msg) {
            a.appendLog(msg);
        }
    }

    @Override
    protected void onDestroy() {
        if (confirmTimer != null) {
            confirmTimer.cancel();
            confirmTimer = null;
        }
        super.onDestroy();
    }

    // ---------- 自动检测 ----------

    private boolean hasStoragePermission() {
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageIfNeeded() {
        if (!hasStoragePermission()) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            refreshStatus();
        }
    }

    private void refreshStatus() {
        setState(tvAdbState, "检测中…", R.color.muted);
        setState(tvPkgState, "检测中…", R.color.muted);
        tvPkgPath.setVisibility(View.GONE);
        setState(tvNavState, "检测中…", R.color.muted);
        setState(tvAmapState, "检测中…", R.color.muted);

        new Thread(() -> {
            final boolean adb = WirelessAdb.adbUsable(this);
            final String nav = dirState(Remover.NAV_DIR, adb);
            final String amap = dirState(Remover.AMAP_DIR, adb);
            // 高德是否安装 + 安装目录（pm path 输出 package:/system/app/Navigation/Navigation.apk）
            boolean installed = false;
            StringBuilder paths = new StringBuilder();
            if (adb) {
                String pp = AdbShell.exec(this, "pm path " + AMAP_PACKAGE + " 2>&1");
                if (pp != null && !pp.startsWith("无法以 shell 身份执行")) {
                    for (String line : pp.split("\n")) {
                        String t = line.trim();
                        if (t.startsWith("package:")) {
                            installed = true;
                            if (paths.length() > 0) {
                                paths.append("\n");
                            }
                            paths.append(t.substring("package:".length()));
                        }
                    }
                }
                // pm 没登记但系统目录里已有 APK（例如恢复后还没重启）
                if (!installed) {
                    String f = AdbShell.exec(this,
                            "[ -e '" + Remover.NAV_DIR + "/Navigation.apk' ] && echo "
                                    + Remover.NAV_DIR + "/Navigation.apk");
                    String t = f == null ? "" : f.trim();
                    if (t.startsWith("/")) {
                        paths.append(t).append("（文件在但未安装，可能需重启）");
                    }
                }
            }
            final boolean fInstalled = installed;
            final String fPath = paths.toString().trim();
            ui.post(() -> {
                setState(tvAdbState,
                        adb ? "已连接 (127.0.0.1:" + WirelessAdb.PORT + ")" : "未连接",
                        adb ? R.color.success : R.color.warn);
                if (!adb) {
                    setState(tvPkgState, "未知（ADB 未连接）", R.color.muted);
                } else {
                    setState(tvPkgState, fInstalled ? "已安装" : "未安装",
                            fInstalled ? R.color.success : R.color.muted);
                }
                if (fPath.isEmpty()) {
                    tvPkgPath.setVisibility(View.GONE);
                } else {
                    tvPkgPath.setText("安装目录：" + fPath);
                    tvPkgPath.setVisibility(View.VISIBLE);
                }
                setState(tvNavState, nav, stateColor(nav));
                setState(tvAmapState, amap, stateColor(amap));
            });
        }, "nav-detect").start();
    }

    private int stateColor(String state) {
        if ("存在".equals(state)) {
            return R.color.warn;
        }
        if ("不存在".equals(state)) {
            return R.color.muted;
        }
        return R.color.danger;
    }

    private void setState(TextView tv, String text, int colorRes) {
        tv.setText(text);
        tv.setTextColor(getResources().getColor(colorRes));
    }

    /** 目录状态：本地直读优先，权限/位置不允许时退回 adbd shell。 */
    private String dirState(String path, boolean adb) {
        boolean needStorage = path.startsWith("/storage/");
        if (!needStorage || hasStoragePermission()) {
            try {
                if (new File(path).exists()) {
                    return "存在";
                }
            } catch (Exception ignored) {
            }
        }
        if (adb) {
            String s = shellExists(path);
            if (s != null) {
                return s;
            }
        }
        if (needStorage && !hasStoragePermission()) {
            return "需要存储权限";
        }
        return "不存在";
    }

    private String shellExists(String path) {
        String out = AdbShell.exec(this, "ls -d '" + path + "' 2>&1");
        if (out == null || out.startsWith("无法以 shell 身份执行")) {
            return null;
        }
        String l = out.toLowerCase();
        if (l.contains("no such file")) {
            return "不存在";
        }
        if (l.contains("permission denied")) {
            return null;
        }
        return out.contains(path) ? "存在" : "不存在";
    }

    // ---------- 一键移除（5 秒倒计时确认） ----------

    private void showConfirm() {
        if (running) {
            toast("正在执行，请稍候…");
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("警告");
        b.setMessage("本程序用于移除华阳100A内置高德地图，实现自由安装地图；安波福无需使用");
        b.setCancelable(false);
        b.setNegativeButton("拒绝", (d, w) -> exitApp());
        b.setPositiveButton("同意 (" + CONFIRM_SECONDS + ")", null);
        final AlertDialog dlg = b.create();
        dlg.setCanceledOnTouchOutside(false);
        dlg.show();

        final Button agree = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        agree.setEnabled(false);
        agree.setOnClickListener(v -> {
            dlg.dismiss();
            startRemove();
        });

        confirmTimer = new CountDownTimer(CONFIRM_SECONDS * 1000L, 1000) {
            @Override
            public void onTick(long ms) {
                int sec = (int) Math.max(1, (ms + 999) / 1000);
                agree.setText("同意 (" + sec + ")");
            }

            @Override
            public void onFinish() {
                agree.setEnabled(true);
                agree.setText("同意");
            }
        }.start();
    }

    private void startRemove() {
        if (running) {
            return;
        }
        running = true;
        synchronized (LOG_LOCK) {
            LOG_BUF.setLength(0);
            if (lastLogFile != null) {
                lastLogFile.delete();
            }
        }
        tvLog.setText("");
        btnRemove.setEnabled(false);
        btnRemove.setAlpha(0.5f);

        final Log sink = new LogSink(this);
        new Thread(() -> {
            sink.line("开始执行移除流程…");
            final Remover.Outcome o = Remover.run(this, sink);
            ui.post(() -> {
                running = false;
                btnRemove.setEnabled(true);
                btnRemove.setAlpha(1f);
                refreshStatus();
                if (o.removedOk) {
                    askReboot(o.report, "移除完成");
                } else {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("移除未完成")
                            .setMessage(o.failReason + "\n\n详见下方日志。")
                            .setPositiveButton("知道了", null)
                            .show();
                }
            });
        }, "nav-remove").start();
    }

    private void askReboot(String report, String title) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(report + "\n\n请立即重启车机，重启后恢复才会生效。是否现在重启？")
                .setPositiveButton("确定重启", (d, w) -> doReboot())
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 「重启车机」按钮：二次确认后立即重启。 */
    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("重启车机")
                .setMessage("确定立即重启车机？")
                .setPositiveButton("确定重启", (d, w) -> doReboot())
                .setNegativeButton("取消", null)
                .show();
    }

    private void doReboot() {
        new Thread(() -> Remover.reboot(this, new LogSink(this)), "nav-reboot").start();
    }

    // ---------- 一键恢复（5 秒倒计时确认 → 前置检查 → 扫码上传） ----------

    /** 点「一键恢复」先弹 5 秒倒计时确认（同意/拒绝），同意后才进入前置检查与扫码上传。 */
    private void showRestoreConfirm() {
        if (running) {
            toast("正在执行，请稍候…");
            return;
        }
        if (confirmTimer != null) {
            confirmTimer.cancel();
            confirmTimer = null;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("一键恢复 · 请确认");
        b.setMessage("华阳100A想用原厂地图，安装90APT高德7.1.7地图即可，无需使用此功能恢复，"
                + "此功能仅为了打脸车圈内某脚本恢复原厂功能，雕虫小技天天跳的不行，"
                + "恢复个原厂地图都能拿来吹牛逼真是服了，特开发一键恢复功能。");
        b.setCancelable(false);
        b.setNegativeButton("拒绝", null);
        b.setPositiveButton("同意 (" + CONFIRM_SECONDS + ")", null);
        final AlertDialog dlg = b.create();
        dlg.setCanceledOnTouchOutside(false);
        // 倒计时期间屏蔽返回键与「拒绝」，5 秒到才允许选择
        dlg.setOnKeyListener((d, keyCode, event) ->
                keyCode == android.view.KeyEvent.KEYCODE_BACK && event.getAction() == android.view.KeyEvent.ACTION_DOWN);
        dlg.show();

        final Button agree = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        final Button refuse = dlg.getButton(AlertDialog.BUTTON_NEGATIVE);
        agree.setEnabled(false);
        refuse.setEnabled(false);
        agree.setOnClickListener(v -> {
            if (confirmTimer != null) {
                confirmTimer.cancel();
                confirmTimer = null;
            }
            dlg.dismiss();
            checkBeforeRestore();
        });
        refuse.setOnClickListener(v -> {
            if (confirmTimer != null) {
                confirmTimer.cancel();
                confirmTimer = null;
            }
            dlg.dismiss();
        });

        confirmTimer = new CountDownTimer(CONFIRM_SECONDS * 1000L, 1000) {
            @Override
            public void onTick(long ms) {
                int sec = (int) Math.max(1, (ms + 999) / 1000);
                agree.setText("同意 (" + sec + ")");
            }

            @Override
            public void onFinish() {
                agree.setEnabled(true);
                agree.setText("同意");
                refuse.setEnabled(true);
            }
        }.start();
    }

    // ---------- 一键恢复（扫码上传 + 按原权限还原） ----------

    /**
     * 点「一键恢复」先检查：{@code /system/app/Navigation} 与内部存储 {@code amapauto9}
     * 必须都不存在，才允许进入恢复流程；任一存在则弹窗拒绝。
     */
    private void checkBeforeRestore() {
        if (running) {
            toast("正在执行，请稍候…");
            return;
        }
        btnRestore.setEnabled(false);
        btnRestore.setAlpha(0.5f);
        new Thread(() -> {
            final String reason = RestoreRunner.precheck(this, new LogSink(this));
            ui.post(() -> {
                btnRestore.setEnabled(true);
                btnRestore.setAlpha(1f);
                if (reason != null) {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("无法恢复")
                            .setMessage(reason)
                            .setPositiveButton("知道了", null)
                            .show();
                } else {
                    showRestoreDialog();
                }
            });
        }, "nav-precheck").start();
    }

    private RestoreServer restoreServer;
    private AlertDialog restoreDialog;
    private TextView restoreStateView;
    private final Runnable pollRestore = new Runnable() {
        @Override
        public void run() {
            if (restoreDialog == null || !restoreDialog.isShowing()) {
                return;
            }
            String err = RestoreServer.getStartError();
            if (err != null) {
                restoreDialog.dismiss();
                stopRestoreServer();
                toast(err);
                return;
            }
            if (restoreStateView != null) {
                restoreStateView.setText(RestoreServer.status());
            }
            if (RestoreServer.isZipReady()) {
                final File zip = RestoreServer.takeZip();
                restoreDialog.dismiss();
                stopRestoreServer();
                startRestore(zip);
                return;
            }
            ui.postDelayed(this, 600);
        }
    };

    private void showRestoreDialog() {
        if (running) {
            toast("正在执行，请稍候…");
            return;
        }
        String ip = NetUtil.ipv4(this);
        if (ip == null || ip.isEmpty()) {
            toast("未检测到网络连接，请先打开车机 Wi-Fi 或热点");
            return;
        }
        if (restoreServer == null || !restoreServer.isAlive()) {
            RestoreServer s = new RestoreServer(this);
            try {
                // 同步绑定：从 8082 起找第一个空闲端口（被占用自动顺延）
                s.bind();
            } catch (Exception e) {
                toast("HTTP 服务启动失败（" + RestoreServer.PORT_START + "–"
                        + (RestoreServer.PORT_START + RestoreServer.PORT_TRIES - 1)
                        + " 端口均被占用）：" + e.getMessage());
                return;
            }
            restoreServer = s;
            restoreServer.start();
        }
        RestoreServer.setLastResult("等待上传 华阳100A内置高德.zip");

        String url = "http://" + ip + ":" + RestoreServer.getBoundPort() + "/";

        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int sw = Math.min(dm.widthPixels, dm.heightPixels);
        int sh = Math.max(dm.widthPixels, dm.heightPixels);

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int p = Math.max(10, (int) (12 * dm.density));
        box.setPadding(p, p, p, p);
        box.setGravity(android.view.Gravity.CENTER_HORIZONTAL);

        TextView tip = new TextView(this);
        tip.setText("请用手机浏览器扫码\n上传「华阳100A内置高德.zip」");
        tip.setTextSize(13);
        tip.setTextColor(getResources().getColor(R.color.text));
        tip.setGravity(android.view.Gravity.CENTER);
        box.addView(tip);

        // 二维码自适应尺寸：按屏幕可用宽高算，避免被对话框/屏幕裁掉。
        // 车机横屏/小屏分辨率差异大（如 1280x480 或 1024x600）：取「屏宽 ~50%」「屏高 ~40%」
        // 与 320dp 上限三者的最小值（像素），再换算回 dp 并保证不小于 120dp。
        int availW = (int) (sw * 0.50f);
        int availH = (int) (sh * 0.40f);
        int density = Math.max(1, (int) dm.density);
        int qrPxTmp = Math.min(320 * density, Math.min(availW, availH));
        qrPxTmp = Math.max(120 * density, qrPxTmp);
        final int qrPx = qrPxTmp;
        android.widget.ImageView qr = new android.widget.ImageView(this);
        qr.setAdjustViewBounds(true);
        qr.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        android.graphics.Bitmap qrBmp = QrUtil.encode(url, Math.min(900, Math.max(520, qrPx)));
        if (qrBmp != null) {
            qr.setImageBitmap(qrBmp);
        }
        box.addView(qr, new android.widget.LinearLayout.LayoutParams(qrPx, qrPx));

        TextView urlView = new TextView(this);
        urlView.setText(url);
        urlView.setTextSize(12);
        urlView.setTextColor(getResources().getColor(R.color.accent));
        urlView.setGravity(android.view.Gravity.CENTER);
        box.addView(urlView);

        restoreStateView = new TextView(this);
        restoreStateView.setTextSize(13);
        restoreStateView.setTextColor(getResources().getColor(R.color.muted));
        restoreStateView.setGravity(android.view.Gravity.CENTER);
        box.addView(restoreStateView);

        restoreDialog = new AlertDialog.Builder(this)
                .setTitle("一键恢复 · 扫码上传")
                .setView(box)
                .setNegativeButton("取消", (d, w) -> stopRestoreServer())
                .create();
        restoreDialog.setCanceledOnTouchOutside(false);
        restoreDialog.show();
        // 弹窗打开后按「窗口可用高度 - 其余内容」再收紧一次，彻底避免二维码被遮挡/裁切
        restoreDialog.getWindow().getDecorView().post(() -> {
            try {
                android.view.View content = restoreDialog.findViewById(
                        android.R.id.content);
                if (content == null) {
                    return;
                }
                int maxH = content.getHeight();
                if (maxH <= 0) {
                    return;
                }
                int usedH = tip.getHeight() + urlView.getHeight();
                if (restoreStateView != null) {
                    usedH += restoreStateView.getHeight();
                }
                int fit = maxH - usedH - 4 * p - p;
                if (fit > 0 && fit < qrPx) {
                    android.view.ViewGroup.LayoutParams lp = qr.getLayoutParams();
                    lp.width = fit;
                    lp.height = fit;
                    qr.setLayoutParams(lp);
                }
            } catch (Throwable ignored) {
            }
        });

        ui.postDelayed(pollRestore, 600);
    }

    private void stopRestoreServer() {
        if (restoreServer != null) {
            restoreServer.shutdown();
            restoreServer = null;
        }
    }

    private void startRestore(final File zip) {
        if (running) {
            return;
        }
        running = true;
        synchronized (LOG_LOCK) {
            LOG_BUF.setLength(0);
            if (lastLogFile != null) {
                lastLogFile.delete();
            }
        }
        tvLog.setText("");
        btnRestore.setEnabled(false);
        btnRestore.setAlpha(0.5f);

        final Log sink = new LogSink(this);
        new Thread(() -> {
            sink.line("开始执行恢复流程…");
            final RestoreRunner.Outcome o = RestoreRunner.run(this, zip, sink);
            ui.post(() -> {
                running = false;
                btnRestore.setEnabled(true);
                btnRestore.setAlpha(1f);
                refreshStatus();
                if (o.restoredOk) {
                    askReboot(o.report, "恢复完成");
                } else {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("恢复未完成")
                            .setMessage(o.failReason + "\n\n详见下方日志。")
                            .setPositiveButton("知道了", null)
                            .show();
                }
            });
        }, "nav-restore").start();
    }

    // ---------- 退出 ----------

    private void exitApp() {
        if (confirmTimer != null) {
            confirmTimer.cancel();
            confirmTimer = null;
        }
        finishAffinity();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
