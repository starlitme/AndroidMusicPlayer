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
    /** 排序字段常量（与 MainActivity 排序菜单对应） */
    public static final int SORT_NONE = 0;    // 默认：媒体库原始顺序
    public static final int SORT_TITLE = 1;   // 歌曲名（中文拼音 Collator）
    public static final int SORT_ARTIST = 2;  // 歌手（次级键歌名）
    public static final int SORT_DATE = 3;    // 添加时间（新/旧）

    Context context;
    List<LocalMusicBean> mDatas;

    OnItemClickListener onItemClickListener;
    OnItemMoreClickListener onItemMoreClickListener;

    /** 当前正在播放的行（-1 表示未选中，musicList 真实索引），用于网易云式红色高亮 */
    private int currentPlayingIndex = -1;
    /** 播放中时当前行跳动音浪，暂停时停在首帧 */
    private boolean playingState = false;
    /** 展示顺序：第 i 个元素 = 该展示行对应的 musicList 真实索引。
     *  null = 无过滤无分组无排序（直通）；否则为 分组∩过滤∩排序 的合成结果 */
    private List<Integer> viewOrder = null;
    /** 组内浏览态（歌手/专辑/文件夹点进去的列表）：musicList 真实索引集；
     *  其他态为 null。与搜索过滤、排序可叠加 */
    private List<Integer> groupIndexes = null;
    private String filterKeyword = "";
    private int sortField = SORT_NONE;
    private boolean sortAsc = true;
    /** 中文拼音排序器（中文歌名直觉序） */
    private static final java.text.Collator COLLATOR = java.text.Collator.getInstance(java.util.Locale.CHINA);

    /** 搜索过滤：关键字为空显示全部；否则按 歌名/歌手/专辑 包含匹配 */
    public void setFilter(String keyword) {
        this.filterKeyword = keyword == null ? "" : keyword.trim().toLowerCase();
        rebuildOrder();
        notifyDataSetChanged();
    }

    /** 排序设置（field=SORT_NONE 时恢复默认序），升降序由调用方控制 */
    public void setSort(int field, boolean asc) {
        this.sortField = field;
        this.sortAsc = asc;
        rebuildOrder();
        notifyDataSetChanged();
    }

    /** 获取当前排序状态 */
    public int getSortField() {
        return sortField;
    }

    public boolean isSortAsc() {
        return sortAsc;
    }

    /** 组内浏览：限定展示某分组（musicList 索引集）；null 清除回全集。
     *  与搜索/排序叠加：在组内仍可搜索与排序 */
    public void setGroup(List<Integer> indexes) {
        this.groupIndexes = indexes == null ? null : new ArrayList<>(indexes);
        rebuildOrder();
        notifyDataSetChanged();
    }

    /** 是否处于组内浏览态 */
    public boolean isGroupBrowsing() {
        return groupIndexes != null;
    }

    /** 重建展示顺序 = 分组∩ 过滤命中 → 排序重排；全空时直通（viewOrder=null） */
    private void rebuildOrder() {
        boolean filtering = !filterKeyword.isEmpty();
        boolean grouped = groupIndexes != null;
        if (!filtering && !grouped && sortField == SORT_NONE) {
            viewOrder = null;
            return;
        }
        List<Integer> order = new ArrayList<>();
        if (grouped) {
            // 组内：保持索引升序（=媒体库内相对顺序），再过搜索
            for (Integer idx : groupIndexes) {
                if (!filtering || contains(mDatas.get(idx))) {
                    order.add(idx);
                }
            }
        } else {
            for (int i = 0; i < mDatas.size(); i++) {
                if (!filtering || contains(mDatas.get(i))) {
                    order.add(i);
                }
            }
        }
        if (sortField != SORT_NONE && order.size() > 1) {
            final int dir = sortAsc ? 1 : -1;
            java.util.Collections.sort(order, new java.util.Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    LocalMusicBean x = mDatas.get(a);
                    LocalMusicBean y = mDatas.get(b);
                    int cmp;
                    switch (sortField) {
                        case SORT_TITLE:
                            cmp = COLLATOR.compare(nullSafe(x.getSong()), nullSafe(y.getSong()));
                            break;
                        case SORT_ARTIST:
                            cmp = COLLATOR.compare(nullSafe(x.getSinger()), nullSafe(y.getSinger()));
                            if (cmp == 0) {
                                cmp = COLLATOR.compare(nullSafe(x.getSong()), nullSafe(y.getSong()));
                            }
                            break;
                        case SORT_DATE:
                        default:
                            // 时间默认大值在前（新添加优先）由 dir 控制：升序=从旧到新
                            cmp = Long.compare(x.getDateAddedSec(), y.getDateAddedSec());
                            if (cmp == 0) {
                                cmp = COLLATOR.compare(nullSafe(x.getSong()), nullSafe(y.getSong()));
                            }
                            break;
                    }
                    return cmp * dir;
                }
            });
        }
        viewOrder = order;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private boolean contains(LocalMusicBean b) {
        return contains(b.getSong()) || contains(b.getSinger()) || contains(b.getAlbum());
    }

    private boolean contains(String s) {
        return s != null && s.toLowerCase().contains(filterKeyword);
    }

    /** 是否处于过滤中（无命中时列表为空） */
    public boolean isFiltering() {
        return !filterKeyword.isEmpty();
    }

    /** 列表数据源变动（重扫）后重建展示顺序，避免索引失效 */
    public void onDataSetChanged() {
        rebuildOrder();
        notifyDataSetChanged();
    }

    public void setCurrentPlaying(int position) {
        int old = currentPlayingIndex;
        currentPlayingIndex = position;
        notifyDisplayRowChanged(old);
        notifyDisplayRowChanged(position);
    }

    /** musicList 真实索引 → 展示行号（不在展示序中返回 -1），定点刷新防止错行 */
    private void notifyDisplayRowChanged(int realIndex) {
        if (realIndex < 0 || realIndex >= mDatas.size()) {
            return;
        }
        int disp = viewOrder == null ? realIndex : viewOrder.indexOf(realIndex);
        if (disp >= 0) {
            notifyItemChanged(disp);
        }
    }

    public void setOnItemMoreClickListener(OnItemMoreClickListener l) {
        this.onItemMoreClickListener = l;
    }

    /** 三点菜单回调（view=三点锚点，position=musicList 真实索引） */
    public interface OnItemMoreClickListener {
        void onItemMoreClick(View view, int position);
    }

    /** 播放/暂停状态变化：只刷新当前行（跳动/停止；真实索引→展示行换算） */
    public void setPlaying(boolean playing) {
        if (this.playingState == playing) {
            return;
        }
        this.playingState = playing;
        notifyDisplayRowChanged(currentPlayingIndex);
    }

    /** 替换数据源引用（组内页绑定服务后把空占位列表换成服务真列表） */
    public void setDatas(List<LocalMusicBean> datas) {
        this.mDatas = datas;
        rebuildOrder();
        notifyDataSetChanged();
    }

    /** 展示行号 → musicList 真实索引（播放全部等入口用） */
    public int getRealPosition(int displayPos) {
        if (displayPos < 0) {
            return -1;
        }
        if (viewOrder == null) {
            return displayPos < mDatas.size() ? displayPos : -1;
        }
        return displayPos < viewOrder.size() ? viewOrder.get(displayPos) : -1;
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
        // 展示序映射回真实索引，点击/高亮均以真实索引为准
        final int realPosition;
        if (viewOrder != null && position < viewOrder.size()) {
            realPosition = viewOrder.get(position);
        } else {
            realPosition = position;
        }
        LocalMusicBean musicBean = mDatas.get(realPosition);
        boolean playing = realPosition == currentPlayingIndex;
        // 正在播放的行：序号换成跳动指示条，歌名变红（网易云风格）
        holder.numTv.setVisibility(playing ? View.INVISIBLE : View.VISIBLE);
        // 序号 = 展示位置号（position+1，所见顺序的 1..N）：
        // 无过滤无排序时 viewOrder=null 且直通，与媒体库 getId() 序一致零回归；
        // 排序/过滤后与所见顺序对齐（网易云行为）
        holder.numTv.setText(String.valueOf(position + 1));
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
        // 三点更多：独立点击不触发行的播放（ImageView 消费点击事件），过滤态传真实索引
        if (onItemMoreClickListener != null) {
            holder.moreIv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onItemMoreClickListener.onItemMoreClick(v, realPosition);
                }
            });
        } else {
            holder.moreIv.setOnClickListener(null);
            holder.moreIv.setClickable(false);
        }
    }

    @Override
    public int getItemCount() {
        return viewOrder == null ? mDatas.size() : viewOrder.size();
    }

    class LocalMusicViewHolder extends RecyclerView.ViewHolder {
        TextView numTv,songTv,singTv,timeTv,qualityTv;
        ImageView indicatorIv,qualityIv,moreIv;
        public LocalMusicViewHolder(@NonNull View itemView) {
            super(itemView);
            numTv = itemView.findViewById(R.id.item_local_music_num);
            indicatorIv = itemView.findViewById(R.id.item_local_music_indicator);
            songTv = itemView.findViewById(R.id.item_local_music_song);
            singTv = itemView.findViewById(R.id.item_local_music_singer);
            timeTv = itemView.findViewById(R.id.item_local_music_duration);
            qualityIv = itemView.findViewById(R.id.item_local_music_quality_icon);
            qualityTv = itemView.findViewById(R.id.item_local_music_quality_text);
            moreIv = itemView.findViewById(R.id.item_local_music_more);
        }
    }
}
