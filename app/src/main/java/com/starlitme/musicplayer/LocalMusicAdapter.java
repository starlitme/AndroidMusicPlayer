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
    OnItemLongClickListener onItemLongClickListener;

    /** 多选模式状态：选中集合存 musicList 真实索引（与 viewOrder 解耦） */
    private boolean selectMode = false;
    private final java.util.HashSet<Integer> selected = new java.util.HashSet<>();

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
    /** 卡片装饰模式（组内页专用）：行背景拼成整张圆角卡片
     *  （首行上圆/末行下圆/单行全圆，多选选中换选中底色），
     *  左右 8dp 边距露取色背景；主页曲库实例不开（原透明行为） */
    private boolean cardDecor = false;
    private String filterKeyword = "";
    private int sortField = SORT_NONE;
    private boolean sortAsc = true;
    /** 中文拼音排序器（中文歌名直觉序） */
    private static final java.text.Collator COLLATOR = java.text.Collator.getInstance(java.util.Locale.CHINA);

    /** 开关卡片装饰（组内页进入时开；主页曲库不开）：背景/边距在 bind 时应用 */
    public void setCardDecor(boolean cardDecor) {
        if (this.cardDecor != cardDecor) {
            this.cardDecor = cardDecor;
            notifyDataSetChanged();
        }
    }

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
                            cmp = PinyinSortUtil.compare(nullSafe(x.getSong()), nullSafe(y.getSong()), COLLATOR);
                            break;
                        case SORT_ARTIST:
                            cmp = PinyinSortUtil.compare(nullSafe(x.getSinger()), nullSafe(y.getSinger()), COLLATOR);
                            if (cmp == 0) {
                                cmp = PinyinSortUtil.compare(nullSafe(x.getSong()), nullSafe(y.getSong()), COLLATOR);
                            }
                            break;
                        case SORT_DATE:
                        default:
                            // 时间默认大值在前（新添加优先）由 dir 控制：升序=从旧到新
                            cmp = Long.compare(x.getDateAddedSec(), y.getDateAddedSec());
                            if (cmp == 0) {
                                cmp = PinyinSortUtil.compare(nullSafe(x.getSong()), nullSafe(y.getSong()), COLLATOR);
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

    /** 当前数据源引用：调用方据此判断"适配器是否还指着服务的实时曲库"
     *  （服务实例被回收重建后是新列表对象，只 notifyDataSetChanged 刷不出来） */
    public List<LocalMusicBean> getDatas() {
        return mDatas;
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

    /** 长按行回调（开启多选用；position=musicList 真实索引） */
    public interface OnItemLongClickListener {
        void onItemLongClick(View view, int position);
    }

    public void setOnItemLongClickListener(OnItemLongClickListener l) {
        this.onItemLongClickListener = l;
    }

    /** 进入多选模式并选中首项（长按行） */
    public void enterSelectMode(int firstRealPos) {
        selectMode = true;
        selected.clear();
        if (firstRealPos >= 0) {
            selected.add(firstRealPos);
        }
        notifyDataSetChanged();
    }

    /** 退出多选（清空选中） */
    public void exitSelectMode() {
        selectMode = false;
        selected.clear();
        notifyDataSetChanged();
    }

    public boolean isSelectMode() {
        return selectMode;
    }

    /** 切换选中（多选态行点击） */
    public void toggleSelected(int realPos) {
        if (selected.contains(realPos)) {
            selected.remove(realPos);
        } else {
            selected.add(realPos);
        }
        notifyDataSetChanged();
    }

    /** 全选当前展示序（不含已隐藏的过滤/组外项） */
    public void selectAllVisible() {
        selected.clear();
        if (viewOrder != null) {
            selected.addAll(viewOrder);
        } else {
            for (int i = 0; i < mDatas.size(); i++) {
                selected.add(i);
            }
        }
        notifyDataSetChanged();
    }

    /** 当前展示序是否已全部选中（用于全选→全不选切换判断） */
    public boolean isAllSelected() {
        if (viewOrder != null) {
            return !viewOrder.isEmpty() && selected.containsAll(viewOrder);
        }
        return !mDatas.isEmpty() && selected.size() >= mDatas.size();
    }

    /** 清空选中（不退出多选模式） */
    public void clearSelection() {
        selected.clear();
        notifyDataSetChanged();
    }

    /** 选中集合（musicList 真实索引） */
    public java.util.Set<Integer> getSelectedSet() {
        return selected;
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
        // 行底色/卡片装饰：卡片模式（组内页）拼整张圆角卡片——上圆角在播放
        // 全部行（PlayAllAdapter），歌曲段只有 中段(矩形)/末行(下圆角) 两种，
        // 多选选中换选中底色；卡片满宽贴屏幕边（无左右边距）；
        // 普通模式（主页曲库）=原行为（多选选中浅红叠层/其余透明）
        if (cardDecor) {
            int count = getItemCount();
            boolean last = position == count - 1;
            int bg = last ? R.drawable.group_card_bottom : R.drawable.group_card_mid;
            if (selectMode && selected.contains(realPosition)) {
                bg = last ? R.drawable.group_card_bottom_sel
                        : R.drawable.group_card_mid_sel;
            }
            holder.itemView.setBackgroundResource(bg);
        } else {
            holder.itemView.setBackgroundColor(selectMode && selected.contains(realPosition)
                    ? 0x14EC4141 : 0x00000000);
        }
        // 多选态：序号区换复选图标（选中=红底圆+白勾 ic_check_white，
        // 未选=灰色描边空心圆），行点击=切换选中（不播放）
        if (selectMode) {
            boolean sel = selected.contains(realPosition);
            holder.numTv.setVisibility(View.GONE);
            holder.indicatorIv.setVisibility(View.VISIBLE);
            android.graphics.drawable.GradientDrawable cbBg =
                    new android.graphics.drawable.GradientDrawable();
            cbBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            if (sel) {
                cbBg.setColor(ContextCompat.getColor(context, R.color.neteas_red));
                holder.indicatorIv.setImageResource(R.drawable.ic_check_white);
            } else {
                cbBg.setColor(0x00000000);
                cbBg.setStroke(Math.max(1, (int) (1.2f * context.getResources()
                        .getDisplayMetrics().density)),
                        ContextCompat.getColor(context, R.color.grey_light));
                holder.indicatorIv.setImageResource(android.R.color.transparent);
            }
            holder.indicatorIv.setBackground(cbBg);
            holder.songTv.setTextColor(ContextCompat.getColor(context, R.color.white));
        } else {
            holder.indicatorIv.setBackground(null);
            // 正在播放的行：序号换成跳动指示条，歌名变红（网易云风格）
            holder.numTv.setVisibility(playing ? View.INVISIBLE : View.VISIBLE);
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
        }
        // 序号 = 展示位置号（position+1，所见顺序的 1..N）：
        // 无过滤无排序时 viewOrder=null 且直通，与媒体库 getId() 序一致零回归；
        // 排序/过滤后与所见顺序对齐（网易云行为）
        holder.numTv.setText(String.valueOf(position + 1));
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
                if (onItemClickListener == null) {
                    return;
                }
                if (selectMode) {
                    // 多选态：单击=切换选中（Activity 侧重进回调同步计数栏）
                    toggleSelected(realPosition);
                    onItemClickListener.OnItemClick(view, realPosition);
                } else {
                    onItemClickListener.OnItemClick(view, realPosition);
                }
            }
        });
        // 长按进多选（仅单曲页常态；多选态下长按无操作）
        holder.itemView.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (selectMode || onItemLongClickListener == null) {
                    return false;
                }
                onItemLongClickListener.onItemLongClick(v, realPosition);
                return true;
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
