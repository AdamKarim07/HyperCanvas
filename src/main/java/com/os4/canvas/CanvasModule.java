// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.app.Application;
import android.content.Context;
import android.os.*;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import io.github.libxposed.api.XposedModule;

/** Player extraction (Spotify & Mochy Music) and SystemUI rendering are isolated from the host module's hooks. */
public final class CanvasModule extends XposedModule {
    private Context context;
    private volatile boolean suspended;
    private String processPackage;
    private int metadataSamples, bridgeRetries;
    private String playingTrack = "", previousTrack = "";
    private volatile String playingTitle = "", playingArtist = "", playingAlbum = "";
    private volatile long playingDurationMs = 0L, playingChangedAt = 0L;
    private final LinkedHashMap<String, String> candidates = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> mochyByMeta = new LinkedHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "MCCanvasBridge"));
    private final LinkedHashMap<String, String> sent = new LinkedHashMap<>();
    private final CopyOnWriteArrayList<Object> canvasBridges = new CopyOnWriteArrayList<>();
    private final Set<Class<?>> hookedBridgeClasses = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicLong bridgeCallSeq = new AtomicLong(900000L);
    private final Set<String> activeBridgeLookups = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private long mochyCacheStamp = -1L, mochyCacheLen = -1L;
    private final Map<String, String> mochyDiskExact = new HashMap<>();
    private final Map<String, String> mochyDiskTitle = new HashMap<>();

    @Override public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if (!pkg.equals("com.spotify.music") && !pkg.equals("com.mochy.mochymusic") && !pkg.equals("com.android.systemui")) return;
        String proc = Application.getProcessName();
        if (pkg.equals("com.mochy.mochymusic") && proc != null && !proc.equals(pkg)) return;
        processPackage = pkg;
        loaded = this;
        trace("Loaded into " + pkg);
        try {
            Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            hook(attach).intercept(chain -> {
                Object result = chain.proceed();
                initialize((Application) chain.getThisObject(), pkg);
                return result;
            });
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Class<?> at = Class.forName("android.app.ActivityThread");
                    Application app = (Application) at.getMethod("currentApplication").invoke(null);
                    if (app != null) initialize(app, pkg);
                } catch (Throwable t) { log(Log.WARN, "MCCanvas", "Application lookup failed", t); }
            });
            if (pkg.equals("com.spotify.music")) spotify(param.getDefaultClassLoader());
            else if (pkg.equals("com.mochy.mochymusic")) mochy(param.getDefaultClassLoader());
            else {
                Class<?> clock = Class.forName("com.android.keyguard.clock.KeyguardClockContainer", false, param.getDefaultClassLoader());
                for (Constructor<?> ctor : clock.getDeclaredConstructors()) hook(ctor).intercept(chain -> {
                    Object result = chain.proceed();
                    Object view = chain.getThisObject();
                    if (view instanceof android.view.View) CanvasBackground.track((android.view.View) view);
                    return result;
                });
                try {
                    Method pass = Class.forName("com.miui.clock.utils.MiuiBlurUtils", false, param.getDefaultClassLoader())
                            .getDeclaredMethod("setPassWindowBlurEnabled", android.view.View.class, boolean.class);
                    hook(pass).intercept(chain -> {
                        Object result = chain.proceed();
                        ClockGlass.clockContainer((android.view.View) chain.getArg(0), (Boolean) chain.getArg(1));
                        return result;
                    });
                    hook(android.view.View.class.getMethod("setPassWindowBlurEnabled", boolean.class)).intercept(chain -> {
                        Object result = chain.proceed();
                        ClockGlass.dressed((android.view.View) chain.getThisObject(), (Boolean) chain.getArg(0));
                        return result;
                    });
                    hook(android.view.View.class.getMethod("disableMiBackgroundContainBelow", boolean.class)).intercept(chain -> {
                        Object[] args = chain.getArgs().toArray();
                        args[0] = ClockGlass.filterBelow((android.view.View) chain.getThisObject(), (Boolean) args[0]);
                        return chain.proceed(args);
                    });
                } catch (Throwable t) { trace("Clock glass hook unavailable: " + t); }
                try {
                    Class<?> aod = Class.forName("com.android.systemui.statusbar.notification.fullaod.NotifiFullAodController",
                            false, param.getDefaultClassLoader());
                    Field listeners = aod.getDeclaredField("mListeners");
                    listeners.setAccessible(true);
                    Class<?> transition = Class.forName(aod.getName() + "$FullAodTransitionListener", false, param.getDefaultClassLoader());
                    Field owner = null;
                    for (Field f : transition.getDeclaredFields()) if (f.getType() == aod) { owner = f; break; }
                    if (owner == null) throw new NoSuchFieldException("FullAodTransitionListener.this$0");
                    owner.setAccessible(true);
                    final Field outer = owner;
                    for (Method m : transition.getDeclaredMethods()) {
                        if (!m.getName().equals("onUpdate") && !m.getName().equals("onComplete")) continue;
                        hook(m).intercept(chain -> {
                            if (!ClockGlass.active()) return chain.proceed();
                            Object controller = outer.get(chain.getThisObject());
                            Object kept = listeners.get(controller);
                            listeners.set(controller, new java.util.ArrayList<>());
                            try { return chain.proceed(); }
                            finally { listeners.set(controller, kept); }
                        });
                    }
                } catch (Throwable t) { trace("AOD glass hook unavailable: " + t); }
            }
        } catch (Throwable t) { trace("Extension hooks unavailable: " + t); }
    }
    private synchronized void initialize(Application app, String pkg) {
        if (context != null) return;
        context = app;
        trace("Application attached in " + pkg);
        long setupGeneration = 0L;
        try {
            Bundle config = context.getContentResolver().call(CanvasProvider.URI, "query", null, null);
            setupGeneration = config == null ? 0L : config.getLong("setupGeneration");
            suspended = config != null && config.getBoolean("hostBlocked");
        } catch (RuntimeException ignored) { }
        requestBridge();
        final long activationGeneration = setupGeneration;
        worker.schedule(() -> {
            try {
                Bundle data = new Bundle();
                data.putLong("setupGeneration", activationGeneration);
                data.putLong("loadedVersion", BuildConfig.VERSION_CODE);
                Bundle response = context.getContentResolver().call(CanvasProvider.URI, "heartbeat", null, data);
                trace("Heartbeat: " + (response == null ? "null" : "received"));
            }
            catch (Throwable t) { trace("Bridge is unavailable: " + t); }
        }, 500, TimeUnit.MILLISECONDS);
        if (suspended) {
            trace("Suspended by host background policy");
            return;
        }
        if (pkg.equals("com.android.systemui")) new Handler(Looper.getMainLooper()).post(() -> CanvasBackground.start(context));
    }
    private void requestBridge() {
        if (context == null) return;
        android.content.Intent intent = new android.content.Intent("com.os4.canvas.REQUEST_BRIDGE")
                .setComponent(new android.content.ComponentName("com.yzc26623.HyperCanvas", "com.os4.canvas.BridgeReceiver"));
        android.app.BroadcastOptions options = android.app.BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        context.sendBroadcast(intent, null, options.toBundle());
    }
    static volatile CanvasModule loaded;
    static void note(String message) { CanvasModule m = loaded; if (m != null) m.trace(message); }
    private synchronized void trace(String message) {
        log(Log.INFO, "MCCanvas", message);
        try {
            File file = new File(context == null
                    ? new File("/data/data/" + processPackage + "/cache")
                    : context.getCacheDir(), "hypercanvas-diagnostic.txt");
            try (java.io.FileWriter writer = new java.io.FileWriter(file, file.length() < 16384)) {
                writer.write(System.currentTimeMillis() + " " + message + "\n");
            }
        } catch (Exception ignored) { }
    }

    private void mochy(ClassLoader loader) throws Exception {
        hook(android.media.session.MediaSession.class.getDeclaredMethod("setMetadata", android.media.MediaMetadata.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (suspended) return result;
            android.media.MediaMetadata metadata = (android.media.MediaMetadata) chain.getArg(0);
            String track = CanvasPolicy.mochyTrack(metadata);
            if (!track.isEmpty()) {
                String rawTitle = metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                String rawArtist = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                String rawAlbum = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM);
                long durationMs = metadata.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION);
                worker.execute(() -> onMochyTrack(loader, track, rawTitle, rawArtist, rawAlbum, durationMs));
            }
            return result;
        });

        try {
            Class<?> artworkClass = Class.forName("com.mochyy.mochymusic.module.catalog.CanvasArtwork", false, loader);
            for (Constructor<?> ctor : artworkClass.getDeclaredConstructors()) {
                hook(ctor).intercept(chain -> {
                    Object result = chain.proceed();
                    if (suspended) return result;
                    Object self = chain.getThisObject();
                    if (self != null) {
                        String url = readStringProp(self, "getPreferredAnimationUrl", null);
                        if (url == null || url.isEmpty()) url = readStringProp(self, "getAnimated", "animated");
                        if (url == null || url.isEmpty()) url = readStringProp(self, "getVideoUrl", "videoUrl");
                        if (url != null && CanvasPolicy.video(url)) {
                            String name = readStringProp(self, "getName", "name");
                            String artist = readStringProp(self, "getArtist", "artist");
                            final String fUrl = url, fName = name, fArtist = artist;
                            worker.execute(() -> onMochyArtwork(fName, fArtist, fUrl));
                        }
                    }
                    return result;
                });
            }
            trace("Mochy CanvasArtwork hook installed");
        } catch (Throwable t) {
            trace("Mochy CanvasArtwork hook unavailable: " + t.getClass().getSimpleName());
        }

        try {
            Method findClass = dalvik.system.BaseDexClassLoader.class.getDeclaredMethod("findClass", String.class);
            hook(findClass).intercept(chain -> {
                Object res = chain.proceed();
                Object name = chain.getArg(0);
                if ("com.mochyy.mochymusic.module.bridge.ModuleSide".equals(name) && res instanceof Class<?>) {
                    hookModuleBridgeClass((Class<?>) res);
                }
                return res;
            });
            trace("Mochy ModuleSide watcher installed");
        } catch (Throwable t) {
            trace("Mochy ModuleSide watcher unavailable: " + t.getClass().getSimpleName());
        }
        trace("Mochy Canvas hook installed");
    }

    private void hookModuleBridgeClass(Class<?> bridgeClass) {
        if (!hookedBridgeClasses.add(bridgeClass)) return;
        try {
            Method open = bridgeClass.getDeclaredMethod("open", String.class);
            hook(open).intercept(chain -> {
                Object res = chain.proceed();
                if (res instanceof String && ((String) res).contains("\"isCanvas\":true")) {
                    Object inst = chain.getThisObject();
                    if (inst != null && !canvasBridges.contains(inst)) {
                        canvasBridges.add(inst);
                        trace("Captured Mochy Canvas ModuleBridge");
                    }
                }
                return res;
            });
        } catch (Throwable t) {
            trace("ModuleBridge open hook failed: " + t.getClass().getSimpleName());
        }
    }

    private void onMochyTrack(ClassLoader loader, String track, String rawTitle, String rawArtist, String rawAlbum, long durationMs) {
        if (!track.equals(playingTrack)) {
            previousTrack = playingTrack;
            playingTrack = track;
            sent.clear();
            playingChangedAt = SystemClock.uptimeMillis();
        }
        playingTitle = rawTitle == null ? "" : rawTitle;
        playingArtist = rawArtist == null ? "" : rawArtist;
        playingAlbum = rawAlbum == null ? "" : rawAlbum;
        playingDurationMs = durationMs;
        if (context == null) return;
        try {
            Bundle neighbors = new Bundle();
            neighbors.putString("previous", previousTrack);
            context.getContentResolver().call(CanvasProvider.URI, "window", track, neighbors);
        } catch (Throwable t) { trace("Playback window unavailable: " + t); }

        String url = candidates.get(track);
        if (url == null) url = matchMochyMemory(playingTitle, playingArtist);
        if (url == null) url = lookupMochyDiskCache(playingTitle, playingArtist);
        if (url != null) {
            publish(track, url);
            return;
        }
        queryMochyBridges(loader, track, playingTitle, playingArtist, playingAlbum, durationMs);
        worker.schedule(() -> retryMochyDiskCache(track, playingTitle, playingArtist), 1500, TimeUnit.MILLISECONDS);
        worker.schedule(() -> retryMochyDiskCache(track, playingTitle, playingArtist), 3500, TimeUnit.MILLISECONDS);
    }

    private void retryMochyDiskCache(String track, String title, String artist) {
        if (suspended || !track.equals(playingTrack) || sent.containsKey(track)) return;
        String url = candidates.get(track);
        if (url == null) url = matchMochyMemory(title, artist);
        if (url == null) url = lookupMochyDiskCache(title, artist);
        if (url != null) publish(track, url);
    }

    private void onMochyArtwork(String name, String artist, String url) {
        String nt = CanvasPolicy.normalizeTitle(name);
        String na = CanvasPolicy.normalizeArtist(artist);
        if (!nt.isEmpty()) {
            if (!na.isEmpty()) {
                mochyByMeta.put(nt + "|" + na, url);
                while (mochyByMeta.size() > 128) mochyByMeta.remove(mochyByMeta.keySet().iterator().next());
            }
            if (matchesPlaying(nt, na) && !playingTrack.isEmpty()) {
                if (metadataSamples++ < 12) trace("Mochy CanvasArtwork matched " + playingTitle);
                publish(playingTrack, url);
            }
        } else if (!playingTrack.isEmpty() && !sent.containsKey(playingTrack)
                && SystemClock.uptimeMillis() - playingChangedAt < 8000L) {
            publish(playingTrack, url);
        }
    }

    private boolean matchesPlaying(String normName, String normArtist) {
        String pt = CanvasPolicy.normalizeTitle(playingTitle);
        String pa = CanvasPolicy.normalizeArtist(playingArtist);
        if (pt.isEmpty() || normName.isEmpty()) return false;
        boolean titleOk = pt.equals(normName)
                || (pt.length() >= 4 && normName.length() >= 4 && (pt.contains(normName) || normName.contains(pt)));
        if (!titleOk) return false;
        if (pa.isEmpty() || normArtist.isEmpty()) return true;
        return pa.equals(normArtist) || pa.contains(normArtist) || normArtist.contains(pa);
    }

    private String matchMochyMemory(String title, String artist) {
        String nt = CanvasPolicy.normalizeTitle(title);
        String na = CanvasPolicy.normalizeArtist(artist);
        if (nt.isEmpty()) return null;
        if (!na.isEmpty()) {
            String exact = mochyByMeta.get(nt + "|" + na);
            if (exact != null) return exact;
        }
        return null;
    }

    private String lookupMochyDiskCache(String title, String artist) {
        if (context == null) return null;
        String nt = CanvasPolicy.normalizeTitle(title);
        String na = CanvasPolicy.normalizeArtist(artist);
        if (nt.isEmpty()) return null;
        try {
            File file = new File(context.getCacheDir(), "canvas_lookups.json");
            if (!file.isFile()) return null;
            long lm = file.lastModified(), len = file.length();
            if (lm != mochyCacheStamp || len != mochyCacheLen) {
                String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                JSONObject root = new JSONObject(raw);
                mochyDiskExact.clear();
                mochyDiskTitle.clear();
                Map<String, Long> exactAt = new HashMap<>();
                Map<String, Long> titleAt = new HashMap<>();
                Iterator<String> it = root.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    JSONObject entry = root.optJSONObject(key);
                    if (entry == null) continue;
                    JSONObject art = entry.optJSONObject("artwork");
                    if (art == null) continue;
                    String url = art.optString("animated", "");
                    if (url.isEmpty()) url = art.optString("videoUrl", "");
                    if (!CanvasPolicy.video(url)) continue;
                    long at = entry.optLong("at", 0L);
                    String[] parts = key.split("\\|", -1);
                    if (parts.length >= 4) {
                        String kt = CanvasPolicy.normalizeTitle(parts[2]);
                        String ka = CanvasPolicy.normalizeArtist(parts[3]);
                        putIfNewer(mochyDiskExact, exactAt, kt + "|" + ka, url, at);
                        if (!kt.isEmpty()) putIfNewer(mochyDiskTitle, titleAt, kt, url, at);
                    }
                    String atTitle = CanvasPolicy.normalizeTitle(art.optString("name", ""));
                    String atArtist = CanvasPolicy.normalizeArtist(art.optString("artist", ""));
                    if (!atTitle.isEmpty()) {
                        if (!atArtist.isEmpty()) putIfNewer(mochyDiskExact, exactAt, atTitle + "|" + atArtist, url, at);
                        putIfNewer(mochyDiskTitle, titleAt, atTitle, url, at);
                    }
                }
                mochyCacheStamp = lm;
                mochyCacheLen = len;
            }
            if (!na.isEmpty()) {
                String exact = mochyDiskExact.get(nt + "|" + na);
                if (exact != null) return exact;
                for (Map.Entry<String, String> e : mochyDiskExact.entrySet()) {
                    String k = e.getKey();
                    int sep = k.indexOf('|');
                    if (sep <= 0) continue;
                    String kt = k.substring(0, sep), ka = k.substring(sep + 1);
                    if (kt.equals(nt) && (ka.contains(na) || na.contains(ka))) return e.getValue();
                }
            } else {
                return mochyDiskTitle.get(nt);
            }
        } catch (Throwable t) {
            trace("Mochy cache read failed: " + t.getClass().getSimpleName());
        }
        return null;
    }

    private static void putIfNewer(Map<String, String> urls, Map<String, Long> times, String key, String url, long at) {
        Long prev = times.get(key);
        if (prev == null || at >= prev) {
            times.put(key, at);
            urls.put(key, url);
        }
    }

    private void queryMochyBridges(ClassLoader loader, String track, String rawTitle, String rawArtist, String rawAlbum, long durationMs) {
        if (canvasBridges.isEmpty() || !activeBridgeLookups.add(track)) return;
        String cleanTitle = CanvasPolicy.normalizeTitle(rawTitle);
        String cleanArtist = CanvasPolicy.normalizeArtist(rawArtist);
        if (cleanTitle.length() < 2 || cleanArtist.length() < 2) {
            activeBridgeLookups.remove(track);
            return;
        }
        try {
            Class<?> replyIface = Class.forName("com.mochyy.mochymusic.module.bridge.shared.BridgeReply", false, loader);
            JSONObject trackObj = new JSONObject();
            trackObj.put("title", rawTitle);
            JSONArray artists = new JSONArray();
            artists.put(rawArtist);
            trackObj.put("artists", artists);
            if (rawAlbum != null && !rawAlbum.isEmpty()) trackObj.put("album", rawAlbum);
            if (durationMs > 0L) trackObj.put("durationMs", durationMs);
            JSONObject args = new JSONObject();
            args.put("track", trackObj);
            args.put("preferredOrder", new JSONArray(Arrays.asList("apple_music", "tidal", "spotify")));
            args.put("allowSpotify", true);
            args.put("storefront", "us");
            String argsJson = args.toString();

            for (Object bridge : canvasBridges) {
                Method start = bridge.getClass().getMethod("start", long.class, String.class, String.class, byte[].class, replyIface);
                Object proxy = Proxy.newProxyInstance(loader, new Class<?>[]{replyIface}, (p, method, mArgs) -> {
                    String mName = method.getName();
                    if ("done".equals(mName) && mArgs != null && mArgs.length == 1 && mArgs[0] instanceof String) {
                        String body = (String) mArgs[0];
                        worker.execute(() -> {
                            activeBridgeLookups.remove(track);
                            try {
                                JSONObject obj = new JSONObject(body);
                                String url = obj.optString("animated", "");
                                if (url.isEmpty()) url = obj.optString("videoUrl", "");
                                if (CanvasPolicy.video(url)) {
                                    trace("Mochy background Canvas resolved for " + rawTitle);
                                    publish(track, url);
                                }
                            } catch (Throwable ignored) { }
                        });
                    } else if ("failed".equals(mName)) {
                        activeBridgeLookups.remove(track);
                    }
                    return null;
                });
                start.invoke(bridge, bridgeCallSeq.incrementAndGet(), "canvasForTrack", argsJson, null, proxy);
            }
            worker.schedule(() -> activeBridgeLookups.remove(track), 15, TimeUnit.SECONDS);
        } catch (Throwable t) {
            activeBridgeLookups.remove(track);
            trace("Mochy background bridge call failed: " + t.getClass().getSimpleName());
        }
    }

    private static String readStringProp(Object obj, String getter, String fieldName) {
        if (getter != null) {
            try {
                Object val = obj.getClass().getMethod(getter).invoke(obj);
                if (val instanceof String) return (String) val;
            } catch (Throwable ignored) { }
        }
        if (fieldName != null) {
            try {
                Field f = obj.getClass().getDeclaredField(fieldName);
                f.setAccessible(true);
                Object val = f.get(obj);
                if (val instanceof String) return (String) val;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private void spotify(ClassLoader loader) throws Exception {
        hook(android.media.session.MediaSession.class.getDeclaredMethod("setMetadata", android.media.MediaMetadata.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (suspended) return result;
            android.media.MediaMetadata metadata = (android.media.MediaMetadata) chain.getArg(0);
            String track = metadata == null ? "" : CanvasPolicy.track(metadata.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID));
            if (!track.isEmpty()) worker.execute(() -> {
                if (!track.equals(playingTrack)) {
                    previousTrack = playingTrack; playingTrack = track; sent.clear();
                }
                if (context == null) return;
                try {
                    Bundle neighbors = new Bundle(); neighbors.putString("previous", previousTrack);
                    context.getContentResolver().call(CanvasProvider.URI, "window", track, neighbors);
                    for (String item : new String[]{playingTrack, previousTrack}) {
                        String url = candidates.get(item);
                        if (url != null) publish(item, url);
                    }
                } catch (Throwable t) { trace("Playback window unavailable: " + t); }
            });
            return result;
        });
        Class<?> trackModel = Class.forName("com.spotify.player.model.AutoValue_ContextTrack", false, loader);
        for (Constructor<?> constructor : trackModel.getDeclaredConstructors()) {
            if (constructor.getParameterCount() < 4) continue;
            hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                if (suspended) return result;
                Object rawTrack = chain.getArg(0), metadata = chain.getArg(2);
                if (rawTrack instanceof String && metadata instanceof java.util.Map) {
                    String track = CanvasPolicy.track((String) rawTrack);
                    Object rawUrl = ((java.util.Map<?, ?>) metadata).get("canvas.url");
                    if (!track.isEmpty() && rawUrl instanceof String && CanvasPolicy.video((String) rawUrl)) {
                        String url = (String) rawUrl;
                        if (context != null) worker.execute(() -> publish(track, url));
                        if (metadataSamples++ < 8) trace("Native track Canvas received for " + track);
                    }
                }
                return result;
            });
        }
        Class<?> canvas = Class.forName("com.spotify.extendedmetadata.extensions.canvasimpl.proto.EntityCanvazResponse$Canvaz", false, loader);
        Field entity = canvas.getDeclaredField("entityUri_"), type = canvas.getDeclaredField("type_");
        entity.setAccessible(true); type.setAccessible(true);
        hook(canvas.getDeclaredMethod("getUrl")).intercept(chain -> {
            Object result = chain.proceed();
            if (suspended) return result;
            try {
                Object owner = chain.getThisObject();
                String track = CanvasPolicy.track((String) entity.get(owner));
                int kind = type.getInt(owner);
                if (metadataSamples++ < 8) trace("Canvas getter: kind=" + kind + ", track=" + track
                        + ", validVideo=" + (result instanceof String && CanvasPolicy.video((String) result))
                        + ", context=" + (context != null));
                if (context != null && kind >= 1 && kind <= 3 && !track.isEmpty() && result instanceof String && CanvasPolicy.video((String) result)) {
                    String url = (String) result;
                    worker.execute(() -> publish(track, url));
                }
            } catch (Throwable t) { Log.w("MCCanvas", "Canvas metadata could not be read", t); }
            return result;
        });
        try {
            Class<?> model = Class.forName("p.p7c", false, loader);
            for (Constructor<?> constructor : model.getDeclaredConstructors()) {
                if (constructor.getParameterCount() != 12) continue;
                hook(constructor).intercept(chain -> {
                    Object result = chain.proceed();
                    if (suspended) return result;
                    Object rawTrack = chain.getArg(4), rawUrl = chain.getArg(1);
                    if (rawTrack instanceof String && rawUrl instanceof String) {
                        String track = CanvasPolicy.track((String) rawTrack), url = (String) rawUrl;
                        if (context != null && !track.isEmpty() && CanvasPolicy.video(url)) {
                            trace("Canvas model received for " + track);
                            worker.execute(() -> publish(track, url));
                        }
                    }
                    return result;
                });
            }
            Class<?> parser = Class.forName("p.b63", false, loader);
            deoptimize(parser.getDeclaredMethod("a", byte[].class));
        } catch (Throwable t) { trace("Spotify cached-model adapter unavailable: " + t.getClass().getSimpleName()); }
        trace("Spotify Canvas hook installed");
    }

    private void publish(String track, String url) {
        if (suspended) return;
        candidates.put(track, url);
        while (candidates.size() > 64) candidates.remove(candidates.keySet().iterator().next());
        if (!track.equals(playingTrack) && !track.equals(previousTrack)) return;
        try {
            Bundle config = context.getContentResolver().call(CanvasProvider.URI, "query", null, null);
            if (config == null || !config.getBoolean("enabled")) { sent.clear(); return; }
            if (url.equals(sent.get(track))) return;
            Bundle data = new Bundle(); data.putString("track", track); data.putString("url", url);
            context.getContentResolver().call(CanvasProvider.URI, "canvas", null, data);
            bridgeRetries = 0;
            sent.put(track, url);
            while (sent.size() > 64) sent.remove(sent.keySet().iterator().next());
            trace("Canvas matched to a track");
        } catch (Throwable t) {
            trace("Canvas bridge failed: " + t.getClass().getSimpleName());
            if (bridgeRetries++ < 3) {
                requestBridge();
                worker.schedule(() -> publish(track, url), 1000, TimeUnit.MILLISECONDS);
            }
        }
    }
}
