package com.apt90.navremove;

import android.content.Context;

import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 无线 ADB 的开启与连接判定 —— 复刻德赛西威方式（与原版 com.example.xadb 指令一致）。
 *
 * <p>开启：setprop sys.usb.config none → setprop service.adb.tcp.port 5555
 * → setprop sys.usb.config adb → setprop ctl.restart adbd
 *
 * <p>先用 {@code sys.usb.config none} 复位 USB 配置，再切 {@code adb}，才会触发 init
 * 让 adbd 带新端口重起；漏掉这一步会出现"属性=5555 但 adbd 没监听"。
 */
final class WirelessAdb {

    static final int PORT = 5555;

    private static final int PROBE_TIMEOUT_MS = 700;
    private static final long LISTEN_WAIT_MS = 6000;

    private WirelessAdb() {
    }

    /** 127.0.0.1:5555 能不能连上（adbd 是否在监听 TCP 端口）。 */
    static boolean isListening() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), PROBE_TIMEOUT_MS);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 真实通道探测：通过本机 adbd 执行一条命令。
     * 能执行就说明通道可用 —— 比读属性可靠（车机上 app 域读不到 service.adb.tcp.port）。
     */
    static boolean adbUsable(Context c) {
        String out = AdbShell.exec(c, "echo ready");
        return out != null && !out.startsWith("无法以 shell 身份执行");
    }

    /** 用德赛西威方式开启无线 ADB；成功返回 true（已确认 5555 可用）。 */
    static boolean enable(Context c, Log log) {
        log.line("ADB 未连接，使用德赛西威方式开启无线 ADB…");

        String[] steps = {
                "setprop sys.usb.config none",
                "setprop service.adb.tcp.port " + PORT,
                "setprop sys.usb.config adb",
                "setprop ctl.restart adbd",
        };
        for (String cmd : steps) {
            String out = Shell.exec(cmd);
            log.line("  " + cmd + " → " + oneLine(out));
        }

        if (waitUsable(c, log, LISTEN_WAIT_MS)) {
            return true;
        }

        // 再补一次 ctl.stop / ctl.start 直接驱动 init 起 adbd
        log.line("  仍未监听，补 ctl.stop / ctl.start adbd…");
        log.line("  setprop ctl.stop adbd → " + oneLine(Shell.exec("setprop ctl.stop adbd")));
        sleep(400);
        log.line("  setprop ctl.start adbd → " + oneLine(Shell.exec("setprop ctl.start adbd")));
        if (waitUsable(c, log, LISTEN_WAIT_MS)) {
            return true;
        }

        log.line("  ✘ 无法开启无线 ADB：setprop 可能被 SELinux 拒绝，或该机型不接受 service.adb.tcp.port");
        return false;
    }

    private static boolean waitUsable(Context c, Log log, long totalMs) {
        long deadline = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < deadline) {
            if (isListening() && adbUsable(c)) {
                log.line("  adbd 已在 127.0.0.1:" + PORT + " 监听");
                return true;
            }
            sleep(400);
        }
        return false;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String oneLine(String s) {
        if (s == null) {
            return "(无输出)";
        }
        String t = s.trim().replace('\n', ' ').replace('\r', ' ');
        return t.isEmpty() ? "(无输出)" : t;
    }
}
