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

/** Persistent index mapping Mochy track keys to Spotify Track IDs (or negative "none" entries). */
final class SpotifyLookupStore {
    private static final String FILE_NAME = "spotify-lookup-cache.json";
    private static final int MAX_ENTRIES = 4000;
    private static final long NEGATIVE_TTL_MS = 14L * 24L * 60L * 60L * 1000L;

    static final class Entry {
        final String status;
        final String spotifyId;
        final String url;
        final long ts;

        Entry(String status, String spotifyId, String url, long ts) {
            this.status = status;
            this.spotifyId = spotifyId;
            this.url = url;
            this.ts = ts;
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
                        o.optString("id", ""),
                        o.optString("u", ""),
                        o.optLong("t", 0L)));
            }
        } catch (Exception ignored) { }
    }

    private static synchronized void save(Context context) {
        if (context == null) return;
        while (cache.size() > MAX_ENTRIES) {
            Iterator<String> it = cache.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Entry> e : cache.entrySet()) {
                JSONObject o = new JSONObject();
                o.put("s", e.getValue().status);
                if (!e.getValue().spotifyId.isEmpty()) o.put("id", e.getValue().spotifyId);
                if (!e.getValue().url.isEmpty()) o.put("u", e.getValue().url);
                o.put("t", e.getValue().ts);
                root.put(e.getKey(), o);
            }
            File target = new File(context.getCacheDir(), FILE_NAME);
            File tmp = new File(context.getCacheDir(), FILE_NAME + ".tmp");
            Files.write(tmp.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
            tmp.renameTo(target);
        } catch (Exception ignored) { }
    }

    static synchronized Entry get(Context context, String track) {
        String canonical = CanvasPolicy.track(track);
        if (canonical.isEmpty()) return null;
        ensureLoaded(context);
        return cache.get(canonical);
    }

    static synchronized String getSpotifyId(Context context, String track) {
        Entry e = get(context, track);
        if (e != null && "ok".equals(e.status) && e.spotifyId.matches("[A-Za-z0-9]{22}")) {
            return e.spotifyId;
        }
        return null;
    }

    static boolean isValidNegative(Entry e) {
        return e != null && "none".equals(e.status) && (System.currentTimeMillis() - e.ts) < NEGATIVE_TTL_MS;
    }

    static synchronized void putOk(Context context, String mochyTrack, String spotifyId, String url) {
        String canonical = CanvasPolicy.track(mochyTrack);
        if (canonical.isEmpty() || spotifyId == null || !spotifyId.matches("[A-Za-z0-9]{22}")) return;
        ensureLoaded(context);
        cache.put(canonical, new Entry("ok", spotifyId, url == null ? "" : url, System.currentTimeMillis()));
        save(context);
    }

    static synchronized void putNone(Context context, String mochyTrack) {
        String canonical = CanvasPolicy.track(mochyTrack);
        if (canonical.isEmpty()) return;
        ensureLoaded(context);
        cache.put(canonical, new Entry("none", "", "", System.currentTimeMillis()));
        save(context);
    }
}
