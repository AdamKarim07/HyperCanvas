// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java scorer and landscape/4:3 non-AV1 stream selector for official YouTube MVs. */
final class YouTubeOfficialVideoScorer {
    static final double MIN_SCORE = 60.0;
    static final double EARLY_STOP_SCORE = 110.0;
    static final int QUALITY_LIGHT = 0;    // 480p preferred
    static final int QUALITY_BALANCED = 1; // 720p preferred
    static final int QUALITY_BEST = 2;     // 1080p preferred

    private static final double MIN_LANDSCAPE_RATIO = 1.25; // allows classic 4:3 (1.33), blocks square/portrait
    private static final double MAX_LANDSCAPE_RATIO = 2.55;
    private static final long MIN_UNVERIFIED_VIEWS = 10_000L;
    private static final long HIGH_VIEW_OMV_THRESHOLD = 25_000_000L;
    private static final int RE_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern NON_ASCII = Pattern.compile("[^\\x00-\\x7F]");
    private static final Pattern BASE_TITLE_PARENS = Pattern.compile("\\s*[\\[(][^\\])]*[\\])]");
    private static final Pattern BASE_TITLE_SUFFIX = Pattern.compile(
            "\\s+[-\\u2013\\u2014|]\\s*(?:from\\s+.+|music\\s+from\\s+.+|soundtrack\\b.*|ost\\b.*|theme\\b.*|bonus\\s+track.*|single\\s+version.*|album\\s+version.*|radio\\s+edit.*|explicit.*|clean\\b.*|deluxe.*|remaster(?:ed)?.*|anniversary.*|special\\s+edition.*|expanded.*|\\d{4}\\s+remaster.*|official.*|music\\s+video.*|video\\b.*|m/?v\\b.*|lyrics?.*|audio\\b.*|visualizer.*|visualiser.*|live\\b.*|remix\\b.*|feat\\.?.*|ft\\.?.*|with\\s+.*)$",
            RE_FLAGS);
    private static final Pattern PRIMARY_ARTIST_SPLIT = Pattern.compile(
            ",|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b", RE_FLAGS);
    private static final Pattern ARTIST_SPLIT = Pattern.compile(
            ",|&|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bx\\b", RE_FLAGS);
    private static final Pattern TOPIC_CHANNEL = Pattern.compile("-\\s*topic$", RE_FLAGS);
    private static final Pattern BAD_CHANNEL = Pattern.compile(
            "\\b(lyrics?|lirik|subtone|bass|slowed|reverb|sped|daycore|nightcore|reaction|karaoke|covers?|edits?|vibes?|anthems?|sounds?|mixes?|traduc\\w*|tunetalk|bestof)\\b",
            RE_FLAGS);
    private static final Pattern CORP_PROMO_CHANNEL = Pattern.compile(
            "\\b(?:prime\\s*video|amazon\\s*prime|netflix|disney|pixar|marvel|lucasfilm|hbo|hulu|apple\\s*tv|peacock|paramount|lionsgate|universal\\s*pictures|sony\\s*pictures|warner\\s*bros|a24)\\b",
            RE_FLAGS);
    private static final Pattern PUBLISHER_CHANNEL = Pattern.compile(
            "\\b(?:warner\\s*music|sony\\s*music|universal\\s*music|riot\\s*games|league\\s*of\\s*legends|atlantic\\s*records|republic\\s*records|interscope|columbia\\s*records|rca\\s*records|capitol\\s*records|elektra|def\\s*jam|epic\\s*records|island\\s*records|geffen|polydor|parlophone|emi|bmg|hybe\\s*labels|smtown|jyp\\s*entertainment|yg\\s*entertainment|88rising|fueled\\s*by\\s*ramen|sub\\s*pop|xl\\s*recordings|monstercat|spinnin)\\b",
            RE_FLAGS);
    private static final Pattern LOCALIZED_CHANNEL = Pattern.compile(
            "\\b(?:italia|espa[\\u00f1n]a|latam|latinoam[\\u00e9e]rica|brasil|brazil|france|deutschland|germany|japan|korea|india|m[\\u00e9e]xico|t[\\u00fcu]rkiye|turkey|polska|poland|malaysia|indonesia|philippines|singapore|thailand|vietnam|australia)\\b",
            RE_FLAGS);
    private static final Pattern OMV_TITLE = Pattern.compile(
            "\\bofficial\\s*(?:(?:hd|4k|8k|remastered|restored)\\s+){0,2}(?:music\\s*)?video(?:\\s+(?:hd|4k|8k))?\\b|\\bofficial\\s*m/?v\\b|[\\(\\[]\\s*(?:official\\s*)?(?:(?:hd|4k|remastered)\\s+)?(?:music\\s*video|m/?v)(?:\\s+(?:hd|4k))?\\s*[\\)\\]]|\\bv[\\u00edi]deo\\s*(?:musical\\s*)?oficial\\b|\\bclipe\\s*oficial\\b|\\bclip\\s*officiel\\b|\\boffizielles\\s*(?:musik)?video\\b|\\bvideo\\s*ufficiale\\b|\\bresmi\\s*klip\\b",
            RE_FLAGS);
    private static final Pattern OMV_EXPLICIT = Pattern.compile(
            "\\bofficial\\s*(?:(?:hd|4k|8k|remastered|restored)\\s+){0,2}music\\s*video(?:\\s+(?:hd|4k|8k))?\\b|\\bofficial\\s*m/?v\\b|[\\(\\[]\\s*(?:official\\s*)?(?:(?:hd|4k|remastered)\\s+)?m/?v\\s*[\\)\\]]",
            RE_FLAGS);
    private static final Pattern VEVO_SESSION_TITLE = Pattern.compile(
            "\\bvevo\\s*(?:studios?|ctrl|dscvr|lift|presents?|live)\\b", RE_FLAGS);
    private static final Pattern SING_ALONG = Pattern.compile("\\bsing[\\s-]*along\\b", RE_FLAGS);
    private static final Pattern EXTRA_FEAT = Pattern.compile(
            "\\b(?:feat\\.?|ft\\.?|featuring)\\b", RE_FLAGS);
    private static final Pattern VIEWS_RE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*([KMB])?\\s*views?", RE_FLAGS);
    private static final Pattern DUR_RE = Pattern.compile("^(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$");

    private static final String[][] BAD_TITLE_RULES = {
            {"bass_boost", "\\bbass\\s*boost(?:ed)?\\b"},
            {"lyrics", "\\blyrics?\\b|\\blyric\\s*video\\b|\\blirik\\b|\\bletra\\b|\\bcolor\\s*coded\\b"},
            {"sub_trans", "\\btraducid[ao]\\b|\\btradu[\\u00e7c][\\u00e3a]o\\b|\\bsubtitulad[ao]\\b|\\bsubtitl\\w*\\b|\\b(?:esp|eng|pt|fr|ar)\\s+sub\\b|\\bsub\\s+(?:esp|espa[\\u00f1n]ol|eng|pt|fr|indo|ar)\\b|\\bespa[\\u00f1n]ol\\b"},
            {"dub_lang", "\\bin\\s+italiano\\b|\\bcanzone\\s+completa\\b|\\ben\\s+espa[\\u00f1n]ol\\b|\\bespa[\\u00f1n]ol\\s+latino\\b|\\bcastellano\\b|\\bversion\\s+fran[\\u00e7c]aise\\b|\\ben\\s+fran[\\u00e7c]ais\\b|\\bauf\\s+deutsch\\b|\\bem\\s+portugu[\\u00eae]s\\b|\\bdublad[ao]\\b|\\bdubbed\\b|\\b(?:hindi|japanese|korean|russian|portuguese|french|german|spanish|italian)\\s+version\\b"},
            {"speed_mod", "\\bslowed\\b|\\breverb\\b|\\bsped\\s*up\\b|\\bspeed\\s*up\\b|\\bdaycore\\b|\\bnightcore\\b|\\b8d\\b"},
            {"long_edit", "\\b\\d+\\s*hours?\\b|\\bextended\\b"},
            {"reaction", "\\breaction\\b|\\bfirst\\s*listen\\b"},
            {"live", "\\blive\\b|\\btiny\\s*desk\\b|\\bopen\\s*mic\\b|\\bunplugged\\b|\\bperformance\\b|\\bin\\s+studio\\b|\\bsession\\b|\\bconcert\\b|\\bfestival\\b"},
            {"visualizer", "\\bvisualiz(?:er|ation)\\b|\\bvisualis(?:er|ation)\\b"},
            {"alt_ver", "\\bcover\\b|\\bkaraoke\\b|\\bremix\\b|\\binstrumental\\b|\\bacapp?ella\\b|\\bmashup\\b|\\bparody\\b|\\bpiano\\b|\\bacoustic\\b|\\bclean\\s*version\\b"},
            {"fan_edit", "\\banimatic\\b|\\bbut\\s+everyone\\b|\\bbut\\s+every\\s+time\\b|\\bflipaclip\\b|\\bgacha\\b|\\broblox\\b|\\bminecraft\\b|\\bsfm\\b|\\bmmd\\b|\\bamv\\b|\\bfan\\s*(?:made|video|mv|edit)\\b"},
            {"promo", "\\bteaser\\b|\\btrailer\\b|\\bbehind\\s*the\\s*scenes\\b|\\bmaking\\s*of\\b|\\bdance\\s*practice\\b|\\bshorts?\\b|\\bvertical\\b|\\bpromo\\b|\\bsnippet\\b|\\bpreview\\b|\\bfull\\s+episode\\b"},
            {"audio_only", "\\bofficial\\s*audio\\b|[\\(\\[]\\s*(?:official\\s*)?audio\\s*[\\)\\]]|\\baudio\\s*only\\b"},
            {"animated", "\\b(?:official\\s+)?animated\\s+video\\b"},
            {"unofficial", "\\bunofficial\\b"},
    };

    private static final Pattern[] BAD_TITLE_PATTERNS;
    static {
        BAD_TITLE_PATTERNS = new Pattern[BAD_TITLE_RULES.length];
        for (int i = 0; i < BAD_TITLE_RULES.length; i++) {
            BAD_TITLE_PATTERNS[i] = Pattern.compile(BAD_TITLE_RULES[i][1], RE_FLAGS);
        }
    }

    private static final Set<Integer> AV1_ITAGS = new HashSet<>(Arrays.asList(
            394, 395, 396, 397, 398, 399, 400, 401, 571, 694, 695, 696, 697, 698, 699, 700, 701, 702));
    private static final Set<Integer> VP9_ITAGS = new HashSet<>(Arrays.asList(
            242, 243, 244, 247, 248, 302, 303));
    private static final Set<Integer> ITAGS_1080 = new HashSet<>(Arrays.asList(248, 303, 137, 299));
    private static final Set<Integer> ITAGS_720 = new HashSet<>(Arrays.asList(247, 302, 136, 298));
    private static final Set<Integer> ITAGS_480 = new HashSet<>(Arrays.asList(244, 135));
    private static final Set<Integer> ITAGS_360 = new HashSet<>(Arrays.asList(243, 134));

    private YouTubeOfficialVideoScorer() {}

    static final class Candidate {
        final String videoId;
        final String musicVideoType;
        final String ytmTitle;
        final long views;
        final int durationSec; // -1 if unknown
        String author;
        String rawTitle;
        boolean verifiedChannel;
        boolean verifiedArtist;

        Candidate(String videoId, String musicVideoType, String ytmTitle, long views, int durationSec) {
            this.videoId = videoId;
            this.musicVideoType = musicVideoType == null ? "" : musicVideoType;
            this.ytmTitle = ytmTitle == null ? "" : ytmTitle;
            this.views = Math.max(0L, views);
            this.durationSec = durationSec;
        }
    }

    static final class ScoredCandidate {
        final Candidate candidate;
        final double score;
        final String reason;

        ScoredCandidate(Candidate candidate, double score, String reason) {
            this.candidate = candidate;
            this.score = score;
            this.reason = reason;
        }
    }

    static final class ScoreResult {
        final boolean accepted;
        final double score;
        final String reason;

        private ScoreResult(boolean accepted, double score, String reason) {
            this.accepted = accepted;
            this.score = score;
            this.reason = reason;
        }

        static ScoreResult accept(double score, String reason) {
            return new ScoreResult(true, Math.round(score * 10.0) / 10.0, reason);
        }

        static ScoreResult reject(String reason) {
            return new ScoreResult(false, Double.NEGATIVE_INFINITY, reason);
        }
    }

    static final class StreamFormat {
        final int itag;
        final String url;
        final String mimeType;
        final int width;
        final int height;
        final int fps;
        final long contentLength;
        final int bitrate;

        StreamFormat(int itag, String url, String mimeType, int width, int height,
                     int fps, long contentLength, int bitrate) {
            this.itag = itag;
            this.url = url == null ? "" : url;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.contentLength = Math.max(0L, contentLength);
            this.bitrate = Math.max(0, bitrate);
        }

        String ext() {
            return mimeType.toLowerCase(Locale.ROOT).startsWith("video/webm") ? "webm" : "mp4";
        }

        String label() {
            String codec = isVp9(this) ? "vp9" : (mimeType.toLowerCase(Locale.ROOT).contains("avc1") ? "h264" : "other");
            return resLabel(this) + "-" + codec + "-" + itag;
        }
    }

    static String normalizeAlphaNum(String raw) {
        if (raw == null) return "";
        String folded = Normalizer.normalize(raw, Normalizer.Form.NFD);
        folded = DIACRITICS.matcher(folded).replaceAll("");
        return NON_ALNUM.matcher(folded.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    static String baseTitle(String raw) {
        if (raw == null) return "";
        String s = BASE_TITLE_PARENS.matcher(raw).replaceAll("");
        s = BASE_TITLE_SUFFIX.matcher(s).replaceAll("").trim();
        return normalizeAlphaNum(s).isEmpty() ? raw.trim() : s;
    }

    static boolean titleMatches(String candidateTitle, String queryTitle) {
        if (candidateTitle == null || candidateTitle.isEmpty()) return true;
        String tNorm = normalizeAlphaNum(baseTitle(queryTitle));
        if (tNorm.length() < 2) return true;
        return normalizeAlphaNum(candidateTitle).contains(tNorm);
    }

    static boolean hasOmvTitleHint(String candidateTitle) {
        if (candidateTitle == null || candidateTitle.isEmpty()) return false;
        return OMV_TITLE.matcher(candidateTitle.toLowerCase(Locale.ROOT)).find();
    }

    static String primaryArtist(String raw) {
        if (raw == null) return "";
        String[] parts = PRIMARY_ARTIST_SPLIT.split(raw, 2);
        String p = parts.length > 0 ? parts[0].trim() : raw.trim();
        return p.isEmpty() ? raw.trim() : p;
    }

    static String secondaryArtist(String raw) {
        if (raw == null) return "";
        String[] parts = ARTIST_SPLIT.split(raw);
        if (parts.length < 2) return "";
        String first = normalizeAlphaNum(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            String cand = parts[i].trim();
            String n = normalizeAlphaNum(cand);
            if (!n.isEmpty() && !n.equals(first)) return cand;
        }
        return "";
    }

    static long parseViews(String meta) {
        if (meta == null || meta.isEmpty()) return 0L;
        Matcher m = VIEWS_RE.matcher(meta.replace(",", ""));
        if (!m.find()) return 0L;
        try {
            double num = Double.parseDouble(m.group(1));
            String suffix = m.group(2);
            double mult = 1.0;
            if (suffix != null) {
                switch (suffix.toUpperCase(Locale.ROOT)) {
                    case "K": mult = 1_000.0; break;
                    case "M": mult = 1_000_000.0; break;
                    case "B": mult = 1_000_000_000.0; break;
                    default: break;
                }
            }
            return (long) (num * mult);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    static int parseDurationSeconds(String meta) {
        if (meta == null || meta.isEmpty()) return -1;
        String[] parts = meta.split("\\u2022");
        for (int i = parts.length - 1; i >= 0; i--) {
            Matcher m = DUR_RE.matcher(parts[i].trim());
            if (m.matches()) {
                int a = Integer.parseInt(m.group(1));
                int b = Integer.parseInt(m.group(2));
                String c = m.group(3);
                return (c != null) ? (a * 3600 + b * 60 + Integer.parseInt(c)) : (a * 60 + b);
            }
        }
        return -1;
    }

    static boolean hasBadTitle(String rawTitle, String queryTitle) {
        return rejectReasonForTitle(rawTitle, queryTitle) != null;
    }

    static String rejectReasonForTitle(String rawTitle, String queryTitle) {
        if (rawTitle == null || rawTitle.isEmpty()) return null;
        String rawLow = rawTitle.toLowerCase(Locale.ROOT);
        if (VEVO_SESSION_TITLE.matcher(rawLow).find()) return "rej:vevo_session";
        String qtLow = queryTitle == null ? "" : queryTitle.toLowerCase(Locale.ROOT);
        for (int i = 0; i < BAD_TITLE_RULES.length; i++) {
            Pattern p = BAD_TITLE_PATTERNS[i];
            if (p.matcher(rawLow).find() && !p.matcher(qtLow).find()) {
                return "rej:" + BAD_TITLE_RULES[i][0];
            }
        }
        return null;
    }

    static boolean isDurationPlausible(int durationSec, int targetSec) {
        if (durationSec <= 0) return true;
        if (durationSec >= 600) return false;
        if (targetSec <= 0) return true;
        int over = durationSec - targetSec;
        int under = targetSec - durationSec;
        return under <= 45 && over <= 240 && durationSec <= targetSec * 3.0;
    }

    static ScoreResult score(Candidate c, String queryTitle, String queryArtist, int targetSec) {
        if (c == null || c.author == null || c.author.trim().isEmpty()
                || c.rawTitle == null || c.rawTitle.trim().isEmpty()) {
            return ScoreResult.reject("missing_meta");
        }
        if (!"MUSIC_VIDEO_TYPE_OMV".equals(c.musicVideoType) && !"WEB".equals(c.musicVideoType)) {
            return ScoreResult.reject("rej:not_omv");
        }

        String rawTitle = c.rawTitle;
        String author = c.author.trim();
        String rawLow = rawTitle.toLowerCase(Locale.ROOT);
        String qtLow = queryTitle == null ? "" : queryTitle.toLowerCase(Locale.ROOT);
        String qaLow = queryArtist == null ? "" : queryArtist.toLowerCase(Locale.ROOT);

        String badTitle = rejectReasonForTitle(rawTitle, queryTitle);
        if (badTitle != null) return ScoreResult.reject(badTitle);

        String tNorm = normalizeAlphaNum(baseTitle(queryTitle));
        String rawNorm = normalizeAlphaNum(rawTitle);
        if (!tNorm.isEmpty() && !rawNorm.contains(tNorm)) {
            return ScoreResult.reject("rej:title_mismatch");
        }

        if (!isDurationPlausible(c.durationSec, targetSec)) {
            return ScoreResult.reject("rej:dur(" + c.durationSec + "s)");
        }

        List<String> artists = new ArrayList<>();
        if (queryArtist != null) {
            for (String part : ARTIST_SPLIT.split(queryArtist)) {
                String n = normalizeAlphaNum(part);
                if (!n.isEmpty()) artists.add(n);
            }
        }
        String primary = artists.isEmpty() ? "" : artists.get(0);
        String aNorm = normalizeAlphaNum(author);
        if (TOPIC_CHANNEL.matcher(author).find()) return ScoreResult.reject("rej:topic_chan");

        boolean isBadChan = BAD_CHANNEL.matcher(author).find()
                && (queryArtist == null || !BAD_CHANNEL.matcher(queryArtist).find());
        if (isBadChan) return ScoreResult.reject("rej:bad_chan");

        boolean isVevo = aNorm.endsWith("vevo");
        boolean isOfficialPrimary = !primary.isEmpty() && isPrimaryArtistChannel(author, aNorm, primary);
        boolean isOfficialSecondary = !isOfficialPrimary && matchesSecondaryArtist(aNorm, artists);
        boolean isCorpPromo = CORP_PROMO_CHANNEL.matcher(author).find();
        boolean isPublisher = !isOfficialPrimary && !isOfficialSecondary && !isCorpPromo
                && isPublisherChannel(author, aNorm);
        boolean isOac = !isOfficialPrimary && !isOfficialSecondary && !isPublisher && !isCorpPromo
                && c.verifiedArtist;

        if (!isOfficialPrimary && isCorpPromo) {
            return ScoreResult.reject("rej:corp_promo");
        }

        if (!c.verifiedArtist && !c.verifiedChannel && !isPublisher && !isVevo
                && c.views > 0L && c.views < MIN_UNVERIFIED_VIEWS) {
            return ScoreResult.reject("rej:tiny_unver");
        }

        boolean primaryInTitle = !primary.isEmpty() && rawNorm.contains(primary);
        boolean secondaryInTitle = false;
        if (!primaryInTitle) {
            for (int i = 1; i < artists.size(); i++) {
                String sec = artists.get(i);
                if (sec.length() >= 3 && rawNorm.contains(sec)) {
                    secondaryInTitle = true;
                    break;
                }
            }
        }

        boolean hasLocalized = false;
        if (!isOfficialPrimary && !isOfficialSecondary
                && !NON_ASCII.matcher(qtLow).find() && !NON_ASCII.matcher(qaLow).find()) {
            Matcher lm = LOCALIZED_CHANNEL.matcher(author);
            if (lm.find()) {
                String tok = lm.group(0).toLowerCase(Locale.ROOT);
                if (!qtLow.contains(tok) && !qaLow.contains(tok)) {
                    hasLocalized = true;
                }
            }
        }

        boolean hasOmvTitle = OMV_TITLE.matcher(rawLow).find();
        boolean hasOmvExplicit = OMV_EXPLICIT.matcher(rawLow).find();
        boolean closeDur = targetSec <= 0 || c.durationSec <= 0
                || ((targetSec - c.durationSec) <= 30 && (c.durationSec - targetSec) <= 60);
        boolean isHighViewOmv = !isOfficialPrimary && !isOfficialSecondary && !isPublisher && !isOac
                && !isVevo && !hasLocalized && hasOmvExplicit && primaryInTitle && closeDur
                && c.views >= HIGH_VIEW_OMV_THRESHOLD;

        if (!isOfficialPrimary && !isOfficialSecondary && !isPublisher && !isOac && !isHighViewOmv) {
            return ScoreResult.reject("rej:unofficial_chan");
        }
        if (hasLocalized) {
            return ScoreResult.reject("rej:loc_chan");
        }
        if (!hasOmvTitle && !isOfficialPrimary) {
            return ScoreResult.reject("rej:not_omv_title");
        }
        if ((isPublisher || isOac) && !primaryInTitle && !secondaryInTitle && !artists.isEmpty()) {
            return ScoreResult.reject("rej:artist_mismatch");
        }

        double score = 0.0;
        StringBuilder reasons = new StringBuilder();

        if (isOfficialPrimary) {
            score += 45.0;
            append(reasons, isVevo ? "vevo_omv+45" : "chan+45");
        } else if (isOfficialSecondary) {
            score += 35.0;
            append(reasons, isVevo ? "feat_vevo+35" : "feat_chan+35");
        } else if (isPublisher) {
            score += 30.0;
            append(reasons, "pub+30");
        } else if (isOac) {
            score += 30.0;
            append(reasons, "oac+30");
        } else {
            score += 30.0;
            append(reasons, "hv_omv+30");
        }

        if (hasOmvExplicit) {
            score += 35.0;
            append(reasons, "omv+35");
        } else if (hasOmvTitle) {
            score += 30.0;
            append(reasons, "ov+30");
        } else {
            score += 10.0;
            append(reasons, "omv_plain+10");
        }

        if (SING_ALONG.matcher(rawLow).find() && !SING_ALONG.matcher(qtLow).find()) {
            score -= 5.0;
            append(reasons, "singalong-5");
        }

        if (primaryInTitle) {
            score += 15.0;
            append(reasons, "art_in_t+15");
        } else if (secondaryInTitle) {
            score += 10.0;
            append(reasons, "sec_in_t+10");
        }

        Matcher fm = EXTRA_FEAT.matcher(rawLow);
        if (fm.find() && !EXTRA_FEAT.matcher(qtLow).find()) {
            boolean alreadyCredited = false;
            String afterFeat = normalizeAlphaNum(rawTitle.substring(fm.end()));
            for (int i = 1; i < artists.size(); i++) {
                if (!artists.get(i).isEmpty() && afterFeat.startsWith(artists.get(i))) {
                    alreadyCredited = true;
                    break;
                }
            }
            if (!alreadyCredited) {
                score -= 15.0;
                append(reasons, "extra_feat-15");
            }
        }

        if (c.views > 0L) {
            double vPts = Math.min(20.0, 3.5 * Math.log10(c.views + 1.0));
            score += vPts;
            append(reasons, String.format(Locale.US, "views+%.1f", vPts));
        }

        if (targetSec > 0 && c.durationSec > 0) {
            int diff = Math.abs(c.durationSec - targetSec);
            if (diff <= 15) {
                score += 10.0;
                append(reasons, "dur+10");
            } else if (diff > 45) {
                score -= 15.0;
                append(reasons, "dur-15");
            }
        }

        return ScoreResult.accept(score, reasons.toString());
    }

    static List<ScoredCandidate> pickTop(List<Candidate> candidates, String queryTitle,
                                         String queryArtist, int targetSec, int maxCount) {
        List<ScoredCandidate> passed = new ArrayList<>();
        if (candidates == null || maxCount <= 0) return passed;
        for (Candidate c : candidates) {
            ScoreResult r = score(c, queryTitle, queryArtist, targetSec);
            if (r.accepted && r.score >= MIN_SCORE) {
                passed.add(new ScoredCandidate(c, r.score, r.reason));
            }
        }
        passed.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) return cmp;
            return Long.compare(b.candidate.views, a.candidate.views);
        });
        return passed.size() > maxCount ? new ArrayList<>(passed.subList(0, maxCount)) : passed;
    }

    static ScoredCandidate pickBest(List<Candidate> candidates, String queryTitle,
                                    String queryArtist, int targetSec) {
        List<ScoredCandidate> top = pickTop(candidates, queryTitle, queryArtist, targetSec, 1);
        return top.isEmpty() ? null : top.get(0);
    }

    static boolean isAv1(StreamFormat f) {
        if (f == null) return true;
        String mt = f.mimeType.toLowerCase(Locale.ROOT);
        return AV1_ITAGS.contains(f.itag) || mt.contains("av01") || mt.contains("codecs=\"av1");
    }

    static boolean isVp9(StreamFormat f) {
        if (f == null) return false;
        String mt = f.mimeType.toLowerCase(Locale.ROOT);
        return VP9_ITAGS.contains(f.itag) || mt.contains("vp9") || mt.contains("vp09");
    }

    static boolean isLandscape(StreamFormat f) {
        if (f == null) return false;
        if (f.width <= 0 || f.height <= 0) return true;
        double ratio = (double) f.width / (double) f.height;
        return ratio >= MIN_LANDSCAPE_RATIO && ratio <= MAX_LANDSCAPE_RATIO;
    }

    private static String resLabel(StreamFormat f) {
        if (isRes1080(f)) return "1080p";
        if (isRes720(f)) return "720p";
        if (isRes480(f)) return "480p";
        if (isRes360(f)) return "360p";
        return f.height + "p";
    }

    static boolean matchesQuality(int itag, int quality) {
        if (quality == QUALITY_LIGHT) return ITAGS_480.contains(itag);
        if (quality == QUALITY_BEST) return ITAGS_1080.contains(itag);
        return ITAGS_720.contains(itag);
    }

    private static boolean isRes1080(StreamFormat f) {
        return f.height == 1080 || (f.width >= 1880 && f.width <= 1960) || ITAGS_1080.contains(f.itag);
    }

    private static boolean isRes720(StreamFormat f) {
        return f.height == 720 || (f.width >= 1200 && f.width <= 1300) || ITAGS_720.contains(f.itag);
    }

    private static boolean isRes480(StreamFormat f) {
        return f.height == 480 || (f.width >= 800 && f.width <= 880) || ITAGS_480.contains(f.itag);
    }

    private static boolean isRes360(StreamFormat f) {
        return f.height == 360 || (f.width >= 600 && f.width <= 680) || ITAGS_360.contains(f.itag);
    }

    static List<StreamFormat> rankStreams(List<StreamFormat> formats, long maxBytes) {
        return rankStreams(formats, maxBytes, QUALITY_BALANCED);
    }

    static List<StreamFormat> rankStreams(List<StreamFormat> formats, long maxBytes, int quality) {
        List<StreamFormat> out = new ArrayList<>();
        if (formats == null) return out;
        for (StreamFormat f : formats) {
            if (f == null || !f.url.startsWith("https://")) continue;
            if (!f.mimeType.toLowerCase(Locale.ROOT).startsWith("video/")) continue;
            if (isAv1(f)) continue;
            if (!isLandscape(f)) continue;
            if (maxBytes > 0L && f.contentLength > maxBytes) continue;
            if (streamTier(f, quality) < 0) continue;
            out.add(f);
        }
        out.sort(Comparator
                .comparingInt((StreamFormat f) -> streamTier(f, quality))
                .thenComparingInt(f -> f.contentLength > 0L ? 0 : 1)
                .thenComparingLong(f -> f.contentLength > 0L ? f.contentLength : Long.MAX_VALUE)
                .thenComparingInt(f -> f.bitrate));
        return out;
    }

    static boolean hasOnlyNonLandscapeStreams(List<StreamFormat> formats, long maxBytes) {
        return hasOnlyNonLandscapeStreams(formats, maxBytes, QUALITY_BALANCED);
    }

    static boolean hasOnlyNonLandscapeStreams(List<StreamFormat> formats, long maxBytes, int quality) {
        if (formats == null || formats.isEmpty()) return false;
        boolean sawCandidate = false;
        for (StreamFormat f : formats) {
            if (f == null || !f.url.startsWith("https://")) continue;
            if (!f.mimeType.toLowerCase(Locale.ROOT).startsWith("video/")) continue;
            if (isAv1(f)) continue;
            if (maxBytes > 0L && f.contentLength > maxBytes) continue;
            if (streamTier(f, quality) < 0) continue;
            sawCandidate = true;
            if (isLandscape(f)) return false;
        }
        return sawCandidate;
    }

    static int streamTier(StreamFormat f) {
        return streamTier(f, QUALITY_BALANCED);
    }

    static int streamTier(StreamFormat f, int quality) {
        boolean vp9 = isVp9(f);
        boolean highFps = f.fps > 35;
        if (quality == QUALITY_LIGHT) {
            if (isRes480(f)) return vp9 ? 0 : 1;
            if (isRes720(f)) return vp9 ? (highFps ? 3 : 2) : (highFps ? 5 : 4);
            if (isRes360(f)) return vp9 ? 6 : 7;
            return -1;
        }
        if (quality == QUALITY_BEST) {
            // Prefer H.264 (137) over VP9 (248) at 1080p: Qualcomm VP9 allocates ~175 MB & stutters on seeks.
            if (isRes1080(f)) return vp9 ? (highFps ? 3 : 2) : (highFps ? 1 : 0);
            if (isRes720(f)) return vp9 ? (highFps ? 5 : 4) : (highFps ? 7 : 6);
            if (isRes480(f)) return vp9 ? 8 : 9;
            if (isRes360(f)) return vp9 ? 10 : 11;
            return -1;
        }
        if (isRes720(f)) return vp9 ? (highFps ? 1 : 0) : (highFps ? 3 : 2);
        if (isRes480(f)) return vp9 ? 4 : 5;
        if (isRes360(f)) return vp9 ? 6 : 7;
        return -1;
    }

    private static boolean matchesChannelForm(String aNorm, String artist, boolean allowMusicSuffix) {
        if (aNorm.equals(artist) || aNorm.equals(artist + "vevo") || aNorm.equals(artist + "official")
                || aNorm.equals(artist + "musicvevo")) {
            return true;
        }
        return allowMusicSuffix && (aNorm.equals(artist + "music") || aNorm.equals(artist + "officialchannel"));
    }

    private static boolean isPrimaryArtistChannel(String rawAuthor, String aNorm, String primary) {
        if (isExactArtistChannel(aNorm, primary, true)) return true;
        if (rawAuthor != null && rawAuthor.toLowerCase(Locale.ROOT).contains(" and ")) {
            for (String part : rawAuthor.split("(?i)\\s+and\\s+")) {
                String pn = normalizeAlphaNum(part);
                if (!pn.isEmpty() && isExactArtistChannel(pn, primary, true)) return true;
            }
        }
        return false;
    }

    private static boolean isExactArtistChannel(String aNorm, String artist, boolean allowMusicSuffix) {
        if (matchesChannelForm(aNorm, artist, allowMusicSuffix)) return true;
        if (artist.startsWith("the") && artist.length() > 5
                && matchesChannelForm(aNorm, artist.substring(3), allowMusicSuffix)) {
            return true;
        }
        if (aNorm.startsWith("the") && aNorm.length() > 5
                && matchesChannelForm(aNorm.substring(3), artist, allowMusicSuffix)) {
            return true;
        }
        return false;
    }

    private static boolean matchesSecondaryArtist(String aNorm, List<String> artists) {
        for (int i = 1; i < artists.size(); i++) {
            if (isExactArtistChannel(aNorm, artists.get(i), false)) return true;
        }
        return false;
    }

    private static boolean isPublisherChannel(String rawAuthor, String aNorm) {
        if (PUBLISHER_CHANNEL.matcher(rawAuthor).find()) return true;
        return aNorm.startsWith("sonymusic") || aNorm.startsWith("warnermusic")
                || aNorm.startsWith("universalmusic");
    }

    private static void append(StringBuilder sb, String item) {
        if (sb.length() > 0) sb.append(',');
        sb.append(item);
    }
}
