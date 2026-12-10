package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

/**
 * 曲目内嵌封面提取（轻量静态工具）：歌单/分组/详情页封面加载用。
 * 提取失败返回 null（调用方保持兜底色块）。
 * 关键：解码必须降采样（maxPx）——Hi-Res/无损曲目的内嵌封面可达 2000~3000px，
 * 全尺寸 ARGB 解码一张就是 16~36MB；列表头像（48dp）类场景按需缩到 ~150KB，
 * 否则后台缓存几十张全尺寸位图就是内存涨到几百 MB 的主源头。
 */
public final class CoverLoader {

    private CoverLoader() {
    }

    /** 取单曲内嵌封面（uri 优先走 context 重载，退 path），按 maxPx 降采样解码。
     *  maxPx=目标最长边（px）：192=列表头像，720=大封面/取色，1024=通知/锁屏大图 */
    public static Bitmap load(Context ctx, LocalMusicBean bean, int maxPx) {
        if (bean == null) {
            return null;
        }
        MediaMetadataRetriever mmr = null;
        try {
            mmr = new MediaMetadataRetriever();
            if (bean.getUri() != null && ctx != null) {
                mmr.setDataSource(ctx, Uri.parse(bean.getUri()));
            } else if (bean.getPath() != null) {
                mmr.setDataSource(bean.getPath());
            } else {
                return null;
            }
            byte[] data = mmr.getEmbeddedPicture();
            if (data != null && data.length > 0) {
                return decodeScaled(data, maxPx);
            }
        } catch (Throwable ignored) {
        } finally {
            if (mmr != null) {
                try {
                    mmr.release();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** 内嵌图字节 → 降采样位图：先 inJustDecodeBounds 量尺寸再算 inSampleSize，
     *  2 的幂采样（解码尺寸≥maxPx/2，观感无损；异常退 null 走兜底色块） */
    public static Bitmap decodeScaled(byte[] data, int maxPx) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            o.inSampleSize = computeInSampleSize(o.outWidth, o.outHeight, maxPx);
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 降采样倍数（2 的幂）：结果不小于目标边长的 1/2
     *  （如 1024 目标下只有 ≥2048px 的大图才降；512px 图原样解码） */
    public static int computeInSampleSize(int w, int h, int target) {
        int sample = 1;
        while (w / (sample * 2) >= target && h / (sample * 2) >= target) {
            sample *= 2;
        }
        return sample;
    }
}
