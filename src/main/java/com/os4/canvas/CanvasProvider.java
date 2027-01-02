// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public final class CanvasProvider extends ContentProvider {
    public static final Uri URI = Uri.parse("content://com.yzc26623.HyperCanvas.bridge");
    private static final String[] HOSTS = {"com.yzc26623.HyperMusicCoverEnhanced", "top.yzc26623.HMCEnhanced"};
    private static final String MANAGE_EXTENSION = "com.yzc26623.HyperCanvas.permission.MANAGE_EXTENSION";
    private static final long SPOTIFY_FALLBACK_GRACE_MS = 1500L;
    private static final long APPLE_FALLBACK_GRACE_MS = 2500L;
    private static final long YT_FALLBACK_DELAY_MS = 15_000L;

    private SharedPreferences prefs;
    private String seenTrack = "";
    private long seenTrackAtMs = 0L;
    private String lastLoggedPlayback = "";

    @Override public boolean onCreate() {
        prefs = getContext().getSharedPreferences("canvas", 0);
        SharedPreferences.Editor mig = null;
        if (!prefs.getBoolean("defaultDim35", false)) {
            mig = prefs.edit().putBoolean("defaultDim35", true);
            if (prefs.getInt("dim", 20) == 20) mig.putInt("dim", 35);
        }
        if (!prefs.getBoolean("migrated3p", false)) {
            if (mig == null) mig = prefs.edit();
            int oldMode = prefs.getInt("canvasSource", 0);
            boolean sp = oldMode != 2 && oldMode != 4;
            boolean am = oldMode != 3 && oldMode != 4;
            boolean yt = oldMode == 0 || oldMode == 1 || oldMode == 4;
            int order = (oldMode == 1 || oldMode == 2 || oldMode == 6) ? 1 : (oldMode == 4 ? 2 : 0);
            mig.putBoolean("migrated3p", true)
               .putBoolean("spotifyEnabled", sp)
               .putBoolean("appleEnabled", am)
               .putBoolean("ytEnabled", yt)
               .putBoolean("spotifyBlockInApp", true)
               .putBoolean("spotifyPrefetch", false)
               .putBoolean("ytSync", true)
               .putInt("canvasSource", order)
               .remove("ytFallback");
        }
        if (mig != null) mig.apply();
        if (prefs.getInt("setupInstalledVersion", 0) != BuildConfig.VERSION_CODE) {
            prefs.edit().putInt("setupInstalledVersion", BuildConfig.VERSION_CODE)
                .putInt("setupVersion", 0).putLong("setupGeneration", 0L).putLong("setupStartedAt", 0L)
                .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
        }
        grantBridgeVisibility(getContext());
        return true;
    }

    static void grantBridgeVisibility(Context c) {
        for (String t : new String[]{"com.spotify.music", "com.android.systemui"}) {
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
        if (Binder.getCallingUid() >= android.os.Process.FIRST_APPLICATION_UID
                && c.checkCallingPermission(MANAGE_EXTENSION) == android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
        for (String h : HOSTS)
            if (caller(h) && c.getPackageManager().checkSignatures(h, c.getPackageName()) == android.content.pm.PackageManager.SIGNATURE_MATCH) return true;
        return false;
    }

    private boolean enabled() {
        return CanvasPolicy.enabled(prefs.getBoolean("enabled", false), prefs.getBoolean("hostBlocked", false));
    }

    private boolean spotifyLoaded() {
        return prefs.getLong("spotifyVersion", -1L) == BuildConfig.VERSION_CODE;
    }

    /** Reads a switch value whether HMC-E sent Boolean or Int (1/0). */
    @SuppressWarnings("deprecation")
    private boolean readSwitch(Bundle data, String key, boolean fallback) {
        if (data == null || !data.containsKey(key)) return fallback;
        Object v = data.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return fallback;
    }

    @Override public Bundle call(String m, String a, Bundle d) {
        return handle(m, a, d);
    }

    private synchronized Bundle handle(String method, String arg, Bundle data) {
        boolean own = Binder.getCallingUid() == android.os.Process.myUid();
        boolean host = host();
        boolean spotify = caller("com.spotify.music");
        boolean system = caller("com.android.systemui");
        if (!own && !host && !spotify && !system) throw new SecurityException("Untrusted Canvas bridge caller");

        Bundle out = new Bundle();
        Context ctx = getContext();

        if ("schema".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            return Schema.build(ctx,
                    data == null ? null : data.getString("locale"),
                    data != null && data.getBoolean("dark"),
                    spotifyLoaded(),
                    CanvasCache.count(ctx), CanvasCache.totalBytes(ctx),
                    AppleCanvasCache.count(ctx), AppleCanvasCache.totalBytes(ctx),
                    YouTubeCanvasCache.count(ctx), YouTubeCanvasCache.totalBytes(ctx),
                    prefs.getBoolean("spotifyEnabled", true),
                    prefs.getBoolean("appleEnabled", true),
                    prefs.getBoolean("ytEnabled", true));
        } else if ("requestScopes".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            ScopeRequester.request();
        } else if ("requestSpotify".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            ScopeRequester.requestSpotify();
        } else if ("prepareRestart".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (ScopeRequester.granted()) {
                prefs.edit().putLong("setupGeneration", prefs.getLong("setupGeneration", 0L) + 1L)
                    .putLong("setupStartedAt", System.currentTimeMillis()).putInt("setupVersion", 0)
                    .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
            }
        } else if ("block".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (data != null) {
                prefs.edit().putBoolean("hostBlocked", data.getBoolean("hostBlocked")).commit();
                ctx.getContentResolver().notifyChange(URI, null);
            }
        } else if ("clearSpotifyCache".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            prefs.edit().remove("entries").remove("recentTracks").apply();
            CanvasCache.clear(ctx);
        } else if ("clearAppleCache".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            AppleCanvasCache.clear(ctx);
        } else if ("clearYouTubeCache".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            YouTubeCanvasCache.clear(ctx);
        } else if ("configure".equals(method)) {
            if (!host && !own) throw new SecurityException("Only host");
            if (data != null) {
                prefs.edit()
                    .putBoolean("enabled", readSwitch(data, "enabled", prefs.getBoolean("enabled", false)))
                    .putBoolean("showInPill", readSwitch(data, "showInPill", prefs.getBoolean("showInPill", false)))
                    .putBoolean("clockGlass", readSwitch(data, "clockGlass", prefs.getBoolean("clockGlass", true)))
                    .putBoolean("spotifyEnabled", readSwitch(data, "spotifyEnabled", prefs.getBoolean("spotifyEnabled", true)))
                    .putBoolean("spotifyBlockInApp", readSwitch(data, "spotifyBlockInApp", prefs.getBoolean("spotifyBlockInApp", true)))
                    .putBoolean("spotifyPrefetch", readSwitch(data, "spotifyPrefetch", prefs.getBoolean("spotifyPrefetch", false)))
                    .putBoolean("appleEnabled", readSwitch(data, "appleEnabled", prefs.getBoolean("appleEnabled", true)))
                    .putBoolean("ytEnabled", readSwitch(data, "ytEnabled", prefs.getBoolean("ytEnabled", true)))
                    .putBoolean("ytSync", readSwitch(data, "ytSync", prefs.getBoolean("ytSync", true)))
                    .putInt("renderer", data.getInt("renderer", prefs.getInt("renderer", 0)) == 1 ? 1 : 0)
                    .putInt("styleSpotify", data.getInt("styleSpotify", prefs.getInt("styleSpotify", 0)) == 1 ? 1 : 0)
                    .putInt("styleApple", data.getInt("styleApple", prefs.getInt("styleApple", 0)) == 1 ? 1 : 0)
                    .putInt("styleYouTube", data.getInt("styleYouTube", prefs.getInt("styleYouTube", 0)) == 1 ? 1 : 0)
                    .putInt("dim", Math.max(0, Math.min(80, data.getInt("dim", prefs.getInt("dim", 35)))))
                    .putInt("blur", Math.max(0, Math.min(40, data.getInt("blur", prefs.getInt("blur", 18)))))
                    .putInt("coverDim", Math.max(0, Math.min(80, data.getInt("coverDim", prefs.getInt("coverDim", 45)))))
                    .putInt("canvasSource", Math.max(0, Math.min(2, data.getInt("canvasSource", prefs.getInt("canvasSource", 0)))))
                    .putInt("appleShape", Math.max(0, Math.min(2, data.getInt("appleShape", prefs.getInt("appleShape", 0)))))
                    .putInt("appleQuality", Math.max(0, Math.min(2, data.getInt("appleQuality", prefs.getInt("appleQuality", 1)))))
                    .putInt("spotifyScale", data.getInt("spotifyScale", prefs.getInt("spotifyScale", 0)) == 1 ? 1 : 0)
                    .putInt("ytQuality", Math.max(0, Math.min(2, data.getInt("ytQuality", prefs.getInt("ytQuality", 1)))))
                    .putInt("ytScale", Math.max(0, Math.min(2, data.getInt("ytScale", prefs.getInt("ytScale", 0)))))
                    .putInt("bandMode", Math.max(0, Math.min(2, data.getInt("bandMode", prefs.getInt("bandMode", 0)))))
                    .apply();
            }
            if (enabled()) { grantBridgeVisibility(ctx); ScopeRequester.request(); }
            if (!prefs.getBoolean("enabled", false)) {
                CanvasCache.cancelPending();
                AppleCanvasCache.cancelPending();
                YouTubeCanvasCache.cancelPending();
            } else {
                if (!prefs.getBoolean("spotifyEnabled", true)) CanvasCache.cancelPending();
                if (!prefs.getBoolean("appleEnabled", true)) AppleCanvasCache.cancelPending();
                if (!prefs.getBoolean("ytEnabled", true)) YouTubeCanvasCache.cancelPending();
            }
            ctx.getContentResolver().notifyChange(URI, null);
        } else if ("window".equals(method)) {
            if (!system && !spotify) throw new SecurityException("Only players");
            String cur = CanvasPolicy.track(arg);
            boolean prefetch = prefs.getBoolean("spotifyPrefetch", false);
            LinkedHashSet<String> tracks;
            if (prefetch) {
                ArrayList<String> recent = new ArrayList<>();
                try {
                    JSONArray s = new JSONArray(prefs.getString("recentTracks", "[]"));
                    for (int i = 0; i < s.length(); i++) recent.add(s.optString(i));
                } catch (Exception ignored) { }
                tracks = CanvasPolicy.window(arg, data == null ? null : data.getString("previous"),
                        data == null ? null : data.getString("next"), recent);
            } else {
                tracks = new LinkedHashSet<>();
                if (!cur.isEmpty()) tracks.add(cur);
            }
            if (!tracks.isEmpty() && enabled()) {
                prefs.edit().putString("recentTracks", new JSONArray(tracks).toString()).apply();
                CanvasCache.window(tracks);
                if (prefs.getBoolean("spotifyEnabled", true)) {
                    try {
                        JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                        for (String t : tracks) {
                            String u = entries.optString(t);
                            if (CanvasPolicy.video(u)) CanvasCache.fetch(ctx, t, u);
                        }
                    } catch (Exception ignored) { }
                }
            }
        } else if ("canvas".equals(method)) {
            if (!spotify) throw new SecurityException("Only Spotify");
            String track = CanvasPolicy.track(data == null ? null : data.getString("track"));
            String url = data == null ? null : data.getString("url");
            if (enabled() && !track.isEmpty() && CanvasCache.allowed(track) && CanvasPolicy.video(url)) {
                try {
                    JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                    entries.remove(track);
                    while (entries.length() >= 32) entries.remove(entries.keys().next());
                    entries.put(track, url);
                    prefs.edit().putString("entries", entries.toString()).putString("lastTrack", track).apply();
                    if (prefs.getBoolean("spotifyEnabled", true)) {
                        CanvasCache.fetch(ctx, track, url);
                        ctx.getContentResolver().notifyChange(URI, null);
                    }
                } catch (Exception ignored) { }
            }
        } else if ("heartbeat".equals(method)) {
            if (!spotify && !system) throw new SecurityException("Only hooked");
            SharedPreferences.Editor ed = prefs.edit().putLong(spotify ? "spotifySeen" : "systemSeen", System.currentTimeMillis());
            if (spotify && data != null) ed.putLong("spotifyVersion", data.getLong("loadedVersion", -1L));
            long exp = prefs.getLong("setupGeneration", 0L);
            long rep = data == null ? -1L : data.getLong("setupGeneration", -1L);
            long ver = data == null ? -1L : data.getLong("loadedVersion", -1L);
            if ((system && exp == 0L && ver == BuildConfig.VERSION_CODE)
                    || (data != null && CanvasSetupPolicy.accepts(exp, rep, ver, BuildConfig.VERSION_CODE))) {
                ed.putBoolean(spotify ? "setupSpotify" : "setupSystem", true);
                if (system) ed.putInt("setupVersion", BuildConfig.VERSION_CODE).putLong("setupStartedAt", 0L);
            }
            ed.commit();
        } else if (!"query".equals(method)) {
            throw new IllegalArgumentException("Unknown op");
        }

        int order = Math.max(0, Math.min(2, prefs.getInt("canvasSource", 0)));
        int shape = Math.max(0, Math.min(2, prefs.getInt("appleShape", 0)));
        int qual = Math.max(0, Math.min(2, prefs.getInt("appleQuality", 1)));
        int spScale = prefs.getInt("spotifyScale", 0) == 1 ? 1 : 0;
        int ytQual = Math.max(0, Math.min(2, prefs.getInt("ytQuality", 1)));
        int ytScale = Math.max(0, Math.min(2, prefs.getInt("ytScale", 0)));
        int bandMode = Math.max(0, Math.min(2, prefs.getInt("bandMode", 0)));
        boolean spOn = prefs.getBoolean("spotifyEnabled", true);
        boolean spBlock = prefs.getBoolean("spotifyBlockInApp", true);
        boolean spPrefetch = prefs.getBoolean("spotifyPrefetch", false);
        boolean amOn = prefs.getBoolean("appleEnabled", true);
        boolean ytOn = prefs.getBoolean("ytEnabled", true);
        boolean ytSync = prefs.getBoolean("ytSync", true);

        out.putBoolean("installed", true);
        out.putBoolean("hostBlocked", prefs.getBoolean("hostBlocked", false));
        out.putBoolean("requestedEnabled", prefs.getBoolean("enabled", false));
        out.putBoolean("enabled", enabled());
        out.putBoolean("showInPill", prefs.getBoolean("showInPill", false));
        out.putBoolean("clockGlass", prefs.getBoolean("clockGlass", true));
        out.putBoolean("spotifyEnabled", spOn);
        out.putBoolean("spotifyBlockInApp", spBlock);
        out.putBoolean("spotifyPrefetch", spPrefetch);
        out.putBoolean("appleEnabled", amOn);
        out.putBoolean("ytEnabled", ytOn);
        out.putBoolean("ytSync", ytSync);
        out.putInt("renderer", prefs.getInt("renderer", 0));
        out.putInt("styleSpotify", prefs.getInt("styleSpotify", 0));
        out.putInt("styleApple", prefs.getInt("styleApple", 0));
        out.putInt("styleYouTube", prefs.getInt("styleYouTube", 0));
        out.putInt("dim", prefs.getInt("dim", 35));
        out.putInt("blur", prefs.getInt("blur", 18));
        out.putInt("coverDim", prefs.getInt("coverDim", 45));
        out.putInt("canvasSource", order);
        out.putInt("appleShape", shape);
        out.putInt("appleQuality", qual);
        out.putInt("spotifyScale", spScale);
        out.putInt("ytQuality", ytQual);
        out.putInt("ytScale", ytScale);
        out.putInt("bandMode", bandMode);
        out.putLong("setupGeneration", prefs.getLong("setupGeneration", 0L));

        if (host || own) {
            boolean granted = ScopeRequester.granted();
            if (ScopeRequester.connected() && !granted && prefs.getInt("setupVersion", 0) != 0) {
                prefs.edit().putInt("setupVersion", 0).putLong("setupGeneration", 0L)
                    .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
            }
            boolean sysOk = ScopeRequester.systemLoaded(), spScope = ScopeRequester.spotifyScoped();
            if (ScopeRequester.connected() && !spScope) prefs.edit().remove("spotifyVersion").apply();
            out.putBoolean("systemLoaded", sysOk);
            out.putInt("setupProtocol", 1);
            out.putBoolean("frameworkConnected", ScopeRequester.connected());
            out.putBoolean("scopesGranted", granted);
            out.putBoolean("spotifyScoped", spScope);
            int spC = CanvasCache.count(ctx);
            int amC = AppleCanvasCache.count(ctx);
            int ytC = YouTubeCanvasCache.count(ctx);
            long spMb = CanvasCache.totalBytes(ctx) / (1024L * 1024L);
            long amMb = AppleCanvasCache.totalBytes(ctx) / (1024L * 1024L);
            long ytMb = YouTubeCanvasCache.totalBytes(ctx) / (1024L * 1024L);
            out.putString("viewState", spScope + "/" + spotifyLoaded() + "/" + spOn + "/" + amOn + "/" + ytOn + "/" + spC + ":" + spMb + "/" + amC + ":" + amMb + "/" + ytC + ":" + ytMb + "/" + order);
            out.putInt("count", spC);
            out.putInt("appleCount", amC);
            out.putInt("ytCount", ytC);
            out.putBoolean("setupReady", granted && sysOk && prefs.getInt("setupVersion", 0) == BuildConfig.VERSION_CODE);
            out.putLong("setupStartedAt", prefs.getLong("setupStartedAt", 0L));
            out.putString("scopeState", ScopeRequester.state());
        }

        out.putLong("spotifySeen", prefs.getLong("spotifySeen", 0));
        out.putLong("systemSeen", prefs.getLong("systemSeen", 0));
        out.putString("lastTrack", prefs.getString("lastTrack", ""));

        // Provider resolution for active track
        try {
            String track = CanvasPolicy.track(arg);
            if (!track.isEmpty() && enabled()) {
                long now = SystemClock.elapsedRealtime();
                if (!track.equals(seenTrack)) { seenTrack = track; seenTrackAtMs = now; }
                long elapsed = now - seenTrackAtMs;

                JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                File spFile = CanvasCache.file(ctx, track);
                String spUrl = entries.optString(track);
                boolean hasSpFile = spFile != null && spFile.isFile();
                boolean hasSpUrl = CanvasPolicy.video(spUrl);

                String title = data == null ? "" : data.getString("title", "");
                String artist = data == null ? "" : data.getString("artist", "");
                String album = data == null ? "" : data.getString("album", "");
                long dur = data == null ? 0L : data.getLong("durationMs", 0L);
                boolean hasMeta = !title.isEmpty() || !artist.isEmpty() || !album.isEmpty();
                boolean hasYtMeta = !title.isEmpty() && !artist.isEmpty();

                // Build ordered list of enabled providers: 0=SP, 1=AM, 2=YT
                int[] seq = order == 1 ? new int[]{1, 0, 2} : order == 2 ? new int[]{2, 0, 1} : new int[]{0, 1, 2};
                int[] active = new int[3];
                int count = 0;
                for (int p : seq) {
                    if ((p == 0 && spOn) || (p == 1 && amOn) || (p == 2 && ytOn)) active[count++] = p;
                }

                long waited = 0L;
                for (int i = 0; i < count; i++) {
                    int p = active[i];
                    if (p == 0) {
                        if (hasSpFile) {
                            String id = track.substring(14);
                            out.putString("url", URI + "/video/" + id);
                            recordPlayback(ctx, "SPOTIFY", id, spFile);
                            break;
                        }
                        if (hasSpUrl) CanvasCache.fetch(ctx, track, spUrl);
                        if (i + 1 < count) {
                            waited += SPOTIFY_FALLBACK_GRACE_MS;
                            if (elapsed < waited) break;
                        }
                    } else if (p == 1) {
                        if (!hasMeta) continue;
                        String ak = AppleCanvasFetcher.findCachedAssetKey(ctx, title, artist, album, shape, qual);
                        if (!ak.isEmpty()) {
                            out.putString("url", URI + "/apple/" + ak);
                            recordPlayback(ctx, "APPLE", ak, AppleCanvasCache.file(ctx, ak));
                            break;
                        }
                        boolean miss = AppleCanvasFetcher.isKnownMiss(ctx, title, artist, album, shape);
                        if (!miss) AppleCanvasFetcher.resolveAsync(ctx, title, artist, album, shape, qual);
                        if (i + 1 < count && !miss) {
                            int nextP = active[i + 1];
                            long grace = (nextP == 2) ? YT_FALLBACK_DELAY_MS : APPLE_FALLBACK_GRACE_MS;
                            waited += grace;
                            if (elapsed < waited) break;
                        }
                    } else if (p == 2) {
                        if (!hasYtMeta) continue;
                        if (resolveYt(ctx, title, artist, dur, ytQual, ytSync, out)) break;
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private boolean resolveYt(Context c, String t, String a, long dur, int ytQual, boolean ytSync, Bundle out) {
        String k = YouTubeCanvasFetcher.findCachedKey(c, t, a, ytQual);
        if (!k.isEmpty()) {
            YouTubeCanvasFetcher.cancelIfDifferent(t, a);
            out.putString("url", URI + "/yt/" + k);
            if (ytSync) {
                YouTubeCanvasFetcher.putSyncExtras(c, t, a, out);
                YouTubeCanvasFetcher.ensureSyncAsync(c, t, a);
            }
            recordPlayback(c, "YOUTUBE", k, YouTubeCanvasCache.file(c, k));
            return true;
        }
        if (!YouTubeCanvasFetcher.isKnownMiss(c, t, a)) YouTubeCanvasFetcher.resolveAsync(c, t, a, dur, ytQual, ytSync);
        else YouTubeCanvasFetcher.cancelIfDifferent(t, a);
        return false;
    }

    private void recordPlayback(Context ctx, String provider, String id, File file) {
        String key = provider + "|" + id;
        if (key.equals(lastLoggedPlayback)) return;
        lastLoggedPlayback = key;
        try {
            File log = new File(ctx.getCacheDir(), "canvas-playback.txt");
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            long bytes = (file != null && file.isFile()) ? file.length() : 0L;
            String name = (file != null) ? file.getName() : id;
            try (FileWriter fw = new FileWriter(log, log.length() < 65536)) {
                fw.write(ts + " [" + provider + "] id=" + id + " file=" + name + " bytes=" + bytes + "\n");
            }
        } catch (Exception ignored) { }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if ((!caller("com.android.systemui") && Binder.getCallingUid() != android.os.Process.myUid()) || !"r".equals(mode) || !enabled())
            throw new FileNotFoundException("Canvas unavailable");
        List<String> p = uri.getPathSegments();
        if (p.size() == 2 && "apple".equals(p.get(0))) {
            File f = AppleCanvasCache.file(getContext(), p.get(1));
            if (f == null || !f.isFile()) throw new FileNotFoundException("no");
            AppleCanvasCache.touch(f);
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if (p.size() == 2 && "yt".equals(p.get(0))) {
            File f = YouTubeCanvasCache.file(getContext(), p.get(1));
            if (f == null || !f.isFile()) throw new FileNotFoundException("no");
            YouTubeCanvasCache.touch(f);
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if (p.size() != 2 || !"video".equals(p.get(0))) throw new FileNotFoundException("bad");
        File f = CanvasCache.file(getContext(), p.get(1));
        if (f == null || !f.isFile()) throw new FileNotFoundException("no");
        CanvasCache.touch(f);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) {
        if (u == null) return null;
        List<String> p = u.getPathSegments();
        if (p.size() == 2 && "yt".equals(p.get(0))) return p.get(1).endsWith(".webm") ? "video/webm" : "video/mp4";
        return (p.size() == 2 && ("apple".equals(p.get(0)) || "video".equals(p.get(0)))) ? "video/mp4" : null;
    }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
