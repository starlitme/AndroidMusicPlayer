package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.renderscript.Allocation;
import android.renderscript.Element;
import android.renderscript.RenderScript;
import android.renderscript.ScriptIntrinsicBlur;
import android.os.Build;

/**
 * 沉浸式皮肤背景生成（参考 AMLL applemusic-like-lyrics 渲染管线）：
 * 分析 AMLL 源码（pixi-renderer.ts）得出的截图风格配方——
 * 1. 封面位图多层错位叠放（AMLL 用 4 层 Sprite 不同尺寸/缓慢旋转做流动感，
 *    静态版取两层对角叠加即可等效观感）；
 * 2. 超大半径模糊（AMLL 栈式叠 5~320 半径 BlurFilter 等效于大半径高斯）；
 * 3. 饱和 1.25 + 亮度 0.72 + 对比 0.55（AMLL 原值 1.2/0.6/0.3，但那是给
 *    流动 Sprite 动态雾化用的；纯静态下级联后动态范围仅剩 46 级、近似
 *    灰底（背景不明显），按截图观感放宽到约 100 级——雾化仍明显深于
 *    清晰封面，且色彩保留更多，交叉淡化过渡也更顺）；
 * 4. 底部再叠渐变到更暗的取色（可读性兜底）。
 * 结果：下半屏是"与封面同源但已雾化的深色"，正是截图观感的来源——
 * 背景不是取色纯色，而是模糊封面本身。
 */
public final class ImmersiveBg {

    private ImmersiveBg() {
    }

    /** 生成沉浸式背景位图（宽高为目标区域尺寸）。
     *  两层封面错位叠 + 大模糊 + AMLL 调色（brightness .6 / contrast .3 / saturate 1.2）*/
    public static Bitmap create(Context ctx, Bitmap cover, int outW, int outH) {
        if (cover == null || outW <= 0 || outH <= 0) {
            return null;
        }
        // 第一层：封面等比放大铺满（最长边铺满对角线，AMLL s1 = maxSize*sqrt2）
        float maxSide = (float) Math.sqrt(outW * outW + outH * outH);
        float s1Scale = maxSide / Math.min(cover.getWidth(), cover.getHeight());
        Bitmap s1 = scaleTo(cover, (int) (cover.getWidth() * s1Scale),
                (int) (cover.getHeight() * s1Scale));
        // 第二层：旋转 90°+缩放 0.8，中心错位（AMLL s2 位置 width/2.5）
        Bitmap s2 = rotateAndScale(cover, 90, 0.8f * s1Scale);
        Bitmap layer = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(layer);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        c.drawBitmap(s1, (outW - s1.getWidth()) / 2f, (outH - s1.getHeight()) / 2f, p);
        c.drawBitmap(s2, (outW - s2.getWidth()) / 2.5f,
                (outH - s2.getHeight()) / 2.5f, p);
        if (s1 != cover) s1.recycle();
        if (s2 != cover) s2.recycle();
        // 大模糊：先缩小再模糊再放大（等效超大半径，AMLL 栈式 5..320 的静态
        // 近似；半径 40 扫得更宽、2 轮保形状——范围大而程度轻一档）
        int small = 96;
        Bitmap shrink = Bitmap.createScaledBitmap(layer, small,
                Math.max(1, (int) (small * (outH / (float) outW))), true);
        Bitmap blurred = blur(ctx, shrink, 40f);
        Bitmap out = Bitmap.createScaledBitmap(blurred, outW, outH, true);
        if (blurred != shrink) blurred.recycle();
        shrink.recycle();
        layer.recycle();
        // AMLL 调色：饱和 1.2 → 亮度 0.6 → 对比 0.3（顺序同 AMLL rebuildFilters）
        out = adjust(out);
        return out;
    }

    /** AMLL 调色管线：saturate(1.2) → brightness(0.6) → contrast(0.3) */
    private static Bitmap adjust(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        ColorMatrix sat = new ColorMatrix();
        sat.setSaturation(1.25f);
        ColorMatrix bri = new ColorMatrix();
        bri.setScale(0.72f, 0.72f, 0.72f, 1f);
        ColorMatrix con = new ColorMatrix();
        float cv = 0.55f;
        float tr = 128 * (1 - cv);
        con.set(new float[]{
                cv, 0, 0, 0, tr,
                0, cv, 0, 0, tr,
                0, 0, cv, 0, tr,
                0, 0, 0, 1, 0});
        ColorMatrix all = new ColorMatrix();
        all.set(sat);
        all.preConcat(bri);
        all.preConcat(con);
        p.setColorFilter(new ColorMatrixColorFilter(all));
        c.drawBitmap(src, 0, 0, p);
        src.recycle();
        return out;
    }

    private static Bitmap scaleTo(Bitmap src, int w, int h) {
        return Bitmap.createScaledBitmap(src, Math.max(1, w), Math.max(1, h), true);
    }

    private static Bitmap rotateAndScale(Bitmap src, float deg, float scale) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(deg);
        m.postScale(scale, scale);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }

    private static Bitmap blur(Context ctx, Bitmap src, float radius) {
        if (Build.VERSION.SDK_INT >= 31) {
            return stackBlur(src, radius); // S+ RenderScript 弃用，直接软件栈模糊
        }
        try {
            RenderScript rs = RenderScript.create(ctx);
            ScriptIntrinsicBlur script = ScriptIntrinsicBlur.create(rs,
                    Element.U8_4(rs));
            Allocation in = Allocation.createFromBitmap(rs, src);
            Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(),
                    src.getConfig());
            Allocation aOut = Allocation.createFromBitmap(rs, out);
            script.setRadius(radius);
            script.setInput(in);
            script.forEach(aOut);
            aOut.copyTo(out);
            script.destroy();
            rs.destroy();
            return out;
        } catch (Throwable t) {
            return stackBlur(src, radius);
        }
    }

    /** 软件栈式模糊（AMLL img.ts blurImage 的逐行移植思路：盒式模糊多轮迭代） */
    private static Bitmap stackBlur(Bitmap src, float radiusF) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] pix = new int[w * h];
        src.getPixels(pix, 0, w, 0, 0, w, h);
        int radius = Math.max(1, (int) radiusF);
        // 横向+纵向盒式模糊两轮：范围大而程度轻（保一点封面形状）
        for (int round = 0; round < 2; round++) {
            boxBlurH(pix, w, h, radius);
            boxBlurV(pix, w, h, radius);
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(pix, 0, w, 0, 0, w, h);
        src.recycle();
        return out;
    }

    private static void boxBlurH(int[] pix, int w, int h, int r) {
        for (int y = 0; y < h; y++) {
            int acc = 0, accR = 0, accG = 0, accB = 0;
            int rowStart = y * w;
            for (int i = -r; i <= r; i++) {
                int x = clamp(i, 0, w - 1);
                int c = pix[rowStart + x];
                accR += (c >> 16) & 0xFF;
                accG += (c >> 8) & 0xFF;
                accB += c & 0xFF;
                acc++;
            }
            for (int x = 0; x < w; x++) {
                int out = (0xFF << 24) | ((accR / acc) << 16)
                        | ((accG / acc) << 8) | (accB / acc);
                pix[rowStart + x] = out;
                int addX = clamp(x + r + 1, 0, w - 1);
                int remX = clamp(x - r, 0, w - 1);
                int add = pix[rowStart + addX];
                accR += ((add >> 16) & 0xFF) - ((pix[rowStart + remX] >> 16) & 0xFF);
                accG += ((add >> 8) & 0xFF) - ((pix[rowStart + remX] >> 8) & 0xFF);
                accB += (add & 0xFF) - (pix[rowStart + remX] & 0xFF);
            }
        }
    }

    private static void boxBlurV(int[] pix, int w, int h, int r) {
        for (int x = 0; x < w; x++) {
            int accR = 0, accG = 0, accB = 0, acc = 0;
            for (int i = -r; i <= r; i++) {
                int y = clamp(i, 0, h - 1);
                int c = pix[y * w + x];
                accR += (c >> 16) & 0xFF;
                accG += (c >> 8) & 0xFF;
                accB += c & 0xFF;
                acc++;
            }
            for (int y = 0; y < h; y++) {
                pix[y * w + x] = (0xFF << 24) | ((accR / acc) << 16)
                        | ((accG / acc) << 8) | (accB / acc);
                int addY = clamp(y + r + 1, 0, h - 1);
                int remY = clamp(y - r, 0, h - 1);
                accR += ((pix[addY * w + x] >> 16) & 0xFF) - ((pix[remY * w + x] >> 16) & 0xFF);
                accG += ((pix[addY * w + x] >> 8) & 0xFF) - ((pix[remY * w + x] >> 8) & 0xFF);
                accB += (pix[addY * w + x] & 0xFF) - (pix[remY * w + x] & 0xFF);
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
