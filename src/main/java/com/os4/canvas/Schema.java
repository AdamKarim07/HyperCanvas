// SPDX-License-Identifier: AGPL-3.0-only
package com.os4.canvas;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import android.widget.RemoteViews;
import java.util.*;

final class Schema {
    private Schema() {}

    static boolean hostPlaysVideos(Context c) { return hostHas(c, "hypercanvas.videoCovers"); }

    static boolean hostHas(Context c, String flag) {
        try {
            Bundle m = c.getPackageManager().getApplicationInfo("top.yzc26623.HMCEnhanced",
                    android.content.pm.PackageManager.GET_META_DATA).metaData;
            return m != null && m.getBoolean(flag);
        } catch (Exception e) { return false; }
    }

    static Bundle build(Context context, String localeTag, boolean dark, boolean spotifyLoaded,
                        int cached, long spBytes, int appleCached, long amBytes, int ytCached, long ytBytes,
                        boolean spOn, boolean amOn, boolean ytOn) {
        Context c = context;
        if (localeTag != null) {
            Configuration cfg = new Configuration(context.getResources().getConfiguration());
            cfg.setLocale(Locale.forLanguageTag(localeTag));
            c = context.createConfigurationContext(cfg);
        }

        Bundle enabled = item(c, "switch", "enabled", R.string.schema_canvas, R.string.schema_canvas_summary);
        Bundle renderer = item(c, "choice", "renderer", R.string.schema_renderer, R.string.schema_renderer_summary, "enabled");
        renderer.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_renderer_texture), c.getString(R.string.schema_renderer_gles))));
        Bundle glass = item(c, "switch", "clockGlass", R.string.schema_clock_glass, R.string.schema_clock_glass_summary, "enabled", "renderer=0");
        Bundle bandMode = item(c, "choice", "bandMode", R.string.schema_band_mode, R.string.schema_band_mode_summary, "enabled");
        bandMode.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_band_mode_fluid),
                c.getString(R.string.schema_band_mode_static),
                c.getString(R.string.schema_band_mode_off))));

        Bundle source = item(c, "choice", "canvasSource", R.string.schema_source, R.string.schema_source_summary, "enabled");
        source.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_source_sp_am_yt),
                c.getString(R.string.schema_source_am_sp_yt),
                c.getString(R.string.schema_source_yt_sp_am))));

        // Spotify controls
        Bundle spEnable = item(c, "switch", "spotifyEnabled", R.string.schema_spotify_enable, R.string.schema_spotify_enable_summary, "enabled");
        Bundle spScale = item(c, "choice", "spotifyScale", R.string.schema_spotify_scale, R.string.schema_spotify_scale_summary, "enabled", "spotifyEnabled");
        spScale.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_spotify_scale_standard),
                c.getString(R.string.schema_spotify_scale_fill))));
        Bundle spBlock = item(c, "switch", "spotifyBlockInApp", R.string.schema_spotify_block_inapp, R.string.schema_spotify_block_inapp_summary, "enabled");
        Bundle spPrefetch = item(c, "switch", "spotifyPrefetch", R.string.schema_spotify_prefetch, R.string.schema_spotify_prefetch_summary, "enabled", "spotifyEnabled");
        Bundle spClear = action(c, "clearSpotifyCache", R.string.schema_spotify_clear, R.string.schema_spotify_clear_summary, "enabled");

        // Apple Music controls
        Bundle amEnable = item(c, "switch", "appleEnabled", R.string.schema_apple_enable, R.string.schema_apple_enable_summary, "enabled");
        Bundle appleShape = item(c, "choice", "appleShape", R.string.schema_apple_shape, R.string.schema_apple_shape_summary, "enabled", "appleEnabled");
        appleShape.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_apple_shape_tall_first),
                c.getString(R.string.schema_apple_shape_square),
                c.getString(R.string.schema_apple_shape_tall))));
        Bundle appleQuality = item(c, "choice", "appleQuality", R.string.schema_apple_quality, R.string.schema_apple_quality_summary, "enabled", "appleEnabled");
        appleQuality.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_apple_quality_light),
                c.getString(R.string.schema_apple_quality_balanced),
                c.getString(R.string.schema_apple_quality_best))));
        Bundle amClear = action(c, "clearAppleCache", R.string.schema_apple_clear, R.string.schema_apple_clear_summary, "enabled");

        // YouTube controls
        Bundle ytEnable = item(c, "switch", "ytEnabled", R.string.schema_yt_enable, R.string.schema_yt_enable_summary, "enabled");
        Bundle ytQuality = item(c, "choice", "ytQuality", R.string.schema_yt_quality, R.string.schema_yt_quality_summary, "enabled", "ytEnabled");
        ytQuality.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_yt_quality_light),
                c.getString(R.string.schema_yt_quality_balanced),
                c.getString(R.string.schema_yt_quality_best))));
        Bundle ytScale = item(c, "choice", "ytScale", R.string.schema_yt_scale, R.string.schema_yt_scale_summary, "enabled", "ytEnabled");
        ytScale.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_yt_scale_original),
                c.getString(R.string.schema_yt_scale_standard),
                c.getString(R.string.schema_yt_scale_fill))));
        Bundle ytSync = item(c, "switch", "ytSync", R.string.schema_yt_sync, R.string.schema_yt_sync_summary, "enabled", "ytEnabled");
        Bundle ytClear = action(c, "clearYouTubeCache", R.string.schema_yt_clear, R.string.schema_yt_clear_summary, "enabled");

        Bundle note = item(c, "text", null, 0, 0);
        note.putString("text", c.getString(R.string.schema_note));

        String tDisp = c.getString(R.string.schema_group_display);
        String tSrc = c.getString(R.string.schema_group_sources);
        String tFx = c.getString(R.string.schema_group_effects);
        boolean views = hostHas(context, "hypercanvas.spotifyCard");
        boolean videos = hostPlaysVideos(context);

        ArrayList<Bundle> groups = new ArrayList<>();
        groups.add(group(null, null, enabled));

        // Display tab
        groups.add(group(tDisp, null, renderer));
        groups.add(group(tDisp, null,
                item(c, "switch", "showInPill", R.string.schema_show_in_pill, R.string.schema_show_in_pill_summary, "enabled"),
                glass, bandMode));

        // Sources tab: Priority
        groups.add(group(tSrc, c.getString(R.string.schema_section_priority), source));

        // Sources tab: Spotify
        if (views) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_spotify), spotifyCard(c, dark, spotifyLoaded, cached, spBytes, spOn)));
            if (videos) groups.add(group(tSrc, null, spEnable, style(c, "styleSpotify", "spotifyEnabled"), spScale, spBlock, spPrefetch, spClear));
            else groups.add(group(tSrc, null, spEnable, spScale, spBlock, spPrefetch, spClear));
        } else {
            if (videos) groups.add(group(tSrc, c.getString(R.string.schema_section_spotify), spEnable, style(c, "styleSpotify", "spotifyEnabled"), spScale, spBlock, spPrefetch, spClear));
            else groups.add(group(tSrc, c.getString(R.string.schema_section_spotify), spEnable, spScale, spBlock, spPrefetch, spClear));
        }

        // Sources tab: Apple Music
        if (views) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_apple), appleCard(c, dark, appleCached, amBytes, amOn)));
            if (videos) groups.add(group(tSrc, null, amEnable, style(c, "styleApple", "appleEnabled"), appleShape, appleQuality, amClear));
            else groups.add(group(tSrc, null, amEnable, appleShape, appleQuality, amClear));
        } else {
            if (videos) groups.add(group(tSrc, c.getString(R.string.schema_section_apple), amEnable, style(c, "styleApple", "appleEnabled"), appleShape, appleQuality, amClear));
            else groups.add(group(tSrc, c.getString(R.string.schema_section_apple), amEnable, appleShape, appleQuality, amClear));
        }

        // Sources tab: YouTube
        if (views) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_youtube), youtubeCard(c, dark, ytCached, ytBytes, ytOn)));
            if (videos) groups.add(group(tSrc, null, ytEnable, style(c, "styleYouTube", "ytEnabled"), ytQuality, ytScale, ytSync, ytClear));
            else groups.add(group(tSrc, null, ytEnable, ytQuality, ytScale, ytSync, ytClear));
        } else {
            if (videos) groups.add(group(tSrc, c.getString(R.string.schema_section_youtube), ytEnable, style(c, "styleYouTube", "ytEnabled"), ytQuality, ytScale, ytSync, ytClear));
            else groups.add(group(tSrc, c.getString(R.string.schema_section_youtube), ytEnable, ytQuality, ytScale, ytSync, ytClear));
        }

        if (!videos) {
            Bundle u = item(c, "text", null, 0, 0);
            u.putString("text", c.getString(R.string.schema_update_host));
            groups.add(group(tSrc, null, u));
        }

        // Effects tab
        groups.add(group(tFx, c.getString(R.string.schema_section_backdrop), slider(c, "dim", R.string.schema_dim, 80, 35, "%")));
        groups.add(group(tFx, c.getString(R.string.schema_section_cover),
                slider(c, "blur", R.string.schema_cover_blur, 40, 18, ""),
                slider(c, "coverDim", R.string.schema_cover_dim, 80, 45, "%")));
        if (!views) {
            Bundle cache = item(c, "text", "count", 0, 0, "enabled");
            cache.putString("text", c.getString(R.string.schema_cache));
            groups.add(group(tFx, null, cache));
        }
        groups.add(group(null, null, note));

        Bundle out = new Bundle();
        out.putParcelableArrayList("groups", groups);
        return out;
    }

    private static String fmtSize(long bytes) {
        if (bytes < 1024L * 1024L) return (bytes / 1024L) + " KB";
        double mb = bytes / (1024.0 * 1024.0);
        if (mb < 1024.0) return String.format(Locale.US, "%.0f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private static Bundle spotifyCard(Context c, boolean dark, boolean loaded, int cached, long bytes, boolean on) {
        boolean scoped = ScopeRequester.spotifyScoped();
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_spotify_hook));
        int statusText = !on ? R.string.schema_spotify_off
                : !scoped ? R.string.schema_spotify_unhooked
                : loaded ? R.string.schema_spotify_running
                : R.string.schema_spotify_hooked;
        card.setTextViewText(R.id.summary, c.getString(statusText) + "\n" + c.getString(R.string.schema_cache, cached, fmtSize(bytes)));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000);
        card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, R.drawable.ic_state_spotify);
        if (!on) {
            card.setInt(R.id.icon, "setColorFilter", 0xFF8E8E93);
            card.setInt(R.id.card, "setBackgroundColor", 0x1A808080);
        } else if (scoped && loaded) {
            card.setInt(R.id.card, "setBackgroundColor", 0x361DB954);
        } else if (scoped) {
            card.setInt(R.id.icon, "setColorFilter", 0xFFE0A100);
            card.setInt(R.id.card, "setBackgroundColor", 0x33E0A100);
        } else {
            card.setInt(R.id.icon, "setColorFilter", 0xFFDC3545);
            card.setInt(R.id.card, "setBackgroundColor", 0x33DC3545);
        }
        Bundle b = item(c, "view", null, 0, 0);
        b.putParcelable("views", card);
        if (on && (!scoped || !loaded)) b.putString("method", scoped ? "restartSpotify" : "requestSpotify");
        return b;
    }

    private static Bundle appleCard(Context c, boolean dark, int cached, long bytes, boolean on) {
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_section_apple));
        card.setTextViewText(R.id.summary, c.getString(on ? R.string.schema_apple_summary : R.string.schema_apple_off)
                + "\n" + c.getString(R.string.schema_cache_apple, cached, fmtSize(bytes)));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000);
        card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, R.drawable.ic_state_apple);
        card.setInt(R.id.icon, "setColorFilter", on ? 0xFFD946EF : 0xFF8E8E93);
        card.setInt(R.id.card, "setBackgroundColor", on ? 0x38D946EF : 0x1A808080);
        Bundle b = item(c, "view", null, 0, 0);
        b.putParcelable("views", card);
        return b;
    }

    private static Bundle youtubeCard(Context c, boolean dark, int cached, long bytes, boolean on) {
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_yt_title));
        card.setTextViewText(R.id.summary, c.getString(on ? R.string.schema_yt_active : R.string.schema_yt_off)
                + "\n" + c.getString(R.string.schema_cache_yt, cached, fmtSize(bytes)));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000);
        card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, R.drawable.ic_state_youtube);
        if (!on) card.setInt(R.id.icon, "setColorFilter", 0xFF8E8E93);
        card.setInt(R.id.card, "setBackgroundColor", on ? 0x38FF0033 : 0x1A808080);
        Bundle b = item(c, "view", null, 0, 0);
        b.putParcelable("views", card);
        return b;
    }

    private static Bundle item(Context c, String type, String key, int title, int summary, String... req) {
        Bundle b = new Bundle();
        b.putString("type", type);
        if (key != null) b.putString("key", key);
        if (title != 0) b.putString("title", c.getString(title));
        if (summary != 0) b.putString("summary", c.getString(summary));
        if (req.length > 0) b.putStringArray("requires", req);
        return b;
    }

    private static Bundle action(Context c, String method, int title, int summary, String... req) {
        Bundle b = item(c, "action", null, title, summary, req);
        b.putString("method", method);
        return b;
    }

    private static Bundle style(Context c, String key, String providerToggle) {
        Bundle b = item(c, "choice", key, R.string.schema_style, R.string.schema_style_summary, "enabled", providerToggle);
        b.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
                c.getString(R.string.schema_style_full), c.getString(R.string.schema_style_cover))));
        b.putInt("fullCover", 1);
        return b;
    }

    private static Bundle slider(Context c, String key, int title, int max, int detent, String unit) {
        Bundle b = item(c, "slider", key, title, 0, "enabled");
        b.putInt("min", 0);
        b.putInt("max", max);
        b.putInt("detent", detent);
        b.putString("unit", unit);
        return b;
    }

    private static Bundle group(String tab, String title, Bundle... items) {
        Bundle b = new Bundle();
        if (tab != null) b.putString("tab", tab);
        if (title != null) b.putString("title", title);
        b.putParcelableArrayList("items", new ArrayList<>(Arrays.asList(items)));
        return b;
    }
}
