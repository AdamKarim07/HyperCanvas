// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;
import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

final class CanvasCache {
    private static final long MAX_VIDEO = 32L * 1024 * 1024, MAX_TOTAL = 4L * 1024 * 1024 * 1024;
    private static final Queue<Future<?>> running = new ConcurrentLinkedQueue<>();
    private static final ExecutorService worker = Executors.newFixedThreadPool(3);
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> pending = new HashSet<>();
    private static final Map<String, Long> notBefore = new ConcurrentHashMap<>();
    private static volatile long generation;
    private static volatile Set<String> window = Collections.emptySet();
    static synchronized void window(Set<String> t) { window = Collections.unmodifiableSet(new HashSet<>(t)); }
    static synchronized void window(Context c, Set<String> t) { window(t); }
    private static void submit(Runnable r) { running.removeIf(Future::isDone); running.add(worker.submit(r)); }
    static void await() { for (Future<?> f : running) try { f.get(90, TimeUnit.SECONDS); } catch (Exception ignored) { } }
    static boolean allowed(String t) { return window.isEmpty() || window.contains(t); }
    static File file(Context c, String track) {
        String can = CanvasPolicy.track(track); if (can.isEmpty()) return null;
        String mapped = SpotifyLookupStore.getSpotifyId(c, can);
        String id = (mapped != null && !mapped.isEmpty()) ? mapped : can.substring(14);
        return new File(new File(c.getCacheDir(), "canvas-videos"), id + ".mp4");
    }
    static void touch(File f) {
        if (f != null && f.isFile() && System.currentTimeMillis() - f.lastModified() > 60_000L) {
            try { f.setLastModified(System.currentTimeMillis()); } catch (Exception ignored) { }
        }
    }
    static synchronized void cancelPending() { generation++; pending.clear(); window = Collections.emptySet(); }
    static synchronized void clear(Context c) {
        cancelPending();
        File[] files = new File(c.getCacheDir(), "canvas-videos").listFiles();
        if (files != null) for (File f : files) f.delete();
    }
    static synchronized void fetch(Context c, String track, String url) {
        File target = file(c, track);
        if (target == null || !allowed(track) || target.isFile() || !pending.add(target.getName())) return;
        long tok = generation; String key = target.getName();
        submit(() -> download(c, track, key, url, target, tok));
    }
    static synchronized void fetchApple(Context c, String track, String videos, boolean tall, boolean sharp) {
        File target = file(c, track); Long wait = notBefore.get(track);
        if (target == null || !allowed(track) || target.isFile() || (wait != null && System.currentTimeMillis() < wait)) return;
        String key = target.getName(); if (!pending.add(key)) return;
        long tok = generation;
        submit(() -> {
            File tmp = new File(target.getParentFile(), target.getName() + "." + tok + ".apple");
            try {
                if (tok != generation || !allowed(track)) return;
                target.getParentFile().mkdirs();
                String master = MotionArt.video(videos, tall);
                if (master == null || !MotionArt.download(master, tmp, sharp ? 1440 : 1080)) {
                    notBefore.put(track, System.currentTimeMillis() + 7L * 24 * 3600 * 1000); return;
                }
                if (commit(tmp, target, track, tok)) c.getContentResolver().notifyChange(CanvasProvider.URI, null);
            } catch (Exception e) { notBefore.put(track, System.currentTimeMillis() + 60_000L); }
            finally { tmp.delete(); synchronized (CanvasCache.class) { if (tok == generation) pending.remove(key); } }
        });
    }
    private static synchronized boolean commit(File tmp, File target, String track, long tok) throws IOException {
        if (tok != generation || !allowed(track) || !tmp.renameTo(target)) return false;
        touch(target);
        File[] files = target.getParentFile().listFiles((d, n) -> n.endsWith(".mp4"));
        if (files != null) {
            Arrays.sort(files, Comparator.comparingLong(File::lastModified));
            long total = 0; for (File f : files) total += f.length();
            for (int i = 0; i < files.length && total > MAX_TOTAL; i++)
                if (!files[i].equals(target) && files[i].delete()) total -= files[i].length();
        }
        return true;
    }
    private static void download(Context c, String track, String key, String url, File target, long tok) {
        HttpURLConnection conn = null;
        AtomicReference<HttpURLConnection> active = new AtomicReference<>();
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> dl = deadlines.schedule(() -> { expired.set(true); HttpURLConnection a = active.get(); if (a != null) a.disconnect(); }, 6, TimeUnit.SECONDS);
        File tmp = new File(target.getParentFile(), target.getName() + "." + tok + ".part");
        try {
            if (tok != generation || !allowed(track)) return;
            target.getParentFile().mkdirs();
            for (int r = 0; r <= 4; r++) {
                if (expired.get() || !CanvasPolicy.video(url)) throw new IOException("bad");
                conn = (HttpURLConnection) new URL(url).openConnection(); active.set(conn);
                conn.setConnectTimeout(3000); conn.setReadTimeout(3000);
                conn.setRequestProperty("Connection", "close"); conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location"); if (loc == null) throw new IOException("loc");
                    url = new URL(new URL(url), loc).toString(); conn.disconnect(); conn = null; continue;
                }
                if (code != 200 || conn.getContentLengthLong() > MAX_VIDEO) throw new IOException("http");
                long size = 0;
                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[32768]; int n;
                    while ((n = in.read(buf)) != -1) {
                        if (expired.get() || tok != generation || !allowed(track) || (size += n) > MAX_VIDEO) throw new IOException("cancel");
                        out.write(buf, 0, n);
                    }
                }
                if (commit(tmp, target, track, tok)) c.getContentResolver().notifyChange(CanvasProvider.URI, null);
                return;
            }
        } catch (Exception ignored) { }
        finally { dl.cancel(false); if (conn != null) conn.disconnect(); tmp.delete(); synchronized (CanvasCache.class) { if (tok == generation) pending.remove(key); } }
    }
}
