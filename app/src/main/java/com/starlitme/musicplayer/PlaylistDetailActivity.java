package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.palette.graphics.Palette;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.annotation.NonNull;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 歌单详情页（网易云风格）：取色渐变背景 + 大封面头部（列表第0项，随列表滚动）
 * + 播放全部行 + 曲目列表（长按多选批量移出）+ 迷你播放栏。
 *
 * 封面三档显示：自定义封面（相册选图，点封面更换）> 首曲匹配封面 > 存储色块+首字；
 * 背景按封面 Palette 取色做日夜分套渐变，无封面时退存储色。
 *
 * 匹配机制（歌单独立于文件存在）：条目按 stableKey 对 MusicService 的
 * musicList 匹配——匹配到=可点播/加入队列；未匹配=保留元数据（灰态）不可播。
 */
public class PlaylistDetailActivity extends AppCompatActivity implements View.OnClickListener,
        MusicService.OnStateChangedListener {

    public static final String EXTRA_ID = "playlist_id";
    /** 底部导航跳主页标记：MainActivity 切到主页内容区（区别于默认保留歌单态） */
    public static final String EXTRA_OPEN_HOME = "open_home";

    /** 相册选歌单封面 */
    private static final int REQ_PICK_PL_COVER = 904;

    private MusicService musicService;
    private boolean bound = false;

    private RecyclerView rv;
    private TextView titleTv, countTv;
    private String playlistId;
    private PlaylistStore.Playlist playlist;
    /** 条目 → 匹配到的媒体库 bean（null=未匹配，灰态） */
    private final List<LocalMusicBean> matched = new ArrayList<>();
    /** 可播条目数（refreshUi 算好，头部与播放全部行消费） */
    private int okCount = 0;
    /** 取色主题顶部色缓存（多选态标题栏无缝配色用） */
    private int themeTopColor;
    /** 内容列（标题栏+列表）：不写 fitsSystemWindows，改由它自己 paddingTop 避让状态栏 */
    private View contentCol;

    /** 取色渐变背景根容器 + 标题栏渐显控件。
     *  headerTintView=顶部 189dp 取色渐变覆盖层（标题栏+头部区），
     *  root 本身是纯卡片色（与组内页同款，下方永远与列表颜色一致） */
    private View rootLayout;
    private View titleBar;
    private View titleDivider;
    private View headerTintView;
    /** 液态玻璃真效果覆盖层（API33+：抓内容层背景→模糊→折射→描边） */
    private GlassOverlayView glassOverlay;
    // ===== 吸顶播放全部行（滑上去钉在标题栏下，与组内页同款；歌单版无排序键） =====
    private View stickyBar;
    private TextView stickyPlayTv;
    private View stickyRow;
    /** 首曲封面缓存（bind 间复用）：多选点行会整刷列表，header 重新 bind，
     *  若每次都重置封面源并重新异步加载会闪烁。缓存住首次结果，后续 bind 同步上屏 */
    private Bitmap firstCover;
    /** 自定义封面解码缓存（避免每次 bind 重复 decode base64） */
    private Bitmap coverCache;
    /** 首曲封面异步加载标记（防重复取色/错位） */
    private String coverLoadingTag;

    /** 悬浮迷你播放栏：布局共用 view_floating_mini_bar，绑定逻辑统一在 MiniBarController。
     *  本页没有底部导航 → 胶囊贴底 16dp（主页避开悬浮导航的 72dp 在此不适用） */
    private MiniBarController miniBar;
    /** 迷你栏胶囊距屏底 dp（本页无底部导航） */
    private static final int MINI_BAR_BOTTOM_PADDING_DP = 16;

    /** 列表排序（组内页同款，视图序不写盘）：0=默认(添加顺序) 1=歌名 2=歌手 */
    private int sortField = 0;
    private boolean sortAsc = true;
    /** 显示顺序表：显示位置 → 条目索引（entries 下标）；排序只动此表不动
     *  存储顺序，退出页面即恢复，与组内页行为一致 */
    private final java.util.ArrayList<Integer> entryOrder = new java.util.ArrayList<>();
    private ImageView sortBtn;       // 卡片首行排序图标（ppa_sort）
    private ImageView stickySortTv;  // 吸顶行排序图标（pl_sticky_sort）

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            bound = true;
            musicService.addUiListener(PlaylistDetailActivity.this);
            refreshUi();
            // 迷你栏全量同步：当前曲目/播放态（图标+旋转）/已提取的封面
            miniBar.bind(musicService);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            musicService = null;
            bound = false;
            // 服务没了：迷你栏按钮的点击目标一并清空，避免点到已死实例
            miniBar.bind(null);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 返回键：条目多选态优先退出（OnBackPressedCallback；targetSdk 33+
        // 预测性返回下废弃的 onBackPressed 不再回调）
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (entrySelectMode) {
                    exitEntrySelectMode();
                    return;
                }
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                setEnabled(true);
            }
        });
        setContentView(R.layout.activity_playlist_detail);

        playlistId = getIntent().getStringExtra(EXTRA_ID);
        playlist = PlaylistStore.find(this, playlistId);
        if (playlist == null) {
            Toast.makeText(this, "歌单不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        titleTv = findViewById(R.id.pldetail_title);
        countTv = findViewById(R.id.pldetail_count);
        rv = findViewById(R.id.pldetail_rv);
        rootLayout = findViewById(R.id.pldetail_root);
        contentCol = findViewById(R.id.pldetail_content);
        titleBar = findViewById(R.id.pldetail_title_bar);
        titleDivider = findViewById(R.id.pldetail_title_divider);
        headerTintView = findViewById(R.id.pl_header_tint);
        // 沉浸式：内容铺到状态栏之下（与组内页/播放页同口径），再由内容列
        // paddingTop 避让图标。不能用 fitsSystemWindows——它会在顶部留空隙，
        // 边到边下状态栏透明、露出的正是那条空隙底色
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        stickyBar = findViewById(R.id.pl_sticky_bar);
        stickyPlayTv = findViewById(R.id.pps_text);
        stickyRow = findViewById(R.id.pps_row);
        // 吸顶行排序键（与卡片首行双入口，组内页同款）
        stickySortTv = findViewById(R.id.pl_sticky_sort);
        stickySortTv.setOnClickListener(this);

        titleTv.setText(playlist.name);
        // 沉浸头：初始列表在顶，标题栏透明、歌名/计数/分隔线渐显（滚动后逐步现出）
        titleTv.setAlpha(0f);
        countTv.setAlpha(0f);

        findViewById(R.id.pldetail_back).setOnClickListener(this);
        // 拖动排序入口已改为「长按曲目行」（标题栏那个按钮去掉了）：
        // 长按进入多选/手动排序合并态，行尾出现把手
        // 多选态工具条：全选/全不选、移出歌单、取消
        findViewById(R.id.pl_select_all).setOnClickListener(this);
        findViewById(R.id.pl_select_remove).setOnClickListener(this);
        findViewById(R.id.pl_select_cancel).setOnClickListener(this);

        LinearLayoutManager lm = new LinearLayoutManager(this);
        rv.setLayoutManager(lm);
        rv.setAdapter(new EntryAdapter());
        // 拖动重排：只在把手(viewId=item_local_music_drag_handle)上启动，
        // 且仅在「拖动排序」态可用（见 setEntryReorderMode）
        entryTouchHelper = new ItemTouchHelper(new EntryDragCallback());
        entryTouchHelper.attachToRecyclerView(rv);
        // 标题栏渐显：header 随列表上滚时标题栏逐步现出实底+歌名（网易云同款行为）
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                updateTitleBarFade();
                updateStickyBar();
            }
        });
        // 吸顶播放全部行：点击行为与卡片内同款（整队重建播放）
        stickyRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (musicService == null || okCount == 0) {
                    Toast.makeText(PlaylistDetailActivity.this, "没有可播放的曲目", Toast.LENGTH_SHORT).show();
                    return;
                }
                List<LocalMusicBean> order = buildQueueOrder();
                musicService.playAtFromList(order, order.get(0));
            }
        });

        applyCoverTheme(null);
        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        initMiniBar();
        initGlassOverlay();
        // 状态栏避让要等布局完成才量得到 insets（onResume 还会再调一次兜底）
        contentCol.post(new Runnable() {
            @Override
            public void run() {
                applyStatusBarInset();
            }
        });
    }

    /** 液态玻璃覆盖层：绑定歌单内容层与迷你栏胶囊 */
    private void initGlassOverlay() {
        glassOverlay = findViewById(R.id.pldetail_glass_overlay);
        if (glassOverlay == null) {
            return;
        }
        glassOverlay.bind(findViewById(R.id.pldetail_content), findViewById(R.id.mini_bar));
    }

    /** 液态玻璃开关（与主页同款）：API33+ 真玻璃覆盖层；低版本退回 tint 玻璃底 */
    private void applyLiquidGlass() {
        boolean prefOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_LIQUID_GLASS, false);
        boolean nativeGlass = prefOn && android.os.Build.VERSION.SDK_INT >= 33 && glassOverlay != null;
        View capsule = findViewById(R.id.mini_bar);
        if (capsule != null) {
            capsule.setBackgroundResource(nativeGlass
                    ? R.drawable.floating_mini_bar_glass_outline
                    : (prefOn ? R.drawable.floating_mini_bar_glass_bg
                            : R.drawable.floating_mini_bar_bg));
        }
        if (glassOverlay != null) {
            glassOverlay.setBackdropColor(getColor(R.color.group_card_bg));
            glassOverlay.setGlassEnabled(nativeGlass);
            glassOverlay.setVisibility(nativeGlass ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 歌单可能被外部（如主页加入）改动，重读
        playlist = PlaylistStore.find(this, playlistId);
        if (playlist == null) {
            finish();
            return;
        }
        titleTv.setText(playlist.name);
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 液态玻璃开关（从设置页返回即时生效）
        applyLiquidGlass();
        // 状态栏色条：insets 高度在旋屏/分屏后可能变，回来时重新量一次
        applyStatusBarInset();
        // 玻璃重录一帧：浮层已不做无条件每帧重绘，内容变化后需显式推一次
        if (glassOverlay != null) {
            glassOverlay.invalidateBackdrop();
        }
        // 前台自愈：服务死过且绑定未感知（同进程断连不回调）时拉新实例
        if (bound && musicService != null && !musicService.isServiceAlive()) {
            rebindMusicService();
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
    protected void onStop() {
        // 只暂停黑胶旋转动画，不停服务也不摘监听（本页原来漏了这一钩子，
        // 后台仍在跑无限循环动画；由 MiniBarController 统一收口）
        if (miniBar != null) {
            miniBar.onHostStop();
        }
        super.onStop();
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
        // 取消黑胶旋转动画并解绑手势，避免 Animator 持有已销毁 View
        miniBar.destroy();
        super.onDestroy();
    }

    // ===== Service 回调（播放状态同步进悬浮栏） =====

    @Override
    public void onTrackChanged(int position) {
        miniBar.onTrackChanged(position);
        // 列表当前行高亮跟随（匹配到的条目才高亮）
        if (rv.getAdapter() != null) {
            rv.getAdapter().notifyDataSetChanged();
        }
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        // 迷你栏（播放/暂停图标 + 黑胶旋转）统一由 MiniBarController 处理
        miniBar.onPlaybackChanged(playing);
        // 当前播放行指示条：跳动/停帧随播放态切换（整刷含 header，bind 幂等无闪烁）
        if (rv.getAdapter() != null) {
            rv.getAdapter().notifyDataSetChanged();
        }
    }

    @Override
    public void onListLoaded() {
        // 重扫后匹配状态可能变化：重算（不退页，歌单条目独立于库存在）
        refreshUi();
    }

    @Override
    public void onPlayModeChanged(int mode) {
    }

    @Override
    public void onCoverLoaded(Bitmap cover) {
        miniBar.onCoverLoaded(cover);
    }

    /**
     * 把算出来的页面顶部色刷到状态栏，并按底色明暗切状态栏图标黑/白。
     *
     * 为什么不是"状态栏透明 + LAYOUT_FULLSCREEN 让页面铺上去"（试过，没用）：
     * 实测（API 37）状态栏整条恒为 {@code #F0F0F0}，正是主题里写死的
     * {@code android:statusBarColor=@color/black_light}——那条区域由**系统状态栏窗口**
     * 绘制，改 Window 背景、加 LAYOUT_FULLSCREEN 都盖不过它，{@code setStatusBarColor()}
     * 才是唯一能真正改到它的入口。
     *
     * 图标明暗：日间档顶色是"12% 基色 + 88% 白"的淡彩（很亮）→ 深色图标；
     * 夜间档顶色被压暗（×0.45）→ 浅色图标。用**感知亮度**判定而非日夜模式——
     * 深色封面的日间档也可能偏暗。
     */
    private void applyStatusBarColor(int color) {
        getWindow().setStatusBarColor(color); // 老系统（边到边未强制）直接生效
        boolean lightIcon = perceivedLuminance(color) > 0.6f;
        View decor = getWindow().getDecorView();
        int vis = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(lightIcon
                ? (vis | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                : (vis & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR));
    }

    /**
     * 让内容列避开状态栏：把状态栏高度设成它的 paddingTop。
     *
     * 为什么给内容列加 padding 而不是给根布局加：根布局要铺到屏幕物理顶（顶部渐变
     * 才能画进状态栏），只有内容列该往下让。顶部渐变覆盖层（pl_header_tint）是根布局
     * 的另一个子 view、不在内容列里，因此不受影响——它照样从 y=0 开始画，正好把状态栏
     * 与标题栏连成同色。做法与组内页、播放页同口径。
     *
     * 取不到 insets 时回退 0（宁可少让，也不要叠加错位）。布局后与 onResume 各调一次。
     */
    private void applyStatusBarInset() {
        if (contentCol == null) {
            return;
        }
        int top = 0;
        androidx.core.view.WindowInsetsCompat insets =
                androidx.core.view.ViewCompat.getRootWindowInsets(contentCol);
        if (insets != null) {
            top = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).top;
        }
        if (contentCol.getPaddingTop() != top) {
            contentCol.setPadding(contentCol.getPaddingLeft(), top,
                    contentCol.getPaddingRight(), contentCol.getPaddingBottom());
        }
        // 吸顶条与内容列同口径：它是根布局直接子项，topMargin 从屏幕物理顶算起，
        // 而标题栏底边（内容列内 57dp）实际在 inset+57dp 处——这里补上状态栏高度，
        // 吸顶条才钉在标题栏正下方而不是翘进状态栏里（组内页同款修复）
        if (stickyBar != null) {
            android.widget.FrameLayout.LayoutParams lp =
                    (android.widget.FrameLayout.LayoutParams) stickyBar.getLayoutParams();
            int want = top + dp(57);
            if (lp.topMargin != want) {
                lp.topMargin = want;
                stickyBar.setLayoutParams(lp);
            }
        }
    }
    /** 感知亮度（sRGB 加权，0=黑 1=白）：决定状态栏图标该黑还是该白 */
    private static float perceivedLuminance(int color) {
        return (0.299f * Color.red(color)
                + 0.587f * Color.green(color)
                + 0.114f * Color.blue(color)) / 255f;
    }

    /** 重算匹配 + 刷新计数与列表 */
    private void refreshUi() {
        if (playlist == null) {
            return;
        }
        // 条目数可能变（外部加入/移出）：显示序表重建（保持当前排序方式）
        rebuildOrder();
        matched.clear();
        if (musicService != null) {
            for (PlaylistStore.Entry e : playlist.entries) {
                LocalMusicBean b = musicService.findBeanByStableKey(e.stableKey);
                if (b == null) {
                    // stableKey 对不上（跨设备导入 URI/路径变了，或 M3U 导入无凭据）：
                    // 歌名+歌手兜底（多候选取专辑/时长一致者；不回写凭据）；
                    // 再反向试一次——M3U 的 EXTINF 有『歌手 - 歌名』与
                    // 『歌名 - 歌手』两种惯例，导入拆序不定，双向都试才能对上
                    b = musicService.findBeanByMeta(e.song, e.singer,
                            e.album, e.duration);
                    if (b == null && !e.singer.isEmpty()) {
                        b = musicService.findBeanByMeta(e.singer, e.song,
                                e.album, e.duration);
                    }
                }
                matched.add(b);
            }
        } else {
            for (int i = 0; i < playlist.entries.size(); i++) {
                matched.add(null);
            }
        }
        int ok = 0;
        for (LocalMusicBean b : matched) {
            if (b != null) {
                ok++;
            }
        }
        okCount = ok;
        countTv.setText(playlist.entries.size() + " 首 · 可播 " + ok);
        if (rv.getAdapter() != null) {
            rv.getAdapter().notifyDataSetChanged();
        }
    }

    // ==================== 迷你栏（组内页同款） ====================

    private void initMiniBar() {
        // 控件绑定/播放暂停/下一首/播放列表面板/黑胶旋转/滑动切歌/点击进播放页
        // 全部收在 MiniBarController（四页共用；本页只管底距 16dp）
        miniBar = new MiniBarController(this, R.id.pldetail_mini_bar,
                MINI_BAR_BOTTOM_PADDING_DP);
    }

    /** 标题栏渐显：header 消失比例控制实底/文字透明度；多选态固定实底 */
    private void updateTitleBarFade() {
        if (entrySelectMode) {
            return; // 多选态实底由 enter/exit 控制
        }
        float t = 1f;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof LinearLayoutManager
                && ((LinearLayoutManager) lm).findFirstVisibleItemPosition() == 0) {
            View v0 = ((LinearLayoutManager) lm).findViewByPosition(0);
            if (v0 != null) {
                // header 高度约 210dp，取 150dp 滚程内线性渐显
                t = -v0.getTop() / (dp(150));
                t = Math.max(0f, Math.min(1f, t));
            }
        }
        // 渐显实底=取色顶部色（与页面背景无缝；无取色时退主题色）
        int base = themeTopColor != 0 ? themeTopColor : getColor(R.color.black);
        titleBar.setBackgroundColor(((int) (255 * t)) << 24 | (base & 0x00FFFFFF));
        titleTv.setAlpha(t);
        countTv.setAlpha(t);
        titleDivider.setAlpha(t);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ==================== 封面头部（大封面+取色背景） ====================

    /** 自定义封面解码（带缓存；null=无自定义封面或解码失败） */
    private Bitmap decodedCover() {
        if (coverCache == null && playlist != null && !PlaylistStore.isFavorite(playlist)
                && playlist.cover != null) {
            try {
                byte[] d = Base64.decode(playlist.cover, Base64.NO_WRAP);
                coverCache = BitmapFactory.decodeByteArray(d, 0, d.length);
            } catch (Throwable t) {
                coverCache = null;
            }
        }
        return coverCache;
    }

    /**
     * 取色渐变背景（网易云歌单页同款）：封面 Palette 主色 → 日间淡彩渐变 /
     * 夜间压暗渐变；无封面退存储色。首曲封面异步取到后回调补一次。
     */
    private void applyCoverTheme(Bitmap src) {
        boolean fav = PlaylistStore.isFavorite(playlist);
        if (src == null) {
            src = decodedCover();
        }
        int base = fav ? 0xFFE8B4B4 : (playlist != null ? playlist.color : 0xFF5C8AE6);
        if (src != null) {
            try {
                Palette p = Palette.from(src).generate();
                if (p != null) {
                    base = p.getVibrantColor(base);
                    base = p.getMutedColor(base);
                }
            } catch (Throwable ignored) {
            }
        }
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        int top;
        if (night) {
            top = darken(base, 0.45f);
        } else {
            // 日间淡彩基调（网易云官方观感）：12% 基色浓度——旧 30% 在深色封面下
            // 整页明显偏深显黑（用户反馈）；深色氛围交给夜间档表现
            top = mixWhite(base, 0.12f);
        }
        // 背景双层（与组内页同款）：root=纯卡片色（列表再短/滚到底/底部 padding
        // 区均与列表同色，圆角同色隐形）；取色渐变只在顶部 189dp 覆盖层（=标题栏
        // 57+头部 132，恰在卡片顶边处渐变到位卡片色，无缝衔接）
        int card = getColor(R.color.group_card_bg);
        rootLayout.setBackgroundColor(card);
        if (headerTintView != null) {
            headerTintView.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, card}));
        }
        themeTopColor = top; // 多选态标题栏无缝配色（与页面顶部同色）
        // 状态栏跟随页面顶部色（取色会随封面变化多次调用，这里每次都同步）
        applyStatusBarColor(top);
    }

    /** 基色向白混合（ratio=基色保留浓度）：日间头部柔和淡彩 */
    private static int mixWhite(int color, float keep) {
        int r = (int) (Color.red(color) * keep + 255 * (1 - keep));
        int g = (int) (Color.green(color) * keep + 255 * (1 - keep));
        int b = (int) (Color.blue(color) * keep + 255 * (1 - keep));
        return Color.rgb(r, g, b);
    }

    private static int darken(int color, float factor) {
        return Color.rgb((int) (Color.red(color) * factor),
                (int) (Color.green(color) * factor),
                (int) (Color.blue(color) * factor));
    }

    /** 头部绑定：大封面三档（自定义>首曲>兜底色块+首字，fav 固定粉渐变+红心）。
     *  播放全部已挪进歌曲列表卡片首行（bindPlayAll） */
    private void bindHeader(final HeaderVH h) {
        final boolean fav = PlaylistStore.isFavorite(playlist);
        h.nameTv.setText(playlist.name);
        h.countTv.setText(playlist.entries.size() + " 首 · 可播 " + okCount);

        // 兜底态设置（三档命中前的基础视觉；封面取到即被覆盖）：
        // fav=粉渐变+红心兑底（点击提示不可换）；普通=存储色块+首字（点击换图菜单）
        GradientDrawable fall;
        if (fav) {
            fall = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFFF8DEDE, 0xFFF1B0B4});
            h.avatarTv.setText("");
            h.icon.setImageResource(R.drawable.ic_wyy_fav_music);
            h.icon.setColorFilter(0xFFEC4141, android.graphics.PorterDuff.Mode.SRC_IN);
            h.icon.setVisibility(View.VISIBLE);
            h.coverIv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Toast.makeText(PlaylistDetailActivity.this,
                            "默认歌单封面不可更换", Toast.LENGTH_SHORT).show();
                }
            });
        } else {
            fall = new GradientDrawable();
            fall.setShape(GradientDrawable.RECTANGLE);
            fall.setColor(playlist.color);
            h.avatarTv.setText(playlist.name.isEmpty() ? "♪" : playlist.name.substring(0, 1));
            h.icon.setVisibility(View.GONE);
            h.coverIv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!entrySelectMode) {
                        showCoverMenu();
                    }
                }
            });
        }
        fall.setCornerRadius(dp(8));
        h.avatarTv.setBackground(fall);
        h.avatarTv.setVisibility(View.VISIBLE);
        h.coverIv.setImageResource(R.drawable.wyy_cover_blank);

        // 封面三档：fav 也走首曲封面（红心/色块仅兑底，封面取到即让位）
        if (!fav && decodedCover() != null) {
            // 一档：自定义封面（相册选图，fav 不适用）
            h.avatarTv.setVisibility(View.GONE);
            h.icon.setVisibility(View.GONE);
            h.coverIv.setImageBitmap(decodedCover());
            applyCoverTheme(null);
            return;
        }
        if (firstCover != null) {
            // 二档：首曲封面缓存（fav 同样走此档；红心兑底让位）
            h.avatarTv.setVisibility(View.GONE);
            h.icon.setVisibility(View.GONE);
            h.coverIv.setImageBitmap(firstCover);
            applyCoverTheme(null);
            return;
        }
        // 三档：兑底（色块/红心已就位）+ 首曲封面异步首载（成功后回调刷 header）
        applyCoverTheme(null);
        if (musicService != null && coverLoadingTag == null) {
            for (final PlaylistStore.Entry e : playlist.entries) {
                LocalMusicBean bean = musicService.findBeanByStableKey(e.stableKey);
                if (bean == null) {
                    // 与 refreshUi 同口径：stableKey 对不上时歌名+歌手兜底
                    //（含反向二次尝试，兼顾 M3U 两种拆序惯例）
                    bean = musicService.findBeanByMeta(e.song, e.singer,
                            e.album, e.duration);
                    if (bean == null && !e.singer.isEmpty()) {
                        bean = musicService.findBeanByMeta(e.singer, e.song,
                                e.album, e.duration);
                    }
                }
                if (bean != null && bean.getPath() != null) {
                    final LocalMusicBean coverBean = bean; // 匿名类捕获用（bean 需重赋值非 final）
                    coverLoadingTag = "h";
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            final Bitmap result = CoverLoader.load(
                                    PlaylistDetailActivity.this, coverBean, 720);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    coverLoadingTag = null;
                                    if (result == null || (!PlaylistStore.isFavorite(playlist)
                                            && decodedCover() != null)) {
                                        return; // 无结果或期间已设自定义封面：丢弃
                                    }
                                    firstCover = result;
                                    applyCoverTheme(result);
                                    if (rv.getAdapter() != null
                                            && ((LinearLayoutManager) rv.getLayoutManager())
                                            .findFirstVisibleItemPosition() <= 0) {
                                        // header 在可视区：直接刷 header 单项（不整刷，避免多选中闪列表）
                                        rv.getAdapter().notifyItemChanged(0);
                                    }
                                }
                            });
                        }
                    }).start();
                    break;
                }
            }
        }
    }

    /** 封面操作菜单：更换封面（SAF）/ 恢复默认封面 */
    private void showCoverMenu() {
        boolean has = playlist.cover != null;
        final String[] items = has ? new String[]{"更换封面", "恢复默认封面"}
                : new String[]{"更换封面"};
        DialogDim.attach(this, new androidx.appcompat.app.AlertDialog.Builder(
                this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("歌单封面")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) {
                            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                            it.addCategory(Intent.CATEGORY_OPENABLE);
                            it.setType("image/*");
                            startActivityForResult(
                                    Intent.createChooser(it, "选择封面图片"), REQ_PICK_PL_COVER);
                        } else if (which == 1) {
                            playlist.cover = null;
                            coverCache = null;
                            PlaylistStore.update(PlaylistDetailActivity.this, playlist);
                            applyCoverTheme(null);
                            if (rv.getAdapter() != null) {
                                rv.getAdapter().notifyDataSetChanged();
                            }
                            Toast.makeText(PlaylistDetailActivity.this,
                                    "已恢复默认封面", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 相册图 → 封面 base64（长边≤720/JPEG 85：SP 存储体积与观感的平衡，
     *  48dp 头像+116dp 头部下 720px 绰绰有余；歌曲内嵌封面不受此限） */
    private String uriToCoverBase64(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) {
                return null;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, o);
            in.close();
            int sample = 1;
            while (o.outWidth / (float) sample > 1440 || o.outHeight / (float) sample > 1440) {
                sample *= 2;
            }
            in = getContentResolver().openInputStream(uri);
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o2);
            in.close();
            if (bmp == null) {
                return null;
            }
            float max = Math.max(bmp.getWidth(), bmp.getHeight());
            if (max > 720f) {
                float sc = 720f / max;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.round(bmp.getWidth() * sc),
                        Math.round(bmp.getHeight() * sc), true);
                if (scaled != null) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos);
            bmp.recycle();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_PL_COVER) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                return;
            }
            String b64 = uriToCoverBase64(data.getData());
            if (b64 == null) {
                Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show();
                return;
            }
            playlist.cover = b64;
            coverCache = null;
            PlaylistStore.update(this, playlist);
            applyCoverTheme(null);
            if (rv.getAdapter() != null) {
                rv.getAdapter().notifyDataSetChanged();
            }
            Toast.makeText(this, "封面已更换", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (id == R.id.pldetail_back) {
            finish();
            // 迷你栏三个按钮的点击已由 MiniBarController 直接挂监听，不走这里
        } else if (id == R.id.pl_sticky_sort) {
            showSortMenu(v);
        } else if (id == R.id.pl_select_all) {
            // 全选/全不选切换（全选=当前全部条目，含未匹配的）
            if (!entrySelectMode) {
                return;
            }
            if (entrySelected.size() >= playlist.entries.size()) {
                entrySelected.clear();
            } else {
                entrySelected.clear();
                for (int i = 0; i < playlist.entries.size(); i++) {
                    entrySelected.add(i);
                }
            }
            if (rv.getAdapter() != null) {
                rv.getAdapter().notifyDataSetChanged();
            }
            updateEntrySelectCount();
        } else if (id == R.id.pl_select_remove) {
            batchRemoveSelected();
        } else if (id == R.id.pl_select_cancel) {
            exitEntrySelectMode();
        }
    }

    // ==================== 曲目列表（含多选态） ====================

    /** 多选模式：选中集合存条目索引（rv position - 1；每次变更后整刷，移除时同步清理） */
    private boolean entrySelectMode = false;
    private final java.util.HashSet<Integer> entrySelected = new java.util.HashSet<>();

    private class EntryAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private static final int TYPE_HEADER = 0;    // 大封面头部（随列表滚动）
        private static final int TYPE_ENTRY = 1;     // 曲目行
        private static final int TYPE_PLAY_ALL = 2;  // 播放全部行（卡片首行，上圆角）

        @Override
        public int getItemViewType(int position) {
            if (position == 0) {
                return TYPE_HEADER;
            }
            return position == 1 ? TYPE_PLAY_ALL : TYPE_ENTRY;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            LayoutInflater li = LayoutInflater.from(PlaylistDetailActivity.this);
            if (viewType == TYPE_HEADER) {
                return new HeaderVH(li.inflate(R.layout.item_playlist_header, parent, false));
            }
            if (viewType == TYPE_PLAY_ALL) {
                return new PlayAllVH(li.inflate(R.layout.item_playlist_play_all, parent, false));
            }
            return new EntryVH(li.inflate(R.layout.item_local_music, parent, false));
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            int type = getItemViewType(position);
            if (type == TYPE_HEADER) {
                bindHeader((HeaderVH) holder);
                return;
            }
            if (type == TYPE_PLAY_ALL) {
                bindPlayAll((PlayAllVH) holder);
                return;
            }
            // 条目索引（选中集/条目操作均用此坐标；0=header 1=播放全部行）
            // → 经 entryOrder 映射成条目真实索引；排序只动显示序，选中集/移出/
            // 三点操作全用真实索引不漂移；playingHere=当前播放行标识（渲染尾部上色）
        final int displayPos = position - 2;
        final int entryPos = entryOrder.get(displayPos);
        boolean playingHere = false;
        final PlaylistStore.Entry e = playlist.entries.get(entryPos);
            final LocalMusicBean bean = matched.get(entryPos);
            boolean ok = bean != null;
            EntryVH h = (EntryVH) holder;

            // 多选态：序号区换复选图标；行底浅红叠加；行点击切选中（不播放）；
            // 三点隐藏（其菜单「移出歌单」会移动条目索引，多选中触发致选中集错位）
            if (entrySelectMode) {
                // 渲染与点击统一用 entryPos 坐标（选中集合存条目索引）：
                // 旧代码这里误用 rv position（含 header 偏移），
                // 点第 N 行时渲染检查的是第 N+1 行的选中态 → 勾选滞后一行的根源
                boolean sel = entrySelected.contains(entryPos);
                boolean last = displayPos == playlist.entries.size() - 1;
                h.itemView.setBackgroundResource(sel
                        ? (last ? R.drawable.group_card_bottom_sel : R.drawable.group_card_mid_sel)
                        : (last ? R.drawable.group_card_bottom : R.drawable.group_card_mid));
                h.numTv.setVisibility(View.GONE);
                h.indicatorIv.setVisibility(View.VISIBLE);
                android.graphics.drawable.GradientDrawable cbBg =
                        new android.graphics.drawable.GradientDrawable();
                cbBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                if (sel) {
                    cbBg.setColor(getColor(R.color.neteas_red));
                    h.indicatorIv.setImageResource(R.drawable.ic_check_white);
                } else {
                    cbBg.setColor(0x00000000);
                    cbBg.setStroke(Math.max(1, (int) (1.2f * getResources()
                            .getDisplayMetrics().density)), getColor(R.color.grey_light));
                    h.indicatorIv.setImageResource(android.R.color.transparent);
                }
                h.indicatorIv.setBackground(cbBg);
                h.itemView.setOnClickListener(v -> {
                    if (entrySelected.contains(entryPos)) {
                        entrySelected.remove(entryPos);
                    } else {
                        entrySelected.add(entryPos);
                    }
                    rv.getAdapter().notifyDataSetChanged();
                    updateEntrySelectCount();
                });
                h.itemView.setOnLongClickListener(v -> true); // 多选态长按无操作
                h.moreIv.setVisibility(View.GONE);
                // 长按进来的合并态：多选的同时行尾也要出现拖动把手（只从把手起拖，
                // 点行仍是勾选）。把手必须在这个分支里也挂触摸监听才拖得动——
                // 旧版只在常态分支绑定（拖动排序靠标题栏按钮进态，走的正是常态分支），
                // 合并态下漏了 → "长按进去却没有拖动按钮/按下去没反应"
                h.dragHandleIv.setVisibility(entryReorderMode ? View.VISIBLE : View.GONE);
                h.dragHandleIv.setOnTouchListener((v, ev) -> {
                    if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                            && entryReorderMode && entryTouchHelper != null) {
                        entryTouchHelper.startDrag(h);
                    }
                    return false;
                });
            } else {
                h.itemView.setBackgroundResource(displayPos == playlist.entries.size() - 1
                        ? R.drawable.group_card_bottom : R.drawable.group_card_mid);
                h.numTv.setText(String.valueOf(displayPos + 1));
                // 拖动排序态：行尾把手出现、三点隐藏（同槽位互斥），
                // 点行不播放（避免拖完手一抖就切歌）
                h.dragHandleIv.setVisibility(entryReorderMode ? View.VISIBLE : View.GONE);
                h.moreIv.setVisibility(entryReorderMode ? View.GONE : View.VISIBLE);
                // 当前播放行标识（曲库同款）：序号隐去、序号区换跳动指示条
                //（暂停停首帧），歌名变红（颜色在渲染尾部统一上色）；
                // 条目按 stableKey 与当前曲目对号（未匹配行不可能命中）
                LocalMusicBean cur = musicService != null ? musicService.getCurrentTrack() : null;
                playingHere = bean != null && cur != null && cur.getStableKey() != null
                        && cur.getStableKey().equals(bean.getStableKey());
                h.numTv.setVisibility(playingHere ? View.INVISIBLE : View.VISIBLE);
                if (playingHere) {
                    h.indicatorIv.setVisibility(View.VISIBLE);
                    if (musicService.isPlaying()) {
                        h.indicatorIv.setImageResource(R.drawable.ic_playing_anim);
                        ((android.graphics.drawable.AnimationDrawable)
                                h.indicatorIv.getDrawable()).start();
                    } else {
                        h.indicatorIv.setImageResource(R.drawable.ic_playing_frame1);
                    }
                } else {
                    h.indicatorIv.setVisibility(View.GONE);
                }
                h.indicatorIv.setBackground(null);
                h.itemView.setOnClickListener(v -> {
                    if (bean == null) {
                        Toast.makeText(PlaylistDetailActivity.this,
                                "本地未找到该文件（保留信息，可等待重新扫描）",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (musicService != null) {
                        musicService.playAtFromList(buildQueueOrder(), bean);
                    }
                });
                // 长按进入多选（批量移出歌单）
                h.itemView.setOnLongClickListener(v -> {
                    enterEntrySelectMode(entryPos);
                    return true;
                });
                // 拖动排序态：把手出现在 ⋮ 的同槽位，两者互斥
                h.moreIv.setVisibility(entryReorderMode ? View.GONE : View.VISIBLE);
                h.moreIv.setOnClickListener(v -> showEntryMenu(h.moreIv, entryPos, bean, e));
                // 把手：按下即起拖（配合 isLongPressDragEnabled=false 的"必须按把手"）
                h.dragHandleIv.setOnTouchListener((v, ev) -> {
                    if (ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                            && entryReorderMode && entryTouchHelper != null) {
                        entryTouchHelper.startDrag(h);
                    }
                    return false;
                });
            }
            // 内容渲染照常走完（多选态同 Normal 行显示歌名/歌手/时长/音质，口径同曲库多选）
            h.songTv.setText(e.song);
            // 当前播放行红字（曲库同款）；未匹配行维持灰
            h.songTv.setTextColor(playingHere ? getColor(R.color.neteas_red)
                    : (ok ? getColor(R.color.white) : getColor(R.color.grey_light)));
            h.singerTv.setText(ok ? bean.getSinger() + " - " + bean.getAlbum()
                    : TextUtilsSafe.concat(e.singer, e.album));
            h.durationTv.setText(e.duration);
            // 音质：匹配时按 bean 分档（与曲库/迷你栏同体系：Hi-Res/无损/320K 官方徽标，
            // 192K/128K 灰胶囊）；未匹配显示「无音源」灰胶囊（同 192K 规格三字标）
            if (ok) {
                String q = bean.getQuality();
                boolean hasQ = q != null && !q.isEmpty();
                boolean badge = "Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q);
                h.qualityIv.setVisibility(hasQ && badge ? View.VISIBLE : View.GONE);
                h.qualityTv.setVisibility(hasQ && !badge ? View.VISIBLE : View.GONE);
                if (badge) {
                    if ("Hi-Res".equals(q)) {
                        h.qualityIv.setImageResource(R.drawable.ic_wyy_hires);
                    } else if ("无损".equals(q)) {
                        h.qualityIv.setImageResource(R.drawable.ic_wyy_sq);
                    } else {
                        h.qualityIv.setImageResource(R.drawable.ic_wyy_hq);
                    }
                } else if (hasQ) {
                    h.qualityTv.setText(q);
                }
            } else {
                h.qualityIv.setVisibility(View.GONE);
                h.qualityTv.setVisibility(View.VISIBLE);
                h.qualityTv.setText("无音源");
            }
            // 匹配态：可播正常色；未匹配灰且时长后缀标注文件缺失
            //（歌名色已在上方统一处理：播放行红/可播白/未匹配灰）
            h.singerTv.setTextColor(getColor(R.color.grey_light));
            h.durationTv.setTextColor(ok ? getColor(R.color.grey_light) : 0xFF777777);
        }

        @Override
        public int getItemCount() {
            // +2 = 头部项 + 播放全部行
            return playlist == null ? 0 : playlist.entries.size() + 2;
        }
    }

    // ==================== 列表排序（组内页同款：卡片首行 + 吸顶双入口，视图序不写盘） ====================

    // ==================== 拖动排序（改真实存储顺序，落盘） ====================

    /** 是否处于「拖动排序」态：行尾显示把手、三点隐藏、点行不播放 */
    private boolean entryReorderMode = false;

    /** 拖动助手引用：把手的按下事件要调 startDrag 才能起拖 */
    private ItemTouchHelper entryTouchHelper;

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 拖动重排回调：把拖动结果写进 playlist.entries 并落盘。
     *  只处理条目（前两项是头部与播放全部行，不可拖） */
    private class EntryDragCallback extends ItemTouchHelper.SimpleCallback {

        EntryDragCallback() {
            super(ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0);
        }

        @Override
        public boolean isLongPressDragEnabled() {
            return false; // 必须按住把手，避免和点行/长按多选抢手势
        }

        @Override
        public boolean isItemViewSwipeEnabled() {
            return false;
        }

        @Override
        public int getMovementFlags(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
            int pos = vh.getBindingAdapterPosition();
            // 头两项（头部/播放全部行）不给拖动标志
            if (pos < 2) {
                return makeMovementFlags(0, 0);
            }
            return super.getMovementFlags(rv, vh);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh,
                              @NonNull RecyclerView.ViewHolder target) {
            int fromDisplay = vh.getBindingAdapterPosition() - 2;
            int toDisplay = target.getBindingAdapterPosition() - 2;
            if (toDisplay < 0 || fromDisplay < 0
                    || fromDisplay >= entryOrder.size() || toDisplay >= entryOrder.size()) {
                return false;
            }
            // 必须同时搬运三份「按条目下标」的数据，否则行内会出现错配：
            //   entryOrder —— 显示位置 → 条目下标
            //   entries    —— 歌名（直接取条目字段）
            //   matched    —— 歌手/专辑/音质（按同一下标取匹配到的 bean）
            // 只搬 entries 时，歌名跟着走了、歌手还留在原下标，实测就是
            // "歌名是A、歌手是B"。写盘仍在 clearView 做一次。
            Integer moved = entryOrder.remove(fromDisplay);
            entryOrder.add(toDisplay, moved);
            if (playlist != null
                    && fromDisplay < playlist.entries.size()
                    && toDisplay < playlist.entries.size()) {
                PlaylistStore.Entry movedEntry = playlist.entries.remove(fromDisplay);
                playlist.entries.add(toDisplay, movedEntry);
            }
            if (fromDisplay < matched.size() && toDisplay < matched.size()) {
                LocalMusicBean movedBean = matched.remove(fromDisplay);
                matched.add(toDisplay, movedBean);
            }
            // 选中集是按「条目下标」存的，而上面把数据整体搬了一格：同步平移
            // 选中集，勾选才会跟着那首歌走。不搬的表现就是"歌拖走了、勾选钉在
            // 原位"（歌单页没这问题——那边选中集存的是歌单 id，天然跟着走）
            shiftEntrySelection(fromDisplay, toDisplay);
            rv.getAdapter().notifyItemMoved(fromDisplay + 2, toDisplay + 2);
            return true;
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int direction) {
            // 不支持滑动删除
        }

        @Override
        public void clearView(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
            super.clearView(rv, vh);
            // 拖动结束：entries 在 onMove 里已随拖动同步搬好（天然序），
            // 这里只需按最终显示序重建索引表并落盘。
            if (playlist == null) {
                return;
            }
            // 重排后回到自然序显示（索引全部对齐）
            sortField = 0;
            rebuildOrder();
            // 只重绑受影响区间：拖动刚结束时整表 notifyDataSetChanged 会让
            // 复用中的行沿用上一行已渲染的文案（实测出现"歌名是A、歌手是B"的
            // 错配，退出重进则完全正常——数据本身是对的，纯刷新问题）。
            // 逐位置重绑能强制每个 ViewHolder 用当前 position 的数据重绘。
            if (rv.getAdapter() != null) {
                rv.getAdapter().notifyItemRangeChanged(2, entryOrder.size());
            }
            PlaylistStore.update(PlaylistDetailActivity.this, playlist);
        }
    }

    /**
     * 拖动一步后同步平移选中集。
     *
     * 选中集存的是条目下标（与 entries 同坐标），而拖动是 remove+insert：
     * [from,to] 之间的条目整体让位一格。所以除了被拖的那一项要改下标，
     * 区间内的其它选中项也要跟着平移，否则勾选会停在下标上（看着就是
     * "歌拖走了、勾选留在原地"）。
     */
    private void shiftEntrySelection(int from, int to) {
        if (entrySelected.isEmpty() || from == to) {
            return;
        }
        java.util.HashSet<Integer> moved = new java.util.HashSet<>();
        for (Integer i : entrySelected) {
            if (i == null) {
                continue;
            }
            if (i == from) {
                moved.add(to); // 被拖的那一项
            } else if (from < to) {
                // 往下拖：区间 (from, to] 的条目各上移一位
                moved.add(i > from && i <= to ? i - 1 : i);
            } else {
                // 往上拖：区间 [to, from) 的条目各下移一位
                moved.add(i >= to && i < from ? i + 1 : i);
            }
        }
        entrySelected.clear();
        entrySelected.addAll(moved);
    }

    /** 排序菜单（组内页同款）：默认 / 歌名 / 歌手；当前项红字标出；点当前项切升降序；
     *  多选态不响应（先完成多选再排序） */
    private void showSortMenu(View anchor) {
        if (entrySelectMode) {
            return;
        }
        final String dir = sortAsc ? " ↑" : " ↓";
        String[] labels = {
                "默认",
                sortField == 1 ? "歌名" + dir : "歌名",
                sortField == 2 ? "歌手" + dir : "歌手",
        };
        int active = sortField == 1 ? 1 : sortField == 2 ? 2 : 0;
        SortMenu.show(this, anchor, labels, active, new SortMenu.OnPick() {
            @Override
            public void onPick(int index) {
                if (index == 0) {
                    sortField = 0;
                    sortAsc = true;
                } else {
                    // 同项再点切方向（组内页同款）
                    sortAsc = sortField != index || !sortAsc;
                    sortField = index;
                }
                rebuildOrder();
                if (rv.getAdapter() != null) {
                    rv.getAdapter().notifyDataSetChanged();
                }
            }
        });
    }

    /** 重建显示顺序表：默认=自然序（添加顺序）；歌名/歌手按 Collator 中文
     *  拼音序（与曲库/组内页同规则），歌手序次级按歌名；只影响显示与播放
     *  队列，不改歌单存储顺序（退出页面即恢复） */
    private void rebuildOrder() {
        entryOrder.clear();
        if (playlist != null) {
            for (int i = 0; i < playlist.entries.size(); i++) {
                entryOrder.add(i);
            }
        }
        if (sortField != 0 && playlist != null && !playlist.entries.isEmpty()) {
            final java.text.Collator coll =
                    java.text.Collator.getInstance(java.util.Locale.CHINA);
            final int f = sortField;
            java.util.Collections.sort(entryOrder, new java.util.Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    PlaylistStore.Entry ea = playlist.entries.get(a);
                    PlaylistStore.Entry eb = playlist.entries.get(b);
                    String ka = f == 1 ? nullSafe(ea.song) : nullSafe(ea.singer);
                    String kb = f == 1 ? nullSafe(eb.song) : nullSafe(eb.singer);
                    // 拼音混排（中英同序，"阿"="a"）：与曲库/分组排序同口径
                    int cmp = PinyinSortUtil.compare(ka, kb, coll);
                    if (cmp == 0 && f == 2) {
                        cmp = PinyinSortUtil.compare(nullSafe(ea.song), nullSafe(eb.song), coll);
                    }
                    return sortAsc ? cmp : -cmp;
                }
            });
        }
        updateSortText();
    }

    /** 排序按钮状态（卡片首行 + 吸顶行双入口同步）：非默认排序染主题红；
     *  当前字段与方向由菜单里的红字项承担 */
    private void updateSortText() {
        boolean custom = sortField != 0;
        SortMenu.tintSortIcon(this, sortBtn, custom);
        SortMenu.tintSortIcon(this, stickySortTv, custom);
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    // ==================== 条目多选（长按进入，批量移出歌单） ====================

    private void enterEntrySelectMode(int firstPos) {
        entrySelectMode = true;
        entrySelected.clear();
        entrySelected.add(firstPos);
        findViewById(R.id.pl_title_normal).setVisibility(View.GONE);
        findViewById(R.id.pl_title_select).setVisibility(View.VISIBLE);
        // 多选态标题栏固定取色实底（与页面顶部无缝；渐显逻辑由 exit 恢复）
        titleBar.setBackgroundColor(themeTopColor != 0 ? themeTopColor : getColor(R.color.black));
        // 长按进的是「多选 + 手动排序」合并态：行尾把手同时可用（只从把手起拖，
        // 点行仍旧是勾选）。歌名/歌手是视图序、不写盘，先切回默认序再允许拖动，
        // 否则拖出来的存储顺序与眼前看到的顺序对不上。
        if (sortField != 0) {
            sortField = 0;
            sortAsc = true;
            rebuildOrder();
            toast("已切回默认顺序，可拖动行尾把手调整歌单顺序");
        }
        entryReorderMode = true;
        if (rv.getAdapter() != null) {
            rv.getAdapter().notifyDataSetChanged();
        }
        updateEntrySelectCount();
        updateStickyBar();
    }

    private void exitEntrySelectMode() {
        if (!entrySelectMode) {
            return;
        }
        entrySelectMode = false;
        entrySelected.clear();
        entryReorderMode = false; // 退出多选即摘掉拖动把手（拖动只在合并态可用）
        findViewById(R.id.pl_title_select).setVisibility(View.GONE);
        findViewById(R.id.pl_title_normal).setVisibility(View.VISIBLE);
        if (rv.getAdapter() != null) {
            rv.getAdapter().notifyDataSetChanged();
        }
        updateTitleBarFade(); // 回到滚动位置对应的渐显态
        updateStickyBar();
    }

    private void updateEntrySelectCount() {
        android.widget.TextView countTv = findViewById(R.id.pl_select_count);
        countTv.setText("已选 " + entrySelected.size() + " 首");
        // 全选勾选框画态（工具条左侧，与列表行勾选圈同款视觉）
        paintSelectAllBox((ImageView) findViewById(R.id.pl_select_all),
                playlist != null && !playlist.entries.isEmpty()
                        && entrySelected.size() >= playlist.entries.size());
    }

    /** 多选工具条全选勾选框画态：全选=红底白勾、未全选（含部分）=灰圈空心 */
    private void paintSelectAllBox(ImageView iv, boolean allSelected) {
        if (iv == null) {
            return;
        }
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (allSelected) {
            bg.setColor(getColor(R.color.neteas_red));
            iv.setImageResource(R.drawable.ic_check_white);
        } else {
            bg.setColor(0x00000000);
            bg.setStroke(Math.max(1, (int) (1.2f * getResources()
                    .getDisplayMetrics().density)), getColor(R.color.grey_light));
            iv.setImageResource(android.R.color.transparent);
        }
        iv.setBackground(bg);
    }

    /** 批量移出：倒序删除（大索引先删，避免索引位移错删）后一次性落盘 */
    private void batchRemoveSelected() {
        if (entrySelected.isEmpty()) {
            Toast.makeText(this, "还没有选中条目", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<Integer> idx = new java.util.ArrayList<>(entrySelected);
        java.util.Collections.sort(idx);
        java.util.Collections.reverse(idx); // 大→小倒序安全删
        int n = 0;
        for (Integer i : idx) {
            if (i < playlist.entries.size()) {
                playlist.entries.remove(i.intValue());
                n++;
            }
        }
        PlaylistStore.update(this, playlist);
        refreshUi();
        exitEntrySelectMode();
        Toast.makeText(this, "已移出 " + n + " 首", Toast.LENGTH_SHORT).show();
    }

    /** 未匹配条目的歌手-专辑拼接（空值安全） */
    private static class TextUtilsSafe {
        static String concat(String a, String b) {
            boolean ha = a != null && !a.isEmpty();
            boolean hb = b != null && !b.isEmpty();
            if (ha && hb) {
                return a + " - " + b;
            }
            if (ha) {
                return a;
            }
            if (hb) {
                return b;
            }
            return "本地未匹配";
        }
    }

    private static class EntryVH extends RecyclerView.ViewHolder {
        TextView numTv, songTv, singerTv, durationTv;
        ImageView indicatorIv, moreIv;
        ImageView dragHandleIv;   // 拖动排序把手（与 moreIv 同槽位互斥）
        ImageView qualityIv;
        TextView qualityTv;

        EntryVH(View v) {
            super(v);
            numTv = v.findViewById(R.id.item_local_music_num);
            songTv = v.findViewById(R.id.item_local_music_song);
            singerTv = v.findViewById(R.id.item_local_music_singer);
            durationTv = v.findViewById(R.id.item_local_music_duration);
            indicatorIv = v.findViewById(R.id.item_local_music_indicator);
            moreIv = v.findViewById(R.id.item_local_music_more);
            dragHandleIv = v.findViewById(R.id.item_local_music_drag_handle);
            qualityIv = v.findViewById(R.id.item_local_music_quality_icon);
            qualityTv = v.findViewById(R.id.item_local_music_quality_text);
        }
    }

    /** 头部 ViewHolder：大封面 + 歌单名/数量（播放全部已挪进卡片首行） */
    private static class HeaderVH extends RecyclerView.ViewHolder {
        final com.google.android.material.imageview.ShapeableImageView coverIv;
        final TextView avatarTv; // 兜底色块+首字
        final ImageView icon;    // 默认歌单红心层
        final TextView nameTv, countTv;

        HeaderVH(View v) {
            super(v);
            coverIv = v.findViewById(R.id.plh_cover);
            avatarTv = v.findViewById(R.id.plh_avatar);
            icon = v.findViewById(R.id.plh_icon);
            nameTv = v.findViewById(R.id.plh_name);
            countTv = v.findViewById(R.id.plh_count);
        }
    }

    /** 播放全部行 ViewHolder（卡片首行：红渐变圆键+可播计数，日夜双态文字） */
    private static class PlayAllVH extends RecyclerView.ViewHolder {
        final TextView playAllTv;
        final ImageView sortTv; // 排序图标（组内页同款）
        final View row;

        PlayAllVH(View v) {
            super(v);
            playAllTv = v.findViewById(R.id.ppa_text);
            sortTv = v.findViewById(R.id.ppa_sort);
            row = v.findViewById(R.id.ppa_row);
        }
    }

    /** 卡片首行绑定：播放全部 + 排序键（组内页同款；吸顶行文案同步） */
    private void bindPlayAll(final PlayAllVH h) {
        // 中文全角括号 + 「首」：与曲库工具条、组内页播放全部行同款文案
        String text = "播放全部（" + okCount + " 首）";
        h.playAllTv.setText(text);
        if (stickyPlayTv != null) {
            stickyPlayTv.setText(text);
        }
        // 排序键：holder 唯一（播放全部行仅一项），引用交给文案同步器
        sortBtn = h.sortTv;
        sortBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSortMenu(v);
            }
        });
        updateSortText();
        h.row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (musicService == null || okCount == 0) {
                    Toast.makeText(PlaylistDetailActivity.this,
                            "没有可播放的曲目", Toast.LENGTH_SHORT).show();
                    return;
                }
                List<LocalMusicBean> order = buildQueueOrder();
                musicService.playAtFromList(order, order.get(0));
            }
        });
    }

    /** 吸顶播放全部行显隐：卡片内播放全部行（rv position 1）滚出顶部时
     *  显示吸顶钉在标题栏下；回滚到顶部隐藏；多选态隐藏（工具条顶替） */
    private void updateStickyBar() {
        if (stickyBar == null) {
            return;
        }
        boolean show;
        if (entrySelectMode) {
            show = false;
        } else {
            RecyclerView.LayoutManager lm = rv.getLayoutManager();
            if (lm instanceof LinearLayoutManager) {
                LinearLayoutManager llm = (LinearLayoutManager) lm;
                int first = llm.findFirstVisibleItemPosition();
                if (first > 1) {
                    show = true; // 播放全部行已在视口上方外
                } else {
                    View v = llm.findViewByPosition(1);
                    show = v != null && v.getTop() < 0;
                }
            } else {
                show = false;
            }
        }
        if ((stickyBar.getVisibility() == View.VISIBLE) != show) {
            stickyBar.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    /** 构造歌单序播放队列（仅可播条目，按当前显示顺序——含排序态） */
    private List<LocalMusicBean> buildQueueOrder() {
        List<LocalMusicBean> order = new ArrayList<>();
        if (playlist != null) {
            for (int i = 0; i < playlist.entries.size(); i++) {
                // 防御：显示序表与条目数不一致时回退自然序
                int idx = i < entryOrder.size() ? entryOrder.get(i) : i;
                LocalMusicBean b = idx < matched.size() ? matched.get(idx) : null;
                if (b != null) {
                    order.add(b);
                }
            }
        }
        return order;
    }

    /** 条目三点菜单：下一首播放 / 添加至播放列表 / 移出歌单。
     *  图标与其他页同款：下一首=ic_wyy_next、播放列表=ic_wyy_playlist、
     *  移出歌单=ic_wyy_delete（移出语义）；tint 日夜自适应（公共工具） */
    private void showEntryMenu(View anchor, final int position,
                               final LocalMusicBean bean, final PlaylistStore.Entry entry) {
        // 悬浮窗风格菜单（与全 App 弹窗同款圆角描边）
        // 图标随 add 链式设置：未匹配条目不 add 0/1 两项，若沿用 add 后再
        // findItem(0/1).setIcon 的写法会拿到 null → NPE 闪退（本次修复点）
        PopupMenu pm = new PopupMenu(this, anchor);
        if (bean != null) {
            pm.getMenu().add(0, 0, 0, "下一首播放").setIcon(R.drawable.ic_wyy_next);
            pm.getMenu().add(0, 1, 1, "添加至播放列表").setIcon(R.drawable.ic_wyy_playlist);
        }
        pm.getMenu().add(0, 2, 2, "移出歌单").setIcon(R.drawable.ic_wyy_delete);
        MainActivity.applyMenuIcons(pm.getMenu(), this);
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                int id = item.getItemId();
                if (id == 0 && bean != null) {
                    int libPos = musicService.getMusicList().indexOf(bean);
                    if (libPos >= 0) {
                        musicService.playNextAt(libPos);
                        Toast.makeText(PlaylistDetailActivity.this,
                                "下一首播放：" + entry.song, Toast.LENGTH_SHORT).show();
                    }
                } else if (id == 1 && bean != null) {
                    int libPos = musicService.getMusicList().indexOf(bean);
                    if (libPos >= 0) {
                        musicService.moveToQueueEnd(libPos);
                        Toast.makeText(PlaylistDetailActivity.this,
                                "已添加至列表末尾：" + entry.song, Toast.LENGTH_SHORT).show();
                    }
                } else if (id == 2) {
                    playlist.entries.remove(position);
                    PlaylistStore.update(PlaylistDetailActivity.this, playlist);
                    refreshUi();
                    Toast.makeText(PlaylistDetailActivity.this,
                            "已移出歌单", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });
        pm.show();
    }
}
