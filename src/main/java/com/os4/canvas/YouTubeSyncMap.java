// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Piecewise timeline mapper between Spotify track position and trimmed/full YouTube WebM position. */
final class YouTubeSyncMap {
    private YouTubeSyncMap() {}

    static List<long[]> parseRanges(String encoded) {
        List<long[]> out = new ArrayList<>();
        if (encoded == null || encoded.isEmpty()) return out;
        String[] parts = encoded.split(",");
        for (String part : parts) {
            int dash = part.indexOf('-');
            if (dash <= 0 || dash >= part.length() - 1) continue;
            try {
                long a = Long.parseLong(part.substring(0, dash).trim());
                long b = Long.parseLong(part.substring(dash + 1).trim());
                if (a >= 0L && b > a) out.add(new long[]{a, b});
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    static String formatRanges(List<long[]> ranges) {
        if (ranges == null || ranges.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (long[] r : ranges) {
            if (r == null || r.length < 2 || r[1] <= r[0]) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(r[0]).append('-').append(r[1]);
        }
        return sb.toString();
    }

    static List<long[]> mergeRanges(List<long[]> raw, long minLenMs) {
        List<long[]> filtered = new ArrayList<>();
        if (raw == null) return filtered;
        for (long[] r : raw) {
            if (r != null && r.length >= 2 && r[1] - r[0] >= minLenMs) {
                filtered.add(new long[]{Math.max(0L, r[0]), r[1]});
            }
        }
        filtered.sort(Comparator.comparingLong(a -> a[0]));
        List<long[]> merged = new ArrayList<>();
        for (long[] r : filtered) {
            if (merged.isEmpty()) {
                merged.add(r);
            } else {
                long[] last = merged.get(merged.size() - 1);
                if (r[0] <= last[1]) {
                    if (r[1] > last[1]) last[1] = r[1];
                } else {
                    merged.add(r);
                }
            }
        }
        return merged;
    }

    static List<long[]> complementRanges(long totalMs, List<long[]> skips) {
        List<long[]> out = new ArrayList<>();
        if (totalMs <= 0L) return out;
        long cursor = 0L;
        for (long[] s : mergeRanges(skips, 500L)) {
            long a = Math.max(0L, Math.min(totalMs, s[0]));
            long b = Math.max(0L, Math.min(totalMs, s[1]));
            if (a > cursor) out.add(new long[]{cursor, a});
            if (b > cursor) cursor = b;
        }
        if (cursor < totalMs) out.add(new long[]{cursor, totalMs});
        return out;
    }

    static List<long[]> normalizeSkips(List<long[]> raw, long minLenMs) {
        List<long[]> merged = mergeRanges(raw, minLenMs);
        if (!merged.isEmpty() && merged.get(0)[0] > 0L && merged.get(0)[0] <= 1500L) {
            merged.get(0)[0] = 0L;
        }
        return merged;
    }

    static long spotifyToFileMs(long spotifyPosMs, String skipsStr, String keptStr, long origDurMs) {
        if (spotifyPosMs < 0L) return 0L;
        List<long[]> skips = normalizeSkips(parseRanges(skipsStr), 500L);
        List<long[]> kept = mergeRanges(parseRanges(keptStr), 1L);

        long origMs;
        if (skips.isEmpty()) {
            origMs = spotifyPosMs;
        } else {
            long rem = spotifyPosMs;
            long cursor = 0L;
            long lastMusicEnd = -1L;
            origMs = -1L;
            for (long[] s : skips) {
                if (s[0] <= cursor) {
                    if (s[1] > cursor) cursor = s[1];
                    continue;
                }
                long musicLen = s[0] - cursor;
                lastMusicEnd = s[0];
                if (rem < musicLen) {
                    origMs = cursor + rem;
                    break;
                }
                rem -= musicLen;
                cursor = Math.max(cursor, s[1]);
            }
            if (origMs < 0L) {
                long[] lastSkip = skips.get(skips.size() - 1);
                boolean trailingOutro = origDurMs > 0L && lastSkip[1] >= origDurMs - 3000L;
                if (trailingOutro && lastMusicEnd >= 0L) {
                    origMs = lastMusicEnd;
                } else {
                    origMs = cursor + rem;
                }
            }
        }
        if (origDurMs > 0L && origMs > origDurMs) origMs = origDurMs;
        if (kept.isEmpty()) return origMs;

        long fileOff = 0L;
        for (long[] k : kept) {
            if (origMs < k[0]) return fileOff;
            if (origMs <= k[1]) return fileOff + (origMs - k[0]);
            fileOff += (k[1] - k[0]);
        }
        return Math.max(0L, fileOff - 1L);
    }
}
