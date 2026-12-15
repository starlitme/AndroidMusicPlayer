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
    private static final int GS_PAN = 3;
    private static final int GS_FF = 4;
    private static final int GS_PINCH = 5;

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
    /** 在线流缓存上限（HLS/HTTP 分段落盘，LRU 淘汰；拉回看不重拉、二开秒开） */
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
         *  重建（101 通知 + 音乐让位） */
        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (playWhenReady && musicSvcBound && musicSvc != null && mp != null
                    && !isFinishing()) {
                musicSvc.openVideoSession(mp);
            }
            updatePlayIcon();
            updateKeepScreenOn();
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
                // 单视频（外部打开/在线流）失败直接退出：无队列可跳
                Toast.makeText(VideoPlayerActivity.this,
                        "无法播放：" + describeError(error),
                        Toast.LENGTH_LONG).show();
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
        setContentView(R.layout.activity_video_player);

        if (!applyLaunchIntent(getIntent())) {
            finish();
            return;
        }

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
        playAt(index);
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

    /** 解析启动 intent：片库队列（EXTRA_VIDEOS/EXTRA_INDEX）或外部
     *  VIEW 单流（文件管理器“打开方式”/浏览器在线视频）。
     *  onCreate 首建与 singleTask 复用（onNewIntent）共用；重入时先清
     *  旧队列再填。无任何可播数据返回 false（调用方 finish）。
     *  suppress：API<33 只能用旧重载（类型安全版为 33+ 专属） */
    @SuppressWarnings("deprecation")
    private boolean applyLaunchIntent(Intent from) {
        // API 33+ 的类型安全重载；旧重载已标记过时（构建 deprecation 警告
        // 来源），minSdk 24 需分支——两分支行为完全一致，仅返回类型显式化
        List<VideoStore.VideoItem> in = Build.VERSION.SDK_INT >= 33
                ? from.getParcelableArrayListExtra(EXTRA_VIDEOS, VideoStore.VideoItem.class)
                : from.getParcelableArrayListExtra(EXTRA_VIDEOS);
        int idx = from.getIntExtra(EXTRA_INDEX, 0);
        videos.clear();
        if (in != null && !in.isEmpty()) {
            videos.addAll(in);
            index = Math.max(0, Math.min(idx, videos.size() - 1));
            singleMode = false;
        } else {
            // 外部入口：单视频模式——无队列，上下个按钮隐藏，播完暂停
            //（不自动关页，用户自行退出）
            Uri data = from.getData();
            if (data == null) {
                return false;
            }
            singleMode = true;
            VideoStore.VideoItem one = new VideoStore.VideoItem();
            one.uri = data;
            one.title = resolveExternalTitle(data);
            videos.add(one);
            index = 0;
        }
        return true;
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
            // NPE），也是“点通知变关闭”的行为 bug（丢弃当前播放）
            return;
        }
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
        playAt(index);
    }

    /** 起播（一次性组装）：全队列交给 ExoPlayer——上下个走 seekTo(index)
     *  无缝切（不重建播放器，换片不黑屏）；数据源走 LRU 缓存（http/HLS 分段
     *  落盘：拉回看不重拉、二开秒开，本地 content:// 自动直读）；音频焦点
     *  官方接管（handleAudioFocus=true：与其他 App 声音互斥自动处理）。
     *  重入（onNewIntent 换片）安全：组装前即 releasePlayer，旧流无条件先停 */
    private void playAt(int startIdx) {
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
            mp.setMediaItems(items, index, 0);
            mp.prepare();
            mp.setPlayWhenReady(true); // 起播
            try {
                if (baseSpeed != 1f) {
                    mp.setPlaybackSpeed(baseSpeed); // 会话速度跨视频保持
                }
            } catch (Throwable ignored) {
            }
            updatePlayIcon();
        } catch (Throwable t) {
            if (singleMode) {
                Toast.makeText(this, "无法播放该视频", Toast.LENGTH_SHORT).show();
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
        if (mp == null) {
            return;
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
                        // 手势起效区限定：避开顶部（系统通知栏下拉区）；
                        // 按住 FF_DELAY_MS 才快进（单击不受干扰），
                        // 滑动/双指/抬手取消
                        if (gestureStartValid(downY)) {
                            main.postDelayed(ffStarter, FF_DELAY_MS);
                        }
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        // 第二指落下：取消长按判定，进入缩放
                        main.removeCallbacks(ffStarter);
                        if (fastForwarding) {
                            stopFastForward();
                        }
                        gState = GS_PINCH;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        handleMove(ev);
                        return true;
                    case MotionEvent.ACTION_POINTER_UP:
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(ffStarter);
                        if (fastForwarding) {
                            stopFastForward();
                            suppressNextTap = true; // 长按后的确认单击吞掉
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
        if (gState == GS_PINCH || gState == GS_FF) {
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
            if (userScale > 1.02f) {
                gState = GS_PAN; // 放大态：单指平移（亮度/音量让位）
            } else if (downX < playerView.getWidth() / 2f) {
                gState = GS_BRIGHT;
            } else {
                gState = GS_VOL;
            }
        }
        float moveX = ev.getX() - lastX;
        float moveY = ev.getY() - lastY;
        switch (gState) {
            case GS_PAN:
                panX += moveX;
                panY += moveY;
                applyMatrix();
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

    /** 左半区上下滑：屏幕亮度（半屏行程=全量程；惰性读系统当前值起步） */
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
        brightValue += -(dy / (viewH / 2f));
        brightValue = Math.max(0.02f, Math.min(1f, brightValue));
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = brightValue;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
        showTip("亮度 " + Math.round(brightValue * 100) + "%", false);
    }

    /** 右半区上下滑：媒体音量——手感优化：float 跟随值每帧连续更新（tip 顺滑），
     *  仅整步变化时才写系统（setStreamVolume 系统调用不便宜，每帧写是卡顿根源）；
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
        volRaw += -(dy / (viewH / 2f)) * volumeMax;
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
        // tip 跟 float 值（连续百分比，无步进跳变感）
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
            // 小窗只留画面：顶栏/手势层隐藏，控制条必须藏，手势缩放归位
            playerView.hideController();
            topBar.setVisibility(View.GONE);
            touch.setVisibility(View.GONE);
            userScale = 1f;
            panX = panY = 0;
            applyMatrix();
            } else {
                // 回全屏：恢复 UI，手势层重新接管；方向决策：用户手动锁定过 →
                // 恢复锁定方向（尊重用户）；否则跟随小窗里最后播放的视频
                //（小窗中换到横屏视频 → 退出即横屏；未换视频时与旧逻辑等效，
                // 因进入前的方向本就跟随视频）；尺寸未知才退回进入前方向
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
     *  音轨/字幕已删（控制条有官方独立按钮 exo_audio_track/exo_subtitle） */
    private void showVideoSettings() {
        if (isFinishing()) {
            return;
        }
        new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("播放设置")
                .setItems(new String[]{"播放速度", "快进/快退时长", "长按倍速"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    pickSpeed();
                                } else if (which == 1) {
                                    pickSeekStep();
                                } else {
                                    pickFfSpeed();
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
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

    /** 通用单选弹窗：选中项打勾、点选即存并关 */
    private void showChoiceDialog(String title, String[] names, int selected,
                                  final ChoiceSink sink) {
        new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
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
     *  竖屏：透明背景，顶距 = 状态栏高度+12dp（音乐播放页返回键的绝对屏幕位置；
     *   本页沉浸式隐藏状态栏后同值即同视觉位）；返回键 24dp/距左 20dp（XML）
     *  横屏：半透明黑背景、顶距 0（全屏观看常规叠加条） */
    private void applyTopBarInsets() {
        boolean land = isLandscapeNow();
        int sbh = 0;
        int rid = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (rid > 0) {
            sbh = getResources().getDimensionPixelSize(rid);
        }
        float density = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) topBar.getLayoutParams();
        lp.topMargin = land ? 0 : sbh + (int) (12 * density);
        topBar.setLayoutParams(lp);
        topBar.setBackgroundColor(land ? 0x99000000 : 0x00000000);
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
        if (mp != null && prepared) {
            try {
                if (mp.getPlayWhenReady()) {
                    mp.pause(); // 隐藏实例不允许继续出声（不做后台播）
                }
            } catch (Throwable ignored) {
            }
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
        releasePlayer();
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
}
