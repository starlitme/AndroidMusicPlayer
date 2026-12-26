package com.starlitme.musicplayer;

import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/**
 * 播放列表面板（主页迷你栏 & 播放页共用）：底部浮层圆角卡片。
 *
 * 能做的事：
 *  - 看队列顺序（左侧序号、当前曲红色高亮），点行按队列点播
 *  - **拖动行尾把手重排队列**（长按把手，不需要先进入编辑态）
 *  - 点 × 从队列移除（移除正在播的曲接播下一首；队列清空自动关）
 *  - 标题栏「清空」：二次确认后清空整个队列（停播、退回库序直通）
 *  - 实时跟随播放状态：面板开着时自动切歌，红字与滚动位置都会跟着走
 *
 * 实现要点：
 *  - 用 RecyclerView + ItemTouchHelper 做重排（ListView 不支持拖动）；
 *    拖动只在把手(viewId=drag_handle)上启动，避免和点行播放抢手势
 *  - 作为 MusicService.OnStateChangedListener 挂到服务上，dismiss 时摘掉，
 *    否则面板关了还在收回调（泄漏 + 无谓刷新）
 */
public class PlaylistPopup {

    /** 面板配色模式：跟随系统主题（主页/组内/歌单详情用） */
    public static final int THEME_FOLLOW_SYSTEM = 0;
    /** 面板配色模式：强制深色（播放页用——页面本身是封面取色暗背景沉浸风，
     *  亮色面板浮在上面割裂；深色胶囊与页面视觉连续） */
    public static final int THEME_FORCE_DARK = 1;

    public static void show(final AppCompatActivity host, final MusicService musicService) {
        show(host, musicService, THEME_FOLLOW_SYSTEM);
    }

    public static void show(final AppCompatActivity host, final MusicService musicService,
                            final int themeMode) {
        if (musicService == null) {
            return;
        }
        List<LocalMusicBean> queue = musicService.getPlayQueue();
        if (queue == null || queue.isEmpty()) {
            return;
        }

        // 圆角卡片容器：全胶囊圆角（30dp，与悬浮迷你栏同风格）+ 浮起阴影。
        // 配色：跟随系统（读主题资源，日白夜深）或强制深色（播放页）
        final boolean forceDark = themeMode == THEME_FORCE_DARK;
        final int cardColor = forceDark ? 0xF2202020 : host.getColor(R.color.floating_bar_bg);
        final int strokeColor = forceDark ? 0x33FFFFFF : host.getColor(R.color.floating_bar_stroke);
        // 强制深色板与「跟随系统·夜间」板同值（标题 8F8F8F / 正文 D0D0D0）：
        // 播放页弹窗与主页 mini 栏暗色弹窗观感一致
        final int titleColor = forceDark ? 0xFF8F8F8F : host.getColor(R.color.grey_light);
        final int textColor = forceDark ? 0xFFD0D0D0 : host.getColor(R.color.white);
        final int subColor = forceDark ? 0xFF8F8F8F : host.getColor(R.color.grey_light);
        final int curColor = forceDark ? 0xFFEC4141 : host.getColor(R.color.neteas_red);
        final int handleColor = forceDark ? 0xFF7A7A7A : 0xFF9B9B9B;

        final LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(cardColor);
        cardBg.setCornerRadius(dp(host, 30));
        cardBg.setStroke(Math.max(1, dp(host, 0.5f)), strokeColor);
        card.setBackground(cardBg);
        card.setElevation(dp(host, 8));

        // ---------- 标题栏：计数 | 清空 ----------
        final LinearLayout header = new LinearLayout(host);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(host, 20), dp(host, 8), dp(host, 12), dp(host, 6));

        final TextView title = new TextView(host);
        title.setTextColor(titleColor);
        title.setTextSize(14);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 清空：垃圾桶图标 + 44dp 触摸区（原来是纯文字"清空"占位，图标更省横向空间）
        final FrameLayout clearBtn = new FrameLayout(host);
        // 清空按钮背景：取与面板卡片**相同**的底色，不再另给高亮块。
        //  - 强制深色（播放页）：固定深色，与卡片同值
        //  - 跟随系统：用面板同源的 floating_bar_bg（自带日/夜变体）
        // 原来用 popup_menu_bg（浅色底）在深色卡片上会白块突兀；
        // 换成弱白 #33FFFFFF 画成方块同样显眼——用户反馈要"与面板一致"。
        clearBtn.setBackgroundResource(forceDark
                ? R.drawable.popup_menu_bg_dark : R.drawable.popup_menu_bg_panel);
        ImageView clearIcon = new ImageView(host);
        clearIcon.setImageResource(R.drawable.ic_wyy_delete);
        clearIcon.setColorFilter(0xFF9B9B9B);
        int iconSize = dp(host, 20);
        FrameLayout.LayoutParams cip = new FrameLayout.LayoutParams(iconSize, iconSize);
        cip.gravity = Gravity.CENTER;
        clearBtn.addView(clearIcon, cip);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                dp(host, 44), dp(host, 44));
        header.addView(clearBtn, clp);
        card.addView(header);

        final int rowH = dp(host, 52);  // 行高（两行文案：歌名 16sp + 歌手 12sp）
        // 列表高度固定（不随条目数变化）：与网易云一致——内容少时下方
        // 留白，超出则内部滚动
        final int lvMax = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.6f)
                - dp(host, 40);

        // ---------- 队列列表（RecyclerView：拖动重排需要） ----------
        final RecyclerView rv = new RecyclerView(host);
        rv.setLayoutManager(new LinearLayoutManager(host));
        rv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        rv.setPadding(0, 0, 0, dp(host, 10));
        rv.setClipToPadding(false);

        final List<LocalMusicBean> data = new ArrayList<>(queue);
        final PopupWindow[] popup = new PopupWindow[1];
        final QueueAdapter[] adapterRef = new QueueAdapter[1];
        final Runnable[] refresh = new Runnable[1];

        final QueueAdapter adapter = new QueueAdapter(host, musicService, data,
                textColor, subColor, curColor, handleColor, rowH);
        adapterRef[0] = adapter;
        rv.setAdapter(adapter);

        // 拖动重排：只在把手(viewId=drag_handle)上启动，避免与点行播放抢手势。
        // 松手时把新顺序写回服务（moveQueueItem 会重算当前曲索引并落盘）
        final ItemTouchHelper touch = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override
            public boolean isLongPressDragEnabled() {
                return false; // 长按整行不拖：必须按把手，防止误触
            }

            @Override
            public boolean onMove(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh,
                                  @NonNull RecyclerView.ViewHolder target) {
                int from = vh.getBindingAdapterPosition();
                int to = target.getBindingAdapterPosition();
                if (from < 0 || to < 0 || from == to) {
                    return false;
                }
                // 同步内存顺序，否则松手后 notifyDataSetChanged 会闪回旧序
                LocalMusicBean moved = data.remove(from);
                data.add(to, moved);
                adapter.notifyItemMoved(from, to);
                return true;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int direction) {
                // 不支持滑动删除（删除走 × 按钮，避免误删）
            }

            @Override
            public void clearView(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
                super.clearView(rv, vh);
                // 拖动结束：把最终顺序提交给服务（逐条移动，保证与 data 一致）。
                // 直接按 data 的键序列重建最稳：逐项插入到目标位置
                for (int i = 0; i < data.size(); i++) {
                    int cur = indexOfKey(musicService.getPlayQueue(), data.get(i).getStableKey());
                    if (cur >= 0 && cur != i) {
                        musicService.moveQueueItem(cur, i);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });
        touch.attachToRecyclerView(rv);

        // 把手按下即开始拖动（配合 isLongPressDragEnabled=false 的"必须按把手"）
        adapter.setHandleTouchListener(new QueueAdapter.HandleTouchListener() {
            @Override
            public boolean onTouch(RecyclerView.ViewHolder vh, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    touch.startDrag(vh);
                }
                return false;
            }
        });

        final int scrollTo = musicService.getQueueIndex();
        adapter.setClickListener(new QueueAdapter.ClickListener() {
            @Override
            public void onRowClick(int position) {
                musicService.playQueueAt(position);
                popup[0].dismiss();
            }

            @Override
            public void onRemoveClick(int position) {
                if (position < 0 || position >= data.size()) {
                    return;
                }
                if (musicService.removeFromQueue(data.get(position))) {
                    if (refresh[0] != null) {
                        refresh[0].run();
                    }
                }
            }
        });

        LinearLayout.LayoutParams rvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, lvMax);
        card.addView(rv, rvLp);

        refresh[0] = new Runnable() {
            @Override
            public void run() {
                List<LocalMusicBean> q = musicService.getPlayQueue();
                if (q == null || q.isEmpty()) {
                    if (popup[0] != null && popup[0].isShowing()) {
                        popup[0].dismiss();
                    }
                    return;
                }
                data.clear();
                data.addAll(q);
                title.setText("播放列表（" + data.size() + "）");
                adapter.notifyDataSetChanged();
            }
        };
        refresh[0].run();

        // 清空：二次确认（清空会停播，属于破坏性操作）
        clearBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 确认弹窗主题跟随面板模式：播放页是强制深色沉浸背景，
                // 浅色模式下弹出的白底弹窗会与面板/页面割裂，
                // 所以强制深色时用既有深色弹窗主题
                int dlgTheme = forceDark
                        ? R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark
                        : R.style.ThemeOverlay_MusicPlayer_AlertDialog;
                DialogDim.attach(host, new androidx.appcompat.app.AlertDialog.Builder(host, dlgTheme)
                        .setTitle("清空播放列表")
                        .setMessage("将移除队列中全部 " + data.size() + " 首并停止播放。\n"
                                + "歌曲本身不会被删除，可随时从曲库重新播放。")
                        .setPositiveButton("清空", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                musicService.clearQueue();
                                if (popup[0] != null && popup[0].isShowing()) {
                                    popup[0].dismiss();
                                }
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show());
            }
        });

        // 遮罩按主题调深浅（日间浅/夜间深），强制深色时固定深遮罩
        boolean night = forceDark || (host.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        final LinearLayout mask = new LinearLayout(host);
        mask.setOrientation(LinearLayout.VERTICAL);
        mask.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        mask.setBackgroundColor(night ? 0x66000000 : 0x33000000);
        int pad = dp(host, 12);
        mask.setPadding(pad, pad, pad, dp(host, 16));
        mask.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 遮罩点击关闭：setOutsideTouchable 在焦点弹窗+全屏内容下不生效，
        // 直接给 mask 挂 OnClickListener（点卡片区域被消费不会冒泡到这里）
        mask.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                popup[0].dismiss();
            }
        });
        // 卡片消费自身点击（否则点卡片内非列表区会穿透到 mask 关窗）
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
            }
        });

        popup[0] = new PopupWindow(mask,
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, true);
        popup[0].setBackgroundDrawable(new GradientDrawable());
        popup[0].setOutsideTouchable(true);
        popup[0].setTouchable(true);
        // 蒙版盖住状态栏：PopupWindow 默认布局受显示内容区约束（状态栏下方起），
        // 全屏蒙版顶部会露出一段原页面背景很突兀；关闭裁剪（窗口加
        // FLAG_LAYOUT_NO_LIMITS）让 MATCH_PARENT 真正从状态栏顶铺到屏底
        popup[0].setClippingEnabled(false);

        // 实时跟随播放状态：面板开着时自动切歌，红字与滚动位置都要跟着走。
        // 之前没有这层监听，切歌后红字停在旧行（要关掉重开才对）
        final MusicService.OnStateChangedListener[] listenerRef =
                new MusicService.OnStateChangedListener[1];
        listenerRef[0] = new MusicService.OnStateChangedListener() {
            @Override
            public void onTrackChanged(int position) {
                if (adapterRef[0] == null) {
                    return;
                }
                int qi = musicService.getQueueIndex();
                adapterRef[0].setCurrentIndex(qi);
                if (qi >= 0) {
                    rv.scrollToPosition(qi);
                }
            }

            @Override
            public void onPlaybackChanged(boolean playing) {
            }

            @Override
            public void onListLoaded() {
                if (refresh[0] != null) {
                    refresh[0].run();
                }
            }

            @Override
            public void onCoverLoaded(Bitmap cover) {
            }
        };
        musicService.addUiListener(listenerRef[0]);

        popup[0].showAtLocation(host.getWindow().getDecorView(), Gravity.BOTTOM, 0, 0);
        // 当前曲高亮要在列表真正上屏后再设：setCurrentIndex 内部会
        // notifyItemChanged，adapter 未 attach 时调用属于无效刷新
        adapter.setCurrentIndex(musicService.getQueueIndex());
        // 每次打开都定位到当前播放行：当前曲上方 3 行起（网易云同款，
        // 当前曲仍落在视口内可及位置；含未布局首次，scrollToPosition 会记住）
        if (scrollTo >= 3) {
            rv.scrollToPosition(scrollTo - 3);
        } else if (scrollTo >= 0 && scrollTo < data.size()) {
            rv.scrollToPosition(scrollTo);
        }

        // 宿主窗口轻微暗化，关闭恢复
        final WindowRef win = new WindowRef(host.getWindow());
        win.dim(0.35f);
        popup[0].setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                win.restore();
                // 摘掉服务监听：面板已关，继续收回调既无用也可能持有已销毁的 View
                musicService.removeUiListener(listenerRef[0]);
            }
        });
    }

    /** 在队列里按键找位置（拖动提交用；找不到返回 -1） */
    private static int indexOfKey(List<LocalMusicBean> list, String key) {
        if (list == null || key == null) {
            return -1;
        }
        for (int i = 0; i < list.size(); i++) {
            LocalMusicBean b = list.get(i);
            if (b != null && key.equals(b.getStableKey())) {
                return i;
            }
        }
        return -1;
    }

    /** 队列行视图：序号（左轴）| 歌名 + 歌手（两行，长名省略不挤）| 把手 | × */
    private static final class QueueAdapter extends RecyclerView.Adapter<QueueAdapter.VH> {

        interface ClickListener {
            void onRowClick(int position);

            void onRemoveClick(int position);
        }

        interface HandleTouchListener {
            boolean onTouch(RecyclerView.ViewHolder vh, MotionEvent e);
        }

        private final AppCompatActivity host;
        private final MusicService service;
        private final List<LocalMusicBean> data;
        private final int textColor, subColor, curColor, handleColor, rowH;
        private ClickListener clickListener;
        private HandleTouchListener handleTouchListener;
        private int currentIndex = -1;

        QueueAdapter(AppCompatActivity host, MusicService service, List<LocalMusicBean> data,
                     int textColor, int subColor, int curColor, int handleColor, int rowH) {
            this.host = host;
            this.service = service;
            this.data = data;
            this.textColor = textColor;
            this.subColor = subColor;
            this.curColor = curColor;
            this.handleColor = handleColor;
            this.rowH = rowH;
        }

        void setClickListener(ClickListener l) {
            this.clickListener = l;
        }

        void setHandleTouchListener(HandleTouchListener l) {
            this.handleTouchListener = l;
        }

        void setCurrentIndex(int i) {
            int old = currentIndex;
            currentIndex = i;
            if (old >= 0 && old < data.size()) {
                notifyItemChanged(old);
            }
            if (i >= 0 && i < data.size()) {
                notifyItemChanged(i);
            }
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new VH(LayoutInflater.from(host).inflate(R.layout.item_queue, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int position) {
            LocalMusicBean bean = data.get(position);
            boolean cur = position == currentIndex;
            h.num.setText(String.valueOf(position + 1));
            h.song.setText(bean.getSong());
            String singer = bean.getSinger();
            h.singer.setText(TextUtils.isEmpty(singer) ? "" : singer);
            int main = cur ? curColor : textColor;
            h.song.setTextColor(main);
            h.num.setTextColor(cur ? curColor : subColor);
            h.singer.setTextColor(cur ? curColor : subColor);
            h.handle.setColorFilter(handleColor);
            h.close.setColorFilter(0xFF9B9B9B);

            h.itemView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (clickListener != null) {
                        clickListener.onRowClick(h.getBindingAdapterPosition());
                    }
                }
            });
            h.close.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (clickListener != null) {
                        clickListener.onRemoveClick(h.getBindingAdapterPosition());
                    }
                }
            });
            // 把手：按下即触发拖动（ItemTouchHelper.startDrag）
            h.handle.setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    if (handleTouchListener != null) {
                        return handleTouchListener.onTouch(h, e);
                    }
                    return false;
                }
            });
        }

        @Override
        public int getItemCount() {
            return data.size();
        }

        static final class VH extends RecyclerView.ViewHolder {
            final TextView num, song, singer;
            final ImageView handle, close;

            VH(View v) {
                super(v);
                num = v.findViewById(R.id.queue_num);
                song = v.findViewById(R.id.queue_song);
                singer = v.findViewById(R.id.queue_singer);
                handle = v.findViewById(R.id.queue_handle);
                close = v.findViewById(R.id.queue_close);
                View row = v.findViewById(R.id.queue_row);
                if (row != null) {
                    row.setMinimumHeight(dp(itemView, 52));
                }
            }
        }
    }

    private static int dp(View v, float value) {
        return Math.round(value * v.getResources().getDisplayMetrics().density);
    }

    /** 宿主窗口暗化的小封装（记录原值，dismiss 恢复） */
    private static final class WindowRef {
        final android.view.Window window;
        final float originDim;

        WindowRef(android.view.Window window) {
            this.window = window;
            this.originDim = window.getAttributes().dimAmount;
        }

        void dim(float amount) {
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.dimAmount = amount;
            window.setAttributes(lp);
        }

        void restore() {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.dimAmount = originDim;
            window.setAttributes(lp);
        }
    }

    private static int dp(AppCompatActivity a, float v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }
}
