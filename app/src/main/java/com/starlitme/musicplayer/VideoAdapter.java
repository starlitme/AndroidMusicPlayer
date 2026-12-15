package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.List;

/**
 * 片库视频列表适配器。
 *
 * 缩略图：MediaMetadataRetriever 后台取第 0 帧并压到 160 宽（省内存），
 * LruCache(32) 缓存；行复用用 setTag(url) 防错位回填（与在线匹配候选
 * 封面缩略图同款模式）。行点击回调由构造传入（MainActivity 起播放页）。
 */
public class VideoAdapter extends RecyclerView.Adapter<VideoAdapter.Holder> {

    /** 点击行回调（进入播放页：列表 + 下标） */
    public interface OnVideoClick {
        void onVideoClick(int position);
    }

    private final LayoutInflater inflater;
    private final List<VideoStore.VideoItem> data;
    private final OnVideoClick click;
    /** 缩略图内存缓存（96x54 行缩略图 ~20KB，32 张约 0.6MB 封顶） */
    private final android.util.LruCache<String, Bitmap> thumbCache =
            new android.util.LruCache<>(32);

    public VideoAdapter(Context c, List<VideoStore.VideoItem> data, OnVideoClick click) {
        this.inflater = LayoutInflater.from(c);
        this.data = data;
        this.click = click;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new Holder(inflater.inflate(R.layout.item_video, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull final Holder h, int position) {
        final VideoStore.VideoItem it = data.get(position);
        h.title.setText(it.title);

        // 行2：时长 · 分辨率 · 大小（拿不到的字段跳过）
        StringBuilder sb = new StringBuilder();
        if (it.durationMs > 0) {
            sb.append(OnlineTagApi.fmtDuration(it.durationMs));
        }
        if (it.width > 0 && it.height > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(it.width).append('×').append(it.height);
        }
        if (it.size > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(VideoStore.fmtSize(it.size));
        }
        h.sub.setText(sb.toString());

        // 缩略图：缓存直取，未命中异步取帧；holder 复用防串图
        final String key = it.uri.toString();
        h.thumb.setTag(key);
        Bitmap cached = thumbCache.get(key);
        if (cached != null) {
            h.thumb.setImageBitmap(cached);
        } else {
            h.thumb.setImageBitmap(null);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final Bitmap bm = loadThumb(h.thumb.getContext().getApplicationContext(), key);
                    if (bm == null) {
                        return; // 失败保持占位图标
                    }
                    thumbCache.put(key, bm);
                    h.thumb.post(new Runnable() {
                        @Override
                        public void run() {
                            // 仅当该行未被复用到别的视频时回填
                            if (key.equals(h.thumb.getTag())) {
                                h.thumb.setImageBitmap(bm);
                            }
                        }
                    });
                }
            }).start();
        }

        h.itemView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (click != null) {
                    click.onVideoClick(h.getAdapterPosition());
                }
            }
        });
    }

    /** 取帧 → 等比压缩到宽 160（96dp 视网膜内足够，省内存） */
    private static Bitmap loadThumb(Context app, String uriStr) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(app, android.net.Uri.parse(uriStr));
            Bitmap raw = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (raw == null) {
                return null;
            }
            if (raw.getWidth() <= 160) {
                return raw;
            }
            float scale = 160f / raw.getWidth();
            Bitmap small = Bitmap.createScaledBitmap(raw, 160,
                    (int) (raw.getHeight() * scale), true);
            if (small != raw) {
                raw.recycle();
            }
            return small;
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public int getItemCount() {
        return data.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final TextView title;
        final TextView sub;
        final ImageView thumb;

        Holder(View v) {
            super(v);
            title = v.findViewById(R.id.video_item_title);
            sub = v.findViewById(R.id.video_item_sub);
            thumb = v.findViewById(R.id.video_item_thumb);
        }
    }
}
