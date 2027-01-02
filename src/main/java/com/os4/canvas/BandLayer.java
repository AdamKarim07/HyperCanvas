package com.os4.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;
import android.widget.FrameLayout;

/**
 * The video's layer. Over HMC-E's full screen cover the video sits in the cover's band on a
 * slow fluid-drifting blur (matching HMC-E WallpaperGlow motion & sweep), drawn only in the
 * visible top/bottom strips with synchronized feathered edges and a 1200ms GPU crossfade.
 */
final class BandLayer extends FrameLayout {
    private static final long FRAME_STEP_MS = 33L; // ~30 fps cap to protect battery & SystemUI glass blur
    private static final long FLOW_MIX_MS = 1200L;
    private static final int DARK_LUMA_THRESHOLD = 28;
    static final int MODE_FLUID = 0, MODE_STATIC = 1, MODE_OFF = 2;

    private static final String FLOW_AGSL =
            "uniform shader uArt;\n"
            + "uniform shader uArtTo;\n"
            + "uniform float2 uRes;\n"
            + "uniform float2 uArtSize;\n"
            + "uniform float2 uArtToSize;\n"
            + "uniform float uTime;\n"
            + "uniform float uMix;\n"
            + "uniform float uRectTop;\n"
            + "uniform float uRectBottom;\n"
            + "uniform float uFeather;\n"
            + "uniform float uMode;\n"
            + "float2 layerUv(float2 uv, float ang, float zoom, float2 off) {\n"
            + "  float c = cos(ang);\n"
            + "  float s = sin(ang);\n"
            + "  float2 p = uv - 0.5;\n"
            + "  return float2(p.x * c - p.y * s, p.x * s + p.y * c) / zoom + 0.5 + off;\n"
            + "}\n"
            + "half3 sampleArt(float2 uv) {\n"
            + "  if (uMix <= 0.001) return uArt.eval(uv * uArtSize).rgb;\n"
            + "  if (uMix >= 0.999) return uArtTo.eval(uv * uArtToSize).rgb;\n"
            + "  return mix(uArt.eval(uv * uArtSize).rgb, uArtTo.eval(uv * uArtToSize).rgb, half(uMix));\n"
            + "}\n"
            + "half4 main(float2 fragCoord) {\n"
            + "  float2 uv = fragCoord / max(uRes, float2(1.0));\n"
            + "  float t = uTime;\n"
            + "  float turn = 6.2831853;\n"
            + "  float2 p = uv * 2.0 - 1.0;\n"
            + "  float w1 = sin(p.y * 2.4 + t * 0.23 + 1.2 * p.x);\n"
            + "  float w2 = cos(p.x * 2.7 - t * 0.19 + 1.1 * p.y);\n"
            + "  float2 q = uv + float2(w1, w2) * 0.11;\n"
            + "  float a0 = t * turn / 42.0;\n"
            + "  float a1 = -t * turn / 25.0 + 1.7;\n"
            + "  float a2 = -t * turn / 15.0 + 3.8;\n"
            + "  float2 off1 = float2(-0.13 + 0.10 * sin(t * 0.17), -0.10 + 0.10 * cos(t * 0.13));\n"
            + "  float2 off2 = float2(0.12 + 0.10 * sin(t * 0.13 + 1.3), 0.13 + 0.10 * cos(t * 0.16 + 2.1));\n"
            + "  half3 l0 = sampleArt(layerUv(q, a0, 1.04, float2(0.0)));\n"
            + "  half3 l1 = sampleArt(layerUv(q, a1, 1.68, off1));\n"
            + "  half3 l2 = sampleArt(layerUv(q, a2, 2.08, off2));\n"
            + "  float s1 = sin(dot(uv, float2(2.4, 1.5)) * 3.14159 + t * 0.12 + w1 * 1.4);\n"
            + "  float b1 = 0.24 + 0.20 * (0.5 + 0.5 * s1);\n"
            + "  float b2 = 0.14 + 0.14 * (0.5 + 0.5 * cos(dot(uv, float2(-1.4, 2.7)) * 3.14159 - t * 0.10 + w2 * 1.4));\n"
            + "  half3 c = mix(mix(l0, l1, half(b1)), l2, half(b2));\n"
            + "  half lum = dot(c, half3(0.2126, 0.7152, 0.0722));\n"
            + "  c = mix(half3(lum), c, half(1.22));\n"
            + "  float sweep = 0.5 + 0.18 * sin(t * 0.26);\n"
            + "  float line = uv.y - (sweep + (uv.x - 0.5) * 0.30);\n"
            + "  float beam = exp(-line * line * 36.0);\n"
            + "  float halo = exp(-line * line * 8.0);\n"
            + "  half3 lit = mix(c, half3(1.0), half(0.35));\n"
            + "  c = c * half(0.92 + 0.12 * (0.5 + 0.5 * s1)) + lit * half(beam * 0.025 + halo * 0.045);\n"
            + "  float n = fract(52.9829189 * fract(dot(fragCoord, float2(0.06711056, 0.00583715))));\n"
            + "  c = clamp(c + half((n - 0.5) / 255.0), half3(0.0), half3(1.0));\n"
            + "  float a = 1.0;\n"
            + "  if (uMode > 0.5 && uMode < 1.5) {\n"
            + "    a = 1.0 - smoothstep(uRectTop, uRectTop + max(1.0, uFeather), fragCoord.y);\n"
            + "  } else if (uMode > 1.5) {\n"
            + "    a = smoothstep(uRectBottom - max(1.0, uFeather), uRectBottom, fragCoord.y);\n"
            + "  }\n"
            + "  return half4(c * half(a), half(a));\n"
            + "}\n";

    private final Paint bgPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint top = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint bottom = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint stretch = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect rect = new Rect();
    private final Rect fullRect = new Rect();
    private int[] band;
    private boolean tall;
    private boolean fitWidth;
    private int vidW, vidH;
    private int feather, effFeather;
    private Bitmap frame, frameNext;
    private long mixStartMs;
    private float mixVal;

    private RuntimeShader bgShader, topShader, bottomShader;
    private boolean agslReady;
    private int mode = MODE_FLUID;
    private boolean paused;
    private boolean ticking;
    private boolean tickLogged;
    private float animTime;
    private long lastTickMs;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            ticking = false;
            if (!shouldAnimate()) return;
            long now = SystemClock.uptimeMillis();
            if (lastTickMs > 0L) {
                float dt = Math.min(0.1f, (now - lastTickMs) / 1000f);
                animTime += dt;
            }
            lastTickMs = now;
            if (frameNext != null && mixStartMs > 0L) {
                float linear = Math.min(1f, Math.max(0L, now - mixStartMs) / (float) FLOW_MIX_MS);
                mixVal = linear * linear * (3f - 2f * linear);
                if (linear >= 1f) {
                    frame = frameNext;
                    frameNext = null;
                    mixStartMs = 0L;
                    mixVal = 0f;
                    shade();
                }
            }
            if (!tickLogged) {
                tickLogged = true;
                android.util.Log.i("MCCanvas", "BandLayer animating " + getWidth() + "x" + getHeight()
                        + " art=" + frame.getWidth() + "x" + frame.getHeight()
                        + " band=" + rect.top + ".." + rect.bottom);
            }
            updateShaderTime();
            invalidate();
            scheduleTick();
        }
    };

    BandLayer(Context context) {
        super(context);
        setWillNotDraw(false);
        try {
            bgShader = new RuntimeShader(FLOW_AGSL);
            topShader = new RuntimeShader(FLOW_AGSL);
            bottomShader = new RuntimeShader(FLOW_AGSL);
            bgShader.setFloatUniform("uMode", 0f);
            topShader.setFloatUniform("uMode", 1f);
            bottomShader.setFloatUniform("uMode", 2f);
            agslReady = true;
            android.util.Log.i("MCCanvas", "BandLayer AGSL ready");
        } catch (Throwable t) {
            android.util.Log.w("MCCanvas", "BandLayer AGSL unavailable", t);
            agslReady = false;
            bgShader = null;
            topShader = null;
            bottomShader = null;
        }
    }

    boolean isBandActive() { return band != null; }

    void setMode(int value) {
        int next = Math.max(MODE_FLUID, Math.min(MODE_OFF, value));
        if (mode == next) return;
        mode = next;
        if (mode != MODE_FLUID && frameNext != null) {
            frame = frameNext;
            frameNext = null;
            mixStartMs = 0L;
            mixVal = 0f;
        }
        shade();
        syncAnimation();
        invalidate();
    }

    void setPaused(boolean value) {
        if (paused == value) return;
        paused = value;
        syncAnimation();
    }

    void place(int[] next, boolean tallVideo, boolean fullWidth, int videoW, int videoH) {
        if (tallVideo == tall && fullWidth == fitWidth && videoW == vidW && videoH == vidH
                && java.util.Arrays.equals(next, band)) return;
        band = next;
        tall = tallVideo;
        fitWidth = fullWidth;
        vidW = videoW;
        vidH = videoH;
        feather = next == null ? 0 : next[3];
        effFeather = feather;
        if (next != null) {
            int side = next[2];
            if (fullWidth && videoW > videoH && videoH > 0) {
                int h = Math.max(feather + 32, Math.round(side * (float) videoH / (float) videoW));
                int topY = next[1] + (side - h) / 2;
                effFeather = Math.min(feather, h / 4);
                rect.set(next[0], topY, next[0] + side, topY + h);
            } else {
                int extra = tallVideo ? feather : 0;
                rect.set(next[0], next[1] - extra / 2, next[0] + side, next[1] + side + extra);
            }
        }
        shade();
        syncAnimation();
        requestLayout();
        invalidate();
    }

    /**
     * Lightly blurs and contrast-enhances a small video frame, crossfading smoothly from any prior
     * frame over 1200ms. Returns true if the captured frame is very dark (fade-in) so the caller can retry.
     */
    boolean behind(Bitmap small) {
        int w = small.getWidth(), h = small.getHeight();
        int[] pixels = new int[w * h], pass = new int[w * h];
        small.getPixels(pixels, 0, w, 0, 0, w, h);
        int radius = Math.max(1, Math.min(2, Math.min(w, h) / 14));
        for (int i = 0; i < 2; i++) {
            box(pixels, pass, w, h, 1, w, radius);
            box(pass, pixels, h, w, w, 1, radius);
        }
        long sr = 0, sg = 0, sb = 0;
        for (int c : pixels) {
            sr += (c >> 16) & 255;
            sg += (c >> 8) & 255;
            sb += c & 255;
        }
        int mr = (int) (sr / Math.max(1, pixels.length));
        int mg = (int) (sg / Math.max(1, pixels.length));
        int mb = (int) (sb / Math.max(1, pixels.length));
        int luma = (mr * 54 + mg * 183 + mb * 19) >> 8;
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            int r = Math.max(0, Math.min(255, mr + (((c >> 16 & 255) - mr) * 3 >> 1)));
            int g = Math.max(0, Math.min(255, mg + (((c >> 8 & 255) - mg) * 3 >> 1)));
            int b = Math.max(0, Math.min(255, mb + (((c & 255) - mb) * 3 >> 1)));
            pixels[i] = 0xFF000000 | ((r * 225 >> 8) << 16) | ((g * 225 >> 8) << 8) | (b * 225 >> 8);
        }
        small.setPixels(pixels, 0, w, 0, 0, w, h);
        Bitmap nextFrame = Bitmap.createScaledBitmap(small, w * 5, h * 5, true);
        if (frame == null || !agslReady || mode != MODE_FLUID || !shouldAnimate()) {
            frame = nextFrame;
            frameNext = null;
            mixStartMs = 0L;
            mixVal = 0f;
        } else {
            if (frameNext != null) frame = frameNext;
            frameNext = nextFrame;
            mixStartMs = SystemClock.uptimeMillis();
            mixVal = 0f;
        }
        shade();
        syncAnimation();
        invalidate();
        return luma < DARK_LUMA_THRESHOLD;
    }

    /** One box blur of radius [r] along lines of [length] pixels [step] apart. */
    private static void box(int[] from, int[] to, int length, int lines, int step, int next, int r) {
        int n = 2 * r + 1;
        for (int line = 0; line < lines; line++) {
            for (int i = 0; i < length; i++) {
                int red = 0, green = 0, blue = 0;
                for (int k = -r; k <= r; k++) {
                    int c = from[line * next + Math.max(0, Math.min(length - 1, i + k)) * step];
                    red += c >> 16 & 255; green += c >> 8 & 255; blue += c & 255;
                }
                to[line * next + i * step] = 0xFF000000 | red / n << 16 | green / n << 8 | blue / n;
            }
        }
    }

    private void shade() {
        int w = getWidth(), h = getHeight();
        if (band == null || frame == null || w <= 0 || h <= 0) return;
        int f = Math.max(1, effFeather);
        if (mode == MODE_OFF) {
            bgPaint.setShader(null);
            top.setShader(null);
            bottom.setShader(null);
            return;
        }
        if (mode == MODE_FLUID && agslReady && bgShader != null && topShader != null && bottomShader != null) {
            Bitmap target = frameNext != null ? frameNext : frame;
            BitmapShader art = new BitmapShader(frame, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR);
            BitmapShader artTo = target == frame ? art
                    : new BitmapShader(target, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR);
            float effectiveMix = frameNext != null ? mixVal : 0f;
            for (RuntimeShader s : new RuntimeShader[]{bgShader, topShader, bottomShader}) {
                s.setInputShader("uArt", art);
                s.setInputShader("uArtTo", artTo);
                s.setFloatUniform("uRes", (float) w, (float) h);
                s.setFloatUniform("uArtSize", (float) frame.getWidth(), (float) frame.getHeight());
                s.setFloatUniform("uArtToSize", (float) target.getWidth(), (float) target.getHeight());
                s.setFloatUniform("uRectTop", (float) rect.top);
                s.setFloatUniform("uRectBottom", (float) rect.bottom);
                s.setFloatUniform("uFeather", (float) f);
                s.setFloatUniform("uTime", animTime);
                s.setFloatUniform("uMix", effectiveMix);
            }
            bgPaint.setShader(bgShader);
            top.setShader(topShader);
            bottom.setShader(bottomShader);
            return;
        }
        BitmapShader picture = new BitmapShader(frame, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix fill = new Matrix();
        fill.setScale(w / (float) frame.getWidth(), h / (float) frame.getHeight());
        picture.setLocalMatrix(fill);
        bgPaint.setShader(picture);
        top.setShader(new ComposeShader(picture, new LinearGradient(0, rect.top, 0, rect.top + f,
                0xFF000000, 0x00000000, Shader.TileMode.CLAMP), PorterDuff.Mode.DST_IN));
        bottom.setShader(new ComposeShader(picture, new LinearGradient(0, rect.bottom - f, 0, rect.bottom,
                0x00000000, 0xFF000000, Shader.TileMode.CLAMP), PorterDuff.Mode.DST_IN));
    }

    private void updateShaderTime() {
        if (!agslReady || bgShader == null || topShader == null || bottomShader == null) return;
        float effectiveMix = frameNext != null ? mixVal : 0f;
        bgShader.setFloatUniform("uTime", animTime);
        bgShader.setFloatUniform("uMix", effectiveMix);
        topShader.setFloatUniform("uTime", animTime);
        topShader.setFloatUniform("uMix", effectiveMix);
        bottomShader.setFloatUniform("uTime", animTime);
        bottomShader.setFloatUniform("uMix", effectiveMix);
        bgPaint.setShader(bgShader);
        top.setShader(topShader);
        bottom.setShader(bottomShader);
    }

    private boolean shouldAnimate() {
        return mode == MODE_FLUID && agslReady && !paused && band != null && frame != null
                && isAttachedToWindow() && getVisibility() == VISIBLE && getWindowVisibility() == VISIBLE;
    }

    private void syncAnimation() {
        if (shouldAnimate()) {
            if (!ticking) {
                lastTickMs = SystemClock.uptimeMillis();
                scheduleTick();
            }
        } else {
            removeCallbacks(ticker);
            ticking = false;
            lastTickMs = 0L;
        }
    }

    private void scheduleTick() {
        if (ticking) return;
        ticking = true;
        postOnAnimationDelayed(ticker, FRAME_STEP_MS);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        syncAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(ticker);
        ticking = false;
        lastTickMs = 0L;
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        syncAnimation();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        syncAnimation();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        shade();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        if (band == null) return;
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(rect.width(), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(rect.height(), MeasureSpec.EXACTLY));
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        if (band == null) { super.onLayout(changed, l, t, r, b); return; }
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).layout(rect.left, rect.top, rect.right, rect.bottom);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (band == null || frame == null || mode == MODE_OFF) { super.dispatchDraw(canvas); return; }
        if (bgPaint.getShader() != null) {
            int w = getWidth(), h = getHeight();
            if (rect.top > 0) canvas.drawRect(0, 0, w, Math.min(h, rect.top + 1), bgPaint);
            if (rect.bottom < h) canvas.drawRect(0, Math.max(0, rect.bottom - 1), w, h, bgPaint);
        } else {
            fullRect.set(0, 0, getWidth(), getHeight());
            canvas.drawBitmap(frame, null, fullRect, stretch);
        }
        super.dispatchDraw(canvas);
        int f = Math.max(1, effFeather);
        canvas.drawRect(rect.left, rect.top, rect.right, rect.top + f, top);
        canvas.drawRect(rect.left, rect.bottom - f, rect.right, rect.bottom, bottom);
    }
}
