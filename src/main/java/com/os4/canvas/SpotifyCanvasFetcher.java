// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Direct Spotify track search + Protobuf Canvas resolver running inside HyperCanvas. */
final class SpotifyCanvasFetcher {
    private static final String AUTH_PREFS = "spotify_auth";
    private static final String SEARCH_ENDPOINT = "https://api.spotify.com/v1/search";
    private static final String CANVAS_ENDPOINT = "https://spclient.wg.spotify.com/canvaz-cache/v0/canvases";
    private static final ExecutorService executor = Executors.newFixedThreadPool(2);
    private static final Set<String> inFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Object wakeLock = new Object();
    private static volatile long lastWakeAttemptMs = 0L;

    static void saveAuth(Context context, String accessToken, String clientToken) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(AUTH_PREFS, 0);
        SharedPreferences.Editor ed = prefs.edit();
        boolean changed = false;
        if (accessToken != null && accessToken.length() >= 30 && !accessToken.equals(prefs.getString("accessToken", ""))) {
            ed.putString("accessToken", accessToken);
            ed.putLong("tokenUpdatedAt", System.currentTimeMillis());
            changed = true;
        }
        if (clientToken != null && clientToken.length() >= 20 && !clientToken.equals(prefs.getString("clientToken", ""))) {
            ed.putString("clientToken", clientToken);
            ed.putLong("clientTokenUpdatedAt", System.currentTimeMillis());
            changed = true;
        }
        if (changed) {
            ed.commit();
            log(context, "Captured Spotify auth (bearer=" + (!prefs.getString("accessToken", "").isEmpty())
                    + ", clientToken=" + (!prefs.getString("clientToken", "").isEmpty()) + ")");
        }
    }

    static String checkLocal(Context context, String mochyTrack) {
        String canonical = CanvasPolicy.track(mochyTrack);
        if (canonical.isEmpty()) return "none";
        File existing = CanvasCache.file(context, canonical);
        if (existing != null && existing.isFile()) {
            CanvasCache.touch(existing);
            return "cached";
        }
        SpotifyLookupStore.Entry entry = SpotifyLookupStore.get(context, canonical);
        if (SpotifyLookupStore.isValidNegative(entry)) return "none";
        if (entry != null && "ok".equals(entry.status) && CanvasPolicy.video(entry.url)) {
            CanvasCache.fetch(context, canonical, entry.url);
            return "cached";
        }
        return "need";
    }

    static void resolveAsync(Context context, String mochyTrack, String rawTitle, String rawArtist, String rawAlbum, long durationMs) {
        String canonical = CanvasPolicy.track(mochyTrack);
        if (context == null || canonical.isEmpty()) return;
        if (!"need".equals(checkLocal(context, canonical))) return;
        if (!inFlight.add(canonical)) return;
        final Context appCtx = context.getApplicationContext();
        executor.execute(() -> {
            try {
                resolveSync(appCtx, canonical, rawTitle, rawArtist, rawAlbum, durationMs);
            } catch (Throwable t) {
                log(appCtx, "Resolve error for " + safeText(rawTitle) + ": " + t.getClass().getSimpleName() + " " + t.getMessage());
            } finally {
                inFlight.remove(canonical);
            }
        });
    }

    private static void resolveSync(Context context, String mochyTrack, String rawTitle, String rawArtist, String rawAlbum, long durationMs) throws Exception {
        if (!"need".equals(checkLocal(context, mochyTrack))) return;
        if (!CanvasCache.allowed(mochyTrack)) return;

        String cleanTitle = CanvasPolicy.normalizeTitle(rawTitle);
        String cleanArtist = CanvasPolicy.normalizeArtist(rawArtist);
        if (cleanTitle.length() < 1) {
            SpotifyLookupStore.putNone(context, mochyTrack);
            return;
        }

        SharedPreferences prefs = context.getSharedPreferences(AUTH_PREFS, 0);
        String token = prefs.getString("accessToken", "");
        String clientToken = prefs.getString("clientToken", "");
        if (token.isEmpty()) {
            if (wakeSpotifyForToken(context)) {
                token = prefs.getString("accessToken", "");
                clientToken = prefs.getString("clientToken", "");
            }
        }
        if (token.isEmpty()) {
            log(context, "No Spotify token yet (open Spotify once to refresh) for " + safeText(rawTitle));
            return;
        }

        SearchResult match = searchTrack(context, cleanTitle, cleanArtist, durationMs, token, clientToken);
        if (match.authFailed) {
            if (wakeSpotifyForToken(context)) {
                token = prefs.getString("accessToken", "");
                clientToken = prefs.getString("clientToken", "");
                if (!token.isEmpty()) match = searchTrack(context, cleanTitle, cleanArtist, durationMs, token, clientToken);
            }
            if (match.authFailed) {
                log(context, "Spotify token expired (401) - open Spotify once to refresh");
                return;
            }
        }
        if (match.spotifyId == null || match.spotifyId.isEmpty()) {
            if (match.networkOk) {
                SpotifyLookupStore.putNone(context, mochyTrack);
                log(context, "No Spotify track match for " + safeText(rawTitle) + " / " + safeText(rawArtist));
            }
            return;
        }

        // Zero duplicate download check: if this Spotify Track ID is already cached on disk, reuse it immediately!
        File sharedVideo = new File(new File(context.getCacheDir(), "canvas-videos"), match.spotifyId + ".mp4");
        if (sharedVideo.isFile()) {
            SpotifyLookupStore.putOk(context, mochyTrack, match.spotifyId, "");
            CanvasCache.touch(sharedVideo);
            context.getContentResolver().notifyChange(CanvasProvider.URI, null);
            log(context, "Reused existing cached Canvas " + match.spotifyId + " for " + safeText(rawTitle));
            return;
        }

        if (!CanvasCache.allowed(mochyTrack)) return;

        CanvasResult canvas = fetchCanvasUrl(context, match.spotifyId, token, clientToken);
        if (canvas.authFailed && wakeSpotifyForToken(context)) {
            token = prefs.getString("accessToken", "");
            clientToken = prefs.getString("clientToken", "");
            if (!token.isEmpty()) canvas = fetchCanvasUrl(context, match.spotifyId, token, clientToken);
        }
        if (canvas.authFailed) {
            log(context, "Canvas endpoint returned 401 - open Spotify once to refresh");
            return;
        }
        if (canvas.url != null && CanvasPolicy.video(canvas.url)) {
            SpotifyLookupStore.putOk(context, mochyTrack, match.spotifyId, canvas.url);
            CanvasCache.fetch(context, mochyTrack, canvas.url);
            log(context, "Found Spotify Canvas for " + safeText(rawTitle) + " -> " + match.spotifyId);
        } else if (canvas.networkOk) {
            SpotifyLookupStore.putNone(context, mochyTrack);
            log(context, "No Spotify Canvas exists for " + safeText(rawTitle) + " (" + match.spotifyId + ")");
        }
    }

    private static boolean wakeSpotifyForToken(Context context) {
        synchronized (wakeLock) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastWakeAttemptMs < 15_000L) return false;
            lastWakeAttemptMs = now;
            SharedPreferences prefs = context.getSharedPreferences(AUTH_PREFS, 0);
            long before = prefs.getLong("tokenUpdatedAt", 0L);
            ServiceConnection conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) { }
                @Override public void onServiceDisconnected(ComponentName name) { }
            };
            boolean bound = false;
            try {
                Intent intent = new Intent("android.media.browse.MediaBrowserService");
                intent.setComponent(new ComponentName(
                        "com.spotify.music",
                        "com.spotify.mediabrowserservice.mediabrowserservice.SpotifyMediaBrowserService"));
                bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE);
                log(context, "Waking Spotify service for token refresh (bound=" + bound + ")");
                long deadline = SystemClock.elapsedRealtime() + 4500L;
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (prefs.getLong("tokenUpdatedAt", 0L) > before) return true;
                    Thread.sleep(250L);
                }
            } catch (Throwable t) {
                log(context, "Spotify wake failed: " + t.getClass().getSimpleName());
            } finally {
                if (bound) {
                    try { context.unbindService(conn); } catch (Throwable ignored) { }
                }
            }
            return prefs.getLong("tokenUpdatedAt", 0L) > before;
        }
    }

    private static final class SearchResult {
        final String spotifyId;
        final boolean authFailed;
        final boolean networkOk;

        SearchResult(String spotifyId, boolean authFailed, boolean networkOk) {
            this.spotifyId = spotifyId;
            this.authFailed = authFailed;
            this.networkOk = networkOk;
        }
    }

    private static SearchResult searchTrack(Context context, String cleanTitle, String cleanArtist, long durationMs, String token, String clientToken) {
        String structured = cleanArtist.isEmpty() ? cleanTitle : ("track:" + cleanTitle + " artist:" + cleanArtist);
        SearchResult first = runSearchQuery(context, structured, cleanTitle, cleanArtist, durationMs, token, clientToken);
        if (first.authFailed || (first.spotifyId != null && !first.spotifyId.isEmpty())) return first;
        if (!cleanArtist.isEmpty()) {
            return runSearchQuery(context, cleanTitle + " " + cleanArtist, cleanTitle, cleanArtist, durationMs, token, clientToken);
        }
        return first;
    }

    private static SearchResult runSearchQuery(Context context, String q, String cleanTitle, String cleanArtist, long durationMs, String token, String clientToken) {
        HttpURLConnection conn = null;
        try {
            String url = SEARCH_ENDPOINT + "?q=" + URLEncoder.encode(q, "UTF-8") + "&type=track&limit=5";
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            if (clientToken != null && !clientToken.isEmpty()) conn.setRequestProperty("client-token", clientToken);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Connection", "close");
            int code = conn.getResponseCode();
            if (code == 401) return new SearchResult(null, true, false);
            if (code != 200) {
                log(context, "Spotify search HTTP " + code);
                return new SearchResult(null, false, false);
            }
            String body = new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(body);
            JSONObject tracks = root.optJSONObject("tracks");
            JSONArray items = tracks == null ? null : tracks.optJSONArray("items");
            if (items == null || items.length() == 0) return new SearchResult(null, false, true);

            String bestId = null;
            int bestScore = -1;
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "");
                if (!id.matches("[A-Za-z0-9]{22}")) continue;
                String itemTitle = CanvasPolicy.normalizeTitle(item.optString("name", ""));
                JSONArray artists = item.optJSONArray("artists");
                int score = 0;
                if (itemTitle.equals(cleanTitle)) score += 60;
                else if (itemTitle.contains(cleanTitle) || cleanTitle.contains(itemTitle)) score += 35;

                if (!cleanArtist.isEmpty() && artists != null) {
                    boolean artistHit = false;
                    for (int a = 0; a < artists.length(); a++) {
                        JSONObject ar = artists.optJSONObject(a);
                        if (ar == null) continue;
                        String arName = CanvasPolicy.normalizeArtist(ar.optString("name", ""));
                        if (arName.equals(cleanArtist)) { score += 50; artistHit = true; break; }
                        if (!arName.isEmpty() && (arName.contains(cleanArtist) || cleanArtist.contains(arName))) {
                            score += 30; artistHit = true; break;
                        }
                    }
                    if (!artistHit) score -= 25;
                }

                long itemDur = item.optLong("duration_ms", 0L);
                if (durationMs > 0L && itemDur > 0L) {
                    long diff = Math.abs(itemDur - durationMs);
                    if (diff <= 4000L) score += 25;
                    else if (diff <= 10000L) score += 10;
                    else if (diff > 30000L) score -= 20;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestId = id;
                }
            }
            if (bestScore >= 35 && bestId != null) return new SearchResult(bestId, false, true);
            return new SearchResult(null, false, true);
        } catch (Exception e) {
            log(context, "Spotify search failed: " + e.getClass().getSimpleName());
            return new SearchResult(null, false, false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static final class CanvasResult {
        final String url;
        final boolean authFailed;
        final boolean networkOk;

        CanvasResult(String url, boolean authFailed, boolean networkOk) {
            this.url = url;
            this.authFailed = authFailed;
            this.networkOk = networkOk;
        }
    }

    private static CanvasResult fetchCanvasUrl(Context context, String spotifyId, String token, String clientToken) {
        HttpURLConnection conn = null;
        try {
            byte[] payload = encodeEntityCanvazRequest("spotify:track:" + spotifyId);
            conn = (HttpURLConnection) new URL(CANVAS_ENDPOINT).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            if (clientToken != null && !clientToken.isEmpty()) conn.setRequestProperty("client-token", clientToken);
            conn.setRequestProperty("Content-Type", "application/x-protobuf");
            conn.setRequestProperty("Accept", "application/protobuf");
            conn.setRequestProperty("Connection", "close");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            if (code == 401) return new CanvasResult(null, true, false);
            if (code != 200) {
                log(context, "Spotify canvaz HTTP " + code + " for " + spotifyId);
                return new CanvasResult(null, false, false);
            }
            byte[] resp = readAll(conn.getInputStream());
            String url = decodeEntityCanvazResponse(resp);
            return new CanvasResult(url, false, true);
        } catch (Exception e) {
            log(context, "Spotify canvaz failed: " + e.getClass().getSimpleName());
            return new CanvasResult(null, false, false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] encodeEntityCanvazRequest(String entityUri) throws IOException {
        byte[] uriBytes = entityUri.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        inner.write(0x0A); // field 1 (entity_uri), wire type 2
        writeVarint(inner, uriBytes.length);
        inner.write(uriBytes);
        byte[] innerBytes = inner.toByteArray();

        ByteArrayOutputStream outer = new ByteArrayOutputStream();
        outer.write(0x0A); // field 1 (entities), wire type 2
        writeVarint(outer, innerBytes.length);
        outer.write(innerBytes);
        return outer.toByteArray();
    }

    private static void writeVarint(OutputStream out, int value) throws IOException {
        int v = value;
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    private static String decodeEntityCanvazResponse(byte[] data) {
        int pos = 0, end = data.length;
        while (pos < end) {
            long tag = readVarint(data, pos);
            pos = nextVarintPos(data, pos);
            if (pos < 0) break;
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (wire == 0) {
                pos = nextVarintPos(data, pos);
            } else if (wire == 1) {
                pos += 8;
            } else if (wire == 2) {
                int len = (int) readVarint(data, pos);
                pos = nextVarintPos(data, pos);
                if (pos < 0 || len < 0 || pos + len > end) break;
                if (field == 1) {
                    String found = decodeCanvazMessage(data, pos, pos + len);
                    if (found != null) return found;
                }
                pos += len;
            } else if (wire == 5) {
                pos += 4;
            } else {
                break;
            }
        }
        return null;
    }

    private static String decodeCanvazMessage(byte[] data, int start, int end) {
        int pos = start;
        String url = null;
        int type = -1;
        while (pos < end) {
            long tag = readVarint(data, pos);
            pos = nextVarintPos(data, pos);
            if (pos < 0) break;
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (wire == 0) {
                long v = readVarint(data, pos);
                pos = nextVarintPos(data, pos);
                if (field == 4) type = (int) v;
            } else if (wire == 1) {
                pos += 8;
            } else if (wire == 2) {
                int len = (int) readVarint(data, pos);
                pos = nextVarintPos(data, pos);
                if (pos < 0 || len < 0 || pos + len > end) break;
                if (field == 2) url = new String(data, pos, len, StandardCharsets.UTF_8);
                pos += len;
            } else if (wire == 5) {
                pos += 4;
            } else {
                break;
            }
        }
        if (url != null && CanvasPolicy.video(url) && (type == -1 || (type >= 1 && type <= 3))) {
            return url;
        }
        return null;
    }

    private static long readVarint(byte[] data, int pos) {
        long result = 0;
        int shift = 0;
        while (pos < data.length && shift < 64) {
            byte b = data[pos++];
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
        return result;
    }

    private static int nextVarintPos(byte[] data, int pos) {
        int shift = 0;
        while (pos < data.length && shift < 64) {
            if ((data[pos++] & 0x80) == 0) return pos;
            shift += 7;
        }
        return -1;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = input.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String safeText(String s) {
        if (s == null) return "";
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    static synchronized void log(Context context, String msg) {
        if (context == null) return;
        File file = new File(context.getCacheDir(), "spotify-fetcher.txt");
        try (FileWriter w = new FileWriter(file, file.length() < 32768)) {
            w.write(System.currentTimeMillis() + " " + msg + "\n");
        } catch (IOException ignored) { }
    }
}
