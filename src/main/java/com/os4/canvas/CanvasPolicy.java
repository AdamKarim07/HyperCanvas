// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Lewewe (HyperCanvas, https://github.com/Lewewe/HyperCanvas)
package com.os4.canvas;

import android.media.MediaDescription;
import android.media.MediaMetadata;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Pattern;

/** Track identities and HTTPS media CDN URLs crossing the extension bridge. */
final class CanvasPolicy {
    private static final Pattern BRACKETS = Pattern.compile("\\s*\\[[^]]*]");
    private static final Pattern FEATURED = Pattern.compile("\\s*\\((?:feat\\.?|ft\\.?|featuring|with)\\b[^)]*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAREN_VER = Pattern.compile("\\s*\\((?:official\\s*)?(?:music\\s*)?(?:video|mv|lyrics?|audio|visualizer|live|remaster(?:ed)?|version|edit|mix|remix)[^)]*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH_VER = Pattern.compile("\\s*-\\s*(?:official\\s*)?(?:music\\s*)?(?:video|mv|lyrics?|audio|visualizer|live|remaster(?:ed)?|version|edit|mix|remix)\\b.*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern ARTIST_SEP = Pattern.compile("(?:\\s*,\\s*|\\s*&\\s*|\\s+\\u00d7\\s+|\\s+x\\s+|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b)", Pattern.CASE_INSENSITIVE);

    static boolean enabled(boolean requested, boolean blocked) { return requested && !blocked; }
    /** Keep a loaded session through buffering/seeking instead of rebuilding its scene. */
    static boolean acceptPlaybackState(int state, boolean currentSession) {
        return state == 2 || state == 3 || state == 4 || state == 5 || state == 6 || state == 8
                || currentSession && state != 7;
    }
    static java.util.LinkedHashSet<String> window(String current, String previous, String next,
                                                java.util.List<String> recent) {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        java.util.ArrayList<String> candidates = new java.util.ArrayList<>();
        java.util.Collections.addAll(candidates, current, previous, next);
        candidates.addAll(recent);
        for (String value : candidates) {
            String canonical = track(value);
            if (!canonical.isEmpty()) result.add(canonical);
            if (result.size() == 3) break;
        }
        return result;
    }
    static String track(String value) {
        if (value == null) return "";
        String id = value;
        if (value.startsWith("spotify:track:")) id = value.substring(14);
        else if (value.startsWith("https://open.spotify.com/track/")) {
            id = value.substring(31).split("[?#]", 2)[0];
        }
        return id.matches("[A-Za-z0-9]{22}") ? "spotify:track:" + id : "";
    }
    static String normalizeTitle(String raw) {
        if (raw == null) return "";
        String s = BRACKETS.matcher(raw).replaceAll("");
        s = FEATURED.matcher(s).replaceAll("");
        s = PAREN_VER.matcher(s).replaceAll("");
        s = DASH_VER.matcher(s).replaceAll("");
        s = SPACES.matcher(s).replaceAll(" ").trim();
        while (s.startsWith("-")) s = s.substring(1).trim();
        while (s.endsWith("-")) s = s.substring(0, s.length() - 1).trim();
        return SPACES.matcher(s).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }
    static String normalizeArtist(String raw) {
        if (raw == null) return "";
        String[] parts = ARTIST_SEP.split(raw, 2);
        String first = parts.length > 0 ? parts[0] : "";
        return SPACES.matcher(first).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }
    static String mochyTrack(MediaMetadata metadata) {
        if (metadata == null) return "";
        String mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (mediaId != null && !mediaId.trim().isEmpty()) return mochyId("id:" + mediaId.trim());
        String title = normalizeTitle(metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
        if (title.isEmpty()) return "";
        String artist = normalizeArtist(metadata.getString(MediaMetadata.METADATA_KEY_ARTIST));
        return mochyId("ta:" + title + "|" + artist);
    }
    static String mochyQueueTrack(MediaDescription desc) {
        if (desc == null) return "";
        String mediaId = desc.getMediaId();
        if (mediaId != null && !mediaId.trim().isEmpty()) return mochyId("id:" + mediaId.trim());
        CharSequence t = desc.getTitle(), s = desc.getSubtitle();
        String title = normalizeTitle(t == null ? null : t.toString());
        if (title.isEmpty()) return "";
        String artist = normalizeArtist(s == null ? null : s.toString());
        return mochyId("ta:" + title + "|" + artist);
    }
    private static String mochyId(String seed) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(36);
            sb.append("spotify:track:mc");
            for (int i = 0; i < 10; i++) {
                int b = hash[i] & 0xff;
                sb.append(Character.forDigit(b >>> 4, 16));
                sb.append(Character.forDigit(b & 0x0f, 16));
            }
            return sb.toString();
        } catch (Exception ignored) { return ""; }
    }
    static boolean video(String value) {
        if (value == null || value.length() > 4096) return false;
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            host = host.toLowerCase(Locale.ROOT);
            if (host.equals("localhost") || host.endsWith(".local") || host.endsWith(".internal")
                    || host.matches("[0-9.]+") || host.contains(":")) return false;
            if (host.equals("scdn.co") || host.endsWith(".scdn.co")
                    || host.equals("spotifycdn.com") || host.endsWith(".spotifycdn.com")
                    || host.equals("apple.com") || host.endsWith(".apple.com")
                    || host.equals("mzstatic.com") || host.endsWith(".mzstatic.com")
                    || host.equals("tidal.com") || host.endsWith(".tidal.com")
                    || host.equals("tidalhifi.com") || host.endsWith(".tidalhifi.com")
                    || host.equals("akamaized.net") || host.endsWith(".akamaized.net")
                    || host.equals("cloudfront.net") || host.endsWith(".cloudfront.net")) return true;
            String path = uri.getPath();
            if (path == null) return false;
            String lower = path.toLowerCase(Locale.ROOT);
            return lower.endsWith(".mp4") || lower.endsWith(".m3u8") || lower.endsWith(".m4s");
        } catch (Exception ignored) { return false; }
    }
}
