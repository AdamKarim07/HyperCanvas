// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class YouTubeOfficialVideoScorerTest {

    private static YouTubeOfficialVideoScorer.Candidate cand(
            String id, String mtype, String author, String rawTitle, long views, int durSec,
            boolean verifiedArtist, boolean verifiedChannel) {
        YouTubeOfficialVideoScorer.Candidate c =
                new YouTubeOfficialVideoScorer.Candidate(id, mtype, rawTitle, views, durSec);
        c.author = author;
        c.rawTitle = rawTitle;
        c.verifiedArtist = verifiedArtist;
        c.verifiedChannel = verifiedChannel;
        return c;
    }

    @Test
    public void acceptsRealWebProbeOfficialMusicVideos() {
        // Alan Walker - Faded (plain title on VERIFIED_ARTIST primary channel)
        YouTubeOfficialVideoScorer.ScoreResult faded = YouTubeOfficialVideoScorer.score(
                cand("60ItHLz5WEA", "WEB", "Alan Walker", "Alan Walker - Faded",
                        4_000_000_000L, 213, true, false),
                "Faded", "Alan Walker", 212);
        assertTrue(faded.reason, faded.accepted);
        assertTrue(faded.score >= 95.0);

        // Evanescence - Bring Me To Life (Official HD Music Video)
        YouTubeOfficialVideoScorer.ScoreResult ev = YouTubeOfficialVideoScorer.score(
                cand("3YxaaGgTQYM", "WEB", "Evanescence",
                        "Evanescence - Bring Me To Life (Official HD Music Video) ft. Paul McCoy",
                        1_800_000_000L, 254, true, false),
                "Bring Me To Life", "Evanescence", 235);
        assertTrue(ev.reason, ev.accepted);
        assertTrue(ev.score >= 95.0);

        // Ylvis - The Fox (1.2B original broadcaster TVNorge upload)
        YouTubeOfficialVideoScorer.ScoreResult fox = YouTubeOfficialVideoScorer.score(
                cand("jofNR_WkoCE", "WEB", "TVNorge",
                        "Ylvis - The Fox (What Does The Fox Say?) [Official music video HD]",
                        1_200_000_000L, 225, false, false),
                "The Fox (What Does the Fox Say?)", "Ylvis", 213);
        assertTrue(fox.reason, fox.accepted);
        assertTrue(fox.score >= 100.0);

        // Don Toliver collab channel with VERIFIED_ARTIST badge
        YouTubeOfficialVideoScorer.ScoreResult vogue = YouTubeOfficialVideoScorer.score(
                cand("1QVc2oudTYU", "WEB", "Don Toliver and FKA twigs",
                        "Don Toliver - VOGUE (feat. Tame Impala & FKA twigs) [Official Video]",
                        6_700_000L, 220, true, false),
                "VOGUE (feat. Tame Impala & FKA Twigs)", "Don Toliver, Tame Impala, FKA twigs", 187);
        assertTrue(vogue.reason, vogue.accepted);
        assertTrue(vogue.score >= 90.0);

        // VEVO name dropping leading "The "
        assertTrue(YouTubeOfficialVideoScorer.score(
                cand("0zGcUoRlhmw", "WEB", "ChainsmokersVEVO",
                        "The Chainsmokers - Closer (Official Video) ft. Halsey",
                        400_000_000L, 245, false, true),
                "Closer", "The Chainsmokers, Halsey", 244).accepted);

        // Label / publisher with explicit MV tag
        assertTrue(YouTubeOfficialVideoScorer.score(
                cand("m7k9UMcHbr0", "MUSIC_VIDEO_TYPE_OMV", "HYBE LABELS",
                        "KATSEYE \"Animal\" Official MV", 10_000_000L, 185, false, true),
                "Animal", "KATSEYE", 180).accepted);
    }

    @Test
    public void rejectsFakeImpersonatorsPromoClipsVisualizersLiveAndAnimated() {
        // Fake 815-view unverified channel stealing artist name
        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("ZQlKRiU1-WY", "WEB", "Ylvis",
                        "Ylvis - The Fox [Official music video HD]", 815L, 226, false, false),
                "The Fox (What Does the Fox Say?)", "Ylvis", 213).accepted);

        // Streaming / studio promo clip even with huge views & official MV wording
        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("9e0Y4Xx6wX4", "WEB", "Prime Video AU & NZ",
                        "Vox Populi | Hazbin Hotel Season 2 | Official Music Video",
                        50_000_000L, 180, false, true),
                "Vox Populi", "Hazbin Hotel", 180).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("UARgq6T67JM", "WEB", "FreyaRidingsVEVO",
                        "Freya Ridings - I Can't Hear It Now | Live From Vevo Studios",
                        1_000_000L, 180, false, false),
                "I Can't Hear It Now", "Freya Ridings", 180).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("GgyS2xBpSXg", "WEB", "Don Toliver",
                        "Don Toliver - VOGUE (feat. Tame Impala & FKA twigs) [Official Visualizer]",
                        5_500_000L, 188, true, false),
                "VOGUE (feat. Tame Impala & FKA Twigs)", "Don Toliver", 187).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("CItSQC1UyIs", "WEB", "MollieElizabethVEVO",
                        "Mollie Elizabeth - Rabbit Run (Official Animated Video)",
                        1_000_000L, 189, false, false),
                "Rabbit Run", "Mollie Elizabeth", 189).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("qdpXxGPqW-Y", "WEB", "7clouds",
                        "Alan Walker - Faded (Lyrics)", 321_000_000L, 213, false, true),
                "Faded", "Alan Walker", 212).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("mIxlvVlOIS0", "WEB", "Alan Walker",
                        "Alan Walker - Faded (Live Performance)", 544_000_000L, 340, true, false),
                "Faded", "Alan Walker", 212).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("a", "MUSIC_VIDEO_TYPE_ATV", "KaliUchisVEVO",
                        "Kali Uchis - Moonlight (Official Music Video)",
                        1_000_000L, 187, false, false),
                "Moonlight", "Kali Uchis", 187).accepted);

        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("x", "WEB", "RandomFakeVEVO",
                        "Kali Uchis - Moonlight (Official Music Video)",
                        50_000_000L, 187, false, false),
                "Moonlight", "Kali Uchis", 187).accepted);
    }

    @Test
    public void pickBestPrefersOfficialVideoAndFoldsDiacritics() {
        assertTrue(YouTubeOfficialVideoScorer.titleMatches("Rosalía - Café (Official Video)", "Cafe"));
        assertFalse(YouTubeOfficialVideoScorer.titleMatches("Alan Walker - Fade (Official Music Video)", "Faded"));
        assertTrue(YouTubeOfficialVideoScorer.hasOmvTitleHint("Song (Official HD Music Video)"));

        List<YouTubeOfficialVideoScorer.Candidate> list = Arrays.asList(
                cand("plain", "WEB", "Don Toliver", "VOGUE (feat. Tame Impala & FKA Twigs)",
                        348_000L, 188, true, false),
                cand("ov", "WEB", "Don Toliver and FKA twigs",
                        "Don Toliver - VOGUE (feat. Tame Impala & FKA twigs) [Official Video]",
                        6_700_000L, 220, true, false));
        YouTubeOfficialVideoScorer.ScoredCandidate best =
                YouTubeOfficialVideoScorer.pickBest(list, "VOGUE (feat. Tame Impala & FKA Twigs)",
                        "Don Toliver, Tame Impala, FKA twigs", 187);
        assertNotNull(best);
        assertEquals("ov", best.candidate.videoId);
        assertNull(YouTubeOfficialVideoScorer.pickBest(
                Arrays.asList(cand("fake", "WEB", "Ylvis", "Ylvis - The Fox [Official music video HD]",
                        815L, 226, false, false)),
                "The Fox (What Does the Fox Say?)", "Ylvis", 213));
    }

    @Test
    public void rankStreamsAllowsClassicFourThreeAndDropsPortraitSquareAv1And240p() {
        YouTubeOfficialVideoScorer.StreamFormat av1 = new YouTubeOfficialVideoScorer.StreamFormat(
                398, "https://x/av1", "video/mp4; codecs=\"av01.0.05M.08\"", 1280, 720, 30, 5_000_000L, 500_000);
        YouTubeOfficialVideoScorer.StreamFormat vertical = new YouTubeOfficialVideoScorer.StreamFormat(
                247, "https://x/vert", "video/webm; codecs=\"vp9\"", 720, 1280, 30, 5_000_000L, 500_000);
        YouTubeOfficialVideoScorer.StreamFormat square = new YouTubeOfficialVideoScorer.StreamFormat(
                247, "https://x/sq", "video/webm; codecs=\"vp9\"", 720, 720, 30, 5_000_000L, 500_000);
        YouTubeOfficialVideoScorer.StreamFormat fourThree = new YouTubeOfficialVideoScorer.StreamFormat(
                247, "https://x/43", "video/webm; codecs=\"vp9\"", 960, 720, 30, 5_000_000L, 500_000);
        YouTubeOfficialVideoScorer.StreamFormat p240 = new YouTubeOfficialVideoScorer.StreamFormat(
                242, "https://x/240", "video/webm; codecs=\"vp9\"", 426, 240, 30, 2_000_000L, 200_000);
        YouTubeOfficialVideoScorer.StreamFormat cinema = new YouTubeOfficialVideoScorer.StreamFormat(
                247, "https://x/cin", "video/webm; codecs=\"vp9\"", 1280, 536, 24, 6_000_000L, 600_000);
        YouTubeOfficialVideoScorer.StreamFormat wide720 = new YouTubeOfficialVideoScorer.StreamFormat(
                247, "https://x/720", "video/webm; codecs=\"vp9\"", 1280, 720, 30, 7_000_000L, 700_000);

        List<YouTubeOfficialVideoScorer.StreamFormat> ranked = YouTubeOfficialVideoScorer.rankStreams(
                Arrays.asList(av1, vertical, square, fourThree, p240, wide720, cinema), 20_000_000L);
        assertEquals(3, ranked.size());
        assertEquals("https://x/43", ranked.get(0).url);
        assertEquals("https://x/cin", ranked.get(1).url);
        assertEquals("https://x/720", ranked.get(2).url);

        assertTrue(YouTubeOfficialVideoScorer.hasOnlyNonLandscapeStreams(
                Arrays.asList(vertical, square), 20_000_000L));
        assertFalse(YouTubeOfficialVideoScorer.hasOnlyNonLandscapeStreams(
                Arrays.asList(vertical, fourThree), 20_000_000L));

        // Quality tier tests: Light (480p), Balanced (720p), Best (1080p)
        YouTubeOfficialVideoScorer.StreamFormat p480 = new YouTubeOfficialVideoScorer.StreamFormat(
                244, "https://x/480", "video/webm; codecs=\"vp9\"", 854, 480, 30, 4_000_000L, 400_000);
        YouTubeOfficialVideoScorer.StreamFormat p1080 = new YouTubeOfficialVideoScorer.StreamFormat(
                248, "https://x/1080", "video/webm; codecs=\"vp9\"", 1920, 1080, 30, 14_000_000L, 1_400_000);
        List<YouTubeOfficialVideoScorer.StreamFormat> multi = Arrays.asList(p480, wide720, p1080);
        assertEquals("https://x/480", YouTubeOfficialVideoScorer.rankStreams(multi, 20_000_000L, YouTubeOfficialVideoScorer.QUALITY_LIGHT).get(0).url);
        assertEquals("https://x/720", YouTubeOfficialVideoScorer.rankStreams(multi, 20_000_000L, YouTubeOfficialVideoScorer.QUALITY_BALANCED).get(0).url);
        assertEquals("https://x/1080", YouTubeOfficialVideoScorer.rankStreams(multi, 20_000_000L, YouTubeOfficialVideoScorer.QUALITY_BEST).get(0).url);
    }

    @Test
    public void acceptsInternationalOmvAndCollabChannelsAndBlocksUnofficial() {
        assertTrue(YouTubeOfficialVideoScorer.score(
                cand("aS5KnnQosKY", "WEB", "CLAVE ESPECIAL and STREET MOB",
                        "Clave Especial - SIETE [Video Oficial]", 10_000_000L, 153, true, false),
                "SIETE", "Clave Especial", 136).accepted);
        assertFalse(YouTubeOfficialVideoScorer.score(
                cand("6dqUvbpIlBk", "WEB", "Herb Alpert",
                        "Herb Alpert - Ladyfingers (Unofficial Video)", 2_000_000L, 165, true, false),
                "Ladyfingers", "Herb Alpert", 165).accepted);
    }
}
