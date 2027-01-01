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
 * slow fluid-drifting blur of its own first frame (inspired by HMC-E WallpaperGlow), with
 * synchronized feathered top/bottom edges.
 */
final class BandLayer extends FrameLayout {
    private static final long FRAME_STEP_MS = 33L; // ~30 fps cap to protect battery & SystemUI glass blur

    private static final String FLOW_AGSL =
            "uniform shader uArt;\n"
            + "uniform float2 uRes;\n"
            + "uniform float2 uArtSize;\n"
            + "uniform float uTime;\n"
            + "uniform float uRectTop;\n"
            + "uniform float uRectBottom;\n"
            + "uniform float uFeather;\n"
            + "uniform float uMode;\n"
            + "float2 layerUv(float2 uv, float ang, float zoom, float2 off) {\n"
            + "  float c = cos(ang);\n"
            + "  float s = sin(ang);\n"
            + "  float2 p = uv - 0.5;\n"
            + "  p = float2(p.x * c - p.y * s, p.x * s + p.y * c) / zoom + 0.5 + off;\n"
            + "  return clamp(p, float2(0.01), float2(0.99));\n"
            + "}\n"
            + "half4 main(float2 fragCoord) {\n"
            + "  float2 uv = fragCoord / max(uRes, float2(1.0));\n"
            + "  float t = uTime;\n"
            + "  float2 p = uv * 2.0 - 1.0;\n"
            + "  float w1 = sin(p.y * 2.4 + t * 0.65 + 1.2 * p.x);\n"
            + "  float w2 = cos(p.x * 2.7 - t * 0.55 + 1.1 * p.y);\n"
            + "  float2 q = clamp(uv + float2(w1, w2) * 0.13, float2(0.01), float2(0.99));\n"
            + "  float a0 = t * 0.16;\n"
            + "  float a1 = -t * 0.22 + 1.1;\n"
            + "  float a2 = t * 0.14 + 2.4;\n"
            + "  float2 off1 = float2(sin(t * 0.36) * 0.12, cos(t * 0.31) * 0.12);\n"
            + "  float2 off2 = float2(cos(t * 0.28) * 0.14, sin(t * 0.34) * 0.14);\n"
            + "  half3 l0 = uArt.eval(layerUv(q, a0, 1.08, float2(0.0)) * uArtSize).rgb;\n"
            + "  half3 l1 = uArt.eval(layerUv(q, a1, 1.65, off1) * uArtSize).rgb;\n"
            + "  half3 l2 = uArt.eval(layerUv(q, a2, 2.05, off2) * uArtSize).rgb;\n"
            + "  float s1 = sin(dot(uv, float2(2.4, 1.5)) * 3.14159 + t * 0.35 + w1 * 1.4);\n"
            + "  float b1 = 0.28 + 0.24 * (0.5 + 0.5 * s1);\n"
            + "  float b2 = 0.18 + 0.18 * (0.5 + 0.5 * cos(dot(uv, float2(-1.4, 2.7)) * 3.14159 - t * 0.30 + w2 * 1.4));\n"
            + "  half3 c = mix(mix(l0, l1, half(b1)), l2, half(b2));\n"
            + "  half lum = dot(c, half3(0.2126, 0.7152, 0.0722));\n"
            + "  c = mix(half3(lum), c, half(1.22));\n"
            + "  c *= half(0.90 + 0.12 * (0.5 + 0.5 * s1));\n"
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
    private int[] band;
    private boolean tall;
    private boolean fitWidth;
    private int vidW, vidH;
    private int feather, effFeather;
    private Bitmap frame;

    private RuntimeShader bgShader, topShader, bottomShader;
    private boolean agslReady;
    private boolean paused;
    private boolean ticking;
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
            if (fullWidth && videoW > 0 && videoH > 0) {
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

    /** A small frame of the video; blurred and dimmed here, it drives the fluid background behind the band. */
    void behind(Bitmap small) {
        int w = small.getWidth(), h = small.getHeight();
        int[] pixels = new int[w * h], pass = new int[w * h];
        small.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int i = 0; i < 3; i++) {
            box(pixels, pass, w, h, 1, w);
            box(pass, pixels, h, w, w, 1);
        }
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            pixels[i] = 0xFF000000 | (((c >> 16 & 255) * 235 >> 8) << 16) | (((c >> 8 & 255) * 235 >> 8) << 8)
                    | ((c & 255) * 235 >> 8);
        }
        small.setPixels(pixels, 0, w, 0, 0, w, h);
        frame = Bitmap.createScaledBitmap(small, w * 5, h * 5, true);
        shade();
        syncAnimation();
        invalidate();
    }

    /** One box blur of radius 4 along lines of [length] pixels [step] apart. */
    private static void box(int[] from, int[] to, int length, int lines, int step, int next) {
        final int r = 4;
        for (int line = 0; line < lines; line++) {
            for (int i = 0; i < length; i++) {
                int red = 0, green = 0, blue = 0;
                for (int k = -r; k <= r; k++) {
                    int c = from[line * next + Math.max(0, Math.min(length - 1, i + k)) * step];
                    red += c >> 16 & 255; green += c >> 8 & 255; blue += c & 255;
                }
                int n = 2 * r + 1;
                to[line * next + i * step] = 0xFF000000 | red / n << 16 | green / n << 8 | blue / n;
            }
        }
    }

    private void shade() {
        int w = getWidth(), h = getHeight();
        if (band == null || frame == null || w <= 0 || h <= 0) return;
        int f = Math.max(1, effFeather);
        if (agslReady && bgShader != null && topShader != null && bottomShader != null) {
            BitmapShader art = new BitmapShader(frame, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            for (RuntimeShader s : new RuntimeShader[]{bgShader, topShader, bottomShader}) {
                s.setInputShader("uArt", art);
                s.setFloatUniform("uRes", (float) w, (float) h);
                s.setFloatUniform("uArtSize", (float) frame.getWidth(), (float) frame.getHeight());
                s.setFloatUniform("uRectTop", (float) rect.top);
                s.setFloatUniform("uRectBottom", (float) rect.bottom);
                s.setFloatUniform("uFeather", (float) f);
                s.setFloatUniform("uTime", animTime);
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
        bgPaint.setShader(null);
        top.setShader(new ComposeShader(picture, new LinearGradient(0, rect.top, 0, rect.top + f,
                0xFF000000, 0x00000000, Shader.TileMode.CLAMP), PorterDuff.Mode.DST_IN));
        bottom.setShader(new ComposeShader(picture, new LinearGradient(0, rect.bottom - f, 0, rect.bottom,
                0x00000000, 0xFF000000, Shader.TileMode.CLAMP), PorterDuff.Mode.DST_IN));
    }

    private void updateShaderTime() {
        if (!agslReady || bgShader == null || topShader == null || bottomShader == null) return;
        bgShader.setFloatUniform("uTime", animTime);
        topShader.setFloatUniform("uTime", animTime);
        bottomShader.setFloatUniform("uTime", animTime);
        bgPaint.setShader(bgShader);
        top.setShader(topShader);
        bottom.setShader(bottomShader);
    }

    private boolean shouldAnimate() {
        return agslReady && !paused && band != null && frame != null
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
        if (band == null || frame == null) { super.dispatchDraw(canvas); return; }
        if (agslReady && bgPaint.getShader() != null) {
            canvas.drawRect(0, 0, getWidth(), getHeight(), bgPaint);
        } else {
            canvas.drawBitmap(frame, null, new Rect(0, 0, getWidth(), getHeight()), stretch);
        }
        super.dispatchDraw(canvas);
        int f = Math.max(1, effFeather);
        canvas.drawRect(rect.left, rect.top, rect.right, rect.top + f, top);
        canvas.drawRect(rect.left, rect.bottom - f, rect.right, rect.bottom, bottom);
    }
}
