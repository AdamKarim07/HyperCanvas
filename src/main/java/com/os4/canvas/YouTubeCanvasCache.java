// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** Separate 2 GB LRU cache for video-only YouTube Music videos (.webm / .mp4), sequential downloads only. */
final class YouTubeCanvasCache {
    static final String DIR_NAME = "youtube-canvas-videos";
    static final long MAX_VIDEO = 64L * 1024L * 1024L;
    private static final long MAX_TOTAL = 2L * 1024L * 1024L * 1024L;
    private static final long CHUNK_BYTES = 2L * 1024L * 1024L;
    private static final long TOTAL_DEADLINE_SEC = 180L;

    private static final Pattern CACHE_KEY_RE = Pattern.compile("^[A-Za-z0-9_-]{11}_[0-9]{1,4}\\.(webm|mp4)$");
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> pending = new HashSet<>();
    private static final AtomicReference<HttpURLConnection> currentConn = new AtomicReference<>();
    private static volatile long generation;

    private YouTubeCanvasCache() {}

    static long currentGeneration() {
        return generation;
    }

    static synchronized void cancelPending() {
        generation++;
        pending.clear();
        final HttpURLConnection conn = currentConn.getAndSet(null);
        if (conn != null) {
            deadlines.execute(() -> {
                try { conn.disconnect(); } catch (Throwable ignored) { }
            });
        }
    }

    static String makeCacheKey(String videoId, int itag, String ext) {
        String key = videoId + "_" + itag + "." + ext;
        return CACHE_KEY_RE.matcher(key).matches() ? key : "";
    }

    static boolean isYouTubeMediaUrl(String value) {
        if (value == null || value.length() > 8192) return false;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("googlevideo.com") || host.endsWith(".googlevideo.com");
        } catch (Exception ignored) {
            return false;
        }
    }

    static File dir(Context context) {
        return new File(context.getCacheDir(), DIR_NAME);
    }

    static File file(Context context, String cacheKey) {
        if (context == null || cacheKey == null || !CACHE_KEY_RE.matcher(cacheKey).matches()) return null;
        return new File(dir(context), cacheKey);
    }

    static int count(Context context) {
        if (context == null) return 0;
        File[] files = dir(context).listFiles((d, name) -> name.endsWith(".webm") || name.endsWith(".mp4"));
        return files == null ? 0 : files.length;
    }

    static void touch(File file) {
        if (file != null && file.isFile()) file.setLastModified(System.currentTimeMillis());
    }

    static final class DownloadResult {
        final boolean ok;
        final boolean permanentHttpFail;
        final boolean trimFallback;
        final long bytes;
        final long savedBytes;
        final long elapsedMs;
        final String keptRanges;
        final long origDurMs;
        final String detail;

        DownloadResult(boolean ok, boolean permanentHttpFail, boolean trimFallback,
                       long bytes, long savedBytes, long elapsedMs,
                       String keptRanges, long origDurMs, String detail) {
            this.ok = ok;
            this.permanentHttpFail = permanentHttpFail;
            this.trimFallback = trimFallback;
            this.bytes = bytes;
            this.savedBytes = savedBytes;
            this.elapsedMs = elapsedMs;
            this.keptRanges = keptRanges == null ? "" : keptRanges;
            this.origDurMs = Math.max(0L, origDurMs);
            this.detail = detail;
        }
    }

    private static final class Diag {
        int chunkIdx;
        int chunks;
        int retries;
        long maxChunkMs;
        String mode = "RangeHdr";
        String host = "-";
        String first403 = "";
    }

    private static final class HttpFailException extends IOException {
        final int code;
        HttpFailException(int code, String gvs, String body) {
            super(buildMsg(code, gvs, body));
            this.code = code;
        }

        private static String buildMsg(int code, String gvs, String body) {
            StringBuilder sb = new StringBuilder("HTTP ").append(code);
            if (gvs != null && !gvs.isEmpty()) sb.append(" gvs=").append(gvs);
            if (body != null && !body.isEmpty()) sb.append(" body=").append(body);
            return sb.toString();
        }
    }

    static DownloadResult downloadTrimmedWebmBlocking(Context context, String cacheKey, String streamUrl,
                                                      long totalFileBytes, long hdrEndByte,
                                                      List<long[]> skips, long fallbackDurMs,
                                                      String userAgent, long token) {
        long started = SystemClock.elapsedRealtime();
        File target = file(context, cacheKey);
        if (target == null || !isYouTubeMediaUrl(streamUrl) || totalFileBytes <= 0L
                || totalFileBytes > MAX_VIDEO || hdrEndByte <= 0L || hdrEndByte > 262_144L
                || skips == null || skips.isEmpty()) {
            return new DownloadResult(false, false, true, 0L, 0L, 0L, "", fallbackDurMs, "trim_skip");
        }

        synchronized (YouTubeCanvasCache.class) {
            if (token != generation) {
                return new DownloadResult(false, false, false, 0L, 0L, 0L, "", fallbackDurMs, "cancelled");
            }
            if (target.isFile() && target.length() > 0L) {
                touch(target);
                context.getContentResolver().notifyChange(CanvasProvider.URI, null);
                return new DownloadResult(true, false, false, target.length(), 0L, 0L, "", fallbackDurMs, "cached");
            }
            if (!pending.add(cacheKey)) {
                return new DownloadResult(false, false, false, 0L, 0L, 0L, "", fallbackDurMs, "in_flight");
            }
        }

        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean(false);
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            expired.set(true);
            HttpURLConnection conn = active.get();
            if (conn != null) conn.disconnect();
        }, TOTAL_DEADLINE_SEC, TimeUnit.SECONDS);

        File parent = target.getParentFile();
        File hdrFile = new File(parent, target.getName() + "." + token + ".hdr");
        File tmp = new File(parent, target.getName() + "." + token + ".trim");
        List<File> runFiles = new ArrayList<>();
        Diag diag = new Diag();
        diag.host = safeHost(streamUrl);
        long downloadedBytes = 0L;
        boolean useRangeQuery = false;
        boolean permanentFail = false;

        try {
            parent.mkdirs();
            purgeStaleTemps(parent, token);
            long hdrGot = fetchRangeWithRetry(streamUrl, userAgent, hdrFile, 0L, hdrEndByte, 0L,
                    hdrEndByte + 1L, active, expired, token, diag, new boolean[]{useRangeQuery});
            useRangeQuery = "RangeQry".equals(diag.mode);
            if (hdrGot != hdrEndByte + 1L) {
                return new DownloadResult(false, false, true, hdrGot, 0L,
                        SystemClock.elapsedRealtime() - started, "", fallbackDurMs, "hdr_size_mismatch");
            }
            downloadedBytes += hdrGot;
            byte[] hdrBytes = readFileFully(hdrFile);
            YouTubeWebmTrimmer.Header parsed = YouTubeWebmTrimmer.parseHeader(hdrBytes);
            if (parsed == null) {
                return new DownloadResult(false, false, true, downloadedBytes, 0L,
                        SystemClock.elapsedRealtime() - started, "", fallbackDurMs, "hdr_parse_fail");
            }
            long origDur = parsed.origDurationMs > 0L ? parsed.origDurationMs : fallbackDurMs;
            YouTubeWebmTrimmer.Plan plan = YouTubeWebmTrimmer.buildPlan(parsed, totalFileBytes, skips, fallbackDurMs);
            if (plan == null) {
                return new DownloadResult(false, false, true, downloadedBytes, 0L,
                        SystemClock.elapsedRealtime() - started, "", origDur, "trim_not_worth_it");
            }

            boolean[] qryFlag = new boolean[]{useRangeQuery};
            for (int rIdx = 0; rIdx < plan.runs.size(); rIdx++) {
                YouTubeWebmTrimmer.KeepRun run = plan.runs.get(rIdx);
                File rf = new File(parent, target.getName() + "." + token + ".r" + rIdx);
                runFiles.add(rf);
                long runOff = 0L;
                long runLen = run.byteLen();
                while (runOff < runLen) {
                    if (expired.get() || token != generation) throw new IOException("cancelled");
                    long remoteStart = run.startByte + runOff;
                    long remoteEnd = Math.min(run.endByte - 1L, remoteStart + CHUNK_BYTES - 1L);
                    long got = fetchRangeWithRetry(streamUrl, userAgent, rf, remoteStart, remoteEnd, runOff,
                            runLen, active, expired, token, diag, qryFlag);
                    if (got <= 0L) throw new IOException("empty_chunk");
                    runOff += got;
                    downloadedBytes += got;
                    diag.chunkIdx++;
                }
            }

            if (!YouTubeWebmTrimmer.rewrite(plan, runFiles, tmp, expired, token)) {
                return new DownloadResult(false, false, token == generation, downloadedBytes, 0L,
                        SystemClock.elapsedRealtime() - started, "", origDur,
                        token != generation ? "cancelled" : "rewrite_failed");
            }

            long finalSize = tmp.length();
            if (finalSize <= 0L || finalSize > MAX_VIDEO) {
                throw new IOException("bad_size:" + finalSize);
            }
            synchronized (YouTubeCanvasCache.class) {
                if (token != generation) throw new IOException("cancelled");
                if (!tmp.renameTo(target)) throw new IOException("rename_failed");
                touch(target);
                evictIfNeeded(target);
            }
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            long saved = Math.max(0L, totalFileBytes - downloadedBytes);
            String stats = "trim=" + plan.runs.size() + "r saved=" + saved + "B chunks=" + diag.chunks
                    + " retries=" + diag.retries + " maxChunk=" + diag.maxChunkMs + "ms";
            String okNote = diag.first403.isEmpty() ? stats : ("rescued_by_RangeQry(" + diag.first403 + ") " + stats);
            return new DownloadResult(true, false, false, finalSize, saved,
                    SystemClock.elapsedRealtime() - started, plan.keptRangesEncoded(), origDur, okNote);
        } catch (HttpFailException hf) {
            permanentFail = (hf.code == 403 || hf.code == 404 || hf.code == 410);
            String detail = hf.getClass().getSimpleName() + ":" + hf.getMessage()
                    + " [trim mode=" + diag.mode + " c=" + diag.chunkIdx + " host=" + diag.host + "]";
            return new DownloadResult(false, permanentFail, false, downloadedBytes, 0L,
                    SystemClock.elapsedRealtime() - started, "", fallbackDurMs, detail);
        } catch (IOException err) {
            String detail = err.getClass().getSimpleName() + ":" + err.getMessage()
                    + " [trim mode=" + diag.mode + " c=" + diag.chunkIdx + " host=" + diag.host + "]";
            return new DownloadResult(false, false, false, downloadedBytes, 0L,
                    SystemClock.elapsedRealtime() - started, "", fallbackDurMs, detail);
        } finally {
            deadline.cancel(false);
            HttpURLConnection conn = active.getAndSet(null);
            if (conn != null) conn.disconnect();
            if (hdrFile.exists()) hdrFile.delete();
            if (tmp.exists()) tmp.delete();
            for (File rf : runFiles) if (rf.exists()) rf.delete();
            synchronized (YouTubeCanvasCache.class) {
                if (token == generation) pending.remove(cacheKey);
            }
        }
    }

    private static long fetchRangeWithRetry(String streamUrl, String userAgent, File file,
                                            long remoteStart, long remoteEnd, long localOffset,
                                            long maxLocalBytes, AtomicReference<HttpURLConnection> active,
                                            AtomicBoolean expired, long token, Diag diag,
                                            boolean[] useRangeQuery) throws IOException {
        IOException lastErr = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) diag.retries++;
            long cStart = SystemClock.elapsedRealtime();
            try {
                diag.mode = useRangeQuery[0] ? "RangeQry" : "RangeHdr";
                long got = downloadRange(streamUrl, userAgent, file, remoteStart, remoteEnd, localOffset,
                        maxLocalBytes, useRangeQuery[0], false, active, expired, token, diag);
                long cMs = SystemClock.elapsedRealtime() - cStart;
                if (cMs > diag.maxChunkMs) diag.maxChunkMs = cMs;
                diag.chunks++;
                if (got != remoteEnd - remoteStart + 1L) throw new IOException("short_chunk:" + got);
                return got;
            } catch (HttpFailException hf) {
                lastErr = hf;
                if (hf.code == 403 && !useRangeQuery[0]) {
                    diag.first403 = "hdr403@c" + diag.chunkIdx + "(" + remoteStart + ")";
                    useRangeQuery[0] = true;
                    continue;
                }
                if (hf.code == 403 || hf.code == 404 || hf.code == 410) throw hf;
            } catch (IOException io) {
                if (expired.get() || token != generation) throw io;
                lastErr = io;
            }
            if (attempt < 2) {
                try { Thread.sleep(400L); } catch (InterruptedException ie) { throw new IOException("interrupted"); }
            }
        }
        throw lastErr != null ? lastErr : new IOException("range_failed");
    }

    private static byte[] readFileFully(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return b;
        }
    }

    static DownloadResult downloadBlocking(Context context, String cacheKey, String streamUrl,
                                           long expectedLen, String userAgent, long token) {
        long started = SystemClock.elapsedRealtime();
        File target = file(context, cacheKey);
        if (target == null || !isYouTubeMediaUrl(streamUrl)) {
            return new DownloadResult(false, true, false, 0L, 0L, 0L, "", 0L, "invalid_key_or_url");
        }
        if (expectedLen > MAX_VIDEO) {
            return new DownloadResult(false, true, false, 0L, 0L, 0L, "", 0L, "exceeds_64mb");
        }

        synchronized (YouTubeCanvasCache.class) {
            if (token != generation) {
                return new DownloadResult(false, false, false, 0L, 0L, 0L, "", 0L, "cancelled");
            }
            if (target.isFile() && target.length() > 0L) {
                touch(target);
                context.getContentResolver().notifyChange(CanvasProvider.URI, null);
                return new DownloadResult(true, false, false, target.length(), 0L, 0L, "", 0L, "cached");
            }
            if (!pending.add(cacheKey)) {
                return new DownloadResult(false, false, false, 0L, 0L, 0L, "", 0L, "in_flight");
            }
        }

        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean(false);
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            expired.set(true);
            HttpURLConnection conn = active.get();
            if (conn != null) conn.disconnect();
        }, TOTAL_DEADLINE_SEC, TimeUnit.SECONDS);

        File tmp = new File(target.getParentFile(), target.getName() + "." + token + ".part");
        boolean permanentFail = false;
        long offset = 0L;
        boolean useRangeQuery = false;
        Diag diag = new Diag();
        diag.host = safeHost(streamUrl);

        try {
            target.getParentFile().mkdirs();
            purgeStaleTemps(target.getParentFile(), token);
            if (expectedLen <= 0L) {
                diag.mode = "FullGET";
                offset = downloadWhole(streamUrl, userAgent, tmp, active, expired, token, diag);
            } else {
                while (offset < expectedLen) {
                    if (expired.get() || token != generation) throw new IOException("cancelled");
                    long end = Math.min(expectedLen - 1L, offset + CHUNK_BYTES - 1L);
                    long chunkLen = -1L;
                    IOException lastErr = null;
                    for (int attempt = 0; attempt < 3; attempt++) {
                        if (attempt > 0) diag.retries++;
                        long cStart = SystemClock.elapsedRealtime();
                        try {
                            diag.mode = useRangeQuery ? "RangeQry" : "RangeHdr";
                            long got = downloadRange(streamUrl, userAgent, tmp, offset, end, offset,
                                    expectedLen, useRangeQuery, true, active, expired, token, diag);
                            long cMs = SystemClock.elapsedRealtime() - cStart;
                            if (cMs > diag.maxChunkMs) diag.maxChunkMs = cMs;
                            diag.chunks++;
                            if (got == Long.MIN_VALUE) {
                                offset = tmp.length();
                                chunkLen = Long.MIN_VALUE;
                            } else {
                                chunkLen = got;
                            }
                            lastErr = null;
                            break;
                        } catch (HttpFailException hf) {
                            lastErr = hf;
                            if (hf.code == 403 && !useRangeQuery) {
                                diag.first403 = "hdr403@c" + diag.chunkIdx + "(" + offset + ")";
                                useRangeQuery = true;
                                continue;
                            }
                            if (hf.code == 403 || hf.code == 404 || hf.code == 410) {
                                permanentFail = true;
                                throw hf;
                            }
                        } catch (IOException io) {
                            if (expired.get() || token != generation) throw io;
                            lastErr = io;
                        }
                        if (attempt < 2) {
                            try { Thread.sleep(400L); } catch (InterruptedException ie) { throw new IOException("interrupted"); }
                        }
                    }
                    if (lastErr != null) throw lastErr;
                    if (chunkLen == Long.MIN_VALUE) break;
                    if (chunkLen <= 0L) throw new IOException("empty_chunk");
                    offset += chunkLen;
                    diag.chunkIdx++;
                }
                if (expectedLen > 0L && offset != expectedLen && tmp.length() != expectedLen) {
                    throw new IOException("short_file:" + offset + "/" + expectedLen);
                }
            }

            long finalSize = tmp.length();
            if (finalSize <= 0L || finalSize > MAX_VIDEO) {
                throw new IOException("bad_size:" + finalSize);
            }

            synchronized (YouTubeCanvasCache.class) {
                if (token != generation) throw new IOException("cancelled");
                if (!tmp.renameTo(target)) throw new IOException("rename_failed");
                touch(target);
                evictIfNeeded(target);
            }
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            String stats = "chunks=" + diag.chunks + " retries=" + diag.retries + " maxChunk=" + diag.maxChunkMs + "ms";
            String okNote = diag.first403.isEmpty() ? stats : ("rescued_by_RangeQry(" + diag.first403 + ") " + stats);
            return new DownloadResult(true, false, false, finalSize, 0L,
                    SystemClock.elapsedRealtime() - started, "", 0L, okNote);
        } catch (IOException err) {
            StringBuilder detail = new StringBuilder();
            detail.append(err.getClass().getSimpleName()).append(':').append(err.getMessage());
            detail.append(" [mode=").append(diag.mode)
                    .append(" c=").append(diag.chunkIdx)
                    .append(" off=").append(offset).append('/').append(expectedLen)
                    .append(" host=").append(diag.host);
            if (!diag.first403.isEmpty()) detail.append(" prev=").append(diag.first403);
            detail.append(']');
            return new DownloadResult(false, permanentFail, false, offset, 0L,
                    SystemClock.elapsedRealtime() - started, "", 0L, detail.toString());
        } finally {
            deadline.cancel(false);
            HttpURLConnection conn = active.getAndSet(null);
            if (conn != null) conn.disconnect();
            if (tmp.exists()) tmp.delete();
            synchronized (YouTubeCanvasCache.class) {
                if (token == generation) pending.remove(cacheKey);
            }
        }
    }

    private static long downloadRange(String url, String ua, File tmp, long start, long end,
                                      long localOffset, long maxLocalBytes, boolean useRangeQuery,
                                      boolean allowWhole200, AtomicReference<HttpURLConnection> active,
                                      AtomicBoolean expired, long token, Diag diag) throws IOException {
        String current = url;
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (expired.get() || token != generation) throw new IOException("cancelled");
            if (!isYouTubeMediaUrl(current)) throw new IOException("bad_host");
            String reqUrl = useRangeQuery ? appendRangeParam(current, start, end) : current;
            diag.host = safeHost(reqUrl);
            HttpURLConnection conn = (HttpURLConnection) new URL(reqUrl).openConnection();
            active.set(conn);
            currentConn.set(conn);
            if (expired.get() || token != generation) {
                currentConn.compareAndSet(conn, null);
                active.compareAndSet(conn, null);
                conn.disconnect();
                throw new IOException("cancelled");
            }
            boolean completed = false;
            try {
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(15_000);
                conn.setRequestProperty("User-Agent", ua);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (!useRangeQuery) {
                    conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
                }
                conn.setInstanceFollowRedirects(false);
                int status = conn.getResponseCode();
                if (status >= 300 && status < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null) throw new IOException("missing_redirect");
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (status == 200) {
                    long chunkMax = end - start + 1L;
                    long cl = conn.getContentLengthLong();
                    if (useRangeQuery) {
                        if (allowWhole200 && cl > chunkMax + 1024L && start == 0L && localOffset == 0L && cl <= MAX_VIDEO) {
                            long n = streamToFile(conn.getInputStream(), tmp, 0L, expired, token, MAX_VIDEO);
                            completed = true;
                            return n > 0L ? Long.MIN_VALUE : 0L;
                        }
                        if (!allowWhole200 && cl > chunkMax + 1024L) {
                            throw new IOException("server_ignored_range");
                        }
                        long maxAllowed = Math.min(MAX_VIDEO, maxLocalBytes);
                        long n = streamToFile(conn.getInputStream(), tmp, localOffset, expired, token, maxAllowed);
                        completed = true;
                        return n;
                    } else if (allowWhole200 && start == 0L && localOffset == 0L) {
                        if (cl > MAX_VIDEO) throw new IOException("exceeds_64mb");
                        streamToFile(conn.getInputStream(), tmp, 0L, expired, token, MAX_VIDEO);
                        completed = true;
                        return Long.MIN_VALUE;
                    }
                }
                if (status != 206) {
                    throw new HttpFailException(status, conn.getHeaderField("X-Gvs-Error"), readErrorSnippet(conn));
                }
                long maxAllowed = Math.min(MAX_VIDEO, maxLocalBytes);
                long n = streamToFile(conn.getInputStream(), tmp, localOffset, expired, token, maxAllowed);
                completed = true;
                return n;
            } finally {
                currentConn.compareAndSet(conn, null);
                active.compareAndSet(conn, null);
                if (!completed) conn.disconnect();
            }
        }
        throw new IOException("too_many_redirects");
    }

    private static long downloadWhole(String url, String ua, File tmp,
                                      AtomicReference<HttpURLConnection> active,
                                      AtomicBoolean expired, long token, Diag diag) throws IOException {
        String current = url;
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (expired.get() || token != generation) throw new IOException("cancelled");
            if (!isYouTubeMediaUrl(current)) throw new IOException("bad_host");
            diag.host = safeHost(current);
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            active.set(conn);
            currentConn.set(conn);
            if (expired.get() || token != generation) {
                currentConn.compareAndSet(conn, null);
                active.compareAndSet(conn, null);
                conn.disconnect();
                throw new IOException("cancelled");
            }
            boolean completed = false;
            try {
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(15_000);
                conn.setRequestProperty("User-Agent", ua);
                conn.setRequestProperty("Accept", "*/*");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setInstanceFollowRedirects(false);
                int status = conn.getResponseCode();
                if (status >= 300 && status < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null) throw new IOException("missing_redirect");
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (status != 200) {
                    throw new HttpFailException(status, conn.getHeaderField("X-Gvs-Error"), readErrorSnippet(conn));
                }
                long cl = conn.getContentLengthLong();
                if (cl > MAX_VIDEO) throw new IOException("exceeds_64mb");
                long n = streamToFile(conn.getInputStream(), tmp, 0L, expired, token, MAX_VIDEO);
                completed = true;
                return n;
            } finally {
                currentConn.compareAndSet(conn, null);
                active.compareAndSet(conn, null);
                if (!completed) conn.disconnect();
            }
        }
        throw new IOException("too_many_redirects");
    }

    private static long streamToFile(InputStream in, File tmp, long baseOffset,
                                     AtomicBoolean expired, long token, long maxAllowed) throws IOException {
        long written = 0L;
        try (InputStream input = in; RandomAccessFile raf = new RandomAccessFile(tmp, "rw")) {
            if (baseOffset == 0L) {
                raf.setLength(0L);
            } else {
                if (raf.length() < baseOffset) throw new IOException("offset_gap");
                if (raf.length() > baseOffset) raf.setLength(baseOffset);
            }
            raf.seek(baseOffset);
            byte[] buf = new byte[32768];
            int n;
            while ((n = input.read(buf)) != -1) {
                if (expired.get() || token != generation) throw new IOException("cancelled");
                written += n;
                if (baseOffset + written > maxAllowed) throw new IOException("size_limit");
                raf.write(buf, 0, n);
            }
        }
        return written;
    }

    private static String appendRangeParam(String url, long start, long end) {
        if (url.contains("&range=") || url.contains("?range=")) {
            return url.replaceAll("([?&])range=[^&]*", "$1range=" + start + "-" + end);
        }
        return url + (url.contains("?") ? "&" : "?") + "range=" + start + "-" + end;
    }

    private static String safeHost(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "-" : h;
        } catch (Exception ignored) {
            return "-";
        }
    }

    private static String readErrorSnippet(HttpURLConnection conn) {
        InputStream es = null;
        try {
            es = conn.getErrorStream();
            if (es == null) return "";
            byte[] buf = new byte[160];
            int total = 0;
            while (total < buf.length) {
                int n = es.read(buf, total, buf.length - total);
                if (n <= 0) break;
                total += n;
            }
            if (total <= 0) return "";
            String s = new String(buf, 0, total, StandardCharsets.UTF_8);
            s = s.replaceAll("[\\r\\n\\t]+", " ").replaceAll("[^\\x20-\\x7E]", "").trim();
            return s.length() > 90 ? s.substring(0, 90) : s;
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (es != null) try { es.close(); } catch (IOException ignored) { }
        }
    }

    private static void evictIfNeeded(File keep) {
        File[] files = keep.getParentFile().listFiles((d, name) -> name.endsWith(".webm") || name.endsWith(".mp4"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        long total = 0L;
        for (File f : files) total += f.length();
        for (int i = 0; i < files.length && total > MAX_TOTAL; i++) {
            if (!files[i].equals(keep) && files[i].delete()) total -= files[i].length();
        }
    }

    static long totalBytes(Context context) {
        if (context == null) return 0L;
        File[] files = dir(context).listFiles((d, name) -> name.endsWith(".webm") || name.endsWith(".mp4"));
        if (files == null) return 0L;
        long total = 0L;
        for (File f : files) total += f.length();
        return total;
    }

    static synchronized void deleteOtherQualities(Context context, String videoId, String keepCacheKey) {
        if (context == null || videoId == null || videoId.isEmpty()) return;
        String prefix = videoId + "_";
        File[] files = dir(context).listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(prefix) && !n.equals(keepCacheKey) && (n.endsWith(".webm") || n.endsWith(".mp4"))) {
                f.delete();
            }
        }
    }

    private static void purgeStaleTemps(File parent, long keepToken) {
        if (parent == null || !parent.isDirectory()) return;
        String keep = "." + keepToken + ".";
        File[] files = parent.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if ((n.endsWith(".hdr") || n.endsWith(".trim") || n.endsWith(".part") || n.matches(".*\\.r[0-9]+$"))
                    && !n.contains(keep)) {
                f.delete();
            }
        }
    }

    static void clear(Context context) {
        synchronized (YouTubeCanvasCache.class) {
            cancelPending();
            if (context == null) return;
            File[] files = dir(context).listFiles();
            if (files != null) for (File f : files) f.delete();
            YouTubeLookupStore.clear(context);
        }
        YouTubeCanvasFetcher.onCacheCleared();
        context.getContentResolver().notifyChange(CanvasProvider.URI, null);
    }

}
