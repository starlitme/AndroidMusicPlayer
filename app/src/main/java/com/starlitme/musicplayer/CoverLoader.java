package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

/**
 * 曲目内嵌封面提取（轻量静态工具）：歌单封面加载用。
 * 提取失败返回 null（调用方保持兜底色块）。
 */
public final class CoverLoader {

    private CoverLoader() {
    }

    /** 取单曲内嵌封面（uri 优先走 context 重载，退 path） */
    public static Bitmap load(Context ctx, LocalMusicBean bean) {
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
                return BitmapFactory.decodeByteArray(data, 0, data.length);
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
}
