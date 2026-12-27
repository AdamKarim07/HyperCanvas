// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.app.Application;
import android.content.Context;
import android.os.*;
import android.util.Log;
import java.io.File;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import io.github.libxposed.api.XposedModule;

/** Player extraction (Spotify auth/Canvas + Mochy Music metadata & leak blocker) and SystemUI rendering. */
public final class CanvasModule extends XposedModule {
    private static final long MOCHY_FETCH_DELAY_MS = 4000L;

    private Context context;
    private volatile boolean suspended;
    private String processPackage;
    private int metadataSamples, bridgeRetries, strippedSamples;
    private static volatile Method mapCopyFactory;
    private static volatile boolean mapCopySearched;
    private volatile String playingTrack = "", previousTrack = "";
    private final LinkedHashMap<String, String> candidates = new LinkedHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "MCCanvasBridge"));
    private final LinkedHashMap<String, String> sent = new LinkedHashMap<>();
    private volatile ScheduledFuture<?> pendingMochyFetch;
    private final Set<Method> hookedAuthMethods = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile String lastSentAccessToken = "", lastSentClientToken = "";
    private volatile String bufferedAccessToken = "", bufferedClientToken = "";
    private volatile boolean loggedCronetEngine, loggedCronetBuilder, loggedOauthHit, loggedEsHit;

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
            } catch (Throwable t) { trace("Bridge is unavailable: " + t); }
        }, 500, TimeUnit.MILLISECONDS);
        if (pkg.equals("com.spotify.music")) {
            worker.schedule(() -> flushBufferedAuth(0), 900, TimeUnit.MILLISECONDS);
        }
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
        blockMochyCanvasLeaks(loader);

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
                worker.execute(() -> onMochyTrack(track, rawTitle, rawArtist, rawAlbum, durationMs));
            }
            return result;
        });
        trace("Mochy direct-Spotify hook installed");
    }

    private void blockMochyCanvasLeaks(ClassLoader loader) {
        try {
            Class<?> backend = Class.forName("com.mochyy.mochymusic.backend.CanvasBackend", false, loader);
            Method setProviders = backend.getDeclaredMethod("setProviders", java.util.List.class);
            hook(setProviders).intercept(chain -> {
                Object[] args = chain.getArgs().toArray();
                args[0] = Collections.emptyList();
                return chain.proceed(args);
            });
            trace("Blocked Mochy CanvasBackend.setProviders");
        } catch (Throwable t) {
            trace("CanvasBackend block skipped: " + t.getClass().getSimpleName());
        }
        try {
            Class<?> utils = Class.forName("com.mochyy.mochymusic.ui.player.CanvasArtworkUtilsKt", false, loader);
            for (Method m : utils.getDeclaredMethods()) {
                if (m.getName().startsWith("canvasSources") && m.getParameterCount() == 1) {
                    hook(m).intercept(chain -> Collections.emptyList());
                    trace("Blocked Mochy " + m.getName());
                }
            }
        } catch (Throwable t) {
            trace("CanvasArtworkUtils block skipped: " + t.getClass().getSimpleName());
        }
    }

    private void onMochyTrack(String track, String rawTitle, String rawArtist, String rawAlbum, long durationMs) {
        boolean changed = !track.equals(playingTrack);
        if (changed) {
            previousTrack = playingTrack;
            playingTrack = track;
            ScheduledFuture<?> prev = pendingMochyFetch;
            if (prev != null) prev.cancel(false);
        }
        if (context == null) return;
        try {
            Bundle neighbors = new Bundle();
            neighbors.putString("previous", previousTrack);
            context.getContentResolver().call(CanvasProvider.URI, "window", track, neighbors);
        } catch (Throwable t) {
            trace("Playback window unavailable: " + t.getClass().getSimpleName());
            requestBridge();
        }

        if (!changed) return;

        try {
            Bundle check = context.getContentResolver().call(CanvasProvider.URI, "checkMochy", track, null);
            String state = check == null ? "need" : check.getString("state", "need");
            if (!"need".equals(state)) {
                trace("Mochy local hit (" + state + ") for " + (rawTitle == null ? "" : rawTitle));
                return;
            }
        } catch (Throwable t) {
            requestBridge();
        }

        final String fTitle = rawTitle == null ? "" : rawTitle;
        final String fArtist = rawArtist == null ? "" : rawArtist;
        final String fAlbum = rawAlbum == null ? "" : rawAlbum;
        pendingMochyFetch = worker.schedule(() -> {
            if (suspended || !track.equals(playingTrack) || context == null) return;
            try {
                Bundle data = new Bundle();
                data.putString("track", track);
                data.putString("title", fTitle);
                data.putString("artist", fArtist);
                data.putString("album", fAlbum);
                data.putLong("durationMs", durationMs);
                context.getContentResolver().call(CanvasProvider.URI, "resolveMochy", track, data);
                trace("Requested Spotify Canvas after 4s for " + fTitle);
            } catch (Throwable t) {
                trace("resolveMochy failed: " + t.getClass().getSimpleName());
                requestBridge();
            }
        }, MOCHY_FETCH_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private void spotify(ClassLoader loader) throws Exception {
        hookSpotifyAuth(loader);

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
            final int paramCount = constructor.getParameterCount();
            final Class<?> metaType = constructor.getParameterTypes()[2];
            hook(constructor).intercept(chain -> {
                if (suspended) return chain.proceed();
                Object rawTrack = chain.getArg(0), metadata = chain.getArg(2);
                Object stripped = null;
                if (rawTrack instanceof String && metadata instanceof java.util.Map) {
                    String track = CanvasPolicy.track((String) rawTrack);
                    Object rawUrl = ((java.util.Map<?, ?>) metadata).get("canvas.url");
                    if (!track.isEmpty() && rawUrl instanceof String && CanvasPolicy.video((String) rawUrl)) {
                        String url = (String) rawUrl;
                        if (context != null) worker.execute(() -> publish(track, url));
                        if (metadataSamples++ < 8) trace("Native track Canvas received for " + track);
                    }
                    stripped = stripSpotifyCanvasMetadata(metaType, metadata);
                }
                if (stripped != null) {
                    Object[] args = new Object[paramCount];
                    for (int i = 0; i < paramCount; i++) args[i] = i == 2 ? stripped : chain.getArg(i);
                    if (strippedSamples++ < 4) trace("Blocked in-app Canvas metadata for Spotify UI");
                    return chain.proceed(args);
                }
                return chain.proceed();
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
                if (context != null && kind >= 1 && kind <= 3 && !track.isEmpty() && result instanceof String && CanvasPolicy.video((String) result)) {
                    String url = (String) result;
                    worker.execute(() -> publish(track, url));
                    return "";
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
                            worker.execute(() -> publish(track, url));
                        }
                    }
                    return result;
                });
            }
            Class<?> parser = Class.forName("p.b63", false, loader);
            deoptimize(parser.getDeclaredMethod("a", byte[].class));
        } catch (Throwable t) { trace("Spotify cached-model adapter unavailable: " + t.getClass().getSimpleName()); }
        trace("Spotify Canvas + Auth hooks installed");
    }

    private static Object stripSpotifyCanvasMetadata(Class<?> paramType, Object metadata) {
        if (!(metadata instanceof Map)) return null;
        Map<?, ?> src = (Map<?, ?>) metadata;
        if (!src.containsKey("canvas.url")) return null;
        LinkedHashMap<Object, Object> filtered = new LinkedHashMap<>(src.size());
        for (Map.Entry<?, ?> e : src.entrySet()) {
            if ("canvas.url".equals(e.getKey())) continue;
            filtered.put(e.getKey(), e.getValue());
        }
        if (paramType.isInstance(filtered)) return filtered;
        if (!mapCopySearched) {
            mapCopySearched = true;
            for (Method m : paramType.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == Map.class
                        && paramType.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    mapCopyFactory = m;
                    break;
                }
            }
        }
        Method factory = mapCopyFactory;
        if (factory == null) return null;
        try {
            return factory.invoke(null, filtered);
        } catch (Throwable t) {
            return null;
        }
    }

    private void hookSpotifyAuth(ClassLoader loader) {
        // 1. Cronet (both standard and experimental builders) for Bearer + client-token headers.
        for (String clsName : new String[]{
                "org.chromium.net.CronetEngine$Builder",
                "org.chromium.net.ExperimentalCronetEngine$Builder"}) {
            try {
                Class<?> cb = Class.forName(clsName, false, loader);
                for (Method m : cb.getDeclaredMethods()) {
                    if (!m.getName().equals("build") && !m.getName().equals("buildExperimental")) continue;
                    if (m.getParameterCount() != 0 || Modifier.isAbstract(m.getModifiers())) continue;
                    if (!hookedAuthMethods.add(m)) continue;
                    hook(m).intercept(chain -> {
                        Object engine = chain.proceed();
                        if (engine != null) hookCronetEngineClass(engine.getClass());
                        return engine;
                    });
                }
                trace("Hooked " + clsName);
            } catch (Throwable t) {
                trace("Skip " + clsName + ": " + t.getClass().getSimpleName());
            }
        }

        // 2. oauth.AccessToken (0-arg ctor; token passes through setAccessToken / getAccessToken).
        try {
            Class<?> oauth = Class.forName("com.spotify.authentication.oauth.AccessToken", false, loader);
            try {
                Method setTok = oauth.getDeclaredMethod("setAccessToken", String.class);
                hook(setTok).intercept(chain -> {
                    Object arg = chain.getArg(0);
                    if (arg instanceof String && looksLikeBearer((String) arg)) {
                        if (!loggedOauthHit) { loggedOauthHit = true; trace("Captured token via oauth.setAccessToken"); }
                        forwardSpotifyAuth((String) arg, null);
                    }
                    return chain.proceed();
                });
            } catch (Throwable ignored) { }
            try {
                Method getTok = oauth.getDeclaredMethod("getAccessToken");
                hook(getTok).intercept(chain -> {
                    Object res = chain.proceed();
                    if (res instanceof String && looksLikeBearer((String) res)) {
                        if (!loggedOauthHit) { loggedOauthHit = true; trace("Captured token via oauth.getAccessToken"); }
                        forwardSpotifyAuth((String) res, null);
                    }
                    return res;
                });
            } catch (Throwable ignored) { }
            trace("Hooked oauth.AccessToken getters/setters");
        } catch (Throwable t) {
            trace("oauth.AccessToken hook unavailable: " + t.getClass().getSimpleName());
        }

        // 3. EsAccessToken$AccessToken (obfuscated q()/r() + token_ field) & AccessTokenResponse.o().
        try {
            Class<?> es = Class.forName("com.spotify.authentication.login5esperanto.EsAccessToken$AccessToken", false, loader);
            Field tf = null;
            try {
                tf = es.getDeclaredField("token_");
                tf.setAccessible(true);
            } catch (Throwable ignored) { }
            final Field tokenField = tf;

            int esCount = 0;
            for (Method m : es.getDeclaredMethods()) {
                if (m.getParameterCount() != 0 || m.getReturnType() != String.class) continue;
                if (m.getName().equals("toString") || Modifier.isStatic(m.getModifiers())) continue;
                hook(m).intercept(chain -> {
                    Object res = chain.proceed();
                    String tok = (res instanceof String && looksLikeBearer((String) res)) ? (String) res : null;
                    if (tok == null && tokenField != null && chain.getThisObject() != null) {
                        try {
                            Object fv = tokenField.get(chain.getThisObject());
                            if (fv instanceof String && looksLikeBearer((String) fv)) tok = (String) fv;
                        } catch (Throwable ignored) { }
                    }
                    if (tok != null) {
                        if (!loggedEsHit) { loggedEsHit = true; trace("Captured token via EsAccessToken." + m.getName()); }
                        forwardSpotifyAuth(tok, null);
                    }
                    return res;
                });
                esCount++;
            }

            try {
                Class<?> esResp = Class.forName("com.spotify.authentication.login5esperanto.EsAccessTokenClient$AccessTokenResponse", false, loader);
                for (Method m : esResp.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == es && !Modifier.isStatic(m.getModifiers())) {
                        hook(m).intercept(chain -> {
                            Object res = chain.proceed();
                            if (res != null && tokenField != null) {
                                try {
                                    Object fv = tokenField.get(res);
                                    if (fv instanceof String && looksLikeBearer((String) fv)) {
                                        if (!loggedEsHit) { loggedEsHit = true; trace("Captured token via AccessTokenResponse." + m.getName()); }
                                        forwardSpotifyAuth((String) fv, null);
                                    }
                                } catch (Throwable ignored) { }
                            }
                            return res;
                        });
                    }
                }
            } catch (Throwable ignored) { }
            trace("Hooked EsAccessToken (" + esCount + " String getters)");
        } catch (Throwable t) {
            trace("EsAccessToken hook unavailable: " + t.getClass().getSimpleName());
        }
    }

    private void hookCronetEngineClass(Class<?> cls) {
        if (!loggedCronetEngine) {
            loggedCronetEngine = true;
            trace("Hooked CronetEngine impl: " + cls.getName());
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("newUrlRequestBuilder") || Modifier.isAbstract(m.getModifiers())) continue;
                if (!hookedAuthMethods.add(m)) continue;
                try {
                    hook(m).intercept(chain -> {
                        Object builder = chain.proceed();
                        if (builder != null) hookCronetUrlBuilderClass(builder.getClass());
                        return builder;
                    });
                } catch (Throwable ignored) { }
            }
        }
    }

    private void hookCronetUrlBuilderClass(Class<?> cls) {
        if (!loggedCronetBuilder) {
            loggedCronetBuilder = true;
            trace("Hooked Cronet UrlRequest.Builder: " + cls.getName());
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("addHeader") || Modifier.isAbstract(m.getModifiers())) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 2 || params[0] != String.class || params[1] != String.class) continue;
                if (!hookedAuthMethods.add(m)) continue;
                try {
                    hook(m).intercept(chain -> {
                        Object nameObj = chain.getArg(0);
                        Object valObj = chain.getArg(1);
                        if (nameObj instanceof String && valObj instanceof String) {
                            String name = (String) nameObj;
                            String val = (String) valObj;
                            if (name.equalsIgnoreCase("Authorization") && val.regionMatches(true, 0, "Bearer ", 0, 7)) {
                                String tok = val.substring(7).trim();
                                if (looksLikeBearer(tok)) forwardSpotifyAuth(tok, null);
                            } else if (name.equalsIgnoreCase("client-token") && val.length() >= 20) {
                                forwardSpotifyAuth(null, val.trim());
                            }
                        }
                        return chain.proceed();
                    });
                } catch (Throwable ignored) { }
            }
        }
    }

    private static boolean looksLikeBearer(String s) {
        return s != null && s.length() >= 40 && !s.contains(" ") && !s.startsWith("http");
    }

    private void forwardSpotifyAuth(String accessToken, String clientToken) {
        boolean updated = false;
        if (accessToken != null && !accessToken.isEmpty() && !accessToken.equals(bufferedAccessToken)) {
            bufferedAccessToken = accessToken;
            updated = true;
        }
        if (clientToken != null && !clientToken.isEmpty() && !clientToken.equals(bufferedClientToken)) {
            bufferedClientToken = clientToken;
            updated = true;
        }
        if (updated) worker.execute(() -> flushBufferedAuth(0));
    }

    private void flushBufferedAuth(int attempt) {
        String a = bufferedAccessToken;
        String c = bufferedClientToken;
        boolean sendA = !a.isEmpty() && !a.equals(lastSentAccessToken);
        boolean sendC = !c.isEmpty() && !c.equals(lastSentClientToken);
        if (!sendA && !sendC) return;
        if (context == null) {
            if (attempt < 5) worker.schedule(() -> flushBufferedAuth(attempt + 1), 1000, TimeUnit.MILLISECONDS);
            return;
        }
        try {
            Bundle b = new Bundle();
            if (sendA) b.putString("accessToken", a);
            if (sendC) b.putString("clientToken", c);
            context.getContentResolver().call(CanvasProvider.URI, "spotifyAuth", null, b);
            if (sendA) lastSentAccessToken = a;
            if (sendC) lastSentClientToken = c;
            trace("Sent Spotify auth (access=" + sendA + ", client=" + sendC + ")");
        } catch (Throwable t) {
            trace("Spotify auth IPC failed (try " + attempt + "): " + t.getClass().getSimpleName());
            requestBridge();
            if (attempt < 5) worker.schedule(() -> flushBufferedAuth(attempt + 1), 1200, TimeUnit.MILLISECONDS);
        }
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
