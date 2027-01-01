// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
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
        Collections.addAll(cand, cur, prev, next);
        cand.addAll(recent);
        for (String v : cand) {
            String c = track(v);
            if (!c.isEmpty()) res.add(c);
            if (res.size() == 3) break;
        }
        return res;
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

    static boolean video(String v) {
        if (v == null || v.length() > 4096) return false;
        try {
            URI u = new URI(v);
            String h = u.getHost();
            if (!"https".equals(u.getScheme()) || h == null || u.getUserInfo() != null || (u.getPort() != -1 && u.getPort() != 443)) return false;
            h = h.toLowerCase(Locale.ROOT);
            return h.equals("scdn.co") || h.endsWith(".scdn.co") || h.equals("spotifycdn.com") || h.endsWith(".spotifycdn.com");
        } catch (Exception e) { return false; }
    }

    static String[] canvas(Object msg) throws IllegalAccessException {
        return canvas(msg, false);
    }

    /** Extracts {track, url} by content; when strip is true, clears video URL fields so Spotify skips its own download. */
    static String[] canvas(Object msg, boolean strip) throws IllegalAccessException {
        String track = "", url = null;
        List<Field> videoFields = strip ? new ArrayList<>(2) : null;
        for (Field f : msg.getClass().getDeclaredFields()) {
            if (f.getType() != String.class || Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            String val = (String) f.get(msg);
            if (val == null) continue;
            if (val.startsWith("spotify:track:")) {
                track = track(val);
            } else if (video(val) && isVideoPath(val)) {
                if (url == null) url = val;
                if (videoFields != null) videoFields.add(f);
            }
        }
        if (strip && videoFields != null && !videoFields.isEmpty()) {
            for (Field vf : videoFields) vf.set(msg, "");
        }
        return track.isEmpty() || url == null ? null : new String[]{track, url};
    }

    private static boolean isVideoPath(String val) {
        String lower = val.toLowerCase(Locale.ROOT);
        int cut = lower.indexOf('?');
        String path = cut >= 0 ? lower.substring(0, cut) : lower;
        if (path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".webm")) return true;
        return lower.startsWith("https://canvaz.scdn.co/")
                && !path.endsWith(".jpg") && !path.endsWith(".jpeg")
                && !path.endsWith(".png") && !path.endsWith(".webp");
    }
}
