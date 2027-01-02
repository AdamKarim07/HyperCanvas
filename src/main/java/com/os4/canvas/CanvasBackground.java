// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
// Modifications Copyright (C) 2026 puhboo
package com.os4.canvas;

import android.app.*;
import android.content.*;
import android.database.ContentObserver;
import android.graphics.*;
import android.media.*;
import android.media.session.*;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;
import java.lang.ref.WeakReference;
import java.util.*;

/** Owns one muted video surface, and never changes the host's wallpaper or view visibility. */
final class CanvasBackground {
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final HandlerThread thread = new HandlerThread("MCCanvasPlayback");
    private static Handler worker;
    private static Context context;
    // Keep the asynchronous cache provider alive while its lock-screen client needs it.
    private static ContentProviderClient cacheClient;
    private static void keepCacheClient(boolean keep) {
        if (keep && cacheClient == null) {
            cacheClient = context.getContentResolver().acquireContentProviderClient(CanvasProvider.URI);
        } else if (!keep && cacheClient != null) {
            cacheClient.close(); cacheClient = null;
        }
    }
    private static WeakReference<View> clock = new WeakReference<>(null);
    private static BandLayer layer;
    private static View keyguardAbove;
    private static TextureView texture;
    private static int[] band;
    private static CanvasGlVideoView glVideo;
    private static int renderer;
    private static boolean glesFailed, surfaceOwned, thawPending;
    private static long freezeGeneration;
    private static View videoView() { return glVideo != null ? glVideo : texture; }
    private static android.widget.ImageView frozenImage;
    private static FrameLayout frozenLayer;
    /** The layer playing out its fade for a track without Canvas, if one is. */
    private static FrameLayout fadingLayer;
    private static final long FADE_HOLD_MS = 350L, FADE_OUT_MS = 350L;
    private static View frozenDim;
    private static android.graphics.Bitmap frozenBitmap;
    /** The last frame shown before an unlock, held up while the same Canvas loads again. */
    private static android.graphics.Bitmap handoffFrame;
    private static String handoffTrack = "";
    private static volatile boolean frozenInAod;
    private static View dim;
    private static MediaPlayer player;
    private static Surface surface;
    private static String desired = "", currentTrack = "", failedUrl = "";
    private static long retryAt;
    private static volatile long generation;
    private static volatile boolean firstFrame, wantedPlaying = true, presentationVisible = true, bouncerVisible;
    private static boolean querying;
    private static long hostRequest;
    private static String lastRenderState = "";
    private static MediaController watched;
    private static final MediaController.Callback sessionCallback = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { wake(); }
        @Override public void onPlaybackStateChanged(PlaybackState state) { wake(); }
        @Override public void onSessionDestroyed() { wake(); }
    };
    private static void wake() { worker.removeCallbacks(tick); worker.post(tick); }
    private static void watch(MediaController selected) {
        if (watched != null && selected != null
                && watched.getSessionToken().equals(selected.getSessionToken())) return;
        if (watched != null) watched.unregisterCallback(sessionCallback);
        watched = selected;
        if (watched != null) watched.registerCallback(sessionCallback, worker);
    }
    private static int normalDim = 35, coverDim = 45, blur = 18, videoW, videoH;
    private static boolean large;
    private static android.animation.ValueAnimator effectAnimator;
    private static float shownBlur, shownDim, targetBlur = Float.NaN, targetDim = Float.NaN;
    private static String diagnosticTrack;
    private static boolean artworkFallback;
    private static boolean backdropAllowed;
    private static volatile boolean showInPill, clockGlass;
    /** The lock screen's glass samples the video only while it is in full view (see ClockGlass). */
    private static void syncClockGlass() {
        main.post(() -> {
            // The AOD keeps the glass on the frozen frame: its snapshot layer, or the paused video.
            View surface = frozenInAod && frozenLayer != null ? frozenLayer : layer;
            // A live GL surface is not part of SystemUI's drawing; its frozen snapshot is.
            boolean drawn = glVideo == null || frozenInAod && frozenImage != null;
            boolean framed = firstFrame || thawPending && frozenImage != null;
            // Fading in or out too: the glass blends the wallpaper and the video at its alpha.
            boolean shown = layer != null && framed && drawn
                    && presentationVisible && surface.getVisibility() == View.VISIBLE;
            ClockGlass.set(shown, shown && clockGlass, layer != null ? layer.getRootView() : null);
        });
    }
    static void track(View value) { main.post(() -> clock = new WeakReference<>(value)); }
    /** Read once: a new HMC-E only runs after SystemUI restarts, and this with it. */
    private static Boolean hostVideos;
    private static boolean hostVideos() {
        if (hostVideos == null) hostVideos = Schema.hostPlaysVideos(context);
        return hostVideos;
    }
    private static volatile boolean spotifyAsCover, appleAsCover, ytAsCover, ytSyncEnabled = true, hostFullCover;
    private static volatile int spotifyScale, ytScale, bandMode;
    private static volatile String ytSkips = "", ytKept = "";
    private static volatile long ytDurMs;
    private static volatile long spBasePosMs = -1L, spBaseElapsedMs, lastSeekAtMs;
    private static volatile float spSpeed = 1f;
    private static volatile boolean spPlaying, seekInFlight;
    private static volatile long syncSeekStartMs, syncSeekTargetMs, lastSyncLogMs, estSeekLeadMs = 180L;
    private static volatile String syncSeekKind = "", lastSyncMeta = "";
    private static volatile boolean needsPostStartSync, syncSeekWasPlaying;
    private static volatile int fineSeekCount;
    private static long spAgeMs() {
        long base = spBaseElapsedMs;
        return base > 0L ? Math.max(0L, SystemClock.elapsedRealtime() - base) : -1L;
    }
    private static long safePosition(MediaPlayer p) {
        try { return p.getCurrentPosition(); } catch (Throwable ignored) { return -1L; }
    }
    private static boolean safePlaying(MediaPlayer p) {
        try { return p.isPlaying(); } catch (Throwable ignored) { return false; }
    }
    private static int safeDuration(MediaPlayer p) {
        try { return p.getDuration(); } catch (Throwable ignored) { return -1; }
    }
    private static String ytCkFromDesired() {
        String prefix = CanvasProvider.URI + "/yt/";
        return desired.startsWith(prefix) ? desired.substring(prefix.length()) : "";
    }
    private static void recordYtSync(String line) {
        if (worker == null || context == null) return;
        final long ts = System.currentTimeMillis();
        worker.post(() -> {
            java.io.File file = new java.io.File(context.getCacheDir(), "hypercanvas-yt-sync.txt");
            try (java.io.FileWriter out = new java.io.FileWriter(file, file.length() < 32768)) {
                out.write(ts + " " + line + "\n");
            } catch (java.io.IOException ignored) { }
        });
    }
    private static long currentSpotifyPosMs() {
        long base = spBasePosMs;
        if (base < 0L) return -1L;
        if (!spPlaying) return base;
        long dt = Math.max(0L, SystemClock.elapsedRealtime() - spBaseElapsedMs);
        return base + (long) (dt * (spSpeed > 0f ? spSpeed : 1f));
    }
    private static void syncYtPlayer(String activeTrack) {
        if (!ytSyncEnabled || player == null || !firstFrame || (!wantedPlaying && spBasePosMs < 0L)) return;
        if (activeTrack.isEmpty() || !activeTrack.equals(currentTrack)) return;
        if (!desired.startsWith(CanvasProvider.URI + "/yt/")) return;
        long now = SystemClock.uptimeMillis();
        if (seekInFlight && now - lastSeekAtMs < 1500L) return;
        String ytCk = ytCkFromDesired();
        if (seekInFlight) {
            recordYtSync("SEEK_TIMEOUT ck=" + ytCk + " kind=" + syncSeekKind
                    + " waitMs=" + (now - lastSeekAtMs) + " seekTo=" + syncSeekTargetMs
                    + " actual=" + safePosition(player) + " spPos=" + currentSpotifyPosMs()
                    + " playing=" + safePlaying(player));
            syncSeekStartMs = 0L; syncSeekKind = ""; syncSeekWasPlaying = false;
        }
        seekInFlight = false;
        long spPos = currentSpotifyPosMs();
        if (spPos < 0L) return;
        try {
            int dur = player.getDuration();
            if (dur <= 0) return;
            long target = YouTubeSyncMap.spotifyToFileMs(spPos, ytSkips, ytKept, ytDurMs);
            if (target >= dur - 1000L) return;
            long actual = player.getCurrentPosition();
            long diff = actual - target;
            long drift = Math.abs(diff);
            String meta = ytDurMs + "|" + ytSkips + "|" + ytKept;
            if (!meta.equals(lastSyncMeta)) {
                lastSyncMeta = meta;
                recordYtSync("META ck=" + ytCk + " od=" + ytDurMs + " sk=" + ytSkips + " kp=" + ytKept);
            }
            if (drift <= 200L) fineSeekCount = 0;
            String reason = "";
            String kind = "SYNC";
            if (needsPostStartSync) {
                needsPostStartSync = false;
                if (drift > 180L) { reason = "POST_START"; kind = "POST_START"; }
            } else if (drift > 1500L && now - lastSeekAtMs >= 600L) {
                fineSeekCount = 0; reason = ">1500";
            } else if (drift > 650L && now - lastSeekAtMs >= 5000L && fineSeekCount < 2) {
                fineSeekCount++; reason = ">650";
            }
            if (!reason.isEmpty()) {
                float spd = spSpeed > 0f ? spSpeed : 1f;
                long leadMs = spPlaying ? Math.max(0L, Math.min(1000L, Math.round(estSeekLeadMs * spd))) : 0L;
                long seekTo = YouTubeSyncMap.spotifyToFileMs(spPos + leadMs, ytSkips, ytKept, ytDurMs);
                seekTo = Math.min(seekTo, Math.max(0L, dur - 300L));
                seekInFlight = true; lastSeekAtMs = now; syncSeekStartMs = now;
                syncSeekTargetMs = seekTo; syncSeekKind = kind; syncSeekWasPlaying = spPlaying;
                player.seekTo(seekTo, MediaPlayer.SEEK_CLOSEST);
            } else if (now - lastSyncLogMs >= 2000L) {
                lastSyncLogMs = now;
                recordYtSync("SYNC ck=" + ytCk + " spPos=" + spPos + " target=" + target + " actual=" + actual + " diff=" + diff);
            }
        } catch (Throwable t) {
            seekInFlight = false; syncSeekStartMs = 0L; syncSeekKind = ""; syncSeekWasPlaying = false;
        }
    }
    private static String lastWindow = "";
    private static boolean hasVideo;
    static void start(Context value) {
        if (context != null) return;
        context = value;
        thread.start(); worker = new Handler(thread.getLooper());
        context.getContentResolver().registerContentObserver(CanvasProvider.URI, true, new ContentObserver(worker) {
            @Override public void onChange(boolean selfChange) { worker.removeCallbacks(tick); worker.post(tick); }
        });
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if ("com.os4.canvas.SCENE_CHANGED".equals(i.getAction())) {
                    main.post(() -> host(firstFrame, false));
                } else { worker.removeCallbacks(tick); worker.post(tick); }
            }
        }, new IntentFilter() {{ addAction("com.os4.canvas.SCENE_CHANGED"); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT); }}, Context.RECEIVER_NOT_EXPORTED);
        // A player appearing or taking over is an event too, not something to find on the next tick.
        try {
            context.getSystemService(MediaSessionManager.class)
                    .addOnActiveSessionsChangedListener(sessions -> wake(), null, worker);
        } catch (RuntimeException e) { android.util.Log.w("MCCanvas", "No session events", e); }
        worker.post(tick);
    }
    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            long delay = 5000L;
            try {
                boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
                boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
                Bundle queried;
                try { queried = context.getContentResolver().call(CanvasProvider.URI, "query", null, null); }
                catch (RuntimeException e) { queried = null; }
                final Bundle config = queried;
                // HyperOS freezes the app's own process ~30s after the unlock, and its provider stops
                // answering. That is not Canvas switched off: tearing down here lost the frame the
                // AOD was to show, and it fell back to the wallpaper blur.
                if (config == null && frozenInAod) {
                    worker.removeCallbacks(this);
                    if (interactive) worker.postDelayed(this, delay);
                    return;
                }
                boolean enabled = config != null && config.getBoolean("enabled");
                showInPill = config != null && config.getBoolean("showInPill");
                clockGlass = config != null && config.getBoolean("clockGlass");
                spotifyAsCover = config != null && config.getInt("styleSpotify") == 1;
                appleAsCover = config != null && config.getInt("styleApple") == 1;
                ytAsCover = config != null && config.getInt("styleYouTube") == 1;
                ytSyncEnabled = config == null || config.getBoolean("ytSync", true);
                int nextSpScale = config == null ? 0 : config.getInt("spotifyScale", 0);
                int nextYtScale = config == null ? 0 : config.getInt("ytScale", 0);
                int nextBandMode = config == null ? 0 : config.getInt("bandMode", 0);
                if (nextSpScale != spotifyScale || nextYtScale != ytScale || nextBandMode != bandMode) {
                    spotifyScale = nextSpScale;
                    ytScale = nextYtScale;
                    bandMode = nextBandMode;
                    main.post(() -> { placeLayer(); transform(); effects(); });
                }
                syncClockGlass();
                keepCacheClient(enabled && interactive && locked);
                if (!enabled || !interactive || !locked) {
                    // Screen off: one pass to freeze or clear, then no polling until SCREEN_ON or a
                    // config change wakes the tick. Every 5s here kept SystemUI busy all night: a
                    // provider round trip, a capture and an ordered broadcast to HMC-E each time.
                    if (!interactive) delay = 0L;
                    else if (!locked) delay = 30_000L;
                    watch(null);
                    boolean temporary = enabled;
                    main.post(() -> {
                        backdropAllowed = false; artworkFallback = false;
                        // At the unlock the Canvas pauses, frozen and blurred on that frame, and stays
                        // for the AOD; the next lock screen plays it on. Torn down at the unlock,
                        // the AOD had nothing to freeze and showed the wallpaper blur.
                        onHome = enabled && interactive && !locked;
                        if (enabled && (!locked || !interactive) && (frozenInAod || firstFrame && presentationVisible)) {
                            freezeForAod();
                            host(true, true);
                        } else captureThen(() -> { clear(); host(false, temporary); });
                        showFrozen();
                    });
                } else {
                    onHome = false;
                    delay = 700L;
                    MediaSessionManager sessions = context.getSystemService(MediaSessionManager.class);
                    MediaController selected = null;
                    for (MediaController item : sessions.getActiveSessions(null)) {
                        if (!"com.spotify.music".equals(item.getPackageName())) continue;
                        PlaybackState state = item.getPlaybackState();
                        if (state != null && CanvasPolicy.acceptPlaybackState(state.getState(), firstFrame && watched != null
                                && watched.getSessionToken().equals(item.getSessionToken()))) {
                            if (selected == null || state.getState() == PlaybackState.STATE_PLAYING) selected = item;
                            if (state.getState() == PlaybackState.STATE_PLAYING) break;
                        }
                    }
                    PlaybackState selState = selected == null ? null : selected.getPlaybackState();
                    wantedPlaying = selState != null && selState.getState() == PlaybackState.STATE_PLAYING;
                    if (selState != null && selState.getPosition() >= 0L) {
                        spBasePosMs = selState.getPosition();
                        spBaseElapsedMs = selState.getLastPositionUpdateTime();
                        spSpeed = selState.getPlaybackSpeed() > 0f ? selState.getPlaybackSpeed() : 1f;
                        spPlaying = wantedPlaying;
                    } else {
                        spBasePosMs = -1L;
                        spPlaying = false;
                    }
                    watch(selected);
                    if (layer != null) {
                        final boolean pauseFlow = !wantedPlaying || !presentationVisible || bouncerVisible || frozenInAod;
                        main.post(() -> { if (layer != null) layer.setPaused(pauseFlow); });
                    }
                    if (player != null && firstFrame) {
                        if (wantedPlaying && presentationVisible && !bouncerVisible && !frozenInAod && waitingTrack.isEmpty() && !player.isPlaying()) player.start();
                        else if ((!wantedPlaying || !presentationVisible || bouncerVisible || frozenInAod) && player.isPlaying()) player.pause();
                    }
                    MediaMetadata metadata = selected == null ? null : selected.getMetadata();
                    String identity = identity(metadata);
                    // A seek can briefly omit metadata without changing the playing track.
                    final String track = identity.isEmpty() && selected != null && firstFrame
                            ? currentTrack : identity;
                    if (presentationVisible && !bouncerVisible && !frozenInAod && waitingTrack.isEmpty()) {
                        syncYtPlayer(track);
                    }
                    String marker = selected == null ? "no-session"
                            : track + ":" + (metadata == null ? "no-metadata" : metadata.keySet());
                    if (!marker.equals(diagnosticTrack)) {
                        diagnosticTrack = marker;
                        try (java.io.FileWriter file = new java.io.FileWriter(new java.io.File(context.getCacheDir(), "hypercanvas-session.txt"))) {
                            file.write(marker);
                        } catch (Exception ignored) { }
                    }
                    Bundle neighbors = new Bundle();
                    if (selected != null && !track.isEmpty()) {
                        java.util.List<MediaSession.QueueItem> queue = selected.getQueue();
                        if (queue != null) for (int index = 0; index < queue.size(); index++) {
                            String id = CanvasPolicy.track(queue.get(index).getDescription().getMediaId());
                            if (track.equals(id)) {
                                if (index > 0) neighbors.putString("previous", queue.get(index - 1).getDescription().getMediaId());
                                if (index + 1 < queue.size()) neighbors.putString("next", queue.get(index + 1).getDescription().getMediaId());
                                break;
                            }
                        }
                        // A cached video under an unchanged queue has nothing left to prepare.
                        String ids = track + neighbors.getString("previous", "") + neighbors.getString("next", "");
                        if (!hasVideo || !ids.equals(lastWindow)) {
                            context.getContentResolver().call(CanvasProvider.URI, "window", track, neighbors);
                            lastWindow = ids;
                        }
                    }
                    Bundle qm = null;
                    if (metadata != null && !track.isEmpty()) {
                        qm = new Bundle();
                        String metaArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
                        if (metaArtist == null || metaArtist.trim().isEmpty()) {
                            metaArtist = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                        }
                        qm.putString("title", metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
                        qm.putString("artist", metaArtist);
                        qm.putString("album", metadata.getString(MediaMetadata.METADATA_KEY_ALBUM));
                        qm.putLong("durationMs", metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
                    }
                    Bundle result = context.getContentResolver().call(CanvasProvider.URI, "query", track, qm);
                    String url = result == null ? "" : result.getString("url", "");
                    final String nextYtSkips = result == null ? "" : result.getString("ytSkips", "");
                    final String nextYtKept = result == null ? "" : result.getString("ytKept", "");
                    final long nextYtDurMs = result == null ? 0L : result.getLong("ytDurMs", 0L);
                    hasVideo = !url.isEmpty();
                    boolean temporary = selected == null;
                    boolean ok = !track.isEmpty() && (url.equals(CanvasProvider.URI + "/video/" + track.substring(14)) || url.startsWith(CanvasProvider.URI + "/apple/") || url.startsWith(CanvasProvider.URI + "/yt/"));
                    if (!ok) main.post(() -> {
                        if (holdForCanvas(track, temporary)) return;
                        backdropAllowed = true; artworkFallback = !temporary && !track.isEmpty(); fadeOutThenClear(); host(false, temporary);
                    });
                    else main.post(() -> {
                        waitingTrack = "";
                        int selectedRenderer = config.getInt("renderer", 0) == 1 ? 1 : 0;
                        if (renderer != selectedRenderer) {
                            clear(); renderer = selectedRenderer; glesFailed = false;
                        }
                        restoreFromAod();
                        backdropAllowed = true;
                        artworkFallback = false;
                        normalDim = result.getInt("dim", 35); coverDim = result.getInt("coverDim", 45); blur = result.getInt("blur", 18);
                        String ytPrefix = CanvasProvider.URI + "/yt/";
                        if (url.startsWith(ytPrefix)) {
                            ytSkips = nextYtSkips; ytKept = nextYtKept; ytDurMs = nextYtDurMs;
                        } else {
                            ytSkips = ""; ytKept = ""; ytDurMs = 0L;
                        }
                        if (!track.equals(currentTrack) || !url.equals(desired)) {
                            seekInFlight = false; lastSeekAtMs = 0L; syncSeekStartMs = 0L; syncSeekTargetMs = 0L;
                            syncSeekKind = ""; syncSeekWasPlaying = false; lastSyncLogMs = 0L; lastSyncMeta = "";
                            needsPostStartSync = false; estSeekLeadMs = 180L; fineSeekCount = 0;
                            // From one Canvas to the next, the last frame stays until the new video's first:
                            // cut away, the wallpaper's cover change and a dark card flashed between them.
                            // shortcut: TextureView only, its capture is synchronous; GL still cuts away.
                            if (glVideo == null && !track.equals(currentTrack) && !frozenInAod) {
                                captureThen(() -> { });
                                if (handoffFrame != null) handoffTrack = track;
                            }
                            clear(); currentTrack = track; desired = url; ensureLayer(); playIfReady();
                        } else if (layer == null || !layer.isAttachedToWindow()) { clear(); currentTrack = track; desired = url; ensureLayer(); playIfReady(); }
                        if (firstFrame) host(true, false);
                        // Hidden and frameless, it would never ask again: ask only whether to show.
                        else if (layer != null && layer.getVisibility() != View.VISIBLE) host(false, false, true);
                        else if (desired.equals(failedUrl) && SystemClock.uptimeMillis() >= retryAt) playIfReady();
                        orderLayer();
                        effects();
                        recordRenderState();
                    });
                }
            } catch (Throwable t) { keepCacheClient(false); android.util.Log.w("MCCanvas", "Canvas background unavailable", t); main.post(() -> { if (frozenInAod) return; artworkFallback = false; clear(); host(false, true); }); }
            worker.removeCallbacks(this);
            if (delay > 0L) worker.postDelayed(this, delay);
        }
    };
    static String identity(MediaMetadata metadata) {
        if (metadata == null) return "";
        for (String key : new String[]{MediaMetadata.METADATA_KEY_MEDIA_ID, MediaMetadata.METADATA_KEY_MEDIA_URI, "com.spotify.music.metadata.TRACK_URI"}) {
            String track = CanvasPolicy.track(metadata.getString(key));
            if (!track.isEmpty()) return track;
        }
        return "";
    }
    private static void ensureLayer() {
        View anchor = clock.get();
        if (anchor == null || !anchor.isAttachedToWindow()) return;
        View root = anchor.getRootView();
        int id = anchor.getResources().getIdentifier("keyguard_background_layer", "id", "com.android.systemui");
        View background = id == 0 ? null : root.findViewById(id);
        if (!(background instanceof ViewGroup)) return;
        ViewGroup parent = (ViewGroup) background;
        keyguardAbove = null;
        int keyguardId = anchor.getResources().getIdentifier("keyguard_root_view", "id", "com.android.systemui");
        // Keep both live video and the AOD snapshot outside the OEM scale animation.
        for (Object current = background; keyguardId != 0 && current instanceof View;
                current = ((View) current).getParent()) {
            View view = (View) current;
            if (view.getId() == keyguardId && view.getParent() instanceof ViewGroup) {
                parent = (ViewGroup) view.getParent();
                keyguardAbove = view;
                break;
            }
        }
        layer = new BandLayer(parent.getContext()); layer.setTag("HMCSpotifyCanvas");
        layer.setClickable(false); layer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        layer.setAlpha(0f);
        // Hidden until the host says to show it: a visible video surface cuts a hole through
        // SystemUI's window even at alpha 0, and the wake showed black behind the depth subject.
        layer.setVisibility(presentationVisible ? View.VISIBLE : View.INVISIBLE);
        // Its own surface cannot be feathered into the band.
        if (renderer == 1 && !glesFailed && !hostFullCover) {
            glVideo = new CanvasGlVideoView(parent.getContext(), new CanvasGlVideoView.Callback() {
                @Override public void ready(CanvasGlVideoView view) {
                    if (glVideo == view) playIfReady();
                }
                @Override public void presented(CanvasGlVideoView view) {
                    if (glVideo != view || layer == null) return;
                    if (!firstFrame) {
                        firstFrame = true; host(true, false); effects();
                        // Already told to show: no need to wait for the answer to fade in.
                        if (presentationVisible) fadeIn();
                    }
                    finishThaw();
                }
                @Override public void failed(CanvasGlVideoView view, String reason) {
                    if (glVideo == view) fallbackToTexture(reason);
                }
            });
            // Its own surface ignores the layer's alpha: before the first frame it showed as
            // black over the wallpaper, for seconds while the song is paused.
            glVideo.setAlpha(0f);
        } else {
            texture = new TextureView(parent.getContext());
            // Keep puhboo's opaque fix for the compatible renderer.
            texture.setOpaque(true);
            final TextureView created = texture;
            texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
                    if (texture == created) playIfReady();
                }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {
                    if (texture == created) transform();
                }
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
                    if (texture == created) release();
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture t) {
                    // Called from TextureView's own draw, while the layer walks its children:
                    // taking the frozen frame out here left a null child in that walk and
                    // crashed SystemUI. It goes after this frame instead.
                    if (texture == created && thawPending) main.post(() -> { if (texture == created) finishThaw(); });
                    if (texture == created && layer != null && layer.isBandActive() && bandMode != BandLayer.MODE_OFF && (behindOf != generation || (behindRetries > 0 && SystemClock.uptimeMillis() >= behindRetryAt))) main.post(CanvasBackground::grabBehind);
                }
            });
        }
        dim = new View(parent.getContext()); dim.setBackgroundColor(Color.BLACK);
        layer.addView(videoView(), new FrameLayout.LayoutParams(-1, -1));
        layer.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        parent.addView(layer, keyguardAbove == null ? parent.getChildCount() : parent.indexOfChild(keyguardAbove),
                new ViewGroup.LayoutParams(-1, -1));
        behindOf = -1L;
        placeLayer();
        orderLayer();
        final CanvasGlVideoView pending = glVideo;
        if (pending != null) main.postDelayed(new Runnable() {
            @Override public void run() {
                if (glVideo != pending || firstFrame) return;
                // A hidden layer draws nothing; that is not the renderer failing.
                if (layer == null || layer.getVisibility() != View.VISIBLE) main.postDelayed(this, 8000L);
                else fallbackToTexture("No GLES frame after 8 seconds");
            }
        }, 8000L);
        showHandoff();
        android.util.Log.i("MCCanvas", "Renderer: " + (glVideo == null ? "TextureView" : "OpenGL ES"));
    }
    private static void fallbackToTexture(String reason) {
        if (glVideo == null) return;
        android.util.Log.w("MCCanvas", "GLES fallback: " + reason);
        String url = desired, track = currentTrack;
        glesFailed = true;
        clear();
        if (!context.getSystemService(PowerManager.class).isInteractive()) {
            host(false, true);
            return;
        }
        currentTrack = track; desired = url;
        ensureLayer(); playIfReady();
    }
    private static void orderLayer() {
        if (layer == null || !(layer.getParent() instanceof ViewGroup)) return;
        ViewGroup parent = (ViewGroup) layer.getParent();
        // This sibling must stay behind all keyguard controls and big artwork.
        if (keyguardAbove != null && keyguardAbove.getParent() == parent) return;
        View artwork = null;
        for (int index = 0; index < parent.getChildCount(); index++) {
            View child = parent.getChildAt(index);
            if ("HMCBigCoverArtwork".equals(child.getTag())) {
                artwork = child;
                break;
            }
        }
        int target = parent.getChildCount() - (artwork == null ? 1 : 2);
        if (parent.indexOfChild(layer) == target
                && (artwork == null || parent.indexOfChild(artwork) == parent.getChildCount() - 1)) return;
        // Keep the Canvas over the wallpaper, but the host's artwork over the Canvas.
        layer.bringToFront();
        if (artwork != null) artwork.bringToFront();
    }
    private static void playIfReady() {
        if (videoView() == null || (glVideo != null ? glVideo.videoSurface() == null
                : !texture.isAvailable()) || desired.isEmpty()
                || (desired.equals(failedUrl) && SystemClock.uptimeMillis() < retryAt)) return;
        long token = ++generation;
        String url = desired;
        final CanvasGlVideoView requestedGl = glVideo;
        boolean owned = requestedGl == null;
        Surface next = owned ? new Surface(texture.getSurfaceTexture()) : requestedGl.videoSurface();
        worker.post(() -> {
            if (token != generation) { if (owned) next.release(); return; }
            dispose();
            if (requestedGl != null) requestedGl.releaseRetiredSurfaces();
            surface = next; surfaceOwned = owned;
            try {
                MediaPlayer created = new MediaPlayer(); player = created;
                created.setSurface(next); created.setVolume(0f, 0f); created.setLooping(true);
                final boolean isYtUrl = url.startsWith(CanvasProvider.URI + "/yt/");
                final String ytCk = isYtUrl ? url.substring((CanvasProvider.URI + "/yt/").length()) : "";
                if (isYtUrl) {
                    created.setOnSeekCompleteListener(p -> {
                        if (token != generation) return;
                        long lat = syncSeekStartMs > 0L ? (SystemClock.uptimeMillis() - syncSeekStartMs) : -1L;
                        String kind = syncSeekKind;
                        boolean wasPlaying = syncSeekWasPlaying;
                        seekInFlight = false; syncSeekStartMs = 0L; syncSeekKind = ""; syncSeekWasPlaying = false;
                        if (("SYNC".equals(kind) || "POST_START".equals(kind)) && wasPlaying && lat >= 0L && lat <= 1200L) {
                            estSeekLeadMs = (estSeekLeadMs * 2L + Math.max(0L, Math.min(1000L, lat))) / 3L;
                        }
                        if (firstFrame && needsPostStartSync) wake();
                    });
                }
                created.setOnPreparedListener(p -> {
                    if (token != generation) return;
                    if (isYtUrl && ytSyncEnabled) {
                        needsPostStartSync = true;
                        long spPos = currentSpotifyPosMs();
                        int dur = safeDuration(p);
                        if (spPos >= 0L) {
                            long target = YouTubeSyncMap.spotifyToFileMs(spPos, ytSkips, ytKept, ytDurMs);
                            if (dur > 0 && target > dur - 300L) target = Math.max(0L, dur - 300L);
                            if (target > 400L) {
                                seekInFlight = true;
                                long reqNow = SystemClock.uptimeMillis();
                                lastSeekAtMs = reqNow; syncSeekStartMs = reqNow;
                                syncSeekTargetMs = target; syncSeekKind = "PREP";
                                try { p.seekTo(target, MediaPlayer.SEEK_CLOSEST); }
                                catch (Throwable t) { seekInFlight = false; syncSeekStartMs = 0L; syncSeekKind = ""; }
                            }
                        }
                    }
                    p.start();
                });
                created.setOnVideoSizeChangedListener((p, w, h) -> main.post(() -> { if (token == generation) { videoW = w; videoH = h; placeLayer(); transform(); } }));
                created.setOnInfoListener((p, what, extra) -> {
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        if (token == generation && (!wantedPlaying || !presentationVisible || bouncerVisible || frozenInAod)) p.pause();
                        main.post(() -> {
                            if (token != generation || layer == null) return;
                            if (requestedGl == null) {
                                firstFrame = true; host(true, false); effects();
                                if (presentationVisible) fadeIn();
                            }
                            if (isYtUrl && ytSyncEnabled) wake();
                        });
                    }
                    return false;
                });
                created.setOnErrorListener((p, what, extra) -> { main.post(() -> { if (token == generation) {
                    if (requestedGl != null && glVideo == requestedGl) fallbackToTexture("Decoder failure");
                    else { failedUrl = url; retryAt = SystemClock.uptimeMillis() + 30000L; clear(); host(false, false); }
                } }); return true; });
                created.setDataSource(context, android.net.Uri.parse(url)); created.prepareAsync();
            } catch (Throwable t) { android.util.Log.w("MCCanvas", "Canvas video could not be prepared", t); dispose(); main.post(() -> { if (token == generation) {
                    if (requestedGl != null && glVideo == requestedGl) fallbackToTexture("Decoder failure");
                    else { failedUrl = url; retryAt = SystemClock.uptimeMillis() + 30000L; clear(); host(false, false); }
                } }); }
        });
    }
    private static void placeLayer() {
        if (layer == null) return;
        boolean isYt = desired.startsWith(CanvasProvider.URI + "/yt/");
        boolean isApple = desired.startsWith(CanvasProvider.URI + "/apple/");
        boolean fullScreen = (isYt && ytScale == 2) || (!isYt && !isApple && spotifyScale == 1);
        boolean fullWidth = isYt && ytScale == 0;
        int[] effectiveBand = fullScreen ? null : band;
        layer.setMode(bandMode);
        layer.place(effectiveBand, videoH > videoW, fullWidth, videoW, videoH);
        if (effectiveBand != null && bandMode != BandLayer.MODE_OFF) grabBehind();
    }
    /** Which video the blur behind the band was taken from, plus dark-frame retry state. */
    private static long behindOf = -1L;
    private static long behindRetryGen = -1L;
    private static int behindRetries;
    private static long behindRetryAt;
    /** Once a video, from its first frame, retrying up to 3x (every 1.5s) if the opening frame is dark. */
    private static void grabBehind() {
        if (layer == null || !layer.isBandActive() || !firstFrame
                || texture == null || !texture.isAvailable()) return;
        long now = SystemClock.uptimeMillis();
        if (behindRetryGen != generation) {
            behindRetryGen = generation;
            behindRetries = 0;
            behindRetryAt = 0L;
        }
        if (behindOf == generation && (behindRetries == 0 || now < behindRetryAt)) return;
        try {
            Bitmap small = texture.getBitmap(Bitmap.createBitmap(54, 120, Bitmap.Config.ARGB_8888));
            behindOf = generation;
            boolean dark = layer.behind(small);
            if (dark && behindRetries < 3) {
                behindRetries++;
                behindRetryAt = now + 1500L;
            } else {
                behindRetries = 0;
                behindRetryAt = 0L;
            }
        } catch (IllegalStateException ignored) { }
    }
    private static void transform() {
        if (glVideo != null) { glVideo.setVideoSize(videoW, videoH); return; }
        if (texture == null || videoW <= 0 || videoH <= 0 || texture.getWidth() <= 0 || texture.getHeight() <= 0) return;
        float w = texture.getWidth(), h = texture.getHeight();
        float scale = Math.max(w / videoW, h / videoH);
        Matrix matrix = new Matrix(); matrix.setScale(videoW * scale / w, videoH * scale / h, w / 2f, h / 2f);
        texture.setTransform(matrix);
    }
    private static final long FADE_IN_MS = 500L;
    /** How long the last frame waits for the next track's Canvas to load before giving way. */
    // Most Canvases land well inside this (canvas-download-times.txt, 2026-11-30); longer looked stuck.
    private static final long CANVAS_WAIT_MS = 800L;
    private static volatile String waitingTrack = "";
    private static long waitingSince;
    /**
     * The next track's Canvas is not loaded yet. Cut away, the host went back to the artwork scene
     * and the wallpaper's cover change flashed through, only for the Canvas to land a moment later.
     * So the last frame holds, paused, and the next Canvas crossfades in over it; a track that
     * has none gives way after CANVAS_WAIT_MS. Main thread.
     */
    private static boolean holdForCanvas(String track, boolean temporary) {
        if (temporary || track.isEmpty() || track.equals(currentTrack) || layer == null || !firstFrame
                || layer == fadingLayer || !presentationVisible || frozenInAod) return false;
        long now = SystemClock.uptimeMillis();
        if (!track.equals(waitingTrack)) {
            waitingTrack = track; waitingSince = now;
            worker.post(() -> {
                try { if (player != null && player.isPlaying()) player.pause(); }
                catch (IllegalStateException ignored) { }
            });
            worker.postDelayed(CanvasBackground::wake, CANVAS_WAIT_MS + 50L);
        }
        if (now - waitingSince < CANVAS_WAIT_MS) return true;
        waitingTrack = "";
        return false;
    }
    /**
     * Brings the video in over the frosted artwork the wallpaper already shows, slower than the
     * 200ms it had, so the light cover turns into the dark video instead of flashing to it. Not
     * out of focus as well: the GL blur at that radius drew blotches (2026-10-25).
     */
    private static void fadeIn() {
        if (layer == null) return;
        layer.animate().alpha(1f).setDuration(FADE_IN_MS).start();
        if (glVideo == null) return;
        if (thawPending) glVideo.setAlpha(1f);
        else glVideo.animate().alpha(1f).setDuration(FADE_IN_MS).start();
    }
    private static void effects() {
        if (videoView() == null || dim == null) return;
        // In the band it is the cover: not dimmed, like any other.
        float nextDim = (layer != null && layer.isBandActive()) ? 0f : ((large || bouncerVisible || frozenInAod) ? Math.max(normalDim, coverDim) : normalDim) / 100f;
        float nextBlur = (large || bouncerVisible || frozenInAod) ? Math.max(bouncerVisible || frozenInAod ? 18 : 0, blur) * context.getResources().getDisplayMetrics().density : 0f;
        if (Float.isNaN(targetDim)) {
            shownDim = normalDim / 100f; shownBlur = 0f;
            drawEffects();
        }
        if (nextDim == targetDim && nextBlur == targetBlur) return;
        if (effectAnimator != null) effectAnimator.cancel();
        targetDim = nextDim; targetBlur = nextBlur;
        final float fromDim = shownDim, fromBlur = shownBlur;
        if (fromDim == nextDim && fromBlur == nextBlur) { drawEffects(); return; }
        effectAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f);
        effectAnimator.setDuration(320L);
        effectAnimator.setInterpolator(new android.view.animation.PathInterpolator(0.2f, 0f, 0.2f, 1f));
        effectAnimator.addUpdateListener(value -> {
            float progress = (float) value.getAnimatedValue();
            shownDim = fromDim + (nextDim - fromDim) * progress;
            shownBlur = fromBlur + (nextBlur - fromBlur) * progress;
            drawEffects();
        });
        effectAnimator.start();
    }
    private static void drawEffects() {
        if (videoView() == null || dim == null) return;
        dim.setAlpha(shownDim);
        RenderEffect effect = shownBlur < 0.5f ? null
                : RenderEffect.createBlurEffect(shownBlur, shownBlur, Shader.TileMode.CLAMP);
        if (glVideo != null) glVideo.setBlur(shownBlur);
        else texture.setRenderEffect(effect);
        if (frozenImage != null) frozenImage.setRenderEffect(effect);
        if (frozenDim != null) frozenDim.setAlpha(shownDim);
    }
    /** The setting for the current track's provider: show the video as HMC-E's big cover art, not behind it. */
    private static boolean asCover() {
        return hostVideos() && (hostFullCover || (desired.startsWith(CanvasProvider.URI + "/yt/") ? ytAsCover
                : (desired.startsWith(CanvasProvider.URI + "/apple/") ? appleAsCover : spotifyAsCover)));
    }
    private static void host(boolean ready, boolean temporary) { host(ready, temporary, false); }
    /** visibilityOnly: only asks whether to show, without telling the host anything new. */
    private static void host(boolean ready, boolean temporary, boolean visibilityOnly) {
        if (querying || context == null) return;
        querying = true;
        final long request = ++hostRequest, sceneGeneration = generation;
        Intent intent = new Intent("com.os4.musiccover.PROBE").setPackage("com.android.systemui")
            .putExtra("frozenInAod", frozenInAod).putExtra("showInPill", showInPill).putExtra("backdropAllowed", backdropAllowed).putExtra("artworkFallback", artworkFallback).putExtra("asCover", asCover()).putExtra("video", desired).putExtra("op", "canvasframe").putExtra("ready", ready).putExtra("temporary", temporary).putExtra("track", currentTrack)
            .putExtra("visibilityOnly", visibilityOnly);
        BroadcastOptions options = BroadcastOptions.makeBasic(); options.setShareIdentityEnabled(true);
        context.sendOrderedBroadcast(intent, null, options.toBundle(), new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (request != hostRequest) return;
                querying = false;
                // A reply for a retired surface must not hide or pause the current Canvas.
                if (sceneGeneration != generation) { host(firstFrame, false, visibilityOnly && !firstFrame); return; }
                Bundle result = getResultExtras(false);
                if (result != null && result.getBoolean("canvasBlocked")) {
                    presentationVisible = false;
                    clear();
                    return;
                }
                large = result != null && result.getBoolean("canvasLarge");
                if (result != null) {
                    hostFullCover = result.getBoolean("canvasFullCover");
                    // Kept while hidden, so it does not jump to the whole screen under lyrics.
                    int[] placed = result.getIntArray("canvasBand");
                    if (!hostFullCover) band = null;
                    else if (placed != null) band = placed;
                    if (band != null && glVideo != null) { clear(); return; }
                    placeLayer();
                }
                bouncerVisible = result != null && result.getBoolean("canvasBouncer");
                presentationVisible = result == null || result.getBoolean("canvasVisible", true);
                if (layer != null) layer.setVisibility(presentationVisible && !onHome
                        && (!frozenInAod || frozenLayer == null && band == null) ? View.VISIBLE : View.INVISIBLE);
                if (frozenLayer != null) frozenLayer.setVisibility(presentationVisible && !onHome ? View.VISIBLE : View.INVISIBLE);
                // Faded in only once the host says to show it: fading in on the first frame and
                // hiding at this answer flashed the video on every wake with the player in the pill.
                if (presentationVisible && firstFrame && layer != null && layer != fadingLayer && layer.getAlpha() < 1f) fadeIn();
                syncClockGlass();
                if (layer != null) layer.setPaused(!wantedPlaying || !presentationVisible || bouncerVisible || frozenInAod);
                worker.post(() -> {
                    try {
                        if (player == null || !firstFrame) return;
                        if (wantedPlaying && presentationVisible && !bouncerVisible && !frozenInAod && waitingTrack.isEmpty() && !player.isPlaying()) player.start();
                        else if ((!wantedPlaying || !presentationVisible || bouncerVisible || frozenInAod) && player.isPlaying()) player.pause();
                    } catch (IllegalStateException ignored) { }
                });
                effects();
            }
        }, main, 0, null, null);
        main.postDelayed(() -> {
            if (request == hostRequest && querying) {
                ++hostRequest;
                querying = false;
            }
        }, 1500L);
    }
    private static void recordRenderState() {
        String state = currentTrack + " renderer=" + renderer + " ready=" + firstFrame
                + " visible=" + presentationVisible + " large=" + large
                + " frozen=" + frozenInAod + " playing=" + wantedPlaying
                + " layer=" + (layer == null ? "none" : layer.getVisibility() + "/" + layer.getAlpha()
                    + "/shown=" + layer.isShown())
                + " surface=" + (surface != null && surface.isValid());
        if (state.equals(lastRenderState)) return;
        lastRenderState = state;
        worker.post(() -> {
            java.io.File file = new java.io.File(context.getCacheDir(), "hypercanvas-render-state.txt");
            try (java.io.FileWriter out = new java.io.FileWriter(file, file.length() < 16384)) {
                out.write(System.currentTimeMillis() + " " + state + "\n");
            } catch (java.io.IOException ignored) { }
        });
    }
    /**
     * Keeps the frame on screen before the Canvas is torn down at an unlock, so the next lock
     * screen shows it while the video loads again instead of black. Waits at most 300ms.
     */
    private static void captureThen(Runnable done) {
        if (!firstFrame || !presentationVisible || layer == null || currentTrack.isEmpty()) {
            done.run();
            return;
        }
        final String track = currentTrack;
        final boolean[] ran = {false};
        final Runnable once = () -> { if (!ran[0]) { ran[0] = true; done.run(); } };
        java.util.function.Consumer<Bitmap> keep = bitmap -> {
            if (bitmap != null) {
                if (handoffFrame != null) handoffFrame.recycle();
                handoffFrame = bitmap;
                handoffTrack = track;
            }
            once.run();
        };
        if (glVideo != null) {
            glVideo.snapshot(keep);
            main.postDelayed(once, 300L);
        } else if (texture != null && texture.isAvailable()) {
            keep.accept(textureFrame());
        } else once.run();
    }
    private static Bitmap textureFrame() {
        if (texture == null || !texture.isAvailable() || texture.getWidth() <= 0 || texture.getHeight() <= 0) return null;
        // getBitmap omits TextureView's display transform. Preserve the decoder aspect
        // here and let CENTER_CROP reproduce the live video's crop on the frozen layer.
        int sourceWidth = videoW > 0 ? videoW : texture.getWidth();
        int sourceHeight = videoH > 0 ? videoH : texture.getHeight();
        float scale = Math.min(1f, 1024f / Math.max(sourceWidth, sourceHeight));
        int width = Math.max(1, Math.round(sourceWidth * scale));
        int height = Math.max(1, Math.round(sourceHeight * scale));
        try { return texture.getBitmap(width, height); }
        catch (IllegalStateException e) { return null; }
    }
    /** Puts the held frame into a new layer for the same Canvas; the first frame takes it away. */
    private static void showHandoff() {
        Bitmap bitmap = handoffFrame;
        if (bitmap == null || layer == null) return;
        handoffFrame = null;
        if (!handoffTrack.equals(currentTrack)) { bitmap.recycle(); return; }
        dropFrozenFrame();
        frozenBitmap = bitmap;
        frozenImage = new android.widget.ImageView(layer.getContext());
        frozenImage.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        frozenImage.setImageBitmap(bitmap);
        layer.addView(frozenImage, 1, new FrameLayout.LayoutParams(-1, -1));
        thawPending = true;
        if (presentationVisible) layer.setAlpha(1f);
        drawEffects();
        syncClockGlass();
    }
    private static void freezeForAod() {
        if (frozenInAod || videoView() == null || layer == null) return;
        frozenInAod = true;
        thawPending = false;
        syncClockGlass();
        long capture = ++freezeGeneration;
        worker.post(() -> {
            try { if (player != null && player.isPlaying()) player.pause(); }
            catch (IllegalStateException ignored) { }
        });
        // The band has no AOD picture of its own: HMC-E's still cover is underneath.
        if (band != null) { layer.setVisibility(View.INVISIBLE); return; }
        if (effectAnimator != null) { effectAnimator.cancel(); effectAnimator = null; }
        targetBlur = shownBlur = Math.max(18, blur) * context.getResources().getDisplayMetrics().density;
        targetDim = shownDim = Math.max(normalDim, coverDim) / 100f;
        drawEffects();
        if (glVideo != null) {
            glVideo.snapshot(bitmap -> installFrozenFrame(bitmap, capture));
        } else {
            installFrozenFrame(textureFrame(), capture);
        }
    }
    private static void installFrozenFrame(Bitmap bitmap, long capture) {
        if (!frozenInAod || capture != freezeGeneration || layer == null) {
            if (bitmap != null) bitmap.recycle();
            return;
        }
        // Taken after the keyguard has gone (frozen at the unlock), TextureView hands back a blank
        // frame, and the AOD showed the wallpaper blur through it. Opaque video has no clear pixel.
        if (bitmap != null && bitmap.getConfig() != Bitmap.Config.HARDWARE
                && Color.alpha(bitmap.getPixel(bitmap.getWidth() / 2, bitmap.getHeight() / 2)) == 0
                && Color.alpha(bitmap.getPixel(bitmap.getWidth() / 4, bitmap.getHeight() / 4)) == 0) { bitmap.recycle(); bitmap = null; }
        if (bitmap == null) return; // Retain the paused surface if a capture is unavailable.
        dropFrozenFrame();
        frozenBitmap = bitmap;
        frozenImage = new android.widget.ImageView(layer.getContext());
        frozenImage.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        frozenImage.setImageBitmap(bitmap);
        View root = keyguardAbove != null ? (View) layer.getParent() : layer.getRootView();
        if (root instanceof ViewGroup && (keyguardAbove != null || root != layer.getParent())) {
            // The snapshot stays outside the keyguard's AOD scale and clipping.
            frozenLayer = new FrameLayout(layer.getContext());
            frozenLayer.setTag("HMCSpotifyCanvasAod");
            frozenLayer.setClickable(false);
            frozenLayer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            frozenDim = new View(layer.getContext()); frozenDim.setBackgroundColor(Color.BLACK);
            frozenLayer.addView(frozenImage, new FrameLayout.LayoutParams(-1, -1));
            frozenLayer.addView(frozenDim, new FrameLayout.LayoutParams(-1, -1));
            ViewGroup parent = (ViewGroup) root;
            int index = keyguardAbove != null ? parent.indexOfChild(keyguardAbove) : 0;
            parent.addView(frozenLayer, index, new ViewGroup.LayoutParams(-1, -1));
            frozenLayer.setVisibility(presentationVisible && !onHome ? View.VISIBLE : View.INVISIBLE);
            layer.setVisibility(View.INVISIBLE);
        } else {
            layer.addView(frozenImage, 1, new FrameLayout.LayoutParams(-1, -1));
            videoView().setVisibility(View.INVISIBLE);
        }
        drawEffects();
        syncClockGlass();
    }
    /**
     * Unlocked and awake, the frame held for the AOD sat in the shade's window: pulling down the
     * notifications or control centre over the home screen showed it, and the glass took it in.
     */
    private static volatile boolean onHome;
    private static void showFrozen() {
        int visibility = presentationVisible && !onHome ? View.VISIBLE : View.INVISIBLE;
        if (frozenLayer != null) frozenLayer.setVisibility(visibility);
        else if (layer != null && frozenInAod) layer.setVisibility(visibility);
        syncClockGlass();
    }
    private static void restoreFromAod() {
        if (!frozenInAod) return;
        frozenInAod = false;
        ++freezeGeneration;
        thawPending = frozenImage != null;
        if (videoView() != null) videoView().setVisibility(View.VISIBLE);
        if (layer != null) layer.setVisibility(presentationVisible ? View.VISIBLE : View.INVISIBLE);
        if (glVideo != null) glVideo.requestPresentation();
        else finishThaw(); // TextureView retains its last buffer on the compatible path.
    }
    private static final long THAW_FADE_MS = 400L;
    /** The held frame fades into the playing video: the next Canvas, or the same one after an unlock or the AOD. */
    private static void finishThaw() {
        if (!thawPending || frozenInAod) return;
        thawPending = false;
        final View held = frozenLayer != null ? frozenLayer : frozenImage;
        if (held == null || !held.isAttachedToWindow() || !presentationVisible) { dropFrozenFrame(); return; }
        final long freeze = freezeGeneration;
        held.animate().alpha(0f).setDuration(THAW_FADE_MS)
                .setInterpolator(new android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f))
                .withEndAction(() -> {
                    // A new freeze or handoff since has its own frame; leave that one alone.
                    if (freeze == freezeGeneration && (held == frozenLayer || held == frozenImage) && !thawPending)
                        dropFrozenFrame();
                }).start();
    }
    private static void dropFrozenFrame() {
        if (frozenImage != null) {
            frozenImage.setImageDrawable(null);
            if (frozenImage.getParent() instanceof ViewGroup)
                ((ViewGroup) frozenImage.getParent()).removeView(frozenImage);
        }
        frozenImage = null;
        if (frozenLayer != null && frozenLayer.getParent() instanceof ViewGroup)
            ((ViewGroup) frozenLayer.getParent()).removeView(frozenLayer);
        frozenLayer = null; frozenDim = null;
        if (frozenBitmap != null) { frozenBitmap.recycle(); frozenBitmap = null; }
    }
    /**
     * The next track has no Canvas. Cut away, the video left the wallpaper's own change exposed:
     * the outgoing track's frosted artwork, light enough to read as a flash, for the 0.6-0.7s
     * the next one takes to land. So the video plays on over that, then fades.
     * shortcut: fixed times measured on a Xiaomi 17 Pro, not the wallpaper's own signal; take
     * that from the host if another phone lands slower.
     */
    private static void fadeOutThenClear() {
        final FrameLayout old = layer;
        if (old == null || !firstFrame || !presentationVisible || old.getVisibility() != View.VISIBLE) {
            clear();
            return;
        }
        if (fadingLayer == old) return;
        fadingLayer = old;
        // Keyed to the layer alone: playIfReady() moves `generation` on a mere surface rebuild,
        // and a fade that bailed on that left fadingLayer set - every later track kept the video.
        main.postDelayed(() -> {
            if (layer != old) return;
            // The GL surface ignores its parent's alpha, so it fades on its own.
            if (glVideo != null) glVideo.animate().alpha(0f).setDuration(FADE_OUT_MS).start();
            old.animate().alpha(0f).setDuration(FADE_OUT_MS).start();
        }, FADE_HOLD_MS);
        // On a timer of its own, not the animation's end: another animate() on the layer cancels
        // that end action, and the video then stayed on every track after.
        main.postDelayed(() -> { if (layer == old) clear(); }, FADE_HOLD_MS + FADE_OUT_MS);
    }
    private static void clear() {
        fadingLayer = null;
        waitingTrack = "";
        ++freezeGeneration;
        frozenInAod = thawPending = false;
        dropFrozenFrame();
        if (effectAnimator != null) { effectAnimator.cancel(); effectAnimator = null; }
        targetBlur = targetDim = Float.NaN; shownBlur = shownDim = 0f;
        final FrameLayout oldLayer = layer;
        final CanvasGlVideoView oldGl = glVideo;
        ++generation; firstFrame = false; desired = "";
        layer = null; keyguardAbove = null; texture = null; glVideo = null; dim = null; videoW = videoH = 0;
        syncClockGlass();
        // Stop the decoder before releasing its output surface or detaching the GL view.
        worker.post(() -> {
            dispose();
            main.post(() -> {
                if (oldGl != null) oldGl.close();
                if (oldLayer != null) {
                    oldLayer.animate().cancel();
                    if (oldLayer.getParent() instanceof ViewGroup)
                        ((ViewGroup) oldLayer.getParent()).removeView(oldLayer);
                }
            });
        });
    }
    private static void release() { generation++; if (worker != null) worker.post(CanvasBackground::dispose); }
    private static void dispose() {
        if (player != null) { try { player.release(); } catch (Throwable ignored) { } player = null; }
        if (surface != null && surfaceOwned) surface.release();
        surface = null; surfaceOwned = false;
    }
}
