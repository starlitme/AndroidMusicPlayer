package com.starlitme.musicplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ListenableFuture;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.CommandButton;
import androidx.media3.session.MediaController;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.MediaStyleNotificationHelper;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 音乐播放前台服务（media3 版：MediaSessionService + ExoPlayer + MediaSession）。
 *
 * 设计要点：
 * 1. ExoPlayer 全程只存在这一个实例（包一层 ForwardingPlayer 拦截播控
 *    命令），生命周期与 Activity 完全解耦；队列/播放模式独立于此层，
 *    一首一 set，接续逻辑在 STATE_ENDED 集中处理（与旧 MediaPlayer 的
 *    onCompletion 同语义）。
 * 2. 通知：自建 NotificationCompat（六按钮/紧凑视图/封面 MediaStyle 不变），
 *    自管时机（出声即挂前台、暂停保留、点关闭才撤——复刻迁移前行为；
 *    override 单参 onUpdateNotification 宣告接管，框架异步路径不再触碰），
 *    MediaStyle 换用 media3 的 MediaStyleNotificationHelper 挂 session token。
 * 3. 队列推进（next/previous/四模式）为本服务自有逻辑，不交给
 *    ExoPlayer 播放列表——保持既有行为零变化。
 * 4. 音频焦点仍手动管理（handleAudioFocus=false）：保住「与其他应用
 *    同时播放」开关的既有语义。
 * 5. Activity 只通过 Binder 做展示与转发操作（onBind 双分发：media3
 *    框架绑定走 super，页面绑定走 LocalBinder，UI 层零改动）。
 */
public class MusicService extends MediaSessionService {

    public static final String ACTION_PLAY_PAUSE = "com.starlitme.musicplayer.action.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.starlitme.musicplayer.action.NEXT";
    public static final String ACTION_PREVIOUS = "com.starlitme.musicplayer.action.PREVIOUS";
    public static final String ACTION_STOP = "com.starlitme.musicplayer.action.STOP";
    /** 通知栏播放方式按钮：循环切换 顺序→列表循环→单曲循环→随机 */
    public static final String ACTION_CYCLE_PLAY_MODE = "com.starlitme.musicplayer.action.CYCLE_PLAY_MODE";
    /** 通知栏“我喜欢”切换（加/移出默认歌单，与播放页红心同逻辑） */
    public static final String ACTION_TOGGLE_LIKE = "com.starlitme.musicplayer.action.TOGGLE_LIKE";
    /** 重新扫描本地音乐；附带 EXTRA_MIN_DURATION_SEC 时同时更新过滤时长 */
    public static final String ACTION_RESCAN = "com.starlitme.musicplayer.action.RESCAN";
    /** 视频播放页起播请求：仅暂停正在播的音乐（已暂停/未播不动作，绝不误启动） */
    public static final String ACTION_VIDEO_PAUSE = "com.starlitme.musicplayer.action.VIDEO_PAUSE";

    /** 桌面小部件：添加/系统重渲染时请求 Service 全量推一次状态 */
    public static final String ACTION_WIDGET_SYNC = "com.starlitme.musicplayer.action.WIDGET_SYNC";
    /** 冷启动恢复失败退出时收尾残留视频会话（视频页 releaseStaleVideoSession 发） */
    public static final String ACTION_VIDEO_RELEASE = "com.starlitme.musicplayer.action.VIDEO_RELEASE";
    /** 视频通知本体点击标记（contentIntent 专属）：视频页据此识别“通知
     *  拉回”场景，转场兜底暂停后自动恢复播放（与手动暂停区分） */
    public static final String EXTRA_FROM_VIDEO_NOTIFICATION = "from_video_notification";
    public static final String EXTRA_MIN_DURATION_SEC = "min_duration_sec";

    /** 状态栏歌词：当前行变化广播（同包内定向发送，StatusBarLrcService 接收）。
     *  visible=true 播放中显示 / false 暂停、停止、无歌词时隐藏 */
    public static final String ACTION_STATUSBAR_LRC = "com.starlitme.musicplayer.action.STATUSBAR_LRC";
    public static final String EXTRA_LRC_TEXT = "lrc_text";
    public static final String EXTRA_LRC_VISIBLE = "lrc_visible";
    /** 悬浮窗服务启动时发来的状态查询：收到即回一条“当前句+显隐”，让刚挂上的
     *  悬浮窗立即对齐（否则播放中开开关要空窗到下一句歌词变化才显示） */
    public static final String ACTION_STATUSBAR_LRC_QUERY = "com.starlitme.musicplayer.action.STATUSBAR_LRC_QUERY";

    public static final String PREFS_NAME = "music_settings";
    /** 与其他应用同时播放（默认关）：开=不请求/不响应音频焦点，两个应用可同时出声 */
    public static final String KEY_MIX_AUDIO = "mix_audio";
    /** 文件夹过滤（StringSet，存被隐藏目录的绝对路径；设置页勾选=显示，未勾选=隐藏） */
    public static final String KEY_EXCLUDED_DIRS = "excluded_dirs";
    public static final String KEY_MIN_DURATION_SEC = "min_duration_sec";
    /** 上次播放曲目的稳定凭据（uri 优先），用于冷启动恢复 */
    public static final String KEY_LAST_TRACK_PATH = "last_track_path";
    /** 播放模式：0顺序 1列表循环 2单曲循环 3随机（持久化） */
    public static final String KEY_PLAY_MODE = "play_mode";
    public static final int MODE_SEQUENCE = 0;
    public static final int MODE_LOOP = 1;
    public static final int MODE_ONE_LOOP = 2;
    public static final int MODE_SHUFFLE = 3;
    private int playMode = MODE_SEQUENCE;
    /** 默认过滤：时长低于 60 秒的音频不进列表（与原版行为一致） */
    private static final int DEFAULT_MIN_DURATION_SEC = 60;

    private static final int NOTIFICATION_ID = 100;
    /** 视频：通知 id 与会话（视频播放期间进通知栏/系统媒体控制） */
    private static final int VIDEO_NOTIFICATION_ID = 101;
    private MediaSession videoSession;
    /** 音乐通知被视频让位过（仅此情形退出时归还，避免凭空冒出音乐通知） */
    private boolean musicNotifSuppressedByVideo = false;
    /** 视频播放页弱引用（关闭按钮要通知它 finish；防泄漏用 WeakReference） */
    private static java.lang.ref.WeakReference<VideoPlayerActivity> videoActivityRef;

    /** 视频页注册自身（onCreate 调；onDestroy 后引用自动失效） */
    public static void setVideoActivity(VideoPlayerActivity a) {
        videoActivityRef = new java.lang.ref.WeakReference<>(a);
    }

    /** 视频页存活实例（片库进程内直切换片入口）；已销毁返回 null */
    public static VideoPlayerActivity getVideoActivity() {
        return videoActivityRef == null ? null : videoActivityRef.get();
    }

    // ==================== 视频：通知栏会话 ====================

    /** 视频播放开启系统媒体通知（视频页 onCreate/换片时调用；视频 player
     *  由页面持有，会话桥接转发播控）。音乐通知同期让位（暂停态卡撤下、
     *  视频卡独占媒体控制，避免双卡），退出视频后归还。
     *  换片重入幂等：会话已存在时仅 setPlayer 换芯，绝不销毁重建——
     *  session 对象是系统侧（PiP 小窗菜单/系统媒体卡）的绑定凭据，
     *  重建即断（小窗直切换片后菜单按钮消失的根源）；通知/前台链
     *  仅首建时走（换片刷新由 updateVideoNotification 负责） */
    public void openVideoSession(Player vp) {
        if (videoSession != null) {
            try {
                videoSession.setPlayer(new VideoPlayerBridge(vp));
                // android.util.Log.i("MusicService", "video session reused (setPlayer)");
                return;
            } catch (Throwable t) {
                // 官方 API 意外失败（理论不可达）：退回复建路径兜底
                // android.util.Log.w("MusicService", "video setPlayer failed, rebuild", t);
                releaseVideoSession();
            }
        }
        try {
            videoSession = new MediaSession.Builder(this, new VideoPlayerBridge(vp))
                    // 唯一 ID：同一服务多会话不可重复（默认都是空串，曾因此
                    // addSession 拋 SessionID 冲突异常被静默吞，通知发不出来）
                    .setId("video")
                    .setSessionActivity(buildVideoContentIntent())
                    .build();
            addSession(videoSession);
            // android.util.Log.i("MusicService", "video session created");
        } catch (Throwable t) {
            // 不静默：留栈到日志，问题可在 logcat 定位（不崩进程）
            // android.util.Log.w("MusicService", "openVideoSession failed", t);
            videoSession = null;
            return;
        }
        // 音乐通知让位（服务仍在，bind 保活；前台标记由视频通知接管）
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (inForeground) {
            musicNotifSuppressedByVideo = true;
            stopForeground(false); // DETACH：不撤通知，保留可见性直到换位
            inForeground = false;
        }
        if (nm != null) {
            nm.cancel(NOTIFICATION_ID);
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(VIDEO_NOTIFICATION_ID, buildVideoNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(VIDEO_NOTIFICATION_ID, buildVideoNotification());
            }
        } catch (Throwable t) {
            // android.util.Log.w("MusicService", "video startForeground failed", t);
            // 前台服务被系统拒绝也要让通知可见（用户点它仍能回视频页）
            try {
                if (nm != null) {
                    nm.notify(VIDEO_NOTIFICATION_ID, buildVideoNotification());
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 视频通知随剧集切换重建（标题取自当前 MediaItem.metadata） */
    public void updateVideoNotification() {
        if (videoSession == null) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(VIDEO_NOTIFICATION_ID, buildVideoNotification());
        }
    }

    /** 视频通知（系统媒体卡按会话渲染播放/暂停/关闭；addAction 兜底
     *  旧 ROM 的通知直接渲染路径） */
    private Notification buildVideoNotification() {
        String title = "视频播放";
        try {
            Player p = videoSession.getPlayer();
            if (p != null && p.getCurrentMediaItem() != null
                    && p.getCurrentMediaItem().mediaMetadata.title != null) {
                title = String.valueOf(p.getCurrentMediaItem().mediaMetadata.title);
            }
        } catch (Throwable ignored) {
        }
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(title)
                .setContentIntent(buildVideoContentIntent())
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setStyle(new MediaStyleNotificationHelper.MediaStyle(videoSession))
                .build();
    }

    /** 结束视频会话（视频页 onDestroy）：撤视频通知，音乐通知仅在被让位过时归还 */
    public void closeVideoSession() {
        releaseVideoSession();
        try {
            if (musicNotifSuppressedByVideo) {
                musicNotifSuppressedByVideo = false;
                startForegroundOnce();
                updateNotification();
            }
        } catch (Throwable t) {
            // android.util.Log.w("MusicService", "restore music notification failed", t);
        }
    }

    /** 仅释放视频会话与通知（不碰音乐通知）：openVideoSession 内部复用。
     *  撤通知前必须先摘前台位：101 是 startForeground 挂的前台服务通知，
     *  nm.cancel 对前台通知无效（Android 规定前台位通知只能 stopForeground
     *  摘除）——旧版漏了这步，外部打开场景（音乐从未让位、退出后无人
     *  接走前台位）退出视频页后 101 残留，点残留通知会走冷启动 fallback
     *  转主页（“点通知到主页”的根源）。DETACH 手法与 openVideoSession
     *  让位音乐通知时同款：保留可见性交由随后的 cancel；音乐让位场景
     *  由 closeVideoSession 随后 startForegroundOnce 重新上前台 */
    private void releaseVideoSession() {
        if (videoSession != null) {
            try {
                videoSession.release();
            } catch (Throwable ignored) {
            }
            videoSession = null;
            // android.util.Log.i("MusicService", "video session released");
            // DETACH：摘前台位（通知保留可见，下面 cancel）。只在确有
            // 视频会话时摘——视频会话已不在（onDestroy 已收过尾）时前台
            // 位可能是刚归还的音乐通知，误摘会让音乐丢前台保护
            try {
                stopForeground(false);
            } catch (Throwable ignored) {
            }
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(VIDEO_NOTIFICATION_ID);
        }
    }

    /** 视频 player 的会话桥：play/pause 透传（通知栏/锁屏/耳机控制）；
     *  stop（关闭按钮）→ 结束视频页整体（页面 finish 里会 closeVideoSession） */
    private class VideoPlayerBridge extends androidx.media3.common.ForwardingPlayer {
        VideoPlayerBridge(Player wrapped) {
            super(wrapped);
        }

        @Override
        public void stop() {
            VideoPlayerActivity act = videoActivityRef == null ? null : videoActivityRef.get();
            if (act != null && !act.isFinishing()) {
                act.finish();
            } else {
                closeVideoSession();
            }
        }
    }
    private static final String CHANNEL_ID = "music_playback_channel";

    /** 播放内核：ExoPlayer（不自动焦点/不自动耳机拔出——两者均手动，行为不变） */
    private ExoPlayer player;
    /** 会话包装的转发层：拦 play/pause/next/previous/stop/seek 等系统面板
     *  与通知按钮的播控命令，路由到本服务既有方法（习惯零变化） */
    private ForwardingPlayer forwardingPlayer;
    /** media3 会话（替代 MediaSessionCompat：锁屏/系统媒体控制/自定义按钮） */
    private MediaSession mediaSession;
    /** 媒体卡按钮的授权载体（详见 connectMediaButtonAuthController 注释） */
    private ListenableFuture<MediaController> mediaButtonAuthFuture;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    /** 当前是否持有音频焦点；请求失败时不发声 */
    private boolean hasFocus = false;
    /** 因焦点丢失暂停中（来电/其他播放器），焦点回来后自动续播 */
    private boolean pausedByFocusLoss = false;
    /** 「与其他应用同时播放」开关监听：播放中切换即时生效 */
    private final SharedPreferences.OnSharedPreferenceChangeListener mixAudioListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
                    if (!KEY_MIX_AUDIO.equals(key) || player == null) {
                        return;
                    }
                    boolean mix = prefs.getBoolean(KEY_MIX_AUDIO, false);
                    if (mix) {
                        // 开：物理释放当前焦点（他应用可立即拿回），本应用继续播放不受打断
                        freePhysicalFocus();
                    } else if (isUiPlaying()) {
                        // 关：撤掉 mix 假旗重新入焦点协议；抢不到则暂停等焦点回来续播
                        hasFocus = false;
                        if (!requestFocus()) {
                            pausedByFocusLoss = true;
                            pause();
                        }
                    } else {
                        // 关且未播放：只需撤旗，下次播放自然走完整请求
                        hasFocus = false;
                    }
                }
            };
    /** 拔耳机/断蓝牙自动暂停 */
    private BroadcastReceiver noisyReceiver;
    private final List<LocalMusicBean> musicList = new ArrayList<>();
    /** 曲库版本号：每次曲库重建（首载 / 重扫）自增。页面在"监听器不在场"的
     *  时点（设置页重扫期间主页已 onStop 注销监听、服务实例被 stopSelf 回收
     *  后重建）拿不到 onListLoaded，只能靠版本号比对判断手上的列表是否旧数据
     *  （见 MainActivity.syncMusicList）。volatile：服务与页面同进程同主线程，
     *  仅作跨回调时点的可见性保险 */
    private volatile int musicListVersion = 0;
    private boolean listLoaded = false;
    /** -1 表示尚未选中任何曲目（musicList 索引，纯 UI 高亮/展示用；
     *  “下一首播放/添加至播放列表”只重排 playQueue，musicList 永远媒体库序） */
    private int currentPlayPosition = -1;
    /** 播放队列：与 musicList 同元素但顺序可重排（下一首/末尾定制）。
     *  null=从未定制（与 musicList 同序），首次重排时惰性初始化为全量副本 */
    private List<LocalMusicBean> playQueue = null;
    /** 当前播放在 playQueue 中的索引（queue 未初始化时无意义） */
    private int queueIndex = -1;
    /** 播放队列持久化键（SP：队列 stableKey 的 JSON 序列）。空串=无定制记录 */
    public static final String KEY_QUEUE_ORDER = "queue_order_json";
    /** 标签编辑入口开关（三点菜单第三项「音乐标签」显示与否），默认关 */
    public static final String KEY_TAG_EDIT_ENABLED = "tag_edit_enabled";
    /** 视频页开关（主页底栏「片库」Tab 显隐，读本地视频；默认关） */
    public static final String KEY_VIDEO_PAGE_ENABLED = "video_page_enabled";
    /** 液态玻璃浮层开关（迷你栏/TAB 栏胶囊换半透明磨砂玻璃底；默认关保持原观感，
     *  设置页开关控制，MainActivity.onResume 应用） */
    public static final String KEY_LIQUID_GLASS = "liquid_glass";
    /** 视频快进/快退单次时长（秒，控制条官方 -/+ 按钮；默认 10） */
    public static final String KEY_VIDEO_SEEK_SEC = "video_seek_sec";
    /** 视频长按快进倍速（2/2.5/3/4；默认 3） */
    public static final String KEY_VIDEO_FF_SPEED = "video_ff_speed";
    /** 视频读取权限系统弹窗只出一次（含拒绝；此后未授权不再弹，空态引导去系统设置） */
    public static final String KEY_VIDEO_PERM_ASKED = "video_perm_asked";
    /** 曾至少授权过一次（全量或部分）。「仅本次允许」到期收回后凭此标记重新弹框
     *  ——一次性授权的正确语义就是下次会话再问；硬拒绝时系统自动不弹框不会骚扰 */
    public static final String KEY_VIDEO_PERM_GRANTED_ONCE = "video_perm_granted_once";
    /** 暂停时记录的进度，恢复播放时 seekTo 回去 */
    private int pausePositionInSong = 0;
    /** 连续播放失败计数（文件损坏自动跳歌的循环保护；play 成功清零） */
    private int playFailCount = 0;
    /** 预装载标记：冷启动/授权补扫的 selectWithoutPlay 只装载不出声，
     *  装载期失败按“选中项不可用”静默处理（不 Toast、不自动跳歌）。
     *  置位于 prepare 前，清除于三条路径：装载成功（READY）/显式播放
     *  （playBean）/装载失败处理（onPlayerError） */
    private volatile boolean preloadingItem = false;
    /** 前台服务已挂（通知自管；startForegroundOnce 挂/updateNotification 门槛） */
    private boolean inForeground = false;
    /** 随机模式已播历史（bean 引用集合，整轮内不重复；重排/重扫作废） */
    private List<LocalMusicBean> shuffleHistory;

    /** 当前曲目的专辑封面（从歌曲文件内嵌图提取），无则为 null */
    private Bitmap currentCover;
    /** 通知栏大图专用缩图（~256px，切歌随 currentCover 重建）：通知大图标
     *  实显约 64dp，旧版直接塞 1024px 原图仅系统侧 parcel 拷贝就 4MB/次
     *  （切歌/播放态变化都重发）；锁屏清晰度由 MediaSession 的 1024 保证 */
    private Bitmap smallCover;

    /** 切歌内存回收节拍：新封面全部落定（视图/通知/会话都改挂新图）后
     *  延迟 1s 请求一次完整 GC——上一首产生的封面等垃圾不等 GC 压力型
     *  触发（实测堆会顶到 800M 才收，就是持续爬升的机制本源）；
     *  O+ 位图像素在 native 堆，cleaner 随这次 GC 即时归还。
     *  removeCallbacks 去重：快速连切 N 首只排最后一次 */
    private final Runnable trackSwitchGc = new Runnable() {
        @Override
        public void run() {
            System.gc();
        }
    };
    /** 无封面占位图（App 图标解码缓存）：Android 13+ 系统媒体通知从
     *  MediaSession metadata 取封面，切歌时若 metadata 不带封面字段，
     *  系统（含 MIUI）会继续显示上一首的封面——必须立刻写入占位图顶掉旧图 */
    private Bitmap placeholderCover;

    /** 会话保活刷新周期：系统媒体通知进度由 PlaybackState 外推渲染，
     *  任何一次“位置被钉死”的坏状态都会永久卡住通知；播放期间周期回写真实位置自愈 */
    private static final long LRC_REFRESH_MS = 200L;

    // ==================== 状态栏歌词（服务端数据源） ====================

    /** 当前曲目解析后的歌词时间轴，元素为 [timeMs, text] */
    private final List<long[]> lrcTimeline = new ArrayList<>();
    private final List<String> lrcTexts = new ArrayList<>();
    /** 无时间标签的纯文本歌词（true 时不推送状态栏歌词） */
    private boolean lrcUnsynced = false;
    /** 当前已推送给外部的歌词行号，-1 表示未开始 */
    private int lrcCurrentIndex = -1;
    private final ExecutorService lrcExecutor = Executors.newSingleThreadExecutor();
    /** 状态栏歌词开关的 SharedPreferences 键（设置页写入，服务读取决定是否推送） */
    public static final String KEY_STATUSBAR_LRC = "statusbar_lrc_enabled";
    /** 悬浮窗服务启动后发 ACTION_STATUSBAR_LRC_QUERY 查询当前歌词状态，收到即
     *  回一条“当前句+显隐”广播让悬浮窗立即对齐（避免开开关后要等下一句才显示） */
    private final BroadcastReceiver sbLrcQueryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_STATUSBAR_LRC_QUERY.equals(intent.getAction())) {
                pushCurrentLrc(isUiPlaying());
            }
        }
    };

    /** 状态栏歌词换行检查：独立高频节拍（200ms），平均迟到 500ms→100ms.
     *  与 session 保活同生命周期（scheduleSessionRefresh 统一挂/摘）；
     *  行没变不发广播，开销只是一次数组二分查找。 */
    private final Runnable lrcRefresh = new Runnable() {
        @Override
        public void run() {
            if (isUiPlaying()) {
                pushStatusbarLyricIfChanged();
                mainHandler.postDelayed(this, LRC_REFRESH_MS);
            }
        }
    };
    private final ExecutorService coverExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** 所有已注册的 UI 监听（列表页/详情页各自注册，互不覆盖） */
    private final CopyOnWriteArrayList<OnStateChangedListener> uiListeners = new CopyOnWriteArrayList<>();

    public interface OnStateChangedListener {
        void onTrackChanged(int position);
        void onPlaybackChanged(boolean playing);
        void onListLoaded();

        /** 播放模式切换回调（默认空，需要的页面实现） */
        default void onPlayModeChanged(int mode) {
        }

        /** 当前曲目封面提取完成后回调（从歌曲内嵌图提取，可能为 null） */
        default void onCoverLoaded(Bitmap cover) {
        }
    }

    public class LocalBinder extends Binder {
        public MusicService getService() {
            return MusicService.this;
        }
    }

    private final LocalBinder binder = new LocalBinder();

    /** 服务存活标志（onCreate 置位、onDestroy 复位）：同进程绑定在服务被
     *  单独停掉时收不到 onServiceDisconnected，前台页用它自检旧 binder
     *  是否已失效（挂后台被系统杀后再回来，页面还在但服务死了的场景） */
    private volatile boolean serviceAlive = false;

    /** 给绑定方的前台健康自检用：onResume 检测死实例后断开重绑拉新 */
    public boolean isServiceAlive() {
        return serviceAlive;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        serviceAlive = true;
        player = new ExoPlayer.Builder(this)
                // 手动焦点管理（保留「与其他应用同时播放」开关的既有语义），
                // 不交给 ExoPlayer 自动处理
                .setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                                .build(),
                        false)
                .build();
        // 一首一 set：播完/出错的事件驱动接续逻辑（与旧 MediaPlayer 的
        // onCompletion/onError 同语义，四模式分支一行未动）
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_ENDED) {
                    handlePlaybackEnded();
                } else if (playbackState == Player.STATE_READY) {
                    // 预装载成功：此后再报错按真实播放失败处理
                    preloadingItem = false;
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                // 预装载（仅装载不出声）失败：不弹 Toast、不自动跳歌，静默
                // 回到未起播状态，等用户真正点播放时再走完整起播
                //（届时坏曲一次提示+自动跳下一首，反馈与接续语义都在）。
                // 刚装授权即“弹好几遍无法播放+自己开始放歌”的根源：这里把
                // 冷启动装载失败误当成播放中断推进了跳歌链
                if (preloadingItem) {
                    preloadingItem = false;
                    return;
                }
                // 文件损坏/不可解码：Toast+跳歌+连续失败上限（旧版同步 prepare
                // 失败路径同行为；达上限停下并同步 UI 为暂停态）
                if (!musicList.isEmpty()) {
                    Toast.makeText(MusicService.this,
                            "该文件无法播放", Toast.LENGTH_SHORT).show();
                    onPlayFailed();
                }
            }

            @Override
            public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                // 桌面小部件：切歌即推（150ms 抖动合并，与通知刷新同事件源）
                MusicWidgetProvider.pushFrom(MusicService.this);
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                // 桌面小部件：播/停即推（覆盖页面/通知/媒体面板所有触发路径）
                MusicWidgetProvider.pushFrom(MusicService.this);
            }

            @Override
            public void onAudioSessionIdChanged(int audioSessionId) {
                // 音轨建立/重建：挂音乐链音效（均衡器/低音/声场/响度，
                //  AudioFxManager 双链之一；未启用时参数全零，开销可忽略）
                AudioFxManager.get(MusicService.this)
                        .attach(AudioFxManager.ROLE_MUSIC, audioSessionId);
            }
        });
        // 会话包装：通知/锁屏/系统媒体面板的播控命令经此转发，
        // 语义与旧 MediaSessionCompat 回调完全一一对应
        forwardingPlayer = new PlayerBridge(player);
        mediaSession = new MediaSession.Builder(this, forwardingPlayer)
                // 显式 ID：同一 MediaSessionService 内多会话 ID 必须唯一
                //（默认同为空串，视频会话曾因此 addSession 拋异常被吞）
                .setId("music")
                .setSessionActivity(buildContentIntent())
                .setBitmapLoader(new EmbeddedArtLoader())
                .setCallback(new MediaSession.Callback() {
                    @Override
                    public MediaSession.ConnectionResult onConnect(
                            MediaSession session, MediaSession.ControllerInfo controller) {
                        SessionCommands cmds = new SessionCommands.Builder()
                                .add(new SessionCommand(ACTION_CYCLE_PLAY_MODE, Bundle.EMPTY))
                                .add(new SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
                                .build();
                        return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                                .setAvailableSessionCommands(cmds)
                                .build();
                    }

                    @Override
                    public com.google.common.util.concurrent.ListenableFuture<SessionResult> onCustomCommand(
                            MediaSession session, MediaSession.ControllerInfo controller,
                            SessionCommand customCommand, Bundle extras) {
                        // HyperOS 控制中心媒体面板的自定义按钮（模式/红心）与
                        // 通知 actions 同路径；图标刷新已统一收进对应方法
                        String action = customCommand.customAction;
                        if (ACTION_CYCLE_PLAY_MODE.equals(action)) {
                            cyclePlayMode();
                        } else if (ACTION_TOGGLE_LIKE.equals(action)) {
                            toggleLikeCurrent();
                        }
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                                new SessionResult(SessionResult.RESULT_SUCCESS));
                    }
                })
                .build();
        createNotificationChannel();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        registerNoisyReceiver();
        // 「与其他应用同时播放」播放中切换即时生效（SP 监听，不依赖设置页存活）
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(mixAudioListener);
        // 自定义 action 的接收器：targetSdk 34+ 在 Android 14+ 上必须显式声明
        // RECEIVER_NOT_EXPORTED（仅本 App 可投递），否则注册时直接 SecurityException
        IntentFilter qf = new IntentFilter(ACTION_STATUSBAR_LRC_QUERY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(sbLrcQueryReceiver, qf, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(sbLrcQueryReceiver, qf);
        }
        // 媒体卡按钮授权补丁：自建一个仿 media3 媒体通知控制器的进程内连接。
        // 根因（1.11.1 字节码实证）：onUpdateNotification 已被本服务接管，
        // MediaNotificationManager 的进程内控制器永不连接；而 stub 的可用
        // session 命令只在“该连接建立时”才从 onConnect 的 ConnectionResult
        // 灌入，初值 DEFAULT_SESSION_COMMANDS 不含自定义 action ——
        // refreshMediaButtonPreferences 的按钮每次都被判不可用剔除，
        // 媒体卡 customActions 恒空。自建控制器 connectionHints 复刻
        // MediaNotificationManager 连接特征（同名 key，同包名，控制器版本
        // 由 media3 自动注入非 0），isMediaNotificationController 判定通过，
        // 授权即从此连接灌入 stub。
        // key 为 media3 内部保留值，升级 media3 版本时需复核。
        Bundle authHints = new Bundle();
        authHints.putBoolean("androidx.media3.session.MediaNotificationManager", true);
        mediaButtonAuthFuture = new MediaController.Builder(this, mediaSession.getToken())
                .setConnectionHints(authHints)
                .buildAsync();
        // 连接完成 = 授权已入 stub，重设一遍按钮并立即重发 PlaybackState
        mediaButtonAuthFuture.addListener(this::onMediaButtonAuthReady, mainHandler::post);
        refreshMediaButtonPreferences(); // 面板模式/红心按钮（会话层）初次就位
    }

    /** 授权载体连接完成的回调：setMediaButtonPreferences 路径会立即重发
     *  PlaybackState（lambda$9 主动 updateLegacySessionPlaybackState），
     *  customActions 不用等下一次播控事件即可见。失败重设同样无害 */
    private void onMediaButtonAuthReady() {
        try {
            refreshMediaButtonPreferences();
        } catch (Throwable t) {
            // Log.w("MusicService", "media button auth callback failed", t);
        }
    }

    /** 播完接续（原 onCompletion 同逻辑）：单曲重播/顺序末尾停/其他走 next */
    private void handlePlaybackEnded() {
        if (musicList.isEmpty()) {
            return;
        }
        if (playMode == MODE_ONE_LOOP) {
            // 显式归零：重播瞬间旧采样容易拿到末尾位置，歌词节拍先摘后挂 250ms
            player.seekTo(0);
            player.play();
            mainHandler.removeCallbacks(lrcRefresh);
            mainHandler.postDelayed(lrcRefresh, 250);
            mainHandler.postDelayed(new Runnable() {
                @Override
                    public void run() {
                        if (isUiPlaying()) {
                            pushCurrentLrc(true);
                        }
                    }
            }, 250);
            return;
        }
        if (playMode == MODE_SEQUENCE && isAtQueueEnd()) {
            // 顺序模式：末尾停住，按钮态要回到"播放"，进度定格
            updateNotification();
            notifyPlaybackChanged();
            // 自然停住：悬浮歌词隐藏
            sendSbLrcState(false, "");
            return;
        }
        next();
    }

    /** 播控命令转发层：拦截会话/通知按钮命令，路由到本服务既有方法。
     *  外部入口（play/pause/seek 等）直接调 wrapped player，不经此处，无递归 */
    private class PlayerBridge extends ForwardingPlayer {
        PlayerBridge(Player wrapped) {
            super(wrapped);
        }

        @Override
        public void play() {
            MusicService.this.resume();
        }

        @Override
        public void pause() {
            MusicService.this.pause();
        }

        @Override
        public void stop() {
            MusicService.this.stopPlayback();
        }

        @Override
        public void seekTo(long positionMs) {
            MusicService.this.seekTo((int) positionMs);
        }

        @Override
        public void seekToNext() {
            next();
        }

        @Override
        public void seekToPrevious() {
            previous();
        }

        @Override
        public void seekToNextMediaItem() {
            next();
        }

        @Override
        public void seekToPreviousMediaItem() {
            previous();
        }

        @Override
        public boolean isCommandAvailable(int command) {
            // 队列推进由本服务自治（一首一 set），通知/面板的上下个按钮
            // 始终可用（与旧 PlaybackState 恒定 advertise 同语义）
            if (command == COMMAND_SEEK_TO_NEXT || command == COMMAND_SEEK_TO_PREVIOUS) {
                return true;
            }
            return super.isCommandAvailable(command);
        }

        @Override
        public Commands getAvailableCommands() {
            return super.getAvailableCommands().buildUpon()
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .build();
        }
    }

    /** 内嵌封面加载器（会话侧 artwork 来源）：artworkUri=歌曲自身 uri，
     *  这里用 MediaMetadataRetriever 提内嵌图并降采样解码（目标 1024）；
     *  路径结果 LruCache 异步后不再进 IO；对非本地音频 uri 返回失败。
     *  播放中的曲目对象不被触碰——封面只在会话层异步就位 */
    private class EmbeddedArtLoader implements androidx.media3.common.util.BitmapLoader {
        // 按字节上限 16MB（LruCache 默认计条数：32 张 1024px 位图≈128MB 会耗尽堆）
        private static final int ART_CACHE_MAX_BYTES = 16 * 1024 * 1024;
        private final android.util.LruCache<String, Bitmap> artCache =
                new android.util.LruCache<String, Bitmap>(ART_CACHE_MAX_BYTES) {
                    @Override
                    protected int sizeOf(String key, Bitmap value) {
                        return value == null ? 1 : value.getByteCount();
                    }
                };

        @Override
        public com.google.common.util.concurrent.ListenableFuture<Bitmap> decodeBitmap(byte[] data) {
            return com.google.common.util.concurrent.Futures.immediateFuture(decodeScaled(data));
        }

        @Override
        public com.google.common.util.concurrent.ListenableFuture<Bitmap> loadBitmap(Uri uri) {
            Bitmap hit = artCache.get(uri.toString());
            if (hit != null) {
                return com.google.common.util.concurrent.Futures.immediateFuture(hit);
            }
            String scheme = uri.getScheme();
            if (!"content".equals(scheme) && !"file".equals(scheme)) {
                return com.google.common.util.concurrent.Futures.immediateFailedFuture(
                        new UnsupportedOperationException("not a local uri"));
            }
            final com.google.common.util.concurrent.SettableFuture<Bitmap> future =
                    com.google.common.util.concurrent.SettableFuture.create();
            coverExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    Bitmap bmp = null;
                    MediaMetadataRetriever mmr = null;
                    try {
                        mmr = new MediaMetadataRetriever();
                        mmr.setDataSource(MusicService.this, uri);
                        bmp = decodeScaled(mmr.getEmbeddedPicture());
                    } catch (Exception ignored) {
                        bmp = null;
                    } finally {
                        if (mmr != null) {
                            try {
                                mmr.release();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    if (bmp != null) {
                        // null（无内嵌图）不缓存：留待将来文件补上图后能重试
                        artCache.put(uri.toString(), bmp);
                    }
                    future.set(bmp);
                }
            });
            return future;
        }

        @Override
        public boolean supportsMimeType(String mimeType) {
            return mimeType != null && (mimeType.startsWith("image/")
                    || mimeType.startsWith("audio/"));
        }

        /** 内嵌图降采样解码（目标 1024，同服务内既有提取口径） */
        private Bitmap decodeScaled(byte[] data) {
            if (data == null) {
                return null;
            }
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                o.inSampleSize = CoverLoader.computeInSampleSize(
                        o.outWidth, o.outHeight, 1024);
                o.inJustDecodeBounds = false;
                return BitmapFactory.decodeByteArray(data, 0, data.length, o);
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** 面板/媒体卡的模式/红心按钮（会话层）。
     *  通路（media3 1.11.1 字节码实证）：HyperOS/Android 13+ 媒体卡从
     *  PlaybackStateCompat customActions 渲染；该通道唯一稳定数据源是
     *  setMediaButtonPreferences——stub 将 preferences 派生成 customLayout，
     *  再由 createPlaybackStateCompat 直转 CustomAction[action, name,
     *  iconResId]，派生对 commandCode==0 的自定义 action 按钮原样保留
     *  （不换成包装串，onCustomCommand 照常收到原 action）；且该 API
     *  末尾会立即重发 PlaybackState（点按后图标即时刷新）。
     *  教训：只走 setCustomLayout 不行——写入值会被 update 无条件用
     *  preferences 派生结果覆盖，preferences 空 → 派生空 → customActions
     *  永远为空。
     *  槽位铁律：必须 SLOT_OVERFLOW(6)。占 SLOT_BACK/FORWARD(2/3) 会
     *  mask 掉标准上一首/下一首（“只剩暂停”案）；BACK/FORWARD_SECONDARY(4/5)
     *  派生时被直接忽略（“按钮消失”案）。
     *  前置条件：onConnect 已 setAvailableSessionCommands 授权两个 action，
     *  否则 copyWithUnavailableButtonsDisabled 会把按钮禁用后剔除 */
    private void refreshMediaButtonPreferences() {
        if (mediaSession == null) {
            return;
        }
        CommandButton mode = new CommandButton.Builder()
                .setDisplayName(playModeLabel())
                .setSessionCommand(new SessionCommand(ACTION_CYCLE_PLAY_MODE, Bundle.EMPTY))
                .setCustomIconResId(modeIconRes())
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build();
        CommandButton like = new CommandButton.Builder()
                .setDisplayName("我喜欢")
                .setSessionCommand(new SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
                .setCustomIconResId(isCurrentLiked()
                        ? R.drawable.ic_wyy_fav_music : R.drawable.ic_wyy_like)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build();
        mediaSession.setMediaButtonPreferences(ImmutableList.of(mode, like));
    }

    /** 拔耳机/断蓝牙时立即暂停，避免音乐从扬声器外放 */
    private void registerNoisyReceiver() {
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())
                        && isUiPlaying()) {
                    // 缓冲中拔耳机也要停：意图为播，缓冲完就会外放
                    pause();
                }
            }
        };
        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        registerReceiver(noisyReceiver, f);
    }

    // ==================== 音频焦点 ====================

    /** 播放前请求焦点；拿不到就不出声（避免与他 App 双声齐鸣）
     *  「与其他应用同时播放」开启时跳过焦点协议：不请求（不打断别人），
     *  若此前物理持有焦点也顺手释放；hasFocus 仅作“允许出声”旗使用。
     *  suppress：API<26 分支只能用旧式 requestAudioFocus(listener,...)
     *  （AudioFocusRequest 为 26+ 专属），minSdk 24 必然通路，非可替代 */
    @SuppressWarnings("deprecation")
    private boolean requestFocus() {
        if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_MIX_AUDIO, false)) {
            freePhysicalFocus(); // 释放真实持有的焦点，还给他应用
            hasFocus = true;     // 逻辑旗：mix 模式下永远允许出声
            return true;
        }
        if (hasFocus) {
            return true;
        }
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        AudioManager.OnAudioFocusChangeListener listener = new AudioManager.OnAudioFocusChangeListener() {
            @Override
            public void onAudioFocusChange(int focusChange) {
                switch (focusChange) {
                    case AudioManager.AUDIOFOCUS_LOSS:
                        // 其他 App 长期占用：完全停播并释放焦点
                        pausedByFocusLoss = false;
                        hasFocus = false;
                        if (isUiPlaying()) {
                            pause();
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        // 来电等短暂丢失：暂停并标记，焦点回来续播
                        if (isUiPlaying()) {
                            pausedByFocusLoss = true;
                            pause();
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        // 导航播报等可降音：压低音量，事后恢复
                        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_LOWER, 0);
                        break;
                    case AudioManager.AUDIOFOCUS_GAIN:
                        if (pausedByFocusLoss) {
                            pausedByFocusLoss = false;
                            resume();
                        } else {
                            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                    AudioManager.ADJUST_RAISE, 0);
                        }
                        break;
                    default:
                        break;
                }
            }
        };
        int res;
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setOnAudioFocusChangeListener(listener)
                    .build();
            res = audioManager.requestAudioFocus(focusRequest);
        } else {
            res = audioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
        hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasFocus;
    }

    /** 仅物理释放焦点（不动 hasFocus 逻辑旗）：mix 模式开启/切换时还回焦点用。
     *  suppress：同 requestFocus，API<26 无 AudioFocusRequest 可用 */
    @SuppressWarnings("deprecation")
    private void freePhysicalFocus() {
        if (audioManager == null || !hasFocus) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else if (Build.VERSION.SDK_INT < 26) {
            audioManager.abandonAudioFocus(null);
        }
    }

    /** 停止播放/服务销毁时释放焦点。
     *  suppress：同 requestFocus，API<26 分支的 abandonAudioFocus 是唯一通路 */
    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (audioManager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(null);
        }
        hasFocus = false;
        pausedByFocusLoss = false;
    }

    /** 子类接管通知（官方协议：override 本方法且不调 super，框架检测到
     *  defaultMethodCalled=false 后所有异步通知路径不再触碰）——通知完全
     *  自管：复刻旧版行为（出声即挂前台、暂停保留通知、点关闭才撤）。
     *  框架自管的问题：刷新入口 onUpdateNotification(session,boolean) 为
     *  空操作；其异步 startForeground 在 App 退后台后触发
     *  ForegroundServiceStartNotAllowedException 时直接齐报静默丢弃（首播
     *  缓冲间点 Home 的间歇性丢通知根源） */
    @Override
    public void onUpdateNotification(MediaSession session) {
        // 空实现：接管声明，不做任何事
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // media3 框架自己的控制 intent（媒体按钮路由）交回框架处理
        if (intent != null && intent.getAction() != null
                && intent.getAction().startsWith("androidx.media3.session")) {
            return super.onStartCommand(intent, flags, startId);
        }
        // 其余为页面/通知 PendingIntent 发回的自定义动作（原路径不变）
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            // 冷启动自愈：从桌面小部件/通知直发的播控动作（服务可能刚被拉起、
            // 页面从未绑定过 ensureMusicLoaded）先装载曲库+恢复上次曲目（幂等，
            // 页面常驻期零开销）——否则列表空/无选中，playPause 只弹"请选择
            // 想要播放的音乐"——"App 未运行点小部件播放键没反应"的根源
            if (ACTION_PLAY_PAUSE.equals(action) || ACTION_NEXT.equals(action)
                    || ACTION_PREVIOUS.equals(action) || ACTION_WIDGET_SYNC.equals(action)
                    || ACTION_CYCLE_PLAY_MODE.equals(action)
                    || ACTION_TOGGLE_LIKE.equals(action)) {
                ensureMusicLoaded();
            }
            if (ACTION_PLAY_PAUSE.equals(action)) {
                playPause();
            } else if (ACTION_NEXT.equals(action)) {
                next();
            } else if (ACTION_PREVIOUS.equals(action)) {
                previous();
            } else if (ACTION_STOP.equals(action)) {
                stopPlayback();
            } else if (ACTION_CYCLE_PLAY_MODE.equals(action)) {
                // 通知栏播放方式按钮：切换模式（通知与媒体面板图标刷新
                // 已统一收进 cyclePlayMode）
                cyclePlayMode();
            } else if (ACTION_TOGGLE_LIKE.equals(action)) {
                // 通知栏“我喜欢”：加/移出默认歌单（通知与媒体面板红心刷新、
                // 页面状态同步均已统一收进 toggleLikeCurrent）
                toggleLikeCurrent();
            } else if (ACTION_VIDEO_PAUSE.equals(action)) {
                // 视频页起播请求：仅当音乐正在播时切换为暂停（播放中的 playPause
                    // 即暂停；未播时不动作，确保不会把暂停中的音乐误启动）
                if (isUiPlaying()) {
                    playPause();
                }
            } else if (ACTION_VIDEO_RELEASE.equals(action)) {
                // 冷启动恢复失败退出（点在残留通知上）：收尾视频会话，
                // 摘前台位撤 101；被让位过的音乐通知同步归还
                closeVideoSession();
            } else if (ACTION_WIDGET_SYNC.equals(action)) {
                // 桌面小部件添加/重渲染：全量推当前状态（无歌时即空态，
                // 小部件首推由本分支兜底，widget 侧不再自行渲染状态）
                MusicWidgetProvider.pushFrom(this);
            } else if (ACTION_RESCAN.equals(action)) {
                int minSec = intent.getIntExtra(EXTRA_MIN_DURATION_SEC, -1);
                if (minSec >= 0) {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit().putInt(KEY_MIN_DURATION_SEC, minSec).apply();
                }
                rescan();
            }
        }
        // START_STICKY：进程/服务被系统回收（挂后台省电杀）后自动重启；
        // 重启后 intent 为 null，上方分发判空安全，不会自动续播（前台点播再恢复）。
        // 旧 START_NOT_STICKY 被杀即彻底死亡，只能靠页面重进重建（服务掉的根源之一）
        return START_STICKY;
    }

    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    /** 双分发：media3 控制器与 legacy MediaBrowserCompat（含
     *  android.media.browse.MediaBrowserService——旧车机/Wear/系统浏览，
     *  误交 LocalBinder 会让调用方 cast 崩溃）绑定走框架，
     *  页面绑定（无 action）走 LocalBinder */
    @Override
    public IBinder onBind(Intent intent) {
        if (intent != null && intent.getAction() != null
                && (intent.getAction().startsWith("androidx.media3.session")
                || "android.media.browse.MediaBrowserService".equals(intent.getAction()))) {
            return super.onBind(intent);
        }
        return binder;
    }

    // ==================== 数据加载 ====================

    public List<LocalMusicBean> getMusicList() {
        return musicList;
    }

    /** 曲库版本（见 musicListVersion 字段注释）：页面回前台/重连时比对，
     *  版本变了说明曲库重建过，列表要跟着重建（此时往往收不到 onListLoaded） */
    public int getMusicListVersion() {
        return musicListVersion;
    }

    /**
     * 批量匹配标签写盘后，把新标签同步进内存列表并刷新界面。
     *
     * 为什么必须做这一步：列表的歌名/歌手/专辑直接取自 MediaStore 的
     * TITLE/ARTIST/ALBUM 列（见本类读取 MediaStore 处），而 Android 10+ 下
     * MediaStore 不会因为音频文件被改写就从 ID3 重新提取这些列（实测触发
     * 媒体重扫后 artist 仍是 NULL）。所以文件里标签已经写对了，界面却还显示
     * 旧值——只能由写入方把结果回填给列表。
     *
     * 按曲目稳定键（uri 优先，退回 path）匹配，与重扫定位同一口径。
     */
    public void applyMatchedTags(String key, String title, String artist, String album) {
        if (key == null || key.isEmpty() || musicList == null) {
            Log.d("BatchTag", "applyMatchedTags: 参数无效 key=" + key);
            return;
        }
        LocalMusicBean hit = null;
        for (LocalMusicBean b : musicList) {
            if (b != null && key.equals(b.getStableKey())) {
                Log.d("BatchTag", "applyMatchedTags 命中: key=" + key
                        + " | " + b.getSong() + "/" + b.getSinger()
                        + " -> " + title + "/" + artist);
                if (title != null && !title.isEmpty()) {
                    b.setSong(title);
                }
                if (artist != null && !artist.isEmpty()) {
                    b.setSinger(artist);
                }
                if (album != null && !album.isEmpty()) {
                    b.setAlbum(album);
                }
                hit = b;
                break;
            }
        }
        if (hit == null) {
            return;
        }
        // 播放队列持有的是同一批对象，但可能有独立副本列表：一并同步，
        // 否则通知栏/播放页显示的仍是旧标签
        if (playQueue != null) {
            for (LocalMusicBean b : playQueue) {
                if (b != null && key.equals(b.getStableKey())) {
                    b.setSong(hit.getSong());
                    b.setSinger(hit.getSinger());
                    b.setAlbum(hit.getAlbum());
                }
            }
        }
        // 列表源已变，通知界面重建（MainActivity.onListLoaded → adapter.onDataSetChanged）
        notifyListLoaded();
        updateNotification();
    }

    /** 首次绑定后由 Activity 调用，重复调用幂等；冷启动自动恢复上次播放的曲目（第一次打开播第一首） */
    public void ensureMusicLoaded() {
        if (listLoaded) {
            return;
        }
        listLoaded = true;
        loadLocalMusicData();
        restorePlayMode();
        restoreQueueOrder(); // 恢复上次定制的播放队列顺序
        notifyListLoaded();
        restoreLastTrack();
        // 启动即同步：会话层模式/红心按钮与（已挂的）通知随恢复的状态刷新。
        // 会话初建在 onCreate，那时 restorePlayMode/restoreLastTrack 都还没跑
        //（绑定后本方法才执行），按钮用的是默认值（顺序/空红心）；不补这刷，
        // 开机后媒体面板就一直停在“顺序播放”，直到用户手动切一次模式才被迫
        // 对上——“播放模式刚开始不同步”的根源。更新 inForeground 门槛内自守
        refreshMediaButtonPreferences();
        updateNotification();
    }

    /** 授权完成后重扫（MainActivity 存储权限回调专用）：首次安装时
     *  ensureMusicLoaded 在授权弹框期间就已执行（无权限仅扫出空列表且
     *  listLoaded 已置位），授权完成后由本方法补扫一次；当前无选中
     *  曲目时自动选回上次播放曲（无记录则第一首），仅装载不自动出声 */
    public void rescanAfterPermissionGranted() {
        rescan();
        // 无选中才补选：重扫前已有选中/播放中的曲（重授权场景）保持原状；
        // restoreLastTrack 内部同款守卫（currentPlayPosition != -1 即返回）
        restoreLastTrack();
        // 会话层模式/红心按钮随新列表刷新（此前按钮在空列表期建立）
        refreshMediaButtonPreferences();
        updateNotification();
    }

    /** 扫描完成后自动恢复：选中上次播放的曲目（按路径找回，索引会因增删漂移），无记录则选第一首；不自动出声 */
    private void restoreLastTrack() {
        if (musicList.isEmpty() || currentPlayPosition != -1) {
            return;
        }
        int restore = 0; // 无记录/记录失效时默认第一首
        String lastKey = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_LAST_TRACK_PATH, null);
        if (lastKey != null) {
            for (int i = 0; i < musicList.size(); i++) {
                LocalMusicBean b = musicList.get(i);
                // 新记录是 uri（stableKey）；旧记录是纯路径：两种都兼容匹配
                if (lastKey.equals(b.getStableKey()) || lastKey.equals(b.getPath())) {
                    restore = i;
                    break;
                }
            }
        }
        selectWithoutPlay(restore);
    }

    /** 仅装载不播放（冷启动恢复上次曲目，等用户点播放再出声，不挂通知） */
    private void selectWithoutPlay(int position) {
        if (position < 0 || position >= musicList.size()) {
            return;
        }
        LocalMusicBean musicBean = musicList.get(position);
        try {
            player.stop();
            setMediaItem(musicBean);
            // 预装载标记置位：装载期失败按“选中项不可用”静默处理
            //（见 onPlayerError），不进跳歌链
            preloadingItem = true;
            player.prepare(); // 预装载并停在 0ms，不 play
        } catch (Exception e) {
            preloadingItem = false;
            e.printStackTrace();
            return;
        }
        locateInQueue(musicBean); // 队列同步定位（与播放路径同语义）
        pausePositionInSong = 0;
        saveLastTrack(musicBean);
        extractCoverAsync(musicBean);
        // 状态栏歌词：恢复的曲目同样预载歌词时间轴，否则恢复后首次点播放整首无悬浮词
        loadLrcAsync(musicBean);
        notifyTrackChanged();
        notifyPlaybackChanged();
    }

    /** 统一数据源入口（ExoPlayer 版）：uri 优先，无 uri 退回文件路径；
     *  元数据（标题/歌手/专辑/时长）随 MediaItem 进会话（锁屏/面板显示），
     *  封面走 artworkUri→EmbeddedArtLoader（异步、缓存、不动播放中条目） */
    private void setMediaItem(LocalMusicBean bean) {
        String key = bean.getStableKey();
        Uri uri = bean.getUri() != null
                ? Uri.parse(bean.getUri())
                : Uri.fromFile(new java.io.File(bean.getPath()));
        MediaMetadata md = new MediaMetadata.Builder()
                .setTitle(bean.getSong())
                .setArtist(bean.getSinger())
                .setAlbumTitle(bean.getAlbum())
                .setDurationMs(parseDurationToMillis(bean.getDuration()))
                .setArtworkUri(uri)
                .build();
        player.setMediaItem(new MediaItem.Builder()
                .setMediaId(key == null ? bean.getPath() : key)
                .setUri(uri)
                .setMediaMetadata(md)
                .build());
    }

    private void saveLastTrack(LocalMusicBean bean) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putString(KEY_LAST_TRACK_PATH, bean.getStableKey()).apply();
    }

    private void loadLocalMusicData() {
        // 版本自增放在 finally：扫出空库（cursor==null 提前 return）也算曲库
        // 重建过——否则"清库后重扫出 0 首"的页面会一直显示旧列表
        try {
            readMusicListFromMediaStore();
        } finally {
            musicListVersion++;
        }
    }

    /** 实际读取实现（loadLocalMusicData 负责包一层版本自增，勿直接调用） */
    private void readMusicListFromMediaStore() {
        // 加载本地存储中的音乐 mp3 文件到集合中（按设置的最短时长过滤）
        int minMs = getMinDurationSec() * 1000;
        ContentResolver resolver = getContentResolver();
        Uri storeUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        Cursor cursor = resolver.query(storeUri, null,
                MediaStore.Audio.Media.DURATION + " >= ?",
                new String[]{String.valueOf(minMs)}, null);
        if (cursor == null) {
            return;
        }
        // 文件夹过滤（StringSet 只读引用不可变，循环外取一次）
        Set<String> excludedDirs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getStringSet(KEY_EXCLUDED_DIRS, null);
        // 第一遍：聚合所有含音乐（过时长线）的直接目录集合——勾选状态按
        // “目录链上从深到浅第一个列表目录”判定，需要全集在手
        Set<String> mediaDirs = new java.util.HashSet<>();
        Cursor dirCursor = resolver.query(storeUri,
                new String[]{MediaStore.Audio.Media.DATA},
                MediaStore.Audio.Media.DURATION + " >= ?",
                new String[]{String.valueOf(minMs)}, null);
        if (dirCursor != null) {
            while (dirCursor.moveToNext()) {
                String p = dirCursor.getString(0);
                if (p == null) {
                    continue;
                }
                int slash = p.lastIndexOf('/');
                if (slash > 0) {
                    mediaDirs.add(p.substring(0, slash));
                }
            }
            dirCursor.close();
        }
        int id = 0;
        while (cursor.moveToNext()) {
            String path = cursor.getString(cursor.getColumnIndex(MediaStore.Audio.Media.DATA));
            // 先过滤再计序号：被隐藏目录（含子目录）的音频跳过且不占行号
            if (!isDirVisible(excludedDirs, mediaDirs, path)) {
                continue;
            }
            String song = cursor.getString(cursor.getColumnIndex(MediaStore.Audio.Media.TITLE));
            String singer = cursor.getString(cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST));
            String album = cursor.getString(cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM));
            id++;
            String sid = String.valueOf(id);
            long mediaId = cursor.getLong(cursor.getColumnIndex(MediaStore.Audio.Media._ID));
            // 稳定播放凭据：content://，DATA 列废弃后的可靠引用
            String contentUri = android.net.Uri.withAppendedPath(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, String.valueOf(mediaId)).toString();
            long duration = cursor.getLong(cursor.getColumnIndex(MediaStore.Audio.Media.DURATION));
            SimpleDateFormat sdf = new SimpleDateFormat("mm:ss");
            String time = sdf.format(new Date(duration));
            LocalMusicBean bean = new LocalMusicBean(sid, song, singer, album, time, path, contentUri);
            long size = 0;
            try {
                size = cursor.getLong(cursor.getColumnIndex(MediaStore.Audio.Media.SIZE));
            } catch (Exception ignored) {
            }
            bean.setQuality(computeQuality(path, size, duration));
            try {
                // 添加时间（秒）：列表按时间排序用
                bean.setDateAddedSec(cursor.getLong(
                        cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)));
            } catch (Exception ignored) {
            }
            musicList.add(bean);
        }
        cursor.close();
    }

    /** 歌曲是否显示（白名单语义，勾选子目录可覆盖父目录的排除）：
     *  从歌曲的直接目录沿父链向上，命中“用户可操作的目录”（当前含音乐目录 ∪ 排除集）
     *  中的第一个即定生死——在排除集=隐藏，不在=显示（=被勾选）。
     *  例：勾选 Download/netease/...，未勾选 Download → 歌曲链上先命中
     *  Download/netease/...（勾选）→ 显示；反之勾 Download 未勾子目录 → 命中
     *  子目录（排除）→ 隐藏。修复“父目录连坐勾选的子目录”。 */
    private static boolean isDirVisible(Set<String> excludedDirs, Set<String> mediaDirs, String path) {
        if (path == null || path.isEmpty()) {
            return true;
        }
        int slash = path.lastIndexOf('/');
        String dir = slash > 0 ? path.substring(0, slash) : null;
        int guard = 0;
        while (dir != null && guard++ < 32) { // 链最长 32 级防御
            if (excludedDirs != null && excludedDirs.contains(dir)) {
                return false; // 链上第一个用户操作过的目录被勾掉 → 隐藏
            }
            if (mediaDirs.contains(dir)) {
                return true; // 列表目录且被勾选（不在排除集）→ 显示
            }
            int up = dir.lastIndexOf('/');
            if (up <= 0) {
                break;
            }
            dir = dir.substring(0, up);
        }
        return true; // 链上无任何用户操作过的目录 → 未被过滤，默认显示
    }

    /** 音质推算：无损扩展名直接判无损（再解析文件头分 Hi-Res / SQ）；否则按 平均码率=大小*8/时长(kbps) 分档 */
    static String computeQuality(String path, long sizeBytes, long durationMs) {
        String p = path == null ? "" : path.toLowerCase();
        // DSD 流（dsf/dff）规格必超 CD，直接判 Hi-Res
        boolean dsdExt = p.endsWith(".dsf") || p.endsWith(".dff");
        if (dsdExt) {
            return "Hi-Res";
        }
        boolean losslessExt = p.endsWith(".flac") || p.endsWith(".wav") || p.endsWith(".ape")
                || p.endsWith(".alac") || p.endsWith(".aiff");
        long kbps = 0;
        if (durationMs > 0 && sizeBytes > 0) {
            // kbps = bytes*8 bits / duration_ms = bits per ms = kbits per s
            kbps = sizeBytes * 8 / durationMs;
        }
        if (losslessExt || kbps >= 900) {
            // 无损：解析文件头拿真实位深/采样率，24bit 或 ≥88.2kHz 判 Hi-Res，失败按超高码率兜底
            if (isHiRes(path, kbps)) {
                return "Hi-Res";
            }
            return "无损";
        }
        if (durationMs <= 0 || sizeBytes <= 0) {
            return "";
        }
        if (kbps >= 300) {
            return "320K";
        }
        if (kbps >= 170) {
            return "192K";
        }
        return "128K";
    }

    /**
     * Hi-Res 判定：优先解析文件头拿真实规格（FLAC STREAMINFO / WAV fmt 块），
     * 解析失败或非开头可解析的无损（ape/alac/aiff）按码率 ≥2000kbps 兜底。
     */
    static boolean isHiRes(String path, long kbps) {
        try {
            RandomAccessFile raf = new RandomAccessFile(path, "r");
            try {
                byte[] head = new byte[64];
                int n = raf.read(head);
                if (n >= 64) {
                    String p = path == null ? "" : path.toLowerCase();
                    // FLAC：fLaC 头，首元数据块 STREAMINFO（偏移8起）
                    if (head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
                        // 采样率：STREAMINFO[10..13] = 文件偏移 18..21 的 bit80-107 区段
                        int sampleRate = ((head[18] & 0xFF) << 12) | ((head[19] & 0xFF) << 4)
                                | ((head[20] & 0xF0) >>> 4);
                        // 位深：低5位在 bit103-107（[20]最低位拼[21]高4位），存储值为位深-1
                        int bps = (((head[20] & 0x01) << 4) | ((head[21] & 0xF0) >>> 4)) + 1;
                        return bps >= 24 || sampleRate >= 88200;
                    }
                    // WAV：RIFF+WAVE，遍历 RIFF 块链找 fmt 块
                    if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                            && head[8] == 'W' && head[9] == 'A' && head[10] == 'V' && head[11] == 'E') {
                        int[] spec = readWavFmt(raf);
                        if (spec != null) {
                            return spec[1] >= 24 || spec[0] >= 88200;
                        }
                    }
                }
            } finally {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        // 头解析不可用（ape/alac/aiff 或解析失败）：高码率兜底（CD 无损约 1000，Hi-Res 常在 2000 以上）
        return kbps >= 2000;
    }

    /** WAV fmt 块解析：返回 {采样率, 位深}，找不到返回 null（块链遍历，最多看前4KB） */
    private static int[] readWavFmt(RandomAccessFile raf) throws IOException {
        raf.seek(12);
        byte[] blk = new byte[8];
        int limit = 4096;
        while (limit > 0) {
            if (raf.read(blk) != 8) {
                return null;
            }
            long size = (blk[4] & 0xFFL) | ((blk[5] & 0xFFL) << 8) | ((blk[6] & 0xFFL) << 16) | ((blk[7] & 0xFFL) << 24);
            if (blk[0] == 'f' && blk[1] == 'm' && blk[2] == 't' && blk[3] == ' ') {
                byte[] d = new byte[16];
                if (raf.read(d) != 16) {
                    return null;
                }
                // 小端：采样率在 bit4 起4字节，位深在 bit14 起2字节
                int sampleRate = (int) ((d[4] & 0xFFL) | ((d[5] & 0xFFL) << 8)
                        | ((d[6] & 0xFFL) << 16) | ((d[7] & 0xFFL) << 24));
                int bps = (d[14] & 0xFF) | ((d[15] & 0xFF) << 8);
                return new int[]{sampleRate, bps};
            }
            raf.seek(raf.getFilePointer() + size + (size % 2)); // 块对齐补齐到偶数
            limit -= 8 + size;
        }
        return null;
    }

    /** 当前过滤时长（秒），从设置读取 */
    public int getMinDurationSec() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getInt(KEY_MIN_DURATION_SEC, DEFAULT_MIN_DURATION_SEC);
    }

    /** 按 stableKey 找媒体库曲目（歌单匹配用）：找不到返回 null（文件不存在/被过滤） */
    public LocalMusicBean findBeanByStableKey(String key) {
        if (key == null) {
            return null;
        }
        for (LocalMusicBean b : musicList) {
            if (key.equals(b.getStableKey())) {
                return b;
            }
        }
        return null;
    }

    /** 按元数据兜底找媒体库曲目（歌单导入匹配用）：stableKey 跨设备对不上时
     *  的退路——歌名+歌手比对（trim+忽略大小写）；多名候选（同名翻唱/多音质
     *  版本）依次优先 专辑一致 / 时长一致 的那个，都不一致取首个；
     *  找不到返回 null。仅匹配不回写：兜底是只读的，防止错误匹配覆盖
     *  条目原 stableKey（真文件回来时还能精确重链） */
    public LocalMusicBean findBeanByMeta(String song, String singer,
                                         String album, String duration) {
        if (song == null || song.trim().isEmpty() || singer == null) {
            return null;
        }
        String s = song.trim().toLowerCase();
        String a = singer.trim().toLowerCase();
        LocalMusicBean first = null;
        LocalMusicBean best = null;   // 专辑+时长双命中（直接收工）
        LocalMusicBean albumHit = null;
        LocalMusicBean durHit = null;
        for (LocalMusicBean b : musicList) {
            if (b.getSong() == null || b.getSinger() == null) {
                continue;
            }
            if (!s.equals(b.getSong().trim().toLowerCase())
                    || !a.equals(b.getSinger().trim().toLowerCase())) {
                continue;
            }
            boolean albumEq = album != null && !album.isEmpty()
                    && album.equals(b.getAlbum());
            boolean durEq = duration != null && !duration.isEmpty()
                    && duration.equals(b.getDuration());
            if (first == null) {
                first = b;
            }
            if (best == null && albumEq && durEq) {
                best = b;
            }
            if (albumHit == null && albumEq) {
                albumHit = b;
            }
            if (durHit == null && durEq) {
                durHit = b;
            }
            if (best != null) {
                break;
            }
        }
        if (best != null) {
            return best;
        }
        if (albumHit != null) {
            return albumHit;
        }
        if (durHit != null) {
            return durHit;
        }
        return first;
    }

    /** 重新扫描：清空后按新过滤值重建列表，正在播放的曲目按稳定凭据找回位置不中断 */
    public void rescan() {
        String currentKey = null;
        LocalMusicBean current = getCurrentTrack();
        if (current != null) {
            currentKey = current.getStableKey();
        }
        musicList.clear();
        loadLocalMusicData();
        int newPos = -1;
        if (currentKey != null) {
            for (int i = 0; i < musicList.size(); i++) {
                if (currentKey.equals(musicList.get(i).getStableKey())) {
                    newPos = i;
                    break;
                }
            }
        }
        currentPlayPosition = newPos;
        shuffleHistory = null; // 列表变动后随机历史作废
        if (playQueue != null) {
            relinkQueueAfterRescan();
        }
        if (newPos == -1 && isUiPlaying()) {
            // 正在播放的曲目不在新列表中，停止播放
            player.pause();
            pausePositionInSong = 0;
            updateNotification();
            notifyPlaybackChanged();
        }
        notifyListLoaded();
        notifyTrackChanged();
    }

    /** 重扫后队列重链：按 stableKey 把旧队列元素映射到新 musicList 的 bean
     *  （旧引用已失效），被过滤掉的剔除、当前曲重定位；新扫描出的曲目不再
     *  自动补尾——队列=用户定制的那批歌（与重启恢复同口径，不掺库），
     *  未入队的新歌点播时 locateInQueue 自然入队。
     *  队列定制序保留（重链后落盘同步持久化记录） */
    private void relinkQueueAfterRescan() {
        List<LocalMusicBean> oldQueue = playQueue;
        playQueue = new ArrayList<>();
        java.util.Map<String, LocalMusicBean> byKey = new java.util.HashMap<>();
        for (LocalMusicBean b : musicList) {
            byKey.put(b.getStableKey(), b);
        }
        for (LocalMusicBean old : oldQueue) {
            LocalMusicBean fresh = byKey.remove(old.getStableKey());
            if (fresh != null) {
                playQueue.add(fresh); // 保序保留
            }
        }
        if (playQueue.isEmpty()) {
            // 重链结果为空（旧队列本就空——无权限首启期被洗空的残留外观）。
            // 重置 null 交还 ensureQueue 以全库重建，且不落盘：空数组一旦
            // 落盘，之后每次冷启都恢复出空队列，“下一首”在顺序模式永久
            // 停在重播当前曲（实测“下一首不作用”的第二环节）
            playQueue = null;
            queueIndex = -1;
            return;
        }
        LocalMusicBean cur = currentTrackOrNull();
        queueIndex = cur == null ? -1 : playQueue.indexOf(cur);
        saveQueueOrder(); // 重链结果即最新定制状态，落盘
    }

    /** 「下一首播放」：libPosition 曲目移入播放队列当前位置之后（不改变首页列表顺序）。
     *  返回 false：正在播放该曲目（插队无意义）或列表无效。
     *  队列变动即落盘，重启后按记录恢复定制的顺序 */
    public boolean playNextAt(int libPosition) {
        if (libPosition < 0 || libPosition >= musicList.size()) {
            return false;
        }
        LocalMusicBean bean = musicList.get(libPosition);
        LocalMusicBean cur = currentTrackOrNull();
        if (bean == cur) {
            return false; // 正在播放这首
        }
        ensureQueue();
        playQueue.remove(bean); // remove(Object) 引用比较定位，cur 的队列位置不受影响
        int at = cur == null ? 0 : playQueue.indexOf(cur) + 1;
        playQueue.add(at, bean);
        queueIndex = cur == null ? 0 : playQueue.indexOf(cur);
        shuffleHistory = null; // 队列重排，随机历史作废
        saveQueueOrder(); // 持久化
        return true; // 播放曲目与首页列表都没变：不发 notify，UI 无需刷新
    }

    /** 「添加至播放列表」：libPosition 曲目移到播放队列末尾（排到最后播，首页顺序不变）。
     *  返回 false：已在队列末尾或列表无效 */
    public boolean moveToQueueEnd(int libPosition) {
        if (libPosition < 0 || libPosition >= musicList.size()) {
            return false;
        }
        LocalMusicBean bean = musicList.get(libPosition);
        ensureQueue();
        if (playQueue.get(playQueue.size() - 1) == bean) {
            return false; // 已在末尾
        }
        playQueue.remove(bean);
        playQueue.add(bean);
        LocalMusicBean cur = currentTrackOrNull();
        queueIndex = cur == null ? -1 : playQueue.indexOf(cur);
        shuffleHistory = null;
        saveQueueOrder(); // 持久化
        return true;
    }

    /** 当前播放曲目引用（未选中为 null） */
    private LocalMusicBean currentTrackOrNull() {
        return currentPlayPosition >= 0 && currentPlayPosition < musicList.size()
                ? musicList.get(currentPlayPosition) : null;
    }

    /** 播放列表（播放队列）给 UI 的访问口：确保队列已初始化，返回队列引用（仅主线程使用） */
    public List<LocalMusicBean> getPlayQueue() {
        ensureQueue();
        return playQueue;
    }

    /** 当前曲目在队列中的索引（-1 未选中），播放列表面板红字/滚动定位用 */
    public int getQueueIndex() {
        return queueIndex;
    }

    /** 点播播放队列中指定位置的曲目（播放列表面板点行入口，队列序与首页序解耦后专用） */
    public void playQueueAt(int queuePos) {
        ensureQueue();
        if (queuePos < 0 || queuePos >= playQueue.size()) {
            return;
        }
        playBean(playQueue.get(queuePos));
    }

    /**
     * 调整队列顺序：把 from 位置的曲目移到 to 位置（播放列表面板拖动排序用）。
     *
     * 只动队列、不动曲库（musicList 永远媒体库序），随后重算 queueIndex
     * 并落盘——顺序按 stableKey 序列持久化，所以拖动结果能跨重启保留。
     * 正在播放的曲目引用不变（只是队列位置变了），播放不会中断。
     */
    public boolean moveQueueItem(int from, int to) {
        ensureQueue();
        if (from == to || from < 0 || to < 0
                || from >= playQueue.size() || to >= playQueue.size()) {
            return false;
        }
        LocalMusicBean bean = playQueue.remove(from);
        playQueue.add(to, bean);
        // 当前曲在队列中的位置随之改变，重算（红字高亮依赖它）
        LocalMusicBean cur = currentTrackOrNull();
        queueIndex = cur == null ? -1 : playQueue.indexOf(cur);
        shuffleHistory = null; // 手动定序后随机历史作废
        saveQueueOrder();
        return true;
    }

    /**
     * 清空播放队列（播放列表面板标题栏「清空」）。语义与「移除最后一首」
     * 保持一致：停播但不销毁服务，退回库序直通状态。
     *
     * 为什么不保留当前曲：空队列 + 顺序模式会变成"下一首永远重播当前曲"
     * 的死队列（见 restoreQueueOrder 注释），所以清空即停播，避免留下
     * 一个按了没反应的状态。
     *
     * 返回 false：队列本来就是空的
     */
    public boolean clearQueue() {
        ensureQueue();
        if (playQueue.isEmpty()) {
            return false;
        }
        playQueue.clear();
        shuffleHistory = null;
        saveQueueOrder();
        if (isUiPlaying()) {
            pause();
        }
        pausePositionInSong = 0;
        abandonFocus();
        currentPlayPosition = -1;
        queueIndex = -1;
        updateNotification();
        notifyPlaybackChanged();
        notifyTrackChanged();
        sendSbLrcState(false, "");
        return true;
    }

    /** 从播放队列移除曲目（播放列表 × 按钮）。首页列表不受影响。
     *  移除正在播放的曲：接播队列原位置下一首；队列只剩它时轻量停播（不销毁服务）。
     *  返回 false：不在队列中 */
    public boolean removeFromQueue(LocalMusicBean bean) {
        if (bean == null) {
            return false;
        }
        ensureQueue();
        int idx = playQueue.indexOf(bean);
        if (idx < 0) {
            return false;
        }
        playQueue.remove(idx);
        if (shuffleHistory != null) {
            shuffleHistory.remove(bean); // 轮次统计不含已移除曲
        }
        saveQueueOrder(); // 移除即最新队列状态，落盘（清空到零则记 []）；后续接播/停播不再改队列
        if (bean == currentTrackOrNull()) {
            if (playQueue.isEmpty()) {
                // 队列清空：停播但不销毁服务（面板仍在交互，防 binder 失效崩溃）
                if (isUiPlaying()) {
                    pause();
                }
                pausePositionInSong = 0;
                abandonFocus();
                currentPlayPosition = -1;
                queueIndex = -1;
                updateNotification();
                notifyPlaybackChanged();
                notifyTrackChanged();
                sendSbLrcState(false, "");
                return true;
            }
            // 接播原位置那首（原下一首；移除的是队尾则 clamp 到新队尾）
            playBean(playQueue.get(Math.min(idx, playQueue.size() - 1)));
            return true;
        }
        LocalMusicBean cur = currentTrackOrNull();
        queueIndex = cur == null ? -1 : playQueue.indexOf(cur);
        return true;
    }

    // ==================== 播放控制 ====================

    /** 队列持久化：把当前队列的 stableKey 序列写 SP（JSON 数组）。
     *  调用点：队列每次变动（重排/移除/入队/重链）后 */
    private void saveQueueOrder() {
        if (playQueue == null) {
            return; // 未定制不落盘（保留空/旧记录之外的状态）
        }
        org.json.JSONArray arr = new org.json.JSONArray();
        for (LocalMusicBean b : playQueue) {
            arr.put(b.getStableKey());
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_QUEUE_ORDER, arr.toString()).apply();
    }

    /** 队列持久化：musicList 初载完成后调用——按记录的 key 序列精确重建队列。
     *  无记录=从未定制，不建队列（保持 null 直通，行为与旧版一致）；
     *  空数组记录=上次主动清空队列，恢复为空；
     *  有记录=队列重建为上次退出时那批歌原样（按记录序，key 失效=文件已删/
     *  被过滤，跳过即队列里少这首）——不再把曲库未入队的歌补到队尾
     *  （旧版歌单队列重启后变成「歌单+全库尾巴」，用户观感即“重启后
     *  回到默认曲库列表”）。当前播放曲目重定位（无播放中则 -1，
     *  restoreLastTrack 随后接管） */
    private void restoreQueueOrder() {
        String json = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_QUEUE_ORDER, null);
        // 空库不恢复（无权限首启/授权弹框期间）：此时 byKey 全空，任何非空
        // json 都会匹配出空列表队列（playQueue=[]！）——它不是 null，后续
        // rescan 会走重链、重链后落盘空数组，把保存的定制队列覆盖成空，
        // 再往后队列里只剩点播追加的一首，“下一首”在顺序模式永久停在
        // 重播当前曲（实测“下一首不作用”的根因）。保持 null，等库就绪
        if (json == null || json.isEmpty() || musicList.isEmpty()) {
            return;
        }
        try {
            org.json.JSONArray arr = new org.json.JSONArray(json);
            if (arr.length() == 0 || newOrderWouldBeEmpty(arr)) {
                // 空数组（上次清空到零）或 key 全部匹配失败（库大幅变更）：
                // 都不再恢复空队列——空队列 + 顺序模式 = 下一首永远重播
                // 当前曲的“死队列”状态；回退库序直通（ensureQueue 以全库
                // 初始化），点播任意曲即重建队列。“清空到零”不再跨启动
                // 保留，代价可忽略（清空队列后重启回库序）
                return;
            }
            java.util.Map<String, LocalMusicBean> byKey = new java.util.HashMap<>();
            for (LocalMusicBean b : musicList) {
                byKey.put(b.getStableKey(), b);
            }
            List<LocalMusicBean> newOrder = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                LocalMusicBean hit = byKey.remove(arr.optString(i));
                if (hit != null) {
                    newOrder.add(hit);
                }
            }
            playQueue = newOrder;
            LocalMusicBean cur = currentTrackOrNull();
            queueIndex = cur == null ? -1 : playQueue.indexOf(cur);
        } catch (Exception ignored) {
            // JSON 损坏等异常：放弃恢复，队列保持库序直通
        }
    }

    /** 恢复档案里的 key 是否在当前库中全部失配（防重链出空队列，见调用处） */
    private boolean newOrderWouldBeEmpty(org.json.JSONArray arr) {
        java.util.Map<String, LocalMusicBean> byKey = new java.util.HashMap<>();
        for (LocalMusicBean b : musicList) {
            byKey.put(b.getStableKey(), b);
        }
        for (int i = 0; i < arr.length(); i++) {
            if (byKey.containsKey(arr.optString(i))) {
                return false;
            }
        }
        return true;
    }

    /** 首次定制队列时惰性初始化为媒体库全量副本（顺序=媒体库序） */
    private void ensureQueue() {
        if (playQueue == null) {
            playQueue = new ArrayList<>(musicList);
        }
    }

    /** 歌单点播：把传入的曲目序列设为播放队列并从 start 播起（歌单详情页点行用）。
     *  序列元素均为 musicList 现存 bean（调用方已过滤未匹配）；跳过 start 的定位 */
    public void playAtFromList(java.util.List<LocalMusicBean> order, LocalMusicBean start) {        if (order == null || order.isEmpty() || start == null) {
            return;
        }
        java.util.List<LocalMusicBean> q = new ArrayList<>();
        for (LocalMusicBean b : order) {
            if (b != null && musicList.contains(b)) {
                q.add(b);
            }
        }
        if (!q.contains(start)) {
            q.add(start);
        }
        playQueue = q;
        queueIndex = q.indexOf(start);
        playBean(start);
        saveQueueOrder();
    }

    /** bean 在队列中定位（不在则追加末尾），同步 queueIndex 与 UI 高亮索引 */
    private void locateInQueue(LocalMusicBean bean) {
        ensureQueue();
        int qi = playQueue.indexOf(bean);
        if (qi < 0) {
            playQueue.add(bean); // 新扫描出的曲目首次播放：入队
            qi = playQueue.size() - 1;
        }
        queueIndex = qi;
        currentPlayPosition = musicList.indexOf(bean); // UI 高亮重算（media 库序不变）
    }

    /** 从 musicList 指定位置开始播放（点击列表项、外部入口统一通道） */
    public void play(int position) {
        if (position < 0 || position >= musicList.size()) {
            return;
        }
        playBean(musicList.get(position));
    }

    /** 播放指定曲目（队列为推进基准：next/previous 沿 playQueue 走）。
     *  失败自动跳下一首（连续达上限停下并同步 UI 为暂停态） */
    private void playBean(LocalMusicBean musicBean) {
        // 显式播放：装载/播放失败按真实失败处理（Toast+跳歌），
        // 与预装载的静默语义区分
        preloadingItem = false;
        try {
            setMediaItem(musicBean);
            player.prepare();
            // 拿不到音频焦点就不出声（他 App 独占/通话中）
            if (!requestFocus()) {
                Toast.makeText(this, "音频焦点被占用，稍后重试", Toast.LENGTH_SHORT).show();
                return;
            }
            locateInQueue(musicBean);
            player.play();
            playFailCount = 0; // 播起来了：连续失败计数清零
            // 进程可能被系统回收过：开关仍开则确保悬浮窗服务在跑
            ensureSbLrcService();
        } catch (Throwable e) {
            e.printStackTrace();
            Toast.makeText(this, "该文件无法播放", Toast.LENGTH_SHORT).show();
            onPlayFailed();
            return;
        }
        pausePositionInSong = 0;
        // 记住本次播放的曲目，下次冷启动自动恢复
        saveLastTrack(musicBean);
        // 状态栏歌词：切歌重置时间轴并异步解析新曲歌词
        resetLrcState();
        loadLrcAsync(musicBean);
        // 切歌第一时问先清空封面：紧跟的 startForegroundOnce 发出的是"无大图"版本，
        // 杜绝部分 ROM 通知缓存沿用上一首大图（无封面歌曲尤其会永久沿用）；
        // 新封面提取完成后再回调补发带图通知
        currentCover = null;
        smallCover = null;
        startForegroundOnce();
        extractCoverAsync(musicBean);
        updateNotification();
        // 换曲即刷会话层红心：切到不同收藏态的歌，媒体面板红心要跟新曲目；
        //（模式不变量刷新无害。仅通知/页面链路不覆盖系统媒体卡的 customActions）
        refreshMediaButtonPreferences();
        notifyTrackChanged();
        notifyPlaybackChanged();
        scheduleSessionRefresh();
    }

    /** 播放失败处理：连续失败未达上限则跳队列下一首（post 展开避免
     *  playBean→next→playBean 递归），打满则停止并同步 UI 为暂停态
     *  （旧版直接 return，迷你栏/黑胶仍停在“播放中”、通知栏不更新） */
    private void onPlayFailed() {
        ensureQueue();
        int cap = Math.max(1, Math.min(playQueue.size(), 20));
        playFailCount++;
        if (playFailCount < cap) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    next();
                }
            });
            return;
        }
        // 队列基本全坏（或单曲循环卡死重试）：停住并同步全部状态
        playFailCount = 0;
        updateNotification();
        notifyPlaybackChanged();
        sendSbLrcState(false, "");
    }

    /** 播放/暂停切换（底栏播放按钮、通知栏中间按钮）：按播控意图判定
     *  （非 isPlaying，缓冲中点暂停也能停）；播完停在 ENDED 时点播放
     *  =从头重播当前曲（resume 内处理） */
    public void playPause() {
        if (currentPlayPosition == -1) {
            // 没有选中要播放的音乐
            Toast.makeText(this, "请选择想要播放的音乐", Toast.LENGTH_SHORT).show();
            return;
        }
        if (player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_ENDED) {
            pause();
        } else {
            resume();
        }
    }

    /** 启动歌词行进节拍（仅播放中；通知进度已由 media3 自带外推，无需旧版 1s 保活回写） */
    private void scheduleSessionRefresh() {
        mainHandler.removeCallbacks(lrcRefresh);
        if (player != null && isUiPlaying()) {
            mainHandler.postDelayed(lrcRefresh, LRC_REFRESH_MS);
        }
    }

    // ==================== 状态栏歌词：解析与推送 ====================

    /** 切歌/停止时重置歌词状态 */
    private void resetLrcState() {
        lrcTimeline.clear();
        lrcTexts.clear();
        lrcUnsynced = false;
        lrcCurrentIndex = -1;
    }

    /** 异步解析当前曲目歌词（内嵌 + 同名.lrc，复用 LyricsReader） */
    private void loadLrcAsync(final LocalMusicBean bean) {
        if (bean == null) {
            return;
        }
        final String path = bean.getPath();
        lrcExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = LyricsReader.read(path);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // 切歌竞态：处理结果时确保还是当前曲目且仍在服务生命周期内
                        LocalMusicBean cur = getCurrentTrack();
                        if (cur == null || !cur.getStableKey().equals(bean.getStableKey())) {
                            return;
                        }
                        parseLrcRaw(raw);
                        // 解析完成立即同步当前句（不等节拍器下一拍，切歌秒显首句）；
                        // 以实际播放态定显隐，防“解析完成前用户已暂停”的竞态
                        pushCurrentLrc(isUiPlaying());
                    }
                });
            }
        });
    }

    /** 解析歌词原文（与 LrcView 同规则：多时间标签/offset），仅保留同步歌词 */
    private void parseLrcRaw(String raw) {
        resetLrcState();
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }
        long offset = 0;
        java.util.regex.Matcher om = java.util.regex.Pattern
                .compile("\\[offset:\\s*([+-]?\\d+)\\s*\\]").matcher(raw);
        if (om.find()) {
            try {
                offset = Long.parseLong(om.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        java.util.regex.Pattern timeTag = java.util.regex.Pattern
                .compile("\\[(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)\\]");
        List<long[]> tl = new ArrayList<>();
        List<String> tx = new ArrayList<>();
        for (String ln : raw.split("\\r?\\n")) {
            String line = ln.trim();
            if (line.isEmpty()) {
                continue;
            }
            java.util.regex.Matcher m = timeTag.matcher(line);
            List<Long> times = new ArrayList<>();
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                float sec = Float.parseFloat(m.group(2));
                times.add((long) (min * 60000 + sec * 1000) - offset);
            }
            if (times.isEmpty()) {
                continue;
            }
            String text = timeTag.matcher(line).replaceAll("").trim();
            if (text.isEmpty()) {
                continue;
            }
            for (long t : times) {
                tl.add(new long[]{t});
                tx.add(text);
            }
        }
        if (tl.isEmpty()) {
            lrcUnsynced = true; // 纯文本歌词：不推送状态栏
            return;
        }
        // 按时间排序（双列表同步冒泡：小数据量直接选择排序）
        for (int i = 0; i < tl.size(); i++) {
            for (int j = i + 1; j < tl.size(); j++) {
                if (tl.get(j)[0] < tl.get(i)[0]) {
                    long[] tt = tl.get(i); tl.set(i, tl.get(j)); tl.set(j, tt);
                    String ts = tx.get(i); tx.set(i, tx.get(j)); tx.set(j, ts);
                }
            }
        }
        lrcTimeline.addAll(tl);
        lrcTexts.addAll(tx);
    }

    /** 当前歌词行号（-1 未开始） */
    private int lrcIndexAt(long posMs) {
        int idx = -1;
        for (int i = 0; i < lrcTimeline.size(); i++) {
            if (lrcTimeline.get(i)[0] <= posMs) {
                idx = i;
            } else {
                break;
            }
        }
        return idx;
    }

    /** 歌词行变化时发送广播（每秒节拍器驱动，行没变不发）；播放状态切换另由
     *  sendSbLrcState 显式发显/隐信号 */
    private void pushStatusbarLyricIfChanged() {
        if (lrcTimeline.isEmpty() || lrcUnsynced) {
            return;
        }
        int idx = lrcIndexAt(getSongPosition());
        if (idx != lrcCurrentIndex) {
            lrcCurrentIndex = idx;
            sendSbLrcState(true, idx >= 0 ? lrcTexts.get(idx) : "");
        }
    }

    /** 显式同步悬浮窗状态（文本+显隐）：play/resume 发 true，pause/stop 发 false。
     *  开关未开时直接不广播（悬浮窗服务不在运行，广播只是空投） */
    private void sendSbLrcState(boolean visible, String text) {
        if (!getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_STATUSBAR_LRC, false)) {
            return;
        }
        Intent it = new Intent(ACTION_STATUSBAR_LRC);
        it.setPackage(getPackageName());
        it.putExtra(EXTRA_LRC_VISIBLE, visible);
        it.putExtra(EXTRA_LRC_TEXT, text == null ? "" : text);
        sendBroadcast(it);
    }

    /** 悬浮窗服务可能随进程被系统回收：开关仍开时随播放兜底拉起
     *  （startService 对已运行的服务幂等，只会再走一次 onStartCommand） */
    private void ensureSbLrcService() {
        if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_STATUSBAR_LRC, false)
                && android.provider.Settings.canDrawOverlays(this)) {
            startService(new Intent(this, StatusBarLrcService.class));
        }
    }

    /** 按当前进度取当前句并推送（切歌/恢复播放后立即同步，不等下一句） */
    private void pushCurrentLrc(boolean visible) {
        if (lrcTimeline.isEmpty() || lrcUnsynced) {
            sendSbLrcState(false, "");
            return;
        }
        int idx = lrcIndexAt(getSongPosition());
        lrcCurrentIndex = idx;
        sendSbLrcState(visible, idx >= 0 ? lrcTexts.get(idx) : "");
    }

    public void pause() {
        // 播控意图为播即可暂停（缓冲中 isPlaying=false 但同样要能停）
        if (player.getPlayWhenReady()) {
            pausePositionInSong = (int) player.getCurrentPosition();
            player.pause();
            mainHandler.removeCallbacks(lrcRefresh);
            updateNotification();
            notifyPlaybackChanged();
            // 暂停：悬浮歌词隐藏
            pushCurrentLrc(false);
        }
    }

    public void resume() {
        if (currentPlayPosition == -1) {
            return;
        }
        if (!player.getPlayWhenReady()) {
            // 预装载失败/出错后停在 IDLE：单 play() 无法重启，改走完整
            // 起播流程——坏曲此时会一次提示并自动跳到可播曲目
            //（覆盖通知栏/媒体面板/小部件/页面按钮所有播放入口，
            //  都统一汇到 PlayerBridge.play()/playPause() → 本方法）
            if (player.getPlaybackState() == Player.STATE_IDLE
                    && player.getCurrentMediaItem() != null) {
                LocalMusicBean cur = getCurrentTrack();
                if (cur != null) {
                    playBean(cur);
                }
                return;
            }
            // 焦点被其他 App 占用时不出声，等焦点回来（焦点监听会自动续播）
            if (!requestFocus()) {
                pausedByFocusLoss = true;
                return;
            }
            // 顺序模式末尾停住后的重新起播：从头重播当前曲（同旧版按钮观感；
            // ExoPlayer 播完停在 ENDED 末尾位置，不归零 play 会立即又 ENDED）
            if (player.getPlaybackState() == Player.STATE_ENDED) {
                pausePositionInSong = 0;
                player.seekTo(0);
            }
            if (pausePositionInSong > 0) {
                player.seekTo(pausePositionInSong);
            }
            player.play();
            pausePositionInSong = 0;
            startForegroundOnce(); // 冷启动恢复的曲目首次出声时才挂前台通知
            updateNotification();
            notifyPlaybackChanged();
            scheduleSessionRefresh();
            // 恢复播放：悬浮歌词立即同步显示当前句
            pushCurrentLrc(true);
            // 进程可能被系统回收过：开关仍开则确保悬浮窗服务在跑
            ensureSbLrcService();
        }
    }

    /** 当前是否位于播放队列末尾（顺序模式播完停止的判断基准） */
    private boolean isAtQueueEnd() {
        if (playQueue != null) {
            return queueIndex == playQueue.size() - 1;
        }
        return currentPlayPosition == musicList.size() - 1;
    }

    /** 播放下一首：按模式取下一首（随机不重复直到整轮放完）；推进按 playQueue 队列序 */
    public void next() {
        if (musicList.isEmpty()) {
            return;
        }
        if (playQueue == null && currentPlayPosition == -1
                || playQueue != null && queueIndex == -1) {
            play(0);
            return;
        }
        playBean(nextBeanByMode());
    }

    /** 按播放模式取队列中的下一曲 bean */
    private LocalMusicBean nextBeanByMode() {
        ensureQueue();
        int size = playQueue.size();
        LocalMusicBean cur = queueIndex >= 0 && queueIndex < size ? playQueue.get(queueIndex) : null;
        switch (playMode) {
            case MODE_SHUFFLE: {
                if (size == 1) {
                    return cur;
                }
                if (shuffleHistory == null) {
                    shuffleHistory = new ArrayList<>();
                }
                if (cur != null && !shuffleHistory.contains(cur)) {
                    shuffleHistory.add(cur);
                }
                if (shuffleHistory.size() >= size) {
                    // 整轮放完，重新洗牌
                    shuffleHistory = new ArrayList<>();
                }
                LocalMusicBean nxt;
                do {
                    nxt = playQueue.get((int) (Math.random() * size));
                } while (nxt == cur || shuffleHistory.contains(nxt));
                shuffleHistory.add(nxt);
                return nxt;
            }
            case MODE_ONE_LOOP:
                return cur;
            case MODE_LOOP:
                return playQueue.get((queueIndex + 1) % size);
            case MODE_SEQUENCE:
            default:
                // 顺序：队列末尾停住（重播当前），不回续首
                return queueIndex + 1 < size ? playQueue.get(queueIndex + 1) : cur;
        }
    }

    /** 播放上一首，队首往前回到队尾 */
    public void previous() {
        if (musicList.isEmpty()) {
            return;
        }
        ensureQueue();
        if (playQueue.isEmpty()) {
            return;
        }
        if (queueIndex <= 0) {
            playBean(playQueue.get(playQueue.size() - 1));
        } else {
            playBean(playQueue.get(queueIndex - 1));
        }
    }

    public int getPlayMode() {
        return playMode;
    }

    /** 循环切换：顺序→列表循环→单曲循环→随机→顺序，持久化并通知 UI。
     *  末尾统一刷新媒体面板按钮（mediaButtonPreferences 图标随模式）与
     *  通知（actions 图标随模式），两条通路任何入口都覆盖 */
    public void cyclePlayMode() {
        playMode = (playMode + 1) % 4;
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putInt(KEY_PLAY_MODE, playMode).apply();
        for (OnStateChangedListener l : uiListeners) {
            l.onPlayModeChanged(playMode);
        }
        refreshMediaButtonPreferences();
        updateNotification();
        // 桌面小部件：模式图标随切换刷新（通知同源同触发点）
        MusicWidgetProvider.pushFrom(this);
    }

    /** 切换当前曲的喜欢态（通知栏/媒体控制面板红心；与播放页 toggleLike 同逻辑）：
     *  已在默认歌单则移出，不在则加入（stableKey 凭据）；
     *  notifyTrackChanged 触发页面重读红心状态（updateTrackInfo→updateLikeIcon）。
     *  公开方法：播放页红心也走此单一入口——页面自改歌单不通知旧版的后果
     *  就是“页面红心变了、通知栏/媒体面板一直显示旧状态”（数据层
     *  PlaylistStore 是通的，但会话层图标要靠本方法尾部的两刷才更新） */
    public void toggleLikeCurrent() {
        LocalMusicBean bean = getCurrentTrack();
        if (bean == null || bean.getStableKey() == null) {
            return;
        }
        if (PlaylistStore.containsEntry(this, PlaylistStore.FAVORITE_ID, bean.getStableKey())) {
            PlaylistStore.removeEntry(this, PlaylistStore.FAVORITE_ID, bean.getStableKey());
            Toast.makeText(this, "已从「我喜欢的音乐」移出", Toast.LENGTH_SHORT).show();
        } else {
            PlaylistStore.Entry e = new PlaylistStore.Entry(
                    bean.getSong(), bean.getSinger(), bean.getAlbum(),
                    bean.getDuration(), bean.getStableKey());
            PlaylistStore.addEntry(this, PlaylistStore.FAVORITE_ID, e);
            Toast.makeText(this, "已加入「我喜欢的音乐」", Toast.LENGTH_SHORT).show();
        }
        notifyTrackChanged(); // 页面红心同步（播放页 updateTrackInfo→updateLikeIcon）
        refreshMediaButtonPreferences(); // HyperOS 媒体面板红心图标随收藏态
        updateNotification();
        // 桌面小部件：红心实/空随收藏态刷新（通知同源同触发点）
        MusicWidgetProvider.pushFrom(this);
    }

    /** 当前曲是否已在「我喜欢的音乐」（通知栏/桌面小部件红心实/空判定）。
     *  public：MusicWidgetProvider 推送时直读 */
    public boolean isCurrentLiked() {
        LocalMusicBean bean = getCurrentTrack();
        return bean != null && bean.getStableKey() != null
                && PlaylistStore.containsEntry(this, PlaylistStore.FAVORITE_ID,
                        bean.getStableKey());
    }

    /** 播放方式按钮图标（与播放页 applyModeIcon 同图标集）。
     *  public：通知栏与桌面小部件共用 */
    public int modeIconRes() {
        switch (playMode) {
            case MODE_LOOP:
                return R.drawable.ic_wyy_loop;
            case MODE_ONE_LOOP:
                return R.drawable.ic_wyy_singleloop;
            case MODE_SHUFFLE:
                return R.drawable.ic_wyy_shuffle;
            case MODE_SEQUENCE:
            default:
                return R.drawable.ic_wyy_order;
        }
    }

    /** 通知栏播放方式按钮文字（无障碍/长按提示） */
    private String playModeLabel() {
        switch (playMode) {
            case MODE_LOOP:
                return "列表循环";
            case MODE_ONE_LOOP:
                return "单曲循环";
            case MODE_SHUFFLE:
                return "随机播放";
            case MODE_SEQUENCE:
            default:
                return "顺序播放";
        }
    }

    private void restorePlayMode() {
        playMode = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getInt(KEY_PLAY_MODE, MODE_SEQUENCE);
        if (playMode < 0 || playMode > 3) {
            playMode = MODE_SEQUENCE;
        }
    }

    /** 彻底停止（通知栏关闭按钮）：停播、释放焦点、撤下通知、结束服务 */
    public void stopPlayback() {
        if (isUiPlaying()) {
            player.pause();
        }
        player.stop();
        pausePositionInSong = 0;
        abandonFocus();
        notifyPlaybackChanged();
        // 停止：悬浮歌词隐藏
        sendSbLrcState(false, "");
        if (inForeground) {
            stopForeground(true);
            inForeground = false;
        }
        stopSelf();
    }

    /** UI 观感的播放态：播控意图为播且非 IDLE/ENDED（含缓冲中）。
     *  ExoPlayer 的 isPlaying() 仅在 READY 且实际出声时为 true——首次
     *  setMediaItem 后的 BUFFERING 期间为 false；旧 MediaPlayer.start()
     *  后立即 true。若 UI 回调/歌词节拍/通知图标用它判断，切歌首屏会
     *  误判为“暂停”（按钮不变、黑胶不转、状态栏歌词不推的根因）。
     *  可见性 public：页面/通知/桌面小部件同源共用 */
    public boolean isUiPlaying() {
        if (player == null) {
            return false;
        }
        int st = player.getPlaybackState();
        if (st == Player.STATE_IDLE || st == Player.STATE_ENDED) {
            return false;
        }
        return player.getPlayWhenReady();
    }

    public boolean isPlaying() {
        return isUiPlaying();
    }

    public int getCurrentPlayPosition() {
        return currentPlayPosition;
    }

    // ==================== 进度与拖动 ====================

    public int getSongPosition() {
        try {
            long p = player.getCurrentPosition();
            return p < 0 ? 0 : (int) Math.min(p, Integer.MAX_VALUE);
        } catch (Exception e) {
            return 0;
        }
    }

    public int getSongDuration() {
        try {
            long d = player.getDuration();
            if (d < 0 || d > Integer.MAX_VALUE) {
                return 0; // 未就绪（TIME_UNSET）或直播流：同旧版兜底 0
            }
            return (int) d;
        } catch (Exception e) {
            return 0;
        }
    }

    public void seekTo(int msec) {
        if (currentPlayPosition == -1) {
            return;
        }
        try {
            // 暂停状态下拖动进度时同步记忆点，恢复播放时从新位置继续
            if (!isUiPlaying() && pausePositionInSong > 0) {
                pausePositionInSong = msec;
            }
            player.seekTo(msec);
        } catch (Exception ignored) {
        }
    }

    // ==================== 封面 ====================

    public Bitmap getCurrentCover() {
        return currentCover;
    }

    /** 后台提取歌曲内嵌封面，完成后主线程回调并刷新通知大图。
     *  降采样：内嵌图可能 3000x3000（解码后几十 MB），按显示尺寸2倍解码防内存暴涨。
     *  单线程队列串行提取，回调时若已切到下一首（本 bean 非当前曲目）则丢弃，防旧图盖新歌 */
    private void extractCoverAsync(final LocalMusicBean bean) {
        coverExecutor.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                MediaMetadataRetriever mmr = null;
                try {
                    mmr = new MediaMetadataRetriever();
                    if (bean.getUri() != null) {
                        mmr.setDataSource(MusicService.this, android.net.Uri.parse(bean.getUri()));
                    } else {
                        mmr.setDataSource(bean.getPath());
                    }
                    byte[] data = mmr.getEmbeddedPicture();
                    if (data != null) {
                        // 目标边长 1024：锁屏/系统媒体控制会把封面拉到屏宽级别渲染
                        // （2K 屏约 800px+），旧目标 512 会被拉伸 2~3 倍发糊；
                        // 常见内嵌图 1000x1000 在 1024 目标下原样解码，一比一清晰
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(data, 0, data.length, o);
                        o.inSampleSize = CoverLoader.computeInSampleSize(
                                o.outWidth, o.outHeight, 1024);
                        o.inJustDecodeBounds = false;
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    }
                } catch (Exception e) {
                    bmp = null;
                } finally {
                    if (mmr != null) {
                        try {
                            mmr.release();
                        } catch (Exception ignored) {
                        }
                    }
                }
                final Bitmap result = bmp;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // 队列串行提取可能晚到：切歌后旧任务的结果直接丢弃
                        LocalMusicBean current = getCurrentTrack();
                        if (current == null || !current.getStableKey().equals(bean.getStableKey())) {
                            return;
                        }
                        // 上一首缩图待回收
                        final Bitmap prevSmall = smallCover;
                        currentCover = result;
                        // 通知缩图同步重建（无封面置 null 走 App 图标占位）：
                        // 长边缩到 256px，保持宽高比
                        if (result != null) {
                            float r = 256f / Math.max(result.getWidth(), result.getHeight());
                            smallCover = Bitmap.createScaledBitmap(result,
                                    Math.max(1, Math.round(result.getWidth() * r)),
                                    Math.max(1, Math.round(result.getHeight() * r)), true);
                        } else {
                            smallCover = null;
                        }
                        // 通知缩图等 UI 层资源就绪即回调页面；
                        // 会话封面（锁屏/面板）已走 EmbeddedArtLoader 自异步
                        for (OnStateChangedListener l : uiListeners) {
                            l.onCoverLoaded(result);
                        }
                        // 桌面小部件：封面晚文本几秒到，补推一次（通知大图同款补发逻辑）
                        MusicWidgetProvider.pushFrom(MusicService.this);
                        if (inForeground) {
                            updateNotification(); // 补发带图大图标通知
                        }
                        // 切歌回收（上首资源：可显式回收的立即回收，其余垃圾
                        // 通过延迟 GC 请求归还——见 trackSwitchGc 注释）。
                        // 注：currentCover 不 recycle——可能仍被后台页的
                        // 迷你栏 ImageView 持有（回页首帧要画），交给 GC
                        // 是唯一安全路径
                        if (prevSmall != null && prevSmall != smallCover) {
                            prevSmall.recycle();
                        }
                        mainHandler.removeCallbacks(trackSwitchGc);
                        mainHandler.postDelayed(trackSwitchGc, 1000);
                    }
                });
            }
        });
    }

    public LocalMusicBean getCurrentTrack() {
        if (currentPlayPosition >= 0 && currentPlayPosition < musicList.size()) {
            return musicList.get(currentPlayPosition);
        }
        return null;
    }

    // ==================== 通知（自管：复刻迁移前行为） ====================

    private void startForegroundOnce() {
        if (!inForeground) {
            // Android 14+（API 34）必须使用带 foregroundServiceType 的重载，
            // 否则抛 MissingForegroundServiceTypeException；类型与 Manifest 的
            // android:foregroundServiceType="mediaPlayback" 对应。
            // 出声即同步挂（非框架异步路径）：首播缓冲间不因 App 退后台
            // 触发 ForegroundServiceStartNotAllowedException 而丢通知
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification());
            }
            inForeground = true;
        }
    }

    private void updateNotification() {
        if (!inForeground) {
            return;
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    /** 占位封面懒加载：App 图标（mipmap/music）解码一次永久缓存 */
    private Bitmap getPlaceholderCoverIfNull(Bitmap cover) {
        if (cover != null) {
            return cover;
        }
        if (placeholderCover == null) {
            placeholderCover = BitmapFactory.decodeResource(getResources(), R.mipmap.music);
        }
        return placeholderCover;
    }

    private long parseDurationToMillis(String duration) {
        // LocalMusicBean 里存的是 "mm:ss" 格式，转回毫秒供锁屏进度条使用
        if (TextUtils.isEmpty(duration)) {
            return 0;
        }
        try {
            String[] parts = duration.split(":");
            long min = Long.parseLong(parts[0]);
            long sec = parts.length > 1 ? Long.parseLong(parts[1]) : 0;
            return (min * 60 + sec) * 1000;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ==================== 通知 ====================

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "音乐播放", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("音乐播放控制");
            channel.setShowBadge(false);
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        LocalMusicBean bean = getCurrentTrack();
        String song = bean == null ? "" : bean.getSong();
        String singer = bean == null ? "" : bean.getSinger();
        boolean playing = isUiPlaying(); // 含缓冲中：切歌首屏图标就位

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(song)
                .setContentText(singer)
                .setContentIntent(buildContentIntent())
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(playing)
                .addAction(R.drawable.ic_notif_previous, "上一首", buildActionIntent(ACTION_PREVIOUS, 1))
                .addAction(playing ? R.drawable.ic_notif_pause : R.drawable.ic_notif_play,
                        playing ? "暂停" : "播放", buildActionIntent(ACTION_PLAY_PAUSE, 2))
                .addAction(R.drawable.ic_notif_next, "下一首", buildActionIntent(ACTION_NEXT, 3))
                // 播放方式：图标随当前模式（顺序/列表循环/单曲循环/随机）——排“我喜欢”左侧
                .addAction(modeIconRes(), playModeLabel(),
                        buildActionIntent(ACTION_CYCLE_PLAY_MODE, 6))
                // 我喜欢：实/空心跟随收藏状态（wyy 官方矢量图标白色适配深色通知底）——排“播放方式”右侧
                .addAction(isCurrentLiked() ? R.drawable.ic_wyy_fav_music : R.drawable.ic_wyy_like,
                        "我喜欢", buildActionIntent(ACTION_TOGGLE_LIKE, 5))
                .addAction(R.drawable.ic_notif_close, "关闭", buildActionIntent(ACTION_STOP, 4))
                // media3 版 MediaStyle（NotificationCompat.Style 子类）：会话挂接
                // 改由 mediaSession 提供，紧凑视图其余语义不变
                .setStyle(new MediaStyleNotificationHelper.MediaStyle(mediaSession)
                        // 紧凑视图显示 上一首/播放暂停/下一首 三个按钮；
                        // 通知展开/系统媒体控制卡补出 播放方式+我喜欢（前 5 action）
                        .setShowActionsInCompactView(0, 1, 2));

        // 大图标同理：无真实封面时用占位图，旧版本系统的通知大图也不会沿用上一首
        builder.setLargeIcon(getPlaceholderCoverIfNull(smallCover != null ? smallCover : currentCover));

        return builder.build();
    }

    private PendingIntent buildContentIntent() {
        // 点通知直达播放页（曾为 MainActivity）。任务不存在：NEW_TASK 新建主任务栈并推入
        // 播放页（返回键回主页——NowPlayingActivity 回退兑底 startActivity(MainActivity)）；
        // 任务已在：把本任务提到前台，播放页入栈顶（其上的旧页自然压回返回栈）
        Intent intent = new Intent(this, NowPlayingActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 视频通知落地页：回视频播放页。与音乐页不同，不能重建——视频
     *  player/队列/缩放状态全在 Activity 手里，新建第二实例会打断旧页
     *  并冷启动重播；REORDER_TO_FRONT 保证实例存在时原样提到栈顶（不
     *  重走 onCreate），不存在时退化为普通启动（通知只在视频页存活期间
     *  存在，后一情形仅为异常路径兑底） */
    private PendingIntent buildVideoContentIntent() {
        Intent intent = new Intent(this, VideoPlayerActivity.class);
        // 本体点击标记：视频页识别“通知拉回”，转场兜底暂停后自动恢复
        intent.putExtra(EXTRA_FROM_VIDEO_NOTIFICATION, true);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return PendingIntent.getActivity(this, 7, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent buildActionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, MusicService.class);
        intent.setAction(action);
        return PendingIntent.getService(this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    // ==================== Activity 回调 ====================

    public void addUiListener(OnStateChangedListener listener) {
        if (listener != null && !uiListeners.contains(listener)) {
            uiListeners.add(listener);
        }
    }

    public void removeUiListener(OnStateChangedListener listener) {
        uiListeners.remove(listener);
    }

    private void notifyTrackChanged() {
        for (OnStateChangedListener l : uiListeners) {
            l.onTrackChanged(currentPlayPosition);
        }
    }

    private void notifyPlaybackChanged() {
        for (OnStateChangedListener l : uiListeners) {
            l.onPlaybackChanged(isUiPlaying());
        }
    }

    private void notifyListLoaded() {
        for (OnStateChangedListener l : uiListeners) {
            l.onListLoaded();
        }
    }

    // ==================== 生命周期 ====================

    @Override
    public void onDestroy() {
        serviceAlive = false;
        // 视频会话兜底释放（视频页正常退出走 closeVideoSession，防异常路径泄漏）
        if (videoSession != null) {
            try {
                videoSession.release();
            } catch (Throwable ignored) {
            }
            videoSession = null;
        }
        if (smallCover != null) {
            smallCover.recycle();
            smallCover = null;
        }
        mainHandler.removeCallbacks(lrcRefresh);
        lrcExecutor.shutdown();
        try {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(mixAudioListener);
        } catch (Exception ignored) {
        }
        abandonFocus();
        if (noisyReceiver != null) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyReceiver = null;
        }
        try {
            unregisterReceiver(sbLrcQueryReceiver);
        } catch (Exception ignored) {
        }
        if (mediaButtonAuthFuture != null) {
            try {
                MediaController.releaseFuture(mediaButtonAuthFuture);
            } catch (Throwable ignored) {
            }
            mediaButtonAuthFuture = null;
        }
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        // 音乐链音效随链路销毁（效果实例挂在 audioSession 上，会话死即失效）
        AudioFxManager.get(this).detach(AudioFxManager.ROLE_MUSIC);
        coverExecutor.shutdown();
        currentCover = null;
        // 桌面小部件：服务死亡即推空态（占位引导，点击重新进 App 拉起）
        MusicWidgetProvider.pushEmpty(this);
        super.onDestroy();
    }

    /** 本 app 当前是否已无其他 task（onTaskRemoved 视频收尾用）：
     *  getAppTasks 只返回自己包的 task 列表（API 23+）；被划的 task
     *  在回调时点可能仍在列表里，故 <=1 视为无其他 task。判定异常
     *  返回保守值（不杀进程，宁可驻留不误杀后台主任务） */
    private boolean noOtherAppTasks() {
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            return am != null && am.getAppTasks().size() <= 1;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 视频独占 task 被划掉（外部打开/小窗）：本次观看即告终——部分
        // ROM 只移 task 不走 Activity 生命周期，onDestroy 里的
        // closeVideoSession 不执行，101 与死会话残留（再点=黑屏闪退）。
        // 这里兜底收尾；音乐没在播且本 app 已无其他 task 时按“外部
        // 独占退出即结束进程”契约杀进程（有音乐/主任务在则只收视频
        // 会话，音乐通知由 closeVideoSession 归还）。幂等：onDestroy
        // 已收过尾时 closeVideoSession 无操作
        if (rootIntent != null && rootIntent.getComponent() != null
                && VideoPlayerActivity.class.getName()
                        .equals(rootIntent.getComponent().getClassName())) {
            closeVideoSession();
            if (!isUiPlaying() && noOtherAppTasks()) {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
            super.onTaskRemoved(rootIntent);
            return;
        }
        // 用户从最近任务划掉应用时停止播放（音乐主任务，原有行为）
        stopPlayback();
        super.onTaskRemoved(rootIntent);
    }
}
