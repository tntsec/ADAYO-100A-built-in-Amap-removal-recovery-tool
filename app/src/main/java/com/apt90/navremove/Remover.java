package com.apt90.navremove;

import android.content.Context;

/**
 * 移除流程：确保 ADB → (不提权) pm clear 清数据 + pm uninstall 尝试卸载 →
 * 卸载失败（或系统目录仍在）才 adb root → 系统分区 remount rw → 删除 Navigation / amapauto9。
 *
 * <p>全程走本机 adbd 通道（{@link AdbShell}），在后台线程调用。
 */
final class Remover {

    /** 高德车机版包名。 */
    private static final String AMAP_PACKAGE = "com.autonavi.amapauto";
    /** 华阳车机内置高德的系统目录（用户明确指定）。 */
    static final String NAV_DIR = "/system/app/Navigation";
    /** 内部存储里的高德数据目录。 */
    static final String AMAP_DIR = "/storage/emulated/0/amapauto9";
    /** 上面路径的真实 inode 位置（/storage/emulated/0 是它的视图）。 */
    private static final String AMAP_REAL = "/data/media/0/amapauto9";

    static final class Outcome {
        boolean adbOk;
        boolean rootOk;
        boolean remountOk;
        boolean removedOk;
        String report = "";
        String failReason = "";
    }

    private Remover() {
    }

    /** 一键移除主流程（阻塞，调用方须在后台线程）。 */
    static Outcome run(Context ctx, Log log) {
        Outcome o = new Outcome();

        // ---------- 1. 确保 ADB 连接 ----------
        if (WirelessAdb.adbUsable(ctx)) {
            log.line("ADB 已连接（127.0.0.1:" + WirelessAdb.PORT + "）");
        } else if (!WirelessAdb.enable(ctx, log)) {
            o.failReason = "无法连接 ADB";
            return o;
        }
        o.adbOk = true;

        // ---------- 2. 提权前：先清除高德数据并尝试卸载 ----------
        boolean uninstalled = clearAndTryUninstall(ctx, log);

        // ---------- 3. 无法卸载（或系统目录仍在）才 adb root ----------
        boolean navExists = pathExists(ctx, NAV_DIR);
        int uid = uidOf(ctx);
        boolean needRoot = !uninstalled || navExists;
        if (needRoot) {
            if (uid == 0) {
                log.line("当前已是 root（uid=0）");
                o.rootOk = true;
            } else {
                log.line(uninstalled
                        ? "卸载成功但 " + NAV_DIR + " 仍存在，执行 adb root 提权…"
                        : "高德未能通过 pm uninstall 卸载，执行 adb root 提权…");
                String rootResp = AdbShell.rootService(ctx);
                log.line("  root: → " + WirelessAdb.oneLine(rootResp));
                uid = waitRoot(ctx);
                if (uid == 0) {
                    o.rootOk = true;
                    log.line("  adb root 成功（uid=0）");
                } else {
                    log.line("  ✘ adb root 未成功，当前 uid=" + uid
                            + "（adbd 可能不是 debuggable 构建，或内核禁止 adbd 以 root 运行）");
                }
            }

            // ---------- 4. 重新挂载系统分区为可读写 ----------
            o.remountOk = remountSystem(ctx, log);
            if (!o.remountOk) {
                log.line("  ✘ 系统分区仍是只读：可能启用了 dm-verity / 只读块设备，无法写入 /system");
            }
        } else {
            log.line("高德已卸载且 " + NAV_DIR + " 不存在，无需 adb root / remount");
            o.rootOk = true;
            o.remountOk = true;
        }

        // ---------- 5. 删除 ----------
        boolean navRemoved;
        if (navExists) {
            navRemoved = removeDir(ctx, NAV_DIR, log);
        } else {
            log.line(NAV_DIR + " 不存在，跳过删除");
            navRemoved = true;
        }
        boolean amapRemoved = removeAmap(ctx, log);

        o.removedOk = navRemoved && amapRemoved;
        if (!navRemoved) {
            o.failReason = o.remountOk ? "删除 " + NAV_DIR + " 失败" : "系统分区无法挂载为可读写";
        } else if (!amapRemoved) {
            o.failReason = "删除 " + AMAP_DIR + " 失败";
        }
        o.report = NAV_DIR + (navExists ? (navRemoved ? " 已删除" : " 未删除") : " 本来就不存在")
                + "\n" + AMAP_DIR + (amapRemoved ? " 已删除" : " 未删除");
        return o;
    }

    /**
     * 提权前先做的事：清除高德数据（{@code pm clear}）并尝试普通卸载（{@code pm uninstall}）。
     *
     * @return true 表示卸载成功（或本来就没装）；false 表示卸载失败，需要 adb root 删系统目录
     */
    private static boolean clearAndTryUninstall(Context ctx, Log log) {
        log.line("提权前：清除高德地图数据并尝试卸载（" + AMAP_PACKAGE + "）…");
        String pathOut = AdbShell.exec(ctx, "pm path " + AMAP_PACKAGE + " 2>&1");
        boolean installed = pathOut != null && pathOut.contains("package:");
        if (!installed) {
            log.line("  当前未安装 " + AMAP_PACKAGE + "，跳过清数据/卸载");
            return true;
        }
        String clearOut = AdbShell.exec(ctx, "pm clear " + AMAP_PACKAGE + " 2>&1");
        log.line("  pm clear → " + WirelessAdb.oneLine(clearOut));
        String unOut = AdbShell.exec(ctx, "pm uninstall " + AMAP_PACKAGE + " 2>&1");
        log.line("  pm uninstall → " + WirelessAdb.oneLine(unOut));
        boolean ok = unOut != null && (unOut.contains("Success") || unOut.contains("成功"));
        if (!ok) {
            log.line("  卸载未成功（内置系统应用需 adb root 后删除系统目录）");
        }
        return ok;
    }

    /** shell 里判断路径是否存在。 */
    private static boolean pathExists(Context ctx, String path) {
        String out = AdbShell.exec(ctx, "[ -e '" + path + "' ] && echo __E__ || echo __N__");
        return out != null && out.contains("__E__");
    }

    /** 从 `id` 输出解析 uid；通道不可用返回 -1。 */
    static int uidOf(Context ctx) {
        String out = AdbShell.exec(ctx, "id");
        if (out == null || out.startsWith("无法以 shell 身份执行")) {
            return -1;
        }
        int i = out.indexOf("uid=");
        if (i < 0) {
            return -1;
        }
        int j = i + 4;
        int e = j;
        while (e < out.length() && Character.isDigit(out.charAt(e))) {
            e++;
        }
        try {
            return Integer.parseInt(out.substring(j, e));
        } catch (Exception ex) {
            return -1;
        }
    }

    /** adb root 会让 adbd 重启（端口短暂断开），等它带着新身份回来。 */
    static int waitRoot(Context ctx) {
        long deadline = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < deadline) {
            sleep(700);
            if (!WirelessAdb.isListening()) {
                continue;
            }
            int u = uidOf(ctx);
            if (u == 0) {
                return 0;
            }
        }
        return uidOf(ctx);
    }

    /** 等 adbd 重新监听并能真正执行命令（≈ adb wait-for-device）。 */
    static boolean waitDevice(Context ctx, long totalMs) {
        long deadline = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < deadline) {
            if (WirelessAdb.isListening() && WirelessAdb.adbUsable(ctx)) {
                return true;
            }
            sleep(400);
        }
        return false;
    }

    /**
     * 挂载系统分区为可读写：严格按 {@code adb root; adb wait-for-device; adb remount} 三步走。
     *
     * <ol>
     *   <li>{@code adb root} —— 走 ADB 协议 {@code root:} 服务，让 adbd 以 root 重启；</li>
     *   <li>{@code adb wait-for-device} —— 轮询 5555 端口 + 真实执行 {@code echo ready}；</li>
     *   <li>{@code adb remount} —— 走 ADB 协议 {@code remount:} 服务，由 adbd 自己挂载；</li>
     * </ol>
     * 若 remount: 服务没把 /system 变 rw，再退回 shell 里的 remount / mount 命令，最后读
     * /proc/mounts 的挂载选项确认。
     */
    static boolean remountSystem(Context ctx, Log log) {
        log.line("挂载系统分区为可读写（adb root → adb wait-for-device → adb remount）…");

        // ① adb root
        int uid = uidOf(ctx);
        if (uid == 0) {
            log.line("  已是 root（uid=0），跳过 adb root");
        } else {
            String rootResp = AdbShell.rootService(ctx);
            log.line("  adb root → " + WirelessAdb.oneLine(rootResp));
            uid = waitRoot(ctx);
            log.line("  adb wait-for-device → " + (uid == 0 ? "uid=0（adbd 已就绪）"
                    : "uid=" + uid + "（adbd 未以 root 回来）"));
        }

        // ② adb remount（直连 adbd 的 remount: 服务 = 电脑上敲 adb remount）
        String before = AdbShell.exec(ctx, "grep -E ' /system | / ' /proc/mounts");
        log.line("  当前挂载：" + WirelessAdb.oneLine(before));

        String rmOut = AdbShell.remount(ctx);
        log.line("  adb remount → " + WirelessAdb.oneLine(rmOut));

        // remount 后 adbd 可能重启，等它回来再验
        if (!waitDevice(ctx, 8000)) {
            log.line("  adb wait-for-device → adbd 暂未就绪");
        }

        String after = AdbShell.exec(ctx, "grep -E ' /system | / ' /proc/mounts");
        if (isRw(after)) {
            log.line("  挂载：" + WirelessAdb.oneLine(after));
            log.line("  /system 可读写 = 是");
            return true;
        }

        // ③ 退路：remount 服务未生效时再试 shell 命令
        String[] cmds = {
                "remount",
                "mount -o remount,rw /system",
                "mount -o rw,remount /system",
                "mount -o remount,rw /",
                "mount -o rw,remount /",
        };
        for (String cmd : cmds) {
            String out = AdbShell.exec(ctx, cmd + " 2>&1");
            log.line("  " + cmd + " → " + WirelessAdb.oneLine(out));
            String now = AdbShell.exec(ctx, "grep -E ' /system | / ' /proc/mounts");
            if (isRw(now)) {
                log.line("  挂载：" + WirelessAdb.oneLine(now));
                log.line("  /system 可读写 = 是");
                return true;
            }
        }

        String last = AdbShell.exec(ctx, "grep -E ' /system | / ' /proc/mounts");
        log.line("  挂载：" + WirelessAdb.oneLine(last));
        log.line("  /system 可读写 = 否");
        return false;
    }

    static boolean isRw(String procMounts) {
        if (procMounts == null) {
            return false;
        }
        for (String line : procMounts.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length >= 4 && ("/system".equals(f[1]) || "/".equals(f[1]))) {
                String opts = f[3];
                if (opts.equals("rw") || opts.startsWith("rw,") || opts.contains(",rw")) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean removeDir(Context ctx, String dir, Log log) {
        log.line("删除 " + dir + " …");
        String out = AdbShell.exec(ctx,
                "rm -rf '" + dir + "' 2>&1; "
                        + "if [ -e '" + dir + "' ]; then echo __STILL__; else echo __GONE__; fi");
        log.line("  → " + WirelessAdb.oneLine(out));
        return out != null && out.contains("__GONE__");
    }

    private static boolean removeAmap(Context ctx, Log log) {
        log.line("删除内部存储 amapauto9 …");
        for (String d : new String[]{AMAP_REAL, AMAP_DIR}) {
            String out = AdbShell.exec(ctx,
                    "rm -rf '" + d + "' 2>&1; "
                            + "if [ -e '" + d + "' ]; then echo __STILL__; else echo __GONE__; fi");
            log.line("  " + d + " → " + WirelessAdb.oneLine(out));
        }
        String check = AdbShell.exec(ctx,
                "if [ -e '" + AMAP_DIR + "' ]; then echo __STILL__; else echo __GONE__; fi");
        return check != null && check.contains("__GONE__");
    }

    /**
     * 立刻重启车机。
     *
     * <p>首选 ADB 协议的 {@code reboot:} 服务（= 电脑上执行 adb reboot，由 adbd 自己重启，
     * 权限最稳）。只有连不上 adbd 时才退化到 shell 里敲 reboot / su / setprop。
     * 之前直接用 {@code adb shell reboot}：adb root 后 shell 的 uid 虽是 0 但 SELinux 域还是
     * shell，toybox 的 reboot 调内核 syscall 会被拒（reboot: Operation not permitted），
     * 且旧判定写的是 contains("permission")，匹配不上 "not permitted"，所以既没重启也没兜底。
     */
    static void reboot(Context ctx, Log log) {
        log.line("正在重启车机…");

        String r = AdbShell.reboot(ctx);
        log.line("  adb reboot → " + WirelessAdb.oneLine(r));
        if (r != null && !r.startsWith("无法重启：")) {
            log.line("  重启命令已发送；若 10 秒内画面未变化，请长按电源键手动重启");
            return;
        }

        String out = AdbShell.exec(ctx, "reboot");
        log.line("  shell reboot → " + WirelessAdb.oneLine(out));
        String low = out == null ? "" : out.toLowerCase();
        if (out == null || low.contains("not permitted") || low.contains("permission")
                || low.contains("not found") || low.contains("denied")) {
            log.line("  su reboot → " + WirelessAdb.oneLine(Shell.execAsRoot("reboot")));
        } else {
            log.line("  重启命令已发送；若 10 秒内画面未变化，请长按电源键手动重启");
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
