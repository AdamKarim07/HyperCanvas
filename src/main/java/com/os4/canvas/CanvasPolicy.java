// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;
import android.media.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

final class CanvasPolicy {
    private static final Pattern BRACKETS = Pattern.compile("\\s*\\[[^]]*]");
    private static final Pattern FEATURED = Pattern.compile("\\s*\\((?:feat\\.?|ft\\.?|featuring|with)\\b[^)]*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAREN_VER = Pattern.compile("\\s*\\((?:official\\s*)?(?:music\\s*)?(?:video|mv|lyrics?|audio|visualizer|live|remaster(?:ed)?|version|edit|mix|remix)[^)]*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH_VER = Pattern.compile("\\s*-\\s*(?:official\\s*)?(?:music\\s*)?(?:video|mv|lyrics?|audio|visualizer|live|remaster(?:ed)?|version|edit|mix|remix)\\b.*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern ARTIST_SEP = Pattern.compile("(?:\\s*,\\s*|\\s*&\\s*|\\s+\\u00d7\\s+|\\s+x\\s+|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b)", Pattern.CASE_INSENSITIVE);
    static boolean enabled(boolean req, boolean blk) { return req && !blk; }
    static boolean acceptPlaybackState(int state, boolean cur) {
        return state == 2 || state == 3 || state == 4 || state == 5 || state == 6 || state == 8 || cur && state != 7;
    }
    static LinkedHashSet<String> window(String cur, String prev, String next, List<String> recent) {
        LinkedHashSet<String> res = new LinkedHashSet<>();
        List<String> cand = new ArrayList<>();
        Collections.addAll(cand, cur, prev, next); cand.addAll(recent);
        for (String v : cand) { String c = track(v); if (!c.isEmpty()) res.add(c); if (res.size() == 3) break; }
        return res;
    }
    static boolean isApple(String t) { return t != null && t.startsWith("spotify:track:AM"); }
    static String appleKey(String title, String artist, String album, boolean tall, boolean sharp) {
        if (title == null || title.trim().isEmpty()) return "";
        String al = MotionArt.norm(album);
        String name = MotionArt.norm(MotionArt.firstArtist(artist)) + "|" + (al.isEmpty() ? "s:" + MotionArt.norm(title) : al)
                + (sharp ? "|sharp" : tall ? "|tall" : "");
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(name.getBytes("UTF-8"));
            StringBuilder id = new StringBuilder("spotify:track:AM");
            for (int i = 0; i < 10; i++) id.append(String.format(Locale.ROOT, "%02x", h[i] & 255));
            return id.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static String track(String v) {
        if (v == null) return "";
        String id = v.startsWith("spotify:track:") ? v.substring(14)
                : v.startsWith("https://open.spotify.com/track/") ? v.substring(31).split("[?#]", 2)[0] : v;
        return id.matches("[A-Za-z0-9]{22}") ? "spotify:track:" + id : "";
    }
    static String normalizeTitle(String raw) {
        if (raw == null) return "";
        String s = DASH_VER.matcher(PAREN_VER.matcher(FEATURED.matcher(BRACKETS.matcher(raw).replaceAll("")).replaceAll("")).replaceAll("")).replaceAll("");
        s = SPACES.matcher(s).replaceAll(" ").trim();
        while (s.startsWith("-")) s = s.substring(1).trim();
        while (s.endsWith("-")) s = s.substring(0, s.length() - 1).trim();
        return s.toLowerCase(Locale.ROOT);
    }
    static String normalizeArtist(String raw) {
        if (raw == null) return "";
        return SPACES.matcher(ARTIST_SEP.split(raw, 2)[0]).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }
    static String mochyTrack(MediaMetadata m) {
        if (m == null) return "";
        String id = m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (id != null && !id.trim().isEmpty()) return mochyId("id:" + id.trim());
        String t = normalizeTitle(m.getString(MediaMetadata.METADATA_KEY_TITLE));
        return t.isEmpty() ? "" : mochyId("ta:" + t + "|" + normalizeArtist(m.getString(MediaMetadata.METADATA_KEY_ARTIST)));
    }
    static String mochyQueueTrack(MediaDescription d) {
        if (d == null) return "";
        String id = d.getMediaId();
        if (id != null && !id.trim().isEmpty()) return mochyId("id:" + id.trim());
        String t = normalizeTitle(d.getTitle() == null ? null : d.getTitle().toString());
        return t.isEmpty() ? "" : mochyId("ta:" + t + "|" + normalizeArtist(d.getSubtitle() == null ? null : d.getSubtitle().toString()));
    }
    private static String mochyId(String seed) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("spotify:track:mc");
            for (int i = 0; i < 10; i++) sb.append(String.format(Locale.ROOT, "%02x", h[i] & 255));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }
    static boolean video(String v) {
        if (v == null || v.length() > 4096) return false;
        try {
            URI u = new URI(v); String h = u.getHost();
            if (!"https".equals(u.getScheme()) || h == null || u.getUserInfo() != null || (u.getPort() != -1 && u.getPort() != 443)) return false;
            h = h.toLowerCase(Locale.ROOT);
            return h.equals("scdn.co") || h.endsWith(".scdn.co") || h.equals("spotifycdn.com") || h.endsWith(".spotifycdn.com");
        } catch (Exception e) { return false; }
    }
    static String[] canvas(Object msg) throws IllegalAccessException {
        String track = "", url = null;
        for (java.lang.reflect.Field f : msg.getClass().getDeclaredFields()) {
            if (f.getType() != String.class || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true); String val = (String) f.get(msg);
            if (val == null) continue;
            if (val.startsWith("spotify:track:")) track = track(val);
            else if (video(val) && val.contains(".mp4")) url = val;
        }
        return track.isEmpty() || url == null ? null : new String[]{track, url};
    }
}
