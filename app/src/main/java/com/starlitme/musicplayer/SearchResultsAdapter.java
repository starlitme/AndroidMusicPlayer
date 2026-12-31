package com.starlitme.musicplayer;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/**
 * 搜索结果列表：五类结果行（单曲 / 歌单 / 歌手 / 专辑 / 文件夹）混排，
 * 各段之间用细灰分隔线（TYPE_DIVIDER）分隔——按需求除搜索框外不放提示性文案。
 * 顶部可有一条「播放全部（N 首）」行（TYPE_PLAY_ALL）：播放本次命中的全部单曲。
 *
 * 纯展示层：查询在 SearchEngine，点击由宿主（SearchActivity）实现回调。
 */
public class SearchResultsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    /** 分组标题行（「单曲（2）」这类；不带点击） */
    public static final int TYPE_HEADER = 0;
    /** 组与组之间的细灰分割线（不带点击） */
    public static final int TYPE_DIVIDER = 5;
    public static final int TYPE_SONG = 1;
    public static final int TYPE_PLAYLIST = 2;
    public static final int TYPE_GROUP = 3;
    /** 「播放全部（N 首）」行 */
    public static final int TYPE_PLAY_ALL = 4;

    /** 一行结果（按 type 取用对应字段，未用到的留空） */
    public static final class Row {
        public final int type;
        public String title = "";
        public String subtitle = "";
        /** 单曲行：曲库实时列表下标（点击播放用）+ 条目 */
        public int songIndex = -1;
        public LocalMusicBean song;
        /** 歌单行：歌单 id */
        public String playlistId;
        /** 组行：组对象 + 属于哪个 Tab（1 歌手 / 2 专辑 / 3 文件夹） */
        public GroupAdapter.Group group;
        public int groupTab;

        public Row(int type) {
            this.type = type;
        }
    }

    /** 点击回调（宿主实现） */
    public interface Callbacks {
        /** 单曲行：播放这一首 */
        void onSongClick(Row row);

        /** 歌单行：进歌单详情 */
        void onPlaylistClick(Row row);

        /** 组行：进对应组内页（歌手/专辑/文件夹） */
        void onGroupClick(Row row);

        /** 「播放全部（N 首）」：播放本次命中的全部单曲 */
        void onPlayAllClick();
    }

    private final Context context;
    private final List<Row> rows = new ArrayList<>();
    private Callbacks callbacks;

    public SearchResultsAdapter(Context context) {
        this.context = context;
    }

    public void setCallbacks(Callbacks cb) {
        this.callbacks = cb;
    }

    public void setRows(List<Row> newRows) {
        rows.clear();
        if (newRows != null) {
            rows.addAll(newRows);
        }
        notifyDataSetChanged();
    }

    public boolean isEmpty() {
        return rows.isEmpty();
    }

    @Override
    public int getItemViewType(int position) {
        return rows.get(position).type;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater li = LayoutInflater.from(context);
        if (viewType == TYPE_HEADER) {
            return new HeaderVH(li.inflate(R.layout.item_search_header, parent, false));
        }
        if (viewType == TYPE_DIVIDER) {
            return new DividerVH(li.inflate(R.layout.item_search_divider, parent, false));
        }
        if (viewType == TYPE_PLAY_ALL) {
            return new PlayAllVH(li.inflate(R.layout.item_search_play_all, parent, false));
        }
        return new RowVH(li.inflate(R.layout.item_search_row, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        if (holder instanceof HeaderVH) {
            ((HeaderVH) holder).tv.setText(rows.get(position).title); // 分组标题
            return;
        }
        if (holder instanceof DividerVH) {
            return; // 分割线没有内容要绑
        }
        if (holder instanceof PlayAllVH) {
            // 「播放全部（N 首）」：只有文案 + 点击播放命中的整批
            final PlayAllVH p = (PlayAllVH) holder;
            p.tv.setText(rows.get(position).title);
            p.itemView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (callbacks != null) {
                        callbacks.onPlayAllClick();
                    }
                }
            });
            return;
        }
        Row row = rows.get(position);
        final RowVH h = (RowVH) holder;
        h.title.setText(row.title);
        boolean hasSub = row.subtitle != null && !row.subtitle.isEmpty();
        h.sub.setText(hasSub ? row.subtitle : "");
        h.sub.setVisibility(hasSub ? View.VISIBLE : View.GONE);
        h.itemView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (callbacks == null) {
                    return;
                }
                int pos = h.getBindingAdapterPosition();
                if (pos < 0 || pos >= rows.size()) {
                    return;
                }
                Row r = rows.get(pos);
                if (r.type == TYPE_SONG) {
                    callbacks.onSongClick(r);
                } else if (r.type == TYPE_PLAYLIST) {
                    callbacks.onPlaylistClick(r);
                } else if (r.type == TYPE_GROUP) {
                    callbacks.onGroupClick(r);
                } else if (r.type == TYPE_PLAY_ALL) {
                    callbacks.onPlayAllClick();
                }
            }
        });
    }

    @Override
    public int getItemCount() {
        return rows.size();
    }

    static class HeaderVH extends RecyclerView.ViewHolder {
        final TextView tv;

        HeaderVH(View v) {
            super(v);
            tv = v.findViewById(R.id.search_header);
        }
    }

    static class DividerVH extends RecyclerView.ViewHolder {
        DividerVH(View v) {
            super(v);
        }
    }

    /** 「播放全部（N 首）」行：红圆键 + 文案（样式见 item_search_play_all） */
    static class PlayAllVH extends RecyclerView.ViewHolder {
        final TextView tv;

        PlayAllVH(View v) {
            super(v);
            tv = v.findViewById(R.id.search_row_title);
        }
    }

    static class RowVH extends RecyclerView.ViewHolder {
        final TextView title;
        final TextView sub;

        RowVH(View v) {
            super(v);
            title = v.findViewById(R.id.search_row_title);
            sub = v.findViewById(R.id.search_row_sub);
        }
    }
}
