// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolves Apple Music animated artwork (Tall/Square) and caches local MP4 files into AppleCanvasCache. */
final class AppleCanvasFetcher {
    static final int SHAPE_TALL_FIRST = 0;
    static final int SHAPE_SQUARE_ONLY = 1;
    static final int SHAPE_TALL_ONLY = 2;

    static final int QUALITY_LIGHT = 0;
    static final int QUALITY_BALANCED = 1;
    static final int QUALITY_BEST = 2;

    private static final String BOIDU_BASE = "https://artwork.boidu.dev/";
    private static final String M8TEC_BASE = "https://artwork.m8tec.top/api/v1/artwork/search";
    private static final String ITUNES_BASE = "https://itunes.apple.com/search";

    private static final Pattern EDITION_PAREN = Pattern.compile(
            "\\s*\\((?:deluxe|expanded|complete|super\\s*deluxe|special|anniversary|explicit|clean|bonus|collector|platinum|standard|remaster(?:ed)?|edition|version)[^)]*\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EDITION_BRACKET = Pattern.compile(
            "\\s*\\[(?:deluxe|expanded|complete|explicit|clean|bonus|remaster(?:ed)?|edition)[^]]*]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern M3U8_IN_HTML = Pattern.compile("https://mvod\\.itunes\\.apple\\.com/[^\"\\\\<>\\s]+\\.m3u8");
    private static final Pattern RES_ATTR = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern AVG_BW_ATTR = Pattern.compile("AVERAGE-BANDWIDTH=(\\d+)");
    private static final Pattern BW_ATTR = Pattern.compile("(?:^|,)BANDWIDTH=(\\d+)");
    private static final Pattern RANGE_ATTR = Pattern.compile("VIDEO-RANGE=([^,\\s]+)");
    private static final Pattern CODECS_ATTR = Pattern.compile("CODECS=\"([^\"]+)\"");
    private static final Pattern MAP_URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");

    private static final ExecutorService executor = Executors.newFixedThreadPool(2);
    private static final Set<String> inFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final class LookupResult {
        final String tallUrl;
        final String squareUrl;
        final boolean networkError;

        LookupResult(String tallUrl, String squareUrl, boolean networkError) {
            this.tallUrl = tallUrl == null ? "" : tallUrl;
            this.squareUrl = squareUrl == null ? "" : squareUrl;
            this.networkError = networkError;
        }

        boolean found() { return !tallUrl.isEmpty() || !squareUrl.isEmpty(); }
    }

    private static final class Variant {
        final String url;
        final int width;
        final int height;
        final long bandwidth;
        final boolean hdr;
        final boolean avc;

        Variant(String url, int width, int height, long bandwidth, boolean hdr, boolean avc) {
            this.url = url;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.hdr = hdr;
            this.avc = avc;
        }

        int maxSide() { return Math.max(width, height); }
    }

    static String normalizeAlbum(String raw) {
        if (raw == null) return "";
        String s = EDITION_BRACKET.matcher(raw).replaceAll("");
        s = EDITION_PAREN.matcher(s).replaceAll("");
        return s.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static String cleanDisplayAlbum(String raw) {
        if (raw == null) return "";
        String s = EDITION_BRACKET.matcher(raw).replaceAll("");
        s = EDITION_PAREN.matcher(s).replaceAll("");
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String trackKey(String title, String artist, String album) {
        String a = CanvasPolicy.normalizeArtist(artist);
        String t = CanvasPolicy.normalizeTitle(title);
        String al = normalizeAlbum(album);
        if (a.isEmpty() && t.isEmpty() && al.isEmpty()) return "";
        return "trk:" + a + "|" + al + "|" + t;
    }

    private static String albumKey(String artist, String album) {
        String a = CanvasPolicy.normalizeArtist(artist);
        String al = normalizeAlbum(album);
        if (a.isEmpty() || al.isEmpty()) return "";
        if (al.contains("greatest hits") || al.contains("various artists") || al.equals("single")) return "";
        return "alb:" + a + "|" + al;
    }

    private static String pickMasterUrl(String tallUrl, String squareUrl, int shapeMode) {
        if (shapeMode == SHAPE_SQUARE_ONLY) return squareUrl;
        if (shapeMode == SHAPE_TALL_ONLY) return tallUrl;
        return !tallUrl.isEmpty() ? tallUrl : squareUrl;
    }

    /** Fast local-only lookup (zero network). Returns assetKey if the chosen MP4 is already on disk. */
    static String findCachedAssetKey(Context context, String title, String artist, String album,
                                     int shapeMode, int qualityMode) {
        AppleLookupStore.Entry entry = lookupStored(context, title, artist, album);
        if (entry == null || !entry.hasMedia()) return "";
        String master = pickMasterUrl(entry.tallUrl, entry.squareUrl, shapeMode);
        if (master.isEmpty()) return "";
        String key = AppleCanvasCache.assetKey(master, qualityMode);
        File f = AppleCanvasCache.file(context, key);
        return (f != null && f.isFile()) ? key : "";
    }

    /** Returns true if we already verified this track has no Apple Motion Art (within TTL). */
    static boolean isKnownMiss(Context context, String title, String artist, String album, int shapeMode) {
        AppleLookupStore.Entry entry = lookupStored(context, title, artist, album);
        if (entry == null) return false;
        if ("none".equals(entry.status)) return true;
        return pickMasterUrl(entry.tallUrl, entry.squareUrl, shapeMode).isEmpty();
    }

    private static AppleLookupStore.Entry lookupStored(Context context, String title, String artist, String album) {
        String ak = albumKey(artist, album);
        if (!ak.isEmpty()) {
            AppleLookupStore.Entry albEntry = AppleLookupStore.get(context, ak);
            if (albEntry != null && albEntry.hasMedia()) return albEntry;
        }
        String tk = trackKey(title, artist, album);
        return tk.isEmpty() ? null : AppleLookupStore.get(context, tk);
    }

    static void resolveAsync(Context context, String title, String artist, String album,
                             int shapeMode, int qualityMode) {
        if (context == null) return;
        String tk = trackKey(title, artist, album);
        if (tk.isEmpty()) return;
        String ak = albumKey(artist, album);
        String flightKey = tk + "|s" + shapeMode + "|q" + qualityMode;
        if (!inFlight.add(flightKey)) return;

        Context appCtx = context.getApplicationContext();
        executor.execute(() -> {
            try {
                AppleLookupStore.Entry existing = lookupStored(appCtx, title, artist, album);
                String tall = "";
                String square = "";
                if (existing != null) {
                    if ("none".equals(existing.status)) return;
                    tall = existing.tallUrl;
                    square = existing.squareUrl;
                } else {
                    LookupResult res = resolveNetwork(appCtx, title, artist, album);
                    if (res.found()) {
                        tall = res.tallUrl;
                        square = res.squareUrl;
                        AppleLookupStore.putHit(appCtx, tk, ak, tall, square);
                    } else if (!res.networkError) {
                        AppleLookupStore.putMiss(appCtx, tk);
                        log(appCtx, "miss " + tk);
                        appCtx.getContentResolver().notifyChange(CanvasProvider.URI, null);
                        return;
                    } else {
                        return;
                    }
                }

                String chosenMaster = pickMasterUrl(tall, square, shapeMode);
                if (chosenMaster.isEmpty()) {
                    appCtx.getContentResolver().notifyChange(CanvasProvider.URI, null);
                    return;
                }
                String assetKey = AppleCanvasCache.assetKey(chosenMaster, qualityMode);
                File cached = AppleCanvasCache.file(appCtx, assetKey);
                if (cached != null && cached.isFile()) {
                    AppleCanvasCache.touch(cached);
                    appCtx.getContentResolver().notifyChange(CanvasProvider.URI, null);
                    return;
                }

                Variant chosen = selectVariantFromMaster(chosenMaster, qualityMode);
                if (chosen == null) {
                    log(appCtx, "no playable variant in master for " + tk);
                    return;
                }
                List<String> segments = extractSegmentsFromVariant(chosen.url);
                if (segments.isEmpty()) {
                    log(appCtx, "no mp4 segments in variant for " + tk);
                    return;
                }
                String label = chosen.width + "x" + chosen.height + (chosen.avc ? " avc1" : " hvc1");
                if (AppleCanvasCache.downloadBlocking(appCtx, assetKey, segments, label)) {
                    for (int q = 0; q <= 2; q++) {
                        if (q == qualityMode) continue;
                        File old = AppleCanvasCache.file(appCtx, AppleCanvasCache.assetKey(chosenMaster, q));
                        if (old != null && old.isFile()) old.delete();
                    }
                }
            } catch (Throwable t) {
                log(appCtx, "error " + tk + ": " + t.getClass().getSimpleName() + " " + t.getMessage());
            } finally {
                inFlight.remove(flightKey);
            }
        });
    }

    private static LookupResult resolveNetwork(Context context, String title, String artist, String album) {
        String cleanTitle = title == null ? "" : title.trim();
        String cleanArtist = artist == null ? "" : artist.trim();
        String cleanAlbum = cleanDisplayAlbum(album);
        boolean anySuccessHttp = false;

        // Tier 1: artwork.boidu.dev
        try {
            LookupResult r = queryBoidu(cleanTitle, cleanArtist, cleanAlbum);
            anySuccessHttp = anySuccessHttp || !r.networkError;
            if (r.found()) {
                log(context, "hit boidu " + cleanArtist + " - " + cleanTitle
                        + " tall=" + (!r.tallUrl.isEmpty()) + " sq=" + (!r.squareUrl.isEmpty()));
                return r;
            }
        } catch (Exception ignored) { }

        // Tier 2: artwork.m8tec.top
        if (!cleanArtist.isEmpty() && (!cleanAlbum.isEmpty() || !cleanTitle.isEmpty())) {
            try {
                LookupResult r = queryM8tec(cleanArtist, !cleanAlbum.isEmpty() ? cleanAlbum : cleanTitle);
                anySuccessHttp = anySuccessHttp || !r.networkError;
                if (r.found()) {
                    log(context, "hit m8tec " + cleanArtist + " - " + (!cleanAlbum.isEmpty() ? cleanAlbum : cleanTitle)
                            + " tall=" + (!r.tallUrl.isEmpty()) + " sq=" + (!r.squareUrl.isEmpty()));
                    return r;
                }
            } catch (Exception ignored) { }
        }

        // Tier 3: Direct iTunes Search + music.apple.com page scrape
        if (!cleanArtist.isEmpty() && (!cleanAlbum.isEmpty() || !cleanTitle.isEmpty())) {
            try {
                LookupResult r = queryAppleDirect(cleanArtist, !cleanAlbum.isEmpty() ? cleanAlbum : cleanTitle);
                anySuccessHttp = anySuccessHttp || !r.networkError;
                if (r.found()) {
                    log(context, "hit apple-direct " + cleanArtist + " - " + (!cleanAlbum.isEmpty() ? cleanAlbum : cleanTitle)
                            + " tall=" + (!r.tallUrl.isEmpty()) + " sq=" + (!r.squareUrl.isEmpty()));
                    return r;
                }
            } catch (Exception ignored) { }
        }

        return new LookupResult("", "", !anySuccessHttp);
    }

    private static LookupResult queryBoidu(String title, String artist, String album) {
        StringBuilder sb = new StringBuilder(BOIDU_BASE).append("?s=").append(enc(title))
                .append("&a=").append(enc(artist));
        if (!album.isEmpty()) sb.append("&al=").append(enc(album));
        HttpReply rep = httpGetText(sb.toString(), 65536);
        if (rep.code == 0 || rep.code >= 500 || rep.code == 429) return new LookupResult("", "", true);
        if (rep.code != 200 || rep.body == null) return new LookupResult("", "", false);
        try {
            JSONObject obj = new JSONObject(rep.body);
            String tall = validM3u8(obj.optString("animatedVertical", ""));
            String sq = validM3u8(obj.optString("animated", ""));
            return new LookupResult(tall, sq, false);
        } catch (Exception e) {
            return new LookupResult("", "", false);
        }
    }

    private static LookupResult queryM8tec(String artist, String album) {
        String url = M8TEC_BASE + "?artist=" + enc(artist) + "&album=" + enc(album);
        HttpReply rep = httpGetText(url, 65536);
        if (rep.code == 0 || rep.code >= 500 || rep.code == 429) return new LookupResult("", "", true);
        if (rep.code != 200 || rep.body == null) return new LookupResult("", "", false);
        try {
            JSONObject obj = new JSONObject(rep.body);
            String tall = validM3u8(obj.optString("url_tall", ""));
            String sq = validM3u8(obj.optString("url", ""));
            return new LookupResult(tall, sq, false);
        } catch (Exception e) {
            return new LookupResult("", "", false);
        }
    }

    private static LookupResult queryAppleDirect(String artist, String album) {
        String term = (artist + " " + album).trim();
        String searchUrl = ITUNES_BASE + "?media=music&entity=album&limit=5&term=" + enc(term);
        HttpReply searchRep = httpGetText(searchUrl, 131072);
        if (searchRep.code == 0 || searchRep.code >= 500 || searchRep.code == 429) return new LookupResult("", "", true);
        if (searchRep.code != 200 || searchRep.body == null) return new LookupResult("", "", false);

        String albumUrl = "";
        try {
            JSONArray results = new JSONObject(searchRep.body).optJSONArray("results");
            String normArtist = CanvasPolicy.normalizeArtist(artist);
            String normAlbum = normalizeAlbum(album);
            if (results != null) {
                for (int i = 0; i < results.length(); i++) {
                    JSONObject item = results.optJSONObject(i);
                    if (item == null) continue;
                    String candArtist = CanvasPolicy.normalizeArtist(item.optString("artistName", ""));
                    String candAlbum = normalizeAlbum(item.optString("collectionName", ""));
                    String viewUrl = item.optString("collectionViewUrl", "");
                    if (viewUrl.isEmpty()) continue;
                    boolean artistOk = normArtist.isEmpty() || candArtist.contains(normArtist) || normArtist.contains(candArtist);
                    boolean albumOk = normAlbum.isEmpty() || candAlbum.contains(normAlbum) || normAlbum.contains(candAlbum);
                    if (artistOk && albumOk) { albumUrl = viewUrl; break; }
                    if (albumUrl.isEmpty() && artistOk) albumUrl = viewUrl;
                }
            }
        } catch (Exception ignored) { }

        if (albumUrl.isEmpty()) return new LookupResult("", "", false);

        HttpReply pageRep = httpGetText(albumUrl, 524288);
        if (pageRep.code == 0 || pageRep.code >= 500 || pageRep.code == 429) return new LookupResult("", "", true);
        if (pageRep.code != 200 || pageRep.body == null) return new LookupResult("", "", false);

        LinkedHashSet<String> found = new LinkedHashSet<>();
        Matcher m = M3U8_IN_HTML.matcher(pageRep.body);
        while (m.find() && found.size() < 4) {
            String u = validM3u8(m.group());
            if (!u.isEmpty()) found.add(u);
        }
        if (found.isEmpty()) return new LookupResult("", "", false);

        String tall = "";
        String square = "";
        for (String master : found) {
            int orient = classifyMasterOrientation(master);
            if (orient > 0 && tall.isEmpty()) tall = master;
            else if (orient == 0 && square.isEmpty()) square = master;
            else if (square.isEmpty()) square = master;
            else if (tall.isEmpty()) tall = master;
        }
        return new LookupResult(tall, square, false);
    }

    /** Returns 1 for portrait/tall, 0 for square/landscape, -1 if unreadable. */
    private static int classifyMasterOrientation(String masterUrl) {
        HttpReply rep = httpGetText(masterUrl, 131072);
        if (rep.code != 200 || rep.body == null) return -1;
        Matcher m = RES_ATTR.matcher(rep.body);
        if (m.find()) {
            int w = parseIntSafe(m.group(1));
            int h = parseIntSafe(m.group(2));
            if (w > 0 && h > 0) return h > w ? 1 : 0;
        }
        return -1;
    }

    private static Variant selectVariantFromMaster(String masterUrl, int qualityMode) {
        HttpReply rep = httpGetText(masterUrl, 262144);
        if (rep.code != 200 || rep.body == null) return null;

        List<Variant> all = new ArrayList<>();
        String[] lines = rep.body.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
            String nextUrl = "";
            for (int j = i + 1; j < lines.length; j++) {
                String cand = lines[j].trim();
                if (cand.isEmpty() || cand.startsWith("#")) continue;
                nextUrl = cand;
                i = j;
                break;
            }
            if (nextUrl.isEmpty() || nextUrl.contains("trickPlay") || nextUrl.contains("iframes")) continue;
            String absUrl;
            try { absUrl = new URL(new URL(masterUrl), nextUrl).toString(); }
            catch (Exception ignored) { continue; }
            if (!AppleCanvasCache.isAppleMediaUrl(absUrl)) continue;

            Matcher rm = RES_ATTR.matcher(line);
            int w = 0, h = 0;
            if (rm.find()) { w = parseIntSafe(rm.group(1)); h = parseIntSafe(rm.group(2)); }
            long bw = 0;
            Matcher abm = AVG_BW_ATTR.matcher(line);
            if (abm.find()) bw = parseLongSafe(abm.group(1));
            if (bw == 0) {
                Matcher bm = BW_ATTR.matcher(line);
                if (bm.find()) bw = parseLongSafe(bm.group(1));
            }
            Matcher rng = RANGE_ATTR.matcher(line);
            String range = rng.find() ? rng.group(1).toUpperCase(Locale.ROOT) : "SDR";
            boolean hdr = range.contains("PQ") || range.contains("HLG") || range.contains("HDR")
                    || absUrl.toLowerCase(Locale.ROOT).contains("_hdr_");
            Matcher cm = CODECS_ATTR.matcher(line);
            String codecs = cm.find() ? cm.group(1).toLowerCase(Locale.ROOT) : "";
            boolean avc = codecs.contains("avc1") || (!codecs.contains("hvc1") && !codecs.contains("hev1"));
            all.add(new Variant(absUrl, w, h, bw, hdr, avc));
        }
        if (all.isEmpty()) return null;

        // Prefer SDR streams so MediaPlayer never renders washed-out HDR colors.
        List<Variant> pool = new ArrayList<>();
        for (Variant v : all) if (!v.hdr) pool.add(v);
        if (pool.isEmpty()) pool = all;

        // Prefer H.264 (avc1) for universal MediaPlayer hardware decode compatibility.
        List<Variant> avcPool = new ArrayList<>();
        for (Variant v : pool) if (v.avc) avcPool.add(v);
        List<Variant> preferred = avcPool.isEmpty() ? pool : avcPool;

        if (qualityMode == QUALITY_LIGHT) {
            Variant best = pickMaxUnder(preferred, 660, 1_800_000L);
            if (best == null) best = pickClosest(preferred, 486, 1_200_000L);
            return best;
        } else if (qualityMode == QUALITY_BEST) {
            Variant best = pickMaxUnder(pool, 2200, 12_000_000L);
            if (best == null) best = pickMaxUnder(pool, 4096, Long.MAX_VALUE);
            return best;
        } else {
            // QUALITY_BALANCED (default): crisp 768p-1080p SDR (~2-5 MB)
            Variant best = pickMaxUnder(preferred, 1120, 3_500_000L);
            if (best == null) best = pickMaxUnder(pool, 1120, 3_500_000L);
            if (best == null) best = pickClosest(preferred, 960, 2_800_000L);
            return best;
        }
    }

    private static Variant pickMaxUnder(List<Variant> list, int maxSideCap, long maxBw) {
        Variant best = null;
        for (Variant v : list) {
            int side = v.maxSide();
            if (side > maxSideCap) continue;
            if (v.bandwidth > 0 && v.bandwidth > maxBw) continue;
            if (best == null
                    || side > best.maxSide()
                    || (side == best.maxSide() && v.avc && !best.avc)
                    || (side == best.maxSide() && v.avc == best.avc && v.bandwidth > best.bandwidth)) {
                best = v;
            }
        }
        return best;
    }

    private static Variant pickClosest(List<Variant> list, int targetSide, long targetBw) {
        Variant best = null;
        long bestDist = Long.MAX_VALUE;
        for (Variant v : list) {
            long dist = Math.abs(v.maxSide() - targetSide) * 1000L
                    + Math.abs(v.bandwidth - targetBw) / 10_000L
                    + (v.avc ? 0L : 50_000L);
            if (dist < bestDist) { bestDist = dist; best = v; }
        }
        return best;
    }

    private static List<String> extractSegmentsFromVariant(String variantUrl) {
        HttpReply rep = httpGetText(variantUrl, 131072);
        if (rep.code != 200 || rep.body == null) return Collections.emptyList();
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        String[] lines = rep.body.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MAP:")) {
                Matcher m = MAP_URI_ATTR.matcher(line);
                if (m.find()) addResolved(ordered, variantUrl, m.group(1));
            } else if (!line.startsWith("#")) {
                addResolved(ordered, variantUrl, line);
            }
        }
        return new ArrayList<>(ordered);
    }

    private static void addResolved(Set<String> out, String baseUrl, String rel) {
        try {
            String abs = new URL(new URL(baseUrl), rel).toString();
            if (AppleCanvasCache.isAppleMediaUrl(abs)) out.add(abs);
        } catch (Exception ignored) { }
    }

    private static String validM3u8(String value) {
        if (value == null) return "";
        String s = value.trim();
        return (s.endsWith(".m3u8") && AppleCanvasCache.isAppleMediaUrl(s)) ? s : "";
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); }
        catch (Exception e) { return ""; }
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0L; }
    }

    private static final class HttpReply {
        final int code;
        final String body;
        HttpReply(int code, String body) { this.code = code; this.body = body; }
    }

    private static HttpReply httpGetText(String startUrl, int maxBytes) {
        String url = startUrl;
        for (int hops = 0; hops <= 4; hops++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(7000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("Connection", "close");
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) HyperCanvas");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) return new HttpReply(code, null);
                    url = new URL(new URL(url), loc).toString();
                    continue;
                }
                if (code != 200) {
                    conn.disconnect();
                    return new HttpReply(code, null);
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int read, total = 0;
                try (InputStream in = conn.getInputStream()) {
                    while ((read = in.read(buf)) != -1 && total < maxBytes) {
                        int take = Math.min(read, maxBytes - total);
                        out.write(buf, 0, take);
                        total += take;
                    }
                }
                conn.disconnect();
                return new HttpReply(200, out.toString("UTF-8"));
            } catch (Exception e) {
                if (conn != null) conn.disconnect();
                return new HttpReply(0, null);
            }
        }
        return new HttpReply(307, null);
    }

    static synchronized void log(Context context, String message) {
        if (context == null) return;
        File file = new File(context.getCacheDir(), "apple-fetcher.txt");
        try (FileWriter writer = new FileWriter(file, file.length() < 32768)) {
            writer.write(System.currentTimeMillis() + " " + message + "\n");
        } catch (IOException ignored) { }
    }
}
