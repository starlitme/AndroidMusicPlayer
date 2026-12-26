package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.appcompat.app.AppCompatActivity;
import androidx.palette.graphics.Palette;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;

/**
 * 播放详情页（网易云唱片页风格）。
 *
 * - 播放中：黑胶匀速旋转、唱臂搭在唱片上；
 * - 暂停：旋转与唱臂抬起动画同步停止/抬起；
 * - 封面取色作为页面背景渐变，无封面时使用默认深灰背景；
 * - 进度条支持拖动跳转。
 */
public class NowPlayingActivity extends AppCompatActivity
        implements View.OnClickListener, MusicService.OnStateChangedListener {

    private TextView songTv, singerTv, curTimeTv, totalTv;
    private ImageView tonearmIv, playIv, coverIv;
    private SeekBar seekBar;
    private View discView;
    private View rootLayout;
    private View discAreaView;
    private LrcView lrcView;
    private boolean lyricsMode = false;
    private ImageView modeIv;
    /** 喜欢按钮（进度条上方操作行）：加入/移出「我喜欢的音乐」 */
    private ImageView likeIv;
    /** 操作行：收藏（加入歌单）/ 分享 / 声音 / 更多 */
    private ImageView soundIv, moreIv;
    /** 静音前的媒体音量（恢复用；0 时回退中值） */
    private int lastVolume = 0;
    private PopupWindow playlistPopup;
    /** 歌词字号持久化键（“更多-歌词字号”调节，进页应用） */
    private static final String KEY_LRC_FONT_SP = "lrc_page_font_sp";
    /** 歌词字号默认值（LrcView 常规行 16dp 同值） */
    private static final int DEFAULT_LRC_FONT_SP = 16;

    /** 唱片区基准尺寸（dp）：disc_area 为 276dp 方形（唱片+唱臂同层） */
    private static final float DISC_AREA_DP = 276f;
    /** 唱片区顶部留白（dp）：布局 marginTop，不参与缩放，缩放计算时预留 */
    private static final float DISC_TOP_MARGIN_DP = 84f;
    /** 唱臂顶端出界量（dp）：armView marginTop=-63，唱臂顶比组顶高 63dp */
    private static final float ARM_OVERHANG_DP = 63f;

    // ==================== 皮肤（播放页三皮肤循环） ====================

    /** 皮肤模式：0=黑胶原版（默认），1=QA 方形封面（封面置顶+信息在下方），
     *  2=沉浸式（上半部完整方形封面+底部渐隐融入纯色深底）；皮肤键循环切换、即切即见无提示 */
    private static final String KEY_SKIN = "player_skin";
    private static final int SKIN_DISC = 0;
    private static final int SKIN_QA = 1;
    private static final int SKIN_IMMERSIVE = 2;    private int skin = SKIN_DISC;
    /** QA 皮肤封面 + QA/沉浸共用文字行（封面下方：歌名/歌手） */
    private com.google.android.material.imageview.ShapeableImageView qaCoverIv;
    private TextView qaSongTv, qaSingerTv;
    /** QA 封面页容器 + 共用文字行容器 */
    private View qaPage, qaTextRow;
    /** 沉浸式皮肤：封面页 + 单向大渐变层（EdgeFadeView 自绘，Apple Music 风：
     *  顶/左/右无渐变，仅从封面中下部向下线性加深、封面底全浓融入深底色） */
    private View immPage;
    private ImageView immCoverIv;
    private EdgeFadeView immFadeView;
    /** 最近封面与取色缓存：换肤时即时重算背景（沉浸式纯色/黑胶QA 取色渐变），
     *  不必等新一次异步取色回调 */
    private Bitmap lastCover;
    private int paletteBase;
    private boolean paletteReady;
    /** 沉浸式模糊背景（AMLL 配方：多层封面叠放大模糊+调色），异步生成后缓存 */
    private Bitmap immBgBitmap;
    private int immBgGeneration = 0;
    /** 异步任务专用单线程池（切歌废弃代际直接丢弃） */
    private final java.util.concurrent.ExecutorService immBgExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 应用皮肤：持久化并统一结算各页面层显隐与背景（切换即见，无提示） */
    private void applySkin(int target) {
        skin = target;
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .edit().putInt(KEY_SKIN, target).apply();
        updatePageVisibility();
        // 背景随皮肤即时切换：沉浸式=取色纯色，黑胶/QA=取色渐变（无需等新一次取色回调）
        applyBackgroundNow();
        // 切到沉浸皮肤但背景还没生成（非沉浸期切歌不生成）：立即补一次
        if (skin == SKIN_IMMERSIVE && immBgBitmap == null && lastCover != null) {
            generateImmersiveBg(lastCover);
        }
    }

    /** 皮肤循环切换（黑胶 → 方形 → 沉浸 → 黑胶） */
    private void toggleSkin() {
        applySkin((skin + 1) % (SKIN_IMMERSIVE + 1));
    }

    /**
     * 页面层显隐统一结算（三皮肤封面页互斥，均随 switcher 随动）：
     * - 歌词页优先且纯净（三皮肤歌词页均不带封面层）；
     * - 封面层按皮肤互斥：黑胶=唱片组 / 方形=QA 组 / 沉浸=封面+双侧渐变层；
     * - 歌名/歌手：QA 与沉浸两皮肤都用自己的文字行（封面下方，与 QA 同位），
     *   共用顶栏行只在黑胶（及歌词页）显示。
     */
    private void updatePageVisibility() {
        if (lyricsMode) {
            discAreaView.setVisibility(View.GONE);
            qaPage.setVisibility(View.GONE);
            immPage.setVisibility(View.GONE);
            lrcView.setVisibility(View.VISIBLE);
        } else {
            lrcView.setVisibility(View.GONE);
            qaPage.setVisibility(skin == SKIN_QA ? View.VISIBLE : View.GONE);
            discAreaView.setVisibility(skin == SKIN_DISC ? View.VISIBLE : View.GONE);
            immPage.setVisibility(skin == SKIN_IMMERSIVE ? View.VISIBLE : View.GONE);
        }
        // QA 文字行：QA 与沉浸两皮肤显示；歌词页两皮肤信息都回顶栏（不叠歌词）
        boolean qaText = !lyricsMode
                && (skin == SKIN_QA || skin == SKIN_IMMERSIVE);
        qaTextRow.setVisibility(qaText ? View.VISIBLE : View.GONE);
        boolean topRow = skin == SKIN_DISC || lyricsMode;
        songTv.setVisibility(topRow ? View.VISIBLE : View.GONE);
        singerTv.setVisibility(topRow ? View.VISIBLE : View.GONE);
        updateImmersiveWindow();
    }

    /** 沉浸式窗口：状态栏透明，根层纯色深底透过状态栏呈现同色，视觉连续；
     *  非沉浸皮肤恢复固定深色状态栏（Android 15+ 边到边模式下两者等价、系统接管） */
    private void updateImmersiveWindow() {
        Window w = getWindow();
        View d = w.getDecorView();
        int vis = d.getSystemUiVisibility();
        if (skin == SKIN_IMMERSIVE) {
            w.setStatusBarColor(Color.TRANSPARENT);
            // 内容铺到状态栏之下（LAYOUT_FULLSCREEN 系 View 常量；fitsSystemWindows
            // 的主内容行自行避让，仅根层封面/黑罩画进状态栏区域）
            vis |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
        } else {
            w.setStatusBarColor(0xFF2B2B2B);
            vis &= ~(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
        d.setSystemUiVisibility(vis);
    }

    /** 歌词读取线程（内嵌歌词/同名 .lrc 均需 IO，放后台） */
    private final ExecutorService lrcExecutor = Executors.newSingleThreadExecutor();

    private MusicService musicService;
    private boolean bound = false;
    private boolean seeking = false;

    private ObjectAnimator discSpin;
    private final Handler progressHandler = new Handler();
    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            progressHandler.postDelayed(this, 500);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            // 冷启动补数：从桌面小部件/通知栏直进播放页（未经 MainActivity）时
            // 服务曲库未装载，整页会空白无数据；幂等装载+恢复上次曲目（不播）
            musicService.ensureMusicLoaded();
            musicService.addUiListener(NowPlayingActivity.this);
            refreshAll();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            musicService = null;
            bound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 播放页为深色页面：状态栏固定深色（日间模式其余页面为白色状态栏），与背景无缝衔接
        getWindow().setStatusBarColor(0xFF2B2B2B);
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        setContentView(R.layout.activity_now_playing);
        // 返回键与标题栏返回一致（见 setupBackHandling 注释）
        setupBackHandling();
        rootLayout = findViewById(R.id.now_playing_root);
        songTv = findViewById(R.id.now_playing_song);
        singerTv = findViewById(R.id.now_playing_singer);
        // 返回键下移避让状态栏：沉浸式布局下它的 marginTop 从屏幕顶端起算，
        // 固定值在不同状态栏高度的机型上会与状态栏图标叠在一起——动态叠加状态栏高度
        applyBackButtonInset();
        // 跑马灯：触屏设备上焦点会被按钮抢走，必须 setSelected(true) 才能常滚
        songTv.setSelected(true);
        singerTv.setSelected(true);
        curTimeTv = findViewById(R.id.now_playing_cur_time);
        totalTv = findViewById(R.id.now_playing_total_time);
        // 时间文本运行时实测定宽：固定宽防止文字宽窄变化（"3:24"→"00:00"、
        // 非等宽数字）推挤 weight=1 的进度条轨道（切歌红点跳动 bug 的第
        // 二根源）。XML 里的 44dp 只是兜底——实测当前字体/字号下最宽
        // 时间串加余量作为精确宽度：任何系统字体缩放下既不裁字也不浪费
        // （写死 44dp 在缩放下留白过多，进度条被吃掉一段长度）
        float widest = Math.max(curTimeTv.getPaint().measureText("88:88"),
                curTimeTv.getPaint().measureText("00:00"));
        int timeW = (int) (widest + 4 * getResources().getDisplayMetrics().density);
        android.view.ViewGroup.LayoutParams lpc = curTimeTv.getLayoutParams();
        lpc.width = timeW;
        curTimeTv.setLayoutParams(lpc);
        android.view.ViewGroup.LayoutParams lpt = totalTv.getLayoutParams();
        lpt.width = timeW;
        totalTv.setLayoutParams(lpt);
        tonearmIv = findViewById(R.id.now_playing_tonearm);
        playIv = findViewById(R.id.now_playing_iv_play);
        coverIv = findViewById(R.id.now_playing_cover);
        discView = findViewById(R.id.now_playing_disc);
        // 旋转中的大唱片同样加硬件层缓存（276dp，每帧重绘比迷你黑胶更贵）
        MiniBarUtil.cacheForRotation(discView);
        seekBar = findViewById(R.id.now_playing_seek);
        discAreaView = findViewById(R.id.now_playing_disc_area);
        lrcView = findViewById(R.id.now_playing_lrc);

        // 点击 唱片 / 歌词 / 切换区空白处 → 黑胶页与歌词页切换（切换区不含进度条及以下）
        View.OnClickListener pageSwitcher = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleLyricsPage();
            }
        };
        discAreaView.setOnClickListener(pageSwitcher);
        lrcView.setOnClickListener(pageSwitcher);
        findViewById(R.id.now_playing_switcher).setOnClickListener(pageSwitcher);

        // 方案B：浏览态点"从这行播放"→ 跳到该行时间戳（与进度条拖动共用 seekTo 通道）
        lrcView.setOnLrcSeekListener(new LrcView.OnLrcSeekListener() {
            @Override
            public void onLrcSeek(long timeMs) {
                if (musicService != null && timeMs >= 0 && timeMs < Integer.MAX_VALUE) {
                    musicService.seekTo((int) timeMs);
                }
            }
        });

        findViewById(R.id.now_playing_iv_last).setOnClickListener(this);
        findViewById(R.id.now_playing_iv_next).setOnClickListener(this);
        findViewById(R.id.now_playing_back).setOnClickListener(this);
        modeIv = findViewById(R.id.now_playing_iv_mode);
        modeIv.setOnClickListener(this);
        likeIv = findViewById(R.id.now_playing_iv_like);
        likeIv.setOnClickListener(this);
        // 播放页操作行五键恒次级灰（日间模式下 XML tint 对矢量偶发不生效，
        // 程序化 setImageTintList 强制固定——皮肤/收藏/更多三个静态键统一处理；
        // 喜欢的红/灰、声音图标由各自刷新逻辑管理；返回键/歌名/分享另在布局
        // 固定同款灰，整页灰阶统一）
        ImageView collectIv = findViewById(R.id.now_playing_iv_collect);
        ImageView skinIv = findViewById(R.id.now_playing_iv_skin);
        ImageView grayMoreIv = findViewById(R.id.now_playing_iv_more);
        android.content.res.ColorStateList grayTint =
                android.content.res.ColorStateList.valueOf(0xFFB4B4B4);
        collectIv.setImageTintList(grayTint);
        skinIv.setImageTintList(grayTint);
        grayMoreIv.setImageTintList(grayTint);
        // 控制行五键（进度条下方：模式/上一首/播放/下一首/播放列表）与
        // 操作行五键统一同灰（原矢量自带纯白，两排观感不一齐）
        modeIv.setImageTintList(grayTint);
        playIv.setImageTintList(grayTint);
        ((ImageView) findViewById(R.id.now_playing_iv_last)).setImageTintList(grayTint);
        ((ImageView) findViewById(R.id.now_playing_iv_next)).setImageTintList(grayTint);
        ((ImageView) findViewById(R.id.now_playing_iv_playlist)).setImageTintList(grayTint);
        collectIv.setOnClickListener(this);
        skinIv.setOnClickListener(this);
        findViewById(R.id.now_playing_iv_share).setOnClickListener(this);
        soundIv = findViewById(R.id.now_playing_iv_sound);
        soundIv.setOnClickListener(this);
         moreIv = findViewById(R.id.now_playing_iv_more);
         moreIv.setOnClickListener(this);
         // 歌词字号：进页应用持久化的偏好（“更多-歌词字号”调节）。
         // 初始化顺位在 loadLyrics 前，首次 setLrcText 直接按新字号布局
         lrcView.setLrcTextSizeSp(getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                 .getInt(KEY_LRC_FONT_SP, DEFAULT_LRC_FONT_SP));
        findViewById(R.id.now_playing_iv_playlist).setOnClickListener(this);
        playIv.setOnClickListener(this);

        // QA 方形封面皮肤 + 沉浸式皮肤：页面/控件绑定；进页读偏好应用
        qaPage = findViewById(R.id.now_playing_qa_page);
        qaCoverIv = findViewById(R.id.now_playing_qa_cover);
        qaSongTv = findViewById(R.id.now_playing_qa_song);
        qaSingerTv = findViewById(R.id.now_playing_qa_singer);
        qaSongTv.setSelected(true); // 跑马灯常滚
        qaSingerTv.setSelected(true);
        immPage = findViewById(R.id.now_playing_imm_page);
        immCoverIv = findViewById(R.id.now_playing_imm_cover);
        immFadeView = findViewById(R.id.now_playing_imm_fade);
        qaTextRow = findViewById(R.id.now_playing_qa_text);
        skin = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getInt(KEY_SKIN, SKIN_DISC);
        applySkin(skin);

        // 黑胶匀速旋转动画（ObjectAnimator 支持 pause/resume，暂停时不丢角度）
        discSpin = ObjectAnimator.ofFloat(discView, View.ROTATION, 0f, 360f);
        discSpin.setDuration(20000);
        discSpin.setInterpolator(new LinearInterpolator());
        discSpin.setRepeatCount(ValueAnimator.INFINITE);
        discSpin.setRepeatMode(ValueAnimator.RESTART);

        // 唱臂必须绕"底座转轴"旋转（一端固定、针头端摆动）：
        // XML 的 pivotX/pivotY 不是 View 有效属性，须在布局完成后用像素坐标显式设置
        tonearmIv.post(new Runnable() {
            @Override
            public void run() {
                // 官方唱臂矢量（viewBox 114x174）轴座圆心在 (17, 16.56)，
                // pivot 取其在视图内的比例位置（视图缩放后比例不变，无需改代码）；
                // 轴心钉在盘心水平线、盘区上方 57.9dp；臂已缩至 94x144，
                // 0° = 落针于纹槽带（针头距盘心 ≈101dp，在 87dp 封面外）
                tonearmIv.setPivotX(tonearmIv.getWidth() * (17f / 114f));
                tonearmIv.setPivotY(tonearmIv.getHeight() * (16.559f / 174f));
                tonearmIv.setRotation(-20f); // 初始抬起（针头离开唱片），播放后落臂
            }
        });

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    curTimeTv.setText(formatTime(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (musicService != null) {
                    musicService.seekTo(seekBar.getProgress());
                }
                seeking = false;
            }
        });

        // 唱片组响应式缩放：分屏/自由窗口压矮压窄时整体缩小唱片+唱臂，避免溢出重叠
        setupDiscScale();

        bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    protected void onStart() {
        super.onStart();
        updateSoundIcon();
        if (musicService != null) {
            musicService.addUiListener(this);
            // 后台期间监听器已移除、切歌/换封面回调没收到；回前台必须全量补刷。
            // （本 Activity 在 onStop 不解绑服务，重新进入时 onServiceConnected
            // 不会再次回调，只靠这里补刷——否则歌名/封面停留在切后台前的旧状态，
            // 而进度条由 500ms 轮询驱动是实时的，两者就会不一致）
            refreshAll();
        }
        // 启动进度循环刷新（每 500ms 同步一次进度条与时间）
        progressHandler.removeCallbacks(progressRunnable);
        progressHandler.post(progressRunnable);
    }

    @Override
    protected void onStop() {
        progressHandler.removeCallbacks(progressRunnable);
        if (musicService != null) {
            musicService.removeUiListener(this);
        }
        super.onStop();
    }

    /** 返回键/歌名行避让状态栏：返回键在根容器（无 inset），marginTop = 状态栏高度+12dp；
     *  歌名行父容器已带 fitsSystemWindows 自动避让状态栏，只设基准 12dp——
     *  两者屏幕绝对位置即对齐（返回键顶边与歌名行顶边同高，机型无关）
     */
    private void applyBackButtonInset() {
        View back = findViewById(R.id.now_playing_back);
        int sbh = 0;
        int rid = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (rid > 0) {
            sbh = getResources().getDimensionPixelSize(rid);
        }
        float density = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) back.getLayoutParams();
        int backMargin = sbh + (int) (12 * density);
        lp.topMargin = backMargin;
        back.setLayoutParams(lp);
        // 分享按钮（右上角）与返回键同基准避让状态栏
        ImageView share = findViewById(R.id.now_playing_iv_share);
        FrameLayout.LayoutParams shareLp = (FrameLayout.LayoutParams) share.getLayoutParams();
        shareLp.topMargin = backMargin;
        share.setLayoutParams(shareLp);
        // 歌名行同基准：父容器已 inset，只需 12dp（勿加状态栏高度，会双重计入）
        int songMargin = (int) (12 * density);
        LinearLayout.LayoutParams songLp =
                (LinearLayout.LayoutParams) songTv.getLayoutParams();
        if (songLp.topMargin != songMargin) {
            songLp.topMargin = songMargin;
            songTv.setLayoutParams(songLp);
        }
    }

    /**
     * 唱片组响应式缩放：disc_area（唱片+唱臂，含官方唱臂向上出界 72dp）作为一个
     * 整体等比缩放——刚体变换保证唱针永远落在唱片上同一相对位置
     * （正常窗口合适的几何，缩到多小都"相对位置一致"），唱片顶再按等比原则
     * 钉在 84×scale（上边距随组一起收缩）：任意窗口下的效果 = 正常窗口整块等比缩小，
     * 小窗时组顶贴住歌手行（固定 84dp 会离歌手行越来越远）。
     *
     * 教训（两次返工的根源）：唱臂/唱针钉死 + 只缩唱片是不行的——
     * 唱针位置是刚体几何，唱片缩小时针尖必然漂出盘面（窄窗下尤其
     * 明显：唱片按宽缩到 0.5 倍，固定唱针落在盘外）。必须整组一起缩。
     */
    private void setupDiscScale() {
        final float density = getResources().getDisplayMetrics().density;
        final float boxPx = DISC_AREA_DP * density;               // 276dp 组盒
        final float topMarginPx = DISC_TOP_MARGIN_DP * density;   // 84dp 唱片顶正常位置
        final float padPx = 7f * density;                         // 缩放态安全垫
        final float minScale = 0.2f;                              // 极端窗口保底
        final float qaTopPx = 56f * density;                      // QA 组顶部留白（XML marginTop）
        final float textReservePx = 72f * density;                // 文字行预算（歌名+歌手+间距），缩放预留
        final View switcherView = findViewById(R.id.now_playing_switcher);
        switcherView.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                int availW = switcherView.getWidth();
                int availH = switcherView.getHeight();
                if (availW <= 0 || availH <= 0) {
                    return;
                }

                // ---- 黑胶组（仅可见时结算；切皮肤/进歌词页后不可见不折腾） ----
                if (discAreaView.getVisibility() == View.VISIBLE && discView.getWidth() > 0) {
                    // 缩放比：高度按「等比顶距+等比组高」整体占位结算——顶距随组
                    // 收缩（钉在 84×scale，见 tyTopPin），预算也必须等比（84+276 整体），
                    // 不能按全值 84 扣：旧公式同一笔顶距扣两次（预算扣 84、位置只占
                    // 84×scale），小窗唱片被过度缩小又钉在最上沿，下方留白爆炸
                    //（即"唱片很小且离按钮很远"的根源）；宽度按扣除左右垫后的可用宽；
                    // 正常窗口两者 ≥1 取 1（零改动）
                    float byHeight = (availH - padPx) / (topMarginPx + boxPx);
                    float byWidth = (availW - 2 * padPx) / boxPx;
                    float scale = Math.min(1f, Math.min(byHeight, byWidth));
                    if (scale < minScale) {
                        scale = minScale;
                    }
                    // pivot 用内层唱片帧（固定 276dp、不受父容器 AT_MOST 裁剪）的实测中心
                    float pivotPy = discView.getTop() + discView.getHeight() / 2f;
                    float pivotPx = discView.getLeft() + discView.getWidth() / 2f;
                    // 候选一：唱片顶按等比钉在 84×scale（上边距随组一起收缩）
                    float tyTopPin = topMarginPx * scale - (topMarginPx + pivotPy - pivotPy * scale);
                    // 候选二：唱片底钉在 availH-7dp（极端矮窗防溢出），取更小值
                    float tyBottomPin = (availH - padPx)
                            - (topMarginPx + pivotPy + (boxPx - pivotPy) * scale);
                    float ty = Math.min(tyTopPin, tyBottomPin);
                    if (Math.abs(scale - discAreaView.getScaleX()) >= 0.001f
                            || Math.abs(ty - discAreaView.getTranslationY()) >= 1f) {
                        discAreaView.setPivotX(pivotPx);
                        discAreaView.setPivotY(pivotPy);
                        discAreaView.setScaleX(scale);
                        discAreaView.setScaleY(scale);
                        discAreaView.setTranslationY(ty);
                    }
                }

                // ---- QA 页（回退版=276dp 固定封面，用户觉得满宽版不如原来好看）：
                //      只缩封面（文字不缩，字号观感恒定）。分母=封面盒 276dp
                //      固定基准（EXACTLY 不被窗口钳制）；缩后底边下接文字行
                //      topMargin 动态调位，保持“封面下方 20dp 文字”节奏 ----
                if (qaPage.getVisibility() == View.VISIBLE && qaCoverIv.getHeight() > 0) {
                    float byHeight = (availH - qaTopPx - padPx - textReservePx) / boxPx;
                    float byWidth = (availW - 2 * padPx) / boxPx;
                    float s = Math.min(1f, Math.min(byHeight, byWidth));
                    if (s < minScale) {
                        s = minScale;
                    }
                    if (Math.abs(s - qaCoverIv.getScaleX()) >= 0.001f) {
                        // pivot 封面盒顶中（缩后顶边不动，向下收），文字行随缩后底边重摆
                        qaCoverIv.setPivotX(qaCoverIv.getWidth() / 2f);
                        qaCoverIv.setPivotY(0f);
                        qaCoverIv.setScaleX(s);
                        qaCoverIv.setScaleY(s);
                    }
                    // 文字行定位：缩后封面底 = 56 + 276*s；文字行 topMargin = 底 + 20dp；
                    // QA 态文字行水平居中对齐封面（沉浸态贴屏幕左缘，互不干扰）
                    FrameLayout.LayoutParams tlp =
                            (FrameLayout.LayoutParams) qaTextRow.getLayoutParams();
                    int wantTm = (int) ((56f + 276f * s + 20f) * density);
                    boolean qaDirty = tlp.topMargin != wantTm
                            || tlp.leftMargin != 0
                            || tlp.gravity != (Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                    if (qaDirty) {
                        tlp.topMargin = wantTm;
                        tlp.leftMargin = 0;
                        tlp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                        qaTextRow.setLayoutParams(tlp);
                    }
                }

                // ---- 沉浸式（截图形态）：屏顶完整方形封面（WidthFitSquare，
                //      铺满屏宽不裁切，顶贴屏幕物理顶含状态栏区）+
                //      EdgeFadeView 交叉淡化层：band 内画雾化封面 alpha
                //      渐强。渐变带铆定封面几何：起=封面高 65%、全浓=封面底边
                //      ——全浓点必须不晚于封面底（否则封面底边处雾化不满，
                //      清晰封面残像形成硬边界）；封面底之下由 root 层同图
                //      雾化背景接管，同图无缝；文字行贴屏幕左缘、位于封面下方
                //      20dp（同 QA 节奏）。封面不缩放（用户指定）：小窗矮窗
                //      封面保持满宽（可溢出被裁），仅文字行钳进窗口可视区 ----
                if (immPage.getVisibility() == View.VISIBLE && immCoverIv.getHeight() > 0) {
                    int coverH = immCoverIv.getHeight(); // 方形封面盒高=窗口宽（满宽基准）
                    int rootH = rootLayout.getHeight();
                    if (rootH > 0) {
                        // 渐变带铆定封面几何（immPage=窗口物理坐标）
                        immFadeView.setBand(
                                (int) (coverH * 0.65f), coverH);
                        FrameLayout.LayoutParams tlp =
                                (FrameLayout.LayoutParams) qaTextRow.getLayoutParams();
                        // 封面底+20dp（同 QA 公式节奏）。坐标系换算：
                        // 封面在 root 层（窗口物理顶 0 起），文字行在 switcher 内
                        // （其顶=主容器顶，随 fitsSystemWindows 让位状态栏/小窗
                        // 无 inset）——实测父链偏移换算；窗口放不下时文字行
                        // 钳进底部可视区（不再被顶出窗外）
                        int swTop = switcherView.getTop();
                        android.view.ViewParent sp = switcherView.getParent();
                        if (sp instanceof View) {
                            swTop += ((View) sp).getTop();
                        }
                        int wantTm = coverH + (int) (20f * density) - swTop;
                        int maxTm = availH - (int) textReservePx;
                        if (wantTm > maxTm) {
                            wantTm = maxTm;
                        }
                        if (wantTm < 0) {
                            wantTm = 0;
                        }
                        int wantLm = (int) (20f * density);
                        if (tlp.topMargin != wantTm || tlp.leftMargin != wantLm) {
                            tlp.topMargin = wantTm;
                            tlp.leftMargin = wantLm;
                            tlp.gravity = Gravity.TOP | Gravity.START;
                            qaTextRow.setLayoutParams(tlp);
                        }
                    }
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 前台自愈：服务死过且绑定未感知（同进程断连不回调）时拉新实例
        if (bound && musicService != null && !musicService.isServiceAlive()) {
            rebindMusicService();
        }
        // 沉浸背景回补：后台时（UI_HIDDEN）把 14MB 级全屏雾化图释放了，
        // 回前台用当前封面重新生成（异步，期间纯色兑底不闪屏）
        if (skin == SKIN_IMMERSIVE && immBgBitmap == null && lastCover != null) {
            generateImmersiveBg(lastCover);
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 退后台即释放沉浸式全屏雾化位图（1264x2800 ARGB ≈ 14MB）；
        // lastCover 保留作回前台重生成源头，root 背景同步摘引用
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            swapImmBg(null);
        }
    }

    /** 断开旧绑定重新 startService+bind 拉活重建服务（新实例经
     *  onServiceConnected 回填 musicService）；异常安全（旧连接可能已断） */
    private void rebindMusicService() {
        try {
            unbindService(connection);
        } catch (Throwable ignored) {
        }
        bound = false;
        musicService = null;
        startService(new Intent(this, MusicService.class));
        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            if (musicService != null) {
                musicService.removeUiListener(this);
            }
            unbindService(connection);
            bound = false;
        }
        // 雾化图独家持有，随页面销毁直接回收不等 GC
        if (immBgBitmap != null) {
            immBgBitmap.recycle();
            immBgBitmap = null;
        }
        discSpin.cancel();
        progressHandler.removeCallbacks(progressRunnable);
        lrcExecutor.shutdown();
        immBgExecutor.shutdown();
        super.onDestroy();
    }

    @Override
    public void onClick(View view) {
        if (musicService == null) {
            return;
        }
        switch (view.getId()) {
            case R.id.now_playing_iv_last:
                musicService.previous();
                break;
            case R.id.now_playing_iv_play:
                musicService.playPause();
                break;
            case R.id.now_playing_iv_next:
                musicService.next();
                break;
            case R.id.now_playing_back:
                goBack();
                break;
            case R.id.now_playing_iv_mode:
                musicService.cyclePlayMode();
                break;
            case R.id.now_playing_iv_playlist:
                showPlaylistPopup();
                break;
            case R.id.now_playing_iv_like:
                toggleLike();
                break;
            case R.id.now_playing_iv_collect:
                collectCurrent();
                break;
            case R.id.now_playing_iv_share:
                shareCurrent();
                break;
            case R.id.now_playing_iv_sound:
                toggleMute();
                break;
            case R.id.now_playing_iv_skin:
                toggleSkin();
                break;
            case R.id.now_playing_iv_more:
                showMoreMenu();
                break;
            default:
                break;
        }
    }

    /** 返回：常规 finish；通知栏冷启动进入时本页即栈底（无上级可回），
     *  兜底打开主页，避免返回直接闪退桌面 */
    private void goBack() {
        if (isTaskRoot()) {
            startActivity(new Intent(this, MainActivity.class));
        }
        finish();
    }

    /** 系统返回键/手势与标题栏返回键行为一致（OnBackPressedCallback；
     *  targetSdk 33+ 预测性返回下废弃的 onBackPressed 不再回调） */
    private void setupBackHandling() {
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                goBack();
            }
        });
    }

    // ==================== Service 回调 ====================

    @Override
    public void onTrackChanged(int position) {
        updateTrackInfo();
        updateProgress();
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        applyPlaybackState(playing);
    }

    /** 播放模式切换：更新图标 */
    @Override
    public void onPlayModeChanged(int mode) {
        applyModeIcon(mode);
    }

    private void applyModeIcon(int mode) {
        int res;
        switch (mode) {
            case MusicService.MODE_LOOP:
                res = R.drawable.ic_wyy_loop;
                break;
            case MusicService.MODE_ONE_LOOP:
                res = R.drawable.ic_wyy_singleloop;
                break;
            case MusicService.MODE_SHUFFLE:
                res = R.drawable.ic_wyy_shuffle;
                break;
            case MusicService.MODE_SEQUENCE:
            default:
                res = R.drawable.ic_wyy_order;
                break;
        }
        modeIv.setImageResource(res);
    }

    @Override
    public void onListLoaded() {
        // 详情页不关心列表
    }

    @Override
    public void onCoverLoaded(Bitmap cover) {
        // 三皮肤封面同步统一在 applyCover 内结算（QA 大图/沉浸式全屏背景）
        applyCover(cover);
    }

    // ==================== 界面刷新 ====================

    private void refreshAll() {
        updateTrackInfo();
        // applyCover 内统一同步三皮肤封面（黑胶/方形/沉浸式背景）
        applyCover(musicService.getCurrentCover());
        applyPlaybackState(musicService.isPlaying());
        applyModeIcon(musicService.getPlayMode());
        updateProgress();
    }

    private void updateTrackInfo() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean != null) {
            songTv.setText(bean.getSong());
            singerTv.setText(bean.getSinger());
            // QA 皮肤信息在封面下方（独立控件），同步刷新
            qaSongTv.setText(bean.getSong());
            qaSingerTv.setText(bean.getSinger());
        }
        // duration 为 0（新歌未 READY/TIME_UNSET）不动进度条：setMax(0)
        // 会钳死红点位置，切歌时红点先跳左再回弹（详见 updateProgress）；
        // 真实时长就绪后由进度轮询补上，时长总显示不闪 00:00
        int duration = musicService.getSongDuration();
        if (duration > 0) {
            seekBar.setMax(duration);
            totalTv.setText(formatTime(duration));
        }
        updateLikeIcon(bean);
        loadLyrics(bean);
    }

    // ==================== 喜欢（加入/移出「我喜欢的音乐」） ====================

    /** 切换当前曲的喜欢态：已在歌单则移出，不在则加入（stableKey 凭据） */
    /** 红心切换：统一走服务单一入口（notifyTrackChanged 回推本页刷新图标）。
     *  旧版页面自改歌单+自刷图标，不通知服务——通知栏/媒体面板红心停在
     *  旧状态直到下一次播控事件才被动对上（“我喜欢不同步”的根源） */
    private void toggleLike() {
        if (musicService == null) {
            return;
        }
        musicService.toggleLikeCurrent();
    }

    /** 按当前曲刷新红心状态（切歌/进页/点完立即刷）；
     *  淡红 #EC4141 与歌单头像红心同款；未喜欢描边心灰 #FFB4B4B4 与操作行统一 */
    private void updateLikeIcon(LocalMusicBean bean) {
        boolean liked = bean != null && bean.getStableKey() != null
                && PlaylistStore.containsEntry(this, PlaylistStore.FAVORITE_ID,
                        bean.getStableKey());
        likeIv.setImageResource(liked ? R.drawable.ic_wyy_fav_music : R.drawable.ic_wyy_like);
        likeIv.setColorFilter(liked ? 0xFFEC4141 : 0xFFB4B4B4,
                android.graphics.PorterDuff.Mode.SRC_IN);
    }

    // ==================== 收藏 / 分享 / 声音 / 更多 ====================

    /** 收藏：弹加入歌单选择框（深色弹窗：与播放页氛围/播放列表面板一致） */
    private void collectCurrent() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean != null && bean.getStableKey() != null) {
            AddToPlaylistDialog.show(this, bean, true);
        }
    }

    /** 分享当前歌曲文件：优先 FileProvider（path 场景），SAF uri 直接透传授权 */
    private void shareCurrent() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean == null) {
            return;
        }
        android.net.Uri uri = null;
        java.io.File f = bean.getPath() != null ? new java.io.File(bean.getPath()) : null;
        if (f != null && f.exists()) {
            try {
                uri = androidx.core.content.FileProvider.getUriForFile(this,
                        getPackageName() + ".fileprovider", f);
            } catch (Throwable ignored) {
            }
        }
        if (uri == null && bean.getUri() != null) {
            uri = android.net.Uri.parse(bean.getUri());
        }
        if (uri == null) {
            Toast.makeText(this, "该歌曲暂不支持分享", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("audio/*");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_TEXT,
                bean.getSong() + " - " + bean.getSinger());
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "分享歌曲"));
    }

    /** 声音/静音切换：记录静音前音量，恢复时回设 */
    private void toggleMute() {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        if (cur == 0) {
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int restore = lastVolume > 0 ? lastVolume : max / 2;
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, restore, 0);
        } else {
            lastVolume = cur;
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0);
        }
        updateSoundIcon();
    }

    /** 按当前媒体音量刷声音图标（进页/切后台回来/点击后）。
     *  音量/静音两图标的喇叭段坐标同源（x 均从 2.34 起），视口内左对齐不动；
     *  切换时右侧部件（波浪/斜叉）变化——喇叭固定左侧、右侧变化，无跳动。
     *  translationX 两态统一为 0（体积图标 fitCenter 渲染整个 24dp 视口，
     *  旧版按内容重心差校准 1.5dp 反而引入喇叭位移） */
    private void updateSoundIcon() {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        int cur = am == null ? 0
                : am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        boolean muted = cur == 0;
        soundIv.setImageResource(muted ? R.drawable.ic_wyy_mute : R.drawable.ic_wyy_volume);
        // 操作行五键统一次级灰 #FFB4B4B4（与布局静态 tint 一致）
        soundIv.setColorFilter(0xFFB4B4B4, android.graphics.PorterDuff.Mode.SRC_IN);
        // 喇叭左固定：两图标不应用平移校准（视口内同坐标）
        soundIv.setTranslationX(0);
        if (cur > 0 && lastVolume == 0) {
            lastVolume = cur;
        }
    }

    /** 更多：当前曲目的文件详情（路径/文件名/大小等；SAF 曲目显示 URI） */
    private void showFileDetails() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean == null) {
            Toast.makeText(this, "当前无播放曲目", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("歌名：").append(bean.getSong()).append('\n');
        sb.append("歌手：").append(bean.getSinger()).append('\n');
        if (bean.getAlbum() != null && !bean.getAlbum().isEmpty()) {
            sb.append("专辑：").append(bean.getAlbum()).append('\n');
        }
        if (bean.getDuration() != null && !bean.getDuration().isEmpty()) {
            sb.append("时长：").append(bean.getDuration()).append('\n');
        }
        if (bean.getPath() != null) {
            java.io.File f = new java.io.File(bean.getPath());
            sb.append("文件名：").append(f.getName()).append('\n');
            sb.append("路径：").append(f.getPath()).append('\n');
            if (f.exists()) {
                long len = f.length();
                String size;
                if (len >= 1048576L) {
                    size = String.format(java.util.Locale.CHINA, "%.1f MB", len / 1048576.0);
                } else if (len >= 1024L) {
                    size = String.format(java.util.Locale.CHINA, "%.1f KB", len / 1024.0);
                } else {
                    size = len + " B";
                }
                sb.append("大小：").append(size);
            }
        } else if (bean.getUri() != null) {
            sb.append("URI：").append(bean.getUri());
        } else {
            sb.append("无文件信息");
        }
        // 播放页恒深色弹窗：日间模式也与暗色模式观感一致（深底+浅字），
        // 文字色同歌词配色（主 #FFF2F2F2 / 次 #FFB4B4B4）
        DialogDim.attach(this, new androidx.appcompat.app.AlertDialog.Builder(
                this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark)
                .setTitle("文件详情")
                .setMessage(sb)
                .setPositiveButton("确定", null)
                .show());
    }

    // ==================== 歌词 ====================

    /**
     * 封面页 / 歌词页 切换（瞬时）：显隐统一交 updatePageVisibility 结算
     * （不做 alpha 动画：唱臂负 margin 伸出容器做 alpha 会闪烁半截；用户否决淡入淡出观感）
     */
    private void toggleLyricsPage() {
        lyricsMode = !lyricsMode;
        updatePageVisibility();
    }

    /** 更多菜单：文件详情 / 歌词字号（字号调节数值持久化，进页自动应用） */
    private void showMoreMenu() {
        DialogDim.attach(this, new androidx.appcompat.app.AlertDialog.Builder(
                this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark)
                .setTitle("更多")
                .setItems(new String[]{"文件详情", "歌词字号"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    showFileDetails();
                                } else {
                                    showLrcFontDialog();
                                }
                            }
                        })
                .show());
    }

    /** 歌词字号调节（12~28sp，滑动实时预览并持久化；取消恢复进页时的值）。
     *  弹窗背景高透（LrcFont 主题 60% 不透明）且不挂 DialogDim 遮罩——
     *  拖动拉杆时能直接看到后面歌词字号实时变化；
     *  「字号 xxsp」与标题文字左对齐（布局后实测标题左缘），与拉杆留 12dp */
    private void showLrcFontDialog() {
        final android.content.SharedPreferences prefs =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        final int opened = prefs.getInt(KEY_LRC_FONT_SP, DEFAULT_LRC_FONT_SP);
        final String[] label = {opened + ""};

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int hPad = (int) (22 * getResources().getDisplayMetrics().density);
        // 顶部留 12dp：弹窗标题与「字号标签+拉杆」拉开距离
        box.setPadding(hPad, (int) (12 * getResources().getDisplayMetrics().density),
                hPad, (int) (8 * getResources().getDisplayMetrics().density));
        final android.widget.LinearLayout.LayoutParams mp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        TextView tv = new TextView(this);
        tv.setText("字号 " + opened + "sp");
        tv.setTextSize(14);
        tv.setTextColor(0xFFF2F2F2);
        box.addView(tv, mp);
        android.widget.SeekBar sb = new android.widget.SeekBar(this);
        sb.setMax(16); // 12 + 0~16 → 12~28sp
        sb.setProgress(opened - 12);
        // 「字号标签 → 拉杆」拉开 12dp 距离
        android.widget.LinearLayout.LayoutParams sbLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = (int) (12 * getResources().getDisplayMetrics().density);
        box.addView(sb, sbLp);

        final android.widget.SeekBar.OnSeekBarChangeListener listen =
                new android.widget.SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(android.widget.SeekBar seekBar,
                                                  int progress, boolean fromUser) {
                        int sp = 12 + progress;
                        label[0] = sp + "";
                        tv.setText("字号 " + sp + "sp");
                        prefs.edit().putInt(KEY_LRC_FONT_SP, sp).apply();
                        lrcView.setLrcTextSizeSp(sp);
                    }

                    @Override
                    public void onStartTrackingTouch(android.widget.SeekBar seekBar) {
                    }

                    @Override
                    public void onStopTrackingTouch(android.widget.SeekBar seekBar) {
                    }
                };
        sb.setOnSeekBarChangeListener(listen);
        // 不挂 DialogDim 遮罩：35% 压暗会把透出的歌词盖得看不清，
        // 弹窗自身的淡入淡出动画仍由主题提供（MusicPlayer.DialogFade）
        final androidx.appcompat.app.AlertDialog dlg =
                new androidx.appcompat.app.AlertDialog.Builder(
                        this, R.style.ThemeOverlay_MusicPlayer_AlertDialog_LrcFont)
                        .setTitle("歌词字号")
                        .setView(box)
                        .setPositiveButton("完成", null)
                        .setNegativeButton("取消", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                // 恢复进页时的值（不保留本次调节）
                                prefs.edit().putInt(KEY_LRC_FONT_SP, opened).apply();
                                lrcView.setLrcTextSizeSp(opened);
                            }
                        })
                        .show();
        // 「字号 xxsp」与标题文字左对齐：布局完成后量标题在窗内的实际左缘
        //（HyperOS 等厂商主题可能改框架内边距，硬编码不可靠），量完即摘监听
        box.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        box.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        TextView title = (TextView) dlg.findViewById(
                                androidx.appcompat.R.id.alertTitle);
                        if (title == null) {
                            return; // 拿不到标题（极端主题）：维持原内边距
                        }
                        int[] tp = new int[2];
                        int[] bp = new int[2];
                        title.getLocationOnScreen(tp);
                        box.getLocationOnScreen(bp);
                        int inset = tp[0] + title.getPaddingLeft() - bp[0];
                        if (inset >= 0 && inset != box.getPaddingLeft()) {
                            box.setPadding(inset, box.getPaddingTop(),
                                    Math.max(inset, box.getPaddingRight()),
                                    box.getPaddingBottom());
                        }
                    }
                });
    }

    /** 异步加载当前曲目歌词，完成后主线程更新（切歌竞态按路径丢弃过期结果） */
    private void loadLyrics(final LocalMusicBean bean) {
        if (bean == null) {
            lrcView.setLrcText(null);
            return;
        }
        final String path = bean.getPath();
        lrcExecutor.execute(new Runnable() {
            @Override
            public void run() {
                // 歌词来源：歌曲内嵌（ID3 USLT / FLAC VorbisComment）→ 同目录同名 .lrc
                final String raw = LyricsReader.read(path);
                progressHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        LocalMusicBean cur = musicService == null ? null : musicService.getCurrentTrack();
                        if (cur != null && path.equals(cur.getPath())) {
                            lrcView.setLrcText(raw);
                        }
                    }
                });
            }
        });
    }


    // ==================== 播放列表弹窗 ====================

    /** 播放列表浮层：PlaylistPopup 共享组件（圆角卡片，队列序+× 移除），播放页与主页复用 */
    private void showPlaylistPopup() {
        // 播放页固定深色面板：页面本身是封面取色暗背景沉浸风，亮色面板割裂
        PlaylistPopup.show(this, musicService, PlaylistPopup.THEME_FORCE_DARK);
    }


    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void applyPlaybackState(boolean playing) {
        playIv.setImageResource(playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
        if (playing) {
            if (discSpin.isStarted()) {
                discSpin.resume();
            } else {
                discSpin.start();
            }
            // 唱臂落下：官方素材静止即落针姿态，转正到 0°（针头落在盘右外纹槽）
            tonearmIv.animate().rotation(0f).setDuration(300).start();
        } else {
            if (discSpin.isStarted()) {
                discSpin.pause();
            }
            // 唱臂抬起：绕正上方轴座摆向右外，针头甩出唱片边缘
            tonearmIv.animate().rotation(-20f).setDuration(300).start();
        }
    }

    /** 取色代数：快速切歌时丢弃过期回调（旧歌取色结果不得覆盖新歌背景/默认底色） */
    private int bgGeneration = 0;

    private void applyCover(Bitmap cover) {
        final int gen = ++bgGeneration;
        if (cover != null) {
            lastCover = cover;
            coverIv.setImageBitmap(cover);
            // 大唱片有硬件层缓存：封面变了要让缓存层重录，否则旋转的仍是旧图
            MiniBarUtil.refreshLayer(discView);
            // 三皮肤封面同步：QA 大图 / 沉浸式头部方形封面
            qaCoverIv.setImageBitmap(cover);
            immCoverIv.setImageBitmap(cover);
            // 封面取色（网易云播放页效果）；实际背景渲染按当前皮肤分流
            Palette.from(cover).generate(new Palette.PaletteAsyncListener() {
                @Override
                public void onGenerated(Palette palette) {
                    if (palette == null || gen != bgGeneration) {
                        // 过期回调（期间已切到别的歌）：丢弃
                        return;
                    }
                    paletteBase = palette.getDarkVibrantColor(0xFF3E3E3E);
                    paletteBase = palette.getDarkMutedColor(paletteBase);
                    paletteReady = true;
                    applyBackgroundNow();
                    // 沉浸背景仅在沉浸皮肤下生成（含歌词页）：旧版无条件跑，
                    // 黑胶/QA 皮肤每次切歌白烧 80MB 级瞬时分配（前台内存
                    // “每首涨几十 M”的主源）；换肤/回前台由 applySkin/onResume 补
                    if (skin == SKIN_IMMERSIVE) {
                        generateImmersiveBg(cover);
                    }
                }
            });
        } else {
            lastCover = null;
            paletteReady = false;
            coverIv.setImageResource(R.drawable.wyy_cover_blank);
            qaCoverIv.setImageResource(R.drawable.wyy_cover_blank);
            immCoverIv.setImageResource(R.drawable.wyy_cover_blank);
            // 无封面：背景回默认色并回收旧雾化图（否则停留上一首取色直到重进页）
            swapImmBg(null);
        }
    }

    /** 沉浸式模糊背景异步生成（不可在主线程做位图运算） */
    private void generateImmersiveBg(final Bitmap cover) {
        final int gen = ++immBgGeneration;
        final int w = Math.max(1, rootLayout.getWidth());
        final int h = Math.max(1, rootLayout.getHeight());
        immBgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap bg = ImmersiveBg.create(NowPlayingActivity.this, cover, w, h);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != immBgGeneration || isFinishing()) {
                            if (bg != null) {
                                bg.recycle(); // 过期（已切歌/退出）：直接回收不滞留
                            }
                            return;
                        }
                        swapImmBg(bg);
                    }
                });
            }
        });
    }

    /** 换沉浸背景（切歌回收的关键）：旧图先让位（背景/淡化层都已改指新图）
     *  再显式回收——否则旧雾化图要等下次 GC 压力才还内存；next 可为 null（纯色兑底）。
     *  顺序保证：本方法在 UI 线程同步执行，替换与回收间不会插入帧绘制 */
    private void swapImmBg(Bitmap next) {
        Bitmap prev = immBgBitmap;
        immBgBitmap = next;
        applyBackgroundNow();
        if (prev != null && prev != next) {
            prev.recycle();
        }
    }

    /** 按当前皮肤渲染背景与渐变层（封面载入后/换肤后调用）：
     *  沉浸式=root 层 AMLL 配方雾化封面背景 + 屏顶清晰方形封面
     *  + EdgeFadeView 交叉淡化层（雾化位图 alpha 35%→50% 渐强，
     *  同源淡化无硬边；雾化未生成时纯色兜底）；黑胶/QA=取色对角渐变 */
    private void applyBackgroundNow() {
        if (skin == SKIN_IMMERSIVE) {
            if (immBgBitmap != null) {
                rootLayout.setBackground(new android.graphics.drawable.BitmapDrawable(
                        getResources(), immBgBitmap));
                // 渐变层=雾化封面本身：封面清晰区交叉淡入雾化背景
                // （全浓处与 root 背景同源无缝，不再纯黑盖底）
                immFadeView.setFadeBitmap(immBgBitmap);
            } else {
                int solid = paletteReady ? darken(paletteBase, 0.55f) : 0xFF262626;
                rootLayout.setBackgroundColor(solid);
                // 雾化未生成/无封面：纯色兜底渐变（老行为）
                immFadeView.setFadeBitmap(null);
                immFadeView.setFadeColor(solid);
            }
        } else if (paletteReady && lastCover != null) {
            GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{paletteBase, darken(paletteBase, 0.65f)});
            rootLayout.setBackground(bg);
        } else {
            rootLayout.setBackgroundResource(R.color.player_bg);
        }
    }

    private void updateProgress() {
        if (musicService == null || seeking) {
            return;
        }
        int position = musicService.getSongPosition();
        int duration = musicService.getSongDuration();
        // 切歌过渡期（新歌未 READY）getDuration 返回 TIME_UNSET→0：不动
        // 进度条 max——SeekBar.setMax(0) 会把 progress 钳到 0，红点先跳到
        // 最左；READY 后 max/position 恢复又右移（切歌红点跳动 bug）。
        // 未就绪直接跳过，保旧值到 READY 后一次到位；时长总显示同理不闪 00:00
        if (duration > 0 && duration != seekBar.getMax()) {
            seekBar.setMax(duration);
            totalTv.setText(formatTime(duration));
        }
        seekBar.setProgress(position);
        curTimeTv.setText(formatTime(position));
        lrcView.updateTime(position);
    }

    private String formatTime(int msec) {
        if (msec < 0) {
            msec = 0;
        }
        int sec = msec / 1000;
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    private int darken(int color, float factor) {
        int r = (int) (Color.red(color) * factor);
        int g = (int) (Color.green(color) * factor);
        int b = (int) (Color.blue(color) * factor);
        return Color.rgb(r, g, b);
    }
}
