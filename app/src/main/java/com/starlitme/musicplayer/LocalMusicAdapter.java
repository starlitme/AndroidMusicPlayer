package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.drawable.AnimationDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class LocalMusicAdapter extends RecyclerView.Adapter<LocalMusicAdapter.LocalMusicViewHolder> {
    Context context;
    List<LocalMusicBean> mDatas;

    OnItemClickListener onItemClickListener;

    /** 当前正在播放的行（-1 表示未选中，真实索引），用于网易云式红色高亮 */
    private int currentPlayingIndex = -1;
    /** 播放中时当前行跳动音浪，暂停时停在首帧 */
    private boolean playingState = false;
    /** 搜索过滤：命中行的真实索引集合；null 表示未过滤（显示全部） */
    private List<Integer> filteredIndices = null;
    private String filterKeyword = "";

    /** 搜索过滤：关键字为空显示全部；否则按 歌名/歌手/专辑 包含匹配 */
    public void setFilter(String keyword) {
        this.filterKeyword = keyword == null ? "" : keyword.trim().toLowerCase();
        rebuildFilter();
        notifyDataSetChanged();
    }

    private void rebuildFilter() {
        filteredIndices = null;
        if (filterKeyword.isEmpty()) {
            return;
        }
        filteredIndices = new ArrayList<>();
        for (int i = 0; i < mDatas.size(); i++) {
            LocalMusicBean b = mDatas.get(i);
            if (contains(b.getSong()) || contains(b.getSinger()) || contains(b.getAlbum())) {
                filteredIndices.add(i);
            }
        }
    }

    private boolean contains(String s) {
        return s != null && s.toLowerCase().contains(filterKeyword);
    }

    /** 是否处于过滤中（无命中时列表为空） */
    public boolean isFiltering() {
        return filteredIndices != null;
    }

    /** 列表数据源变动（重扫）后重建过滤结果，避免索引失效 */
    public void onDataSetChanged() {
        rebuildFilter();
        notifyDataSetChanged();
    }

    public void setCurrentPlaying(int position) {
        int old = currentPlayingIndex;
        currentPlayingIndex = position;
        if (old >= 0 && old < mDatas.size()) {
            notifyItemChanged(old);
        }
        if (position >= 0 && position < mDatas.size()) {
            notifyItemChanged(position);
        }
    }

    /** 播放/暂停状态变化：只刷新当前行（跳动/停止） */
    public void setPlaying(boolean playing) {
        if (this.playingState == playing) {
            return;
        }
        this.playingState = playing;
        if (currentPlayingIndex >= 0 && currentPlayingIndex < mDatas.size()) {
            notifyItemChanged(currentPlayingIndex);
        }
    }

    public void setOnItemClickListener(OnItemClickListener onItemClickListener) {
        this.onItemClickListener = onItemClickListener;
    }

    public interface OnItemClickListener{
        public void OnItemClick(View view,int position);
    }

    public LocalMusicAdapter(Context context, List<LocalMusicBean> mDatas) {
        this.context = context;
        this.mDatas = mDatas;
    }

    @NonNull
    @Override
    public LocalMusicViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(context).inflate(R.layout.item_local_music,parent,false);
        LocalMusicViewHolder holder = new LocalMusicViewHolder(view);
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull LocalMusicViewHolder holder, int position) {
        // 过滤态下把显示行号映射回真实索引，点击/高亮均以真实索引为准
        final int realPosition;
        if (filteredIndices != null && position < filteredIndices.size()) {
            realPosition = filteredIndices.get(position);
        } else {
            realPosition = position;
        }
        LocalMusicBean musicBean = mDatas.get(realPosition);
        boolean playing = realPosition == currentPlayingIndex;
        // 正在播放的行：序号换成跳动指示条，歌名变红（网易云风格）
        holder.numTv.setVisibility(playing ? View.INVISIBLE : View.VISIBLE);
        holder.numTv.setText(musicBean.getId());
        if (playing) {
            holder.indicatorIv.setVisibility(View.VISIBLE);
            if (playingState) {
                // 帧动画跳动
                holder.indicatorIv.setImageResource(R.drawable.ic_playing_anim);
                AnimationDrawable anim = (AnimationDrawable) holder.indicatorIv.getDrawable();
                anim.start();
            } else {
                // 暂停：停在首帧
                holder.indicatorIv.setImageResource(R.drawable.ic_playing_frame1);
            }
        } else {
            holder.indicatorIv.setVisibility(View.GONE);
        }
        holder.songTv.setText(musicBean.getSong());
        holder.songTv.setTextColor(ContextCompat.getColor(context,
                playing ? R.color.neteas_red : R.color.white));
        holder.singTv.setText(musicBean.getSinger() + " - " + musicBean.getAlbum());
        holder.timeTv.setText(musicBean.getDuration());

        // 音质信息：Hi-Res/无损/320K 只挂官方矢量徽标（不带文字）；192K/128K 显示描边胶囊文字标签；无数据全部隐藏
        String q = musicBean.getQuality();
        boolean hasQ = q != null && !q.isEmpty();
        boolean hasBadge = "Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q);
        holder.qualityIv.setVisibility(hasBadge ? View.VISIBLE : View.GONE);
        holder.qualityTv.setVisibility(hasQ && !hasBadge ? View.VISIBLE : View.GONE);
        if (hasBadge) {
            if ("Hi-Res".equals(q)) {
                holder.qualityIv.setImageResource(R.drawable.ic_wyy_hires);
            } else if ("无损".equals(q)) {
                holder.qualityIv.setImageResource(R.drawable.ic_wyy_sq);
            } else {
                holder.qualityIv.setImageResource(R.drawable.ic_wyy_hq);
            }
        } else if (hasQ) {
            holder.qualityTv.setText(q);
        }
        // 歌手左边距动态调整：有音质时收紧至3dp，无音质归零
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout.LayoutParams sinLp = (LinearLayout.LayoutParams) holder.singTv.getLayoutParams();
        sinLp.leftMargin = hasQ ? (int) (3 * density) : 0;
        holder.singTv.setLayoutParams(sinLp);

        holder.itemView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                onItemClickListener.OnItemClick(view, realPosition);
            }
        });
    }

    @Override
    public int getItemCount() {
        return filteredIndices != null ? filteredIndices.size() : mDatas.size();
    }

    class LocalMusicViewHolder extends RecyclerView.ViewHolder {
        TextView numTv,songTv,singTv,timeTv,qualityTv;
        ImageView indicatorIv,qualityIv;
        public LocalMusicViewHolder(@NonNull View itemView) {
            super(itemView);
            numTv = itemView.findViewById(R.id.item_local_music_num);
            indicatorIv = itemView.findViewById(R.id.item_local_music_indicator);
            songTv = itemView.findViewById(R.id.item_local_music_song);
            singTv = itemView.findViewById(R.id.item_local_music_singer);
            timeTv = itemView.findViewById(R.id.item_local_music_duration);
            qualityIv = itemView.findViewById(R.id.item_local_music_quality_icon);
            qualityTv = itemView.findViewById(R.id.item_local_music_quality_text);
        }
    }
}
