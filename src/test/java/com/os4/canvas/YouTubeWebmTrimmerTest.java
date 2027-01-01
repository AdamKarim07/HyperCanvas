// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class YouTubeWebmTrimmerTest {
    private static byte[] u4(long v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] u8(long v) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) { b[i] = (byte) v; v >>>= 8; }
        return b;
    }

    private static byte[] size8(long v) {
        byte[] b = u8(v);
        b[0] = 0x01;
        return b;
    }

    private static byte[] elem(byte[] id, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(id, 0, id.length);
        o.write(size8(body.length), 0, 8);
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    private static byte[] buildSyntheticWebm(long[] clusterTimesMs, int payloadPerCluster, List<byte[]> outClusters) {
        byte[] ebml = elem(new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3},
                new byte[]{0x42, (byte) 0x86, (byte) 0x81, 0x01});
        ByteArrayOutputStream infoBody = new ByteArrayOutputStream();
        infoBody.write(new byte[]{0x2a, (byte) 0xd7, (byte) 0xb1, (byte) 0x83, 0x0f, 0x42, 0x40}, 0, 7);
        infoBody.write(new byte[]{0x44, (byte) 0x89, (byte) 0x88}, 0, 3);
        infoBody.write(u8(Double.doubleToLongBits(300_000.0)), 0, 8);
        byte[] info = elem(new byte[]{0x15, 0x49, (byte) 0xa9, 0x66}, infoBody.toByteArray());
        byte[] tracks = elem(new byte[]{0x16, 0x54, (byte) 0xae, 0x6b}, new byte[]{(byte) 0xae, (byte) 0x81, 0x01});

        for (int i = 0; i < clusterTimesMs.length; i++) {
            ByteArrayOutputStream cb = new ByteArrayOutputStream();
            cb.write(new byte[]{(byte) 0xe7, (byte) 0x84}, 0, 2);
            cb.write(u4(clusterTimesMs[i]), 0, 4);
            byte[] block = new byte[payloadPerCluster];
            Arrays.fill(block, (byte) (0x20 + i));
            cb.write(elem(new byte[]{(byte) 0xa3}, block), 0, payloadPerCluster + 9);
            outClusters.add(elem(new byte[]{0x1f, 0x43, (byte) 0xb6, 0x75}, cb.toByteArray()));
        }

        long cuesBodyLen = clusterTimesMs.length * 23L;
        long cursor = info.length + tracks.length + 12L + cuesBodyLen;
        ByteArrayOutputStream cuesBody = new ByteArrayOutputStream();
        for (int i = 0; i < clusterTimesMs.length; i++) {
            cuesBody.write(new byte[]{(byte) 0xbb, (byte) 0x95, (byte) 0xb3, (byte) 0x84}, 0, 4);
            cuesBody.write(u4(clusterTimesMs[i]), 0, 4);
            cuesBody.write(new byte[]{(byte) 0xb7, (byte) 0x8d, (byte) 0xf7, (byte) 0x81, 0x01, (byte) 0xf1, (byte) 0x88}, 0, 7);
            cuesBody.write(u8(cursor), 0, 8);
            cursor += outClusters.get(i).length;
        }
        byte[] cues = elem(new byte[]{0x1c, 0x53, (byte) 0xbb, 0x6b}, cuesBody.toByteArray());

        ByteArrayOutputStream segBody = new ByteArrayOutputStream();
        segBody.write(info, 0, info.length);
        segBody.write(tracks, 0, tracks.length);
        segBody.write(cues, 0, cues.length);
        for (byte[] c : outClusters) segBody.write(c, 0, c.length);

        ByteArrayOutputStream full = new ByteArrayOutputStream();
        full.write(ebml, 0, ebml.length);
        byte[] seg = elem(new byte[]{0x18, 0x53, (byte) 0x80, 0x67}, segBody.toByteArray());
        full.write(seg, 0, seg.length);
        return full.toByteArray();
    }

    @Test
    public void mapsSpotifyPositionsAcrossIntroMidSkitAndOutro() {
        // Kill Bill (intro + outro)
        assertEquals(5660L, YouTubeSyncMap.spotifyToFileMs(0L, "0-58780,211230-276000", "53120-216400", 276000L));
        assertEquals(65660L, YouTubeSyncMap.spotifyToFileMs(60000L, "0-58780,211230-276000", "53120-216400", 276000L));
        assertEquals(158110L, YouTubeSyncMap.spotifyToFileMs(160000L, "0-58780,211230-276000", "53120-216400", 276000L));

        // Confident (intro + mid-song skit + outro, 2 disjoint kept runs)
        String cSkips = "0-22000,106400-152000,328060-365280";
        String cKept = "18000-110000,148000-333000";
        assertEquals(4000L, YouTubeSyncMap.spotifyToFileMs(0L, cSkips, cKept, 365280L));
        assertEquals(88399L, YouTubeSyncMap.spotifyToFileMs(84399L, cSkips, cKept, 365280L));
        assertEquals(96000L, YouTubeSyncMap.spotifyToFileMs(84400L, cSkips, cKept, 365280L));

        // Yeah Glo! (intro only, music keeps advancing)
        assertEquals(62000L, YouTubeSyncMap.spotifyToFileMs(60000L, "0-2000", "", 148000L));
    }

    @Test
    public void trimsDisjointRunsAndRebasesCuesLosslessly() throws Exception {
        long[] times = {0L, 50_000L, 100_000L, 150_000L, 200_000L, 250_000L};
        List<byte[]> clusters = new ArrayList<>();
        byte[] webm = buildSyntheticWebm(times, 200_000, clusters);

        YouTubeWebmTrimmer.Header hdr = YouTubeWebmTrimmer.parseHeader(webm);
        assertNotNull(hdr);
        assertEquals(6, hdr.cues.size());
        assertEquals(300_000L, hdr.origDurationMs);

        // Skip intro (0..45s), mid-song skit (105..145s), and outro (255..300s) -> keeps cues [0? no, 1..4]
        // Actually skip (0..55s), (105..145s) -> keeps cues [1(50s), 3(150s), 4(200s), 5(250s)]? Wait: c1=50-100 overlaps 55-105; c2=100-150 overlaps 100-105 & 145-150.
        // Skip (0..55s) and (150..200s) cleanly drops c0 (0..50) and c3 (150..200) -> 2 disjoint runs [1..2] and [4..5]!
        List<long[]> skips = Arrays.asList(new long[]{0L, 55_000L}, new long[]{150_000L, 200_000L});
        YouTubeWebmTrimmer.Plan plan = YouTubeWebmTrimmer.buildPlan(hdr, webm.length, skips, 300_000L);
        assertNotNull(plan);
        assertEquals(2, plan.runs.size());
        assertEquals(4, plan.totalClusters);
        assertEquals(200_000L, plan.totalKeptUnits);

        File tmpDir = Files.createTempDirectory("webm-trim-test").toFile();
        try {
            List<File> runFiles = new ArrayList<>();
            for (int i = 0; i < plan.runs.size(); i++) {
                YouTubeWebmTrimmer.KeepRun r = plan.runs.get(i);
                File rf = new File(tmpDir, "r" + i);
                try (FileOutputStream fos = new FileOutputStream(rf)) {
                    fos.write(webm, (int) r.startByte, (int) r.byteLen());
                }
                runFiles.add(rf);
            }
            File out = new File(tmpDir, "out.webm");
            assertTrue(YouTubeWebmTrimmer.rewrite(plan, runFiles, out, null, -1L));

            byte[] outBytes = Files.readAllBytes(out.toPath());
            YouTubeWebmTrimmer.Header outHdr = YouTubeWebmTrimmer.parseHeader(outBytes);
            assertNotNull(outHdr);
            assertEquals(4, outHdr.cues.size());
            assertEquals(0L, outHdr.cues.get(0).timeMs);
            assertEquals(50_000L, outHdr.cues.get(1).timeMs);
            assertEquals(100_000L, outHdr.cues.get(2).timeMs);
            assertEquals(150_000L, outHdr.cues.get(3).timeMs);
            assertEquals(200_000L, outHdr.origDurationMs);
            // Every rewritten Cue points directly to Cluster element ID 0x1f43b675
            for (YouTubeWebmTrimmer.Cue c : outHdr.cues) {
                int o = (int) c.fileOffset;
                assertArrayEquals(new byte[]{0x1f, 0x43, (byte) 0xb6, 0x75}, Arrays.copyOfRange(outBytes, o, o + 4));
            }
            assertTrue(outBytes.length < webm.length - 262_144);
        } finally {
            for (File f : tmpDir.listFiles()) f.delete();
            tmpDir.delete();
        }
    }

    private static long[] testReadVint(byte[] b, int pos, int limit, boolean isId) {
        if (pos >= limit) return null;
        int first = b[pos] & 0xFF;
        int mask = 0x80;
        int len = 1;
        while (len <= 8 && (first & mask) == 0) { mask >>= 1; len++; }
        if (len > 8 || pos + len > limit) return null;
        long val = isId ? first : (first & (mask - 1));
        for (int i = 1; i < len; i++) val = (val << 8) | (b[pos + i] & 0xFFL);
        return new long[]{val, pos + len};
    }

    private static byte[] buildSyntheticMultiClusterWebm(long[] cueTimesMs, long[] subOffsetsMs, int payloadPerCluster) {
        byte[] ebml = elem(new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3},
                new byte[]{0x42, (byte) 0x86, (byte) 0x81, 0x01});
        ByteArrayOutputStream infoBody = new ByteArrayOutputStream();
        infoBody.write(new byte[]{0x2a, (byte) 0xd7, (byte) 0xb1, (byte) 0x83, 0x0f, 0x42, 0x40}, 0, 7);
        infoBody.write(new byte[]{0x44, (byte) 0x89, (byte) 0x88}, 0, 3);
        infoBody.write(u8(Double.doubleToLongBits(300_000.0)), 0, 8);
        byte[] info = elem(new byte[]{0x15, 0x49, (byte) 0xa9, 0x66}, infoBody.toByteArray());
        byte[] tracks = elem(new byte[]{0x16, 0x54, (byte) 0xae, 0x6b}, new byte[]{(byte) 0xae, (byte) 0x81, 0x01});

        long cuesBodyLen = cueTimesMs.length * 23L;
        long cursor = info.length + tracks.length + 12L + cuesBodyLen;
        ByteArrayOutputStream cuesBody = new ByteArrayOutputStream();
        ByteArrayOutputStream allClusters = new ByteArrayOutputStream();

        for (int i = 0; i < cueTimesMs.length; i++) {
            cuesBody.write(new byte[]{(byte) 0xbb, (byte) 0x95, (byte) 0xb3, (byte) 0x84}, 0, 4);
            cuesBody.write(u4(cueTimesMs[i]), 0, 4);
            cuesBody.write(new byte[]{(byte) 0xb7, (byte) 0x8d, (byte) 0xf7, (byte) 0x81, 0x01, (byte) 0xf1, (byte) 0x88}, 0, 7);
            cuesBody.write(u8(cursor), 0, 8);
            for (int s = 0; s < subOffsetsMs.length; s++) {
                ByteArrayOutputStream cb = new ByteArrayOutputStream();
                cb.write(new byte[]{(byte) 0xe7, (byte) 0x84}, 0, 2);
                cb.write(u4(cueTimesMs[i] + subOffsetsMs[s]), 0, 4);
                byte[] block = new byte[payloadPerCluster];
                Arrays.fill(block, (byte) (0x20 + i * 4 + s));
                cb.write(elem(new byte[]{(byte) 0xa3}, block), 0, payloadPerCluster + 9);
                byte[] cl = elem(new byte[]{0x1f, 0x43, (byte) 0xb6, 0x75}, cb.toByteArray());
                allClusters.write(cl, 0, cl.length);
                cursor += cl.length;
            }
        }
        byte[] cues = elem(new byte[]{0x1c, 0x53, (byte) 0xbb, 0x6b}, cuesBody.toByteArray());

        ByteArrayOutputStream segBody = new ByteArrayOutputStream();
        segBody.write(info, 0, info.length);
        segBody.write(tracks, 0, tracks.length);
        segBody.write(cues, 0, cues.length);
        byte[] cbBytes = allClusters.toByteArray();
        segBody.write(cbBytes, 0, cbBytes.length);

        ByteArrayOutputStream full = new ByteArrayOutputStream();
        full.write(ebml, 0, ebml.length);
        byte[] seg = elem(new byte[]{0x18, 0x53, (byte) 0x80, 0x67}, segBody.toByteArray());
        full.write(seg, 0, seg.length);
        return full.toByteArray();
    }

    @Test
    public void trimsMultiClusterPerCueGopAndRebasesEveryCluster() throws Exception {
        long[] cueTimes = {0L, 50_000L, 100_000L, 150_000L, 200_000L, 250_000L};
        long[] subOffsets = {0L, 15_000L, 30_000L};
        byte[] webm = buildSyntheticMultiClusterWebm(cueTimes, subOffsets, 70_000);

        YouTubeWebmTrimmer.Header hdr = YouTubeWebmTrimmer.parseHeader(webm);
        assertNotNull(hdr);
        assertEquals(6, hdr.cues.size());

        List<long[]> skips = Arrays.asList(new long[]{0L, 55_000L}, new long[]{150_000L, 200_000L});
        YouTubeWebmTrimmer.Plan plan = YouTubeWebmTrimmer.buildPlan(hdr, webm.length, skips, 300_000L);
        assertNotNull(plan);
        assertEquals(2, plan.runs.size());
        assertEquals(4, plan.totalClusters);
        assertEquals(200_000L, plan.totalKeptUnits);

        File tmpDir = Files.createTempDirectory("webm-multi-cluster-test").toFile();
        try {
            List<File> runFiles = new ArrayList<>();
            for (int i = 0; i < plan.runs.size(); i++) {
                YouTubeWebmTrimmer.KeepRun r = plan.runs.get(i);
                File rf = new File(tmpDir, "r" + i);
                try (FileOutputStream fos = new FileOutputStream(rf)) {
                    fos.write(webm, (int) r.startByte, (int) r.byteLen());
                }
                runFiles.add(rf);
            }
            File out = new File(tmpDir, "out.webm");
            assertTrue(YouTubeWebmTrimmer.rewrite(plan, runFiles, out, null, -1L));

            byte[] outBytes = Files.readAllBytes(out.toPath());
            YouTubeWebmTrimmer.Header outHdr = YouTubeWebmTrimmer.parseHeader(outBytes);
            assertNotNull(outHdr);
            assertEquals(4, outHdr.cues.size());
            assertEquals(200_000L, outHdr.origDurationMs);

            long[] segId = testReadVint(outBytes, 0, outBytes.length, true);
            long[] ebmlSz = testReadVint(outBytes, (int) segId[1], outBytes.length, false);
            int p = (int) (ebmlSz[1] + ebmlSz[0]);
            long[] sId = testReadVint(outBytes, p, outBytes.length, true);
            assertEquals(0x18538067L, sId[0]);
            long[] sSz = testReadVint(outBytes, (int) sId[1], outBytes.length, false);
            int segData = (int) sSz[1];
            int segEnd = (int) (segData + sSz[0]);
            assertEquals(outBytes.length, segEnd);

            List<Long> clusterOffsets = new ArrayList<>();
            List<Long> clusterTimes = new ArrayList<>();
            p = segData;
            while (p < segEnd) {
                long[] eid = testReadVint(outBytes, p, segEnd, true);
                assertNotNull(eid);
                long[] esz = testReadVint(outBytes, (int) eid[1], segEnd, false);
                assertNotNull(esz);
                int pe = (int) (esz[1] + esz[0]);
                assertTrue(pe <= segEnd);
                if (eid[0] == 0x1f43b675L) {
                    clusterOffsets.add((long) p);
                    int bp = (int) esz[1];
                    long[] tid = testReadVint(outBytes, bp, pe, true);
                    assertEquals(0xe7L, tid[0]);
                    long[] tsz = testReadVint(outBytes, (int) tid[1], pe, false);
                    assertEquals(4L, tsz[0]);
                    long ts = 0L;
                    for (int k = 0; k < 4; k++) ts = (ts << 8) | (outBytes[(int) tsz[1] + k] & 0xFFL);
                    clusterTimes.add(ts);
                }
                p = pe;
            }
            assertEquals(segEnd, p);
            assertEquals(12, clusterTimes.size());
            long[] expectedTimes = {
                0L, 15_000L, 30_000L,
                50_000L, 65_000L, 80_000L,
                100_000L, 115_000L, 130_000L,
                150_000L, 165_000L, 180_000L
            };
            for (int i = 0; i < expectedTimes.length; i++) {
                assertEquals(expectedTimes[i], (long) clusterTimes.get(i));
            }
            for (int i = 0; i < 4; i++) {
                assertEquals((long) clusterOffsets.get(i * 3), outHdr.cues.get(i).fileOffset);
                assertEquals((long) clusterTimes.get(i * 3), outHdr.cues.get(i).timeMs);
            }
            assertTrue(outBytes.length < webm.length - 262_144);
        } finally {
            for (File f : tmpDir.listFiles()) f.delete();
            tmpDir.delete();
        }
    }

    @Test
    public void skipsRewriteWhenSavingsTooSmall() {
        long[] times = {0L, 50_000L, 100_000L};
        List<byte[]> clusters = new ArrayList<>();
        byte[] webm = buildSyntheticWebm(times, 200_000, clusters);
        YouTubeWebmTrimmer.Header hdr = YouTubeWebmTrimmer.parseHeader(webm);
        assertNull(YouTubeWebmTrimmer.buildPlan(hdr, webm.length,
                Collections.singletonList(new long[]{0L, 2_000L}), 150_000L));
    }
}
