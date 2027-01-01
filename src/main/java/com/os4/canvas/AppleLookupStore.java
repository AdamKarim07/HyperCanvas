// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persistent LRU lookup store mapping normalized track/album keys to Apple Motion Art master m3u8 URLs. */
final class AppleLookupStore {
    private static final String FILE_NAME = "apple-lookup-cache.json";
    private static final int MAX_ENTRIES = 4000;
    private static final long POSITIVE_TTL_MS = 30L * 24L * 60L * 60L * 1000L;
    private static final long NEGATIVE_TTL_MS = 12L * 60L * 60L * 1000L;

    static final class Entry {
        final String status; // "ok" or "none"
        final String tallUrl;
        final String squareUrl;
        final long ts;

        Entry(String status, String tallUrl, String squareUrl, long ts) {
            this.status = status == null ? "" : status;
            this.tallUrl = tallUrl == null ? "" : tallUrl;
            this.squareUrl = squareUrl == null ? "" : squareUrl;
            this.ts = ts;
        }

        boolean hasMedia() {
            return "ok".equals(status) && (!tallUrl.isEmpty() || !squareUrl.isEmpty());
        }
    }

    private static boolean loaded;
    private static final LinkedHashMap<String, Entry> cache = new LinkedHashMap<>(256, 0.75f, true);

    private static synchronized void ensureLoaded(Context context) {
        if (loaded || context == null) return;
        loaded = true;
        File file = new File(context.getCacheDir(), FILE_NAME);
        if (!file.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(raw);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject o = root.optJSONObject(k);
                if (o == null) continue;
                cache.put(k, new Entry(
                        o.optString("s", ""),
                        o.optString("tall", ""),
                        o.optString("sq", ""),
                        o.optLong("t", 0L)));
            }
        } catch (Exception ignored) { }
    }

    private static synchronized void save(Context context) {
        if (context == null) return;
        while (cache.size() > MAX_ENTRIES) {
            Iterator<String> it = cache.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); } else break;
        }
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Entry> item : cache.entrySet()) {
                Entry e = item.getValue();
                JSONObject o = new JSONObject();
                o.put("s", e.status);
                if (!e.tallUrl.isEmpty()) o.put("tall", e.tallUrl);
                if (!e.squareUrl.isEmpty()) o.put("sq", e.squareUrl);
                o.put("t", e.ts);
                root.put(item.getKey(), o);
            }
            File dir = context.getCacheDir();
            File tmp = new File(dir, FILE_NAME + ".tmp");
            File target = new File(dir, FILE_NAME);
            Files.write(tmp.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(target)) tmp.delete();
        } catch (Exception ignored) { }
    }

    static synchronized Entry get(Context context, String key) {
        if (key == null || key.isEmpty()) return null;
        ensureLoaded(context);
        Entry e = cache.get(key);
        if (e == null) return null;
        long ttl = "ok".equals(e.status) ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS;
        if (System.currentTimeMillis() - e.ts > ttl) {
            cache.remove(key);
            save(context);
            return null;
        }
        return e;
    }

    static synchronized void putHit(Context context, String trackKey, String albumKey, String tallUrl, String squareUrl) {
        ensureLoaded(context);
        Entry entry = new Entry("ok", tallUrl, squareUrl, System.currentTimeMillis());
        if (trackKey != null && !trackKey.isEmpty()) cache.put(trackKey, entry);
        if (albumKey != null && !albumKey.isEmpty()) cache.put(albumKey, entry);
        save(context);
    }

    static synchronized void putMiss(Context context, String trackKey) {
        if (trackKey == null || trackKey.isEmpty()) return;
        ensureLoaded(context);
        cache.put(trackKey, new Entry("none", "", "", System.currentTimeMillis()));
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
