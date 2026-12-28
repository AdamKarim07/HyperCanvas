// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.json.JSONObject;
import java.io.File;
import java.io.FileNotFoundException;

/** Settings live in the extension; the host only controls them through authenticated calls. */
public final class CanvasProvider extends ContentProvider {
    public static final Uri URI = Uri.parse("content://com.yzc26623.HyperCanvas.bridge");
    private static final String[] HOSTS = {"com.yzc26623.HyperMusicCoverEnhanced", "top.yzc26623.HMCEnhanced"};
    private static final String MANAGE_EXTENSION = "com.yzc26623.HyperCanvas.permission.MANAGE_EXTENSION";
    private static final long SPOTIFY_FALLBACK_GRACE_MS = 1500L;
    private static final long APPLE_FALLBACK_GRACE_MS = 2500L;
    private SharedPreferences prefs;
    private String seenTrack = "";
    private long seenTrackAtMs = 0L;

    @Override public boolean onCreate() {
        prefs = getContext().getSharedPreferences("canvas", 0);
        if (!prefs.getBoolean("defaultDim35", false)) {
            SharedPreferences.Editor editor = prefs.edit().putBoolean("defaultDim35", true);
            if (prefs.getInt("dim", 20) == 20) editor.putInt("dim", 35);
            editor.apply();
        }
        if (prefs.getInt("setupInstalledVersion", 0) != BuildConfig.VERSION_CODE) {
            prefs.edit().putInt("setupInstalledVersion", BuildConfig.VERSION_CODE)
                .putInt("setupVersion", 0).putLong("setupGeneration", 0L).putLong("setupStartedAt", 0L)
                .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
        }
        grantBridgeVisibility(getContext());
        return true;
    }

    static void grantBridgeVisibility(Context context) {
        for (String target : new String[]{"com.spotify.music", "com.mochy.mochymusic", "com.android.systemui"}) {
            try { context.grantUriPermission(target, URI, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (RuntimeException e) { android.util.Log.w("MCCanvas", "Bridge visibility grant failed", e); }
        }
    }

    private boolean caller(String target) {
        String[] names = getContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (names != null) for (String name : names) if (target.equals(name)) return true;
        return false;
    }

    private boolean host() {
        Context context = getContext();
        if (Binder.getCallingUid() >= android.os.Process.FIRST_APPLICATION_UID
            && context.checkCallingPermission(MANAGE_EXTENSION) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        for (String host : HOSTS) {
            if (caller(host) && context.getPackageManager().checkSignatures(host, context.getPackageName())
                == android.content.pm.PackageManager.SIGNATURE_MATCH) return true;
        }
        return false;
    }

    private boolean enabled() {
        return CanvasPolicy.enabled(prefs.getBoolean("enabled", false), prefs.getBoolean("hostBlocked", false));
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle data) {
        boolean own = Binder.getCallingUid() == android.os.Process.myUid();
        boolean host = host();
        boolean spotifyApp = caller("com.spotify.music");
        boolean mochyApp = caller("com.mochy.mochymusic");
        boolean player = spotifyApp || mochyApp;
        boolean system = caller("com.android.systemui");
        if (!own && !host && !player && !system) throw new SecurityException("Untrusted Canvas bridge caller");
        Bundle out = new Bundle();

        if ("schema".equals(method)) {
            if (!host && !own) throw new SecurityException("Only the host can read the settings page");
            return Schema.build(getContext(), data == null ? null : data.getString("locale"));
        } else if ("requestScopes".equals(method)) {
            if (!host && !own) throw new SecurityException("Only the host can request scope approval");
            ScopeRequester.request();
        } else if ("prepareRestart".equals(method)) {
            if (!host && !own) throw new SecurityException("Only the host can prepare activation");
            if (ScopeRequester.granted()) {
                prefs.edit().putLong("setupGeneration", prefs.getLong("setupGeneration", 0L) + 1L)
                    .putLong("setupStartedAt", System.currentTimeMillis()).putInt("setupVersion", 0)
                    .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
            }
        } else if ("block".equals(method)) {
            if (!host && !own) throw new SecurityException("Only the host can block Canvas");
            if (data != null) {
                prefs.edit().putBoolean("hostBlocked", data.getBoolean("hostBlocked")).commit();
                getContext().getContentResolver().notifyChange(URI, null);
            }
        } else if ("configure".equals(method)) {
            if (!host && !own) throw new SecurityException("Only the host can configure Canvas");
            if (data != null) prefs.edit().putBoolean("enabled", data.getBoolean("enabled"))
                .putBoolean("showInPill", data.getBoolean("showInPill"))
                .putBoolean("clockGlass", data.getBoolean("clockGlass", prefs.getBoolean("clockGlass", true)))
                .putInt("renderer", data.getInt("renderer", prefs.getInt("renderer", 0)) == 1 ? 1 : 0)
                .putInt("dim", Math.max(0, Math.min(80, data.getInt("dim", 35))))
                .putInt("blur", Math.max(0, Math.min(40, data.getInt("blur", 18))))
                .putInt("coverDim", Math.max(0, Math.min(80, data.getInt("coverDim", 45))))
                .putInt("canvasSource", Math.max(0, Math.min(3, data.getInt("canvasSource", prefs.getInt("canvasSource", 0)))))
                .putInt("appleShape", Math.max(0, Math.min(2, data.getInt("appleShape", prefs.getInt("appleShape", 0)))))
                .putInt("appleQuality", Math.max(0, Math.min(2, data.getInt("appleQuality", prefs.getInt("appleQuality", 1)))))
                .apply();
            if (enabled()) {
                grantBridgeVisibility(getContext());
                ScopeRequester.request();
            }
            if (!prefs.getBoolean("enabled", false)) {
                // Cancel in-flight downloads only; preserve disk caches to avoid re-downloading.
                CanvasCache.cancelPending();
                AppleCanvasCache.cancelPending();
            } else {
                int srcMode = prefs.getInt("canvasSource", 0);
                if (srcMode == 2) CanvasCache.cancelPending();
                else if (srcMode == 3) AppleCanvasCache.cancelPending();
            }
            getContext().getContentResolver().notifyChange(URI, null);
        } else if ("spotifyAuth".equals(method)) {
            if (!spotifyApp && !own) throw new SecurityException("Only Spotify can publish auth");
            if (data != null) {
                SpotifyCanvasFetcher.saveAuth(getContext(),
                        data.getString("accessToken"),
                        data.getString("clientToken"));
            }
            return out;
        } else if ("checkMochy".equals(method)) {
            if (!mochyApp && !own) throw new SecurityException("Only Mochy can check local cache");
            out.putString("state", enabled() ? SpotifyCanvasFetcher.checkLocal(getContext(), arg) : "disabled");
            return out;
        } else if ("resolveMochy".equals(method)) {
            if (!mochyApp && !own) throw new SecurityException("Only Mochy can request Spotify lookup");
            if (enabled() && data != null && prefs.getInt("canvasSource", 0) != 2) {
                SpotifyCanvasFetcher.resolveAsync(
                        getContext(),
                        data.getString("track"),
                        data.getString("title"),
                        data.getString("artist"),
                        data.getString("album"),
                        data.getLong("durationMs", 0L));
            }
            return out;
        } else if ("window".equals(method)) {
            if (!system && !player) throw new SecurityException("Only hooked playback processes can select the playback window");
            java.util.ArrayList<String> recent = new java.util.ArrayList<>();
            try {
                org.json.JSONArray stored = new org.json.JSONArray(prefs.getString("recentTracks", "[]"));
                for (int i = 0; i < stored.length(); i++) recent.add(stored.optString(i));
            } catch (Exception ignored) { }
            java.util.LinkedHashSet<String> tracks = CanvasPolicy.window(arg,
                    data == null ? null : data.getString("previous"),
                    data == null ? null : data.getString("next"), recent);
            if (!tracks.isEmpty() && enabled()) {
                prefs.edit().putString("recentTracks", new org.json.JSONArray(tracks).toString()).apply();
                CanvasCache.window(getContext(), tracks);
                try {
                    JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                    if (prefs.getInt("canvasSource", 0) != 2) {
                        for (String track : tracks) {
                            String url = entries.optString(track);
                            if (CanvasPolicy.video(url)) CanvasCache.fetch(getContext(), track, url);
                        }
                    }
                } catch (Exception ignored) { }
            }
        } else if ("canvas".equals(method)) {
            if (!player) throw new SecurityException("Only hooked players can publish Canvas");
            String track = CanvasPolicy.track(data == null ? null : data.getString("track"));
            String url = data == null ? null : data.getString("url");
            if (enabled() && !track.isEmpty() && CanvasCache.allowed(track) && CanvasPolicy.video(url)) {
                try {
                    JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
                    entries.remove(track);
                    while (entries.length() >= 32) entries.remove(entries.keys().next());
                    entries.put(track, url);
                    prefs.edit().putString("entries", entries.toString()).putString("lastTrack", track).apply();
                    if (prefs.getInt("canvasSource", 0) != 2) {
                        CanvasCache.fetch(getContext(), track, url);
                        getContext().getContentResolver().notifyChange(URI, null);
                    }
                } catch (Exception ignored) { }
            }
        } else if ("heartbeat".equals(method)) {
            if (!player && !system) throw new SecurityException("Only hooked processes can report status");
            SharedPreferences.Editor editor = prefs.edit()
                    .putLong(player ? "spotifySeen" : "systemSeen", System.currentTimeMillis());
            long expectedGen = prefs.getLong("setupGeneration", 0L);
            long reportedGen = data == null ? -1L : data.getLong("setupGeneration", -1L);
            long loadedVer = data == null ? -1L : data.getLong("loadedVersion", -1L);
            boolean cliActivated = system && expectedGen == 0L && loadedVer == BuildConfig.VERSION_CODE;
            if (cliActivated || (data != null && CanvasSetupPolicy.accepts(expectedGen, reportedGen, loadedVer, BuildConfig.VERSION_CODE))) {
                editor.putBoolean(player ? "setupSpotify" : "setupSystem", true);
                if (system) {
                    editor.putInt("setupVersion", BuildConfig.VERSION_CODE).putLong("setupStartedAt", 0L);
                }
            }
            editor.commit();
        } else if (!"query".equals(method)) throw new IllegalArgumentException("Unknown Canvas operation");

        out.putBoolean("installed", true);
        out.putBoolean("hostBlocked", prefs.getBoolean("hostBlocked", false));
        out.putBoolean("requestedEnabled", prefs.getBoolean("enabled", false));
        out.putBoolean("enabled", enabled());
        out.putBoolean("showInPill", prefs.getBoolean("showInPill", false));
        out.putBoolean("clockGlass", prefs.getBoolean("clockGlass", true));
        out.putInt("renderer", prefs.getInt("renderer", 0));
        out.putInt("dim", prefs.getInt("dim", 35));
        out.putInt("blur", prefs.getInt("blur", 18));
        out.putInt("coverDim", prefs.getInt("coverDim", 45));
        int canvasSource = Math.max(0, Math.min(3, prefs.getInt("canvasSource", 0)));
        int appleShape = Math.max(0, Math.min(2, prefs.getInt("appleShape", 0)));
        int appleQuality = Math.max(0, Math.min(2, prefs.getInt("appleQuality", 1)));
        out.putInt("canvasSource", canvasSource);
        out.putInt("appleShape", appleShape);
        out.putInt("appleQuality", appleQuality);
        out.putLong("setupGeneration", prefs.getLong("setupGeneration", 0L));
        if (host || own) {
            boolean scopesGranted = ScopeRequester.granted();
            if (ScopeRequester.connected() && !scopesGranted && prefs.getInt("setupVersion", 0) != 0) {
                prefs.edit().putInt("setupVersion", 0).putLong("setupGeneration", 0L)
                    .putBoolean("setupSpotify", false).putBoolean("setupSystem", false).commit();
            }
            boolean systemLoaded = ScopeRequester.systemLoaded();
            out.putBoolean("systemLoaded", systemLoaded);
            out.putInt("setupProtocol", 1);
            out.putBoolean("frameworkConnected", ScopeRequester.connected());
            out.putBoolean("scopesGranted", scopesGranted);
            out.putBoolean("setupReady", scopesGranted && systemLoaded && prefs.getInt("setupVersion", 0) == BuildConfig.VERSION_CODE);
            out.putLong("setupStartedAt", prefs.getLong("setupStartedAt", 0L));
            out.putString("scopeState", ScopeRequester.state());
        }
        out.putLong("spotifySeen", prefs.getLong("spotifySeen", 0));
        out.putLong("systemSeen", prefs.getLong("systemSeen", 0));
        out.putString("lastTrack", prefs.getString("lastTrack", ""));
        try {
            JSONObject entries = new JSONObject(prefs.getString("entries", "{}"));
            File[] cached = new File(getContext().getCacheDir(), "canvas-videos").listFiles((dir, name) -> name.endsWith(".mp4"));
            out.putInt("count", cached == null ? 0 : cached.length);
            out.putInt("appleCount", AppleCanvasCache.count(getContext()));
            String track = CanvasPolicy.track(arg);
            if (!track.isEmpty() && enabled()) {
                long nowMs = SystemClock.elapsedRealtime();
                if (!track.equals(seenTrack)) {
                    seenTrack = track;
                    seenTrackAtMs = nowMs;
                }
                long elapsedMs = nowMs - seenTrackAtMs;

                File spotifyFile = CanvasCache.file(getContext(), track);
                String spotifyUrl = entries.optString(track);
                boolean hasSpotifyFile = spotifyFile != null && spotifyFile.isFile();
                boolean hasSpotifyUrl = CanvasPolicy.video(spotifyUrl);

                String metaTitle = data == null ? "" : data.getString("title", "");
                String metaArtist = data == null ? "" : data.getString("artist", "");
                String metaAlbum = data == null ? "" : data.getString("album", "");
                boolean hasMeta = !metaTitle.isEmpty() || !metaArtist.isEmpty() || !metaAlbum.isEmpty();

                if (canvasSource == 3) {
                    // Spotify only
                    if (hasSpotifyFile) out.putString("url", URI + "/video/" + track.substring(14));
                    else if (hasSpotifyUrl) CanvasCache.fetch(getContext(), track, spotifyUrl);
                } else if (canvasSource == 2) {
                    // Apple Music only
                    if (hasMeta) {
                        String appleKey = AppleCanvasFetcher.findCachedAssetKey(
                                getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality);
                        if (!appleKey.isEmpty()) out.putString("url", URI + "/apple/" + appleKey);
                        else AppleCanvasFetcher.resolveAsync(
                                getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality);
                    }
                } else if (canvasSource == 1) {
                    // Apple Music first, Spotify fallback
                    String appleKey = hasMeta ? AppleCanvasFetcher.findCachedAssetKey(
                            getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality) : "";
                    if (!appleKey.isEmpty()) {
                        out.putString("url", URI + "/apple/" + appleKey);
                    } else {
                        boolean appleMiss = !hasMeta || AppleCanvasFetcher.isKnownMiss(
                                getContext(), metaTitle, metaArtist, metaAlbum, appleShape);
                        if (!appleMiss) {
                            AppleCanvasFetcher.resolveAsync(
                                    getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality);
                        }
                        if (appleMiss || elapsedMs >= APPLE_FALLBACK_GRACE_MS) {
                            if (hasSpotifyFile) out.putString("url", URI + "/video/" + track.substring(14));
                            else if (hasSpotifyUrl) CanvasCache.fetch(getContext(), track, spotifyUrl);
                        }
                    }
                } else {
                    // Default (0): Spotify first, Apple Music fallback
                    if (hasSpotifyFile) {
                        out.putString("url", URI + "/video/" + track.substring(14));
                    } else if (hasSpotifyUrl) {
                        CanvasCache.fetch(getContext(), track, spotifyUrl);
                    } else if (hasMeta) {
                        boolean spotifyKnownMiss = track.startsWith("spotify:track:mc")
                                && "none".equals(SpotifyCanvasFetcher.checkLocal(getContext(), track));
                        if (spotifyKnownMiss || elapsedMs >= SPOTIFY_FALLBACK_GRACE_MS) {
                            String appleKey = AppleCanvasFetcher.findCachedAssetKey(
                                    getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality);
                            if (!appleKey.isEmpty()) {
                                out.putString("url", URI + "/apple/" + appleKey);
                            } else if (!AppleCanvasFetcher.isKnownMiss(
                                    getContext(), metaTitle, metaArtist, metaAlbum, appleShape)) {
                                AppleCanvasFetcher.resolveAsync(
                                        getContext(), metaTitle, metaArtist, metaAlbum, appleShape, appleQuality);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if ((!caller("com.android.systemui") && Binder.getCallingUid() != android.os.Process.myUid())
                || !"r".equals(mode) || !enabled()) throw new FileNotFoundException("Canvas unavailable");
        java.util.List<String> path = uri.getPathSegments();
        if (path.size() == 2 && "apple".equals(path.get(0))) {
            File file = AppleCanvasCache.file(getContext(), path.get(1));
            if (file == null || !file.isFile()) throw new FileNotFoundException("Apple Canvas is not cached");
            AppleCanvasCache.touch(file);
            logPlayback(getContext(), "APPLE", path.get(1), file);
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if (path.size() != 2 || !"video".equals(path.get(0))) throw new FileNotFoundException("Invalid Canvas path");
        File file = CanvasCache.file(getContext(), path.get(1));
        if (file == null || !file.isFile()) throw new FileNotFoundException("Canvas is not cached");
        CanvasCache.touch(file);
        logPlayback(getContext(), "SPOTIFY", path.get(1), file);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }


    private static synchronized void logPlayback(Context context, String source, String id, File file) {
        if (context == null || file == null) return;
        File log = new File(context.getCacheDir(), "canvas-playback.txt");
        try (java.io.FileWriter w = new java.io.FileWriter(log, log.length() < 32768)) {
            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            w.write(ts + " [" + source + "] id=" + id + " file=" + file.getName() + " bytes=" + file.length() + "\n");
        } catch (java.io.IOException ignored) { }
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
