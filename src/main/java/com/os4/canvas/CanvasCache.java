// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Persistent 4 GB LRU Spotify Canvas cache; downloads each video once and reuses it across tracks. */
final class CanvasCache {
    private static final long MAX_VIDEO = 16L * 1024L * 1024L;
    private static final long MAX_TOTAL = 4L * 1024L * 1024L * 1024L;
    private static final ExecutorService worker = Executors.newFixedThreadPool(3);
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> pending = new HashSet<>();
    private static volatile long generation;
    private static volatile Set<String> window = java.util.Collections.emptySet();

    static synchronized void window(Context context, Set<String> tracks) {
        // Keep completed .mp4 files permanently (up to 4 GB LRU); window only guards in-flight downloads.
        window = java.util.Collections.unmodifiableSet(new HashSet<>(tracks));
    }

    static boolean allowed(String track) { return window.isEmpty() || window.contains(track); }

    static File file(Context context, String track) {
        String canonical = CanvasPolicy.track(track);
        if (canonical.isEmpty()) return null;
        String mappedId = SpotifyLookupStore.getSpotifyId(context, canonical);
        String fileId = (mappedId != null && !mappedId.isEmpty()) ? mappedId : canonical.substring(14);
        return new File(new File(context.getCacheDir(), "canvas-videos"), fileId + ".mp4");
    }

    static void touch(File file) {
        if (file != null && file.isFile()) {
            try { file.setLastModified(System.currentTimeMillis()); } catch (Exception ignored) { }
        }
    }

    static synchronized void cancelPending() {
        generation++;
        pending.clear();
        window = java.util.Collections.emptySet();
    }

    static synchronized void clear(Context context) {
        cancelPending();
        File[] files = new File(context.getCacheDir(), "canvas-videos").listFiles();
        if (files != null) for (File file : files) file.delete();
    }

    static synchronized void fetch(Context context, String track, String url) {
        File target = file(context, track);
        if (target == null || !allowed(track)) return;
        if (target.isFile()) {
            touch(target);
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            return;
        }
        String dedupeKey = target.getName();
        if (!pending.add(dedupeKey)) return;
        long token = generation;
        worker.execute(() -> download(context, track, dedupeKey, url, target, token));
    }

    private static HttpURLConnection openFollowingRedirects(String url, AtomicReference<HttpURLConnection> active, AtomicBoolean expired) throws IOException {
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (expired.get()) throw new IOException("Canvas deadline exceeded");
            if (!CanvasPolicy.video(url)) throw new IOException("Unsupported Canvas host");
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            active.set(connection);
            if (expired.get()) { connection.disconnect(); throw new IOException("Canvas deadline exceeded"); }
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(8000);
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

    private static void download(Context context, String track, String dedupeKey, String url, File target, long token) {
        long started = android.os.SystemClock.elapsedRealtime();
        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> deadline = deadlines.schedule(() -> {
            expired.set(true);
            HttpURLConnection running = active.getAndSet(null);
            if (running != null) running.disconnect();
        }, 15, TimeUnit.SECONDS);
        File dir = target.getParentFile();
        if (dir != null) dir.mkdirs();
        File temporary = new File(dir, target.getName() + "." + token + ".part");
        long size = 0;
        try {
            if (token != generation || !allowed(track)) return;
            HttpURLConnection connection = openFollowingRedirects(url, active, expired);
            try {
                long cl = connection.getContentLengthLong();
                if (cl > MAX_VIDEO) throw new IOException("Canvas download rejected");
                byte[] buffer = new byte[16384];
                try (InputStream input = connection.getInputStream();
                     FileOutputStream output = new FileOutputStream(temporary)) {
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
            if (size == 0) throw new IOException("Empty Canvas");
            synchronized (CanvasCache.class) {
                if (token != generation) return;
                if (!temporary.renameTo(target)) throw new IOException("Canvas cache could not be committed");
                touch(target);
                File[] files = dir.listFiles((d, name) -> name.endsWith(".mp4"));
                if (files != null) {
                    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                    long total = 0;
                    for (File file : files) total += file.length();
                    for (int i = 0; i < files.length && total > MAX_TOTAL; i++) {
                        if (!files[i].equals(target) && files[i].delete()) total -= files[i].length();
                    }
                }
            }
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            diagnostic(context, target.getName() + " download " + (android.os.SystemClock.elapsedRealtime() - started) + "ms " + size + " bytes");
        } catch (IOException error) {
            diagnostic(context, target.getName() + " download failed after " + (android.os.SystemClock.elapsedRealtime() - started) + "ms: " + error.getMessage());
        } finally {
            deadline.cancel(false);
            HttpURLConnection running = active.getAndSet(null);
            if (running != null) running.disconnect();
            temporary.delete();
            synchronized (CanvasCache.class) { if (token == generation) pending.remove(dedupeKey); }
        }
    }

    private static synchronized void diagnostic(Context context, String message) {
        File file = new File(context.getCacheDir(), "canvas-download-times.txt");
        try (FileWriter writer = new FileWriter(file, file.length() < 32768)) {
            writer.write(System.currentTimeMillis() + " " + message + "\n");
        } catch (IOException ignored) { }
    }
}
