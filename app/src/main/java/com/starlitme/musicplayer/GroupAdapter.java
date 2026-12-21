package com.starlitme.musicplayer;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.imageview.ShapeableImageView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 分组列表（歌手/专辑/文件夹 Tab）：每行 = 图标 + 组名 + 歌曲数。
 * 组数据 = musicList 按 key 分桶（value 为 musicList 真实索引集，详见 buildGroups），
 * 点击组行进入组内歌曲列表（由 MainActivity 交给 LocalMusicAdapter 的 groupIndexes 呈现）。
 */
public class GroupAdapter extends RecyclerView.Adapter<GroupAdapter.GroupViewHolder> {

    /** 单个分组：组名 + musicList 真实索引列表（保持库内顺序）。
     *  副标题（subtitle）：文件夹 Tab 用于展示完整目录路径（同名目录不合并的区分信息），
     *  专辑 Tab 放歌手，歌手 Tab 为空。
     *  letter：组名拼音首字母缓存（buildGroups 时算好，音索条分桶/滚动联动直接读，
     *  避免滚动时逐帧重复 GB2312 编码计算） */
    public static class Group {
        public final String title;
        public String subtitle;
        public String letter;
        public final List<Integer> indexes = new ArrayList<>();

        Group(String title, String subtitle) {
            this.title = title == null || title.trim().isEmpty() ? "未知" : title;
            this.subtitle = subtitle == null ? "" : subtitle;
        }
    }

    public interface OnGroupClickListener {
        void onGroupClick(Group group);
    }

    private final Context context;
    private final List<Group> groups;
    /** 展示集（= groups 或其过滤命中子集；搜索过滤用） */
    private List<Group> showGroups;
    private String filterKeyword = "";
    private final int iconRes;
    /** true=专辑 Tab（图区用首曲封面圆形展示，无封面退回矢量图标） */
    private final boolean albumMode;
    /** 数据源（专辑封面提取用：组索引指向它） */
    private final List<LocalMusicBean> dataSource;
    private OnGroupClickListener listener;
    /** 封面提取单线程队列（与 MusicService.coverExecutor 同思路，防并发解码） */
    private final java.util.concurrent.ExecutorService coverExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    public GroupAdapter(Context context, List<Group> groups, int iconRes) {
        this(context, groups, iconRes, false, null);
    }

    public GroupAdapter(Context context, List<Group> groups, int iconRes,
                        boolean albumMode, List<LocalMusicBean> dataSource) {
        this.context = context;
        this.groups = groups;
        this.showGroups = groups;
        this.iconRes = iconRes;
        this.albumMode = albumMode;
        this.dataSource = dataSource;
    }

    /** 搜索过滤：按组名/副标题包含匹配（歌手名/专辑名/目录名+完整路径）；
     *  空关键字显示全部。组内 indexes 不受过滤影响（点击仍进完整组） */
    public void setFilter(String keyword) {
        this.filterKeyword = keyword == null ? "" : keyword.trim().toLowerCase();
        if (filterKeyword.isEmpty()) {
            showGroups = groups;
        } else {
            List<Group> hits = new ArrayList<>();
            for (Group g : groups) {
                if (match(g.title) || match(g.subtitle)) {
                    hits.add(g);
                }
            }
            showGroups = hits;
        }
        notifyDataSetChanged();
    }

    /** 是否处于过滤态 */
    public boolean isFiltering() {
        return !filterKeyword.isEmpty();
    }

    /** 当前显示集（= groups 或其过滤命中子集，与屏幕行序一致）。
     *  快速索引条分桶/导航用 */
    public List<Group> getShownGroups() {
        return showGroups;
    }

    private boolean match(String s) {
        return s != null && s.toLowerCase().contains(filterKeyword);
    }

    public void setOnGroupClickListener(OnGroupClickListener l) {
        this.listener = l;
    }

    /** 按取值分桶建组并按拼音混排（中英同序，"阿"="a"——与索引条首字母
     *  分桶对齐；旧版纯 Collator 会把中文组全部排到英文组之后，索引条
     *  跳转到的是英文组而中文组永远在后）。
     *  keyOf: bean → 组键（歌手名/专辑名/歌曲父目录路径 —— 同名不合并的唯一键）；
     *  titleOf: 组键 → 行标题（文件夹 Tab 显示目录名）；
     *  subtitleOf: 组键 → 行副标题（文件夹 Tab 显示完整路径，其余空） */
    public static List<Group> buildGroups(List<LocalMusicBean> data, KeyOf keyOf) {
        final java.text.Collator coll =
                java.text.Collator.getInstance(java.util.Locale.CHINA);
        Map<String, Group> map = new TreeMap<>(
                new java.util.Comparator<String>() {
                    @Override
                    public int compare(String a, String b) {
                        return PinyinSortUtil.compare(a, b, coll);
                    }
                });
        for (int i = 0; i < data.size(); i++) {
            String key = keyOf.keyOf(data.get(i));
            Group g = map.get(key);
            if (g == null) {
                g = new Group(keyOf.titleOf(key), keyOf.subtitleOf(key));
                map.put(key, g);
            }
            g.indexes.add(i);
        }
        List<Group> result = new ArrayList<>(map.values());
        // 首字母缓存：索引条分桶/导航/滚动联动共用，构建时一次算完
        for (Group g : result) {
            g.letter = String.valueOf(PinyinUtils.firstLetter(g.title));
        }
        return result;
    }

    /** 分组键提取（歌手/专辑/文件夹三种实现）;标题与副标题映射 */
    public interface KeyOf {
        String keyOf(LocalMusicBean bean);

        /** 行标题（默认=组键本身） */
        default String titleOf(String key) {
            return key;
        }

        /** 行副标题（默认空） */
        default String subtitleOf(String key) {
            return "";
        }
    }

    @NonNull
    @Override
    public GroupViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new GroupViewHolder(LayoutInflater.from(context)
                .inflate(R.layout.item_group, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull GroupViewHolder holder, int position) {
        final Group g = showGroups.get(position);
        holder.iconIv.setImageResource(iconRes);
        holder.titleTv.setText(g.title);
        // 副标题（文件夹完整路径等）：空则收行（不留空隙）
        if (g.subtitle != null && !g.subtitle.isEmpty()) {
            holder.subtitleTv.setVisibility(View.VISIBLE);
            holder.subtitleTv.setText(g.subtitle);
        } else {
            holder.subtitleTv.setVisibility(View.GONE);
        }
        holder.countTv.setText(g.indexes.size() + " 首");
        // 图区形态：专辑 Tab=圆形封面（异步提取首曲内嵌图，无图退回矢量），
        // 歌手/文件夹=32dp 矢量图标
        if (albumMode && dataSource != null) {
            holder.coverIv.setVisibility(View.VISIBLE);
            holder.iconIv.setVisibility(View.INVISIBLE);
            loadAlbumCover(holder.coverIv, g);
        } else {
            holder.coverIv.setVisibility(View.GONE);
            holder.iconIv.setVisibility(View.VISIBLE);
        }
        holder.itemView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onGroupClick(g);
                }
            }
        });
    }

    /** 主线程回填用（复用，避免每任务新建） */
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 专辑封面异步提取：依次尝试组内歌曲的内嵌图（第一首没有就试后面的，命中即停），
     *  全失败留占位。回填校验用 target.getTag（RecyclerView 复用 holder 时 View 会
     *  被挪去别的行——groups.contains 防不住这种错位，tag 才与 View 绑定） */
    private void loadAlbumCover(final ShapeableImageView target, final Group g) {
        if (g.indexes.isEmpty()) {
            target.setTag(null);
            target.setImageResource(R.drawable.wyy_cover_blank);
            return;
        }
        target.setTag(g); // 绑定本次加载的组：回填时校验 View 还是这行的
        target.setImageResource(R.drawable.wyy_cover_blank); // 先占位
        coverExecutor.execute(new Runnable() {
            @Override
            public void run() {
                android.graphics.Bitmap bmp = null;
                // 依次尝试组内歌曲，取到第一张内嵌图即停（第一首没图很常见）
                for (int k = 0; k < g.indexes.size() && bmp == null; k++) {
                    int idx = g.indexes.get(k);
                    if (idx < 0 || idx >= dataSource.size()) {
                        continue;
                    }
                    LocalMusicBean bean = dataSource.get(idx);
                    android.media.MediaMetadataRetriever mmr = null;
                    try {
                        mmr = new android.media.MediaMetadataRetriever();
                        if (bean.getUri() != null) {
                            mmr.setDataSource(context, android.net.Uri.parse(bean.getUri()));
                        } else {
                            mmr.setDataSource(bean.getPath());
                        }
                        byte[] data = mmr.getEmbeddedPicture();
                        if (data != null) {
                            // 分组头像仅 48dp：降采样到 192px 解码（原全尺寸一张
                            // 可达数十 MB，滚动浏览分组时内存瞬时峰值的主源）
                            bmp = CoverLoader.decodeScaled(data, 192);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (mmr != null) {
                            try {
                                mmr.release();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
                final android.graphics.Bitmap result = bmp;
                final ImageView fallbackIcon = albumFallbackIconFor(target);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // View 的 tag 仍是本组才回填（防滚动复用错位；null=已复用/回收）
                        if (target.getTag() == g) {
                            target.setTag(null);
                            if (result != null) {
                                target.setImageBitmap(result);
                            } else if (fallbackIcon != null) {
                                // 整组无内嵌图：退回矢量图标（比红盘占位更合理）
                                target.setVisibility(View.GONE);
                                fallbackIcon.setVisibility(View.VISIBLE);
                            }
                        }
                    }
                });
            }
        });
    }

    /** 封面 View 同 Grid 的兄弟矢量图标（布局约定：iconIv 与 coverIv 同 FrameLayout） */
    private static ImageView albumFallbackIconFor(View coverView) {
        View parent = (View) coverView.getParent();
        if (parent instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) parent;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c.getId() == R.id.item_group_icon) {
                    return (ImageView) c;
                }
            }
        }
        return null;
    }

    @Override
    public int getItemCount() {
        return showGroups == null ? 0 : showGroups.size();
    }

    static class GroupViewHolder extends RecyclerView.ViewHolder {
        final ImageView iconIv;
        final ShapeableImageView coverIv;
        final TextView titleTv, subtitleTv, countTv;

        GroupViewHolder(@NonNull View itemView) {
            super(itemView);
            iconIv = itemView.findViewById(R.id.item_group_icon);
            coverIv = itemView.findViewById(R.id.item_group_cover);
            titleTv = itemView.findViewById(R.id.item_group_title);
            subtitleTv = itemView.findViewById(R.id.item_group_subtitle);
            countTv = itemView.findViewById(R.id.item_group_count);
        }
    }
}
