package com.starlitme.musicplayer;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.widget.RemoteViews;

/**
 * 桌面小部件（满宽自适应，网易云/QQ音乐同款构图；宽度随启动器铺满整行
 *   ——4 列桌 4 格、5 列桌 5 格同一布局通吃，高度固定两行）：
 *   大封面（70dp，右下角锚定原 88dp 外缘）居左 + 歌名/歌手右列，按钮行紧贴内容下方，
 *   五键（播放模式/上一首/播放暂停/下一首/喜欢）等宽铺满，
 *   播放/暂停键放大居中；多余高度沉到卡片底部（固定空隙，
 *   不再随拉伸浮在按钮与文字之间）。
 * 更新链路（Service 主动推送，不做周期轮询）：
 * - 切歌/播停：MusicService 播放器 Listener（onMediaItemTransition /
 *   onIsPlayingChanged）→ pushFrom()
 * - 封面异步提取完成：补推一次（内嵌封面晚文本几秒到，通知大图同款补发逻辑）
 * - 服务死亡：MusicService.onDestroy → pushEmpty()（占位态 + 引导点击）
 * - 小部件添加/系统要求重渲染：onUpdate → startService(ACTION_WIDGET_SYNC)，
 *   由最权威的 Service 全量推（服务未起时 onStartCommand 首推即空态兜底）
 *
 * 按钮点击：PendingIntent.getService 直发 MusicService 既有播控 action
 * （与通知栏按钮同一条路径，Service 侧播控逻辑零新增）。
 *
 * RemoteViews 限制（系统代渲染，仅基础控件）：封面圆角在推送前用 Canvas
 * 裁剪成位图；封面压至 384px（88dp 高密度屏所需，且远低 binder 1MB 上限）；
 * 日/夜主题由资源系统自动解析（布局 @color 引用随系统切换，无需代码感知）。
 */
public class MusicWidgetProvider extends AppWidgetProvider {

    /** 小部件添加/系统重渲染时，请求 Service 全量推一次状态 */
    public static final String ACTION_WIDGET_SYNC =
            "com.starlitme.musicplayer.action.WIDGET_SYNC";

    /** PendingIntent 请求码（通知栏用了 1~7，错开） */
    private static final int REQ_PREV = 11;
    private static final int REQ_TOGGLE = 12;
    private static final int REQ_NEXT = 13;
    private static final int REQ_OPEN = 14;
    private static final int REQ_MODE = 15;
    private static final int REQ_LIKE = 16;

    /** 抖动合并：一次切歌会连触「切歌+播放态+封面」三连回调（数百 ms 内），
     *  150ms 窗口内合并为一次跨进程推送（widget 更新走 binder，省则省） */
    private static final long PUSH_DEBOUNCE_MS = 150;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static MusicService pendingService;

    /**
     * 圆角缩略图缓存：**同一张封面只裁一次**。
     *
     * 为什么需要：pushRendered 在每次状态变化时都会走一遍 roundThumb——
     * 而切歌/播停/点红心都会触发推送，其中**只有切歌会换封面**。
     * 原实现每次都要 方裁 → 缩放 → 建 384² ARGB 位图（≈590KB）→ Canvas 裁剪，
     * 而这些重复工作产生的位图内容完全相同。
     *
     * 缓存键用封面对象本身（IdentityHashMap 语义）：MusicService 对同一首歌
     * 返回的是同一个 Bitmap 引用，换歌即换引用，所以引用相等就是"封面没变"。
     * 持有的是**裁剪后的小图**（384²），不是原图，内存可控；换歌时旧条目被替换。
     */
    private static Bitmap cachedSrc;      // 缓存对应的原封面（引用比较）
    private static Bitmap cachedThumb;    // 缓存结果

    /** 带缓存的圆角缩略图：原封面引用未变则直接复用上次结果 */
    private static synchronized Bitmap roundThumbCached(Bitmap src) {
        if (src == null) {
            cachedSrc = null;
            cachedThumb = null;
            return null;
        }
        if (src == cachedSrc && cachedThumb != null && !cachedThumb.isRecycled()) {
            return cachedThumb;
        }
        Bitmap out = roundThumb(src);
        cachedSrc = src;
        cachedThumb = out;
        return out;
    }

    /** Service 状态变化时调用（主线程）：合并抖动后全量推当前状态 */
    public static void pushFrom(MusicService service) {
        if (service == null) {
            return;
        }
        pendingService = service;
        MAIN.removeCallbacks(PUSH_RUN);
        MAIN.postDelayed(PUSH_RUN, PUSH_DEBOUNCE_MS);
    }

    /** 服务死亡/无歌：占位态（占位封面 + 引导文案，点击任意处进 App）。
     *  模式/红心图标用默认态（顺序/空心） */
    public static void pushEmpty(Context ctx) {
        MAIN.removeCallbacks(PUSH_RUN);
        pendingService = null;
        pushRendered(ctx, ctx.getString(R.string.widget_empty_title),
                ctx.getString(R.string.widget_empty_singer), null,
                R.drawable.ic_wyy_order, false, false, true);
    }

    private static final Runnable PUSH_RUN = new Runnable() {
        @Override
        public void run() {
            MusicService s = pendingService;
            pendingService = null;
            if (s == null) {
                return;
            }
            LocalMusicBean bean = s.getCurrentTrack();
            boolean playing = s.isUiPlaying();
            // 走缓存版：同一张封面（同引用）不重复裁剪
            Bitmap cover = roundThumbCached(s.getCurrentCover());
            if (bean == null) {
                pushRendered(s, s.getString(R.string.widget_empty_title),
                        s.getString(R.string.widget_empty_singer), null,
                        R.drawable.ic_wyy_order, false, false, true);
            } else {
                pushRendered(s, bean.getSong(), bean.getSinger(), cover,
                        s.modeIconRes(), s.isCurrentLiked(), playing, false);
            }
        }
    };

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        // 添加小部件/系统重渲染：交给最权威的 Service 全量推。
        // 服务未起时本次 startService 将其拉起，onStartCommand 首推即空态。
        // 异常兑底（后台 startService 受限等）：直接推空态，保证小部件不空窗
        try {
            context.startService(new Intent(context, MusicService.class)
                    .setAction(ACTION_WIDGET_SYNC));
        } catch (Throwable ignored) {
            pushEmpty(context);
        }
    }

    /** 全量渲染并推送所有小部件实例（无实例时直接返回，白推零开销）。
     *  单一布局，无档位分支 */
    private static void pushRendered(Context ctx, String song, String singer,
                                     Bitmap cover, int modeIcon, boolean liked,
                                     boolean playing, boolean empty) {
        try {
            AppWidgetManager am = AppWidgetManager.getInstance(ctx);
            int[] ids = am.getAppWidgetIds(
                    new ComponentName(ctx, MusicWidgetProvider.class));
            if (ids == null || ids.length == 0) {
                return;
            }
            for (int id : ids) {
                RemoteViews views = new RemoteViews(ctx.getPackageName(), R.layout.music_widget);
                fillViews(ctx, views, song, singer, cover, modeIcon, liked, playing, empty);
                am.updateAppWidget(id, views);
            }
        } catch (Throwable ignored) {
            // widget 宿主极端异常（桌面进程重构中等）不外溢，下次状态变化重推自愈
        }
    }

    /** 填充布局（单一 4x2 布局，id 固定齐全） */
    private static void fillViews(Context ctx, RemoteViews views, String song, String singer,
                                  Bitmap cover, int modeIcon, boolean liked,
                                  boolean playing, boolean empty) {
        // 封面：空态/无图用占位；正常态用推送前裁好的圆角位图
        if (empty || cover == null) {
            views.setImageViewResource(R.id.widget_cover, R.drawable.wyy_cover_blank);
        } else {
            views.setImageViewBitmap(R.id.widget_cover, cover);
        }
        views.setTextViewText(R.id.widget_title, song == null ? "" : song);
        views.setTextViewText(R.id.widget_singer, singer == null ? "" : singer);
        views.setImageViewResource(R.id.widget_toggle,
                playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
        // 播放模式图标随当前模式；喜欢实/空随收藏态（通知栏同源图标）
        views.setImageViewResource(R.id.widget_mode, modeIcon);
        views.setImageViewResource(R.id.widget_like,
                liked ? R.drawable.ic_wyy_fav_music : R.drawable.ic_wyy_like);

        // 点击事件：空态时全部引导进 App；正常态五键走 Service 播控/自定义命令
        if (empty) {
            PendingIntent open = openApp(ctx);
            views.setOnClickPendingIntent(R.id.widget_mode, open);
            views.setOnClickPendingIntent(R.id.widget_prev, open);
            views.setOnClickPendingIntent(R.id.widget_toggle, open);
            views.setOnClickPendingIntent(R.id.widget_next, open);
            views.setOnClickPendingIntent(R.id.widget_like, open);
        } else {
            views.setOnClickPendingIntent(R.id.widget_mode,
                    serviceAction(ctx, MusicService.ACTION_CYCLE_PLAY_MODE, REQ_MODE));
            views.setOnClickPendingIntent(R.id.widget_prev,
                    serviceAction(ctx, MusicService.ACTION_PREVIOUS, REQ_PREV));
            views.setOnClickPendingIntent(R.id.widget_toggle,
                    serviceAction(ctx, MusicService.ACTION_PLAY_PAUSE, REQ_TOGGLE));
            views.setOnClickPendingIntent(R.id.widget_next,
                    serviceAction(ctx, MusicService.ACTION_NEXT, REQ_NEXT));
            views.setOnClickPendingIntent(R.id.widget_like,
                    serviceAction(ctx, MusicService.ACTION_TOGGLE_LIKE, REQ_LIKE));
        }
        // 主体点击（封面/文字区）恒进播放页，与通知栏 contentIntent 同落点
        views.setOnClickPendingIntent(R.id.widget_cover, openApp(ctx));
        views.setOnClickPendingIntent(R.id.widget_title, openApp(ctx));
        views.setOnClickPendingIntent(R.id.widget_singer, openApp(ctx));
    }

    /** 进播放页（与通知栏点击同落点：任务在则提栈顶，不在则新建） */
    private static PendingIntent openApp(Context ctx) {
        Intent it = new Intent(ctx, NowPlayingActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(ctx, REQ_OPEN, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 播控/模式/喜欢：startService 既有 action（与通知栏按钮完全同路） */
    private static PendingIntent serviceAction(Context ctx, String action, int reqCode) {
        Intent it = new Intent(ctx, MusicService.class);
        it.setAction(action);
        return PendingIntent.getService(ctx, reqCode, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 封面 → 384px 中心方裁 + 12% 圆角位图：
     *  70dp 封面在 4x 密度屏需 ~280px，384px 保清晰兼留余量；RemoteViews
     *  序列化走 binder（上限 1MB），384x384x4 ≈ 590KB 足够；圆角由 Canvas
     *  clipPath 完成（RemoteViews 无自定义 View，布局端裁不了）。中间产物不 recycle（可能与调用方
     *  currentCover 同引用，误回收会崩桌面渲染），小尺寸副本交给 GC */
    private static Bitmap roundThumb(Bitmap src) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        try {
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            int edge = Math.min(w, h);
            Bitmap square = Bitmap.createBitmap(src, (w - edge) / 2, (h - edge) / 2, edge, edge);
            int target = Math.min(384, edge);
            Bitmap scaled = edge == target ? square
                    : Bitmap.createScaledBitmap(square, target, target, true);
            Bitmap out = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Path p = new Path();
            float r = target * 0.12f;
            p.addRoundRect(new RectF(0, 0, target, target), r, r, Path.Direction.CW);
            c.clipPath(p);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(scaled, 0, 0, paint);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
