// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/** Persistent metadata cache mapping normalized (artist|title) to verified YouTube Music video picks. */
final class YouTubeLookupStore {
    private static final String FILE_NAME = "youtube-lookup-cache.json";
    private static final int MAX_ENTRIES = 4000;
    private static final long POSITIVE_TTL_MS = 30L * 24L * 60L * 60L * 1000L;
    private static final long NEGATIVE_TTL_MS = 12L * 60L * 60L * 1000L;

    static final class Entry {
        final String status; // "ok" or "none"
        final String videoId;
        final String cacheKey;
        final int itag;
        final String label;
        final String author;
        final String title;
        final long ts;
        final String skips;
        final String kept;
        final long origDurMs;
        final boolean sbDone;

        Entry(String status, String videoId, String cacheKey, int itag,
              String label, String author, String title, long ts,
              String skips, String kept, long origDurMs, boolean sbDone) {
            this.status = status == null ? "none" : status;
            this.videoId = videoId == null ? "" : videoId;
            this.cacheKey = cacheKey == null ? "" : cacheKey;
            this.itag = itag;
            this.label = label == null ? "" : label;
            this.author = author == null ? "" : author;
            this.title = title == null ? "" : title;
            this.ts = ts;
            this.skips = skips == null ? "" : skips;
            this.kept = kept == null ? "" : kept;
            this.origDurMs = Math.max(0L, origDurMs);
            this.sbDone = sbDone;
        }
    }

    private static boolean loaded;
    private static final LinkedHashMap<String, Entry> cache = new LinkedHashMap<>(256, 0.75f, true);

    private YouTubeLookupStore() {}

    private static synchronized void ensureLoaded(Context context) {
        if (loaded || context == null) return;
        loaded = true;
        File file = new File(context.getCacheDir(), FILE_NAME);
        if (!file.isFile()) return;
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            JSONObject root = new JSONObject(out.toString(StandardCharsets.UTF_8.name()));
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject o = root.optJSONObject(k);
                if (o == null) continue;
                cache.put(k, new Entry(
                        o.optString("s", "none"),
                        o.optString("vid", ""),
                        o.optString("ck", ""),
                        o.optInt("itag", 0),
                        o.optString("lbl", ""),
                        o.optString("ch", ""),
                        o.optString("vt", ""),
                        o.optLong("t", 0L),
                        o.optString("sk", ""),
                        o.optString("kp", ""),
                        o.optLong("od", 0L),
                        o.optInt("sb", 0) == 1));
            }
        } catch (Exception ignored) { }
    }

    private static synchronized void save(Context context) {
        if (context == null) return;
        try {
            while (cache.size() > MAX_ENTRIES) {
                String oldest = cache.keySet().iterator().next();
                cache.remove(oldest);
            }
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Entry> item : cache.entrySet()) {
                Entry e = item.getValue();
                JSONObject o = new JSONObject();
                o.put("s", e.status);
                if (!e.videoId.isEmpty()) o.put("vid", e.videoId);
                if (!e.cacheKey.isEmpty()) o.put("ck", e.cacheKey);
                if (e.itag > 0) o.put("itag", e.itag);
                if (!e.label.isEmpty()) o.put("lbl", e.label);
                if (!e.author.isEmpty()) o.put("ch", e.author);
                if (!e.title.isEmpty()) o.put("vt", e.title);
                if (!e.skips.isEmpty()) o.put("sk", e.skips);
                if (!e.kept.isEmpty()) o.put("kp", e.kept);
                if (e.origDurMs > 0L) o.put("od", e.origDurMs);
                if (e.sbDone) o.put("sb", 1);
                o.put("t", e.ts);
                root.put(item.getKey(), o);
            }
            File dir = context.getCacheDir();
            File tmp = new File(dir, FILE_NAME + ".tmp");
            File target = new File(dir, FILE_NAME);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(target)) tmp.delete();
        } catch (Exception ignored) { }
    }

    static synchronized Entry get(Context context, String key) {
        if (context == null || key == null || key.isEmpty()) return null;
        ensureLoaded(context);
        Entry e = cache.get(key);
        if (e == null) return null;
        long ttl = "ok".equals(e.status) ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS;
        if (System.currentTimeMillis() - e.ts > ttl) {
            cache.remove(key);
            return null;
        }
        return e;
    }

    static boolean isValidPositive(Entry e) {
        return e != null && "ok".equals(e.status) && !e.videoId.isEmpty();
    }

    static boolean isValidNegative(Entry e) {
        return e != null && "none".equals(e.status);
    }

    static synchronized Entry findTrimmedByCacheKey(Context context, String cacheKey) {
        if (context == null || cacheKey == null || cacheKey.isEmpty()) return null;
        ensureLoaded(context);
        for (Entry e : cache.values()) {
            if (isValidPositive(e) && cacheKey.equals(e.cacheKey) && !e.kept.isEmpty()) {
                return e;
            }
        }
        return null;
    }

    static synchronized void putHit(Context context, String key, String videoId, String cacheKey,
                                    int itag, String label, String author, String title,
                                    String skips, String kept, long origDurMs, boolean sbDone) {
        if (context == null || key == null || key.isEmpty() || videoId == null || videoId.isEmpty()) return;
        ensureLoaded(context);
        if (cacheKey != null && !cacheKey.isEmpty() && (kept == null || kept.isEmpty())) {
            Entry sibling = findTrimmedByCacheKey(context, cacheKey);
            if (sibling != null) {
                skips = sibling.skips;
                kept = sibling.kept;
                if (sibling.origDurMs > 0L) origDurMs = sibling.origDurMs;
                sbDone = sibling.sbDone || sbDone;
            }
        }
        cache.put(key, new Entry("ok", videoId, cacheKey, itag, label, author, title,
                System.currentTimeMillis(), skips, kept, origDurMs, sbDone));
        save(context);
    }

    static synchronized void updateSync(Context context, String key, String skips, long origDurMs) {
        if (context == null || key == null || key.isEmpty()) return;
        ensureLoaded(context);
        Entry e = cache.get(key);
        if (!isValidPositive(e)) return;
        long dur = origDurMs > 0L ? origDurMs : e.origDurMs;
        cache.put(key, new Entry("ok", e.videoId, e.cacheKey, e.itag, e.label, e.author, e.title,
                e.ts, skips, e.kept, dur, true));
        save(context);
    }

    static synchronized void putMiss(Context context, String key) {
        if (context == null || key == null || key.isEmpty()) return;
        ensureLoaded(context);
        cache.put(key, new Entry("none", "", "", 0, "", "", "", System.currentTimeMillis(),
                "", "", 0L, false));
        save(context);
    }

    static synchronized void clear(Context context) {
        cache.clear();
        loaded = true;
        if (context == null) return;
        File dir = context.getCacheDir();
        new File(dir, FILE_NAME).delete();
        new File(dir, FILE_NAME + ".tmp").delete();
    }

}
