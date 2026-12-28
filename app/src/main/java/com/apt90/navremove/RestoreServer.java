package com.apt90.navremove;

import android.content.Context;
import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 扫码安装用的极简 HTTP 服务：
 *   GET  /         上传页面
 *   GET  /result   最近一次安装结果（页面轮询用）
 *   GET  /health   探活
 *   POST /upload   上传恢复包 zip（multipart 或裸 body 都吃）
 */
final class RestoreServer extends Thread {
    /** 扫码上传默认端口；被占用时依次向后顺延（8082 → 8083 → …，最多试 10 个）。 */
    static final int PORT_START = 8082;
    /** 顺延尝试的端口个数。 */
    static final int PORT_TRIES = 10;
    static final String ACTION_RESULT = "com.apt90.navremove.INSTALL_RESULT";

    /** 实际绑定的端口；服务未启动时为 0。 */
    private static volatile int boundPort;

    private static final String TAG = "NavRemove";
    /** 收请求头的上限，客服端半开连接不会一直占着线程。 */
    private static final int HEADER_TIMEOUT_MS = 20_000;
    /**
     * 收请求体的单次读超时（不是总时长，数据在流动就会重置）。
     *
     * <p>没有这个超时，iOS 那边如果上传完成后连接没有正常收尾，
     * 服务端会一直阻塞在 read() 上 —— 表现就是手机上永远「安装中，请等待…」。
     */
    private static final int BODY_TIMEOUT_MS = 60_000;
    /** 允许的最大上传体积，防止异常请求把存储写满。 */
    private static final long MAX_BODY = 512L * 1024 * 1024;

    private static volatile String lastResult = "等待上传 华阳100A内置高德.zip";
    /** 恢复包是否已经通过扫码上传收到。 */
    private static volatile boolean zipReady;
    private static volatile File receivedZip;
    private static volatile String startError;

    static boolean isZipReady() {
        return zipReady;
    }

    static File takeZip() {
        File f = receivedZip;
        zipReady = false;
        receivedZip = null;
        return f;
    }

    static String status() {
        return lastResult;
    }

    /** 上传页（恢复版，手机浏览器打开后选择 zip 上传，轮询 /status 看进度）。 */
    private static final String RESTORE_HTML =
        "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
        + "<title>恢复内置高德</title><style>"
        + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}"
        + "body{margin:0;padding:20px;background:#F2F2F7;color:#1C1C1E;"
        + "font-family:-apple-system,'PingFang SC',sans-serif}"
        + ".c{max-width:520px;margin:0 auto;background:#fff;border-radius:16px;padding:20px}"
        + "h1{font-size:19px;margin:0 0 4px}.s{color:#8E8E93;font-size:13px;margin-bottom:12px}"
        + ".tip{color:#FF9500;font-size:13px;line-height:1.6;margin-bottom:14px;"
        + "border-left:3px solid #FF9500;padding-left:10px}"
        + "input[type=file]{display:none}.l{display:block;border:2px dashed #D1D1D6;"
        + "border-radius:14px;padding:30px 16px;text-align:center;color:#8E8E93;font-size:15px}"
        + "b{display:block;color:#1C1C1E;margin-bottom:4px;font-size:16px}"
        + "button{width:100%;margin-top:16px;padding:15px;border:0;border-radius:12px;"
        + "background:#007AFF;color:#fff;font-size:16px;font-weight:600}"
        + ".bar{height:8px;border-radius:4px;background:#E9E9EA;overflow:hidden;margin-top:16px;display:none}"
        + ".bar i{display:block;height:100%;width:0;background:#007AFF;transition:width .2s}"
        + "#m{margin-top:14px;font-size:13px;color:#8E8E93;min-height:18px;white-space:pre-wrap}"
        + "</style></head><body><div class=\"c\">"
        + "<h1>恢复内置高德</h1>"
        + "<div class=\"s\">华阳 Navigation 恢复包上传</div>"
        + "<div class=\"tip\">请上传：华阳100A内置高德.zip<br>上传完成后，车机会自动按原权限放回原位</div>"
        + "<label class=\"l\" for=\"f\"><b>点按选择 zip 包</b></label>"
        + "<input id=\"f\" type=\"file\">"
        + "<button id=\"go\" disabled>上传</button>"
        + "<div class=\"bar\" id=\"bar\"><i id=\"bi\"></i></div>"
        + "<div id=\"m\">等待选择文件…</div></div>"
        + "<script>var f=document.getElementById('f'),go=document.getElementById('go'),"
        + "m=document.getElementById('m'),bi=document.getElementById('bi'),"
        + "bar=document.getElementById('bar');var tm=null;"
        + "f.addEventListener('change',function(){go.disabled=!f.files.length;"
        + "if(f.files.length){m.textContent='已选择 '+f.files[0].name+' ('+(f.files[0].size/1048576).toFixed(1)+' MB)';}});"
        + "function poll(){fetch('/status',{cache:'no-store'}).then(function(r){return r.text()})"
        + ".then(function(t){m.textContent=t;tm=setTimeout(poll,600);}).catch(function(){tm=setTimeout(poll,1200);});}"
        + "go.addEventListener('click',function(){var fs=f.files;if(!fs.length){m.textContent='先选择文件';return;}"
        + "var fd=new FormData();fd.append('file',fs[0],fs[0].name);go.disabled=true;"
        + "bar.style.display='block';var x=new XMLHttpRequest();x.open('POST','/upload');x.timeout=0;"
        + "x.upload.onprogress=function(e){if(e.lengthComputable){bi.style.width=(e.loaded/e.total*100)+'%';"
        + "m.textContent='上传中 '+(e.loaded/1048576).toFixed(1)+' / '+(e.total/1048576).toFixed(1)+' MB';}};"
        + "x.onload=function(){m.textContent=x.responseText||'上传完成';clearTimeout(tm);};"
        + "x.onerror=function(){m.textContent='上传失败，请重试';go.disabled=false;};"
        + "x.send(fd);poll();});</script></body></html>";

    private final Context app;
    private volatile boolean running = true;
    private ServerSocket server;

    static void setLastResult(String r) {
        lastResult = r;
    }

    RestoreServer(Context context) {
        app = context.getApplicationContext();
        setName("desay-apk-http");
        setDaemon(true);
    }

    static int getBoundPort() {
        return boundPort;
    }

    /**
     * 同步绑定端口：从 {@link #PORT_START} 开始逐个尝试，被占用就顺延到下一个。
     * 绑定成功后由 {@link #run()} 的线程只负责 accept。
     */
    void bind() throws Exception {
        Exception last = null;
        for (int p = PORT_START; p < PORT_START + PORT_TRIES; p++) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(p));
                server = ss;
                boundPort = p;
                return;
            } catch (Exception e) {
                last = e;
                if (ss != null) {
                    try {
                        ss.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        throw last != null ? last : new Exception("无可用端口");
    }

    void shutdown() {
        running = false;
        try {
            if (server != null) {
                server.close();
            }
        } catch (Exception ignored) {
        }
        if (boundPort >= PORT_START && boundPort < PORT_START + PORT_TRIES) {
            boundPort = 0;
        }
    }

    @Override
    public void run() {
        try {
            if (server == null) {
                bind();
            }
            startError = null;
            lastResult = "服务已就绪，等待上传（端口 " + boundPort + "）";
            while (running) {
                final Socket socket = server.accept();
                new Thread(() -> handle(socket)).start();
            }
        } catch (Exception e) {
            // 端口全被占用等情况：把原因暴露给 UI，别静默吞掉
            startError = "HTTP 服务启动失败（端口 " + PORT_START + "–"
                    + (PORT_START + PORT_TRIES - 1) + " 均被占用）：" + e;
        }
    }

    static String getStartError() {
        return startError;
    }

    private void handle(Socket socket) {
        File tmp = null;
        try {
            socket.setSoTimeout(HEADER_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String header = readHeader(in);
            if (header == null) {
                return;
            }
            if (header.toLowerCase().contains("expect: 100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            String[] parts = header.split("\r\n")[0].split(" ");
            String method = parts.length > 0 ? parts[0] : "";
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }

            if ("POST".equalsIgnoreCase(method) && path.startsWith("/upload")) {
                // 先落一个「已收到」状态：万一响应回不去（iOS 上遇到过），
                // 上传页靠轮询 /status 仍然能知道服务端走到哪一步
                lastResult = "正在接收文件…";
                Log.i(TAG, "POST /upload " + describeTransfer(header));

                socket.setSoTimeout(BODY_TIMEOUT_MS);
                tmp = receiveBody(in, header);
                Log.i(TAG, "请求体落盘 " + tmp.length() + " 字节");

                String boundary = findBoundary(header);
                File zip = boundary == null ? tmp : extractMultipart(tmp, boundary);
                String msg;
                if (zip == null) {
                    msg = "未解析到文件内容，请重新选择";
                } else if (!looksLikeZip(zip)) {
                    msg = "上传的内容不是 zip 包，请重新选择";
                } else {
                    Log.i(TAG, "收到恢复包 " + zip.length() + " 字节，转存…");
                    File dst = new File(app.getCacheDir(), "restore_received.zip");
                    copy(zip, dst);
                    if (zip != tmp) {
                        zip.delete();
                    }
                    receivedZip = dst;
                    zipReady = true;
                    msg = "上传完成，回到车机屏幕继续操作";
                    lastResult = "上传完成：" + dst.length() + " 字节";
                }
                Log.i(TAG, "上传结束：" + firstLine(msg));
                respond(out, 200, "text/plain; charset=utf-8", msg);
            } else if (path.startsWith("/status")) {
                respond(out, 200, "text/plain; charset=utf-8", lastResult);
            } else if (path.startsWith("/health")) {
                respond(out, 200, "text/plain; charset=utf-8", "ok");
            } else if (path.startsWith("/favicon")) {
                respond(out, 204, "text/plain; charset=utf-8", "");
            } else {
                respond(out, 200, "text/html; charset=utf-8", RESTORE_HTML);
            }
        } catch (Throwable e) {
            // 用 Throwable：大文件 OOM 时也要尽量回一句，别让手机端干等
            Log.e(TAG, "处理请求失败", e);
            lastResult = "安装失败：服务端异常 " + e;
            try {
                respond(socket.getOutputStream(), 500, "text/plain; charset=utf-8",
                        "服务异常: " + e);
            } catch (Exception ignored) {
            }
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 安装 ----------

    /**
     * 装包时用 {@code pm install -i} 指定的 installer 包名（车机应用商店）。
     * 系统会把这次安装记成「由该商店发起」，部分车机据此放行。
     */
    /** 成功时的统一上报格式：结论 + 实际执行的命令 + 原始输出。 */
    private static String done(String head, String cmd, String out) {
        String s = head + "\n$ " + cmd + "\n" + out;
        lastResult = s;
        return s;
    }

    /** pm 的成功标志：最后打印 Success，且没有 Failure。 */
    private static boolean isPmSuccess(String out) {
        return out != null && out.contains("Success") && !out.contains("Failure");
    }

    /** APK 是 zip 容器，前两字节必为 "PK"。用来挡住选错格式的文件。 */
    private static boolean looksLikeZip(File f) {
        if (f == null || !f.isFile() || f.length() < 4) {
            return false;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            return in.read() == 'P' && in.read() == 'K';
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 拷贝文件。 */
    private static void copy(File src, File dst) throws Exception {
        InputStream in = new FileInputStream(src);
        OutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 请求解析 ----------

    private static String readHeader(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = 0, c;
        while ((c = in.read()) != -1) {
            buf.write(c);
            if (prev == '\r' && c == '\n') {
                byte[] h = buf.toByteArray();
                if (h.length >= 4
                        && h[h.length - 4] == '\r' && h[h.length - 3] == '\n'
                        && h[h.length - 2] == '\r' && h[h.length - 1] == '\n') {
                    break;
                }
            }
            prev = c;
        }
        if (buf.size() == 0) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /**
     * 把请求体**流式**落到临时文件。
     *
     * <p>老实现是把整个 body 读进 byte[]，一个 100MB 的 APK 会同时产生
     * 两份以上完整副本，在车机上直接 OutOfMemoryError —— 那是 Error 不是 Exception，
     * 线程会静默死掉、HTTP 响应永远发不出去，手机端就一直停在「安装中」。
     */
    private File receiveBody(InputStream in, String header) throws Exception {
        File f = File.createTempFile("push", ".apk", app.getCacheDir());
        BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(f), 64 * 1024);
        try {
            String lower = header.toLowerCase();
            if (lower.contains("transfer-encoding:") && lower.contains("chunked")) {
                copyChunked(in, out);
            } else {
                long len = contentLength(header);
                if (len < 0) {
                    copyToEnd(in, out);
                } else if (len > MAX_BODY) {
                    throw new Exception("文件过大：" + len + " 字节");
                } else {
                    copyExactly(in, out, len);
                }
            }
        } finally {
            try {
                out.flush();
            } catch (Exception ignored) {
            }
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
        return f;
    }

    private static long copyChunked(InputStream in, OutputStream out) throws Exception {
        long total = 0;
        while (true) {
            String line = readLine(in);
            if (line == null) {
                break;
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            int size;
            try {
                size = Integer.parseInt(line.trim(), 16);
            } catch (Exception e) {
                throw new Exception("chunk 头非法: " + line);
            }
            if (size == 0) {
                readLine(in);
                break;
            }
            total += copyExactly(in, out, size);
            readLine(in);
            if (total > MAX_BODY) {
                throw new Exception("文件过大，已拒绝");
            }
        }
        return total;
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                buf.write(c);
            }
        }
        if (!any) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** 精确拷贝 n 字节；客户端提前断开时有啥算啥，不无限等。 */
    private static long copyExactly(InputStream in, OutputStream out, long n) throws Exception {
        byte[] buf = new byte[64 * 1024];
        long remain = n;
        while (remain > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, remain));
            if (r < 0) {
                break;
            }
            out.write(buf, 0, r);
            remain -= r;
        }
        return n - remain;
    }

    private static long copyToEnd(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            total += n;
            if (total > MAX_BODY) {
                throw new Exception("文件过大，已拒绝");
            }
        }
        return total;
    }

    private static long contentLength(String header) {
        for (String line : header.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                try {
                    return Long.parseLong(line.substring(15).trim());
                } catch (Exception ignored) {
                }
            }
        }
        return -1;
    }

    private static String findBoundary(String header) {
        String key = "boundary=";
        int i = header.toLowerCase().indexOf(key);
        if (i < 0) {
            return null;
        }
        String rest = header.substring(i + key.length()).trim();
        int end = rest.indexOf('\r');
        if (end > 0) {
            rest = rest.substring(0, end);
        }
        return rest.replace("\"", "").trim();
    }

    /** 把传输相关信息压成一行，便于在 logcat 里对比 iOS 与 Android 的请求差异。 */
    private static String describeTransfer(String header) {
        String lower = header.toLowerCase();
        StringBuilder sb = new StringBuilder();
        sb.append("len=").append(contentLength(header));
        if (lower.contains("chunked")) {
            sb.append(" chunked");
        }
        if (lower.contains("expect: 100-continue")) {
            sb.append(" expect100");
        }
        sb.append(" boundary=").append(findBoundary(header));
        return sb.toString();
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('\n');
        return i > 0 ? s.substring(0, i) : s;
    }

    // ---------- multipart ----------

    /**
     * 从 multipart 里切出第一个 part 的正文，**全程不把整个文件读进内存**：
     * 先用随机读扫出正文区间，再按区间拷贝。
     */
    private File extractMultipart(File raw, String boundary) throws Exception {
        byte[] mark = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        long start = indexOf(raw, mark, 0);
        if (start < 0) {
            return raw;
        }
        long headerEnd = indexOf(raw, new byte[]{'\r', '\n', '\r', '\n'}, start);
        if (headerEnd < 0) {
            return raw;
        }
        long body = headerEnd + 4;
        long end = indexOf(raw, mark, body);
        if (end < 0) {
            end = raw.length();
        }
        if (end - 2 >= body && byteAt(raw, end - 2) == '\r' && byteAt(raw, end - 1) == '\n') {
            end -= 2;
        }
        if (end - body < 4 || byteAt(raw, body) != 'P' || byteAt(raw, body + 1) != 'K') {
            return raw;
        }
        File apk = File.createTempFile("install", ".apk", app.getCacheDir());
        copyRange(raw, body, end - body, apk);
        return apk;
    }

    private static int byteAt(File f, long pos) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(pos);
            return raf.read();
        } finally {
            raf.close();
        }
    }

    /** 在文件里查找字节序列，返回绝对偏移；找不到返回 -1。块间保留 needle-1 字节做跨块匹配。 */
    private static long indexOf(File f, byte[] needle, long from) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            long len = raf.length();
            if (from < 0 || from >= len) {
                return -1;
            }
            raf.seek(from);
            byte[] buf = new byte[64 * 1024];
            int keep = needle.length - 1;
            long base = from;
            int valid = 0;
            while (true) {
                int n = raf.read(buf, valid, buf.length - valid);
                if (n <= 0) {
                    return -1;
                }
                int total = valid + n;
                outer:
                for (int i = 0; i <= total - needle.length; i++) {
                    for (int j = 0; j < needle.length; j++) {
                        if (buf[i + j] != needle[j]) {
                            continue outer;
                        }
                    }
                    return base + i;
                }
                int keepN = Math.min(keep, total);
                System.arraycopy(buf, total - keepN, buf, 0, keepN);
                base += total - keepN;
                valid = keepN;
            }
        } finally {
            raf.close();
        }
    }

    private static void copyRange(File src, long offset, long length, File dst) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(src, "r");
        FileOutputStream fos = new FileOutputStream(dst);
        try {
            raf.seek(offset);
            byte[] buf = new byte[64 * 1024];
            long remain = length;
            while (remain > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n < 0) {
                    break;
                }
                fos.write(buf, 0, n);
                remain -= n;
            }
            fos.flush();
        } finally {
            try {
                fos.close();
            } catch (Exception ignored) {
            }
            try {
                raf.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String readAsset(String name) throws Exception {
        InputStream in = app.getAssets().open(name);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return bos.toString("UTF-8");
    }

    private static void respond(OutputStream out, int code, String type, String body)
            throws Exception {
        byte[] data = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "")
                + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store"
                + "\r\nAccess-Control-Allow-Origin: *"
                + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }
}
