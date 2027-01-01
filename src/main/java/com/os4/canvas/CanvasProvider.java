// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.util.*;

public final class CanvasProvider extends ContentProvider {
    public static final Uri URI = Uri.parse("content://com.yzc26623.HyperCanvas.bridge");
    private static final String[] HOSTS = {"com.yzc26623.HyperMusicCoverEnhanced", "top.yzc26623.HMCEnhanced"};
    private static final String MANAGE_EXTENSION = "com.yzc26623.HyperCanvas.permission.MANAGE_EXTENSION";
    private static final long SPOTIFY_FALLBACK_GRACE_MS = 1500L, APPLE_FALLBACK_GRACE_MS = 2500L;
    private SharedPreferences prefs;
    private String seenTrack = "";
    private long seenTrackAtMs = 0L;

    @Override public boolean onCreate() {
        prefs = getContext().getSharedPreferences("canvas", 0);
        if (!prefs.getBoolean("defaultDim35", false)) {
            SharedPreferences.Editor e = prefs.edit().putBoolean("defaultDim35", true);
            if (prefs.getInt("dim", 20) == 20) e.putInt("dim", 35);
            e.apply();
        }
        if (prefs.getInt("setupInstalledVersion", 0) != BuildConfig.VERSION_CODE) {
            prefs.edit().putInt("setupInstalledVersion", BuildConfig.VERSION_CODE)
                .putInt("setupVersion", 0).putLong("setupGeneration", 0L).putLong("setupStartedAt", 0L)
                .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
        }
        grantBridgeVisibility(getContext());
        return true;
    }
    static void grantBridgeVisibility(Context c) {
        for (String t : new String[]{"com.spotify.music", "com.mochy.mochymusic", "com.android.systemui"}) {
            try { c.grantUriPermission(t, URI, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (RuntimeException ignored) { }
        }
    }
    private boolean caller(String t) {
        String[] n = getContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (n != null) for (String s : n) if (t.equals(s)) return true;
        return false;
    }
    private boolean host() {
        Context c = getContext();
        if (Binder.getCallingUid() >= android.os.Process.FIRST_APPLICATION_UID && c.checkCallingPermission(MANAGE_EXTENSION) == android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
        for (String h : HOSTS) if (caller(h) && c.getPackageManager().checkSignatures(h, c.getPackageName()) == android.content.pm.PackageManager.SIGNATURE_MATCH) return true;
        return false;
    }
    private boolean enabled() { return CanvasPolicy.enabled(prefs.getBoolean("enabled", false), prefs.getBoolean("hostBlocked", false)); }
    @Override public Bundle call(String m, String a, Bundle d) {
        Bundle out = handle(m, a, d);
        if ("await".equals(m)) CanvasCache.await();
        return out;
    }
    private boolean spotifyLoaded() { return prefs.getLong("spotifyVersion", -1L) == BuildConfig.VERSION_CODE; }
    private int videos(boolean apple) {
        File[] f = new File(getContext().getCacheDir(), "canvas-videos").listFiles((d, n) -> n.endsWith(".mp4") && n.matches("AM[0-9a-f]{20}\\.mp4") == apple);
        return f == null ? 0 : f.length;
    }
    private static boolean usesSpotify(int m) { return m != 2 && m != 4; }
    private static boolean usesApple(int m) { return m != 3 && m != 4; }
    private static boolean usesYouTube(int m) { return m == 0 || m == 1 || m == 4; }

    private synchronized Bundle handle(String method, String arg, Bundle data) {
        boolean own = Binder.getCallingUid() == android.os.Process.myUid(), host = host();
        boolean spotify = caller("com.spotify.music"), mochy = caller("com.mochy.mochymusic");
        boolean player = spotify || mochy, system = caller("com.android.systemui");
        if (!own && !host && !player && !system) throw new SecurityException("Untrusted Canvas bridge caller");
        Bundle out = new Bundle();
        Context ctx = getContext();
        if ("schema".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            int mode = Math.max(0, Math.min(6, prefs.getInt("canvasSource", 0)));
            return Schema.build(ctx, data == null ? null : data.getString("locale"), data != null && data.getBoolean("dark"),
                    spotifyLoaded(), videos(false), videos(true) + AppleCanvasCache.count(ctx), YouTubeCanvasCache.count(ctx), mode);
        } else if ("requestScopes".equals(method)) { if (!host && !own) throw new SecurityException("Only host"); ScopeRequester.request(); }
        else if ("requestSpotify".equals(method)) { if (!host && !own) throw new SecurityException("Only host"); ScopeRequester.requestSpotify(); }
        else if ("prepareRestart".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (ScopeRequester.granted()) prefs.edit().putLong("setupGeneration", prefs.getLong("setupGeneration", 0L) + 1L)
                .putLong("setupStartedAt", System.currentTimeMillis()).putInt("setupVersion", 0)
                .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
        } else if ("block".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (data != null) { prefs.edit().putBoolean("hostBlocked", data.getBoolean("hostBlocked")).commit(); ctx.getContentResolver().notifyChange(URI, null); }
        } else if ("configure".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (data != null) prefs.edit().putBoolean("enabled", data.getBoolean("enabled"))
                .putBoolean("showInPill", data.getBoolean("showInPill"))
                .putBoolean("clockGlass", data.getBoolean("clockGlass", prefs.getBoolean("clockGlass", true)))
                .putInt("renderer", data.getInt("renderer", prefs.getInt("renderer", 0)) == 1 ? 1 : 0)
                .putInt("styleSpotify", data.getInt("styleSpotify", prefs.getInt("styleSpotify", 0)) == 1 ? 1 : 0)
                .putInt("styleApple", data.getInt("styleApple", prefs.getInt("styleApple", 0)) == 1 ? 1 : 0)
                .putInt("styleYouTube", data.getInt("styleYouTube", prefs.getInt("styleYouTube", 0)) == 1 ? 1 : 0)
                .putInt("dim", Math.max(0, Math.min(80, data.getInt("dim", 35))))
                .putInt("blur", Math.max(0, Math.min(40, data.getInt("blur", 18))))
                .putInt("coverDim", Math.max(0, Math.min(80, data.getInt("coverDim", 45))))
                .putInt("canvasSource", Math.max(0, Math.min(6, data.getInt("canvasSource", prefs.getInt("canvasSource", 0)))))
                .putInt("appleShape", Math.max(0, Math.min(2, data.getInt("appleShape", prefs.getInt("appleShape", 0)))))
                .putInt("appleQuality", Math.max(0, Math.min(2, data.getInt("appleQuality", prefs.getInt("appleQuality", 1)))))
                .apply();
            if (enabled()) { grantBridgeVisibility(ctx); ScopeRequester.request(); }
            if (!prefs.getBoolean("enabled", false)) { CanvasCache.cancelPending(); AppleCanvasCache.cancelPending(); YouTubeCanvasCache.cancelPending(); }
            else {
                int m = prefs.getInt("canvasSource", 0);
                if (!usesSpotify(m)) CanvasCache.cancelPending();
                if (!usesApple(m)) AppleCanvasCache.cancelPending();
                if (!usesYouTube(m)) YouTubeCanvasCache.cancelPending();
            }
            ctx.getContentResolver().notifyChange(URI, null);
        } else if ("spotifyAuth".equals(method)) {
            if (!spotify && !own) throw new SecurityException("Only Spotify");
            if (data != null) SpotifyCanvasFetcher.saveAuth(ctx, data.getString("accessToken"), data.getString("clientToken"));
            return out;
        } else if ("checkMochy".equals(method)) {
            if (!mochy && !own) throw new SecurityException("Only Mochy");
            out.putString("state", enabled() ? SpotifyCanvasFetcher.checkLocal(ctx, CanvasPolicy.track(arg)) : "disabled"); return out;
        } else if ("resolveMochy".equals(method)) {
            if (!mochy && !own) throw new SecurityException("Only Mochy");
            if (enabled() && data != null && usesSpotify(prefs.getInt("canvasSource", 0)))
                SpotifyCanvasFetcher.resolveAsync(ctx, data.getString("track"), data.getString("title"), data.getString("artist"), data.getString("album"), data.getLong("durationMs", 0L));
            return out;
        } else if ("window".equals(method)) {
            if (!system && !player) throw new SecurityException("Only players");
            ArrayList<String> recent = new ArrayList<>();
            try { org.json.JSONArray s = new org.json.JSONArray(prefs.getString("recentTracks", "[]")); for (int i = 0; i < s.length(); i++) recent.add(s.optString(i)); } catch (Exception ignored) { }
            LinkedHashSet<String> tracks = CanvasPolicy.window(arg, data == null ? null : data.getString("previous"), data == null ? null : data.getString("next"), recent);
            if (!tracks.isEmpty() && enabled()) {
                prefs.edit().putString("recentTracks", new org.json.JSONArray(tracks).toString()).apply();
                CanvasCache.window(tracks);
                if (usesSpotify(prefs.getInt("canvasSource", 0))) try {
                    JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                    for (String t : tracks) { String u = entries.optString(t); if (CanvasPolicy.video(u)) CanvasCache.fetch(ctx, t, u); }
                } catch (Exception ignored) { }
            }
        } else if ("canvas".equals(method)) {
            if (!player) throw new SecurityException("Only players");
            String track = CanvasPolicy.track(data == null ? null : data.getString("track")), url = data == null ? null : data.getString("url");
            if (enabled() && !track.isEmpty() && CanvasCache.allowed(track) && CanvasPolicy.video(url)) try {
                JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                entries.remove(track); while (entries.length() >= 32) entries.remove(entries.keys().next());
                entries.put(track, url); prefs.edit().putString("entries", entries.toString()).putString("lastTrack", track).apply();
                if (usesSpotify(prefs.getInt("canvasSource", 0))) { CanvasCache.fetch(ctx, track, url); ctx.getContentResolver().notifyChange(URI, null); }
            } catch (Exception ignored) { }
        } else if ("await".equals(method)) {
            if (!system) throw new SecurityException("Only SystemUI");
            String track = CanvasPolicy.track(arg), videos = data == null ? "" : data.getString("videos", "");
            if (enabled() && usesApple(prefs.getInt("canvasSource", 0)) && !track.isEmpty() && !videos.isEmpty())
                CanvasCache.fetchApple(ctx, track, videos, data.getBoolean("tall"), data.getBoolean("sharp"));
            return out;
        } else if ("heartbeat".equals(method)) {
            if (!player && !system) throw new SecurityException("Only hooked");
            SharedPreferences.Editor ed = prefs.edit().putLong(player ? "spotifySeen" : "systemSeen", System.currentTimeMillis());
            if (spotify && data != null) ed.putLong("spotifyVersion", data.getLong("loadedVersion", -1L));
            long exp = prefs.getLong("setupGeneration", 0L), rep = data == null ? -1L : data.getLong("setupGeneration", -1L), ver = data == null ? -1L : data.getLong("loadedVersion", -1L);
            if ((system && exp == 0L && ver == BuildConfig.VERSION_CODE) || (data != null && CanvasSetupPolicy.accepts(exp, rep, ver, BuildConfig.VERSION_CODE))) {
                ed.putBoolean(player ? "setupSpotify" : "setupSystem", true);
                if (system) ed.putInt("setupVersion", BuildConfig.VERSION_CODE).putLong("setupStartedAt", 0L);
            }
            ed.commit();
        } else if (!"query".equals(method)) throw new IllegalArgumentException("Unknown op");

        int mode = Math.max(0, Math.min(6, prefs.getInt("canvasSource", 0)));
        int shape = Math.max(0, Math.min(2, prefs.getInt("appleShape", 0)));
        int qual = Math.max(0, Math.min(2, prefs.getInt("appleQuality", 1)));
        int spC = videos(false), amC = videos(true) + AppleCanvasCache.count(ctx), ytC = YouTubeCanvasCache.count(ctx);
        out.putBoolean("installed", true); out.putBoolean("hostBlocked", prefs.getBoolean("hostBlocked", false));
        out.putBoolean("requestedEnabled", prefs.getBoolean("enabled", false)); out.putBoolean("enabled", enabled());
        out.putBoolean("showInPill", prefs.getBoolean("showInPill", false)); out.putBoolean("clockGlass", prefs.getBoolean("clockGlass", true));
        out.putInt("renderer", prefs.getInt("renderer", 0)); out.putInt("styleSpotify", prefs.getInt("styleSpotify", 0));
        out.putInt("styleApple", prefs.getInt("styleApple", 0)); out.putInt("styleYouTube", prefs.getInt("styleYouTube", 0));
        out.putInt("dim", prefs.getInt("dim", 35)); out.putInt("blur", prefs.getInt("blur", 18)); out.putInt("coverDim", prefs.getInt("coverDim", 45));
        out.putInt("canvasSource", mode); out.putInt("appleShape", shape); out.putInt("appleQuality", qual);
        out.putLong("setupGeneration", prefs.getLong("setupGeneration", 0L));
        if (host || own) {
            boolean granted = ScopeRequester.granted();
            if (ScopeRequester.connected() && !granted && prefs.getInt("setupVersion", 0) != 0)
                prefs.edit().putInt("setupVersion", 0).putLong("setupGeneration", 0L).putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
            boolean sysOk = ScopeRequester.systemLoaded(), spScope = ScopeRequester.spotifyScoped();
            if (ScopeRequester.connected() && !spScope) prefs.edit().remove("spotifyVersion").apply();
            out.putBoolean("systemLoaded", sysOk); out.putInt("setupProtocol", 1); out.putBoolean("frameworkConnected", ScopeRequester.connected());
            out.putBoolean("scopesGranted", granted); out.putBoolean("spotifyScoped", spScope);
            out.putString("viewState", spScope + "/" + spotifyLoaded() + "/" + spC + "/" + amC + "/" + ytC + "/" + mode);
            out.putBoolean("setupReady", granted && sysOk && prefs.getInt("setupVersion", 0) == BuildConfig.VERSION_CODE);
            out.putLong("setupStartedAt", prefs.getLong("setupStartedAt", 0L)); out.putString("scopeState", ScopeRequester.state());
        }
        out.putLong("spotifySeen", prefs.getLong("spotifySeen", 0)); out.putLong("systemSeen", prefs.getLong("systemSeen", 0));
        out.putString("lastTrack", prefs.getString("lastTrack", "")); out.putInt("count", spC); out.putInt("appleCount", amC); out.putInt("ytCount", ytC);

        try {
            JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
            String track = CanvasPolicy.track(arg);
            if (!track.isEmpty() && enabled()) {
                long now = SystemClock.elapsedRealtime();
                if (!track.equals(seenTrack)) { seenTrack = track; seenTrackAtMs = now; }
                long elapsed = now - seenTrackAtMs;
                File spFile = CanvasCache.file(ctx, track); String spUrl = entries.optString(track);
                boolean hasSpFile = spFile != null && spFile.isFile(), hasSpUrl = CanvasPolicy.video(spUrl), isAm = CanvasPolicy.isApple(track);
                String title = data == null ? "" : data.getString("title", ""), artist = data == null ? "" : data.getString("artist", ""), album = data == null ? "" : data.getString("album", "");
                long dur = data == null ? 0L : data.getLong("durationMs", 0L);
                boolean hasMeta = !title.isEmpty() || !artist.isEmpty() || !album.isEmpty(), hasYtMeta = !title.isEmpty() && !artist.isEmpty();

                if (isAm && usesApple(mode) && hasSpFile) out.putString("url", URI + "/video/" + track.substring(14));
                else if (mode == 4 && hasYtMeta) resolveYt(ctx, title, artist, dur, out);
                else if (mode == 3 && !isAm) { if (hasSpFile) out.putString("url", URI + "/video/" + track.substring(14)); else if (hasSpUrl) CanvasCache.fetch(ctx, track, spUrl); }
                else if (mode == 2 && hasMeta) resolveApple(ctx, title, artist, album, shape, qual, out);
                else if (mode == 1 || mode == 6) {
                    String ak = hasMeta ? AppleCanvasFetcher.findCachedAssetKey(ctx, title, artist, album, shape, qual) : "";
                    if (!ak.isEmpty()) out.putString("url", URI + "/apple/" + ak);
                    else {
                        boolean miss = !hasMeta || AppleCanvasFetcher.isKnownMiss(ctx, title, artist, album, shape);
                        if (!miss) AppleCanvasFetcher.resolveAsync(ctx, title, artist, album, shape, qual);
                        if (miss || elapsed >= APPLE_FALLBACK_GRACE_MS) {
                            if (!isAm && hasSpFile) out.putString("url", URI + "/video/" + track.substring(14));
                            else if (!isAm && hasSpUrl) CanvasCache.fetch(ctx, track, spUrl);
                            else if (mode == 1 && hasYtMeta && miss && (isAm || ("spotify:track:mc".equals(track.substring(0, Math.min(16, track.length()))) && "none".equals(SpotifyCanvasFetcher.checkLocal(ctx, track))) || elapsed >= APPLE_FALLBACK_GRACE_MS + 15_000L))
                                resolveYt(ctx, title, artist, dur, out);
                        }
                    }
                } else {
                    if (!isAm && hasSpFile) out.putString("url", URI + "/video/" + track.substring(14));
                    else if (!isAm && hasSpUrl) CanvasCache.fetch(ctx, track, spUrl);
                    else if (hasMeta && (isAm || elapsed >= SPOTIFY_FALLBACK_GRACE_MS)) {
                        String ak = AppleCanvasFetcher.findCachedAssetKey(ctx, title, artist, album, shape, qual);
                        if (!ak.isEmpty()) out.putString("url", URI + "/apple/" + ak);
                        else {
                            boolean miss = AppleCanvasFetcher.isKnownMiss(ctx, title, artist, album, shape);
                            if (!miss) AppleCanvasFetcher.resolveAsync(ctx, title, artist, album, shape, qual);
                            if (mode == 0 && hasYtMeta && (miss || elapsed >= SPOTIFY_FALLBACK_GRACE_MS + 15_000L))
                                resolveYt(ctx, title, artist, dur, out);
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }
    private static void resolveApple(Context c, String t, String a, String al, int s, int q, Bundle out) {
        String k = AppleCanvasFetcher.findCachedAssetKey(c, t, a, al, s, q);
        if (!k.isEmpty()) out.putString("url", URI + "/apple/" + k);
        else AppleCanvasFetcher.resolveAsync(c, t, a, al, s, q);
    }
    private static void resolveYt(Context c, String t, String a, long dur, Bundle out) {
        String k = YouTubeCanvasFetcher.findCachedKey(c, t, a);
        if (!k.isEmpty()) {
            YouTubeCanvasFetcher.cancelIfDifferent(t, a);
            out.putString("url", URI + "/yt/" + k);
            YouTubeCanvasFetcher.putSyncExtras(c, t, a, out);
            YouTubeCanvasFetcher.ensureSyncAsync(c, t, a);
        } else if (!YouTubeCanvasFetcher.isKnownMiss(c, t, a)) YouTubeCanvasFetcher.resolveAsync(c, t, a, dur);
        else YouTubeCanvasFetcher.cancelIfDifferent(t, a);
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if ((!caller("com.android.systemui") && Binder.getCallingUid() != android.os.Process.myUid()) || !"r".equals(mode) || !enabled())
            throw new FileNotFoundException("Canvas unavailable");
        java.util.List<String> p = uri.getPathSegments();
        if (p.size() == 2 && "apple".equals(p.get(0))) { File f = AppleCanvasCache.file(getContext(), p.get(1)); if (f == null || !f.isFile()) throw new FileNotFoundException("no"); AppleCanvasCache.touch(f); return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY); }
        if (p.size() == 2 && "yt".equals(p.get(0))) { File f = YouTubeCanvasCache.file(getContext(), p.get(1)); if (f == null || !f.isFile()) throw new FileNotFoundException("no"); YouTubeCanvasCache.touch(f); return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY); }
        if (p.size() != 2 || !"video".equals(p.get(0))) throw new FileNotFoundException("bad");
        File f = CanvasCache.file(getContext(), p.get(1)); if (f == null || !f.isFile()) throw new FileNotFoundException("no"); CanvasCache.touch(f);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) {
        if (u == null) return null; java.util.List<String> p = u.getPathSegments();
        if (p.size() == 2 && "yt".equals(p.get(0))) return p.get(1).endsWith(".webm") ? "video/webm" : "video/mp4";
        return (p.size() == 2 && ("apple".equals(p.get(0)) || "video".equals(p.get(0)))) ? "video/mp4" : null;
    }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
