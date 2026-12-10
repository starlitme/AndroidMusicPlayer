package com.starlitme.musicplayer;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * 播放列表面板（主页迷你栏 & 播放页共用）：底部浮层圆角卡片。
 * 展示播放队列顺序，当前曲红色；点行按队列点播，点 × 从队列移除
 * （移除正在播的曲接播下一首；队列清空自动关）。
 */
public class PlaylistPopup {

    /** 会话级浏览位置记忆：上次关闭时的（首行位置，当时正在播的队列序）。
     *  重开时：当前曲没变 → 恢复上次浏览位置（接着看，不打断现场）；
     *  当前曲变了（自动切到下一首/面板里点了别的歌）→ 跟随新当前曲定位。
     *  静态字段=仅会话内有效，进程重启自然清零（重开回到跟随当前曲） */
    private static int lastFirstVisible = -1;
    private static int lastAnchorIndex = -2;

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
        // 配色：跟随系统（读主题资源，日白夜深）或强制深色（播放页）；
        // 文字/当前曲色同步取对应色板
        final boolean forceDark = themeMode == THEME_FORCE_DARK;
        final int cardColor = forceDark ? 0xF2202020 : host.getColor(R.color.floating_bar_bg);
        final int strokeColor = forceDark ? 0x33FFFFFF : host.getColor(R.color.floating_bar_stroke);
        final int titleColor = forceDark ? 0xFFB4B4B4 : host.getColor(R.color.grey_light);
        final int textColor = forceDark ? 0xFFF2F2F2 : host.getColor(R.color.white);
        final int curColor = forceDark ? 0xFFEC4141 : host.getColor(R.color.neteas_red);
        final LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(cardColor);
        cardBg.setCornerRadius(dp(host, 30));
        cardBg.setStroke(Math.max(1, dp(host, 0.5f)), strokeColor);
        card.setBackground(cardBg);
        card.setElevation(dp(host, 8));

        final TextView title = new TextView(host);
        title.setTextColor(titleColor);
        title.setTextSize(14);
        title.setPadding(dp(host, 20), dp(host, 14), dp(host, 20), dp(host, 10));
        card.addView(title);

        final int rowH = dp(host, 44);  // 行高（minHeight+padding 撑出的经验值）
        // 列表高度固定（不随条目数变化）：与网易云一致——内容少时下方
        // 留白，超出则内部滚动；旧版 WRAP_CONTENT 在 1/2 条时缩成小盒子很难看
        final int lvMax = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.6f)
                - dp(host, 40); // 60% 屏高减标题区

        final ListView lv = new ListView(host);
        lv.setDivider(null);
        lv.setPadding(0, 0, 0, dp(host, 10));

        final List<LocalMusicBean> data = new ArrayList<>(queue);
        final BaseAdapter[] adapterRef = new BaseAdapter[1];
        final Runnable[] refresh = new Runnable[1];
        final PopupWindow[] popup = new PopupWindow[1];

        adapterRef[0] = new BaseAdapter() {
            @Override
            public int getCount() {
                return data.size();
            }

            @Override
            public Object getItem(int position) {
                return data.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                LinearLayout row;
                TextView tv;
                ImageView close;
                if (convertView instanceof LinearLayout) {
                    row = (LinearLayout) convertView;
                    tv = (TextView) row.getChildAt(0);
                    close = (ImageView) row.getChildAt(1);
                } else {
                    row = new LinearLayout(host);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    tv = new TextView(host);
                    tv.setTextSize(15);
                    tv.setSingleLine(true);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tvLp.setMargins(dp(host, 20), 0, dp(host, 8), 0);
                    row.addView(tv, tvLp);
                    close = new ImageView(host);
                    close.setImageResource(R.drawable.ic_close);
                    close.setColorFilter(0xFF9B9B9B);
                    LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
                            dp(host, 24), dp(host, 24));
                    clLp.rightMargin = dp(host, 16);
                    close.setPadding(dp(host, 5), dp(host, 5), dp(host, 5), dp(host, 5));
                    row.addView(close, clLp);
                    row.setMinimumHeight(rowH);
                    tv.setPadding(0, dp(host, 11), 0, dp(host, 11));
                }
                final LocalMusicBean bean = data.get(position);
                int cur = musicService.getQueueIndex();
                tv.setText(bean.getSong() + " - " + bean.getSinger());
                tv.setTextColor(position == cur ? curColor : textColor);
                close.setColorFilter(0xFF9B9B9B);
                close.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (musicService.removeFromQueue(bean) && refresh[0] != null) {
                            refresh[0].run();
                        }
                    }
                });
                return row;
            }
        };
        lv.setAdapter(adapterRef[0]);

        final int scrollTo = musicService.getQueueIndex();
        lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                musicService.playQueueAt(position);
                popup[0].dismiss();
            }
        });

        // 列表高度固定=lvMax（条目少时留白，超出内部滚动）
        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, lvMax);
        card.addView(lv, lvLp);

        refresh[0] = new Runnable() {
            @Override
            public void run() {
                List<LocalMusicBean> q = musicService.getPlayQueue();
                if (q == null || q.isEmpty()) {
                    if (popup[0] != null) {
                        popup[0].dismiss();
                    }
                    return;
                }
                data.clear();
                data.addAll(q);
                title.setText("播放列表（" + data.size() + "）");
                // 高度固定不变，无需动态调整
                adapterRef[0].notifyDataSetChanged();
            }
        };
        refresh[0].run();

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
        popup[0].showAtLocation(host.getWindow().getDecorView(), Gravity.BOTTOM, 0, 0);
        // 定位：当前曲与上次关闭时一致 → 恢复上次浏览位置（会话内记忆，
        // 不跨重启）；变了 → 跟随新当前曲（其上方 3 行起，网易云同款）；
        // 队列极短/无当前曲时不滚动（顶部即全景）
        if (scrollTo == lastAnchorIndex && lastFirstVisible >= 0) {
            lv.setSelection(Math.max(0, Math.min(lastFirstVisible, data.size() - 1)));
        } else if (scrollTo >= 3) {
            lv.setSelection(scrollTo - 3);
        }

        // 宿主窗口轻微暗化，关闭恢复
        final WindowRef win = new WindowRef(host.getWindow());
        win.dim(0.35f);
        popup[0].setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                win.restore();
                // 记忆快照：本次浏览位置 + 关闭瞬间的正在播队列序
                // （重开时按此判断恢复现场还是跟随新曲）
                lastFirstVisible = lv.getFirstVisiblePosition();
                lastAnchorIndex = musicService.getQueueIndex();
            }
        });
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
