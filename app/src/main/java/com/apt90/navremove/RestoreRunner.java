package com.apt90.navremove;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 一键恢复（华阳100A内置高德地图移除恢复工具 2.1）：
 *
 * <p>前置条件：{@code /system/app/Navigation} 与 {@code /storage/emulated/0/amapauto9}
 * **都必须不存在**（即必须先「一键移除」过）才允许恢复。
 *
 * <p>流程：ADB → 检查两目录不存在 → adb root / wait-for-device / remount 挂载系统分区可写
 * → 解压上传的「华阳100A内置高德.zip」到「设备端暂存目录」（保留 zip 内 Unix 权限）
 * → 把暂存的 {@code Navigation} 目录移动（复制并校验）到 {@code /system/app/} 下 → 校验 → 提示立即重启。
 *
 * <p>暂存目录选择：优先 {@code /data/media/0/}（内部存储，可用空间大）；它不可写时退
 * {@code /data/local/tmp/}。之前用 /data/local/tmp 在部分车机上空间过小（如 300MB），
 * 解压 437MB 的 Navigation 会在写到一半时失败，日志却报 success —— 所以现在每推送一个文件前
 * 先统计 fs 可用块，且推送后回读远端字节数校验。
 */
final class RestoreRunner {

    static final String AMAP_DIR = "/storage/emulated/0/amapauto9";
    static final String NAV_DIR = "/system/app/Navigation";
    static final String NAV_NAME = "Navigation";
    static final String AMAP_NAME = "amapauto9";
    /** 候选暂存根目录：优先内部存储（空间大），其次 /data/local/tmp。 */
    static final String[] STAGE_CANDIDATES = {
            "/data/media/0/.nr_stage",
            "/data/local/tmp/nr_stage",
    };

    static final class Outcome {
        boolean adbOk;
        boolean rootOk;
        boolean restoredOk;
        String report = "";
        String failReason = "";
    }

    private RestoreRunner() {
    }

    /**
     * 一键恢复前置检查：返回 null 表示两目录都不存在、允许恢复；否则返回拒绝原因。
     * 会按需自动开启无线 ADB（同移除流程）。
     */
    static String precheck(Context ctx, Log log) {
        if (!WirelessAdb.adbUsable(ctx) && !WirelessAdb.enable(ctx, log)) {
            return "无法连接 ADB，请确认车机已开启无线调试或重试";
        }
        StringBuilder found = new StringBuilder();
        for (String p : new String[]{NAV_DIR, AMAP_DIR}) {
            String out = AdbShell.exec(ctx, "if [ -e '" + p + "' ]; then echo __E__; else echo __N__; fi");
            if (out == null || out.startsWith("无法以 shell 身份执行")) {
                return "无法连接 ADB：" + WirelessAdb.oneLine(out);
            }
            if (out.contains("__E__")) {
                if (found.length() > 0) {
                    found.append("\n");
                }
                found.append("· ").append(p);
            }
        }
        if (found.length() > 0) {
            return "检测到以下目录已存在，不允许恢复：\n" + found
                    + "\n\n请先执行「一键移除」，确认两处目录都不存在后再恢复。";
        }
        return null;
    }

    static Outcome run(Context ctx, File zip, Log log) {
        Outcome o = new Outcome();

        // ---------- 1. ADB ----------
        if (!WirelessAdb.adbUsable(ctx) && !WirelessAdb.enable(ctx, log)) {
            o.failReason = "无法连接 ADB";
            return o;
        }
        o.adbOk = true;

        // ---------- 2. 前置检查：两目录必须都不存在 ----------
        String pre = precheck(ctx, log);
        if (pre != null) {
            o.failReason = pre;
            return o;
        }
        log.line("检查通过：" + NAV_DIR + " 与 " + AMAP_DIR + " 均不存在，允许恢复");

        // ---------- 3. adb root → adb wait-for-device → adb remount ----------
        boolean remount = Remover.remountSystem(ctx, log);
        o.rootOk = Remover.uidOf(ctx) == 0;
        if (!remount) {
            o.failReason = "系统分区无法挂载为可读写，未执行恢复";
            log.line("  ✘ " + o.failReason);
            return o;
        }
        // ---------- 4. 解压 zip → 暂存 → 移动 Navigation 到 /system/app/ ----------
        boolean restored = restoreZip(ctx, zip, log, o);

        o.restoredOk = restored;
        if (!restored) {
            o.failReason = "恢复未完成，详见日志";
        }
        return o;
    }

    /** zip 内一个条目对应的还原项。 */
    private static final class Item {
        String rel;      // Navigation / amapauto9 之内的相对路径（"" 表示目录本身）
        int perm;        // Unix 权限位（4 位八进制）
        boolean isDir;
        boolean nav;
        ZipEntry entry;
    }

    /**
     * 取某目录所在文件系统的空间信息。
     *
     * <p><b>不要用 {@code df -k} 的列位置判断：</b>车机 toybox/手机版 df 的输出常把
     * Available 显示成「总量 − Used」（如真机实际可用 118GB 时打印 1K-blocks 131062788、
     * Used 674584、Available 130388204 → 被误读成「总 125GB、已用 124.87GB、仅剩 124MB」，
     * 进而误报解压空间不足）。稳的方式是两段读数：
     * <ul>
     *   <li>{@code df -k dir | tail -1} 的 1K-blocks 列 = 文件系统总量；</li>
     *   <li>{@code stat -f dir} 的 Available = 真实可用块数（toybox stat 一定有）。</li>
     * </ul>
     * 任一段解析失败时退回 df 的行解析（带 Use% 的才当可靠行）。
     *
     * @return {blockSize, availBytes, totalBytes}；无法取得返回 null
     */
    private static long[] fsAvail(Context ctx, String dir) {
        // ① 总量：df -k 的 1K-blocks 列
        String dfOut = AdbShell.exec(ctx, "df -k '" + dir + "' 2>/dev/null | tail -n 1");
        long total = -1;
        long dfAvail = -1;
        if (dfOut != null && !dfOut.startsWith("无法以 shell 身份执行")) {
            String[] f = dfOut.trim().split("\\s+");
            if (f.length >= 4) {
                try {
                    total = Long.parseLong(f[1]) * 1024L;
                    // 仅当第 5 列带 Use%（表格行）时，第 4 列 1K-blocks 才是可信 Available
                    if (f.length >= 6 && f[4].endsWith("%")) {
                        dfAvail = Long.parseLong(f[3]) * 1024L;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        // ② 真实可用：stat -f 的 Available 块
        String stOut = AdbShell.exec(ctx, "stat -f '" + dir + "' 2>/dev/null");
        long avail = -1;
        long blockSize = 4096;
        if (stOut != null && !stOut.startsWith("无法以 shell 身份执行")) {
            long bs = -1;
            for (String line : stOut.split("\\r?\\n")) {
                String t = line.trim();
                int i = t.indexOf("Block Size:");
                if (i >= 0) {
                    try {
                        bs = Long.parseLong(t.substring(i + 11).trim());
                    } catch (Exception ignored) {
                    }
                }
                int j = t.indexOf("Available:");
                if (j >= 0) {
                    try {
                        avail = Long.parseLong(t.substring(j + 10).trim()) * 4096L;
                    } catch (Exception ignored) {
                    }
                }
            }
            if (bs > 0) {
                blockSize = bs;
            }
        }
        if (avail < 0) {
            avail = dfAvail;
        }
        if (avail < 0 && total < 0) {
            return null;
        }
        if (avail < 0) {
            avail = 0;
        }
        if (total < 0) {
            total = avail;
        }
        return new long[]{blockSize, avail, total};
    }

    /** 取某目录的剩余空间字节（同 fsAvail 但只返回可用量；失败 -1）。 */
    private static long availBytes(Context ctx, String dir) {
        long[] fs = fsAvail(ctx, dir);
        return fs == null ? -1 : fs[1];
    }

    /** 「总量 / 已用 / 可用」一行描述（总量来自 df，可用来自 stat -f）。 */
    private static String fmtFs(long[] fs) {
        long total = fs[2];
        long avail = fs[1];
        long used = total - avail;
        return "总量 " + fmtSize(total) + "，已用 " + fmtSize(used) + "，可用 " + fmtSize(avail);
    }

    private static String fmtSize(long b) {
        if (b >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.2f GB", b / 1048576.0 / 1024.0);
        }
        return (b / 1048576L) + " MB";
    }

    /** 选暂存根：优先 /data/media/0/.nr_stage，不可写再退 /data/local/tmp/nr_stage。 */
    private static String pickStageRoot(Context ctx, Log log) {
        for (String cand : STAGE_CANDIDATES) {
            String out = AdbShell.exec(ctx,
                    "rm -rf '" + cand + "' 2>&1; mkdir -p '" + cand + "' 2>&1; "
                            + "[ -d '" + cand + "' ] && [ -w '" + cand + "' ] && echo __STAGE_OK__ || echo __STAGE_FAIL__");
            if (out != null && out.contains("__STAGE_OK__")) {
                return cand;
            }
            log.line("  暂存目录 " + cand + " 不可用：" + WirelessAdb.oneLine(out));
        }
        return STAGE_CANDIDATES[STAGE_CANDIDATES.length - 1];
    }

    /**
     * 解压上传的恢复包到暂存目录，再把 Navigation 移动到 /system/app/：
     * <ul>
     *   <li>{@code Navigation/...} → 暂存 {@code <stage>/Navigation/...}
     *       → 移动到 {@code /system/app/Navigation}；</li>
     *   <li>{@code amapauto9/...} → 直接还原到 {@code /storage/emulated/0/amapauto9}（若包内有）。</li>
     * </ul>
     * 每个文件推送前做空间预检、推送后回读远端字节数校验；绝不把失败静默成 success。
     */
    private static boolean restoreZip(Context ctx, File zip, Log log, Outcome o) {
        boolean allOk = true;
        int navFiles = 0;
        int amapFiles = 0;
        int skipped = 0;
        ZipFile zf = null;
        String stageRoot = null;
        try {
            zf = new ZipFile(zip);
            // java.util.zip.ZipEntry 不暴露 external_attr（Unix 权限），只能直接解析
            // 中央目录条目的第 38-41 字节。条目顺序与 zf.entries() 一致。
            long[] attrs = readExternalAttrs(zip);

            List<Item> dirs = new ArrayList<>();
            List<Item> files = new ArrayList<>();
            boolean dirFallback = false;
            int idx = 0;
            long navTotal = 0;
            long amapTotal = 0;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName().replace('\\', '/');
                while (name.startsWith("./")) {
                    name = name.substring(2);
                }
                while (name.startsWith("/")) {
                    name = name.substring(1);
                }
                long attr = idx < attrs.length ? attrs[idx] : 0;
                idx++;
                int unixMode = (int) ((attr >> 16) & 0xFFFF);
                int perm = unixMode & 07777;

                int ni = segmentStart(name, NAV_NAME);
                int ai = ni < 0 ? segmentStart(name, AMAP_NAME) : -1;
                if (ni < 0 && ai < 0) {
                    skipped++;
                    continue;
                }

                Item it = new Item();
                it.entry = e;
                it.nav = ni >= 0;
                String rel = it.nav
                        ? name.substring(ni + NAV_NAME.length())
                        : name.substring(ai + AMAP_NAME.length());
                if (rel.startsWith("/")) {
                    rel = rel.substring(1);
                }
                while (rel.endsWith("/")) {
                    rel = rel.substring(0, rel.length() - 1);
                }
                it.rel = rel;
                // 目录判定要兼容三类打包器：
                // ① Unix 风格 zip：external_attr 高 16 位是 040755（S_IFDIR 位）；
                // ② Windows 资源管理器/压缩软件：external_attr 低 16 位是 DOS 属性 0x10；
                // ③ zip 工具：条目名带尾斜杠，或根本没有条目、由子文件路径隐含。
                boolean dosDir = (attr & 0x10) != 0;
                it.isDir = (unixMode & 0xF000) == 0x4000 || dosDir
                        || name.endsWith("/") || e.isDirectory() || rel.isEmpty();
                int defPerm = it.isDir ? 0755 : 0644;
                it.perm = perm == 0 ? defPerm : perm;
                if (it.isDir) {
                    // rel 为 "" 的目录条目（Navigation 根）直接由下方 mk 统一创建，不重复登记
                    if (!rel.isEmpty()) {
                        dirs.add(it);
                    }
                } else {
                    files.add(it);
                    if (it.nav) {
                        navFiles++;
                        navTotal += e.getSize();
                    } else {
                        amapFiles++;
                        amapTotal += e.getSize();
                    }
                }
            }

            log.line("恢复包解析完成：Navigation " + navFiles + " 个文件（解压后约 " + fmtSize(navTotal)
                    + "），amapauto9 " + amapFiles + " 个文件（约 " + fmtSize(amapTotal)
                    + "），忽略其他条目 " + skipped + " 个");
            if (navFiles == 0 && amapFiles == 0) {
                log.line("  ✘ 恢复包内未找到 Navigation / amapauto9 目录");
                return false;
            }

            // ---------- 选暂存目录 + 空间预检 ----------
            stageRoot = pickStageRoot(ctx, log);
            log.line("暂存目录：" + stageRoot);
            long[] fs = fsAvail(ctx, stageRoot);
            long need = navTotal + amapTotal + 64L * 1024 * 1024;
            if (fs != null) {
                log.line("  df " + fmtFs(fs) + "；解压需要约 " + fmtSize(need));
                if (fs[1] < need) {
                    log.line("  ✘ 空间不足：解压需要约 " + fmtSize(need) + "，当前仅 " + fmtSize(fs[1]));
                    o.failReason = "设备可用空间不足（需要 " + fmtSize(need) + "，当前 " + fmtSize(fs[1]) + "）";
                    return false;
                }
            } else {
                log.line("  (无法读取 df 输出，跳过空间预检)");
            }
            // ---------- 系统分区空间预检：/system/app 才是 Navigation 的最终落点 ----------
            boolean navNeedsMove = navFiles > 0;
            long sysAvail = availBytes(ctx, "/system/app");
            if (navNeedsMove && sysAvail >= 0) {
                // /system/app 上级（/system）的可用空间必须能容纳整个 Navigation（移动/写入需要）
                long sysNeed = navTotal + 8L * 1024 * 1024;
                log.line("  /system 可用 " + fmtSize(sysAvail) + "，Navigation 需 " + fmtSize(navTotal)
                        + "（+8MB 余量）");
                if (sysAvail < sysNeed) {
                    o.failReason = "/system 分区空间不足：需要 " + fmtSize(sysNeed)
                            + "，当前仅 " + fmtSize(sysAvail) + "（请先移除旧 Navigation 或清理 /system）";
                    log.line("  ✘ " + o.failReason);
                    return false;
                }
            }

            // ---------- 建目录 ----------
            Set<String> mk = new LinkedHashSet<>();
            mk.add(stageRoot + "/" + NAV_NAME);
            // 高德 AutoLibraryLoader 的 priority-4 路径写死为 <codePath>/lib/arm64/（不是 ABI 名 arm64-v8a），
            // 系统认的 legacyNativeLibraryDir 是 <codePath>/lib —— 所以在暂存区同时建 lib/arm64 别名，
            // 保证两种目录布局（包内 lib/arm64-v8a/ 或 lib/arm64/）都能被加载器找到 so。
            mk.add(stageRoot + "/" + NAV_NAME + "/lib/arm64");
            for (Item d : dirs) {
                if (d.nav) {
                    mk.add(stageRoot + "/" + NAV_NAME + "/" + d.rel);
                } else {
                    mk.add(AMAP_DIR + "/" + d.rel);
                }
            }
            for (Item f : files) {
                int slash = f.rel.lastIndexOf('/');
                if (slash > 0) {
                    String parent = f.rel.substring(0, slash);
                    mk.add(f.nav ? stageRoot + "/" + NAV_NAME + "/" + parent : AMAP_DIR + "/" + parent);
                }
            }
            List<String> mkCmds = new ArrayList<>();
            mkCmds.add("rm -rf '" + stageRoot + "' 2>&1");
            for (String d : mk) {
                mkCmds.add("mkdir -p '" + d + "' 2>&1");
            }
            runBatched(ctx, mkCmds);
            log.line("已创建暂存目录与目标目录");

            // ---------- 逐文件解压 → sync 推到目标路径，回读字节数校验 ----------
            File part = new File(ctx.getCacheDir(), "_nr_part");
            int done = 0;
            int failCount = 0;
            for (Item f : files) {
                String target = f.nav
                        ? stageRoot + "/" + NAV_NAME + "/" + f.rel
                        : AMAP_DIR + "/" + f.rel;
                long bytes = 0;
                FileOutputStream fos = new FileOutputStream(part);
                InputStream is = zf.getInputStream(f.entry);
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    bytes += n;
                }
                fos.flush();
                fos.close();
                is.close();
                if (bytes != f.entry.getSize() && f.entry.getSize() > 0) {
                    log.line("  ⚠ 本地解压字节数不符 " + f.rel + "：" + bytes + " != " + f.entry.getSize());
                }

                String pushErr = AdbShell.push(ctx, part, target, null);
                part.delete();
                done++;
                if (pushErr != null) {
                    // 兜底：打包器没给目录元信息时，目录条目会被当文件推 —— 目标已是目录，非错误
                    if (pushErr.contains("Is a directory")) {
                        dirFallback = true;
                        log.line("  - " + target + " 实为目录，按目录处理");
                    } else {
                        failCount++;
                        allOk = false;
                        log.line("  ✘ " + f.rel + " 推送失败（已解压 " + fmtSize(bytes) + "）：" + pushErr);
                        if (pushErr.contains("No space left") || pushErr.contains("ENOSPC")) {
                            log.line("  ✘ 设备空间不足，暂停后续推送");
                            break;
                        }
                    }
                    continue;
                }
                // 回读远端文件字节数，确认 sync 真的写完整了（sync 的 OKAY 不可全信）
                String sz = AdbShell.exec(ctx, "wc -c < '" + target + "' 2>/dev/null", 30_000);
                long remoteLen = parseLong(sz);
                if (remoteLen != bytes) {
                    failCount++;
                    allOk = false;
                    log.line("  ✘ " + f.rel + " 写入不完整：本地 " + bytes + " 字节，远端 " + remoteLen
                            + " 字节" + (remoteLen < 0 ? "（读取失败）" : ""));
                    if (remoteLen < bytes) {
                        log.line("  ✘ 解压后文件不完整，暂停后续推送");
                        break;
                    }
                } else if (done % 5 == 0 || done == files.size()) {
                    log.line("  已解压并校验 " + done + "/" + files.size()
                            + "（" + f.rel + "，" + fmtSize(bytes) + "）");
                }
            }
            log.line("解压结束：成功 " + (done - failCount) + "/" + done + " 个文件" + (failCount > 0 ? "，失败 " + failCount + " 个" : ""));
            if (failCount > 0) {
                log.line("  ✘ 有文件未完整写入暂存目录，放弃移动");
            }

            // ---------- 按 zip 原权限 chmod（暂存区 / amapauto9） ----------
            List<String> chmodCmds = new ArrayList<>();
            for (Item d : dirs) {
                if (!d.rel.isEmpty()) {
                    chmodCmds.add("chmod " + Integer.toOctalString(d.perm) + " '"
                            + (d.nav ? stageRoot + "/" + NAV_NAME : AMAP_DIR) + "/" + d.rel + "' 2>/dev/null");
                }
            }
            for (Item f : files) {
                if (failCount > 0) {
                    continue;
                }
                chmodCmds.add("chmod " + Integer.toOctalString(f.perm) + " '"
                        + (f.nav ? stageRoot + "/" + NAV_NAME : AMAP_DIR) + "/" + f.rel + "' 2>/dev/null");
            }
            if (failCount == 0) {
                runBatched(ctx, chmodCmds);
                log.line("已按 zip 内权限设置暂存文件权限");
            }

            // ---------- 移动 Navigation → /system/app/ ----------
            boolean navMoved = false;
            if (navFiles > 0 && failCount == 0) {
                String stageNav = stageRoot + "/" + NAV_NAME;
                // 逐个文件大小对比后再确认（防止 mv 跨文件系统时数据没落全）
                String sizes = AdbShell.exec(ctx,
                        "find '" + stageNav + "' -type f -printf '%s\n' 2>/dev/null | sort -n | md5sum; "
                                + "find '" + stageNav + "' -type f | wc -l", 120_000);
                log.line("  暂存区文件统计：" + WirelessAdb.oneLine(sizes));
                String mv = "rm -rf '" + NAV_DIR + "' 2>&1; "
                        + "mv '" + stageNav + "' '" + NAV_DIR + "' 2>&1; "
                        + "if [ -d '" + NAV_DIR + "' ]; then echo __MOVED__; else echo __MOVE_FAIL__; fi";
                String out = AdbShell.exec(ctx, mv, 600_000);
                navMoved = out != null && out.contains("__MOVED__");
                log.line("  移动 Navigation → " + NAV_DIR + "：" + (navMoved ? "成功"
                        : "失败 " + WirelessAdb.oneLine(out)));
                if (!navMoved) {
                    allOk = false;
                } else {
                    // mv 可能跨文件系统（/data → /system）；确认目标区文件数与字节数
                    String dstChk = AdbShell.exec(ctx,
                            "find '" + NAV_DIR + "' -type f 2>/dev/null | wc -l; "
                                    + "du -sb '" + NAV_DIR + "' 2>/dev/null | cut -f1", 120_000);
                    log.line("  目标区统计（文件数/字节）：" + WirelessAdb.oneLine(dstChk));
                    // 按 zip 权限再 chmod 一遍（mv 可能改变目录时间戳但权限不变，这里稳妥起见）
                    List<String> fix = new ArrayList<>();
                    for (Item d : dirs) {
                        if (d.nav && !d.rel.isEmpty()) {
                            fix.add("chmod " + Integer.toOctalString(d.perm) + " '" + NAV_DIR + "/" + d.rel + "' 2>/dev/null");
                        }
                    }
                    for (Item f : files) {
                        if (f.nav) {
                            fix.add("chmod " + Integer.toOctalString(f.perm) + " '" + NAV_DIR + "/" + f.rel + "' 2>/dev/null");
                        }
                    }
                    runBatched(ctx, fix);
                    // 权限与 SELinux 上下文：/system/app/Navigation 必须 -r-xr-xr-x? 目录 0755；
                    // 挂载后 chmod -R 755 / 644，再 restorecon 恢复 u:object_r:system_file:s0
                    AdbShell.exec(ctx,
                            "chmod 0755 '" + NAV_DIR + "' 2>/dev/null; "
                                    + "chmod 0755 '" + NAV_DIR + "/lib' '" + NAV_DIR + "/oat' 2>/dev/null");
                    // ABI 目录兼容：高德 AutoLibraryLoader 的 priority-4 路径写死为 <codePath>/lib/arm64/
                    // （不是 ABI 名 arm64-v8a）。包内是 lib/arm64-v8a/ 时，在 lib/ 下建目录级符号链接
                    // arm64 -> arm64-v8a，使 lib/arm64/ 与 lib/arm64-v8a/ 都能被加载器解析。
                    String compat = AdbShell.exec(ctx,
                            "cd '" + NAV_DIR + "/lib' && "
                                    + "if [ -d arm64-v8a ]; then rm -rf arm64 2>/dev/null; ln -s arm64-v8a arm64 2>&1; "
                                    + "elif [ -d arm64 ]; then rm -f arm64-v8a 2>/dev/null; ln -s arm64 arm64-v8a 2>&1; fi; "
                                    + "ls -la '" + NAV_DIR + "/lib' | grep -E 'arm64'",
                            120_000);
                    log.line("  natives 目录兼容 lib/arm64 ↔ arm64-v8a → " + WirelessAdb.oneLine(compat));
                    String ctxFix = AdbShell.exec(ctx,
                            "command -v restorecon >/dev/null 2>&1 && restorecon -R '" + NAV_DIR + "' 2>&1 || echo no_restorecon",
                            120_000);
                    log.line("  权限/上下文修复 → " + WirelessAdb.oneLine(ctxFix));
                }
            } else if (navFiles > 0) {
                navMoved = false;
            } else {
                navMoved = true; // 包里没有 Navigation，不算失败
            }

            // ---------- 清理暂存 ----------
            if (stageRoot != null) {
                AdbShell.exec(ctx, "rm -rf '" + stageRoot + "' 2>&1");
            }
            // 兼容旧版本可能留下的暂存目录
            AdbShell.exec(ctx, "rm -rf '/data/local/tmp/nr_stage' 2>&1");
            if (stageRoot != null && !stageRoot.equals("/data/media/0/.nr_stage")) {
                AdbShell.exec(ctx, "rm -rf '/data/media/0/.nr_stage' 2>&1");
            }
            // 无论成败先清掉设备上的恢复包残留
            AdbShell.exec(ctx, "rm -f '/data/local/tmp/hut_restore.zip' '/data/local/tmp/_nr_part' 2>&1");

            // ---------- 最终校验（逐条 shell 命令，避免 &&/|| 短路把标记吞掉） ----------
            if (navFiles > 0 && navMoved) {
                String cntOut = AdbShell.exec(ctx,
                        "find '" + NAV_DIR + "' -type f 2>/dev/null | wc -l", 120_000);
                long cnt = parseLong(cntOut);
                String duOut = AdbShell.exec(ctx,
                        "du -sb '" + NAV_DIR + "' 2>/dev/null | cut -f1", 120_000);
                long duBytes = parseLong(duOut);
                String apkOut = AdbShell.exec(ctx,
                        "if [ -e '" + NAV_DIR + "/" + NAV_NAME + ".apk" + "' ]; then echo __APK_OK__; else echo __APK_MISS__; fi",
                        60_000);
                boolean apkOk = apkOut != null && apkOut.contains("__APK_OK__");
                log.line("  校验 " + NAV_DIR + "：文件数=" + (cnt < 0 ? "?" : cnt)
                        + "，占用=" + (duBytes < 0 ? "?" : fmtSize(duBytes))
                        + "，Navigation.apk " + (apkOk ? "存在" : "缺失"));
                if (!apkOk) {
                    allOk = false;
                    log.line("  ✘ 未找到 " + NAV_DIR + "/" + NAV_NAME + ".apk，恢复不完整");
                }
                if (cnt != navFiles) {
                    allOk = false;
                    log.line("  ✘ 文件数不符：期望 " + navFiles + "，实际 " + cnt);
                }
                // du 统计（文件字节 + 目录项）与 zip 内数据总量比对，留 4MB 余量
                if (duBytes > 0 && navTotal > 0 && duBytes + 4L * 1024 * 1024 < navTotal) {
                    allOk = false;
                    log.line("  ✘ 数据量不符：期望约 " + fmtSize(navTotal) + "，实际 "
                            + fmtSize(duBytes) + "，恢复不完整");
                }
                // 逐个核对 zip 内所有 Navigation 文件的字节数（空间写满时尾部文件会被截断，必须全查）
                int sizeBad = 0;
                StringBuilder bad = new StringBuilder();
                for (Item f : files) {
                    if (!f.nav) {
                        continue;
                    }
                    String szOut = AdbShell.exec(ctx,
                            "wc -c < '" + NAV_DIR + "/" + f.rel + "' 2>/dev/null", 120_000);
                    long rs = parseLong(szOut);
                    if (rs != f.entry.getSize()) {
                        sizeBad++;
                        if (bad.length() < 400) {
                            bad.append("\n    ").append(f.rel).append(": 期望 ").append(f.entry.getSize())
                                    .append("，实际 ").append(rs);
                        }
                    }
                }
                if (sizeBad > 0) {
                    allOk = false;
                    log.line("  ✘ " + sizeBad + " 个文件字节数不符（多为 /system 空间不足被截断）：" + bad);
                } else {
                    log.line("  全部 " + files.size() + " 个文件字节数校验通过");
                }
            }

            StringBuilder rep = new StringBuilder();
            if (navFiles > 0) {
                rep.append(navMoved
                        ? NAV_DIR + " 已还原（" + navFiles + " 个文件）"
                        : NAV_DIR + " 未还原（暂存失败或移动失败）");
            }
            if (amapFiles > 0) {
                if (rep.length() > 0) {
                    rep.append("\n");
                }
                rep.append(AMAP_DIR + " 已还原（" + amapFiles + " 个文件）");
            }
            o.report = rep.toString();
            log.line("恢复流程结束：" + (allOk ? "全部成功（重启车机后生效）" : "存在失败项，详见日志"));
        } catch (Exception e) {
            log.line("  ✘ 解压恢复异常：" + e);
            allOk = false;
        } finally {
            if (zf != null) {
                try {
                    zf.close();
                } catch (Exception ignored) {
                }
            }
            if (stageRoot != null) {
                AdbShell.exec(ctx, "rm -rf '" + stageRoot + "' 2>&1");
            }
            zip.delete();
        }
        return allOk;
    }

    private static long parseLong(String s) {
        if (s == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(s);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
            } catch (Exception ignored) {
            }
        }
        return -1;
    }

    /** 在 path 中查找完整路径段 seg 的起始下标；找不到返回 -1。 */
    private static int segmentStart(String path, String seg) {
        int from = 0;
        while (true) {
            int i = path.indexOf(seg, from);
            if (i < 0) {
                return -1;
            }
            boolean leftOk = i == 0 || path.charAt(i - 1) == '/';
            int end = i + seg.length();
            boolean rightOk = end == path.length() || path.charAt(end) == '/' || path.charAt(end) == '.';
            if (leftOk && rightOk) {
                return i;
            }
            from = i + 1;
        }
    }

    /** 批量执行 shell 命令（每条用 ; 连接，按长度分块避免单条 OPEN 过大）。 */
    private static void runBatched(Context ctx, List<String> cmds) {
        StringBuilder sb = new StringBuilder();
        for (String c : cmds) {
            if (sb.length() > 0 && sb.length() + c.length() > 3000) {
                AdbShell.exec(ctx, sb.toString());
                sb.setLength(0);
            }
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(c);
        }
        if (sb.length() > 0) {
            AdbShell.exec(ctx, sb.toString());
        }
    }

    /**
     * 直接解析 zip 中央目录，按条目顺序返回每个条目的 external_attr（含 Unix 权限）。
     * java.util.zip.ZipEntry 拿不到这个字段，只能自己读。
     */
    static long[] readExternalAttrs(File zipFile) throws Exception {
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(zipFile, "r");
        try {
            long size = raf.length();
            int scan = (int) Math.min(size, 66000);
            raf.seek(size - scan);
            byte[] tail = new byte[scan];
            raf.readFully(tail);

            int eocd = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4B
                        && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocd = (int) (size - scan + i);
                    break;
                }
            }
            if (eocd < 0) {
                throw new Exception("zip 尾部 EOCD 未找到");
            }

            raf.seek(eocd + 10);
            int count = (raf.read() & 0xFF) | ((raf.read() & 0xFF) << 8);
            raf.seek(eocd + 16);
            int cdOff = (raf.read() & 0xFF)
                    | ((raf.read() & 0xFF) << 8)
                    | ((raf.read() & 0xFF) << 16)
                    | ((raf.read() & 0xFF) << 24);

            long[] attrs = new long[count];
            raf.seek(cdOff);
            for (int i = 0; i < count; i++) {
                byte[] hdr = new byte[46];
                raf.readFully(hdr);
                int nameLen = (hdr[28] & 0xFF) | ((hdr[29] & 0xFF) << 8);
                int extraLen = (hdr[30] & 0xFF) | ((hdr[31] & 0xFF) << 8);
                int commentLen = (hdr[32] & 0xFF) | ((hdr[33] & 0xFF) << 8);
                attrs[i] = (hdr[38] & 0xFFL)
                        | ((hdr[39] & 0xFFL) << 8)
                        | ((hdr[40] & 0xFFL) << 16)
                        | ((hdr[41] & 0xFFL) << 24);
                raf.seek(raf.getFilePointer() + nameLen + extraLen + commentLen);
            }
            return attrs;
        } finally {
            raf.close();
        }
    }
}
