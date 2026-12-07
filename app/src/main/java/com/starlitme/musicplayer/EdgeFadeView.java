package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * 沉浸式皮肤渐变层（AMLL/Apple Music 截图风格）：仅下方向的大幅渐变。
 *
 * 两种模式（Java 按雾化背景是否就绪切换）：
 * 1. 位图模式（setFadeBitmap，沉浸式主路径）：渐变带内绘制"AMLL 雾化封面
 *    位图"，沿垂直方向 alpha 0→255——下层清晰封面被同源雾化版交叉淡化
 *    无缝融入 root 层雾化背景。band 两端之外完全不绘制：上方露清晰封面，
 *    下方由 root 背景透出（root 即同一张雾化图，天然全浓无缝）。
 * 2. 纯色模式（setFadeColor，雾化未生成/无封面兜底）：start→full 透明
 *    渐入纯色，full 以下恒纯色。
 *
 * 用法：NowPlayingActivity 按屏幕高度调 setBand(startPx, fullPx)
 * （start=屏幕 35%、full=50%，截图节奏）。
 */
public class EdgeFadeView extends View {

    private int fadeColor = 0xFF262626;
    /** 雾化背景源（null=纯色兜底模式） */
    private Bitmap fadeBitmap;
    /** 渐变起点（px，本视图坐标）：其上方完全透出清晰封面 */
    private int bandStart = 0;
    /** 全浓点（px）：此处雾化背景 100% 呈现（其下由 root 背景接管） */
    private int bandFull = 0;
    private final Paint paint = new Paint(
            Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint maskPaint = new Paint();
    private final PorterDuffXfermode dstIn =
            new PorterDuffXfermode(PorterDuff.Mode.DST_IN);

    public EdgeFadeView(Context c, AttributeSet s) {
        super(c, s);
    }

    /** 纯色兜底模式渐变基色 */
    public void setFadeColor(int color) {
        if (fadeColor != color) {
            fadeColor = color;
            if (fadeBitmap == null) {
                invalidate();
            }
        }
    }

    /** 位图模式：交叉淡化源（AMLL 雾化封面；null 切回纯色兜底） */
    public void setFadeBitmap(Bitmap b) {
        if (fadeBitmap != b) {
            fadeBitmap = b;
            invalidate();
        }
    }

    /** 渐变带范围：start 之上透明；start→full 渐变；full 之下接管 */
    public void setBand(int startPx, int fullPx) {
        if (bandStart != startPx || bandFull != fullPx) {
            bandStart = startPx;
            bandFull = fullPx;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || bandFull <= bandStart) {
            return;
        }
        int start = Math.max(0, Math.min(bandStart, h));
        int full = Math.max(start + 1, Math.min(bandFull, h));
        if (fadeBitmap != null && !fadeBitmap.isRecycled()) {
            // 位图模式：band 区内画 alpha 渐强的雾化封面（交叉淡化下层
            // 清晰封面；saveLayer 裁剪保证 band 外零绘制——上方露封面、
            // 下方透 root 层同源雾化背景，全浓处两相无缝衔接）
            int sc = canvas.saveLayer(0, start, w, full, null);
            canvas.drawBitmap(fadeBitmap, null,
                    new android.graphics.RectF(0, 0, w, h), paint);
            maskPaint.setShader(new LinearGradient(0, start, 0, full,
                    0x00FFFFFF, 0xFFFFFFFF, Shader.TileMode.CLAMP));
            maskPaint.setXfermode(dstIn);
            canvas.drawRect(0, start, w, full, maskPaint);
            maskPaint.setXfermode(null);
            canvas.restoreToCount(sc);
            return;
        }
        // 纯色兜底：start→full 透明线性加深到全浓；full 以下恒纯色
        paint.setShader(new LinearGradient(0, start, 0, full,
                fadeColor & 0x00FFFFFF, fadeColor, Shader.TileMode.CLAMP));
        canvas.drawRect(0, start, w, full, paint);
        if (full < h) {
            paint.setShader(null);
            paint.setColor(fadeColor);
            canvas.drawRect(0, full, w, h, paint);
        }
    }
}
