package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.app.PictureInPictureParams;
import android.os.Build;
import android.util.Rational;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 视频播放页（官方 PlayerView + 手势层版，Media3 ExoPlayer 内核，
 * 支持本地视频 content/file、http(s) 直链与 m3u8 HLS 在线流）：
 *
 * 渲染：androidx.media3.ui.PlayerView（surface_type=texture_view，
 * resize_mode=fill）——surface 全屏，fit/缩放/平移全由 applyMatrix 矩阵算。
 *
 * 控制条：自定义 video_controller（拷贝官方定制）——官方管播放/暂停/
 * 快退(-10s)/快进(+10s)按钮、进度条、时长、缓冲转圈、显隐动画；
 * 上一个/下一个为自研 wyy 图标（循环队列，官方按钮单队列会禁用）；
 * 底部右侧加小窗（系统画中画）与横竖屏切换按钮（手动锁定方向，换视频后恢复自动跟随）。
 *
 * 手势（video_touch，控制条显示时让位为 GONE，由控制器接管触摸）：
 * - 单击：切换控制条（与顶部栏联动显隐）
 * - 双击：播放/暂停
 * - 按住：3 倍速快进（无延迟，抬手/滑动即恢复 1x）
 * - 未放大时上下滑：左半区=屏幕亮度、右半区=媒体音量（胶囊浮层百分比）
 * - 双指缩放 0.5x~3x + 放大后单指平移：setTransform 叠加在 PlayerView 内部
 *   TextureView 上；resize_mode=fill 下 surface 全屏，fit 与缩放全由矩阵算
 *   （view 全屏，放大越界才裁剪——与音乐页版行为一致，不会 fit 区即裁）
 */
public class VideoPlayerActivity extends AppCompatActivity {

    public static final String EXTRA_VIDEOS = "videos";
    public static final String EXTRA_INDEX = "index";

    // ==================== 手势状态 ====================
    private static final int GS_NONE = 0;
    private static final int GS_BRIGHT = 1;
    private static final int GS_VOL = 2;
    private static final int GS_FF = 4;
    private static final int GS_PINCH = 5;
    /** 横向滑动快进/快退（B站式拖动：起手方向锁定，轻扫即目标时间预览，
     *  抬手一次性 seek；竖向仍是亮度/音量） */
    private static final int GS_SEEK = 6;

    private static final float MIN_SCALE = 0.5f;
    private static final float MAX_SCALE = 3f;
    /** 长按倍速（播放页设置可配：2/2.5/3/4 倍速，默认 3；按住 250ms 触发快进） */
    private float ffSpeed = 3f;
    /** 基准播放速度（会话内有效；长按快进结束回到基准值而非 1x）。
     *  调整入口：本页播放设置菜单（齿轮被接管，官方弹窗不直达）；
     *  改速经 onPlaybackParametersChanged 回写本字段（长按快进中不回写，
     *  防快进速度污染基准） */
    private float baseSpeed = 1f;
    /** 快进/快退单步时长（ms，设置页可配，默认 10s：控制条官方 -/+ 按钮） */
    private int seekStepMs = 10_000;
    /** 长按判定延迟（ms）：按下超过此时长才快进——单击不受影响，
     *  按住即快进（滑动/双指/抬手都会取消） */
    private static final long FF_DELAY_MS = 250;
    /** 非粘性提示浮层自动隐藏延时（ms） */
    private static final long TIP_HIDE_MS = 700;
    /** 在线流 http 请求 UA（桌面 Chrome；部分站点拦截非浏览器 UA，防盗链兼容） */
    private static final String HTTP_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    /** 在线流缓存上限（HLS/HTTP 分段落盘，LRU 淘汰；拉回看不重拉）。
     *  生命周期策略：会话级——正常退出视频页即清空（onDestroy，见
     *  clearStreamCache），跨会话不驻留；上限只在单次会话内起约束作用 */
    private static final long CACHE_MAX_BYTES = 512L * 1024 * 1024;

    /** 流缓存单例（App 进程级，Activity 重建不重建缓存；同一目录只允许
     *  一个 SimpleCache 实例，故 static 惰性持有；Context 用 application 级，
     *  不持 Activity 引用防泄漏） */
    private static SimpleCache cache;

    private static synchronized SimpleCache getCache(android.content.Context ctx) {
        if (cache == null) {
            android.content.Context app = ctx.getApplicationContext();
            File base = app.getExternalFilesDir(null);
            File dir = new File(base != null ? base : app.getFilesDir(), "video_cache");
            cache = new SimpleCache(dir,
                    new LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                    new StandaloneDatabaseProvider(app));
        }
        return cache;
    }

    /** 在线流缓存目录（与 getCache 同一算法：重建也落在同一路径） */
    private static File cacheDir(android.content.Context ctx) {
        android.content.Context app = ctx.getApplicationContext();
        File base = app.getExternalFilesDir(null);
        return new File(base != null ? base : app.getFilesDir(), "video_cache");
    }

    /** 正常退出视频页时清在线流缓存：目录可逼近 512MB 上限，及时归还
     *  空间（存储敏感自用机型的诉求）。代价：跨会话“二开秒开”失效
     * （会话内拉回看不重拉不受影响——缓存在播放期间照常工作）。
     *  同步删：外部独占 task 路径随后即杀进程，后台线程会被中断留残片；
     *  目录内容是少量大 span 文件，删除是纯元数据操作耗时极短。
     *  cache 为 null（本次全是本地视频）也照删目录——清的是历史会话
     *  可能残留的旧缓存（ROM 杀进程没走 onDestroy 的兜底） */
    private static void clearStreamCache(android.content.Context ctx) {
        if (cache != null) {
            try {
                cache.release();
            } catch (Throwable ignored) {
            }
            cache = null;
        }
        try {
            deleteRecursively(cacheDir(ctx));
        } catch (Throwable ignored) {
        }
    }

    /** 递归删目录（缓存目录专用：仅本 app 创建的 cache 文件） */
    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private PlayerView playerView;
    /** PlayerView 内部渲染面（surface_type=texture_view 时由官方代码插入，遍历获取） */
    private TextureView videoSurface;
    private ExoPlayer mp;
    private boolean prepared;
    private boolean fastForwarding;

    private int videoW, videoH;
    private final List<VideoStore.VideoItem> videos = new ArrayList<>();
    private int index = 0;
    private int failCount = 0;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 单视频模式（外部“打开方式”/在线流：无列表队列，隐藏上下个、播完暂停） */
    private boolean singleMode = false;

    /** 控制条显隐状态（顶部栏/手势层与其联动；官方控制器回调驱动） */
    private boolean controllerVisible = false;

    // 画面变换：用户缩放 + 平移（fit 基准在 applyMatrix 按视频/视图尺寸算）
    private float userScale = 1f;
    private float panX, panY;

    // 手势
    private GestureDetector tapDetector;
    private ScaleGestureDetector pinchDetector;
    private int gState = GS_NONE;
    private float downX, downY, lastX, lastY;
    private int touchSlop;
    /** 吞掉快进结束后 GestureDetector 补发的确认单击（触发即长按，
     *  抬手不应切控制条） */
    private boolean suppressNextTap = false;
    private final Runnable ffStarter = new Runnable() {
        @Override
        public void run() {
            if (gState == GS_NONE && mp != null && prepared && mp.getPlayWhenReady()) {
                fastForwarding = true;
                gState = GS_FF;
                try {
                    mp.setPlaybackSpeed(ffSpeed);
                } catch (Throwable ignored) {
                }
                showTip((ffSpeed % 1f == 0 ? String.valueOf((int) ffSpeed)
                        : String.valueOf(ffSpeed)) + "倍速快进中", true);
            }
        }
    };

    // 亮度/音量（首次手势时惰性读系统当前值）
    private float brightValue = -1f;
    private float volRaw = -1;   // 音量 float 跟随值（连续滑动，整步才落系统）
    private int volSet = -1;     // 已落位整步（防每帧重写系统音量）
    private AudioManager audioManager;
    private int volumeMax;
    private float origBrightness = -1f;

    // UI
    private View topBar, touch;
    private TextView titleTv, tipTv;
    /** 控制条：播放暂停（自研 wyy 图标，图标切换 Java 绑定） */
    private ImageView playIv;
    /** 控制条：横竖屏切换按钮（图标随当前方向换） */
    private ImageButton fullscreenBtn;
    /** 控制条：画质按钮（多码率流自动显示，弹官方清晰度菜单） */
    private ImageButton qualityBtn;
    /** 手动横竖屏锁定（点击切换按钮后置位；换视频后恢复自动跟随） */
    private boolean manualOrientation = false;
    /** 小窗（画中画）中：隐藏顶栏/手势层/控制条，只留画面继续播放 */
    private boolean inPip = false;
    /** 用户主动请求小窗：豁免其后首个 onPause 的退后台暂停（进入时序
     *  onPipModeChanged 可早/晚于 onPause，双标识兼容两种时序） */
    private boolean pipRequest = false;
    /** 进小窗前的方向（sensor/竖屏）：退出时恢复，手动锁定不被小窗打掉 */
    private int prevOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    /** 小窗已推送的窗口比例（防抖：同比例不重复推送——系统收到相同
     *  params 也可能重排窗口，连续换片时小窗闪跳/突变的可控根源） */
    private Rational lastPipRatio;
    /** 当前视频的比例（onVideoSizeChanged 维护；进小窗时若未知则用
     *  系统默认，待回调到来再推送修正） */
    private Rational currentVideoRatio;
    /** 页面可见标志（onStart 置/onStop 复）：片库直切换片的可用性
     *  判定之一——X 掉小窗后部分 ROM 只移除 PiP task 不 finish，
     *  Activity 活着但不可见，此状态不可直切（切了也在看不见的
     *  task 里播），须走 startActivity 把实例拉回前台 */
    private boolean uiStarted = false;
    /** 从小窗退出但未回全屏（X 掉/系统收起）：onPictureInPictureModeChanged
     *  (false) 置位，onResume（回全屏）清零，onStop 消费——命中即关闭视频
     *  会话（撤 101 通知、归还音乐通知），根治“X 掉小窗后通知不同步”。
     *  时序漏洞：若 onStop 早于 modeChanged(false)，本轮不关，与旧行为
     *  一致不退化 */
    private boolean pipToBackground = false;
    /** 从通知本体拉回（onNewIntent 纯拉起置位，onResume 消费）：通知
     *  面板收起/Activity 重入转场期间部分 ROM 会补发一次
     *  onPause/onStop，退后台兜底暂停顺势吃掉播放（点通知变暂停的
     *  根源），回前台后按标记救回 */
    private boolean resumeFromNotification = false;
    /** 非用户操作的兜底暂停（onPause/onStop 暂停置位，恢复播放
     *  清零）：与手动暂停区分——手动暂停后点通知回页面保持暂停，
     *  转场误伤则自动恢复（哔哩哔哩/YouTube 同语义） */
    private boolean systemPaused = false;

    // 横滑快进/快退（GS_SEEK）会话数据：起手时进度、拖动累计目标（ms）。
    // 轻扫即预览（tip 实时刷新目标时间），抬手一次性 seek
    private long seekStartMs = 0;
    private long seekTargetMs = 0;
    /** 全屏宽度对应的最大拖动时长（ms）：一次全屏横扫=±90 秒（B站同量级） */
    private static final long SEEK_RANGE_MS = 90_000L;

    // 恢复档案（通知栏点击冷启动统一行为）：退后台存队列+进度，进程被收回
    // 后点通知仍能回到视频页续播；正常退出清档，X掉小窗不存
    private static final String R_URIS = "video_restore_uris";
    private static final String R_TITLES = "video_restore_titles";
    private static final String R_INDEX = "video_restore_index";
    private static final String R_POS = "video_restore_pos";
    private static final String R_SINGLE = "video_restore_single";
    /** 恢复档案的逐条字节大小（与 R_URIS 同序）：临时授权失效后的
     *  死档兜底按“文件名+大小”在 MediaStore 精确匹配同文件用 */
    private static final String R_SIZES = "video_restore_sizes";
    /** 恢复档案的播放意图（存档时是否在播）：播放中退后台（兜底暂停）
     *  恢复后续播；用户手动暂停后点通知重建不自动播放 */
    private static final String R_PLAYING = "video_restore_playing";
    /** 冷启动恢复的起播位置（restorePlaybackState 填，playAt 后清零） */
    private long restorePosMs = 0;
    /** 本次实例是「纯拉起 + 档案恢复」（通知点击冷启动）：起播失败属
     *  正常异常路径（文件被删/授权彻底失效），静默收尾——不弹
     *  「无法播放」、不把异常感放大成闪退 */
    private boolean restoredFromArchive = false;
    /** restorePlaybackState 带回的播放意图（playAt 消费后复位 true） */
    private boolean restoreAutoPlay = true;

    /** 播放中周期存档（5 秒一轮）：退后台（onStop）与小窗中都可存档，
     *  但外部打开后**全屏前台播放中**两类存档点都不触发——此时点通知
     *  若 ROM 把页面回收重建，冷启动无档案可恢复、秒退 fallback（黑窗
     *  一闪）。泛化为播放中持续存档：任何时刻实例死掉，点通知都回到
     *  最近位置续播；暂停/结束时位置不变不续链，退后台由 onStop 接力 */
    private final Runnable pipSaver = new Runnable() {
        @Override
        public void run() {
            if (mp != null && prepared && !isFinishing()) {
                try {
                    if (mp.getPlayWhenReady()) {
                        saveRestoreState(mp.getCurrentPosition(), true);
                    }
                } catch (Throwable ignored) {
                }
                if (mp.getPlayWhenReady()) {
                    main.postDelayed(this, 5_000L);
                }
            }
        }
    };

    /** 播放器事件统一监听（READY/尺寸/播完/错误/播控意图） */
    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
                failCount = 0;
                prepared = true;
            } else if (state == Player.STATE_ENDED) {
                if (!isFinishing()) {
                    if (singleMode) {
                        // 单视频：播完回起点暂停（不关页不循环，等用户处置）。
                        // 播放结束同步撤通知（用户预期：结束了通知该消失）；
                        // 用户重新点播放时 onPlayWhenReadyChanged 重挂
                        if (mp != null) {
                            try {
                                mp.seekTo(0);
                                mp.pause();
                            } catch (Throwable ignored) {
                            }
                        }
                        if (musicSvc != null) {
                            musicSvc.closeVideoSession();
                        }
                    } else {
                        step(1); // 播完自动下一个（循环队列，通知保留）
                    }
                }
            } else if (state == Player.STATE_IDLE) {
                prepared = false;
            }
            // 状态迁移同步中央按钮/亮屏：起播首帧（READY）前 prepared=false
            // 不刷会一直亮着播放三角（实际已在播的根因）
            updatePlayIcon();
            updateKeepScreenOn();
        }

        @Override
        public void onVideoSizeChanged(VideoSize vs) {
            if (vs.width <= 0 || vs.height <= 0) {
                return; // 尺寸未定的回调，等真实尺寸
            }
            // pixelWidthHeightRatio（像素宽高比）并入显示宽：非方形像素片源
            // （如 1440x1080 实际显示 1920x1080）方向判定按显示尺寸算
            videoW = vs.pixelWidthHeightRatio > 0f
                    ? Math.round(vs.width * vs.pixelWidthHeightRatio) : vs.width;
            videoH = vs.height;
            applyMatrix(); // fit 基准变了，重算变换
            boolean land = videoW >= videoH && videoW > 0;
            if (inPip) {
                // 小窗方向跟随：PiP 中方向请求无效，改为直接更新小窗窗口
                // 宽高比（setPictureInPictureParams 在小窗中即时生效，官方
                // PiP 演示同款用法）——小窗里换到横屏视频，小窗自动变横向。
                // 防抖：比例不变不推送（同片源多次尺寸回调/同比例连播时，
                // 重复推送会触发系统重排——小窗“突然变大”的可控根源）。
                // 极端比例（超出系统 1:2.39~2.39:1 限制）抛异常：保留原窗口；
                // 退出后方向由 onPictureInPictureModeChanged 重新请求
                Rational ratio = new Rational(videoW, videoH);
                if (lastPipRatio == null || !lastPipRatio.equals(ratio)) {
                    try {
                        setPictureInPictureParams(new PictureInPictureParams.Builder()
                                .setAspectRatio(ratio).build());
                        lastPipRatio = ratio;
                    } catch (IllegalArgumentException | IllegalStateException ignored) {
                    }
                }
                currentVideoRatio = ratio;
            } else if (!manualOrientation && land != isLandscapeNow()) {
                // 全屏：横竖屏跟随视频（sensor 方向；同向不重复请求；
                // 手动锁定过则不自动跟随，直到换下一个视频）
                setRequestedOrientation(land
                        ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            }
        }

        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            // 无缝切片（seekToNext/Prev 索引变化、错误自动切、首次列表就位）：
            // 更新标题 + 复位缩放/平移/手动方向（对齐旧版换片行为）
            int cur = mp == null ? -1 : mp.getCurrentMediaItemIndex();
            if (cur >= 0 && cur < videos.size()) {
                index = cur;
                titleTv.setText(videos.get(index).title);
            }
            userScale = 1f;
            panX = panY = 0;
            manualOrientation = false; // 换视频：恢复横竖屏自动跟随
            applyMatrix();
            // 通知标题跟随（系统媒体卡读 session 自动换；自管通知本体手动刷）
            if (musicSvc != null) {
                musicSvc.updateVideoNotification();
            }
        }

        @Override
        public void onPlaybackParametersChanged(PlaybackParameters params) {
            // 基准速度同步：官方设置弹窗改速后写回 baseSpeed，长按快进
            // 结束才能正确恢复；长按快进中（fastForwarding）不改速本身
            // 就会触发本回调，跳过以免基准被快进速度污染
            if (!fastForwarding) {
                baseSpeed = params.speed;
            }
        }

        /** 重挂通知 + 图标/亮屏驱动。重挂：END 后会话已撤（closeVideoSession），
         *  用户点播放（页面按钮/双击/官方钮）重新起播时把通知链建回——
         *  openVideoSession 幂等：会话还在则只换芯无副作用，已关则完整
         *  重建（101 通知 + 音乐让位）。
         *  图标刷新区分暂停来源：兜底暂停（退后台/点通知转场，systemPaused
         *  已同步置位先于本异步回调）不刷图标——页面不可见期间按钮状态
         *  无意义，且点通知回前台的转场半可见瞬间不闪现“播放三角”；
         *  用户手动暂停正常刷新 */
        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (playWhenReady && musicSvcBound && musicSvc != null && mp != null
                    && !isFinishing()) {
                musicSvc.openVideoSession(mp);
            }
            if (playWhenReady) {
                systemPaused = false; // 恢复播放：兜底暂停标记作废
            }
            if (playWhenReady || !systemPaused) {
                updatePlayIcon();
            }
            updateKeepScreenOn();
            // 起播/恢复/换片：启动/续接周期存档链（防重复：先摘旧链）
            if (playWhenReady && !isFinishing()) {
                main.removeCallbacks(pipSaver);
                main.postDelayed(pipSaver, 5_000L);
            }
        }

        @Override
        public void onAudioSessionIdChanged(int audioSessionId) {
            // 音轨建立/重建：挂视频链音效（AudioFxManager 双链之一；换片
            // 重建 player → 新会话 id，旧链自动释放重建）
            AudioFxManager.get(VideoPlayerActivity.this)
                    .attach(AudioFxManager.ROLE_VIDEO, audioSessionId);
        }

        @Override
        public void onTracksChanged(Tracks tracks) {
            // 画质按钮：仅多码率流（可选视频轨道 > 1）显示；本地单轨不占位
            if (qualityBtn == null) {
                return;
            }
            int selectable = 0;
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != C.TRACK_TYPE_VIDEO) {
                    continue;
                }
                for (int t = 0; t < g.getMediaTrackGroup().length; t++) {
                    if (g.isTrackSupported(t)) {
                        selectable++;
                    }
                }
            }
            qualityBtn.setVisibility(selectable > 1 ? View.VISIBLE : View.GONE);
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            if (isFinishing()) {
                return;
            }
            if (singleMode) {
                // 单视频（外部打开/在线流）失败直接退出：无队列可跳。
                // 恢复场景（通知点击冷启动）静默收尾：文件已彻底失效时
                // 弹错误再闪退，用户观感就是「黑屏闪退」，与预期（点通知
                // 回视频页）相反
                if (!restoredFromArchive) {
                    Toast.makeText(VideoPlayerActivity.this,
                            "无法播放：" + describeError(error),
                            Toast.LENGTH_LONG).show();
                }
                // android.util.Log.w("VideoPlayerActivity", "single video error: "
                //         + describeError(error) + " restored=" + restoredFromArchive);
                finish();
                return;
            }
            failCount++;
            if (failCount >= videos.size() || failCount >= 10) {
                Toast.makeText(VideoPlayerActivity.this,
                        "视频连续播放失败，退出播放页", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            Toast.makeText(VideoPlayerActivity.this,
                    "该视频无法播放，已跳到下一个", Toast.LENGTH_SHORT).show();
            step(1);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 拉起意图解析（优先）：外部 VIEW/片库队列或——纯拉起（通知点击、
        //  进程被回收后冷启动）时尝试恢复上次存档。两者皆无（极端异常：
        //  实例无档案可恢复，正常链路下通知点击永远有档）时不进 app
        //  主页（点通知的意图是回视频页而非打开应用），也不渲染黑窗，
        //  静默退出保持原界面
        boolean launched = applyLaunchIntent(getIntent());
        boolean archiveLoaded = false;
        if (launched && savedInstanceState != null && singleMode && !videos.isEmpty()) {
            VideoStore.VideoItem cur = videos.get(0);
            // 系统重建（后台实例被回收后任务恢复/点通知重建）：档案里若有
            // 同一视频（标题相同）优先档案恢复——位置与播放意图都在档案，
            // intent 重放只能从头播；且档案存的是打开时规范化后的稳定通道
            //（原 uri 的临时授权可能已随实例消亡被撤）。档案不可用时不误伤：
            // 回退 intent 数据照常起播
            if (canRestoreSameVideo(cur.title)) {
                List<VideoStore.VideoItem> byIntent = new ArrayList<>(videos);
                archiveLoaded = restorePlaybackState();
                if (archiveLoaded) {
                    launched = false;
                } else {
                    videos.clear();
                    videos.addAll(byIntent);
                    restorePosMs = 0;
                    restoreAutoPlay = true;
                }
            }
        }
        if (!launched || savedInstanceState != null) {
            // 纯拉起/系统重建恢复：起播失败静默收尾（不弹错误、不闪退）
            restoredFromArchive = true;
        }
        // android.util.Log.i("VideoPlayerActivity", "onCreate launched=" + launched
        //         + " archive=" + archiveLoaded + " videos=" + videos.size()
        //         + " single=" + singleMode + " rebuilt=" + (savedInstanceState != null));
        if (!launched && !archiveLoaded && !restorePlaybackState()) {
            // 无档可恢复（点在残留通知上等异常路径）：先清残留视频会话
            // （ROM 杀实例可跳过 onDestroy 没人收尾，101 与死会话还挂着，
            // 不清的话残留通知上再点还是黑屏闪退），再停在视频页空态——
            // 点通知的预期是回视频页，回主页/桌面都算跑偏
            releaseStaleVideoSession();
            showVideoUnavailable();
            return;
        }
        initContentViewAndPlay();
    }

    /** 冷启动无档退出时收尾残留视频会话：ROM 杀实例可跳过 onDestroy，
     *  closeVideoSession 未执行，进程内 101 与死会话残留。本路径进程
     *  必活（残留通知存在即服务在），走 startService 指令直达服务
     *  （此时 binder 尚未建立）；已绑定时直调 */
    private void releaseStaleVideoSession() {
        if (musicSvcBound && musicSvc != null) {
            try {
                musicSvc.closeVideoSession();
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            startService(new Intent(this, MusicService.class)
                    .setAction(MusicService.ACTION_VIDEO_RELEASE));
        } catch (Throwable ignored) {
        }
    }

    /** 恢复失败空态：显示视频页骨架 + 顶部提示（不闪退、不进主页）。
     *  点通知的预期是「回视频页」——档案彻底失效（文件被删等极端路径）
     *  时回主界面/桌面都算跑偏，这里停在视频页，退出时机交给用户
     *  （返回键）。没有播放器，不挂控制条/手势，避免误触 */
    private void showVideoUnavailable() {
        setContentView(R.layout.activity_video_player);
        bindViews();
        topBar.setVisibility(View.VISIBLE);
        titleTv.setText("视频已失效");
        findViewById(R.id.video_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        // 无播放器：隐藏画面层/控制条/手势层（根布局黑底，只留顶栏提示）
        playerView.hideController();
        playerView.setVisibility(View.INVISIBLE);
        touch.setVisibility(View.GONE);
        Toast.makeText(this, "上次播放的视频已不可用", Toast.LENGTH_LONG).show();
    }

    /** 页面初始化与起播（onCreate 直行/权限授权后回调两路共用） */
    private void initContentViewAndPlay() {
        setContentView(R.layout.activity_video_player);

        bindViews();
        setupGestures();
        setupControls();

        if (singleMode) {
            // 单视频：隐藏自研控制条的上/下一个按钮（无队列，官方禁用逻辑不适用）
            findViewById(R.id.video_ctrl_prev).setVisibility(View.GONE);
            findViewById(R.id.video_ctrl_next).setVisibility(View.GONE);
        }

        // 原始窗口亮度（退出时还原；-1=跟系统自动亮度）
        try {
            origBrightness = getWindow().getAttributes().screenBrightness;
        } catch (Throwable ignored) {
        }

        // 视频起播前暂停后台音乐（仅暂停，未播不动作）
        try {
            startService(new Intent(this, MusicService.class)
                    .setAction(MusicService.ACTION_VIDEO_PAUSE));
        } catch (Throwable ignored) {
        }

        // 刘海屏视频顶到边（Android 9+）
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        applySystemUi();
        playAt(index, restorePosMs);
        restorePosMs = 0;
        // 注册弱引用（通知栏关闭按钮要 finish 本页）+ 绑定服务挂视频会话
        //（通知/锁屏/耳机可控制视频；音乐通知同期让位）
        MusicService.setVideoActivity(this);
        try {
            bindService(new Intent(this, MusicService.class), musicSvcConn,
                    android.content.Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) {
        }
        // 首屏露出一次控制条（对齐旧版初始显示；5s 自动隐，官方默认超时）
        playerView.showController();
    }

    private void bindViews() {
        playerView = findViewById(R.id.video_pv);
        touch = findViewById(R.id.video_touch);
        topBar = findViewById(R.id.video_top_bar);
        titleTv = findViewById(R.id.video_title);
        tipTv = findViewById(R.id.video_tip);
        playIv = findViewById(R.id.video_ctrl_play);
        fullscreenBtn = findViewById(R.id.video_ctrl_fullscreen);
        qualityBtn = findViewById(R.id.video_ctrl_quality);
        updateNavMargins(); // 竖屏间距初始收窄
        tvBind();
    }

    /** dp → px（密度换算） */
    private float dip(int d) {
        return d * getResources().getDisplayMetrics().density;
    }

    /** 中央组上/下个按钮与中间的间距：竖屏收窄（屏幕窄、太散显贴边），
     *  横屏放宽（对齐原版视觉） */
    private void updateNavMargins() {
        View prev = findViewById(R.id.video_ctrl_prev);
        View next = findViewById(R.id.video_ctrl_next);
        if (prev == null || next == null
                || !(prev.getLayoutParams() instanceof LinearLayout.LayoutParams)) {
            return;
        }
        int m = (int) dip(isLandscapeNow() ? 34 : 16);
        LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) prev.getLayoutParams();
        p.setMarginEnd(m);
        prev.setLayoutParams(p);
        LinearLayout.LayoutParams n = (LinearLayout.LayoutParams) next.getLayoutParams();
        n.setMarginStart(m);
        next.setLayoutParams(n);
    }

    /** PlayerView 内部 TextureView：官方代码把 surface 插入 content_frame
     *  第一子位（无固定 id），深度遍历找 TextureView 实例 */
    private void tvBind() {
        videoSurface = findTextureView(playerView);
        if (videoSurface != null) {
            // 尺寸变化（旋转/首布局/切换视频比例）重算变换（fit 变了平移钳制需重算）
            videoSurface.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    if (r - l != ol || b - t != ob) {
                        applyMatrix();
                    }
                }
            });
        }
    }

    private TextureView findTextureView(View root) {
        if (root instanceof TextureView) {
            return (TextureView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextureView r = findTextureView(g.getChildAt(i));
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    // ==================== 播放链路 ====================

    /** 外部打开时成功持久化授权的 uri：正常退出时归还（持久化授权
     *  有配额，会话结束不再占用）；ROM 杀实例无人归还时泄漏有界，
     *  重开由文件管理器重新授权重新 take，不受影响 */
    private Uri persistedGrantUri;

    /** 解析启动 intent：片库队列（EXTRA_VIDEOS/EXTRA_INDEX）或外部
     *  VIEW 单流（文件管理器“打开方式”/浏览器在线视频）。
     *  onCreate 首建与 singleTask 复用（onNewIntent）共用；重入时先清
     *  旧队列再填。无任何可播数据返回 false（调用方 finish）。
     *  suppress：API<33 只能用旧重载（类型安全版为 33+ 专属） */
    @SuppressWarnings("deprecation")
    private boolean applyLaunchIntent(Intent from) {
        // API 33+ 的类型安全重载；旧重载已标记过时（构建 deprecation 警告
        // 来源），minSdk 24 需分支——两分支行为完全一致，仅返回类型显式化。
        // 解析成功才替换 videos/index/singleMode，失败（纯拉起：无队列无
        // data，如通知点击）原样保留——旧版开头无条件 clear，纯拉起路径
        // 返回 false 时队列已被清空无人恢复：点一次通知队列就丢，之后
        // step 取模除零崩溃 / 播放失败误判“无法播放”直接 finish 闪退
        //（2026-12-17 09:41 崩溃栈实锤）
        List<VideoStore.VideoItem> in = Build.VERSION.SDK_INT >= 33
                ? from.getParcelableArrayListExtra(EXTRA_VIDEOS, VideoStore.VideoItem.class)
                : from.getParcelableArrayListExtra(EXTRA_VIDEOS);
        int idx = from.getIntExtra(EXTRA_INDEX, 0);
        if (in != null && !in.isEmpty()) {
            videos.clear();
            videos.addAll(in);
            index = Math.max(0, Math.min(idx, videos.size() - 1));
            singleMode = false;
            return true;
        }
        // 外部入口：单视频模式——无队列，上下个按钮隐藏，播完暂停
        //（不自动关页，用户自行退出）
        Uri data = from.getData();
        if (data == null) {
            return false;
        }
        videos.clear();
        singleMode = true;
        VideoStore.VideoItem one = new VideoStore.VideoItem();
        // 标题先取：此刻原 uri 的临时授权还在，查 DISPLAY_NAME 最准
        one.title = resolveExternalTitle(data);
        // 稳定通道规范化（详见 normalizeExternalUri）：持久化授权 /
        // MediaStore 同文件 / 文件路径直读，三选一替代临时授权通道，
        // 跨实例重建与进程回收后仍可读——「点通知黑屏闪退」的根治点
        one.uri = normalizeExternalUri(data);
        // 预记字节大小（恢复档案死档兜底按“文件名+大小”MediaStore 精确
        // 匹配用）：开一次描述符读 length；失败不阻断播放
        try (android.content.res.AssetFileDescriptor afd =
                     getContentResolver().openAssetFileDescriptor(one.uri, "r")) {
            if (afd != null) {
                one.size = afd.getLength();
            }
        } catch (Throwable ignored) {
        }
        // android.util.Log.i("VideoPlayerActivity", "external open " + data
        //         + " -> " + one.uri + " size=" + one.size);
        videos.add(one);
        index = 0;
        return true;
    }

    /** 存档当前队列与进度（onStop）：进程被系统回收后，通知点击冷启动
     *  凭此档案重建页面续播（统一“点通知=回视频页继续看”）。uri/标题/大小
     *  用换行拼接（标题可含逗号不能含换行）；失败静默（下次 onStop 重试） */
    private void saveRestoreState(long posMs, boolean playing) {
        try {
            StringBuilder us = new StringBuilder();
            StringBuilder ts = new StringBuilder();
            StringBuilder ss = new StringBuilder();
            for (VideoStore.VideoItem it : videos) {
                if (it == null || it.uri == null) {
                    continue;
                }
                if (us.length() > 0) {
                    us.append('\n');
                    ts.append('\n');
                    ss.append('\n');
                }
                us.append(it.uri.toString());
                ts.append(it.title == null ? "" : it.title.replace('\n', ' '));
                ss.append(it.size);
            }
            getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(R_URIS, us.toString())
                    .putString(R_TITLES, ts.toString())
                    .putString(R_SIZES, ss.toString())
                    .putInt(R_INDEX, index)
                    .putLong(R_POS, Math.max(0, posMs))
                    .putBoolean(R_SINGLE, singleMode)
                    .putBoolean(R_PLAYING, playing)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /** 重建恢复用：档案里是否存有同标题视频（同一文件的稳定通道）。
     *  onCreate 重建路径据此决定「原 intent 的失效 uri 弃用、改走档案」 */
    private boolean canRestoreSameVideo(String title) {
        if (title == null || title.isEmpty()) {
            return false;
        }
        try {
            String ts = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                    .getString(R_TITLES, null);
            if (ts != null) {
                for (String t : ts.split("\n", -1)) {
                    if (title.equals(t)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 读恢复档案重建队列（onCreate 纯拉起路径）。空/损坏/全部条目
     *  不可读返回 false（调用方清残留会话后静默退出），成功时
     *  restorePosMs 一并带回起播位置 */
    private boolean restorePlaybackState() {
        try {
            android.content.SharedPreferences p =
                    getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
            String us = p.getString(R_URIS, null);
            if (us == null || us.isEmpty()) {
                return false;
            }
            String[] ua = us.split("\n");
            String[] ta = p.getString(R_TITLES, "").split("\n", -1);
            String[] sa = p.getString(R_SIZES, "").split("\n", -1);
            videos.clear();
            for (int i = 0; i < ua.length; i++) {
                if (ua[i].isEmpty()) {
                    continue;
                }
                VideoStore.VideoItem it = new VideoStore.VideoItem();
                it.uri = Uri.parse(ua[i]);
                it.title = i < ta.length && !ta[i].isEmpty() ? ta[i] : "视频";
                try {
                    it.size = Long.parseLong(sa[i].trim());
                } catch (Throwable ignored) {
                    it.size = 0L;
                }
                videos.add(it);
            }
            if (videos.isEmpty()) {
                return false;
            }
            int savedIndex = p.getInt(R_INDEX, 0);
            // 预检可读性：content:// 的临时授权与本 task 同生死（ROM 杀
            // 实例/划掉 task 后已被系统撤回）——旧版不预检，进页起播失败
            // 走“无法播放”+finish=黑屏一闪闪退；file:// 探存在与可读；
            // http(s) 在线流不预检（网络问题由播放期错误处理兜底）。
            // 不可读项先试 MediaStore 死档兜底（按存档的“文件名+字节
            // 大小”换系统媒体库 uri），仍失败剔除；剔除后 index 随之
            // 修正（当前项被剔时顺延到其后第一条，再没有则末位）
            List<VideoStore.VideoItem> kept = new ArrayList<>();
            int newIndex = -1;
            int fallbackIndex = -1;
            for (int i = 0; i < videos.size(); i++) {
                VideoStore.VideoItem it = videos.get(i);
                if (!isRestorableUri(it.uri)) {
                    Uri alt = salvageByMediaStore(it.title, it.size);
                    if (alt == null) {
                        // 路径直读兜底：旧档案没记大小/MediaStore 无索引时，
                        // 从 uri 解真实路径走 file://（所有文件访问权限）
                        alt = uriToFileUri(it.uri);
                    }
                    if (alt == null) {
                        continue; // 死档：剔除
                    }
                    it.uri = alt; // 同文件新通道（不受临时授权生死影响）
                }
                if (i == savedIndex) {
                    newIndex = kept.size();
                }
                if (i > savedIndex && fallbackIndex < 0) {
                    fallbackIndex = kept.size();
                }
                kept.add(it);
            }
            if (kept.isEmpty()) {
                return false; // 档案整体失效：调用方清残留会话静默退出
            }
            videos.clear();
            videos.addAll(kept);
            if (newIndex >= 0) {
                index = newIndex;
            } else {
                int target = fallbackIndex >= 0 ? fallbackIndex : savedIndex;
                index = Math.max(0, Math.min(target, videos.size() - 1));
            }
            singleMode = p.getBoolean(R_SINGLE, false);
            restorePosMs = Math.max(0, p.getLong(R_POS, 0));
            // 播放意图：手动暂停（false）恢复后保持暂停，不替用户点播放
            restoreAutoPlay = p.getBoolean(R_PLAYING, true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 恢复档案单条可读性探测：content:// 开一次描述符（探授权与存在，
     *  不读数据）；file:// 探文件存在与可读；http(s)/其他源不预检 */
    private boolean isRestorableUri(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        try {
            if ("content".equals(scheme)) {
                try (android.content.res.AssetFileDescriptor afd =
                             getContentResolver().openAssetFileDescriptor(uri, "r")) {
                    return afd != null;
                }
            }
            if ("file".equals(scheme)) {
                java.io.File f = new java.io.File(uri.getPath());
                return f.exists() && f.canRead();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 外部 uri 规范化为「跨实例重建稳定可读」的通道。临时 per-uri 授权
     *  与本 task 同生死（实例销毁/任务移除/进程回收即被系统撤回），恢复
     *  档案只存原 uri 的话冷启动必然读不了（点通知黑屏闪退的根源）。
     *  打开这一刻临时授权还在，立即换稳定通道，按稳定性排序三选一：
     *  1. 按 DISPLAY_NAME+SIZE 在 MediaStore 唯一命中 → 媒体库 uri
     *     （系统索引 + 所有文件访问权限，不占授权配额，最稳）；
     *  2. provider 支持持久化授权 → 原 uri（原生跨重建）；
     *  3. 从 uri 解出真实文件路径 → file://（所有文件访问权限直读）。
     *  全部失败保留原 uri：本次实例内临时授权仍可读，恢复时再由
     *  restorePlaybackState 的 MediaStore/路径兜底重试 */
    private Uri normalizeExternalUri(Uri data) {
        if (data == null || !"content".equals(data.getScheme())) {
            return data;
        }
        String name = null;
        long size = -1;
        try (Cursor c = getContentResolver().query(data,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                name = c.getString(0);
                size = c.getLong(1);
            }
        } catch (Throwable ignored) {
        }
        if (name != null && size > 0) {
            Uri alt = salvageByMediaStore(name, size);
            if (alt != null) {
                return alt;
            }
        }
        try {
            getContentResolver().takePersistableUriPermission(data,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
            persistedGrantUri = data; // 正常退出时归还（配额有限）
            return data;
        } catch (Throwable ignored) {
        }
        Uri file = uriToFileUri(data);
        return file != null ? file : data;
    }

    /** content uri → file:// 路径兜底（所有文件访问权限下直读，彻底跨过
     *  临时授权生死）：media 系查 _data；documents 系解 document id
     *  （primary:/home:/raw:）；其余从 uri path 里找 /storage 或 /sdcard。
     *  解不出/文件不存在/不可读返回 null */
    private Uri uriToFileUri(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) {
            return null;
        }
        String p = null;
        try {
            if ("media".equals(uri.getAuthority())) {
                try (Cursor c = getContentResolver().query(uri,
                        new String[]{"_data"}, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        p = c.getString(0);
                    }
                }
            }
            if (p == null) {
                String last = uri.getLastPathSegment();
                if (last != null && last.contains(":")) {
                    String[] parts = last.split(":", 2);
                    String vol = parts[0];
                    String rel = parts.length > 1 ? parts[1] : "";
                    if ("primary".equalsIgnoreCase(vol)) {
                        p = "/storage/emulated/0/" + rel;
                    } else if ("raw".equalsIgnoreCase(vol)) {
                        p = rel;
                    } else if ("home".equalsIgnoreCase(vol)) {
                        p = "/storage/emulated/0/Documents/" + rel;
                    }
                }
            }
            if (p == null) {
                String raw = uri.getPath();
                if (raw != null) {
                    int i = raw.indexOf("/storage/");
                    if (i < 0) {
                        i = raw.indexOf("/sdcard/");
                    }
                    if (i >= 0) {
                        p = raw.substring(i);
                    }
                }
            }
            if (p != null) {
                File f = new File(Uri.decode(p));
                if (f.exists() && f.canRead()) {
                    return Uri.fromFile(f);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 死档兜底：临时授权随 task 消亡被撤/文件被移走后，按存档记下的
     *  “文件名+字节大小”在 MediaStore 视频表精确匹配同一文件，换系统
     *  媒体库 uri 续播（走全文件访问自有通道，不依赖外部临时授权）。
     *  唯一命中才用——同名同大小的不同文件无法区分，宁可失败不误放；
     *  无存档大小/没找到/多命中返回 null */
    private Uri salvageByMediaStore(String title, long size) {
        if (title == null || title.isEmpty() || size <= 0) {
            return null;
        }
        try (Cursor c = getContentResolver().query(
                android.provider.MediaStore.Video.Media.getContentUri("external"),
                new String[]{android.provider.MediaStore.Video.Media._ID},
                android.provider.MediaStore.Video.Media.DISPLAY_NAME + "=? AND "
                        + android.provider.MediaStore.Video.Media.SIZE + "=?",
                new String[]{title, String.valueOf(size)}, null)) {
            if (c == null || c.getCount() != 1) {
                return null;
            }
            c.moveToFirst();
            return android.content.ContentUris.withAppendedId(
                    android.provider.MediaStore.Video.Media.getContentUri("external"),
                    c.getLong(0));
        } catch (Throwable t) {
            return null;
        }
    }

    /** singleTask 复用换片（外部 VIEW/视频通知等经系统路由的重入）：
     *  页面不重建，直接换队列重播。playAt 内组装前先 releasePlayer——
     *  旧流无条件立即停，不存在双声 */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!applyLaunchIntent(intent)) {
            // 纯拉起（通知栏点击等，无队列/无数据）：保留当前播放状态，
            // 仅回到页面，不 finish——系统销毁重建路径下这里曾判死闪退
            // （onCreate 同判定提前 finish 致 bindViews 未执行，onDestroy
            // NPE），也是“点通知变关闭”的行为 bug（丢弃当前播放）。
            // 本体点击：标记待恢复——转场期间 onPause/onStop 兜底暂停
            // 会被误触发（点通知变暂停的根源），onResume 按
            // systemPaused 区分救回
            if (intent.getBooleanExtra(
                    MusicService.EXTRA_FROM_VIDEO_NOTIFICATION, false)) {
                resumeFromNotification = true;
            }
            // android.util.Log.i("VideoPlayerActivity", "onNewIntent pull-up notif="
            //         + resumeFromNotification + " videos=" + videos.size());
            return;
        }
        // android.util.Log.i("VideoPlayerActivity", "onNewIntent new queue="
        //         + videos.size());
        startPlaybackAfterQueueChange();
    }

    /** 片库进程内直切换片（小窗中点新视频的“顶掉”路径）：不经
     *  startActivity，页面不新建不展开，小窗里旧视频直接换成新视频。
     *  返回 false 表示实例不可用（正在销毁），调用方回退 startActivity。
     *  片库与页面同进程同主线程，直调安全；playAt 先释放旧 player，
     *  物理上不存在两路同时出声（与系统 singleTask 路由在部分 ROM
     *  小窗模式下仍新建实例的行为无关） */
    public boolean playFromLibrary(List<VideoStore.VideoItem> queue, int startIndex) {
        if (isFinishing() || isDestroyed() || queue == null || queue.isEmpty()) {
            return false;
        }
        // 页面必须可见才直切：X 掉小窗后 ROM 可能只移 task 不 finish，
        // 活着的隐藏实例直切会“点了没反应”（在看不见的 task 里换片
        // 续播）——返回 false 让片库走 startActivity，singleTask 把
        // 实例拉回前台、onNewIntent 正常换片
        if (!uiStarted) {
            return false;
        }
        videos.clear();
        videos.addAll(queue);
        index = Math.max(0, Math.min(startIndex, videos.size() - 1));
        singleMode = false;
        startPlaybackAfterQueueChange();
        return true;
    }

    /** 换队列后的统一起播收尾：上下个按钮可见性随队列模式重算
     *  （onCreate 只设一次，重入/直切需重算）、起播前暂停后台音乐
     *  （与 onCreate 同语义：仅在播时暂停）、playAt(index)（释放旧流，
     *  从 applyLaunchIntent/playFromLibrary 已设好的 index 起播——
     *  曾误传 0，小窗点任何视频都播第一个） */
    private void startPlaybackAfterQueueChange() {
        findViewById(R.id.video_ctrl_prev).setVisibility(
                singleMode ? View.GONE : View.VISIBLE);
        findViewById(R.id.video_ctrl_next).setVisibility(
                singleMode ? View.GONE : View.VISIBLE);
        try {
            startService(new Intent(this, MusicService.class)
                    .setAction(MusicService.ACTION_VIDEO_PAUSE));
        } catch (Throwable ignored) {
        }
        playAt(index, 0);
    }

    /** 起播（一次性组装）：全队列交给 ExoPlayer——上下个走 seekTo(index)
     *  无缝切（不重建播放器，换片不黑屏）；数据源走 LRU 缓存（http/HLS 分段
     *  落盘：拉回看不重拉、二开秒开，本地 content:// 自动直读）；音频焦点
     *  官方接管（handleAudioFocus=true：与其他 App 声音互斥自动处理）。
     *  重入（onNewIntent 换片）安全：组装前即 releasePlayer，旧流无条件先停。
     *  startPosMs：起播位置（通知点击冷启动恢复续播用；常规路径传 0） */
    private void playAt(int startIdx, long startPosMs) {
        if (videos.isEmpty()) {
            return; // 空队列取模除零崩溃防御（与 step 同源防护）
        }
        index = ((startIdx % videos.size()) + videos.size()) % videos.size();
        titleTv.setText(videos.get(index).title);
        userScale = 1f;
        panX = panY = 0;
        manualOrientation = false;
        applyMatrix();
        if (fastForwarding) {
            fastForwarding = false;
            hideTip();
        }
        releasePlayer();
        try {
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                    .setUserAgent(HTTP_USER_AGENT)
                    .setAllowCrossProtocolRedirects(true);
            // 全能直读工厂：DefaultDataSource 按 uri scheme 分发
            //（content://→ContentDataSource、file://→FileDataSource、
            //  http(s)→上方带 UA 的 http）——修复：只挂 http 上游时本地
            //  content:// 全部打不开（DefaultHttpDataSource 不认非 http scheme）
            DataSource.Factory plain = new DefaultDataSource.Factory(this, http);
            // 在线流（http/https）才套 LRU 缓存；本地视频直读不写缓存
            //（本地文件进缓存纯浪费 IO，还会把在线流缓存挤爆）
            DataSource.Factory ds = new SchemeDataSource(
                    new CacheDataSource.Factory()
                            .setCache(getCache(this))
                            .setUpstreamDataSourceFactory(plain)
                            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR),
                    plain);
            mp = new ExoPlayer.Builder(this)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(ds))
                    // 快进/快退单步（设置页可配）：官方 -/+ 按钮的跳转量
                    .setSeekBackIncrementMs(seekStepMs)
                    .setSeekForwardIncrementMs(seekStepMs)
                    .build();
            mp.setAudioAttributes(
                    new androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                    // 不开自动焦点接管：视频会抢焦点导致退出时音乐被自动
                    // 恢复播放（旧版行为是退视频音乐保持暂停）；与音乐的
                    // 互斥沿用 ACTION_VIDEO_PAUSE 手动暂停
                    false);
            playerView.setPlayer(mp);
            mp.addListener(playerListener);
            // 通知会话跟随新 player：首建时 musicSvc 尚未连上（由连接回调
            // 挂载，见 musicSvcConn）；重入换片（singleTask onNewIntent）
            // 时服务已连，必须立即重挂——否则通知栏还桥着已释放的旧流
            if (musicSvcBound && musicSvc != null) {
                musicSvc.openVideoSession(mp);
            }
            List<MediaItem> items = new ArrayList<>();
            for (VideoStore.VideoItem it : videos) {
                // HLS m3u8 由 classpath 上的 hls 模块自动识别；
                // content/file/http(s) 均支持；标题进 metadata（通知/锁屏显示）
                items.add(new MediaItem.Builder()
                        .setUri(it.uri)
                        .setMediaMetadata(new androidx.media3.common.MediaMetadata.Builder()
                                .setTitle(it.title)
                                .build())
                        .build());
            }
            mp.setMediaItems(items, index, Math.max(0, startPosMs));
            mp.prepare();
            // 起播意图：常规路径直接播；档案恢复路径尊重存档（用户手动
            // 暂停后点通知重建，保持暂停态不替用户点播放）。消费后复位
            boolean autoPlay = restoreAutoPlay;
            restoreAutoPlay = true;
            mp.setPlayWhenReady(autoPlay); // 起播
            try {
                if (baseSpeed != 1f) {
                    mp.setPlaybackSpeed(baseSpeed); // 会话速度跨视频保持
                }
            } catch (Throwable ignored) {
            }
            updatePlayIcon();
        } catch (Throwable t) {
            if (singleMode) {
                if (!restoredFromArchive) {
                    Toast.makeText(this, "无法播放该视频", Toast.LENGTH_SHORT).show();
                }
                finish();
                return;
            }
            failCount++;
            if (failCount >= videos.size()) {
                Toast.makeText(this, "无法播放所选视频", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            step(1);
        }
    }

    /** 外部打开的 uri → 展示标题：content 查 DISPLAY_NAME；
     *  file/http(s) 取 lastPathSegment（URL 解码）；兜底「在线视频」 */
    private String resolveExternalTitle(Uri uri) {
        try {
            if ("content".equals(uri.getScheme())) {
                try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (i >= 0) {
                            String n = c.getString(i);
                            if (n != null && !n.trim().isEmpty()) {
                                return n;
                            }
                        }
                    }
                }
            }
            String seg = uri.getLastPathSegment();
            if (seg != null && !seg.trim().isEmpty()) {
                return java.net.URLDecoder.decode(seg, "UTF-8");
            }
        } catch (Throwable ignored) {
        }
        return "在线视频";
    }

    /** 上一个/下一个（循环队列）：队列内无缝切（ExoPlayer 预取下一片源，
     *  切换不黑屏）；首尾环绕由取模处理。
     *  错误后自愈：播放器错误即进 IDLE，此态直接 seekTo 不生效（不会
     *  重新装载片源）——先 prepare 复活再 seek 目标位 */
    private void step(int dir) {
        if (mp == null || videos.isEmpty()) {
            return; // 空队列取模除零崩溃防御（dropbox 09:41 实锤）
        }
        int next = ((index + dir) % videos.size() + videos.size()) % videos.size();
        if (mp.getPlaybackState() == Player.STATE_IDLE) {
            mp.prepare();
        }
        mp.seekTo(next, 0);
    }

    private void releasePlayer() {
        if (mp != null) {
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
            mp = null;
        }
        // null 防御：冷启动点通知仅拉起时 onCreate 提前 finish（无队列
        // 无数据），bindViews 未执行 playerView 仍为 null，本处 NPE
        // 会把 destroy 流程炸成闪退（dropbox 实锤过）
        if (playerView != null) {
            playerView.setPlayer(null);
        }
        prepared = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** 错误码 → 中文原因（PlaybackException.ERROR_CODE_* 分组归结） */
    private static String describeError(PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
                return "网络连接失败";
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
            case PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE:
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND:
                return "链接已失效";
            case PlaybackException.ERROR_CODE_IO_NO_PERMISSION:
                return "无访问权限";
            case PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED:
                return "链接为 http 明文被系统拦截";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED:
                return "数据损坏或非标准视频流";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED:
                return "封装格式不支持";
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
                return "解码器初始化失败";
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES:
                return "编码规格超出设备能力";
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
                return "编码格式不支持";
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED:
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED:
                return "音频输出失败";
            case PlaybackException.ERROR_CODE_TIMEOUT:
                return "操作超时";
            default:
                return "来源不可用或格式不支持";
        }
    }

    /** uri scheme 分流的数据源：http(s) 委托缓存工厂（在线流分段落盘、
     *  拖回看不重拉），其余（content/file）委托直读工厂（本地视频不过
     *  缓存层）——open 时按 DataSpec 的 scheme 惰性选择并委托；
     *  TransferListener 透传保留统计链 */
    private static final class SchemeDataSource implements DataSource, DataSource.Factory {
        private final DataSource.Factory cached; // 仅 http(s)
        private final DataSource.Factory plain;
        private DataSource active;
        private final List<TransferListener> listeners = new ArrayList<>(2);

        SchemeDataSource(DataSource.Factory cached, DataSource.Factory plain) {
            this.cached = cached;
            this.plain = plain;
        }

        @Override
        public DataSource createDataSource() {
            return new SchemeDataSource(cached, plain);
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            listeners.add(transferListener);
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            String s = dataSpec.uri.getScheme();
            active = (s != null && (s.equals("http") || s.equals("https")))
                    ? cached.createDataSource() : plain.createDataSource();
            for (TransferListener l : listeners) {
                active.addTransferListener(l);
            }
            return active.open(dataSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (active == null) {
                return C.RESULT_END_OF_INPUT; // 契约外调用：按流结束处理
            }
            return active.read(buffer, offset, length);
        }

        @Override
        public Uri getUri() {
            return active == null ? null : active.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return active == null ? Collections.<String, List<String>>emptyMap()
                    : active.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            if (active != null) {
                DataSource a = active;
                active = null;
                a.close();
            }
        }
    }

    private void playOrPause() {
        if (mp == null || !prepared) {
            return;
        }
        try {
            // 按播控意图切换（缓冲中点暂停也能停，不受缓冲态 isPlaying=false 影响）
            if (mp.getPlayWhenReady()) {
                mp.pause();
            } else {
                mp.play();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 播放暂停图标（自研按钮）：播控意图为播→暂停图标，否则播放图标 */
    private void updatePlayIcon() {
        boolean playing = mp != null && prepared && mp.getPlayWhenReady();
        playIv.setImageResource(playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
    }

    /** 播放中不熄屏（PlayerView 自身也按播放态管 setKeepScreenOn，
     *  window flag 由本方法双保险管理）：就绪/缓冲且播控意图为播时挂 FLAG */
    private void updateKeepScreenOn() {
        if (mp == null) {
            return;
        }
        boolean active = mp.getPlayWhenReady()
                && (mp.getPlaybackState() == Player.STATE_BUFFERING
                || mp.getPlaybackState() == Player.STATE_READY);
        if (active) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ==================== 画面矩阵（尺寸模式 + 用户缩放 + 平移） ====================

    // 画面尺寸四档：适应（保比例留黑边）/充满（保比例裁边）/拉伸（变形铺满）/
    // 原始大小（视频像素 1:1，可缩放平移）；控制条右下按钮循环切换
    private static final int FM_FIT = 0;
    private static final int FM_CROP = 1;
    private static final int FM_STRETCH = 2;
    private static final int FM_ORIGINAL = 3;
    private int fitMode = FM_FIT;

    /** 尺寸模式名（切换 tip 显示） */
    private String fitModeName() {
        switch (fitMode) {
            case FM_CROP: return "充满";
            case FM_STRETCH: return "拉伸";
            case FM_ORIGINAL: return "原始大小";
            default: return "适应";
        }
    }

    /** TextureView 视频变换（resize_mode=fill：surface 与视图同尺寸全屏、
     *  内容被拉伸，本变换负责完整姿态）：尺寸模式定基准缩放（fit 保比例
     *  留黑边 / crop 等比裁边铺满 / stretch 双轴独立拉满 / original 视频
     *  像素 1:1）→ 乘用户缩放 → pan 后置平移按溢出量钳制。view 全屏：
     *  超出屏幕的部分被裁剪（预期行为，可平移查看） */
    private void applyMatrix() {
        if (videoSurface == null || videoW <= 0 || videoH <= 0
                || videoSurface.getWidth() == 0 || videoSurface.getHeight() == 0) {
            return;
        }
        float tvW = videoSurface.getWidth();
        float tvH = videoSurface.getHeight();
        float vr = videoW / (float) videoH;
        // 视频在视图内的 fit 尺寸（保比例）
        float fitW = Math.min(tvW, tvH * vr);
        float fitH = fitW / vr;
        // 尺寸模式基准缩放
        float sx, sy;
        switch (fitMode) {
            case FM_CROP: {
                // center-crop：fit 尺寸继续等比放大到两轴都铺满（短边贴合、长边裁减）。
                // 等比倍数 c = max(tvW/fitW, tvH/fitH) ≥ 1；矩阵从“被 fill 拉满的
                // surface 内容”出发，先纠回 fit 比例（fitW/tvW、fitH/tvH），
                // 再乘 c。（曾错取 max(fitW/tvW, fitH/tvH)——那是 fit 占视图
                // 比例的 max ≤1，常态退化为 sx=sy=1，与拉伸一模一样）
                float c = Math.max(tvW / fitW, tvH / fitH);
                sx = fitW / tvW * c;
                sy = fitH / tvH * c;
                break;
            }
            case FM_STRETCH:
                sx = 1f; // 双轴独立拉满（画面变形）
                sy = 1f;
                break;
            case FM_ORIGINAL:
                sx = videoW / tvW; // 视频像素 1:1（高清屏上通常小于等于屏）
                sy = videoH / tvH;
                break;
            default:
                sx = fitW / tvW; // 适应：保比例留黑边
                sy = fitH / tvH;
                break;
        }
        sx *= userScale;
        sy *= userScale;
        // 实际显示区超出视图的部分即 pan 可动范围
        float overX = (tvW * sx - tvW) / 2f;
        float overY = (tvH * sy - tvH) / 2f;
        if (overX > 0) {
            panX = Math.max(-overX, Math.min(overX, panX));
        } else {
            panX = 0;
        }
        if (overY > 0) {
            panY = Math.max(-overY, Math.min(overY, panY));
        } else {
            panY = 0;
        }
        Matrix m = new Matrix();
        m.setScale(sx, sy, tvW / 2f, tvH / 2f);
        m.postTranslate(panX, panY);
        videoSurface.setTransform(m);
        videoSurface.invalidate();
    }

    // ==================== 手势 ====================

    private void setupGestures() {
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        // 单击（double-tap 消歧后确认）/ 双击（播放暂停）
        tapDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (suppressNextTap) {
                    // 长按快进刚结束：本次“确认单击”是抬手误报，吞掉
                    suppressNextTap = false;
                    return true;
                }
                // 切换官方控制条（顶栏/手势层由 controller 回调联动）
                if (controllerVisible) {
                    playerView.hideController();
                } else {
                    playerView.showController();
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                playOrPause();
                return true;
            }
        });
        // 双指缩放：连续跟随（0.5x~3x，支持缩小）；抬起时近 1x 磁吸归位
        pinchDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                userScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE,
                        userScale * detector.getScaleFactor()));
                applyMatrix();
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                // 磁吸：抬手时落在 0.94~1.06 带内归 1x 并清平移（精确回位），
                // 明显缩小（<0.94）/放大（>1.06）则保留用户缩放
                if (userScale > 0.94f && userScale < 1.06f) {
                    userScale = 1f;
                    panX = panY = 0;
                    applyMatrix();
                }
            }
        });
        touch.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                tapDetector.onTouchEvent(ev);
                pinchDetector.onTouchEvent(ev);
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = lastX = ev.getX();
                        downY = lastY = ev.getY();
                        gState = GS_NONE;
                        main.removeCallbacks(ffStarter);
                        // 横滑快进起手基准（方向锁定前先记，锁定即用）
                        if (mp != null && prepared) {
                            try {
                                seekStartMs = mp.getCurrentPosition();
                            } catch (Throwable ignored) {
                            }
                        }
                        // 手势起效区限定：避开顶部（系统通知栏下拉区）；
                        // 按住 FF_DELAY_MS 才快进（单击不受干扰），
                        // 滑动/双指/抬手取消
                        if (gestureStartValid(downY)) {
                            main.postDelayed(ffStarter, FF_DELAY_MS);
                        }
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        // 第二指落下：取消长按判定/横滑快进判定，进入缩放。
                        // 平移基准同步重置为双指焦点——不重置的话 lastX 还是
                        // 单指坐标，第一帧 MOVE 的焦点差值（单指点→双指中点
                        // 的一次跳变）会被整段吸进 panX，表现为按下瞬间
                        // 画面先"随机飘移"一段
                        main.removeCallbacks(ffStarter);
                        if (fastForwarding) {
                            stopFastForward();
                        }
                        if (gState == GS_SEEK) {
                            hideTip(); // 快进中途落二指：丢弃预览不 seek
                        }
                        gState = GS_PINCH;
                        lastX = pinchDetector.getFocusX();
                        lastY = pinchDetector.getFocusY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        handleMove(ev);
                        return true;
                    case MotionEvent.ACTION_POINTER_UP:
                        // 双指抬一：缩放/平移随双指手势一起结束（剩余单指
                        // 在 handleMove 里被触点数拦下，不再移位）；基准
                        // 重同步留作再落第二指时防跳变的前置
                        lastX = pinchDetector.getFocusX();
                        lastY = pinchDetector.getFocusY();
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(ffStarter);
                        if (fastForwarding) {
                            stopFastForward();
                            suppressNextTap = true; // 长按后的确认单击吞掉
                        }
                        // 横滑快进收尾：一次性跳到预览目标（B站同交互：扫到哪
                        // 跳到哪）；CANCEL 系统中断不执行
                        if (gState == GS_SEEK) {
                            if (ev.getActionMasked() == MotionEvent.ACTION_UP
                                    && mp != null && prepared
                                    && seekTargetMs >= 0) {
                                try {
                                    mp.seekTo(seekTargetMs);
                                } catch (Throwable ignored) {
                                }
                            }
                            hideTip();
                        }
                        // 抬手校准：音量 float 跟随值与系统实际对齐
                        //（防 ROM clamp 造成的漂移）
                        if (gState == GS_VOL && audioManager != null) {
                            try {
                                int real = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                                volRaw = real;
                                volSet = real;
                            } catch (Throwable ignored) {
                            }
                        }
                        gState = GS_NONE;
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    /** 手势起效区判定：y 需在顶部 8% 与底部 95% 之间——顶部让给系统下拉通知栏；
     *  单击/双击不受此限制（不动不影响，滑动才需要避开） */
    private boolean gestureStartValid(float y) {
        float h = playerView.getHeight() == 0 ? 1f : playerView.getHeight();
        return y > h * 0.08f && y < h * 0.95f;
    }

    private void handleMove(MotionEvent ev) {
        if (gState == GS_PINCH) {
            // 双指都在：缩放由 onScale 处理；焦点位移即平移（B站式：双指
            // 拖动随手移动画面）。抬一指后（触点数<2）平移随双指手势一起
            // 结束。applyMatrix 对 pan 有溢出钳制：未放大时平移自动归零
            // 不露黑边
            if (ev.getPointerCount() < 2) {
                return;
            }
            float fx = pinchDetector.getFocusX();
            float fy = pinchDetector.getFocusY();
            panX += fx - lastX;
            panY += fy - lastY;
            lastX = fx;
            lastY = fy;
            applyMatrix();
            return;
        }
        if (gState == GS_FF) {
            lastX = ev.getX();
            lastY = ev.getY();
            return;
        }
        float dx = ev.getX() - downX;
        float dy = ev.getY() - downY;
        if (gState == GS_NONE) {
            if (Math.abs(dx) < touchSlop && Math.abs(dy) < touchSlop) {
                return;
            }
            // 判定滑动方向后锁定手势；移动即取消长按判定
            main.removeCallbacks(ffStarter);
            // 起点在手势区外（顶部）：不进入滑动手势（让位系统下拉）
            if (!gestureStartValid(downY)) {
                return;
            }
            if (Math.abs(dx) > Math.abs(dy)) {
                // 横向主导：快进/快退（起手基准在 ACTION_DOWN 已记）。
                // 放大态也不再让位：单指永不移动画面（画面平移只认双指，
                // B站同语义；旧版曾按 userScale>1.02 进单指平移，已删）
                gState = GS_SEEK;
                if (mp != null && prepared) {
                    try {
                        seekStartMs = mp.getCurrentPosition();
                    } catch (Throwable ignored) {
                    }
                }
            } else if (downX < playerView.getWidth() / 2f) {
                gState = GS_BRIGHT;
            } else {
                gState = GS_VOL;
            }
        }
        float moveY = ev.getY() - lastY;
        switch (gState) {
            case GS_SEEK:
                updateSeekPreview(dx);
                break;
            case GS_BRIGHT:
                adjustBrightness(moveY, playerView.getHeight());
                break;
            case GS_VOL:
                adjustVolume(moveY, playerView.getHeight());
                break;
            default:
                break;
        }
        lastX = ev.getX();
        lastY = ev.getY();
    }

    /** 横滑快进目标计算与预览：x 位移相对全屏宽折算时间（全屏=±90 秒），
     *  钳在 [0, 时长]；tip 粘性显示「快进/快退 目标时间（±秒）」 */
    private void updateSeekPreview(float dxFromDown) {
        if (mp == null || !prepared) {
            return;
        }
        float w = playerView.getWidth() == 0 ? 1f : playerView.getWidth();
        long delta = (long) (dxFromDown / w * SEEK_RANGE_MS);
        long target = seekStartMs + delta;
        if (target < 0) {
            target = 0;
        }
        long dur = mp.getDuration();
        if (dur > 0 && target > dur) {
            target = dur;
        }
        seekTargetMs = target;
        long adjDelta = target - seekStartMs; // 钳制后再算实际可跳量
        String dir = adjDelta >= 0 ? "快进" : "快退";
        showTip(dir + " " + fmtMs(target) + "（" + (adjDelta >= 0 ? "+" : "-")
                + Math.abs(adjDelta) / 1000L + "秒）", true);
    }

    /** 毫秒 → m:ss 文案（时长不足 1 分钟也补零） */
    private static String fmtMs(long ms) {
        long s = Math.max(0, ms) / 1000L;
        return s / 60L + ":" + String.format(java.util.Locale.CHINA, "%02d", s % 60L);
    }

    /** 停止倍速：恢复 1x */
    private void stopFastForward() {
        fastForwarding = false;
        if (mp != null && prepared) {
            try {
                mp.setPlaybackSpeed(baseSpeed); // 抬手回基准速度（非硬编 1x）
            } catch (Throwable ignored) {
            }
        }
        hideTip();
    }

    /** 左半区上下滑：屏幕亮度（3/4 屏行程=全量程；惰性读系统当前值起步）
     *  原 1/2 屏行程太快（手指稍滑就拉满），改为 3/4 屏——行程充裕手感细 */
    private void adjustBrightness(float dy, float viewH) {
        if (brightValue < 0) {
            try {
                int sys = Settings.System.getInt(getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS);
                brightValue = Math.max(0.02f, Math.min(1f, sys / 255f));
            } catch (Throwable e) {
                brightValue = 0.5f;
            }
        }
        brightValue += -(dy / (viewH * 0.75f));
        brightValue = Math.max(0.02f, Math.min(1f, brightValue));
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = brightValue;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
        showTip("亮度 " + Math.round(brightValue * 100) + "%", false);
    }

    /** 右半区上下滑：媒体音量——3/4 屏行程=全量程（一格 = 3/4 屏高/最大格数，
     *  即系统音量的一格；本机 160 档≈0.6% 粒度）。float 跟随值连续累积（防小位移
     *  丢格），仅整步变化时才写系统（setStreamVolume 系统调用不便宜，每帧写是
     *  卡顿根源）；tip 跟手指连续位置（步进与系统粒度一致，无“变而不响”错位）；
     *  抬手（ACTION_UP）一次性读回校准 */
    private void adjustVolume(float dy, float viewH) {
        if (audioManager == null || volumeMax <= 0) {
            return;
        }
        if (volRaw < 0) {
            try {
                volRaw = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                volSet = (int) volRaw;
            } catch (Throwable e) {
                volRaw = 0;
                volSet = 0;
            }
        }
        volRaw += -(dy / (viewH * 0.75f)) * volumeMax;
        volRaw = Math.max(0, Math.min(volumeMax, volRaw));
        // 仅整步变化落系统（一帧内多次小位移只写一次）
        int target = Math.round(volRaw);
        if (target != volSet) {
            volSet = target;
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            } catch (Throwable ignored) {
            }
        }
        // tip 跟手指连续位置（float 值，0.6% 步进——160 档系统下与整格几乎无差，
        //  显示平滑；系统格在跨格瞬间跟上，不存在“变而不响”的明显错位）
        showTip("音量 " + Math.round(volRaw * 100f / volumeMax) + "%", false);
    }

    // ==================== 提示浮层 ====================

    private final Runnable tipHider = new Runnable() {
        @Override
        public void run() {
            tipTv.setVisibility(View.GONE);
        }
    };

    private void showTip(String text, boolean sticky) {
        tipTv.setText(text);
        tipTv.setVisibility(View.VISIBLE);
        main.removeCallbacks(tipHider);
        if (!sticky) {
            main.postDelayed(tipHider, TIP_HIDE_MS);
        }
    }

    private void hideTip() {
        main.removeCallbacks(tipHider);
        tipTv.setVisibility(View.GONE);
    }

    // ==================== 顶部与控制器 ====================

    private void setupControls() {
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        // 播放参数（设置页可配）：长按倍速、快进/快退单步时长
        android.content.SharedPreferences prefs =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        float cfgSpeed = prefs.getFloat(MusicService.KEY_VIDEO_FF_SPEED, 3f);
        if (cfgSpeed >= 2f) {
            ffSpeed = cfgSpeed;
        }
        int sec = prefs.getInt(MusicService.KEY_VIDEO_SEEK_SEC, 10);
        if (sec >= 1) {
            seekStepMs = sec * 1000;
        }

        // 官方设置菜单无法扩展自定义项（1.11 无公开钩子，反编译确认）：
        // 齿轮点击接管为自研菜单（轨道名取官方 DefaultTrackNameProvider）
        View gear = findViewById(androidx.media3.ui.R.id.exo_settings);
        if (gear != null) {
            gear.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showVideoSettings();
                }
            });
        }

        // 画面尺寸循环切换：适应→充满→拉伸→原始大小（复位缩放平移，
        // tip 提示当前档；双指缩放/平移在任何档位上仍可叠加）
        findViewById(R.id.video_ctrl_fitmode).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fitMode = (fitMode + 1) % 4;
                userScale = 1f;
                panX = panY = 0;
                applyMatrix();
                showTip("画面：" + fitModeName(), false);
            }
        });
        volumeMax = audioManager != null
                ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 0;

        findViewById(R.id.video_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        // 控制条顶部栏与手势层跟随官方控制条显隐：控制条显示时顶部栏同显、
        // 手势层让位（控制器接管触摸，点空白由官方 hide_on_touch 收起）；
        // 隐藏时手势层全屏接管（顶部栏同步隐藏，沉浸观看）
        playerView.setControllerVisibilityListener(new PlayerView.ControllerVisibilityListener() {
            @Override
            public void onVisibilityChanged(int visibility) {
                controllerVisible = visibility == View.VISIBLE;
                topBar.setVisibility(visibility);
                touch.setVisibility(controllerVisible ? View.GONE : View.VISIBLE);
            }
        });

        // 上一个/下一个（自研按钮：循环队列，不用官方 seekToPrev/Next 的
        // 单队列禁用逻辑）
        findViewById(R.id.video_ctrl_prev).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                failCount = 0;
                step(-1);
            }
        });
        findViewById(R.id.video_ctrl_next).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                failCount = 0;
                step(1);
            }
        });

        // 播放暂停（自研按钮：图标切换由 onPlayWhenReadyChanged 驱动）
        playIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                playOrPause();
            }
        });

        // 画质：自研清晰度单选列表（点选即生效；多码率流才显示按钮）
        qualityBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mp == null) {
                    return;
                }
                pickTracks(C.TRACK_TYPE_VIDEO, "画质");
            }
        });

        // 小窗播放（控制条右下按钮）：系统画中画，详见 enterPipMode
        findViewById(R.id.video_ctrl_pip).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                enterPipMode();
            }
        });

        // 截图（单帧导出，控制条相机钮）：详见 captureFrame
        findViewById(R.id.video_ctrl_screenshot).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                captureFrame();
            }
        });

        // 横竖屏切换：切换后锁定手动选择（视频尺寸不再改向），换视频后恢复自动
        fullscreenBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                manualOrientation = true;
                boolean toLand = !isLandscapeNow();
                setRequestedOrientation(toLand
                        ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                updateFullscreenIcon();
            }
        });
        updateFullscreenIcon();
    }

    // ==================== 播放页设置菜单（齿轮入口） ====================

    /** 子选项选择回调 */
    private interface ChoiceSink {
        void onPick(int index);
    }

    /** 小窗播放（系统画中画）：画面悬浮其他应用之上继续播，不受视频页
     *  退后台暂停逻辑影响。进入前解除传感器方向锁（锁定向进不去）；
     *  窗口比例按视频宽高比请系统给最贴合尺寸（超限比例退回默认窗口）。
     *  退出（点全屏/关闭）时按进入前方向恢复 */
    private void enterPipMode() {
        if (Build.VERSION.SDK_INT < 26 || isFinishing()) {
            if (Build.VERSION.SDK_INT < 26) {
                Toast.makeText(this, "当前系统不支持小窗播放", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        pipRequest = true; // 豁免其后首个 onPause 的暂停（时序见字段注释）
        try {
            prevOrientation = getRequestedOrientation();
            // 解除 sensor 方向锁：锁定的活动无法进入画中画
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            try {
                Rational ar = videoW > 0 && videoH > 0
                        ? new Rational(videoW, videoH) : null;
                PictureInPictureParams p = ar != null
                        ? new PictureInPictureParams.Builder().setAspectRatio(ar).build()
                        : new PictureInPictureParams.Builder().build();
                lastPipRatio = ar; // 防抖基准：小窗中仅比例变化才再推送
                currentVideoRatio = ar;
                enterPictureInPictureMode(p);
            } catch (IllegalArgumentException e) {
                // 宽高比超出系统窗口比范围：退回默认窗口比重试
                lastPipRatio = null; // 用了系统默认比例：防抖基准清空待修正
                enterPictureInPictureMode(new PictureInPictureParams.Builder().build());
            }
        } catch (Throwable t) {
            // 设备禁用画中画等：恢复方向，同时解除 onPause 豁免防误放行
            pipRequest = false;
            if (prevOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                setRequestedOrientation(prevOrientation);
            }
            Toast.makeText(this, "当前不支持小窗播放", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPip, newConfig);
        inPip = isInPip;
        pipRequest = false; // 转换已落地，豁免标识交给 inPip
        if (isInPip) {
            // 小窗只留画面：顶栏/手势层隐藏，控制条必须藏，手势缩放归位。
            // 即刻存档（周期存档链由 onPlayWhenReadyChanged(true) 统一驱动，
            // 与小窗与否无关）
            playerView.hideController();
            topBar.setVisibility(View.GONE);
            touch.setVisibility(View.GONE);
            userScale = 1f;
            panX = panY = 0;
            applyMatrix();
            if (mp != null && prepared && !videos.isEmpty()) {
                try {
                    // 小窗在播（存档播放意图=续播）：X 掉/收起后不存（见 onStop）
                    saveRestoreState(mp.getCurrentPosition(), true);
                } catch (Throwable ignored) {
                }
            }
            } else {
                // 回全屏：恢复 UI，手势层重新接管（周期存档链继续跑）；
                // 方向决策：用户手动锁定过 → 恢复锁定方向（尊重用户）；
                // 否则跟随小窗里最后播放的视频
                //（小窗中换到横屏视频 → 退出即横屏；未换视频时与旧逻辑等效，
                // 因为进入前的方向本就跟随视频）；尺寸未知才退回进入前方向
                topBar.setVisibility(View.VISIBLE);
                touch.setVisibility(View.VISIBLE);
                if (manualOrientation && prevOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                    setRequestedOrientation(prevOrientation);
                } else if (videoW > 0 && videoH > 0) {
                    setRequestedOrientation(videoW >= videoH
                            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                } else if (prevOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                    setRequestedOrientation(prevOrientation);
                }
                applyMatrix();
            }
            // 小窗 → 非小窗：标记“未回全屏”（X 掉/系统收起），onResume 清零，
            // onStop 消费（撤通知归还音系）
            pipToBackground = !isInPip;
    }

    /** 视频播放页设置菜单（齿轮已被本菜单接管——官方设置弹窗无扩展钩子，
     *  反编译确认；不接管则快进时长/长按倍速无处安放）：保留播放速度；
     *  音轨/字幕已删（控制条有官方独立按钮 exo_audio_track/exo_subtitle）；
     *  音效与设置页同一弹窗（音乐/视频共用一套设置）。
     *  恒深主题（Dark）：页面底恒纯黑，浅色模式下白弹窗与背景不搭 */
    private void showVideoSettings() {
        if (isFinishing()) {
            return;
        }
        new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark)
                .setTitle("播放设置")
                .setItems(new String[]{"播放速度", "快进/快退时长", "长按倍速",
                                "视频信息", "音效"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    pickSpeed();
                                } else if (which == 1) {
                                    pickSeekStep();
                                } else if (which == 2) {
                                    pickFfSpeed();
                                } else if (which == 3) {
                                    showVideoInfo();
                                } else {
                                    AudioFxDialog.show(VideoPlayerActivity.this, true);
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 单帧导出（截图）：TextureView 抓 surface 缓冲的原始视频帧，
     *  29+ 走 MediaStore 入相册 Pictures/AndroidMusicPlayer（免权限），
     *  <29 落应用外部私有目录。
     *  比例修复：getBitmap 无参版本输出 view 尺寸位图（resize_mode=fill
     *  下 surface 全屏），原始帧被拉伸成 view 比例——竖屏里 16:9 片截出
     *  竖长条；getBitmap(bmp) 指定输出尺寸为视频显示分辨率（videoW/H
     *  已并入像素宽高比），帧按原始比例拷出，缩放/平移/尺寸模式/黑边
     *  均不污染导出（B站同语义：截图=完整原始画面） */
    private void captureFrame() {
        if (isFinishing() || mp == null || !prepared || videos.isEmpty()) {
            return;
        }
        TextureView surface = videoSurface;
        if (surface == null && playerView != null) {
            surface = findTextureView(playerView); // 渲染面未挂上时兜底再找一次
        }
        if (surface == null || surface.getWidth() == 0) {
            Toast.makeText(this, "画面未就绪，稍后再试", Toast.LENGTH_SHORT).show();
            return;
        }
        final Bitmap bmp;
        try {
            if (videoW > 0 && videoH > 0) {
                // 关键：输出尺寸=视频原始显示分辨率，surface 内容（原始帧）
                // 按此比例拷贝，比例正确
                bmp = surface.getBitmap(Bitmap.createBitmap(videoW, videoH,
                        Bitmap.Config.ARGB_8888));
            } else {
                bmp = surface.getBitmap(); // 尺寸未知的极端兜底（可能拉伸）
            }
        } catch (Throwable t) {
            Toast.makeText(this, "截图失败", Toast.LENGTH_SHORT).show();
            return;
        }
        if (bmp == null) {
            Toast.makeText(this, "截图失败", Toast.LENGTH_SHORT).show();
            return;
        }
        // 文件名：标题_yyyyMMdd_HHmmss；非法字符清洗
        String name = videos.get(index).title == null ? "视频" : videos.get(index).title;
        java.text.SimpleDateFormat df =
                new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.CHINA);
        String fileBase = (name + "_" + df.format(new java.util.Date()))
                .replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                String saved = null;
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        android.content.ContentValues cv = new android.content.ContentValues();
                        cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                                fileBase + ".png");
                        cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
                        cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                                android.os.Environment.DIRECTORY_PICTURES + "/AndroidMusicPlayer");
                        android.net.Uri uri = getContentResolver().insert(
                                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                        if (uri != null) {
                            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null && bmp.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                                    saved = "Pictures/AndroidMusicPlayer/" + fileBase + ".png";
                                } else if (os != null) {
                                    getContentResolver().delete(uri, null, null); // 写失败不残留空记录
                                }
                            }
                        }
                    } else {
                        File dir = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
                        File f = new File(dir, fileBase + ".png");
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
                            if (bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                                saved = f.getAbsolutePath();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    bmp.recycle();
                }
                final String ok = saved;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ok != null) {
                            Toast.makeText(VideoPlayerActivity.this,
                                    "已保存：" + ok, Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(VideoPlayerActivity.this,
                                    "截图保存失败", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
    }

    /** 视频信息弹窗：分辨率/帧率/码率/编码/音频/时长（Format 读不到的
     *  项自动略过；格式元数据缺失在本地文件/部分 http 源上常见） */
    private void showVideoInfo() {
        if (isFinishing()) {
            return;
        }
        if (mp == null || !prepared || videos.isEmpty()) {
            Toast.makeText(this, "画面未就绪，稍后再试", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        String title = videos.get(index).title;
        if (title != null && !title.trim().isEmpty()) {
            sb.append(title).append("\n\n");
        }
        // 分辨率：显示分辨率（pixelWidthHeightRatio 已并入 videoW）
        if (videoW > 0 && videoH > 0) {
            sb.append("分辨率：").append(videoW).append("×").append(videoH).append("\n");
        }
        try {
            androidx.media3.common.Format vf = mp.getVideoFormat();
            if (vf != null) {
                if (vf.frameRate > 0) {
                    sb.append("帧率：").append(Math.round(vf.frameRate)).append(" fps\n");
                }
                if (vf.bitrate > 0) {
                    sb.append("视频码率：").append(bitrateText(vf.bitrate)).append("\n");
                }
                String cn = codecName(vf.sampleMimeType);
                if (cn != null) {
                    sb.append("视频编码：").append(cn).append("\n");
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            androidx.media3.common.Format af = mp.getAudioFormat();
            if (af != null) {
                String cn = codecName(af.sampleMimeType);
                if (cn != null) {
                    sb.append("音频编码：").append(cn).append("\n");
                }
                if (af.sampleRate > 0) {
                    sb.append("采样率：").append(af.sampleRate / 1000).append(" kHz\n");
                }
                if (af.channelCount > 0) {
                    sb.append("声道：").append(af.channelCount == 1 ? "单声道"
                            : af.channelCount == 2 ? "立体声" : af.channelCount + " 声道").append("\n");
                }
                if (af.bitrate > 0) {
                    sb.append("音频码率：").append(bitrateText(af.bitrate)).append("\n");
                }
            }
        } catch (Throwable ignored) {
        }
        long dur = mp.getDuration();
        if (dur > 0) {
            sb.append("时长：").append(fmtMs(dur)).append("\n");
        }
        Uri uri = videos.get(index).uri;
        if (uri != null && "content".equals(uri.getScheme())) {
            try (android.database.Cursor c = getContentResolver()
                    .query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int si = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                    if (si >= 0 && !c.isNull(si)) {
                        long size = c.getLong(si);
                        if (size > 0) {
                            sb.append("文件大小：").append(sizeText(size)).append("\n");
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (sb.length() == 0) {
            sb.append("暂无信息");
        }
        new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark)
                .setTitle("视频信息")
                .setMessage(sb.toString().trim())
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 码率文案：bps → Kbps/Mbps（保留两位有意义小数） */
    private static String bitrateText(long bps) {
        if (bps >= 1_000_000) {
            return String.format(java.util.Locale.CHINA, "%.2f Mbps", bps / 1_000_000f);
        }
        return Math.round(bps / 1000f) + " Kbps";
    }

    /** 文件大小文案：B → KB/MB/GB */
    private static String sizeText(long bytes) {
        if (bytes >= 1L << 30) {
            return String.format(java.util.Locale.CHINA, "%.2f GB", bytes / 1073741824f);
        }
        if (bytes >= 1L << 20) {
            return String.format(java.util.Locale.CHINA, "%.1f MB", bytes / 1048576f);
        }
        return Math.round(bytes / 1024f) + " KB";
    }

    /** sampleMimeType → 常见编码名（前缀匹配，未收录返回 null 不占行） */
    private static String codecName(String mime) {
        if (mime == null) {
            return null;
        }
        String m = mime.toLowerCase(java.util.Locale.ROOT);
        if (m.startsWith("video/")) {
            String c = m.substring("video/".length());
            switch (c) {
                case "avc": return "H.264/AVC";
                case "hevc": return "H.265/HEVC";
                case "av01": return "AV1";
                case "x-vnd.on2.vp9": return "VP9";
                case "dolby-vision": return "杜比视界";
                case "mp4v-es": return "MPEG-4 Visual";
                case "mpeg2": return "MPEG-2";
                case "rv40": return "RealVideo";
                case "wmv3": return "WMV9";
                case "flv1": return "Flash Video";
                default: return c.toUpperCase(java.util.Locale.ROOT);
            }
        }
        if (m.startsWith("audio/")) {
            String c = m.substring("audio/".length());
            switch (c) {
                case "mp4a-latm": case "mp4a": return "AAC";
                case "opus": return "Opus";
                case "ac-3": return "AC-3（杜比数字）";
                case "ec-3": return "E-AC-3（杜比数字+）";
                case "dts": return "DTS";
                case "dtshd": return "DTS-HD";
                case "vorbis": return "Vorbis";
                case "mpeg": case "mp3": return "MP3";
                case "amr-wb": return "AMR-WB";
                case "flac": return "FLAC";
                default: return c.toUpperCase(java.util.Locale.ROOT);
            }
        }
        return null;
    }

    /** 播放速度（会话内有效；长按快进结束回到此基准值）。
     *  同步链：官方弹窗/其他改速经 onPlaybackParametersChanged 回写 baseSpeed */
    private void pickSpeed() {
        final float[] speeds = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
        float cur = 1f;
        if (mp != null) {
            try {
                cur = mp.getPlaybackParameters().speed;
            } catch (Throwable ignored) {
            }
        }
        int sel = -1;
        String[] names = new String[speeds.length];
        for (int i = 0; i < speeds.length; i++) {
            names[i] = speedText(speeds[i]) + " 倍速";
            if (speeds[i] == cur) {
                sel = i;
            }
        }
        if (mp == null) {
            return;
        }
        showChoiceDialog("播放速度", names, sel,
                new ChoiceSink() {
                    @Override
                    public void onPick(int index) {
                        baseSpeed = speeds[index];
                        if (mp != null) {
                            try {
                                if (!fastForwarding) {
                                    mp.setPlaybackSpeed(baseSpeed);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
    }

    /** 快进/快退单步时长（持久化；当前播放器即时生效） */
    private void pickSeekStep() {
        final int[] secs = {5, 10, 15, 30, 60};
        int cur = seekStepMs / 1000;
        int sel = -1;
        String[] names = new String[secs.length];
        for (int i = 0; i < secs.length; i++) {
            names[i] = secs[i] + " 秒";
            if (secs[i] == cur) {
                sel = i;
            }
        }
        showChoiceDialog("快进/快退时长", names, sel,
                new ChoiceSink() {
                    @Override
                    public void onPick(int index) {
                        seekStepMs = secs[index] * 1000;
                        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                                .edit().putInt(MusicService.KEY_VIDEO_SEEK_SEC, secs[index]).apply();
                        if (mp != null) {
                            try {
                                mp.setSeekBackIncrementMs(seekStepMs);
                                mp.setSeekForwardIncrementMs(seekStepMs);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
    }

    /** 长按倍速（持久化；立即生效于下一次长按） */
    private void pickFfSpeed() {
        final float[] speeds = {2f, 2.5f, 3f, 4f};
        int sel = -1;
        String[] names = new String[speeds.length];
        for (int i = 0; i < speeds.length; i++) {
            names[i] = speedText(speeds[i]) + " 倍速";
            if (speeds[i] == ffSpeed) {
                sel = i;
            }
        }
        showChoiceDialog("长按倍速", names, sel,
                new ChoiceSink() {
                    @Override
                    public void onPick(int index) {
                        ffSpeed = speeds[index];
                        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                                .edit().putFloat(MusicService.KEY_VIDEO_FF_SPEED, ffSpeed).apply();
                    }
                });
    }

    /** 轨道条目：所属组 + 组内下标（TrackSelectionOverride 定位所需） */
    private static final class TrackEntry {
        final Tracks.Group group;
        final int indexInGroup;

        TrackEntry(Tracks.Group group, int indexInGroup) {
            this.group = group;
            this.indexInGroup = indexInGroup;
        }
    }

    /** 音轨/字幕选择（自研单选列表：点选即生效并关闭、取消按钮红色——
     *  与播放设置其他项同一交互同一弹窗；官方 TrackSelectionDialogBuilder
     *  是模型弹窗（选完需点确定）且不带应用主题，两者都套不进现有交互）。
     *  轨道名沿用官方 DefaultTrackNameProvider（语言/声道标签命名） */
    private void pickTracks(final int trackType, String title) {
        if (mp == null || isFinishing()) {
            return;
        }
        try {
            Tracks tracks = mp.getCurrentTracks();
            androidx.media3.ui.TrackNameProvider namer =
                    new androidx.media3.ui.DefaultTrackNameProvider(getResources());
            final List<TrackEntry> entries = new ArrayList<>();
            List<String> names = new ArrayList<>();
            int selected = -1;
            final boolean isText = trackType == C.TRACK_TYPE_TEXT;
            if (isText) {
                names.add("关");
                if (mp.getTrackSelectionParameters().disabledTrackTypes
                        .contains(C.TRACK_TYPE_TEXT)) {
                    selected = 0;
                }
            }
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != trackType) {
                    continue;
                }
                for (int t = 0; t < g.getMediaTrackGroup().length; t++) {
                    if (!g.isTrackSupported(t)) {
                        continue;
                    }
                    if (g.isTrackSelected(t)) {
                        selected = names.size();
                    }
                    entries.add(new TrackEntry(g, t));
                    names.add(namer.getTrackName(g.getTrackFormat(t)));
                }
            }
            if (entries.isEmpty()) {
                showTip(isText ? "无字幕可选" : "无音轨可选", false);
                return;
            }
            final int off = isText ? 1 : 0; // 字幕列表首位是"关"
            showChoiceDialog(title, names.toArray(new String[0]), selected,
                    new ChoiceSink() {
                        @Override
                        public void onPick(int index) {
                            applyTrack(trackType, entries, off, index);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /** 应用轨道选择（点选即生效） */
    private void applyTrack(int trackType, List<TrackEntry> entries, int off, int index) {
        if (mp == null) {
            return;
        }
        try {
            TrackSelectionParameters.Builder b =
                    mp.getTrackSelectionParameters().buildUpon();
            b.clearOverridesOfType(trackType);
            if (trackType == C.TRACK_TYPE_TEXT && index == 0) {
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true); // 关：禁用字幕轨
            } else {
                TrackEntry e = entries.get(index - off);
                b.setTrackTypeDisabled(trackType, false);
                b.addOverride(new TrackSelectionOverride(
                        e.group.getMediaTrackGroup(), e.indexInGroup));
            }
            mp.setTrackSelectionParameters(b.build());
        } catch (Throwable ignored) {
        }
    }

    /** 通用单选弹窗：选中项打勾、点选即存并关。恒深主题（Dark）
     *  ——页面底恒纯黑，浅色模式下白弹窗与背景不搭（同播放设置菜单） */
    private void showChoiceDialog(String title, String[] names, int selected,
                                  final ChoiceSink sink) {
        new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark)
                .setTitle(title)
                .setSingleChoiceItems(names, selected,
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                sink.onPick(which);
                                d.dismiss();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 速度文案（去尾零：1.0→1、2.5→2.5） */
    private static String speedText(float v) {
        return v % 1f == 0 ? String.valueOf((int) v) : String.valueOf(v);
    }

    /** 横竖屏按钮图标：竖屏显示「进入全屏」、横屏显示「退出全屏」 */
    private void updateFullscreenIcon() {
        if (fullscreenBtn != null) {
            fullscreenBtn.setImageResource(isLandscapeNow()
                    ? androidx.media3.ui.R.drawable.exo_icon_fullscreen_exit
                    : androidx.media3.ui.R.drawable.exo_icon_fullscreen_enter);
        }
    }

    // ==================== 沉浸与生命周期 ====================

    /** 竖屏横屏统一沉浸：状态栏/导航栏隐藏（粘性，上滑临时呼出） */
    private void applySystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        applyTopBarInsets();
    }

    /** 顶栏位置（对齐音乐播放页 applyBackButtonInset 同口径）：
     *  竖屏：顶距 = 状态栏高度+12dp（音乐播放页返回键的绝对屏幕位置；
     *   本页沉浸式隐藏状态栏后同值即同视觉位）；返回键 24dp/距左 20dp（XML）
     *  横屏：顶距 0。横竖均无独立背景：控制条显隐带整屏蒙版，顶栏
     *  再叠自背景会一条黑横在画面上（旧横屏 60% 黑已按要求去除） */
    private void applyTopBarInsets() {
        int sbh = 0;
        int rid = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (rid > 0) {
            sbh = getResources().getDimensionPixelSize(rid);
        }
        float density = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) topBar.getLayoutParams();
        lp.topMargin = isLandscapeNow() ? 0 : sbh + (int) (12 * density);
        topBar.setLayoutParams(lp);
        topBar.setBackgroundColor(0x00000000);
    }

    private boolean isLandscapeNow() {
        return getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 弹窗/切后台回来系统可能清掉沉浸标志，重新挂上
        if (hasFocus) {
            applySystemUi();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemUi();
        applyMatrix(); // 旋转换尺寸：重算 fit/缩放/平移
        updateFullscreenIcon(); // 方向变了：横竖屏按钮图标换向
        updateNavMargins(); // 竖横屏间距切换
        // 溢出折叠零干预：官方 onLayoutWidthChanged 按宽度自动把 basic
        // 前缀（画质/画面尺寸/小窗）折进溢出行/搬回，手动 reparent 会与
        // 官方机制互踩（折叠钮错位、点击失灵），已全部删除
    }

    @Override
    protected void onStart() {
        super.onStart();
        uiStarted = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到前台就不是 X 掉路径：清“小窗后进后台”标记
        pipToBackground = false;
        // 通知本体拉回：转场中被兜底暂停的（systemPaused）按“点通知=
        // 想看”恢复播放（哔哩哔哩/YouTube 同语义）；用户手动暂停不
        // 恢复；播完处置态（ENDED）不自动重播。恢复后图标/亮屏/通知
        // 重挂由 onPlayWhenReadyChanged 驱动，无需另刷
        if (resumeFromNotification) {
            resumeFromNotification = false;
            if (systemPaused && mp != null && prepared
                    && !mp.getPlayWhenReady()
                    && mp.getPlaybackState() != Player.STATE_ENDED) {
                try {
                    // 双声防御：后台期间音乐被手动播放过则先让位（与起播同语义）
                    startService(new Intent(this, MusicService.class)
                            .setAction(MusicService.ACTION_VIDEO_PAUSE));
                } catch (Throwable ignored) {
                }
                try {
                    mp.setPlayWhenReady(true);
                } catch (Throwable ignored) {
                }
                // 同步先刷图标/亮屏：setPlayWhenReady 的 listener 回调是异步
                // post 的（慢一拍），不刷的话回前台瞬间控制条闪现暂停前的
                // “播放三角”（视频实际已在续播，按钮状态对不上）——
                // getPlayWhenReady 是同步读，此处已为 true
                updatePlayIcon();
                updateKeepScreenOn();
            }
        }
    }

    /** 不可见即停播的兜底（X 掉小窗的根治点）：进 PiP 时 onPause 已被
     *  豁免过一次，X 掉窗口后部分 ROM 只移 task 不 finish——Activity
     *  已是 paused 态收不到第二次 onPause，唯一可靠停播点就是本回调。
     *  X 掉路径（pipToBackground 为真）同时关视频会话：撤 101 通知 +
     *  归还音乐通知（通知同步）；正常 Home 退后台保留通知（可从通知
     *  恢复）。回全屏先 resume 清零不受影响；finish 后 releasePlayer
     *  接手 */
    @Override
    protected void onStop() {
        super.onStop();
        uiStarted = false;
        boolean closedByPipClose = pipToBackground;
        if (pipToBackground) {
            pipToBackground = false;
            if (musicSvcBound && musicSvc != null) {
                try {
                    musicSvc.closeVideoSession();
                } catch (Throwable ignored) {
                }
            }
        }
        if (fastForwarding) {
            stopFastForward();
        }
        // 退后台停周期存档链（暂停后位置不变，档案已新；回前台恢复
        // 播放时 onPlayWhenReadyChanged 重启链）
        main.removeCallbacks(pipSaver);
        if (mp != null && prepared) {
            // 播放意图 = 「当前在播」或「onPause 刚被兜底暂停」（systemPaused
            // 由 onPause/onStop 置位、恢复播放时清零）——后者在 onPause 先行
            // 暂停后 playWhenReady 已为 false，不并上会把手动暂停与退后台
            // 暂停混为一谈，点通知重建后视频不再自动续播
            boolean wasPlaying = mp.getPlayWhenReady() || systemPaused;
            try {
                if (wasPlaying) {
                    mp.pause(); // 隐藏实例不允许继续出声（不做后台播）
                    systemPaused = true; // 兜底暂停：通知拉回时自动恢复
                }
            } catch (Throwable ignored) {
            }
            // 存档（通知点击冷启动恢复用）：X掉/系统收起小窗不存——
            // 用户已明确结束本次视频会话，恢复会复活已丢弃的播放
            if (!closedByPipClose) {
                try {
                    saveRestoreState(mp.getCurrentPosition(), wasPlaying);
                } catch (Throwable ignored) {
                }
            }
        } else if (!closedByPipClose && !videos.isEmpty()) {
            // 未 prepare（起播失败等）也存队列：恢复到列表而非不可用
            saveRestoreState(0, false);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 小窗播放继续（进入时序在 onPipModeChanged 前后均兼容，见字段注释）
        if (pipRequest || inPip) {
            pipRequest = false;
            return;
        }
        if (fastForwarding) {
            stopFastForward();
        }
        if (mp != null && prepared) {
            try {
                if (mp.getPlayWhenReady()) {
                    mp.pause(); // 退后台暂停（不做后台播）
                    systemPaused = true; // 兜底暂停：通知拉回时自动恢复
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 视频 player 的会话桥在 MusicService（通知/锁屏控制转发进来） */
    private MusicService musicSvc;
    private boolean musicSvcBound = false;
    private final ServiceConnection musicSvcConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicSvc = ((MusicService.LocalBinder) service).getService();
            musicSvcBound = true;
            // 会话挂接当前 player（openVideoSession 幂等：内部先关旧的）
            if (mp != null && !isFinishing()) {
                musicSvc.openVideoSession(mp);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            musicSvc = null;
            musicSvcBound = false;
        }
    };

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 结束视频通知会话并归还音乐通知；解绑
        if (musicSvcBound) {
            try {
                if (musicSvc != null) {
                    musicSvc.closeVideoSession();
                }
                unbindService(musicSvcConn);
            } catch (Throwable ignored) {
            }
            musicSvcBound = false;
            musicSvc = null;
        }
        main.removeCallbacks(tipHider);
        main.removeCallbacks(ffStarter);
        main.removeCallbacks(pipSaver);
        releasePlayer();
        // 视频链音效随链路销毁（效果实例挂在 audioSession 上，会话死即失效）
        AudioFxManager.get(this).detach(AudioFxManager.ROLE_VIDEO);
        // 正常退出（用户主动关页：back/X 掉走 finish）：清恢复档案，
        // 通知点击不再复活已关闭的播放；系统回收（isFinishing=false）保留。
        // 用 commit 同步落盘：清档后若走"外部独占 task 结束进程"路径，
        // 立即杀进程不等 apply 异步刷盘（否则档案可能残留、下次点通知
        // 复活已结束的播放）
        if (isFinishing()) {
            // 正常退出（用户主动关页：back/X 掉走 finish）：清在线流缓存
            // （目录可占 500MB+，自用机型空间优先；详见 clearStreamCache）
            clearStreamCache(this);
            try {
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                        .remove(R_URIS).remove(R_TITLES).remove(R_INDEX)
                        .remove(R_POS).remove(R_SINGLE).remove(R_SIZES)
                        .remove(R_PLAYING).commit();
            } catch (Throwable ignored) {
            }
            // 归还外部打开时持久化的 uri 授权（配额有限，本次观看已结束
            // 不再占用）；未持有或已失效静默忽略
            if (persistedGrantUri != null) {
                try {
                    getContentResolver().releasePersistableUriPermission(
                            persistedGrantUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                persistedGrantUri = null;
            }
            // 外部「其他应用打开」独占 task 退出：app 主任务不存在，
            // 进程里无任何界面可回，直接结束进程——服务不驻留后台，
            // system_server 随进程死亡自动撤前台通知（通知栏必然干净）。
            // 主任务在后台（从 app 内片库进入）时不杀，保持既有逻辑：
            // 服务/通知按常规链路处理
            if (isTaskRoot() && noOtherAppTasks()) {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }
        // 亮度只在被手势改过时还原（保护系统/自动亮度）
        if (brightValue >= 0) {
            try {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = origBrightness >= 0 ? origBrightness : -1f;
                getWindow().setAttributes(lp);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 本 app 是否只有当前视频 task（主任务不存在/被划掉）。
     *  getAppTasks 只返回自己包的 task 列表（API 23+）；判定失败
     *  返回 true 以外的保守值（不杀进程，宁可驻留不误杀在后台的主任务） */
    private boolean noOtherAppTasks() {
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            return am != null && am.getAppTasks().size() <= 1;
        } catch (Throwable t) {
            return false;
        }
    }
}
