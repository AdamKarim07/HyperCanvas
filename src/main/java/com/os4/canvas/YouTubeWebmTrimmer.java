// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Lossless DASH VP9 WebM byte-range planner and Cluster/Cues rewriter (zero re-encoding). */
final class YouTubeWebmTrimmer {
    private static final long ID_EBML = 0x1a45dfa3L;
    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_INFO = 0x1549a966L;
    private static final long ID_TIMECODE_SCALE = 0x2ad7b1L;
    private static final long ID_DURATION = 0x4489L;
    private static final long ID_TRACKS = 0x1654ae6bL;
    private static final long ID_CUES = 0x1c53bb6bL;
    private static final long ID_CUE_POINT = 0xbbL;
    private static final long ID_CUE_TIME = 0xb3L;
    private static final long ID_CUE_TRACK_POSITIONS = 0xb7L;
    private static final long ID_CUE_TRACK = 0xf7L;
    private static final long ID_CUE_CLUSTER_POSITION = 0xf1L;
    private static final long ID_CLUSTER = 0x1f43b675L;
    private static final long ID_CLUSTER_TIMECODE = 0xe7L;
    private static final long ID_SIMPLE_BLOCK = 0xa3L;
    private static final long ID_BLOCK_GROUP = 0xa0L;
    private static final long MIN_SAVED_BYTES = 262_144L;

    private YouTubeWebmTrimmer() {}

    static final class Cue {
        final long timeUnits;
        final long timeMs;
        final long fileOffset;
        final int trackNo;

        Cue(long timeUnits, long timeMs, long fileOffset, int trackNo) {
            this.timeUnits = timeUnits;
            this.timeMs = timeMs;
            this.fileOffset = fileOffset;
            this.trackNo = trackNo;
        }
    }

    static final class Header {
        final byte[] ebmlElem;
        final byte[] infoElem;
        final byte[] tracksElem;
        final long timecodeScaleNs;
        final long origDurationUnits;
        final long origDurationMs;
        final int videoTrackNo;
        final List<Cue> cues;

        Header(byte[] ebmlElem, byte[] infoElem, byte[] tracksElem,
               long timecodeScaleNs, long origDurationUnits, int videoTrackNo, List<Cue> cues) {
            this.ebmlElem = ebmlElem;
            this.infoElem = infoElem;
            this.tracksElem = tracksElem;
            this.timecodeScaleNs = timecodeScaleNs;
            this.origDurationUnits = origDurationUnits;
            this.origDurationMs = unitsToMs(origDurationUnits, timecodeScaleNs);
            this.videoTrackNo = videoTrackNo;
            this.cues = cues;
        }
    }

    static final class KeepRun {
        final int firstCue;
        final int lastCue;
        final long startByte;
        final long endByte;
        final long origStartUnits;
        final long origEndUnits;
        final long fileStartUnits;
        final long origStartMs;
        final long origEndMs;

        KeepRun(int firstCue, int lastCue, long startByte, long endByte,
                long origStartUnits, long origEndUnits, long fileStartUnits, long tscaleNs) {
            this.firstCue = firstCue;
            this.lastCue = lastCue;
            this.startByte = startByte;
            this.endByte = endByte;
            this.origStartUnits = origStartUnits;
            this.origEndUnits = origEndUnits;
            this.fileStartUnits = fileStartUnits;
            this.origStartMs = unitsToMs(origStartUnits, tscaleNs);
            this.origEndMs = unitsToMs(origEndUnits, tscaleNs);
        }

        long byteLen() {
            return endByte - startByte;
        }
    }

    static final class Plan {
        final Header header;
        final List<KeepRun> runs;
        final int totalClusters;
        final long totalKeptUnits;
        final long estimatedBytes;
        final long origTotalBytes;

        Plan(Header header, List<KeepRun> runs, int totalClusters, long totalKeptUnits,
             long estimatedBytes, long origTotalBytes) {
            this.header = header;
            this.runs = runs;
            this.totalClusters = totalClusters;
            this.totalKeptUnits = totalKeptUnits;
            this.estimatedBytes = estimatedBytes;
            this.origTotalBytes = origTotalBytes;
        }

        String keptRangesEncoded() {
            List<long[]> list = new ArrayList<>(runs.size());
            for (KeepRun r : runs) list.add(new long[]{r.origStartMs, r.origEndMs});
            return YouTubeSyncMap.formatRanges(list);
        }
    }

    private static final class Vint {
        final long val;
        final int next;
        final boolean unknown;
        Vint(long val, int next, boolean unknown) {
            this.val = val;
            this.next = next;
            this.unknown = unknown;
        }
    }

    private static long unitsToMs(long units, long tscaleNs) {
        if (units <= 0L || tscaleNs <= 0L) return 0L;
        return (long) ((units * (double) tscaleNs) / 1_000_000.0);
    }

    private static Vint readVint(byte[] b, int pos, int limit, boolean isId) {
        if (pos >= limit) return null;
        int first = b[pos] & 0xFF;
        int mask = 0x80;
        int len = 1;
        while (len <= 8 && (first & mask) == 0) {
            mask >>= 1;
            len++;
        }
        if (len > 8 || pos + len > limit) return null;
        long val = isId ? first : (first & (mask - 1));
        for (int i = 1; i < len; i++) {
            val = (val << 8) | (b[pos + i] & 0xFFL);
        }
        boolean unknown = !isId && (val == ((1L << (7 * len)) - 1L));
        return new Vint(val, pos + len, unknown);
    }

    private static long readUint(byte[] b, int pos, int len) {
        long v = 0L;
        for (int i = 0; i < len; i++) v = (v << 8) | (b[pos + i] & 0xFFL);
        return v;
    }

    private static double readFloat(byte[] b, int pos, int len) {
        if (len == 4) return Float.intBitsToFloat((int) readUint(b, pos, 4));
        if (len == 8) return Double.longBitsToDouble(readUint(b, pos, 8));
        return 0.0;
    }

    private static byte[] encodeSize8(long val) {
        byte[] b = new byte[8];
        b[0] = 0x01;
        for (int i = 7; i >= 1; i--) {
            b[i] = (byte) (val & 0xFFL);
            val >>>= 8;
        }
        return b;
    }

    private static byte[] encodeUint4(long val) {
        return new byte[]{
                (byte) ((val >>> 24) & 0xFFL),
                (byte) ((val >>> 16) & 0xFFL),
                (byte) ((val >>> 8) & 0xFFL),
                (byte) (val & 0xFFL)
        };
    }

    private static byte[] encodeUint8(long val) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) {
            b[i] = (byte) (val & 0xFFL);
            val >>>= 8;
        }
        return b;
    }

    static Header parseHeader(byte[] buf) {
        if (buf == null || buf.length < 48) return null;
        Vint ebmlId = readVint(buf, 0, buf.length, true);
        if (ebmlId == null || ebmlId.val != ID_EBML) return null;
        Vint ebmlSz = readVint(buf, ebmlId.next, buf.length, false);
        if (ebmlSz == null || ebmlSz.unknown) return null;
        int ebmlEnd = (int) (ebmlSz.next + ebmlSz.val);
        if (ebmlEnd <= 0 || ebmlEnd >= buf.length) return null;
        byte[] ebmlElem = Arrays.copyOfRange(buf, 0, ebmlEnd);

        Vint segId = readVint(buf, ebmlEnd, buf.length, true);
        if (segId == null || segId.val != ID_SEGMENT) return null;
        Vint segSz = readVint(buf, segId.next, buf.length, false);
        if (segSz == null) return null;
        int segData = segSz.next;

        byte[] infoElem = null;
        byte[] tracksElem = null;
        long tscaleNs = 1_000_000L;
        long durUnits = 0L;
        int trackNo = 1;
        List<Cue> cues = new ArrayList<>();

        int p = segData;
        while (p < buf.length) {
            Vint cid = readVint(buf, p, buf.length, true);
            if (cid == null) break;
            Vint csz = readVint(buf, cid.next, buf.length, false);
            if (csz == null || csz.unknown) break;
            long endL = csz.next + csz.val;
            if (endL > buf.length) break;
            int cdata = csz.next;
            int cend = (int) endL;

            if (cid.val == ID_INFO) {
                infoElem = Arrays.copyOfRange(buf, p, cend);
                int ip = cdata;
                while (ip < cend) {
                    Vint ii = readVint(buf, ip, cend, true);
                    if (ii == null) break;
                    Vint isz = readVint(buf, ii.next, cend, false);
                    if (isz == null || isz.unknown || isz.next + isz.val > cend) break;
                    if (ii.val == ID_TIMECODE_SCALE && isz.val <= 8) {
                        tscaleNs = readUint(buf, isz.next, (int) isz.val);
                    } else if (ii.val == ID_DURATION && (isz.val == 4 || isz.val == 8)) {
                        durUnits = (long) Math.ceil(readFloat(buf, isz.next, (int) isz.val));
                    }
                    ip = (int) (isz.next + isz.val);
                }
            } else if (cid.val == ID_TRACKS) {
                tracksElem = Arrays.copyOfRange(buf, p, cend);
            } else if (cid.val == ID_CUES) {
                int cp = cdata;
                while (cp < cend) {
                    Vint ci = readVint(buf, cp, cend, true);
                    if (ci == null) break;
                    Vint cpsz = readVint(buf, ci.next, cend, false);
                    if (cpsz == null || cpsz.unknown || cpsz.next + cpsz.val > cend) break;
                    if (ci.val == ID_CUE_POINT) {
                        long cueTime = -1L;
                        long clusterPos = -1L;
                        int trk = 1;
                        int fp = cpsz.next;
                        int fEnd = (int) (cpsz.next + cpsz.val);
                        while (fp < fEnd) {
                            Vint fi = readVint(buf, fp, fEnd, true);
                            if (fi == null) break;
                            Vint fsz = readVint(buf, fi.next, fEnd, false);
                            if (fsz == null || fsz.unknown || fsz.next + fsz.val > fEnd) break;
                            if (fi.val == ID_CUE_TIME && fsz.val <= 8) {
                                cueTime = readUint(buf, fsz.next, (int) fsz.val);
                            } else if (fi.val == ID_CUE_TRACK_POSITIONS) {
                                int tp = fsz.next;
                                int tEnd = (int) (fsz.next + fsz.val);
                                while (tp < tEnd) {
                                    Vint ti = readVint(buf, tp, tEnd, true);
                                    if (ti == null) break;
                                    Vint tsz = readVint(buf, ti.next, tEnd, false);
                                    if (tsz == null || tsz.unknown || tsz.next + tsz.val > tEnd) break;
                                    if (ti.val == ID_CUE_TRACK && tsz.val <= 4) {
                                        trk = (int) readUint(buf, tsz.next, (int) tsz.val);
                                    } else if (ti.val == ID_CUE_CLUSTER_POSITION && tsz.val <= 8) {
                                        clusterPos = readUint(buf, tsz.next, (int) tsz.val);
                                    }
                                    tp = (int) (tsz.next + tsz.val);
                                }
                            }
                            fp = (int) (fsz.next + fsz.val);
                        }
                        if (cueTime >= 0L && clusterPos >= 0L) {
                            trackNo = trk;
                            cues.add(new Cue(cueTime, unitsToMs(cueTime, tscaleNs), segData + clusterPos, trk));
                        }
                    }
                    cp = (int) (cpsz.next + cpsz.val);
                }
                break;
            } else if (cid.val == ID_CLUSTER) {
                break;
            }
            p = cend;
        }

        if (infoElem == null || tracksElem == null || cues.isEmpty() || tscaleNs <= 0L) return null;
        return new Header(ebmlElem, infoElem, tracksElem, tscaleNs, durUnits, trackNo, cues);
    }

    static Plan buildPlan(Header header, long totalFileBytes, List<long[]> skips, long fallbackDurMs) {
        if (header == null || totalFileBytes <= 0L || header.cues.isEmpty()) return null;
        if (skips == null || skips.isEmpty()) return null;

        long origDurMs = header.origDurationMs > 0L ? header.origDurationMs : fallbackDurMs;
        if (origDurMs <= 0L) return null;
        long origDurUnits = header.origDurationUnits > 0L
                ? header.origDurationUnits
                : (long) Math.ceil(origDurMs * 1_000_000.0 / header.timecodeScaleNs);

        List<long[]> music = YouTubeSyncMap.complementRanges(origDurMs, skips);
        if (music.isEmpty()) return null;

        List<Cue> cues = header.cues;
        int n = cues.size();
        for (int i = 0; i < n; i++) {
            long off = cues.get(i).fileOffset;
            if (off < 0L || off >= totalFileBytes) return null;
            if (i > 0 && (off <= cues.get(i - 1).fileOffset || cues.get(i).timeUnits < cues.get(i - 1).timeUnits)) {
                return null;
            }
        }

        boolean[] keep = new boolean[n];
        for (int i = 0; i < n; i++) {
            long cStart = cues.get(i).timeMs;
            long cEnd = (i + 1 < n) ? cues.get(i + 1).timeMs : origDurMs;
            for (long[] m : music) {
                if (cEnd > m[0] && cStart < m[1]) {
                    keep[i] = true;
                    break;
                }
            }
        }

        List<KeepRun> runs = new ArrayList<>();
        long fileUnits = 0L;
        long dataBytes = 0L;
        int totalClusters = 0;

        int i = 0;
        while (i < n) {
            if (!keep[i]) { i++; continue; }
            int first = i;
            while (i + 1 < n && keep[i + 1]) i++;
            int last = i;
            long startByte = cues.get(first).fileOffset;
            long endByte = (last + 1 < n) ? cues.get(last + 1).fileOffset : totalFileBytes;
            long origStartU = cues.get(first).timeUnits;
            long origEndU = (last + 1 < n) ? cues.get(last + 1).timeUnits : Math.max(origStartU + 1L, origDurUnits);
            KeepRun run = new KeepRun(first, last, startByte, endByte, origStartU, origEndU, fileUnits, header.timecodeScaleNs);
            runs.add(run);
            fileUnits += Math.max(1L, origEndU - origStartU);
            dataBytes += run.byteLen();
            totalClusters += (last - first + 1);
            i++;
        }

        if (runs.isEmpty()) return null;
        long estBytes = header.ebmlElem.length + 68L + header.infoElem.length + header.tracksElem.length
                + (12L + totalClusters * 23L) + dataBytes;
        if (estBytes >= totalFileBytes - MIN_SAVED_BYTES) return null;
        return new Plan(header, runs, totalClusters, fileUnits, estBytes, totalFileBytes);
    }

    static boolean rewrite(Plan plan, List<File> runFiles, File outFile,
                           AtomicBoolean expired, long expectedToken) throws IOException {
        if (plan == null || runFiles == null || runFiles.size() != plan.runs.size()) return false;
        Header h = plan.header;
        byte[] infoElem = rebuildInfo(h.infoElem, plan.totalKeptUnits);
        byte[] tracksElem = h.tracksElem;
        int cuesBodyLen = plan.totalClusters * 23;
        byte[] cuesHeader = new byte[12];
        cuesHeader[0] = 0x1c; cuesHeader[1] = 0x53; cuesHeader[2] = (byte) 0xbb; cuesHeader[3] = 0x6b;
        System.arraycopy(encodeSize8(cuesBodyLen), 0, cuesHeader, 4, 8);

        long infoPos = 68L;
        long tracksPos = infoPos + infoElem.length;
        long cuesPos = tracksPos + tracksElem.length;
        byte[] seekHead = buildSeekHead(infoPos, tracksPos, cuesPos);

        long[] cueTimes = new long[plan.totalClusters];
        long[] cuePositions = new long[plan.totalClusters];
        int cueOutIdx = 0;

        byte[] copyBuf = new byte[32768];
        try (RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            out.setLength(0L);
            out.write(h.ebmlElem);
            out.write(new byte[]{0x18, 0x53, (byte) 0x80, 0x67});
            long segSizePos = out.getFilePointer();
            out.write(encodeSize8(0L));
            long segDataStart = out.getFilePointer();

            out.write(seekHead);
            out.write(infoElem);
            out.write(tracksElem);
            long cuesWritePos = out.getFilePointer();
            out.write(cuesHeader);
            out.write(new byte[cuesBodyLen]);

            List<Cue> cues = h.cues;
            for (int rIdx = 0; rIdx < plan.runs.size(); rIdx++) {
                KeepRun run = plan.runs.get(rIdx);
                long deltaUnits = run.fileStartUnits - run.origStartUnits;
                try (RandomAccessFile rf = new RandomAccessFile(runFiles.get(rIdx), "r")) {
                    long localPos = 0L;
                    long rfLen = rf.length();
                    for (int ci = run.firstCue; ci <= run.lastCue; ci++) {
                        long cStartByte = cues.get(ci).fileOffset;
                        long cEndByte = (ci + 1 < cues.size()) ? cues.get(ci + 1).fileOffset : plan.origTotalBytes;
                        long cLen = cEndByte - cStartByte;
                        long spanEnd = localPos + cLen;
                        if (cLen < 7L || spanEnd > rfLen) return false;

                        // A single Cue-to-Cue GOP span in YouTube DASH WebM contains multiple Clusters.
                        long subPos = localPos;
                        boolean isCueCluster = true;
                        while (subPos < spanEnd) {
                            if (expired != null && expired.get()) return false;
                            if (expectedToken >= 0L && expectedToken != YouTubeCanvasCache.currentGeneration()) return false;

                            long spanRem = spanEnd - subPos;
                            if (spanRem < 7L) return false;
                            int peekLen = (int) Math.min(128L, spanRem);
                            byte[] peek = new byte[peekLen];
                            rf.seek(subPos);
                            rf.readFully(peek);

                            Vint cid = readVint(peek, 0, peekLen, true);
                            if (cid == null || cid.val != ID_CLUSTER) return false;
                            Vint csz = readVint(peek, cid.next, peekLen, false);
                            if (csz == null || csz.unknown || csz.val < 0L || csz.val > spanRem - csz.next) return false;
                            long subElemLen = csz.next + csz.val;
                            if (subElemLen < 7L) return false;
                            int payloadStart = csz.next;
                            int headerLimit = (int) Math.min(peekLen, subElemLen);

                            int tcStart = -1;
                            int tcEnd = -1;
                            long origTs = -1L;
                            int pp = payloadStart;
                            while (pp < headerLimit) {
                                Vint ei = readVint(peek, pp, headerLimit, true);
                                if (ei == null) break;
                                Vint esz = readVint(peek, ei.next, headerLimit, false);
                                if (esz == null || esz.unknown || esz.next + esz.val > headerLimit) break;
                                if (ei.val == ID_CLUSTER_TIMECODE && esz.val <= 8) {
                                    tcStart = pp;
                                    tcEnd = (int) (esz.next + esz.val);
                                    origTs = readUint(peek, esz.next, (int) esz.val);
                                    break;
                                }
                                if (ei.val == ID_SIMPLE_BLOCK || ei.val == ID_BLOCK_GROUP) break;
                                pp = (int) (esz.next + esz.val);
                            }
                            if (tcStart < 0 || origTs < 0L || tcEnd > subElemLen) return false;

                            long newTs = Math.max(0L, origTs + deltaUnits);
                            long newPayloadLen = (tcStart - payloadStart) + 6L + (subElemLen - tcEnd);
                            long clusterFilePos = out.getFilePointer();
                            if (isCueCluster) {
                                cueTimes[cueOutIdx] = newTs;
                                cuePositions[cueOutIdx] = clusterFilePos - segDataStart;
                                cueOutIdx++;
                                isCueCluster = false;
                            }

                            out.write(new byte[]{0x1f, 0x43, (byte) 0xb6, 0x75});
                            out.write(encodeSize8(newPayloadLen));
                            if (tcStart > payloadStart) out.write(peek, payloadStart, tcStart - payloadStart);
                            out.write(new byte[]{(byte) 0xe7, (byte) 0x84});
                            out.write(encodeUint4(newTs));

                            rf.seek(subPos + tcEnd);
                            long rem = subElemLen - tcEnd;
                            while (rem > 0L) {
                                if (expired != null && expired.get()) return false;
                                int toRead = (int) Math.min(copyBuf.length, rem);
                                int n = rf.read(copyBuf, 0, toRead);
                                if (n <= 0) return false;
                                out.write(copyBuf, 0, n);
                                rem -= n;
                            }
                            subPos += subElemLen;
                        }
                        if (isCueCluster || subPos != spanEnd) return false;
                        localPos = spanEnd;
                    }
                }
            }

            if (cueOutIdx != plan.totalClusters) return false;
            long endPos = out.getFilePointer();

            // Fill Cues in place
            out.seek(cuesWritePos + 12L);
            for (int i = 0; i < cueOutIdx; i++) {
                out.write(new byte[]{(byte) 0xbb, (byte) 0x95});
                out.write(new byte[]{(byte) 0xb3, (byte) 0x84});
                out.write(encodeUint4(cueTimes[i]));
                out.write(new byte[]{(byte) 0xb7, (byte) 0x8d});
                out.write(new byte[]{(byte) 0xf7, (byte) 0x81, (byte) (h.videoTrackNo & 0xFF)});
                out.write(new byte[]{(byte) 0xf1, (byte) 0x88});
                out.write(encodeUint8(cuePositions[i]));
            }

            // Fill exact Segment payload size
            out.seek(segSizePos);
            out.write(encodeSize8(endPos - segDataStart));
        }
        return true;
    }

    private static byte[] buildSeekHead(long infoPos, long tracksPos, long cuesPos) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(68);
        b.write(new byte[]{0x11, 0x4d, (byte) 0x9b, 0x74, (byte) 0xbf}, 0, 5);
        writeSeekEntry(b, ID_INFO, infoPos);
        writeSeekEntry(b, ID_TRACKS, tracksPos);
        writeSeekEntry(b, ID_CUES, cuesPos);
        return b.toByteArray();
    }

    private static void writeSeekEntry(ByteArrayOutputStream b, long elemId, long pos) {
        b.write(new byte[]{0x4d, (byte) 0xbb, (byte) 0x92}, 0, 3);
        b.write(new byte[]{0x53, (byte) 0xab, (byte) 0x84}, 0, 3);
        b.write(encodeUint4(elemId), 0, 4);
        b.write(new byte[]{0x53, (byte) 0xac, (byte) 0x88}, 0, 3);
        b.write(encodeUint8(pos), 0, 8);
    }

    private static byte[] rebuildInfo(byte[] origInfo, long totalKeptUnits) {
        Vint id = readVint(origInfo, 0, origInfo.length, true);
        Vint sz = (id == null) ? null : readVint(origInfo, id.next, origInfo.length, false);
        if (sz == null || sz.unknown) return origInfo;
        int end = (int) Math.min(origInfo.length, sz.next + sz.val);
        ByteArrayOutputStream body = new ByteArrayOutputStream(origInfo.length + 12);
        int p = sz.next;
        while (p < end) {
            Vint ci = readVint(origInfo, p, end, true);
            if (ci == null) break;
            Vint csz = readVint(origInfo, ci.next, end, false);
            if (csz == null || csz.unknown || csz.next + csz.val > end) break;
            int cEnd = (int) (csz.next + csz.val);
            if (ci.val != ID_DURATION) {
                body.write(origInfo, p, cEnd - p);
            }
            p = cEnd;
        }
        body.write(new byte[]{0x44, (byte) 0x89, (byte) 0x88}, 0, 3);
        body.write(encodeUint8(Double.doubleToLongBits((double) totalKeptUnits)), 0, 8);
        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(12 + bodyBytes.length);
        out.write(new byte[]{0x15, 0x49, (byte) 0xa9, 0x66}, 0, 4);
        out.write(encodeSize8(bodyBytes.length), 0, 8);
        out.write(bodyBytes, 0, bodyBytes.length);
        return out.toByteArray();
    }
}
