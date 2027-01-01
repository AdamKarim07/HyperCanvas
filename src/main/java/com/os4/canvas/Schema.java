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
            Bundle m = c.getPackageManager().getApplicationInfo("top.yzc26623.HMCEnhanced", android.content.pm.PackageManager.GET_META_DATA).metaData;
            return m != null && m.getBoolean(flag);
        } catch (Exception e) { return false; }
    }
    static Bundle build(Context context, String localeTag, boolean dark, boolean spotifyLoaded, int cached, int appleCached, int ytCached, int canvasSource) {
        Context c = context;
        if (localeTag != null) {
            Configuration cfg = new Configuration(context.getResources().getConfiguration());
            cfg.setLocale(Locale.forLanguageTag(localeTag));
            c = context.createConfigurationContext(cfg);
        }
        Bundle enabled = item(c, "switch", "enabled", R.string.schema_canvas, R.string.schema_canvas_summary);
        Bundle renderer = item(c, "choice", "renderer", R.string.schema_renderer, R.string.schema_renderer_summary, "enabled");
        renderer.putStringArrayList("choices", new ArrayList<>(Arrays.asList(c.getString(R.string.schema_renderer_texture), c.getString(R.string.schema_renderer_gles))));
        Bundle glass = item(c, "switch", "clockGlass", R.string.schema_clock_glass, R.string.schema_clock_glass_summary, "enabled", "renderer=0");
        Bundle source = item(c, "choice", "canvasSource", R.string.schema_source, R.string.schema_source_summary, "enabled");
        source.putStringArrayList("choices", new ArrayList<>(Arrays.asList(
            c.getString(R.string.schema_source_sp_am_yt), c.getString(R.string.schema_source_am_sp_yt),
            c.getString(R.string.schema_source_apple_only), c.getString(R.string.schema_source_spotify_only),
            c.getString(R.string.schema_source_youtube_only), c.getString(R.string.schema_source_sp_am),
            c.getString(R.string.schema_source_am_sp))));
        Bundle appleShape = item(c, "choice", "appleShape", R.string.schema_apple_shape, R.string.schema_apple_shape_summary, "enabled");
        appleShape.putStringArrayList("choices", new ArrayList<>(Arrays.asList(c.getString(R.string.schema_apple_shape_tall_first), c.getString(R.string.schema_apple_shape_square), c.getString(R.string.schema_apple_shape_tall))));
        Bundle appleQuality = item(c, "choice", "appleQuality", R.string.schema_apple_quality, R.string.schema_apple_quality_summary, "enabled");
        appleQuality.putStringArrayList("choices", new ArrayList<>(Arrays.asList(c.getString(R.string.schema_apple_quality_light), c.getString(R.string.schema_apple_quality_balanced), c.getString(R.string.schema_apple_quality_best))));
        Bundle note = item(c, "text", null, 0, 0); note.putString("text", c.getString(R.string.schema_note));

        String tDisp = c.getString(R.string.schema_group_display), tSrc = c.getString(R.string.schema_group_sources), tFx = c.getString(R.string.schema_group_effects);
        boolean views = hostHas(context, "hypercanvas.spotifyCard"), videos = hostPlaysVideos(context), spInst = installed(context, "com.spotify.music");
        ArrayList<Bundle> groups = new ArrayList<>();
        groups.add(group(null, null, enabled));
        groups.add(group(tDisp, null, renderer));
        groups.add(group(tDisp, null, item(c, "switch", "showInPill", R.string.schema_show_in_pill, R.string.schema_show_in_pill_summary, "enabled"), glass));
        groups.add(group(tSrc, c.getString(R.string.schema_section_priority), source));

        if (views && spInst) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_spotify), spotifyCard(c, dark, spotifyLoaded, cached)));
            if (videos) groups.add(group(tSrc, null, style(c, "styleSpotify")));
        } else if (videos) groups.add(group(tSrc, c.getString(R.string.schema_section_spotify), style(c, "styleSpotify")));

        if (views) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_apple), appleCard(c, dark, appleCached)));
            groups.add(group(tSrc, null, videos ? style(c, "styleApple") : appleShape, videos ? appleShape : appleQuality, videos ? appleQuality : note));
        } else groups.add(group(tSrc, c.getString(R.string.schema_section_apple), appleShape, appleQuality));

        if (views) {
            groups.add(group(tSrc, c.getString(R.string.schema_section_youtube), youtubeCard(c, dark, ytCached, canvasSource)));
            if (videos) groups.add(group(tSrc, null, style(c, "styleYouTube")));
        } else if (videos) groups.add(group(tSrc, c.getString(R.string.schema_section_youtube), style(c, "styleYouTube")));

        if (!videos) { Bundle u = item(c, "text", null, 0, 0); u.putString("text", c.getString(R.string.schema_update_host)); groups.add(group(tSrc, null, u)); }
        groups.add(group(tFx, c.getString(R.string.schema_section_backdrop), slider(c, "dim", R.string.schema_dim, 80, 35, "%")));
        groups.add(group(tFx, c.getString(R.string.schema_section_cover), slider(c, "blur", R.string.schema_cover_blur, 40, 18, ""), slider(c, "coverDim", R.string.schema_cover_dim, 80, 45, "%")));
        if (!views) { Bundle cache = item(c, "text", "count", 0, 0, "enabled"); cache.putString("text", c.getString(R.string.schema_cache)); groups.add(group(tFx, null, cache)); }
        groups.add(group(null, null, note));
        Bundle out = new Bundle(); out.putParcelableArrayList("groups", groups); return out;
    }
    private static Bundle spotifyCard(Context c, boolean dark, boolean loaded, int cached) {
        boolean scoped = ScopeRequester.spotifyScoped();
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_spotify_hook));
        card.setTextViewText(R.id.summary, c.getString(!scoped ? R.string.schema_spotify_unhooked : loaded ? R.string.schema_spotify_running : R.string.schema_spotify_hooked) + "\n" + c.getString(R.string.schema_cache, cached));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000); card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, scoped && loaded ? R.drawable.ic_state_ok : R.drawable.ic_state_off);
        if (scoped && !loaded) card.setInt(R.id.icon, "setColorFilter", 0xFFE0A100);
        Bundle b = item(c, "view", null, 0, 0); b.putParcelable("views", card);
        if (!scoped || !loaded) b.putString("method", scoped ? "restartSpotify" : "requestSpotify");
        return b;
    }
    private static Bundle appleCard(Context c, boolean dark, int cached) {
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_section_apple));
        card.setTextViewText(R.id.summary, c.getString(R.string.schema_apple_summary) + "\n" + c.getString(R.string.schema_cache_apple, cached));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000); card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, R.drawable.ic_state_apple); card.setInt(R.id.card, "setBackgroundColor", 0x40FA2D48);
        Bundle b = item(c, "view", null, 0, 0); b.putParcelable("views", card); return b;
    }
    private static Bundle youtubeCard(Context c, boolean dark, int cached, int mode) {
        RemoteViews card = new RemoteViews(BuildConfig.APPLICATION_ID, R.layout.card_state);
        card.setTextViewText(R.id.title, c.getString(R.string.schema_yt_title));
        int s = mode == 4 ? R.string.schema_yt_primary : (mode == 0 || mode == 1) ? R.string.schema_yt_fallback : R.string.schema_yt_off;
        card.setTextViewText(R.id.summary, c.getString(s) + "\n" + c.getString(R.string.schema_cache_yt, cached));
        card.setTextColor(R.id.title, dark ? 0xFFF2F2F2 : 0xFF000000); card.setTextColor(R.id.summary, dark ? 0xB3FFFFFF : 0x99000000);
        card.setImageViewResource(R.id.icon, R.drawable.ic_state_youtube);
        card.setInt(R.id.card, "setBackgroundColor", (mode == 0 || mode == 1 || mode == 4) ? 0x38FF0033 : 0x1A808080);
        Bundle b = item(c, "view", null, 0, 0); b.putParcelable("views", card); return b;
    }
    private static boolean installed(Context c, String pkg) {
        try { c.getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Exception e) { return false; }
    }
    private static Bundle item(Context c, String type, String key, int title, int summary, String... req) {
        Bundle b = new Bundle(); b.putString("type", type);
        if (key != null) b.putString("key", key); if (title != 0) b.putString("title", c.getString(title));
        if (summary != 0) b.putString("summary", c.getString(summary)); if (req.length > 0) b.putStringArray("requires", req);
        return b;
    }
    private static Bundle style(Context c, String key) {
        Bundle b = item(c, "choice", key, R.string.schema_style, R.string.schema_style_summary, "enabled");
        b.putStringArrayList("choices", new ArrayList<>(Arrays.asList(c.getString(R.string.schema_style_full), c.getString(R.string.schema_style_cover))));
        b.putInt("fullCover", 1); return b;
    }
    private static Bundle slider(Context c, String key, int title, int max, int detent, String unit) {
        Bundle b = item(c, "slider", key, title, 0, "enabled");
        b.putInt("min", 0); b.putInt("max", max); b.putInt("detent", detent); b.putString("unit", unit); return b;
    }
    private static Bundle group(String tab, String title, Bundle... items) {
        Bundle b = new Bundle(); if (tab != null) b.putString("tab", tab); if (title != null) b.putString("title", title);
        b.putParcelableArrayList("items", new ArrayList<>(Arrays.asList(items))); return b;
    }
}
