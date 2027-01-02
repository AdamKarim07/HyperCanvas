// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Tier-3 fetcher: resolves verified official YouTube MVs (720p VP9 preferred, non-AV1) with SponsorBlock trimming. */
final class YouTubeCanvasFetcher {
    private static final String WEB_SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    private static final String VISITOR_URL = "https://youtubei.googleapis.com/youtubei/v1/visitor_id?prettyPrint=false";
    private static final String PLAYER_URL = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false";
    private static final String SB_URL = "https://sponsor.ajay.app/api/skipSegments?videoID=";
    private static final String UA_WEB = "Mozilla/5.0";
    private static final String UA_VISIONOS =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    private static final String CPN_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private static final long VISITOR_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final long RETRY_BACKOFF_MS = 10L * 60L * 1000L;
    private static final long DEBOUNCE_MS = 2500L;
    private static final int MAX_CANDIDATES = 10;
    private static final int MAX_STREAM_ATTEMPTS = 1;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final ExecutorService sbExecutor = Executors.newSingleThreadExecutor();
    private static final ScheduledExecutorService debouncePool = Executors.newSingleThreadScheduledExecutor();
    private static final Map<String, Long> retryAfterMs = new ConcurrentHashMap<>();
    private static final Map<String, Long> sbRetryAfterMs = new ConcurrentHashMap<>();
    private static final Set<String> sbInFlight = ConcurrentHashMap.newKeySet();
    private static final Set<String> qualityChecked = ConcurrentHashMap.newKeySet();
    private static final SecureRandom rng = new SecureRandom();

    private static String activeDesiredKey = "";
    private static int activeDesiredQuality = -1;
    private static long activeToken = -1L;
    private static String cachedVisitorData = "";
    private static long cachedVisitorAtMs = 0L;

    private YouTubeCanvasFetcher() {}

    private static final class FormatBundle {
        final List<YouTubeOfficialVideoScorer.StreamFormat> ranked;
        final Map<Integer, long[]> rangesByItag;
        final long origDurMs;
        final boolean unplayable;
        final boolean aspectRejected;
        final boolean tempError;
        final String detail;

        FormatBundle(List<YouTubeOfficialVideoScorer.StreamFormat> ranked,
                     Map<Integer, long[]> rangesByItag, long origDurMs,
                     boolean unplayable, boolean aspectRejected,
                     boolean tempError, String detail) {
            this.ranked = ranked;
            this.rangesByItag = rangesByItag;
            this.origDurMs = origDurMs;
            this.unplayable = unplayable;
            this.aspectRejected = aspectRejected;
            this.tempError = tempError;
            this.detail = detail == null ? "" : detail;
        }

        static FormatBundle unplayable(String detail) {
            return new FormatBundle(Collections.emptyList(), Collections.emptyMap(), 0L, true, false, false, detail);
        }

        static FormatBundle aspectRejected(String detail) {
            return new FormatBundle(Collections.emptyList(), Collections.emptyMap(), 0L, false, true, false, detail);
        }

        static FormatBundle tempError(String detail) {
            return new FormatBundle(Collections.emptyList(), Collections.emptyMap(), 0L, false, false, true, detail);
        }
    }

    private static final class AttemptLog {
        final long startMs = System.currentTimeMillis();
        final String mode;
        final String artist;
        final String title;
        final int targetSec;
        String query = "";
        int ytmCalls;
        int oembedCalls;
        int rawCount;
        int preKept;
        final Map<String, Integer> preDrops = new LinkedHashMap<>();
        final List<Object[]> rawDrops = new ArrayList<>();
        final JSONArray cands = new JSONArray();
        JSONObject pick;
        JSONObject stream;
        boolean flushed;

        AttemptLog(String mode, String artist, String title, int targetSec) {
            this.mode = mode;
            this.artist = artist == null ? "" : artist;
            this.title = title == null ? "" : title;
            this.targetSec = targetSec;
        }

        void addPreDrop(String bucket, String exactReason,
                        YouTubeOfficialVideoScorer.Candidate c, boolean titleMatch) {
            Integer cur = preDrops.get(bucket);
            preDrops.put(bucket, cur == null ? 1 : (cur + 1));
            int prio = "MUSIC_VIDEO_TYPE_OMV".equals(c.musicVideoType) ? 0
                    : ("MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC".equals(c.musicVideoType) ? 1
                    : (titleMatch ? 2 : 3));
            try {
                JSONObject o = new JSONObject();
                o.put("vid", c.videoId);
                o.put("mtype", shortMtype(c.musicVideoType));
                o.put("dur", c.durationSec);
                o.put("views", c.views);
                o.put("yt", trunc(c.ytmTitle, 110));
                o.put("dr", trunc(exactReason, 60));
                rawDrops.add(new Object[]{prio, c.views, o});
            } catch (Exception ignored) { }
        }

        void addChecked(YouTubeOfficialVideoScorer.Candidate c, boolean oeOk,
                        boolean accepted, double score, String reason) {
            if (cands.length() >= 8) return;
            try {
                JSONObject o = new JSONObject();
                o.put("vid", c.videoId);
                o.put("mtype", shortMtype(c.musicVideoType));
                o.put("badge", c.verifiedArtist ? "OAC" : (c.verifiedChannel ? "VER" : "-"));
                o.put("ch", trunc(c.author, 60));
                o.put("vt", trunc(c.rawTitle, 110));
                o.put("dur", c.durationSec);
                o.put("views", c.views);
                o.put("ok", oeOk);
                o.put("acc", accepted);
                if (Double.isFinite(score) && score > -1e9) {
                    o.put("score", Math.round(score * 10.0) / 10.0);
                }
                o.put("r", trunc(reason, 120));
                cands.put(o);
            } catch (Exception ignored) { }
        }

        void setPick(YouTubeOfficialVideoScorer.ScoredCandidate sc) {
            setPickFields(sc.candidate.videoId, sc.candidate.musicVideoType, sc.candidate.author,
                    sc.candidate.rawTitle, sc.score, sc.reason, sc.candidate.views, sc.candidate.durationSec);
        }

        void setPickFields(String vid, String mtype, String ch, String vt,
                           double score, String reason, long views, int dur) {
            try {
                JSONObject o = new JSONObject();
                o.put("vid", vid == null ? "" : vid);
                if (mtype != null && !mtype.isEmpty()) o.put("mtype", shortMtype(mtype));
                o.put("ch", trunc(ch, 60));
                o.put("vt", trunc(vt, 110));
                o.put("score", Math.round(score * 10.0) / 10.0);
                o.put("r", trunc(reason, 120));
                if (views > 0L) o.put("views", views);
                if (dur > 0) o.put("dur", dur);
                this.pick = o;
            } catch (Exception ignored) { }
        }

        void setStream(String lbl, int w, int h, long bytes, long dlMs,
                       boolean trimmed, String sb, String detail) {
            try {
                JSONObject o = new JSONObject();
                o.put("lbl", lbl == null ? "" : lbl);
                if (w > 0 && h > 0) {
                    o.put("w", w);
                    o.put("h", h);
                    o.put("ratio", Math.round(((double) w / (double) h) * 100.0) / 100.0);
                }
                o.put("bytes", bytes);
                o.put("dlMs", dlMs);
                o.put("trim", trimmed);
                if (sb != null && !sb.isEmpty()) o.put("sb", sb);
                if (detail != null && !detail.isEmpty()) o.put("detail", trunc(detail, 100));
                this.stream = o;
            } catch (Exception ignored) { }
        }

        void finish(Context ctx, String outcome, String reason) {
            if (flushed) return;
            flushed = true;
            try {
                JSONObject rec = new JSONObject();
                rec.put("ts", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                rec.put("vc", BuildConfig.VERSION_CODE);
                rec.put("src", "WEB");
                rec.put("mode", mode);
                rec.put("artist", trunc(artist, 100));
                rec.put("title", trunc(title, 100));
                rec.put("targetSec", targetSec);
                if (!query.isEmpty()) rec.put("q", trunc(query, 120));
                rec.put("outcome", outcome);
                rec.put("reason", trunc(reason, 180));
                rec.put("ms", Math.max(0L, System.currentTimeMillis() - startMs));
                rec.put("ytmCalls", ytmCalls);
                rec.put("oembedCalls", oembedCalls);
                rec.put("rawCount", rawCount);
                rec.put("preKept", preKept);
                if (!preDrops.isEmpty()) {
                    JSONObject pd = new JSONObject();
                    for (Map.Entry<String, Integer> e : preDrops.entrySet()) {
                        pd.put(e.getKey(), e.getValue());
                    }
                    rec.put("preDrops", pd);
                }
                if (!rawDrops.isEmpty()) {
                    rawDrops.sort((a, b) -> {
                        int c = Integer.compare((Integer) a[0], (Integer) b[0]);
                        if (c != 0) return c;
                        return Long.compare((Long) b[1], (Long) a[1]);
                    });
                    JSONArray rt = new JSONArray();
                    int n = Math.min(4, rawDrops.size());
                    for (int i = 0; i < n; i++) rt.put((JSONObject) rawDrops.get(i)[2]);
                    rec.put("rawTop", rt);
                }
                if (cands.length() > 0) rec.put("cands", cands);
                if (pick != null) rec.put("pick", pick);
                if (stream != null) rec.put("stream", stream);
                logAttempt(ctx, rec);
            } catch (Exception ignored) { }
        }

        private static String shortMtype(String mtype) {
            if (mtype == null || mtype.isEmpty()) return "EMPTY";
            return mtype.startsWith("MUSIC_VIDEO_TYPE_") ? mtype.substring(17) : mtype;
        }

        private static String trunc(String s, int max) {
            if (s == null) return "";
            return s.length() <= max ? s : s.substring(0, max);
        }
    }

    private static final class SbResult {
        final boolean conclusive; // true on 200 or 404
        final List<long[]> skips;
        final long origDurMs;

        SbResult(boolean conclusive, List<long[]> skips, long origDurMs) {
            this.conclusive = conclusive;
            this.skips = skips;
            this.origDurMs = origDurMs;
        }
    }

    private static String trackKey(String title, String artist) {
        String a = YouTubeOfficialVideoScorer.normalizeAlphaNum(artist);
        String t = YouTubeOfficialVideoScorer.normalizeAlphaNum(title);
        if (a.isEmpty() || t.isEmpty()) return "";
        return "yt|" + a + "|" + t;
    }

    static String findCachedKey(Context context, String title, String artist) {
        return findCachedKey(context, title, artist, YouTubeOfficialVideoScorer.QUALITY_BALANCED);
    }

    static String findCachedKey(Context context, String title, String artist, int quality) {
        String key = trackKey(title, artist);
        if (key.isEmpty()) return "";
        YouTubeLookupStore.Entry e = YouTubeLookupStore.get(context, key);
        if (!YouTubeLookupStore.isValidPositive(e) || e.cacheKey.isEmpty()) return "";
        if (!YouTubeOfficialVideoScorer.matchesQuality(e.itag, quality)
                && !qualityChecked.contains(e.videoId + "|" + quality)) {
            return "";
        }
        File f = YouTubeCanvasCache.file(context, e.cacheKey);
        return (f != null && f.isFile() && f.length() > 0L) ? e.cacheKey : "";
    }

    static void putSyncExtras(Context context, String title, String artist, Bundle out) {
        if (context == null || out == null) return;
        String key = trackKey(title, artist);
        if (key.isEmpty()) return;
        YouTubeLookupStore.Entry e = YouTubeLookupStore.get(context, key);
        if (!YouTubeLookupStore.isValidPositive(e)) return;
        YouTubeLookupStore.Entry src = e;
        if (e.kept.isEmpty() && !e.cacheKey.isEmpty()) {
            YouTubeLookupStore.Entry sibling = YouTubeLookupStore.findTrimmedByCacheKey(context, e.cacheKey);
            if (sibling != null) src = sibling;
        }
        if (!src.skips.isEmpty()) out.putString("ytSkips", src.skips);
        if (!src.kept.isEmpty()) out.putString("ytKept", src.kept);
        if (src.origDurMs > 0L) out.putLong("ytDurMs", src.origDurMs);
    }

    static void ensureSyncAsync(Context context, String title, String artist) {
        final String key = trackKey(title, artist);
        if (context == null || key.isEmpty()) return;
        YouTubeLookupStore.Entry e = YouTubeLookupStore.get(context, key);
        if (!YouTubeLookupStore.isValidPositive(e) || e.sbDone) return;
        if (e.kept.isEmpty() && !e.cacheKey.isEmpty()) {
            YouTubeLookupStore.Entry sibling = YouTubeLookupStore.findTrimmedByCacheKey(context, e.cacheKey);
            if (sibling != null && sibling.sbDone) return;
        }
        Long until = sbRetryAfterMs.get(key);
        if (until != null && System.currentTimeMillis() < until) return;
        if (!sbInFlight.add(key)) return;
        final String videoId = e.videoId;
        final Context appCtx = context.getApplicationContext();
        sbExecutor.execute(() -> {
            try {
                SbResult sb = fetchSponsorBlockSkips(videoId);
                if (sb.conclusive) {
                    String encoded = YouTubeSyncMap.formatRanges(sb.skips);
                    YouTubeLookupStore.updateSync(appCtx, key, encoded, sb.origDurMs);
                    sbRetryAfterMs.remove(key);
                    if (!encoded.isEmpty()) {
                        log(appCtx, "SB " + videoId + " skips=" + encoded);
                        appCtx.getContentResolver().notifyChange(CanvasProvider.URI, null);
                    }
                } else {
                    sbRetryAfterMs.put(key, System.currentTimeMillis() + RETRY_BACKOFF_MS);
                }
            } catch (Throwable ignored) {
                sbRetryAfterMs.put(key, System.currentTimeMillis() + RETRY_BACKOFF_MS);
            } finally {
                sbInFlight.remove(key);
            }
        });
    }

    static boolean isKnownMiss(Context context, String title, String artist) {
        String key = trackKey(title, artist);
        if (key.isEmpty()) return true;
        return YouTubeLookupStore.isValidNegative(YouTubeLookupStore.get(context, key));
    }

    static synchronized void onCacheCleared() {
        activeDesiredKey = "";
        activeDesiredQuality = -1;
        activeToken = -1L;
        qualityChecked.clear();
        retryAfterMs.clear();
        sbRetryAfterMs.clear();
    }

    static synchronized void cancelIfDifferent(String title, String artist) {
        String key = trackKey(title, artist);
        if (key.isEmpty() || key.equals(activeDesiredKey)) return;
        activeDesiredKey = key;
        activeDesiredQuality = -1;
        activeToken = -1L;
        YouTubeCanvasCache.cancelPending();
    }

    static void resolveAsync(Context context, String title, String artist, long durationMs) {
        resolveAsync(context, title, artist, durationMs, YouTubeOfficialVideoScorer.QUALITY_BALANCED, true);
    }

    static void resolveAsync(Context context, String title, String artist, long durationMs, int quality, boolean ytSync) {
        final String key = trackKey(title, artist);
        if (context == null || key.isEmpty()) return;
        final String retryKey = key + "|" + quality;
        final long token;
        synchronized (YouTubeCanvasFetcher.class) {
            boolean changed = !key.equals(activeDesiredKey) || quality != activeDesiredQuality;
            if (changed) {
                activeDesiredKey = key;
                activeDesiredQuality = quality;
                activeToken = -1L;
                YouTubeCanvasCache.cancelPending();
            }
            token = YouTubeCanvasCache.currentGeneration();
            if (!changed && activeToken == token) return;
            Long until = retryAfterMs.get(retryKey);
            if (until != null && System.currentTimeMillis() < until) return;
            activeToken = token;
        }
        final Context appCtx = context.getApplicationContext();
        debouncePool.schedule(() -> {
            if (token != YouTubeCanvasCache.currentGeneration()) return;
            executor.execute(() -> {
                try {
                    if (token != YouTubeCanvasCache.currentGeneration()) return;
                    resolveBlocking(appCtx, key, title.trim(), artist.trim(),
                            durationMs > 0L ? (int) (durationMs / 1000L) : -1, token, quality, ytSync);
                } catch (Throwable t) {
                    if (token == YouTubeCanvasCache.currentGeneration()) {
                        retryAfterMs.put(retryKey, System.currentTimeMillis() + RETRY_BACKOFF_MS);
                        log(appCtx, "ERR " + artist + " - " + title + " :: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                    }
                } finally {
                    synchronized (YouTubeCanvasFetcher.class) {
                        if (activeToken == token) activeToken = -1L;
                    }
                }
            });
        }, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    private static void resolveBlocking(Context ctx, String key, String title, String artist,
                                        int targetSec, long token, int quality, boolean ytSync) throws Exception {
        if (token != YouTubeCanvasCache.currentGeneration()) return;
        YouTubeLookupStore.Entry existing = YouTubeLookupStore.get(ctx, key);
        if (YouTubeLookupStore.isValidNegative(existing)) return;

        if (YouTubeLookupStore.isValidPositive(existing)) {
            boolean qualityOk = YouTubeOfficialVideoScorer.matchesQuality(existing.itag, quality)
                    || qualityChecked.contains(existing.videoId + "|" + quality);
            if (qualityOk && !existing.cacheKey.isEmpty()) {
                File f = YouTubeCanvasCache.file(ctx, existing.cacheKey);
                if (f != null && f.isFile() && f.length() > 0L) {
                    YouTubeCanvasCache.touch(f);
                    ctx.getContentResolver().notifyChange(CanvasProvider.URI, null);
                    return;
                }
            }
            AttemptLog attempt = new AttemptLog("REFETCH", artist, title, targetSec);
            attempt.setPickFields(existing.videoId, "", existing.author, existing.title,
                    0.0, "cached_refetch", 0L, -1);
            log(ctx, "REFETCH " + artist + " - " + title + " -> " + existing.videoId);
            try {
                fetchAndCacheBestStream(ctx, key, title, artist, existing.videoId,
                        existing.author, existing.title, token, true, quality, ytSync, attempt);
            } catch (Exception e) {
                attempt.finish(ctx, "ERR", e.getClass().getSimpleName() + ": " + e.getMessage());
                throw e;
            } catch (Error err) {
                attempt.finish(ctx, "ERR", err.getClass().getSimpleName() + ": " + err.getMessage());
                throw err;
            }
            return;
        }

        AttemptLog attempt = new AttemptLog("SEARCH", artist, title, targetSec);
        try {
            YouTubeOfficialVideoScorer.ScoredCandidate pick =
                    searchAndScore(ctx, key, title, artist, targetSec, token, attempt);
            if (pick == null) {
                attempt.finish(ctx, "CANCEL", "gen_changed");
                return;
            }
            if (token != YouTubeCanvasCache.currentGeneration()) {
                attempt.finish(ctx, "CANCEL", "gen_changed");
                return;
            }

            attempt.setPick(pick);
            log(ctx, "PICK " + artist + " - " + title + " -> " + pick.candidate.videoId
                    + " score=" + pick.score + " [" + pick.candidate.author + "] "
                    + pick.candidate.rawTitle + " (" + pick.reason + ")");
            fetchAndCacheBestStream(ctx, key, title, artist,
                    pick.candidate.videoId, pick.candidate.author, pick.candidate.rawTitle,
                    token, true, quality, ytSync, attempt);
        } catch (Exception e) {
            attempt.finish(ctx, "ERR", e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        } catch (Error err) {
            attempt.finish(ctx, "ERR", err.getClass().getSimpleName() + ": " + err.getMessage());
            throw err;
        }
    }

    private static YouTubeOfficialVideoScorer.ScoredCandidate searchAndScore(
            Context ctx, String key, String title, String artist, int targetSec,
            long token, AttemptLog attempt) throws Exception {
        String qTitle = YouTubeOfficialVideoScorer.baseTitle(title);
        String qArtist = YouTubeOfficialVideoScorer.primaryArtist(artist);
        String query = qTitle + " " + qArtist + " official music video";
        attempt.query = query;

        attempt.ytmCalls++;
        List<YouTubeOfficialVideoScorer.Candidate> raw = searchWebVideos(query);
        attempt.rawCount = raw.size();
        if (token != YouTubeCanvasCache.currentGeneration()) {
            attempt.finish(ctx, "CANCEL", "gen_changed");
            return null;
        }

        LinkedHashMap<String, YouTubeOfficialVideoScorer.Candidate> cands = new LinkedHashMap<>();
        addGoodCandidates(cands, raw, title, targetSec, attempt);
        attempt.preKept = cands.size();
        if (cands.isEmpty()) {
            YouTubeLookupStore.putMiss(ctx, key);
            attempt.finish(ctx, "MISS_NO_MATCH", "raw=" + raw.size());
            log(ctx, "MISS(no_match) " + artist + " - " + title + " raw=" + raw.size() + " q=" + query);
            return null;
        }

        List<YouTubeOfficialVideoScorer.Candidate> ordered = new ArrayList<>(cands.values());
        ordered.sort((a, b) -> {
            int ha = YouTubeOfficialVideoScorer.hasOmvTitleHint(a.ytmTitle) ? 0 : 1;
            int hb = YouTubeOfficialVideoScorer.hasOmvTitleHint(b.ytmTitle) ? 0 : 1;
            if (ha != hb) return Integer.compare(ha, hb);
            int ba = a.verifiedArtist ? 0 : (a.verifiedChannel ? 1 : 2);
            int bb = b.verifiedArtist ? 0 : (b.verifiedChannel ? 1 : 2);
            if (ba != bb) return Integer.compare(ba, bb);
            return Long.compare(b.views, a.views);
        });
        if (ordered.size() > MAX_CANDIDATES) {
            ordered = new ArrayList<>(ordered.subList(0, MAX_CANDIDATES));
        }

        int checked = 0;
        List<String> rejects = new ArrayList<>();
        YouTubeOfficialVideoScorer.ScoredCandidate best = null;

        for (YouTubeOfficialVideoScorer.Candidate c : ordered) {
            checked++;
            YouTubeOfficialVideoScorer.ScoreResult r =
                    YouTubeOfficialVideoScorer.score(c, title, artist, targetSec);
            if (!r.accepted) {
                attempt.addChecked(c, true, false, 0.0, r.reason);
                rejects.add(c.videoId + ":" + r.reason + "[" + c.author + "]");
                continue;
            }
            if (r.score < YouTubeOfficialVideoScorer.MIN_SCORE) {
                attempt.addChecked(c, true, false, r.score, "low_score");
                rejects.add(c.videoId + ":low(" + r.score + ")[" + c.author + "]");
                continue;
            }
            attempt.addChecked(c, true, true, r.score, r.reason);
            if (best == null || r.score > best.score
                    || (r.score == best.score && c.views > best.candidate.views)) {
                best = new YouTubeOfficialVideoScorer.ScoredCandidate(c, r.score, r.reason);
            }
        }

        if (token != YouTubeCanvasCache.currentGeneration()) {
            attempt.finish(ctx, "CANCEL", "gen_changed");
            return null;
        }
        if (best != null) return best;

        String summary = String.join(",", rejects);
        YouTubeLookupStore.putMiss(ctx, key);
        attempt.finish(ctx, "MISS_SCORE", summary);
        log(ctx, "MISS(score) " + artist + " - " + title
                + " checked=" + checked + " rejects=" + summary);
        return null;
    }

    private static void addGoodCandidates(Map<String, YouTubeOfficialVideoScorer.Candidate> out,
                                          List<YouTubeOfficialVideoScorer.Candidate> items,
                                          String queryTitle, int targetSec, AttemptLog attempt) {
        for (YouTubeOfficialVideoScorer.Candidate c : items) {
            boolean titleMatch = YouTubeOfficialVideoScorer.titleMatches(c.rawTitle, queryTitle);
            String bad = YouTubeOfficialVideoScorer.rejectReasonForTitle(c.rawTitle, queryTitle);
            if (bad != null) {
                attempt.addPreDrop(bad, bad, c, titleMatch);
                continue;
            }
            if (!titleMatch) {
                attempt.addPreDrop("title_mismatch", "title_mismatch", c, false);
                continue;
            }
            if (!YouTubeOfficialVideoScorer.isDurationPlausible(c.durationSec, targetSec)) {
                attempt.addPreDrop("dur", "dur(" + c.durationSec + "s)", c, true);
                continue;
            }
            if (!out.containsKey(c.videoId)) out.put(c.videoId, c);
        }
    }

    private static FormatBundle requestRankedFormats(
            Context ctx, String key, String videoId, boolean recordMiss, int quality) throws Exception {
        JSONObject payload = new JSONObject();
        JSONObject client = visionOsClient();
        String vd = getVisitorData();
        if (!vd.isEmpty()) client.put("visitorData", vd);
        payload.put("context", new JSONObject().put("client", client));
        payload.put("videoId", videoId);
        payload.put("contentCheckOk", true);
        payload.put("racyCheckOk", true);
        payload.put("cpn", genCpn());

        JSONObject resp = postJson(PLAYER_URL, payload, UA_VISIONOS, true);
        JSONObject ps = resp.optJSONObject("playabilityStatus");
        String status = ps == null ? "" : ps.optString("status", "");
        if (!"OK".equals(status)) {
            String reason = ps == null ? "-" : ps.optString("reason", "-");
            if ("UNPLAYABLE".equals(status) || "ERROR".equals(status)) {
                if (recordMiss) {
                    YouTubeLookupStore.putMiss(ctx, key);
                    log(ctx, "MISS(player_" + status + ") " + videoId + " :: " + reason);
                } else {
                    log(ctx, "SKIP(player_" + status + ") " + videoId + " :: " + reason);
                }
                return FormatBundle.unplayable(status + ": " + reason);
            } else {
                retryAfterMs.put(key + "|" + quality, System.currentTimeMillis() + RETRY_BACKOFF_MS);
                invalidateVisitorData();
                log(ctx, "TEMP(player_" + status + ") " + videoId + " :: " + reason);
                return FormatBundle.tempError(status + ": " + reason);
            }
        }

        long origDurMs = 0L;
        JSONObject vdet = resp.optJSONObject("videoDetails");
        if (vdet != null) {
            String ls = vdet.optString("lengthSeconds", "");
            if (!ls.isEmpty()) {
                try { origDurMs = Long.parseLong(ls) * 1000L; } catch (NumberFormatException ignored) { }
            }
        }

        JSONObject sd = resp.optJSONObject("streamingData");
        JSONArray af = sd == null ? null : sd.optJSONArray("adaptiveFormats");
        List<YouTubeOfficialVideoScorer.StreamFormat> formats = new ArrayList<>();
        Map<Integer, long[]> rangesByItag = new HashMap<>();
        if (af != null) {
            for (int i = 0; i < af.length(); i++) {
                JSONObject f = af.optJSONObject(i);
                if (f == null) continue;
                String url = f.optString("url", "");
                if (url.isEmpty()) continue;
                int itag = f.optInt("itag", 0);
                long cl = 0L;
                String clStr = f.optString("contentLength", "");
                if (!clStr.isEmpty()) {
                    try { cl = Long.parseLong(clStr); } catch (NumberFormatException ignored) { }
                }
                JSONObject initObj = f.optJSONObject("initRange");
                JSONObject idxObj = f.optJSONObject("indexRange");
                if (initObj != null && idxObj != null) {
                    try {
                        long initEnd = Long.parseLong(initObj.optString("end", "-1"));
                        long idxEnd = Long.parseLong(idxObj.optString("end", "-1"));
                        if (initEnd > 0L && idxEnd > initEnd) {
                            rangesByItag.put(itag, new long[]{initEnd, idxEnd});
                        }
                    } catch (NumberFormatException ignored) { }
                }
                formats.add(new YouTubeOfficialVideoScorer.StreamFormat(
                        itag, url, f.optString("mimeType", ""),
                        f.optInt("width", 0), f.optInt("height", 0),
                        f.optInt("fps", 0), cl, f.optInt("bitrate", 0)));
            }
        }
        List<YouTubeOfficialVideoScorer.StreamFormat> ranked =
                YouTubeOfficialVideoScorer.rankStreams(formats, YouTubeCanvasCache.MAX_VIDEO, quality);
        if (ranked.isEmpty() && YouTubeOfficialVideoScorer.hasOnlyNonLandscapeStreams(formats, YouTubeCanvasCache.MAX_VIDEO, quality)) {
            StringBuilder dims = new StringBuilder();
            int shown = 0;
            for (YouTubeOfficialVideoScorer.StreamFormat sf : formats) {
                if (sf == null || !sf.url.startsWith("https://")) continue;
                if (!sf.mimeType.toLowerCase(Locale.ROOT).startsWith("video/")) continue;
                if (YouTubeOfficialVideoScorer.isAv1(sf)) continue;
                if (YouTubeOfficialVideoScorer.streamTier(sf, quality) < 0) continue;
                if (shown > 0) dims.append(',');
                double rat = (sf.width > 0 && sf.height > 0) ? ((double) sf.width / (double) sf.height) : 0.0;
                dims.append(sf.width).append('x').append(sf.height)
                        .append('(').append(String.format(Locale.US, "%.2f", rat)).append(')');
                if (++shown >= 4) break;
            }
            if (recordMiss) YouTubeLookupStore.putMiss(ctx, key);
            log(ctx, "MISS(aspect_ratio) " + videoId + " dims=" + dims);
            return FormatBundle.aspectRejected(dims.toString());
        }
        return new FormatBundle(ranked, rangesByItag, origDurMs, false, false, false, "");
    }

    /** Returns 1 on HIT, 0 on cancel/temporary failure, -1 on permanent UNPLAYABLE/ERROR/aspect reject. */
    private static int fetchAndCacheBestStream(Context ctx, String key, String title, String artist,
                                               String videoId, String author, String verifiedTitle,
                                               long token, boolean recordMiss, int quality, boolean ytSync,
                                               AttemptLog attempt) throws Exception {
        FormatBundle bundle = requestRankedFormats(ctx, key, videoId, recordMiss, quality);
        if (bundle == null || bundle.tempError) {
            attempt.finish(ctx, "TEMP_PLAYER", bundle == null ? "null_bundle" : bundle.detail);
            return 0;
        }
        if (bundle.unplayable) {
            attempt.finish(ctx, "MISS_UNPLAYABLE", bundle.detail);
            return -1;
        }
        if (bundle.aspectRejected) {
            attempt.finish(ctx, "MISS_ASPECT", bundle.detail);
            return -1;
        }
        List<YouTubeOfficialVideoScorer.StreamFormat> ranked = bundle.ranked;
        if (ranked.isEmpty()) {
            retryAfterMs.put(key + "|" + quality, System.currentTimeMillis() + RETRY_BACKOFF_MS);
            attempt.finish(ctx, "TEMP_NO_STREAM", "all_filtered_or_av1");
            log(ctx, "TEMP(no_non_av1_stream) " + videoId);
            return 0;
        }

        if (token != YouTubeCanvasCache.currentGeneration()) {
            attempt.finish(ctx, "CANCEL", "gen_changed");
            return 0;
        }
        SbResult sb = ytSync ? fetchSponsorBlockSkips(videoId) : new SbResult(false, new ArrayList<>(), 0L);
        String skipsEncoded = YouTubeSyncMap.formatRanges(sb.skips);
        long durMs = bundle.origDurMs > 0L ? bundle.origDurMs : sb.origDurMs;

        boolean refreshedPlayer = false;
        String lastDetail = "";
        String refreshNote = "";
        int tries = Math.min(MAX_STREAM_ATTEMPTS, ranked.size());
        for (int i = 0; i < tries; i++) {
            if (token != YouTubeCanvasCache.currentGeneration()) {
                attempt.finish(ctx, "CANCEL", "gen_changed");
                return 0;
            }
            YouTubeOfficialVideoScorer.StreamFormat fmt = ranked.get(i);
            String cacheKey = YouTubeCanvasCache.makeCacheKey(videoId, fmt.itag, fmt.ext());
            if (cacheKey.isEmpty()) continue;

            YouTubeCanvasCache.DownloadResult dr = null;
            long[] rngPair = bundle.rangesByItag.get(fmt.itag);
            if ("webm".equals(fmt.ext()) && rngPair != null && fmt.contentLength > 0L && !sb.skips.isEmpty()) {
                dr = YouTubeCanvasCache.downloadTrimmedWebmBlocking(
                        ctx, cacheKey, fmt.url, fmt.contentLength, rngPair[1],
                        sb.skips, durMs, UA_VISIONOS, token);
                if (token != YouTubeCanvasCache.currentGeneration()) {
                    attempt.finish(ctx, "CANCEL", "during_trim_dl");
                    log(ctx, "CANCEL " + cacheKey + " bytes=" + dr.bytes + " after " + dr.elapsedMs + "ms");
                    return 0;
                }
                if (dr.trimFallback) {
                    dr = null;
                }
            }

            if (dr == null) {
                dr = YouTubeCanvasCache.downloadBlocking(
                        ctx, cacheKey, fmt.url, fmt.contentLength, UA_VISIONOS, token);
            }

            if (dr.ok) {
                YouTubeCanvasCache.deleteOtherQualities(ctx, videoId, cacheKey);
                for (int q = 0; q <= 2; q++) qualityChecked.remove(videoId + "|" + q);
                qualityChecked.add(videoId + "|" + quality);
                long finalDur = dr.origDurMs > 0L ? dr.origDurMs : durMs;
                YouTubeLookupStore.putHit(ctx, key, videoId, cacheKey, fmt.itag, fmt.label(),
                        author, verifiedTitle, skipsEncoded, dr.keptRanges, finalDur, sb.conclusive);
                retryAfterMs.remove(key + "|" + quality);
                boolean trimmed = dr.keptRanges != null && !dr.keptRanges.isEmpty();
                attempt.setStream(fmt.label(), fmt.width, fmt.height, dr.bytes, dr.elapsedMs,
                        trimmed, skipsEncoded, dr.detail);
                attempt.finish(ctx, "HIT", fmt.label());
                String extra = ("ok".equals(dr.detail) || "cached".equals(dr.detail)) ? "" : (", " + dr.detail);
                String sbNote = skipsEncoded.isEmpty() ? "" : (", sb=" + skipsEncoded);
                log(ctx, "HIT " + artist + " - " + title + " -> " + cacheKey
                        + " (" + fmt.label() + ", " + dr.bytes + "B, " + dr.elapsedMs + "ms" + extra + sbNote + ")");
                return 1;
            }
            if (token != YouTubeCanvasCache.currentGeneration()) {
                attempt.finish(ctx, "CANCEL", "during_dl");
                log(ctx, "CANCEL " + cacheKey + " bytes=" + dr.bytes + " after " + dr.elapsedMs + "ms");
                return 0;
            }
            lastDetail = fmt.label() + ":" + dr.detail;
            log(ctx, "DL_FAIL " + cacheKey + " (" + fmt.label() + ") " + dr.detail
                    + " bytes=" + dr.bytes + " after " + dr.elapsedMs + "ms");
            if (dr.permanentHttpFail && !refreshedPlayer) {
                refreshedPlayer = true;
                invalidateVisitorData();
                try {
                    FormatBundle fresh = requestRankedFormats(ctx, key, videoId, false, quality);
                    if (fresh != null && !fresh.tempError && !fresh.unplayable
                            && !fresh.aspectRejected && !fresh.ranked.isEmpty()) {
                        bundle = fresh;
                        ranked = fresh.ranked;
                        tries = Math.min(MAX_STREAM_ATTEMPTS, ranked.size());
                        i = -1;
                        log(ctx, "REFRESH_PLAYER " + videoId + " formats=" + ranked.size());
                        continue;
                    }
                    refreshNote = "refresh:" + (fresh == null ? "null"
                            : (fresh.aspectRejected ? "aspect:" + fresh.detail : fresh.detail));
                } catch (Exception e) {
                    refreshNote = "refresh_err:" + e.getClass().getSimpleName();
                    log(ctx, "REFRESH_ERR " + videoId + " :: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
            if (!dr.permanentHttpFail) break;
        }
        retryAfterMs.put(key + "|" + quality, System.currentTimeMillis() + RETRY_BACKOFF_MS);
        attempt.finish(ctx, "DL_FAIL", lastDetail + (refreshNote.isEmpty() ? "" : ";" + refreshNote));
        return 0;
    }

    private static SbResult fetchSponsorBlockSkips(String videoId) {
        HttpURLConnection conn = null;
        try {
            String cats = URLEncoder.encode("[\"music_offtopic\"]", StandardCharsets.UTF_8.name());
            conn = (HttpURLConnection) new URL(SB_URL + videoId + "&categories=" + cats).openConnection();
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(6_000);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("User-Agent", UA_WEB);
            int code = conn.getResponseCode();
            if (code == 404) return new SbResult(true, new ArrayList<>(), 0L);
            if (code != 200) return new SbResult(false, new ArrayList<>(), 0L);
            JSONArray arr = new JSONArray(readAll(conn.getInputStream()));
            List<long[]> raw = new ArrayList<>();
            long durMs = 0L;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (!"music_offtopic".equals(o.optString("category", ""))) continue;
                if (!"skip".equals(o.optString("actionType", ""))) continue;
                if (o.optInt("votes", 0) < 0) continue;
                JSONArray seg = o.optJSONArray("segment");
                if (seg == null || seg.length() < 2) continue;
                long a = Math.round(seg.optDouble(0, 0.0) * 1000.0);
                long b = Math.round(seg.optDouble(1, 0.0) * 1000.0);
                if (b - a >= 500L) raw.add(new long[]{a, b});
                long vd = Math.round(o.optDouble("videoDuration", 0.0) * 1000.0);
                if (vd > durMs) durMs = vd;
            }
            return new SbResult(true, YouTubeSyncMap.normalizeSkips(raw, 500L), durMs);
        } catch (Exception ignored) {
            return new SbResult(false, new ArrayList<>(), 0L);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static List<YouTubeOfficialVideoScorer.Candidate> searchWebVideos(String query)
            throws Exception {
        JSONObject client = new JSONObject()
                .put("clientName", "WEB")
                .put("clientVersion", "2.20250101.00.00")
                .put("hl", "en")
                .put("gl", "US");
        JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", client))
                .put("query", query);

        JSONObject data = postJson(WEB_SEARCH_URL, body, UA_WEB, false);
        List<YouTubeOfficialVideoScorer.Candidate> out = new ArrayList<>();
        collectWebRows(data, out);
        return out;
    }

    private static void collectWebRows(Object node, List<YouTubeOfficialVideoScorer.Candidate> out) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject vr = obj.optJSONObject("videoRenderer");
            if (vr != null) {
                String vid = vr.optString("videoId", "");
                if (!vid.isEmpty() && !isLiveNowBadge(vr.optJSONArray("badges"))) {
                    String title = textOf(vr.optJSONObject("title"));
                    String author = textOf(vr.optJSONObject("ownerText"));
                    if (author.isEmpty()) author = textOf(vr.optJSONObject("longBylineText"));
                    String durStr = textOf(vr.optJSONObject("lengthText"));
                    String viewStr = textOf(vr.optJSONObject("shortViewCountText"));
                    if (viewStr.isEmpty()) viewStr = textOf(vr.optJSONObject("viewCountText"));
                    YouTubeOfficialVideoScorer.Candidate cand = new YouTubeOfficialVideoScorer.Candidate(
                            vid, "WEB", title,
                            YouTubeOfficialVideoScorer.parseViews(viewStr),
                            YouTubeOfficialVideoScorer.parseDurationSeconds(durStr));
                    cand.author = author;
                    cand.rawTitle = title;
                    JSONArray badges = vr.optJSONArray("ownerBadges");
                    if (badges != null) {
                        for (int i = 0; i < badges.length(); i++) {
                            JSONObject b = badges.optJSONObject(i);
                            JSONObject mb = b == null ? null : b.optJSONObject("metadataBadgeRenderer");
                            String st = mb == null ? "" : mb.optString("style", "");
                            if ("BADGE_STYLE_TYPE_VERIFIED_ARTIST".equals(st)) cand.verifiedArtist = true;
                            else if ("BADGE_STYLE_TYPE_VERIFIED".equals(st)) cand.verifiedChannel = true;
                        }
                    }
                    out.add(cand);
                }
            }
            Iterator<String> it = obj.keys();
            while (it.hasNext()) collectWebRows(obj.opt(it.next()), out);
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) collectWebRows(arr.opt(i), out);
        }
    }

    private static boolean isLiveNowBadge(JSONArray badges) {
        if (badges == null) return false;
        for (int i = 0; i < badges.length(); i++) {
            JSONObject b = badges.optJSONObject(i);
            JSONObject mb = b == null ? null : b.optJSONObject("metadataBadgeRenderer");
            if (mb != null && "BADGE_STYLE_TYPE_LIVE_NOW".equals(mb.optString("style", ""))) {
                return true;
            }
        }
        return false;
    }

    private static String textOf(JSONObject node) {
        if (node == null) return "";
        if (node.has("simpleText")) return node.optString("simpleText", "").trim();
        JSONArray runs = node.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString().trim();
    }

    private static JSONObject visionOsClient() throws Exception {
        return new JSONObject()
                .put("clientName", "VISIONOS")
                .put("clientVersion", "1.02")
                .put("deviceMake", "Apple")
                .put("deviceModel", "RealityDevice17,1")
                .put("osName", "visionOS")
                .put("osVersion", "26.5.23O471")
                .put("hl", "en")
                .put("gl", "US");
    }

    private static synchronized String getVisitorData() {
        if (!cachedVisitorData.isEmpty() && System.currentTimeMillis() - cachedVisitorAtMs < VISITOR_TTL_MS) {
            return cachedVisitorData;
        }
        try {
            JSONObject body = new JSONObject().put("context", new JSONObject().put("client", visionOsClient()));
            JSONObject resp = postJson(VISITOR_URL, body, UA_VISIONOS, true);
            JSONObject rc = resp.optJSONObject("responseContext");
            String vd = rc == null ? "" : rc.optString("visitorData", "");
            if (!vd.isEmpty()) {
                cachedVisitorData = vd;
                cachedVisitorAtMs = System.currentTimeMillis();
            }
            return vd;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static synchronized void invalidateVisitorData() {
        cachedVisitorData = "";
        cachedVisitorAtMs = 0L;
    }

    private static JSONObject postJson(String url, JSONObject body, String ua, boolean visionOsHeaders)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(12_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", ua);
            if (visionOsHeaders) {
                conn.setRequestProperty("X-YouTube-Client-Name", "101");
                conn.setRequestProperty("X-YouTube-Client-Version", "1.02");
            } else {
                conn.setRequestProperty("Origin", "https://music.youtube.com");
            }
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("POST " + url + " HTTP " + code);
            try {
                return new JSONObject(readAll(conn.getInputStream()));
            } catch (Exception e) {
                throw new IOException("bad_json:" + e.getMessage(), e);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = input.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String genCpn() {
        char[] c = new char[16];
        for (int i = 0; i < c.length; i++) c[i] = CPN_ALPHABET.charAt(rng.nextInt(CPN_ALPHABET.length()));
        return new String(c);
    }

    private static synchronized void logAttempt(Context context, JSONObject rec) {
        if (context == null || rec == null) return;
        try {
            File dir = context.getFilesDir();
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "yt-attempts.jsonl");
            if (f.length() > 2L * 1024L * 1024L) {
                File bak = new File(dir, "yt-attempts.prev.jsonl");
                if (bak.exists()) bak.delete();
                f.renameTo(bak);
            }
            try (FileWriter fw = new FileWriter(f, true)) {
                fw.write(rec.toString());
                fw.write('\n');
            }
        } catch (Throwable ignored) { }
    }

    private static synchronized void log(Context context, String msg) {
        if (context == null) return;
        File file = new File(context.getCacheDir(), "yt-video-fetcher.txt");
        try (FileWriter w = new FileWriter(file, file.exists() && file.length() < 32768L)) {
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            w.write(ts + " " + msg + "\n");
        } catch (IOException ignored) { }
    }
}
