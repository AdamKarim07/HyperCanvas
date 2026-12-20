// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** A bounded video cache; disabling the extension invalidates every pending download. */
final class CanvasCache {
    private static final long MAX_VIDEO = 16L * 1024 * 1024, MAX_TOTAL = 48L * 1024 * 1024;
    private static final int MAX_PLAYLIST = 512 * 1024;
    // At most three cached tracks can download; a slow neighbor cannot block the live track.
    private static final ExecutorService worker = Executors.newFixedThreadPool(3);
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> pending = new HashSet<>();
    private static volatile long generation;
    private static volatile Set<String> window = java.util.Collections.emptySet();
    static synchronized void window(Context context, Set<String> tracks) {
        window = java.util.Collections.unmodifiableSet(new HashSet<>(tracks));
        File[] files = new File(context.getCacheDir(), "canvas-videos").listFiles();
        if (files != null) for (File file : files) {
            String name = file.getName();
            if (name.endsWith(".mp4") && !tracks.contains("spotify:track:" + name.substring(0, name.length() - 4))) file.delete();
        }
    }
    static boolean allowed(String track) { return window.isEmpty() || window.contains(track); }
    static File file(Context context, String track) {
        String canonical = CanvasPolicy.track(track);
        if (canonical.isEmpty()) return null;
        return new File(new File(context.getCacheDir(), "canvas-videos"), canonical.substring(14) + ".mp4");
    }
    static synchronized void clear(Context context) {
        generation++;
        pending.clear();
        window = java.util.Collections.emptySet();
        File[] files = new File(context.getCacheDir(), "canvas-videos").listFiles();
        if (files != null) for (File file : files) file.delete();
    }
    static synchronized void fetch(Context context, String track, String url) {
        File target = file(context, track);
        if (target == null || !allowed(track) || target.isFile() || !pending.add(track)) return;
        long token = generation;
        worker.execute(() -> download(context, track, url, target, token));
    }
    private static boolean isHls(String url) {
        try {
            String path = new URI(url).getPath();
            return path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
        } catch (Exception ignored) {
            return url != null && url.toLowerCase(Locale.ROOT).contains(".m3u8");
        }
    }
    private static HttpURLConnection openFollowingRedirects(String url, AtomicReference<HttpURLConnection> active, AtomicBoolean expired) throws IOException {
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (expired.get()) throw new IOException("Canvas deadline exceeded");
            if (!CanvasPolicy.video(url)) throw new IOException("Unsupported Canvas host");
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            active.set(connection);
            if (expired.get()) { connection.disconnect(); throw new IOException("Canvas deadline exceeded"); }
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(4000);
            connection.setRequestProperty("Connection", "close");
            connection.setInstanceFollowRedirects(false);
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) throw new IOException("Missing redirect target");
                url = new URL(new URL(url), location).toString();
                continue;
            }
            if (status != 200) {
                connection.disconnect();
                throw new IOException("Canvas HTTP " + status);
            }
            return connection;
        }
        throw new IOException("Too many Canvas redirects");
    }
    private static String[] fetchPlaylist(String url, AtomicReference<HttpURLConnection> active, AtomicBoolean expired) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url, active, expired);
        try {
            String finalUrl = conn.getURL().toString();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int count, total = 0;
            try (InputStream in = conn.getInputStream()) {
                while ((count = in.read(buf)) != -1) {
                    if (expired.get() || (total += count) > MAX_PLAYLIST) throw new IOException("Playlist limit exceeded");
                    baos.write(buf, 0, count);
                }
            }
            return new String[]{finalUrl, new String(baos.toByteArray(), StandardCharsets.UTF_8)};
        } finally {
            conn.disconnect();
        }
    }
    private static String pickBestVariant(String masterUrl, String body) throws IOException {
        String[] lines = body.split("\\r?\\n");
        String bestUrl = null;
        long bestScore = Long.MIN_VALUE;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
            String uri = null;
            for (int j = i + 1; j < lines.length; j++) {
                String next = lines[j].trim();
                if (next.isEmpty() || next.startsWith("#")) continue;
                uri = next;
                i = j;
                break;
            }
            if (uri == null) continue;
            String upper = line.toUpperCase(Locale.ROOT);
            String lower = line.toLowerCase(Locale.ROOT);
            long score = 0;
            boolean hdr = upper.contains("VIDEO-RANGE=PQ") || upper.contains("VIDEO-RANGE=HLG") || upper.contains("HDR");
            if (!hdr) score += 10_000_000L;
            if (lower.contains("avc1")) score += 1_000_000L;
            int width = 0;
            int resIdx = upper.indexOf("RESOLUTION=");
            if (resIdx >= 0) {
                int start = resIdx + 11;
                int x = upper.indexOf('X', start);
                if (x > start) {
                    try { width = Integer.parseInt(upper.substring(start, x).trim()); } catch (NumberFormatException ignored) { }
                }
            }
            if (width >= 720 && width <= 1080) score += 500_000L + width * 100L;
            else if (width > 1080) score += 400_000L;
            else score += width * 100L;
            if (score > bestScore) {
                bestScore = score;
                bestUrl = new URL(new URL(masterUrl), uri).toString();
            }
        }
        if (bestUrl == null) throw new IOException("No HLS variant found");
        return bestUrl;
    }
    private static List<String> resolveMediaUrls(String url, AtomicReference<HttpURLConnection> active, AtomicBoolean expired) throws IOException {
        if (!isHls(url)) return Collections.singletonList(url);
        String[] fetched = fetchPlaylist(url, active, expired);
        String currentUrl = fetched[0], body = fetched[1];
        if (body.contains("#EXT-X-STREAM-INF:")) {
            String variantUrl = pickBestVariant(currentUrl, body);
            fetched = fetchPlaylist(variantUrl, active, expired);
            currentUrl = fetched[0];
            body = fetched[1];
        }
        String mapUrl = null;
        boolean hasByteRange = false;
        List<String> segments = new ArrayList<>();
        for (String raw : body.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MAP:")) {
                int u = line.indexOf("URI=\"");
                if (u >= 0) {
                    int end = line.indexOf('"', u + 5);
                    if (end > u + 5) mapUrl = new URL(new URL(currentUrl), line.substring(u + 5, end)).toString();
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                hasByteRange = true;
            } else if (!line.startsWith("#")) {
                segments.add(new URL(new URL(currentUrl), line).toString());
            }
        }
        if (mapUrl != null) {
            boolean singleFile = hasByteRange || segments.isEmpty();
            if (!singleFile) {
                singleFile = true;
                for (String seg : segments) {
                    if (!mapUrl.equals(seg)) { singleFile = false; break; }
                }
            }
            if (singleFile) return Collections.singletonList(mapUrl);
            List<String> combined = new ArrayList<>(1 + Math.min(segments.size(), 60));
            combined.add(mapUrl);
            for (int i = 0; i < segments.size() && i < 60; i++) combined.add(segments.get(i));
            return combined;
        }
        if (segments.isEmpty()) throw new IOException("Empty HLS playlist");
        return segments.size() <= 60 ? segments : segments.subList(0, 60);
    }
    private static void download(Context context, String track, String url, File target, long token) {
        long started = android.os.SystemClock.elapsedRealtime();
        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        // Bound the entire attempt, including HLS resolution, redirects and slow reads.
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            expired.set(true);
            HttpURLConnection running = active.get();
            if (running != null) running.disconnect();
        }, 12, TimeUnit.SECONDS);
        File temporary = new File(target.getParentFile(), target.getName() + "." + token + ".part");
        try {
            if (token != generation || !allowed(track)) return;
            target.getParentFile().mkdirs();
            List<String> parts = resolveMediaUrls(url, active, expired);
            long size = 0;
            try (OutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[32768];
                for (String partUrl : parts) {
                    if (expired.get() || token != generation || !allowed(track)) throw new IOException("Canvas download canceled");
                    HttpURLConnection connection = openFollowingRedirects(partUrl, active, expired);
                    try {
                        long cl = connection.getContentLengthLong();
                        if (cl > MAX_VIDEO || (cl > 0 && size + cl > MAX_VIDEO)) throw new IOException("Canvas download rejected");
                        try (InputStream input = connection.getInputStream()) {
                            int count;
                            while ((count = input.read(buffer)) != -1) {
                                if (expired.get() || token != generation || !allowed(track) || (size += count) > MAX_VIDEO)
                                    throw new IOException("Canvas download canceled");
                                output.write(buffer, 0, count);
                            }
                        }
                    } finally {
                        connection.disconnect();
                    }
                }
            }
            if (size == 0) throw new IOException("Empty Canvas");
            synchronized (CanvasCache.class) {
                if (token != generation || !allowed(track)) return;
                if (!temporary.renameTo(target)) throw new IOException("Canvas cache could not be committed");
                File[] files = target.getParentFile().listFiles((dir, name) -> name.endsWith(".mp4"));
                if (files != null) {
                    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                    long total = 0; for (File file : files) total += file.length();
                    for (int i = 0; i < files.length && (total > MAX_TOTAL || files.length - i > 3); i++) {
                        if (!files[i].equals(target) && files[i].delete()) total -= files[i].length();
                    }
                }
            }
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            diagnostic(context, track + " download " + (android.os.SystemClock.elapsedRealtime() - started) + "ms " + size + " bytes");
        } catch (IOException error) {
            diagnostic(context, track + " download failed after " + (android.os.SystemClock.elapsedRealtime() - started) + "ms: " + error.getMessage());
        } finally {
            deadline.cancel(false);
            HttpURLConnection running = active.getAndSet(null);
            if (running != null) running.disconnect();
            temporary.delete();
            synchronized (CanvasCache.class) { if (token == generation) pending.remove(track); }
        }
    }
    private static synchronized void diagnostic(Context context, String message) {
        File file = new File(context.getCacheDir(), "canvas-download-times.txt");
        try (FileWriter writer = new FileWriter(file, file.length() < 16384)) {
            writer.write(System.currentTimeMillis() + " " + message + "\n");
        } catch (IOException ignored) { }
    }
}
