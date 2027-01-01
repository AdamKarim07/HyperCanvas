// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Separate 2 GB LRU local MP4 cache for Apple Music animated artwork (independent of Spotify's 4 GB cache). */
final class AppleCanvasCache {
    static final String DIR_NAME = "apple-canvas-videos";
    private static final long MAX_VIDEO = 32L * 1024L * 1024L;
    private static final long MAX_TOTAL = 2L * 1024L * 1024L * 1024L;
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> pending = new HashSet<>();
    private static volatile long generation;

    static boolean isAppleMediaUrl(String value) {
        if (value == null || value.length() > 4096) return false;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("mvod.itunes.apple.com")
                    || host.endsWith(".itunes.apple.com")
                    || host.endsWith(".mzstatic.com");
        } catch (Exception ignored) { return false; }
    }

    static String assetKey(String masterUrl, int quality) {
        if (masterUrl == null || masterUrl.isEmpty()) return "";
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((masterUrl + "|q" + quality).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(20);
            for (int i = 0; i < 10; i++) {
                int b = hash[i] & 0xff;
                sb.append(Character.forDigit(b >>> 4, 16));
                sb.append(Character.forDigit(b & 0x0f, 16));
            }
            return sb.toString();
        } catch (Exception ignored) { return ""; }
    }

    static File dir(Context context) {
        return new File(context.getCacheDir(), DIR_NAME);
    }

    static File file(Context context, String assetKey) {
        if (context == null || assetKey == null || !assetKey.matches("[a-f0-9]{16,32}")) return null;
        return new File(dir(context), assetKey + ".mp4");
    }

    static int count(Context context) {
        if (context == null) return 0;
        File[] files = dir(context).listFiles((d, name) -> name.endsWith(".mp4"));
        return files == null ? 0 : files.length;
    }

    static long totalBytes(Context context) {
        if (context == null) return 0L;
        File[] files = dir(context).listFiles((d, name) -> name.endsWith(".mp4"));
        if (files == null) return 0L;
        long total = 0L;
        for (File f : files) total += f.length();
        return total;
    }

    static void touch(File file) {
        if (file != null && file.isFile()) {
            try { file.setLastModified(System.currentTimeMillis()); } catch (Exception ignored) { }
        }
    }

    static synchronized void cancelPending() {
        generation++;
        pending.clear();
    }

    static boolean downloadBlocking(Context context, String assetKey, List<String> segmentUrls, String label) {
        File target = file(context, assetKey);
        if (target == null || segmentUrls == null || segmentUrls.isEmpty()) return false;
        if (target.isFile()) {
            touch(target);
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            return true;
        }
        long token;
        synchronized (AppleCanvasCache.class) {
            if (target.isFile()) { touch(target); return true; }
            if (!pending.add(assetKey)) return false;
            token = generation;
        }

        long started = android.os.SystemClock.elapsedRealtime();
        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            expired.set(true);
            HttpURLConnection running = active.getAndSet(null);
            if (running != null) running.disconnect();
        }, 25, TimeUnit.SECONDS);

        File cacheDir = target.getParentFile();
        if (cacheDir != null) cacheDir.mkdirs();
        File temporary = new File(cacheDir, target.getName() + "." + token + ".part");
        long totalSize = 0;

        try {
            if (token != generation) return false;
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[32768];
                for (String segUrl : segmentUrls) {
                    if (expired.get() || token != generation) throw new IOException("Apple download canceled");
                    HttpURLConnection conn = openAppleMedia(segUrl, active, expired);
                    try {
                        long cl = conn.getContentLengthLong();
                        if (cl > 0 && totalSize + cl > MAX_VIDEO) throw new IOException("Apple video exceeds 32MB limit");
                        try (InputStream input = conn.getInputStream()) {
                            int count;
                            while ((count = input.read(buffer)) != -1) {
                                if (expired.get() || token != generation || (totalSize += count) > MAX_VIDEO)
                                    throw new IOException("Apple download canceled or too large");
                                output.write(buffer, 0, count);
                            }
                        }
                    } finally {
                        conn.disconnect();
                        active.set(null);
                    }
                }
            }
            if (totalSize == 0) throw new IOException("Empty Apple video");

            synchronized (AppleCanvasCache.class) {
                if (token != generation) return false;
                if (!temporary.renameTo(target)) throw new IOException("Apple cache commit failed");
                touch(target);
                File[] files = cacheDir.listFiles((d, name) -> name.endsWith(".mp4"));
                if (files != null) {
                    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                    long total = 0;
                    for (File f : files) total += f.length();
                    for (int i = 0; i < files.length && total > MAX_TOTAL; i++) {
                        if (!files[i].equals(target) && files[i].delete()) total -= files[i].length();
                    }
                }
            }
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            AppleCanvasFetcher.log(context, "cached " + assetKey + " (" + label + ") "
                    + (android.os.SystemClock.elapsedRealtime() - started) + "ms " + totalSize + " bytes");
            return true;
        } catch (IOException e) {
            AppleCanvasFetcher.log(context, "download failed " + assetKey + " (" + label + ") "
                    + (android.os.SystemClock.elapsedRealtime() - started) + "ms: " + e.getMessage());
            return false;
        } finally {
            deadline.cancel(false);
            HttpURLConnection running = active.getAndSet(null);
            if (running != null) running.disconnect();
            temporary.delete();
            synchronized (AppleCanvasCache.class) {
                if (token == generation) pending.remove(assetKey);
            }
        }
    }

    private static HttpURLConnection openAppleMedia(String url, AtomicReference<HttpURLConnection> active,
                                                    AtomicBoolean expired) throws IOException {
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (expired.get()) throw new IOException("Apple deadline exceeded");
            if (!isAppleMediaUrl(url)) throw new IOException("Unsupported Apple media host");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            active.set(conn);
            if (expired.get()) { conn.disconnect(); throw new IOException("Apple deadline exceeded"); }
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)");
            conn.setInstanceFollowRedirects(false);
            int status = conn.getResponseCode();
            if (status >= 300 && status < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) throw new IOException("Missing redirect target");
                url = new URL(new URL(url), location).toString();
                continue;
            }
            if (status != 200) {
                conn.disconnect();
                throw new IOException("Apple media HTTP " + status);
            }
            return conn;
        }
        throw new IOException("Too many Apple media redirects");
    }

    static synchronized void clear(Context context) {
        cancelPending();
        if (context == null) return;
        File[] files = dir(context).listFiles();
        if (files != null) for (File f : files) f.delete();
        AppleLookupStore.clear(context);
        context.getContentResolver().notifyChange(CanvasProvider.URI, null);
    }

}
