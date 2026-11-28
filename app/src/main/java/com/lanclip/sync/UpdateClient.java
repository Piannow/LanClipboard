package com.lanclip.sync;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.List;

/**
 * GitHub Release 检测 + APK 下载。
 * 下载采用 4 线程分段 + 断点续传 + 进度回调。
 */
public final class UpdateClient {

    private static final String TAG = "LanClipUpdate";

    /** Set by DownloadService so every step is visible in the in-app log. */
    private static volatile CtxLog ctxLog;

    public interface CtxLog {
        void log(String line);
    }

    public static void setCtxLog(CtxLog l) {
        ctxLog = l;
    }

    /** Log to logcat AND to the in-app log panel. */
    private static void logi(String msg) {
        Log.i(TAG, msg);
        CtxLog l = ctxLog;
        if (l != null) {
            try {
                l.log(msg);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void logw(String msg) {
        Log.w(TAG, msg);
        CtxLog l = ctxLog;
        if (l != null) {
            try {
                l.log(msg);
            } catch (Throwable ignored) {
            }
        }
    }
    private static final int THREADS = 4;

    /** GitHub 在国内握手常很慢，给足时间，避免 8s 就失败。 */
    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int READ_TIMEOUT_MS = 20000;
    /** 建立连接失败（握手超时/被掐断）时的重试次数。 */
    private static final int OPEN_RETRIES = 3;
    /** 单段读取中途失败（如 read timeout）时的重试次数，从已写入位置续传。 */
    private static final int SEG_RETRIES = 12;

    /**
     * 动态分段的块大小：线程不再各自承包一整段，而是从共享游标领取一块就下。
     * 某块失败只重试这块，慢的连接不会拖住整次下载。
     */
    private static final long CHUNK_SIZE = 1024L * 1024L;

    /** 远程仓库的最新 Release 信息 */
    public static final class ReleaseInfo {
        public final String tag;
        public final String version;
        public final String apkName;
        public final String apkUrl;
        public final long sizeBytes;
        public final String body;

        ReleaseInfo(JSONObject release, String preferAssetPrefix) {
            this.tag = release.optString("tag_name", "");
            this.version = this.tag.startsWith("v") ? this.tag.substring(1) : this.tag;
            this.body = release.optString("body", "");
            JSONArray assets = release.optJSONArray("assets");
            JSONObject chosen = null;
            if (assets != null) {
                for (int i = 0; i < assets.length() && chosen == null; i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a != null && a.optString("name", "").endsWith(".apk")
                            && (preferAssetPrefix == null || a.optString("name", "").startsWith(preferAssetPrefix))) {
                        chosen = a;
                    }
                }
                if (chosen == null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a != null && a.optString("name", "").endsWith(".apk")) {
                            chosen = a;
                            break;
                        }
                    }
                }
            }
            if (chosen != null) {
                this.apkName = chosen.optString("name", "");
                this.apkUrl = chosen.optString("browser_download_url", "");
                this.sizeBytes = chosen.optLong("size", 0);
            } else {
                this.apkName = "";
                this.apkUrl = "";
                this.sizeBytes = 0;
            }
        }

        public boolean hasApk() {
            return apkUrl != null && !apkUrl.isEmpty();
        }
    }

    public static final class Checker {
        private final String repo;
        private final String preferAssetPrefix;

        public Checker(String repo, String preferAssetPrefix) {
            this.repo = repo;
            this.preferAssetPrefix = preferAssetPrefix;
        }

        public ReleaseInfo latest() throws Exception {
            String url = "https://api.github.com/repos/" + repo + "/releases/latest";
            HttpURLConnection conn = open(url);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "LanClipboard-Updater");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            String json = fetchBodyWithRetry(url);
            return new ReleaseInfo(new JSONObject(json), preferAssetPrefix);
        }

        /** 拉取全部 Release（不含草稿/预发布），按 tag 倒序，每个取 APK 资产。 */
        public List<ReleaseInfo> list() throws Exception {
            String url = "https://api.github.com/repos/" + repo + "/releases?per_page=30";
            HttpURLConnection conn = open(url);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "LanClipboard-Updater");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            String json = fetchBodyWithRetry(url);
            JSONArray arr = new JSONArray(json);
            List<ReleaseInfo> out = new java.util.ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject rel = arr.optJSONObject(i);
                if (rel == null) {
                    continue;
                }
                if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) {
                    continue;
                }
                ReleaseInfo info = new ReleaseInfo(rel, preferAssetPrefix);
                if (info.hasApk()) {
                    out.add(info);
                }
            }
            return out;
        }
    }

    public interface ProgressListener {
        void onProgress(long done, long total);
    }

    /**
     * 4 线程分段下载，支持断点续传（基于 Range 请求）。
     * GitHub 资产直链支持 Range 请求。
     *
     * @return 下载完成的文件；若已存在同版本完整文件则直接返回。
     */
    public static File download(Context ctx, String apkUrl, String fileName, ProgressListener listener) throws Exception {
        File dir = ctx.getExternalFilesDir("downloads");
        if (dir == null) {
            dir = ctx.getFilesDir();
        }
        if (dir != null && !dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File out = new File(dir, fileName);
        File part = new File(dir, fileName + ".part");

        // 先选出一个真正可用的下载源（国内镜像优先），
        // 后续所有分块请求都用它，不再回头碰 github.com。
        String source = resolveSource(apkUrl);
        if (source == null) {
            source = apkUrl;
        }
        final String dlUrl = source;
        long total = fetchLength(dlUrl);
        if (total <= 0) {
            // 服务器不支持分段，退回单线程普通下载
            return simpleDownload(ctx, dlUrl, fileName, listener);
        }

        File segFile = new File(dir, fileName + ".seg");
        // 完整判定必须同时满足：长度正确、无残留断点、目标不在。
        // 只靠长度会把内容损坏的旧 .part 当成成品，这是签名校验失败的根因。
        if (part.exists() && part.length() == total && !segFile.exists() && !out.exists()) {
            rename(part, out);
            if (listener != null) {
                listener.onProgress(total, total);
            }
            return out;
        }
        // 不完整的残留一律清掉，从头下
        if (part.exists() && part.length() != total) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
        if (segFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
        }

        // 动态分段：段区间只用于断点记录，实际下载由所有线程共享一个游标领取。
        // 哪个线程空闲就领下一块，某块失败只重试这块，慢连接不会拖住整次下载。
        long seg = total / THREADS;
        long[] starts = new long[THREADS];
        long[] ends = new long[THREADS];
        for (int i = 0; i < THREADS; i++) {
            starts[i] = i * seg;
            ends[i] = (i == THREADS - 1) ? total - 1 : (i + 1) * seg - 1;
        }
        long[] segPos = readSegments(segFile, THREADS, starts);
        final AtomicLong done = new AtomicLong(0);
        for (int i = 0; i < THREADS; i++) {
            done.addAndGet(segPos[i] - starts[i]);
        }
        // 各段已确认到达的位置，用于断点记录
        final long[] segDone = new long[THREADS];
        for (int i = 0; i < THREADS; i++) {
            segDone[i] = segPos[i];
        }
        // Resume point = the FIRST byte not yet written, i.e. the common prefix
        // of all segments. Using max() here was a real bug: on a fresh download
        // segPos == starts == [0, 13M, 26M, 39M], max() gave 39M, so the first
        // 37 chunks were skipped and the file came out full of zero holes.
        long prefix = total;
        for (int i = 0; i < THREADS; i++) {
            if (segPos[i] < prefix) {
                prefix = segPos[i];
            }
        }
        final long resumeChunk = Math.max(0, prefix / CHUNK_SIZE);

        final RandomAccessFile raf = new RandomAccessFile(part, "rw");
        final CountDownLatch latch = new CountDownLatch(THREADS);
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<Throwable>();
        final Object lock = new Object();

        // 按块索引调度：每块有固定编号，一块只会被一个线程领取，
        // 不会出现多线程重复下载同一区间；某块失败由它的线程一直重试，
        // 绝不会被跳过（跳过就会留下全零空洞）。
        final long chunkCount = (total + CHUNK_SIZE - 1) / CHUNK_SIZE;
        final java.util.concurrent.atomic.AtomicLong nextChunk =
                new java.util.concurrent.atomic.AtomicLong(resumeChunk);
        logi("[dl] start total=" + total + " chunks=" + chunkCount
                + " from=" + resumeChunk + " threads=" + THREADS);

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);

        for (int t = 0; t < THREADS; t++) {
            final int idx = t;
            pool.execute(() -> {
                try {
                    while (true) {
                        if (failure.get() != null) {
                            return;
                        }
                        long ci = nextChunk.getAndIncrement();
                        if (ci >= chunkCount) {
                            return;
                        }
                        long from = ci * CHUNK_SIZE;
                        long to = Math.min(total - 1, from + CHUNK_SIZE - 1);
                        if (from > to) {
                            return;
                        }
                        int fails = 0;
                        while (true) {
                            if (failure.get() != null) {
                                return;
                            }
                            try {
                                fetchRange(dlUrl, raf, from, to, lock, done);
                                synchronized (lock) {
                                    int si = (int) Math.min(THREADS - 1, from / seg);
                                    segDone[si] = Math.max(segDone[si], to + 1);
                                    segPos[si] = segDone[si];
                                    segFile.setLastModified(System.currentTimeMillis());
                                }
                                break;
                            } catch (Throwable e) {
                                fails++;
                                if (fails > SEG_RETRIES) {
                                    logi("[dl] chunk " + from + "-" + to
                                            + " give up after " + fails + ": " + shortErr(e));
                                    failure.compareAndSet(null, e);
                                    return;
                                }
                                logi("[dl] chunk " + from + "-" + to + " retry "
                                        + fails + "/" + SEG_RETRIES + " : " + shortErr(e));
                                try {
                                    Thread.sleep(600L * Math.min(fails, 6));
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        }
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                    logw("[dl] worker " + idx + " crashed: " + shortErr(e));
                } finally {
                    latch.countDown();
                }
            });
        }

        // 进度上报线程
        final long finalTotal = total;
        Thread reporter = new Thread(() -> {
            long lastDone = -1;
            while (latch.getCount() > 0) {
                long d = done.get();
                if (d != lastDone && listener != null) {
                    listener.onProgress(Math.min(d, finalTotal), finalTotal);
                    lastDone = d;
                }
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ignored) {
                }
            }
            if (listener != null) {
                listener.onProgress(finalTotal, finalTotal);
            }
        });
        reporter.start();

        latch.await();
        reporter.join();
        pool.shutdownNow();
        raf.close();
        // 任一线程失败都必须让整次下载失败，
        // 否则会留下长度正确、内容却是空洞的文件被当成成功
        if (failure.get() != null) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
            throw new IOException("下载失败：" + failure.get().getMessage());
        }
        // 校验没有空洞：RandomAccessFile 稀疏写入未覆盖区域会读成 0，长度却仍然正确
        if (!verifyNoHoles(part)) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
            throw new IOException("下载内容存在空洞（分段未写满），已删除文件，请重试");
        }
        writeSegments(segFile, segPos);

        long got = part.length();
        // 严格相等：短了是截断，长了是段错位/重写，两者内容都不可信
        if (got != total && total > 0) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
            throw new IOException("下载不完整：" + got + "/" + total + "，已清理残留，请重试");
        }
        if (got <= 0) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
            throw new IOException("下载失败：文件为空");
        }
        // 完成后清理断点信息
        if (segFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            segFile.delete();
        }
        rename(part, out);
        return out;
    }

    /** 读取每段已下载位置（断点续传）。返回每段当前 pos，无记录则回到段起点。 */
    private static long[] readSegments(File segFile, int threads, long[] starts) {
        long[] pos = starts.clone();
        if (segFile == null || !segFile.exists()) {
            return pos;
        }
        try {
            String text = new String(readAllBytes(segFile), "UTF-8");
            String[] lines = text.split("\n");
            for (String line : lines) {
                String s = line.trim();
                if (s.isEmpty()) {
                    continue;
                }
                int idxComma = s.indexOf(',');
                if (idxComma > 0) {
                    int seg = Integer.parseInt(s.substring(0, idxComma).trim());
                    long p = Long.parseLong(s.substring(idxComma + 1).trim());
                    if (seg >= 0 && seg < threads) {
                        pos[seg] = Math.max(starts[seg], p);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "read segments failed", t);
        }
        return pos;
    }

    /** 写入每段已下载位置到 sidecar。 */
    private static void writeSegments(File segFile, long[] pos) {
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < pos.length; i++) {
                sb.append(i).append(',').append(pos[i]).append('\n');
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(segFile, false);
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Throwable t) {
            Log.w(TAG, "write segments failed", t);
        }
    }

    /** 下载 [from, to] 闭区间并写入文件；必须拿到完整字节，否则抛错交给上层重试。 */
    private static void fetchRange(String url, RandomAccessFile raf, long from, long to,
                                    Object lock, AtomicLong done) throws IOException {
        long t0 = System.currentTimeMillis();
        logi("[chunk] request " + from + "-" + to + " (" + ((to - from + 1) / 1024) + "KB)");
        HttpURLConnection conn = openFollowing(url, "GET", "bytes=" + from + "-" + to);
        long t1 = System.currentTimeMillis();
        logi("[chunk] connected " + from + "-" + to + " in " + (t1 - t0) + "ms");
        try {
            int code = conn.getResponseCode();
            long t2 = System.currentTimeMillis();
            logi("[chunk] http=" + code + " " + from + "-" + to + " in " + (t2 - t1) + "ms");
            if (code == 200) {
                // 服务端无视 Range 回了整包：只有请求 0 起点时才可接受，否则会错位
                long len = conn.getContentLengthLong();
                if (from != 0 || to != len - 1) {
                    throw new IOException("range ignored (200) at " + from + "-" + to);
                }
            } else if (code != 206) {
                throw new IOException("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            byte[] buf = new byte[16384];
            long pos = from;
            int n;
            while (pos <= to && (n = in.read(buf)) != -1) {
                int want = (int) Math.min(n, to - pos + 1);
                synchronized (lock) {
                    raf.seek(pos);
                    raf.write(buf, 0, want);
                }
                done.addAndGet(want);
                pos += want;
            }
            if (pos != to + 1) {
                throw new IOException("short read " + (pos - from) + "/" + (to - from + 1));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        InputStream in = new java.io.FileInputStream(file);
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        in.close();
        return bos.toByteArray();
    }

    /**
     * Download URL candidates: GitHub direct link is often unreachable in CN.
     * Try direct first, then acceleration mirrors.
     */
    private static List<String> downloadCandidates(String apkUrl) {
        List<String> list = new ArrayList<String>();
        if (apkUrl.startsWith("https://github.com/")) {
            String rest = apkUrl.substring("https://github.com/".length());
            list.add("https://ghfast.top/https://github.com/" + rest);
            list.add("https://gh-proxy.com/https://github.com/" + rest);
            list.add("https://ghproxy.net/https://github.com/" + rest);
        }
        list.add(apkUrl);
        return list;
    }
    /**
     * 打开连接，手动跟随重定向。
     *
     * 为什么不用 setInstanceFollowRedirects(true)：Android 的 HttpURLConnection
     * 对跨主机重定向（github.com -> release-assets.githubusercontent.com）不可靠，
     * 且在部分实现上无法识别 302 后的新 Location，最终会拿到 302 本身的
     * `Content-Length: 0` 空响应体。这正是"下载成功但 APK 签名校验失败"的根因。
     */
    private static HttpURLConnection openFollowing(String startUrl, String method,
                                                    String rangeHeader) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < OPEN_RETRIES; attempt++) {
            try {
                String current = startUrl;
                for (int hop = 0; hop < 8; hop++) {
                    HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod(method);
                    conn.setRequestProperty("User-Agent", "LanClipboard-Updater");
                    conn.setRequestProperty("Accept", "*/*");
                    if (rangeHeader != null) {
                        conn.setRequestProperty("Range", rangeHeader);
                    }
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.isEmpty()) {
                            throw new IOException("redirect without Location @ " + current);
                        }
                        if (!loc.startsWith("http")) {
                            loc = new URL(new URL(current), loc).toString();
                        }
                        current = loc;
                        continue;
                    }
                    if (code == 200 || code == 206) {
                        Log.i(TAG, "reachable: " + current + " -> " + code);
                        return conn;
                    }
                    conn.disconnect();
                    throw new IOException("HTTP " + code + " @ " + current);
                }
                throw new IOException("too many redirects @ " + startUrl);
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "open failed (" + (attempt + 1) + "/" + OPEN_RETRIES + "): " + e.getMessage());
                if (attempt + 1 < OPEN_RETRIES) {
                    try {
                        Thread.sleep(1500L * (attempt + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        throw last == null ? new IOException("无法连接：" + startUrl) : last;
    }

    /** 用 1 字节 GET 拿真实总长；release CDN 不支持 HEAD，HEAD 会返回 0。 */
    /**
     * Try every candidate (mirrors first, direct github.com last) and return the
     * first one that answers Range properly. Reusing that URL for the whole
     * download avoids falling back to an unreachable host on every chunk.
     * Returns null when no candidate works.
     */
    private static String resolveSource(String apkUrl) {
        int no = 0;
        for (String candidate : downloadCandidates(apkUrl)) {
            no++;
            HttpURLConnection conn = null;
            try {
                conn = openFollowing(candidate, "GET", "bytes=0-0");
                int code = conn.getResponseCode();
                logi("[probe] source#" + no + " " + shortHost(candidate) + " http=" + code);
                if (code == 206 || code == 200) {
                    logi("[probe] using source#" + no + " " + shortHost(candidate));
                    return candidate;
                }
            } catch (Throwable e) {
                logi("[probe] source#" + no + " " + shortHost(candidate) + " failed: " + shortErr(e));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        logi("[probe] no usable source for " + shortHost(apkUrl));
        return null;
    }

    private static String shortHost(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Throwable ignored) {
            return url;
        }
    }

    private static String shortErr(Throwable e) {
        if (e == null) {
            return "unknown";
        }
        String m = e.getMessage();
        if (m == null || m.isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private static long fetchLength(String url) throws IOException {
        HttpURLConnection conn = openFollowing(url, "GET", "bytes=0-0");
        try {
            String cr = conn.getHeaderField("Content-Range");
            if (cr != null) {
                int slash = cr.lastIndexOf('/');
                if (slash > 0) {
                    String tail = cr.substring(slash + 1).trim();
                    if (!"*".equals(tail)) {
                        return Long.parseLong(tail);
                    }
                }
            }
            long total = conn.getContentLengthLong();
            return total > 0 ? total : -1;
        } finally {
            conn.disconnect();
        }
    }


    private static File simpleDownload(Context ctx, String apkUrl, String fileName, ProgressListener listener) throws Exception {
        File dir = ctx.getExternalFilesDir("downloads");
        if (dir == null) {
            dir = ctx.getFilesDir();
        }
        File out = new File(dir, fileName);
        HttpURLConnection conn = openFollowing(apkUrl, "GET", null);
        int code = conn.getResponseCode();
        if (code != 200 && code != 206) {
            conn.disconnect();
            throw new IOException("下载失败 HTTP " + code);
        }
        long total = conn.getContentLengthLong();
        InputStream in = conn.getInputStream();
        java.io.FileOutputStream fos = new java.io.FileOutputStream(out, false);
        byte[] buf = new byte[8192];
        long done = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            fos.write(buf, 0, n);
            done += n;
            if (listener != null) {
                listener.onProgress(done, total);
            }
        }
        fos.flush();
        fos.close();
        in.close();
        conn.disconnect();
        // 完整性校验：长度不符说明下载被截断或内容错误，必须失败而非返回损坏文件
        if (total > 0 && done != total) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IOException("下载不完整：只拿到 " + done + "/" + total + " 字节，已删除损坏文件");
        }
        if (done <= 0) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IOException("下载失败：文件为空");
        }
        return out;
    }

    /** 删除指定 APK 及其 .part/.seg 残留文件。 */
    public static boolean deleteApkWithResidue(Context ctx, File apk) {
        boolean ok;
        try {
            ok = apk.delete();
        } catch (Throwable t) {
            ok = false;
        }
        File dir = apk.getParentFile();
        if (dir != null) {
            String name = apk.getName();
            //noinspection ResultOfMethodCallIgnored
            new File(dir, name + ".part").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(dir, name + ".seg").delete();
        }
        return ok;
    }

    private static void rename(File from, File to) {
        if (from.exists()) {
            if (to.exists()) {
                //noinspection ResultOfMethodCallIgnored
                to.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            from.renameTo(to);
        }
    }

    /** 解析语义版本号，用于比较 "1.1" vs "1.2"。返回 null 表示解析失败。 */
    public static int[] parseVersion(String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        if (s.startsWith("v")) {
            s = s.substring(1);
        }
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    /** 返回 a 是否严格大于 b（逐段比较，缺省补 0）。 */
    public static boolean greater(int[] a, int[] b) {
        if (a == null || b == null) {
            return false;
        }
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int va = i < a.length ? a[i] : 0;
            int vb = i < b.length ? b[i] : 0;
            if (va != vb) {
                return va > vb;
            }
        }
        return false;
    }

    /**
     * 打开连接：大超时 + 失败重试（指数退避）。
     * GitHub 在国内经常握手超时或被中途掐断（unexpected end of stream），
     * 单次 8s 超时几乎必失败，所以这里放宽超时并重试。
     */
    private static HttpURLConnection open(String url) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < OPEN_RETRIES; attempt++) {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "LanClipboard-Updater");
                conn.setRequestProperty("Accept", "*/*");
                // 不在此处 connect()，交由调用方设好 header 后再连
                return conn;
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "open failed (" + (attempt + 1) + "/" + OPEN_RETRIES + "): " + url + " -> " + e.getMessage());
                if (attempt + 1 < OPEN_RETRIES) {
                    try {
                        Thread.sleep(1500L * (attempt + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        throw last == null ? new IOException("无法连接：" + url) : last;
    }

    /** 读取整个响应体，遇到连接被掐断等异常时重试。 */
    private static String fetchBodyWithRetry(String url) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < OPEN_RETRIES; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = open(url);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
                int code = conn.getResponseCode();
                if (code != 200) {
                    InputStream es = conn.getErrorStream();
                    String msg = es == null ? "" : readStream(es);
                    throw new IOException("GitHub API HTTP " + code + ": " + msg);
                }
                InputStream in = conn.getInputStream();
                return readStream(in);
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "fetch failed (" + (attempt + 1) + "/" + OPEN_RETRIES + "): " + e.getMessage());
                if (attempt + 1 < OPEN_RETRIES) {
                    try {
                        Thread.sleep(1500L * (attempt + 1));
                    } catch (InterruptedException ignored) {
                    }
                }
            } catch (Exception e) {
                throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw last == null ? new IOException("请求失败：" + url) : last;
    }

    /**
     * 检测文件是否存在大段全 0 空洞。
     * RandomAccessFile 以 rw 打开、seek 到从未写入的位置再 close，Linux/Android 会留下
     * 稀疏空洞：length() 完全正常，但读出来全是 0。分段下载每一段都必须真正落盘，
     * 这里做兜底拦截。
     */
    private static boolean verifyNoHoles(File f) {
        final int block = 64 * 1024;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[block];
            int read;
            while ((read = in.read(buf)) != -1) {
                if (read < block) {
                    // 尾块不足一块，不参与判断
                    return true;
                }
                if (isAllZero(buf, read)) {
                    Log.w(TAG, "detected zero hole in " + f.getName());
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "hole check failed", t);
            // 校验本身出错不应误判为坏文件
            return true;
        }
    }

    private static boolean isAllZero(byte[] buf, int len) {
        for (int i = 0; i < len; i++) {
            if (buf[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readStream(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private UpdateClient() {
    }
}