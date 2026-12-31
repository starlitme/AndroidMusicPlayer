package com.starlitme.musicplayer;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Bundle;
import android.util.Log;
import android.os.IBinder;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.ItemTouchHelper;


import java.util.ArrayList;
import java.util.List;

/**
 * 本地音乐列表页（网易云风格：标题栏 + 列表 + 迷你播放条）。
 *
 * 播放器运行在 MusicService 中，本类只做展示与转发：
 * - 深浅色切换等配置变更导致重建时，播放状态不受影响，重绑后自动恢复界面；
 * - 点击列表项播放并红色高亮，点击迷你条进入播放详情页。
 */
public class MainActivity extends AppCompatActivity
        implements MusicService.OnStateChangedListener {

    private static final int REQUEST_STORAGE_PERMISSION = 1;
    /** 列表排序偏好持久化键（SP：music_settings） */
    private static final String KEY_SORT_FIELD = "sort_field";
    private static final String KEY_SORT_ASC = "sort_asc";

    /** 歌单页排序字段（与曲库列表的排序偏好分开存，互不干扰） */
    private static final int PL_SORT_NONE = 0;   // 默认：收藏置顶 + 新建在前（PlaylistStore 原生序）
    private static final int PL_SORT_NAME = 1;   // 名称（中文拼音 Collator）
    private static final int PL_SORT_COUNT = 2;  // 歌曲数（次级键名称）
    private static final int PL_SORT_DATE = 3;   // 创建时间（次级键名称）
    private static final String KEY_PL_SORT_FIELD = "pl_sort_field";
    private static final String KEY_PL_SORT_ASC = "pl_sort_asc";
    /** 歌单页「拖动把手」用法提示是否已展示过（只提示一次） */
    private static final String KEY_PL_DRAG_HINT = "pl_drag_hint";
    private static final int REQUEST_NOTIFICATION_PERMISSION = 2;
    /** 片库：视频读取运行时权限（Android 13+ READ_MEDIA_VIDEO，旧版读存储） */
    private static final int REQUEST_VIDEO_PERMISSION = 3;
    /** 批量匹配标签：从系统设置页返回后继续（授权成功则直接开跑） */
    private static final int REQ_BATCH_ALL_FILES = 4;

    /** 迷你栏胶囊距屏底（dp）：72 = 悬浮底部导航 56 + 底距 8 + 间隙 8。
     *  无底栏的页面（组内页/歌单详情/搜索页）用 16，见各自的 MiniBarController 构造 */
    private static final int MINI_BAR_BOTTOM_PADDING_DP = 72;

    /** 主页三分页：曲库（默认）/ 歌单 / 片库（视频页开关控制可见性） */
    private static final int PAGE_HOME = 0;
    private static final int PAGE_PLAYLIST = 1;
    private static final int PAGE_VIDEO = 2;
    private int pageMode = PAGE_HOME;

    private TextView playAllText;
    /** 曲库单曲列表排序按钮（图标按钮，非默认排序染红；字段/方向见菜单红字项） */
    private ImageView sortBtn;
    /** 歌单页排序按钮（图标按钮，非默认排序时染红；偏好落 SP） */
    private ImageView plSortBtn;
    private int plSortField = PL_SORT_NONE;
    private boolean plSortAsc = true;
    /** 歌单页拖动排序（把手只在多选/排序态显示；默认歌单不可拖） */
    private ItemTouchHelper plTouchHelper;
    /** 悬浮迷你播放栏：布局共用 view_floating_mini_bar，绑定逻辑统一在 MiniBarController
     *  （主页要让位悬浮底部导航 → 底距用布局默认的 72dp） */
    private MiniBarController miniBar;
    private View titleNormal, titleSearch, titleSelect;
    private TextView selectCountTv;
    /** 多选工具条全选勾选框（与列表行勾选框同款视觉，画态见 paintSelectAllBox） */
    private ImageView selectAllIv;
    private EditText searchEt;
    private RecyclerView musicRv;
    /** 分组页右侧快速索引条与导航气泡（仅分组 Tab 显示） */
    private SideIndexBar sideIndexBar;
    private TextView indexBubble;
    /** 液态玻璃真效果覆盖层（API33+：内容背景捕获→模糊→折射→高光） */
    private GlassOverlayView glassOverlay;
    /** Tab/分组浏览 */
    private View toolbarView;
    private int currentTab = 0; // 0单曲 1歌手 2专辑 3文件夹
    /** 分组页当前 adapter（Tab≠0 时非空；搜索过滤按当前 Tab 分发用） */
    private GroupAdapter currentGroupAdapter;
    /** 组内浏览来源（已改独立页，保留字段防御性初始化） */
    private int browsingFromTab = -1;

    /** ======== 歌单区 ======== */
    /** 主页/歌单页切换态（false=主页内容区，true=歌单内容区；底部导航与迷你栏不动） */
    private View homeContent, playlistContent, playlistEmptyView;
    private View videoContent;
    private TextView videoCountTv, videoEmptyTitle, videoEmptySub;
    private RecyclerView videoRv;
    private VideoAdapter videoAdapter;
    private final List<VideoStore.VideoItem> videos = new ArrayList<>();
    private RecyclerView playlistRv;
    private List<PlaylistStore.Playlist> playlists;
    private PlaylistListAdapter playlistAdapter;
    /** 歌单多选态（长按歌单行进入）：勾选圈切换选中，批量导出为合集 JSON */
    private boolean plSelectMode = false;
    /** 选中歌单 id 集（按 id 不按 position，重读列表后仍稳定） */
    private final java.util.HashSet<String> plSelectedIds = new java.util.HashSet<>();
    private TextView plSelectCountTv;
    /** 歌单多选全选勾选框（画态与歌曲多选同款） */
    private ImageView plSelectAllIv;
    /** 本次 SAF 导出是否歌单批量合集（写入成功后退出多选态用） */
    private boolean pendingExportBatch = false;
    /** 待目录批量导出的歌单与格式（选完目标文件夹后逐个建文件写入） */
    private List<PlaylistStore.Playlist> pendingTreeExport;
    private String pendingTreeExportFmt;
    /** 歌单首曲封面会话缓存（列表页）：key=歌单id:条目数 → 位图；
     *  避免每次滚动重绑都重新提取内嵌封面（IO+解码，tag 变了自动失效）。
     *  按 KB 计上限 24MB（重写 sizeOf）：旧版按张数计（LruCache<>(24)），
     *  单张全尺寸内嵌封面可达 36MB，24 张理论上限 860MB——后台内存
     *  涨到几百 MB 的主源头；现配合 192px 降采样，单张 ~150KB 很难摸到上限 */
    private final android.util.LruCache<String, Bitmap> plCoverCache =
            new android.util.LruCache<String, Bitmap>(24 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    private LocalMusicAdapter adapter;
    /** 已应用到列表的曲库版本（-1=尚未同步）。服务重扫/重建后版本自增，
     *  与 adapter 的数据源引用一起决定"要不要重建列表"（见 syncMusicList） */
    private int syncedListVersion = -1;
    private MusicService musicService;
    private boolean bound = false;

    /** 文件管理器"打开方式"传入的音频路径（待列表加载后定位播放） */
    private String pendingOpenPath;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            musicService.addUiListener(MainActivity.this);
            List<LocalMusicBean> list = musicService.getMusicList();
            if (adapter == null) {
                adapter = new LocalMusicAdapter(MainActivity.this, list);
                // 歌曲行卡片装饰（与组内页同款：中段矩形/末行下圆角，多选选中
                // 换轻红底）——主页单曲实例专用开启；分组 Tab 的分组行不受影响
                adapter.setCardDecor(true);
                adapter.setOnItemClickListener(new LocalMusicAdapter.OnItemClickListener() {
                    @Override
                    public void OnItemClick(View view, int position) {
                        // 多选态：adapter 已切换选中，这里只同步计数（不播放）
                        if (adapter.isSelectMode()) {
                            updateSelectCount();
                            return;
                        }
                        musicService.play(position);
                    }
                });
                // 长按进入多选（单曲页专属）
                adapter.setOnItemLongClickListener(new LocalMusicAdapter.OnItemLongClickListener() {
                    @Override
                    public void onItemLongClick(View view, int position) {
                        enterSelectMode(position);
                    }
                });
                // 行尾三点：弹出更多操作菜单（后续功能在此扩展）
                adapter.setOnItemMoreClickListener(new LocalMusicAdapter.OnItemMoreClickListener() {
                    @Override
                    public void onItemMoreClick(View anchor, int position) {
                        showItemMoreMenu(anchor, position);
                    }
                });
                musicRv.setAdapter(adapter);
                musicRv.setLayoutManager(
                        new LinearLayoutManager(MainActivity.this, LinearLayoutManager.VERTICAL, false));
                restoreSortPref(); // 首建：回读持久化排序偏好
            }
            // 每次连上都把列表对齐到服务当前曲库（Activity 重建、服务实例被
            // 回收重建后换了列表对象、后台重扫过——三种情况一并兜住）。
            // 传 false：这些情况都由"数据源引用/版本变了"判定触发；数据没变
            // 就什么都不做，从子页面返回时列表位置与分组适配器原样保留
            syncMusicList(false);
            musicService.ensureMusicLoaded();
            refreshUiFromService();
            playPendingIfReady();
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
        setContentView(R.layout.activity_main);
        initView();
        initGlassOverlay();
        requestNeededPermissions();
        // 返回键：多选/搜索态优先退出（OnBackPressedCallback，见方法注释）
        setupBackHandling();
        // 记录文件管理器等外部"打开方式"传入的音频文件（解析后等列表加载完再播）
        resolveOpenIntent(getIntent());
        // 启动服务使其独立于 Activity 生命周期运行，随后绑定获取控制接口。
        // bound 必须在绑的同时就置位：否则 onStart 的 !bound 分支会再绑一次
        // （同一 ServiceConnection 重复绑定），绑定/解绑次数不对等——onStop
        // 只解绑一次，多出来的绑定会留在 AMS 的 ServiceRecord 里，服务即使
        // stopSelf 也被判为"仍有绑定客户端"而迟迟不销毁（退后台降级不及时）
        startService(new Intent(this, MusicService.class));
        bound = true;
        bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            // 退后台回来重绑（onStop 已解绑）/服务重启兑底（挂后台被系统杀后再
            // 回前台）：重绑前必须先 startService
            // ——绑定重建的服务只有拿到 started 身份，退后台 unbind 后才能靠
            // started+前台态存活；bound-only 服务最后一个绑定断开即销毁
            //（前台态也保不住，“退后台立刻停播”的根源）
            startService(new Intent(this, MusicService.class));
            bound = true;
            bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
        } else if (musicService != null && !musicService.isServiceAlive()) {
            // 同进程服务被单独停过（onServiceDisconnected 不回调的盲区）：
            // musicService 还是已 onDestroy 的死实例，断开重绑拉新
            rebindMusicService();
        } else if (musicService != null) {
            // 服务已连接（如从详情页/设置页返回）时主动补注册，不依赖 onServiceConnected 回调
            musicService.addUiListener(this);
            refreshUiFromService();
        }
        // 首启走到这里：bound=true（onCreate 刚绑）且 musicService==null
        // （回调未到）——三个分支都不进，等 onServiceConnected 完成初始化，
        // 这里不再重复绑定
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 前台自愈：服务死过且绑定未感知（同进程断连不回调）时拉活。
        // musicService==null 且 bound=刚绑未回调，属正常态不折腾
        if (bound && musicService != null && !musicService.isServiceAlive()) {
            rebindMusicService();
        }
        // 片库 Tab 显隐随设置页开关刷新（从设置页返回即时生效）
        applyVideoTabVisibility();
        // 液态玻璃浮层开关：迷你栏/TAB 栏胶囊换半透明磨砂玻璃底（设置页开关）
        applyLiquidGlass();
        // 玻璃重录一帧：onResume 时列表/封面/标题栏往往刚变过，
        // 浮层已不再无条件每帧重绘，需要在这里显式推一次
        refreshGlass();
    }

    /** 液态玻璃覆盖层初始化：绑定内容层（背景捕获来源）与两个胶囊视图 */
    private void initGlassOverlay() {
        glassOverlay = findViewById(R.id.local_music_glass_overlay);
        if (glassOverlay == null) {
            return;
        }
        glassOverlay.bind(findViewById(R.id.local_music_content_root),
                findViewById(R.id.mini_bar),
                findViewById(R.id.local_music_bottom_nav));
        glassOverlay.setBackdropColor(genericGlassBackdrop());
    }

    /** 玻璃垫底色：取根布局实色背景（black_light，日 F0F0F0/夜 1E1E1E）。
     *  内容树的透明处若只留纯黑，胶囊边缘会露出黑边，故必须显式垫上 */
    private int genericGlassBackdrop() {
        View root = findViewById(R.id.local_music_root);
        return glassBackdropOf(root, R.color.black_light);
    }

    /** 读 view 背景色，取不到（非 ColorDrawable/全透明）时退回资源色 */
    private int glassBackdropOf(View view, int fallbackRes) {
        if (view != null) {
            android.graphics.drawable.Drawable bg = view.getBackground();
            if (bg instanceof android.graphics.drawable.ColorDrawable) {
                int c = ((android.graphics.drawable.ColorDrawable) bg).getColor();
                if ((c >>> 24) != 0) {
                    return c;
                }
            }
        }
        return getColor(fallbackRes);
    }

    /** 玻璃立即重录一帧（内容变化后调用；浮层已不做无条件每帧重绘） */
    private void refreshGlass() {
        if (glassOverlay != null) {
            glassOverlay.invalidateBackdrop();
        }
    }

    /** 液态玻璃浮层（设置页开关）：API33+ 走真玻璃覆盖层（GlassOverlayView：抓背景→
     *  模糊→AGSL 折射→高光），胶囊背景换成全透明轮廓（只留阴影+给覆盖层让位）；
     *  API<33 没有 RuntimeShader，退回原来的半透明 tint 玻璃 drawable（无模糊折射）。
     *  默认关=原实底浮层观感 */
    private void applyLiquidGlass() {
        boolean prefOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_LIQUID_GLASS, false);
        boolean nativeGlass = prefOn && Build.VERSION.SDK_INT >= 33 && glassOverlay != null;
        View miniCapsule = findViewById(R.id.mini_bar);
        if (miniCapsule != null) {
            miniCapsule.setBackgroundResource(nativeGlass
                    ? R.drawable.floating_mini_bar_glass_outline
                    : (prefOn ? R.drawable.floating_mini_bar_glass_bg
                            : R.drawable.floating_mini_bar_bg));
        }
        View navBar = findViewById(R.id.local_music_bottom_nav);
        if (navBar != null) {
            navBar.setBackgroundResource(nativeGlass
                    ? R.drawable.floating_nav_bar_glass_outline
                    : (prefOn ? R.drawable.floating_nav_bar_glass_bg
                            : R.drawable.floating_nav_bar_bg));
        }
        if (glassOverlay != null) {
            glassOverlay.setGlassEnabled(nativeGlass);
            glassOverlay.setVisibility(nativeGlass ? View.VISIBLE : View.GONE);
        }
    }

    /** 断开旧绑定重新 startService+bind：拉起重建服务（新实例经
     *  onServiceConnected 回填 musicService）；异常安全（旧连接可能已断） */
    private void rebindMusicService() {
        try {
            unbindService(connection);
        } catch (Throwable ignored) {
        }
        bound = false;
        musicService = null;
        startService(new Intent(this, MusicService.class));
        bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // singleTask 下复用已有实例不走 onCreate，外部"打开方式"输入必须在此重新解析；
        // 服务未连接时不直接播，pendingOpenPath 留给 onServiceConnected 的 playPendingIfReady
        setIntent(intent);
        resolveOpenIntent(intent);
        if (musicService != null) {
            playPendingIfReady();
        }
        // 歌单详情页底部导航"主页"跳回：切到主页内容区
        if (intent.getBooleanExtra(PlaylistDetailActivity.EXTRA_OPEN_HOME, false)) {
            switchPage(PAGE_HOME);
        }
    }

    @Override
    protected void onStop() {
        // 只移除监听不停服务，音乐继续播放，通知栏可继续控制；暂停迷你条的旋转动画
        if (miniBar != null) {
            miniBar.onHostStop();
        }
        if (bound) {
            if (musicService != null) {
                musicService.removeUiListener(this);
            }
            unbindService(connection);
            bound = false;
            musicService = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (miniBar != null) {
            miniBar.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 退后台（UI_HIDDEN）即释放歌单封面缓存：挂后台驻留内存立降，
        // 可见行位图由 View 持有不受影响，回前台滚动时按需重新提取
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            plCoverCache.evictAll();
        }
    }

    private void initView() {
        // 初始化控件的函数
        musicRv = findViewById(R.id.local_music_rv);
        playAllText = findViewById(R.id.local_music_play_all_text);
        sortBtn = findViewById(R.id.local_music_btn_sort);
        // 迷你栏：悬浮胶囊版（view_floating_mini_bar）。控件绑定/播放暂停/下一首/
        // 播放列表面板/黑胶旋转/滑动切歌/点击进播放页全部收在 MiniBarController（四页共用）。
        // 主页是唯一要避开悬浮底部导航的页面 → 底距用布局默认的 72dp；底栏联动不涉及
        // 迷你栏位置（它固定在导航上方，切 Tab 不动），所以这里不需要再持有它的 View
        miniBar = new MiniBarController(this, R.id.local_music_floating_bar,
                MINI_BAR_BOTTOM_PADDING_DP);
        // 快速索引条：分组页右侧拼音首字母导航（气泡+滚动）
        setupSideIndex();
        // 右上角进入设置；设置键左边进入搜索
        findViewById(R.id.local_music_iv_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        // 底部导航：曲库/歌单/片库同页切换（导航与迷你栏不动）；
        // 片库 Tab 显隐随设置开关（applyVideoTabVisibility，默认隐藏）
        findViewById(R.id.nav_tab_playlist).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchPage(PAGE_PLAYLIST);
            }
        });
        findViewById(R.id.nav_tab_home).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchPage(PAGE_HOME);
            }
        });
        findViewById(R.id.nav_tab_video).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchPage(PAGE_VIDEO);
            }
        });
        applyVideoTabVisibility();
        // 初始态：曲库 Tab 高亮+浮起（XML 只静态写着色，动效靠这次调用打底）
        updateNavHighlight();
        // 歌单区标题栏：搜索 + 更多（新建/导入/排序都收进"更多"菜单）
        findViewById(R.id.playlist_search).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 独立搜索页：从哪一页进来都一样，主页/歌单页的状态都不动
                startActivity(new Intent(MainActivity.this, SearchActivity.class));
            }
        });
        findViewById(R.id.playlist_more).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPlaylistMoreMenu(v);
            }
        });
        // 歌单多选工具条：全选/全不选、导出、取消
        plSelectCountTv = findViewById(R.id.pl_select_count);
        plSelectAllIv = findViewById(R.id.pl_select_all);
        plSelectAllIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!plSelectMode || playlists == null) {
                    return;
                }
                if (plSelectedIds.size() >= playlists.size()) {
                    plSelectedIds.clear();
                } else {
                    plSelectedIds.clear();
                    for (PlaylistStore.Playlist p : playlists) {
                        plSelectedIds.add(p.id);
                    }
                }
                if (playlistAdapter != null) {
                    playlistAdapter.notifyDataSetChanged();
                }
                updatePlSelectCount();
            }
        });
        findViewById(R.id.pl_select_export).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportSelectedPlaylists();
            }
        });
        findViewById(R.id.pl_select_delete).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmBatchDeletePlaylists();
            }
        });
        findViewById(R.id.pl_select_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitPlSelectMode();
            }
        });
        homeContent = findViewById(R.id.local_music_content_home);
        playlistContent = findViewById(R.id.local_music_content_playlist);
        videoContent = findViewById(R.id.local_music_content_video);
        videoCountTv = findViewById(R.id.video_count_tv);
        videoEmptyTitle = findViewById(R.id.video_empty_title);
        videoEmptySub = findViewById(R.id.video_empty_sub);
        findViewById(R.id.video_empty_go).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 未授权空态：跳本应用系统设置页（用户手动开启视频权限，免反复弹窗骚扰）
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable e) {
                    Toast.makeText(MainActivity.this, "无法打开设置页",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        videoRv = findViewById(R.id.video_rv);
        videoRv.setLayoutManager(new LinearLayoutManager(this));
        videoAdapter = new VideoAdapter(this, videos, new VideoAdapter.OnVideoClick() {
            @Override
            public void onVideoClick(int position) {
                // 片库进入播放页：全列表为队列从当前项起播。
                // 视频页仍存活（如小窗中点新视频）：进程内直切"顶掉"——
                // 小窗里旧视频换成新视频继续播，不新建页面（同进程单实例，
                // 物理杜绝两路同播；部分 ROM 小窗模式下系统路由仍会新建
                // 实例，故不走 startActivity）
                VideoPlayerActivity alive = MusicService.getVideoActivity();
                if (alive != null && alive.playFromLibrary(new ArrayList<>(videos), position)) {
                    return;
                }
                // 首次进入：正常启动（singleTask 单实例）
                Intent it = new Intent(MainActivity.this, VideoPlayerActivity.class);
                it.putParcelableArrayListExtra(VideoPlayerActivity.EXTRA_VIDEOS,
                        new ArrayList<>(videos));
                it.putExtra(VideoPlayerActivity.EXTRA_INDEX, position);
                startActivity(it);
            }
        });
        videoRv.setAdapter(videoAdapter);
        playlistEmptyView = findViewById(R.id.playlist_empty);
        playlistRv = findViewById(R.id.playlist_rv);
        playlistRv.setLayoutManager(new LinearLayoutManager(MainActivity.this));
        playlistAdapter = new PlaylistListAdapter();
        playlistRv.setAdapter(playlistAdapter);
        restorePlSortPref(); // 首建：回读持久化排序偏好（再首次 reload 生效）
        reloadPlaylists();
        setupPlaylistDragSort();
        // 列表工具栏：播放全部 / 排序
        findViewById(R.id.local_music_btn_play_all).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                playAllFromVisibleHead();
            }
        });
        sortBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSortMenu(v);
            }
        });
        // 多选态工具条：全选/全不选切换 / 加入歌单 / 取消
        selectAllIv = findViewById(R.id.local_music_select_all);
        selectAllIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (adapter != null && adapter.isSelectMode()) {
                    // toggle：已全选 → 清空；否则全选当前展示序
                    if (adapter.isAllSelected()) {
                        adapter.clearSelection();
                    } else {
                        adapter.selectAllVisible();
                    }
                    updateSelectCount();
                }
            }
        });
        findViewById(R.id.local_music_select_add).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                batchAddSelectedToPlaylist();
            }
        });
        findViewById(R.id.local_music_select_match).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                batchMatchSelectedTags();
            }
        });
        findViewById(R.id.local_music_select_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitSelectMode();
            }
        });
        titleNormal = findViewById(R.id.local_music_title_normal);
        titleSearch = findViewById(R.id.local_music_title_search);
        titleSelect = findViewById(R.id.local_music_title_select);
        selectCountTv = findViewById(R.id.local_music_select_count);
        toolbarView = findViewById(R.id.local_music_toolbar);
        searchEt = findViewById(R.id.local_music_search_et);
        // 四 Tab：单曲（列表直通）/歌手/专辑/文件夹（分组页）
        int[][] tabPairs = {
                {R.id.local_music_tab_single, R.id.local_music_tab_single_text, R.id.local_music_tab_single_bar},
                {R.id.local_music_tab_artist, R.id.local_music_tab_artist_text, R.id.local_music_tab_artist_bar},
                {R.id.local_music_tab_album, R.id.local_music_tab_album_text, R.id.local_music_tab_album_bar},
                {R.id.local_music_tab_folder, R.id.local_music_tab_folder_text, R.id.local_music_tab_folder_bar},
        };
        for (int i = 0; i < tabPairs.length; i++) {
            final int tab = i;
            findViewById(tabPairs[i][0]).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab(tab);
                }
            });
        }
        updateTabStyles(); // 初始红色态（单曲）
        findViewById(R.id.local_music_iv_search).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SearchActivity.class));
            }
        });
        findViewById(R.id.local_music_search_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitSearchMode();
            }
        });
        searchEt.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                // 按当前 Tab 分发搜索：单曲 Tab 绑歌曲 adapter（歌名/歌手/专辑），
                // 分组页绑 GroupAdapter（组名/目录路径），四个 Tab 均可搜
                if (currentTab == 0) {
                    if (adapter != null) {
                        adapter.setFilter(s.toString());
                    }
                } else if (currentGroupAdapter != null) {
                    currentGroupAdapter.setFilter(s.toString());
                }
                updateCountText();
                refreshSideIndex(); // 搜索过滤后字母集随之变化
            }
        });
    }

    /** 按系统版本申请存储权限；Android 13+ 额外申请通知权限（通知栏控制依赖） */
    private void requestNeededPermissions() {
        String[] storagePerms = storagePerms();
        boolean need = false;
        for (String p : storagePerms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                need = true;
                break;
            }
        }
        if (need) {
            ActivityCompat.requestPermissions(this, storagePerms, REQUEST_STORAGE_PERMISSION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATION_PERMISSION);
        }
    }

    /** 存储权限集（申请与回调校验共用同一版本分支，防口径漂移） */
    private String[] storagePerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_AUDIO};
        } else if (Build.VERSION.SDK_INT >= 29) {
            return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE};
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ==================== 外部"打开方式"接单 ====================

    /** 解析 VIEW intent 的音频 URI 为本地路径（file://直接取；content://查 _data，回退按文件名匹配） */
    private void resolveOpenIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) {
            return;
        }
        Uri uri = intent.getData();
        if (uri == null) {
            return;
        }
        String path = null;
        if ("file".equals(uri.getScheme())) {
            path = uri.getPath();
        } else {
            Cursor c = null;
            try {
                c = getContentResolver().query(uri, null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int di = c.getColumnIndex(MediaStore.Audio.Media.DATA);
                    if (di >= 0) {
                        path = c.getString(di);
                    }
                    if (path == null) {
                        int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (ni >= 0 && c.getString(ni) != null) {
                            path = "NAME:" + c.getString(ni); // 仅拿到文件名，后面按名匹配
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }
        if (path != null) {
            pendingOpenPath = path;
        }
    }

    /** 列表就绪后：按路径（或文件名）在列表中定位并播放，随后进详情页 */
    private void playPendingIfReady() {
        if (pendingOpenPath == null || musicService == null) {
            return;
        }
        String target = pendingOpenPath;
        pendingOpenPath = null;
        List<LocalMusicBean> list = musicService.getMusicList();
        if (list.isEmpty()) {
            return;
        }
        int idx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (target.equals(list.get(i).getPath())) {
                idx = i;
                break;
            }
        }
        if (idx == -1 && target.startsWith("NAME:")) {
            String name = target.substring(5);
            for (int i = 0; i < list.size(); i++) {
                String p = list.get(i).getPath();
                if (p.endsWith("/" + name) || p.endsWith("\\" + name)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx >= 0) {
            musicService.play(idx);
            startActivity(new Intent(this, NowPlayingActivity.class));
        } else {
            Toast.makeText(this, "该文件不在音乐列表中（可能被时长过滤）", Toast.LENGTH_SHORT).show();
        }
    }

    // ==================== 搜索模式 ====================

    private void enterSearchMode() {
        titleNormal.setVisibility(View.GONE);
        titleSearch.setVisibility(View.VISIBLE);
        searchEt.setText("");
        searchEt.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(searchEt, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void exitSearchMode() {
        titleSearch.setVisibility(View.GONE);
        titleNormal.setVisibility(View.VISIBLE);
        searchEt.setText("");
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(searchEt.getWindowToken(), 0);
        }
        // 两个 adapter 的过滤一起清（当前 Tab 的列表立即恢复全量）
        if (adapter != null) {
            adapter.setFilter("");
        }
        if (currentGroupAdapter != null) {
            currentGroupAdapter.setFilter("");
        }
        updateCountText();
        refreshSideIndex(); // 过滤清除后字母集回到全量
    }

    // ==================== 全局搜索：关键词 → 五类结果 ====================

    // ==================== 单曲多选模式（长按进入，批量加入歌单） ====================

    /** 进入多选：标题栏切多选态，adapter 选中长按行 */
    private void enterSelectMode(int firstRealPos) {
        if (adapter == null || adapter.isSelectMode()) {
            return;
        }
        if (titleSearch != null && titleSearch.getVisibility() == View.VISIBLE) {
            exitSearchMode();
        }
        titleNormal.setVisibility(View.GONE);
        titleSelect.setVisibility(View.VISIBLE);
        adapter.enterSelectMode(firstRealPos);
        updateSelectCount();
    }

    /** 退出多选 */
    private void exitSelectMode() {
        if (adapter == null || !adapter.isSelectMode()) {
            return;
        }
        adapter.exitSelectMode();
        titleSelect.setVisibility(View.GONE);
        titleNormal.setVisibility(View.VISIBLE);
    }

    /** 多选计数栏刷新（勾选框态同步：已全选=红底白勾，否则灰圈空心） */
    private void updateSelectCount() {
        if (selectCountTv != null && adapter != null) {
            selectCountTv.setText("已选 " + adapter.getSelectedSet().size() + " 首");
            if (selectAllIv != null) {
                paintSelectAllBox(selectAllIv, adapter.isAllSelected());
            }
        }
        updateMatchButtonVisibility();
    }

    /** 批量匹配入口跟随「音乐标签」开关：关了就不该出现这个按钮
     *  （与单曲三点菜单里「音乐标签」同一开关、同一默认值 false）。
     *  放在 updateSelectCount 里刷新，进入多选与勾选变化时都会重新判定一次。 */
    private void updateMatchButtonVisibility() {
        View btn = findViewById(R.id.local_music_select_match);
        if (btn == null) {
            return;
        }
        boolean on = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false);
        btn.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** 多选工具条全选勾选框画态（与列表行勾选圈同款：全选=红底白勾、
     *  未全选=透明底灰描边空心；未全选含部分选中，语义不误导） */
    private void paintSelectAllBox(ImageView iv, boolean allSelected) {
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

    /** 批量加入歌单：选中曲目走统一弹窗（带头像+新建入口，与单曲版同款），
     *  完成（含新建后加入）回调退出多选；取消弹窗保持多选态继续选 */
    private void batchAddSelectedToPlaylist() {
        if (adapter == null || !adapter.isSelectMode() || musicService == null) {
            return;
        }
        java.util.Set<Integer> sel = adapter.getSelectedSet();
        if (sel.isEmpty()) {
            Toast.makeText(this, "还没有选中歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        List<LocalMusicBean> beans = new java.util.ArrayList<>();
        List<LocalMusicBean> lib = musicService.getMusicList();
        for (Integer realPos : sel) {
            if (realPos != null && realPos >= 0 && realPos < lib.size()) {
                beans.add(lib.get(realPos));
            }
        }
        if (beans.isEmpty()) {
            Toast.makeText(this, "还没有选中歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        AddToPlaylistDialog.showBatch(this, beans, new Runnable() {
            @Override
            public void run() {
                exitSelectMode();
            }
        });
    }

    // ==================== 多选批量匹配标签 ====================

    /**
     * 批量在线匹配标签：对已选每首取评分最高的候选，补齐歌词/封面后写入文件，
     * 并同步媒体库行。流程=权限预检 → 确认 → 进度（可取消）→ 结果汇总。
     *
     * 为什么必须先要「所有文件访问」：Android 11+ 无该权限时每次写文件都会弹
     * 一次系统确认框（Android 10 更是一首一次），批量几十首会变成几十次弹框。
     * 所以这里先引导一次性授权，未授权就不开始。
     */
    private void batchMatchSelectedTags() {
        if (adapter == null || !adapter.isSelectMode() || musicService == null) {
            return;
        }
        // 入口已在多选工具条隐藏；这里再挡一次，保证关掉开关后动作也进不来
        if (!getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false)) {
            return;
        }
        java.util.Set<Integer> sel = adapter.getSelectedSet();
        if (sel.isEmpty()) {
            Toast.makeText(this, "还没有选中歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        List<LocalMusicBean> lib = musicService.getMusicList();
        List<BatchTagMatcher.Track> tracks = new java.util.ArrayList<>();
        for (Integer realPos : sel) {
            if (realPos != null && realPos >= 0 && realPos < lib.size()) {
                LocalMusicBean b = lib.get(realPos);
                String path = b.getPath();
                if (path == null || path.isEmpty()) {
                    continue;   // 没有真实路径的条目无法写标签，跳过
                }
                tracks.add(new BatchTagMatcher.Track(path, b.getUri(), b.getSong(),
                        b.getSinger(), b.getAlbum(), parseDurationSec(b.getDuration())));
            }
        }
        if (tracks.isEmpty()) {
            Toast.makeText(this, "选中的歌曲没有可写入的文件路径", Toast.LENGTH_LONG).show();
            return;
        }
        if (OnlineTagApi.enabledSourceCount(this) == 0) {
            Toast.makeText(this, "未启用任何匹配源，请到设置开启", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            showAllFilesPermissionDialog(true);
            return;
        }
        showBatchMatchConfirm(tracks);
    }

    /** 「所有文件访问」引导弹窗；batch=true 时说明批量场景（授权后自动继续） */
    private void showAllFilesPermissionDialog(final boolean batch) {
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("需要所有文件访问权限")
                .setMessage(batch
                        ? "批量匹配标签需要写入音频文件本身。请允许《" + getString(R.string.app_name)
                        + "》管理所有文件（只需授权一次），否则每首歌都会弹一次系统确认框。"
                        : "修改标签需要写入音频文件本身，请允许管理所有文件。")
                .setPositiveButton("去授权", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        try {
                            startActivityForResult(new Intent(
                                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName())), REQ_BATCH_ALL_FILES);
                        } catch (Exception e) {
                            // 个别 ROM 无应用直达页：退全量列表页
                            startActivityForResult(new Intent(
                                    android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                                    REQ_BATCH_ALL_FILES);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 批量匹配确认：说明将写入的内容与不可撤销性 */
    private void showBatchMatchConfirm(final List<BatchTagMatcher.Track> tracks) {
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("批量匹配标签")
                .setMessage("将对已选的 " + tracks.size() + " 首：\n"
                        + "· 各取评分最高的匹配结果\n"
                        + "· 写入 歌名/歌手/专辑/年份/音轨/碟片/流派\n"
                        + "· 补齐 歌词 + 封面\n\n"
                        + "标签写入文件后不可撤销（只能再次匹配改回），确定继续？")
                .setPositiveButton("开始匹配", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        runBatchMatch(tracks);
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 执行批量匹配：进度框（可取消）→ 结果汇总 */
    private void runBatchMatch(final List<BatchTagMatcher.Track> tracks) {
        final AlertDialog progress = new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("批量匹配标签")
                .setMessage("准备中…")
                .setNegativeButton("取消", null)
                .setCancelable(true)
                .show();
        progress.setCanceledOnTouchOutside(false);
        final BatchTagMatcher matcher = new BatchTagMatcher(this);
        final boolean[] cancelled = {false};
        progress.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                // 只在用户主动取消时中断（正常结束时我们自己 dismiss，也要走这里保护）
                if (!matcher.isCancelled()) {
                    cancelled[0] = true;
                    matcher.cancel();
                }
            }
        });

        matcher.run(tracks, new BatchTagMatcher.Listener() {
            @Override
            public void onProgress(final int index, final int total, final BatchTagMatcher.Track track) {
                if (isFinishing() || isDestroyed() || !progress.isShowing()) {
                    return;
                }
                progress.setMessage("正在匹配 " + index + "/" + total + "\n"
                        + (track.title == null ? "" : track.title)
                        + (track.artist == null || track.artist.isEmpty() ? "" : " - " + track.artist));
            }

            @Override
            public void onOne(BatchTagMatcher.Result result) {
                // 逐首结果不弹提示（几十首会刷屏），只在汇总里体现
            }

            @Override
            public void onFinished(final List<BatchTagMatcher.Result> results, final boolean wasCancelled) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                try {
                    progress.dismiss();
                } catch (Throwable ignored) {
                }
                showBatchMatchSummary(results, wasCancelled);
            }
        });
    }

    /** 批量结果汇总：成功/失败计数 + 最多 5 条失败原因 */
    private void showBatchMatchSummary(List<BatchTagMatcher.Result> results, boolean cancelled) {
        int ok = 0, fail = 0, lyrics = 0, covers = 0;
        StringBuilder failDetail = new StringBuilder();
        for (BatchTagMatcher.Result r : results) {
            if (r.ok) {
                ok++;
                if (r.gotLyrics) {
                    lyrics++;
                }
                if (r.gotCover) {
                    covers++;
                }
                // 把写入结果回填内存列表：列表的歌手/专辑取自 MediaStore 列，
                // 而 Android 10+ 不会因为文件被改写就重新提取这些列，所以只能
                // 由写入方同步过来，否则界面永远显示旧标签
                if (musicService != null && r.track != null) {
                    musicService.applyMatchedTags(r.track.uri != null && !r.track.uri.isEmpty()
                                    ? r.track.uri : r.track.path,
                            r.writtenTitle, r.writtenArtist, r.writtenAlbum);
                }
            } else {
                fail++;
                if (fail <= 5) {
                    failDetail.append("\n· ")
                            .append(r.track.title == null ? "(未命名)" : r.track.title)
                            .append("：")
                            .append(r.failReason == null ? "未知原因" : r.failReason);
                }
            }
        }
        StringBuilder msg = new StringBuilder();
        if (cancelled) {
            msg.append("已取消（只处理了部分）。\n\n");
        }
        msg.append("成功 ").append(ok).append(" 首");
        if (fail > 0) {
            msg.append(" · 失败 ").append(fail).append(" 首");
        }
        if (ok > 0) {
            msg.append("\n其中 歌词 ").append(lyrics).append(" 首、封面 ")
                    .append(covers).append(" 首");
        }
        if (failDetail.length() > 0) {
            msg.append("\n\n失败明细：").append(failDetail);
            if (fail > 5) {
                msg.append("\n…其余 ").append(fail - 5).append(" 首省略");
            }
        }
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("批量匹配完成")
                .setMessage(msg.toString())
                .setPositiveButton("确认", null)
                .show());
        if (ok > 0) {
            // 关键：与单曲保存同一套收尾——让媒体扫描器重新处理这些文件，
            // 再让服务重扫列表。
            // 为什么必须重扫：列表的歌名/歌手/专辑取自 MediaStore 的列，而
            // Android 10+ 的 MediaStore 不会因为文件被直接改写就更新这些列
            //（实测授权 MANAGE_EXTERNAL_STORAGE 后 UPDATE 仍返回 0 行）。
            // 只有走系统扫描，MediaStore 才重新按 ID3 提取元数据；单曲编辑
            // 一直是对的，正是因为它保存后调了 scanFile + musicService.rescan()。
            rescanWrittenFiles(results, 2500);
            exitSelectMode();
        }
    }

    /** 批量写入后：逐个触发媒体扫描，随后让服务重扫列表（与单曲保存同款收尾）。
     *  delayMs 给系统扫描留出处理时间——扫描是异步的，立刻 rescan 会读到旧列。 */
    private void rescanWrittenFiles(List<BatchTagMatcher.Result> results, final long delayMs) {
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        int scanned = 0;
        for (BatchTagMatcher.Result r : results) {
            if (!r.ok || r.track == null || r.track.path == null || r.track.path.isEmpty()) {
                continue;
            }
            try {
                MediaScannerConnection.scanFile(getApplicationContext(),
                        new String[]{r.track.path}, null, null);
                scanned++;
            } catch (Throwable t) {
                Log.d("BatchTag", "scanFile failed: " + t);
            }
        }
        Log.d("BatchTag", "batch scan triggered for " + scanned + " files");
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || musicService == null) {
                    return;
                }
                musicService.rescan();
                Log.d("BatchTag", "service rescan after batch done");
            }
        }, delayMs);
    }

    /** "03:57" → 237（评分用的本地时长，解析失败返回 0） */
    private static int parseDurationSec(String duration) {
        if (duration == null) {
            return 0;
        }
        String[] parts = duration.trim().split(":");
        try {
            int sec = 0;
            for (String p : parts) {
                sec = sec * 60 + Integer.parseInt(p.trim());
            }
            return sec;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 统计文字：过滤时显示命中数，否则显示总数 */
    private void updateCountText() {
        if (musicService == null || adapter == null || playAllText == null) {
            return;
        }
        // 计数并入播放全部按钮文案（搜索态显示找到数）
        if (adapter.isFiltering()) {
            playAllText.setText("播放全部（找到 " + adapter.getItemCount() + " 首）");
        } else if (adapter.isGroupBrowsing()) {
            playAllText.setText("播放全部（" + adapter.getItemCount() + " 首）");
        } else {
            // 只留数量，不写「共」（按钮文案极简）
            playAllText.setText("播放全部（" + musicService.getMusicList().size() + " 首）");
        }
        updateSortLabel();
    }

    /** 排序按钮状态：非默认排序染主题红（当前字段与方向由菜单里的红字项承担） */
    private void updateSortLabel() {
        if (adapter == null) {
            return;
        }
        SortMenu.tintSortIcon(this, sortBtn, adapter.getSortField() != LocalMusicAdapter.SORT_NONE);
    }

    // ==================== MusicService 回调，刷新界面 ====================

    @Override
    public void onTrackChanged(int position) {
        miniBar.onTrackChanged(position);
        if (adapter != null) {
            adapter.setCurrentPlaying(position);
        }
        // 心动模式检测：队列已不全是喜欢的曲目（手动切库/点播他曲）→ 复位灰态。
        // 只刷 favorite 行（永远置顶 position 0），不再整套 notifyDataSetChanged
        // ——整刷会让全部行重绑、封面重加载，视觉上就是“整个歌单列表闪一下”
        if (heartbeatActive && !isHeartbeatQueueAlive()) {
            heartbeatActive = false;
            if (playlistAdapter != null) {
                playlistAdapter.notifyItemChanged(0);
            }
        }
    }

    /** 当前播放队列是否仍全部来自喜欢的音乐（心动模式存活检测） */
    private boolean isHeartbeatQueueAlive() {
        if (musicService == null) {
            return false;
        }
        PlaylistStore.Playlist fav = PlaylistStore.find(this, PlaylistStore.FAVORITE_ID);
        if (fav == null || fav.entries.isEmpty()) {
            return false;
        }
        java.util.HashSet<String> favKeys = new java.util.HashSet<>();
        for (PlaylistStore.Entry e : fav.entries) {
            favKeys.add(e.stableKey);
        }
        java.util.List<LocalMusicBean> queue = musicService.getPlayQueue();
        if (queue == null || queue.isEmpty()) {
            return false;
        }
        for (LocalMusicBean b : queue) {
            if (b == null || !favKeys.contains(b.getStableKey())) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        // 迷你栏（播放/暂停图标 + 黑胶旋转）统一由 MiniBarController 处理
        miniBar.onPlaybackChanged(playing);
        // 当前行音浪：播放时跳动、暂停时停住
        if (adapter != null) {
            adapter.setPlaying(playing);
        }
    }

    @Override
    public void onListLoaded() {
        // 服务主动通知（首载/重扫/标签回填）：无条件重建列表（含分组页）
        syncMusicList(true);
        updateCountText();
    }

    /**
     * 把歌曲列表适配器对齐到服务当前曲库（本页唯一的"列表刷新"入口）。
     *
     * 两个必须自己兜住的场景——本页收不到 onListLoaded：
     *  ① 服务实例被回收重建（通知栏"关闭"→ stopSelf、进程被系统清理后重开）
     *     → getMusicList() 是**新列表对象**，适配器还指着死实例的旧表：这时
     *     只调 notifyDataSetChanged 永远刷不出新数据，表现为"计数会变（计数
     *     现取服务实时列表）、单曲列表不动"；
     *  ② 本页不在场时服务重扫（设置页重扫期间本页已 onStop 注销监听）
     *     → 列表内容变了但回调没人接，靠曲库版本号发现。
     *
     * @param force true=服务主动通知（首载/重扫/标签回填）：连分组一起重建；
     *              false=重连/回前台补同步：只在数据源引用或版本真的变了时才动
     *              列表——普通重连（从子页面返回）什么都不做，否则会白刷一次列表、
     *              甚至换掉分组适配器，把滚动位置打回顶部
     */
    private void syncMusicList(boolean force) {
        if (adapter == null || musicService == null) {
            return; // 未连上服务/适配器未建：连上时 onServiceConnected 会再来一次
        }
        List<LocalMusicBean> live = musicService.getMusicList();
        int version = musicService.getMusicListVersion();
        boolean sourceChanged = adapter.getDatas() != live || syncedListVersion != version;
        if (!sourceChanged && !force) {
            // 数据源引用与版本都没变：连 notify 都不发——滚动位置、行动画零扰动。
            // 从子页面返回走的就是这条路（onStart→重连→onServiceConnected）
            return;
        }
        syncedListVersion = version;
        // setDatas = 换数据源引用 + 重建展示序（分组∩过滤∩排序）+ notifyDataSetChanged
        adapter.setDatas(live);
        refreshGlass(); // 列表内容变了，胶囊底纹必须重录（否则压在旧画面上）
        // 分组页（歌手/专辑/文件夹）显示中：曲库/元数据变了，分组要重建。
        // 只在上面的 "真的变了或服务通知" 分支里做——renderTab 会 new 一个
        // GroupAdapter 替换给 RecyclerView，滚动位置必然回到顶部（"点进专辑
        // 看完返回，列表跳回开头"的成因）
        if (currentTab != 0) {
            renderTab();
        }
    }

    /** 行尾三点菜单：下一首播放 / 添加至播放列表（后续功能在此扩展）。
     *  列表即队列：两个操作都是重排列表（受架构所限顺序不持久化，重启恢复媒体库排序） */
    private void showItemMoreMenu(View anchor, final int position) {
        if (musicService == null) {
            return;
        }
        List<LocalMusicBean> list = musicService.getMusicList();
        if (position < 0 || position >= list.size()) {
            return;
        }
        final String song = list.get(position).getSong();
        PopupMenu pm = new PopupMenu(this, anchor);
        // 三项配官方图标：下一首播放=ic_wyy_next、添加至播放列表=ic_wyy_playlist、
        // 加入歌单=收藏同款 ic_wyy_collect_btn（需反射开 setOptionalIconsVisible）
        pm.getMenu().add(0, 0, 0, "下一首播放");
        pm.getMenu().add(0, 1, 1, "添加至播放列表");
        final boolean tagEditOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false);
        if (tagEditOn) {
            pm.getMenu().add(0, 3, 3, "音乐标签");
        }
        pm.getMenu().add(0, 2, 2, "加入歌单");
        pm.getMenu().findItem(0).setIcon(R.drawable.ic_wyy_next);
        pm.getMenu().findItem(1).setIcon(R.drawable.ic_wyy_playlist);
        pm.getMenu().findItem(2).setIcon(R.drawable.ic_wyy_collect_playlist);
        // 音乐标签（开关态才存在）：MDI 官方价格标签图标（开源 Apache 2.0，替换井号占位）
        if (pm.getMenu().findItem(3) != null) {
            pm.getMenu().findItem(3).setIcon(R.drawable.ic_mdi_tag);
        }
        setMenuIconsVisible(pm.getMenu());
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case 0:
                        if (musicService.playNextAt(position)) {
                            Toast.makeText(MainActivity.this, "下一首播放：" + song,
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this, "这首正在播放",
                                    Toast.LENGTH_SHORT).show();
                        }
                        return true;
                    case 1:
                        if (musicService.moveToQueueEnd(position)) {
                            Toast.makeText(MainActivity.this, "已添加至列表末尾：" + song,
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this, "已在列表末尾",
                                    Toast.LENGTH_SHORT).show();
                        }
                        return true;
                    case 2:
                        AddToPlaylistDialog.show(MainActivity.this, list.get(position));
                        return true;
                    case 3:
                        // 标签编辑：改的是文件本身（歌名/歌手/专辑/封面/歌词等）
                        LocalMusicBean tb = list.get(position);
                        Intent it = new Intent(MainActivity.this, TagEditActivity.class);
                        it.putExtra(TagEditActivity.EXTRA_PATH, tb.getPath());
                        it.putExtra(TagEditActivity.EXTRA_URI, tb.getUri());
                        it.putExtra(TagEditActivity.EXTRA_SONG, tb.getSong());
                        it.putExtra(TagEditActivity.EXTRA_SINGER, tb.getSinger());
                        it.putExtra(TagEditActivity.EXTRA_ALBUM, tb.getAlbum());
                        startActivity(it);
                        return true;
                    default:
                        return false;
                }
            }
        });
        pm.show();
    }

    /** 返回键处理：歌单多选态优先退出（歌单页无歌曲多选/搜索态冲突）；
     *  再歌曲多选态、搜索态；无活动态不消费（走系统默认）。
     *  OnBackPressedCallback 写法：targetSdk 33+ 预测性返回手势下
     *  废弃的 onBackPressed() 不再收到回调（返回直接退出 App 的根源） */
    private void setupBackHandling() {
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (plSelectMode) {
                    exitPlSelectMode();
                    return;
                }
                if (adapter != null && adapter.isSelectMode()) {
                    exitSelectMode();
                    return;
                }
                if (titleSearch != null && titleSearch.getVisibility() == View.VISIBLE) {
                    exitSearchMode();
                    return;
                }
                // 非曲库页：返回先回曲库（歌单/片库 → 曲库 → 再按才退出）
                if (pageMode != PAGE_HOME) {
                    switchPage(PAGE_HOME);
                    return;
                }
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                setEnabled(true);
            }
        });
    }

    /** PopupMenu 菜单项显示图标 + 主题自适应 tint（日深灰/夜浅灰，图标矢量本体纯白
     *  在日间白底菜单上会隐形）。static 公共：GroupDetailActivity 等页面菜单复用 */
    public static void applyMenuIcons(Menu menu, android.content.Context ctx) {
        try {
            java.lang.reflect.Method m = menu.getClass().getDeclaredMethod(
                    "setOptionalIconsVisible", boolean.class);
            m.setAccessible(true);
            m.invoke(menu, true);
        } catch (Throwable ignored) {
            // 不可显示图标时退化为纯文字，不影响功能
        }
        int tintColor = androidx.core.content.ContextCompat.getColor(ctx, R.color.back_icon);
        for (int i = 0; i < menu.size(); i++) {
            MenuItem mi = menu.getItem(i);
            android.graphics.drawable.Drawable d = mi.getIcon();
            if (d != null) {
                d.mutate();
                d.setTint(tintColor);
                mi.setIcon(d);
            }
        }
    }

    /** PopupMenu 菜单项显示图标（appcompat 默认隐藏，需反射调 MenuBuilder）；
     *  同时给每个图标套主题自适应 tint（back_icon：日间深灰/夜间浅灰）
     *  ——图标矢量本体纯白，日间白底菜单上白图标会看不见，必须按主题染色 */
    private void setMenuIconsVisible(Menu menu) {
        applyMenuIcons(menu, this);
    }

    /** 播放全部：从当前展示顺序的第一首开始播（含搜索过滤/排序后的首行）；
     *  走 playAtFromList 整队重建——队列换成当前列表（顺序=展示顺序），
     *  而不是只在旧队列里定位（否则播放列表面板仍是旧队列） */
    private void playAllFromVisibleHead() {
        if (musicService == null || adapter == null || adapter.getItemCount() == 0) {
            Toast.makeText(this, "列表为空", Toast.LENGTH_SHORT).show();
            return;
        }
        List<LocalMusicBean> visible = new java.util.ArrayList<>();
        for (int i = 0; i < adapter.getItemCount(); i++) {
            int real = adapter.getRealPosition(i);
            if (real >= 0 && real < musicService.getMusicList().size()) {
                visible.add(musicService.getMusicList().get(real));
            }
        }
        if (visible.isEmpty()) {
            Toast.makeText(this, "列表为空", Toast.LENGTH_SHORT).show();
            return;
        }
        // 心动队列被替换：标志复位（歌单页图标变灰由 onTrackChanged 刷）
        musicService.playAtFromList(visible, visible.get(0));
    }

    /** 排序菜单：默认（媒体库序）/名称/歌手/时间；当前项红字标出；点当前项切升降；
     *  选择落 SP 持久化，下次启动回读 */
    private void showSortMenu(View anchor) {
        if (adapter == null) {
            return;
        }
        final int field = adapter.getSortField();
        final String dir = adapter.isSortAsc() ? " ↑" : " ↓";
        String[] labels = {
                "默认",
                field == LocalMusicAdapter.SORT_TITLE ? "名称" + dir : "名称",
                field == LocalMusicAdapter.SORT_ARTIST ? "歌手" + dir : "歌手",
                field == LocalMusicAdapter.SORT_DATE ? "时间" + dir : "时间",
        };
        int active = field == LocalMusicAdapter.SORT_TITLE ? 1
                : field == LocalMusicAdapter.SORT_ARTIST ? 2
                : field == LocalMusicAdapter.SORT_DATE ? 3 : 0;
        SortMenu.show(this, anchor, labels, active, new SortMenu.OnPick() {
            @Override
            public void onPick(int index) {
                int f;
                boolean asc;
                switch (index) {
                    case 0:
                        f = LocalMusicAdapter.SORT_NONE;
                        asc = true;
                        break;
                    case 2:
                        f = LocalMusicAdapter.SORT_ARTIST;
                        asc = field != f || !adapter.isSortAsc();
                        break;
                    case 3:
                        f = LocalMusicAdapter.SORT_DATE;
                        asc = field != f || !adapter.isSortAsc();
                        break;
                    case 1:
                    default:
                        f = LocalMusicAdapter.SORT_TITLE;
                        asc = field != f || !adapter.isSortAsc();
                        break;
                }
                adapter.setSort(f, asc);
                // 持久化排序偏好
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                        .putInt(KEY_SORT_FIELD, f)
                        .putBoolean(KEY_SORT_ASC, asc)
                        .apply();
                updateSortLabel();
            }
        });
    }

    /** 启动时回读持久化的排序偏好（无记录保持默认序） */
    private void restoreSortPref() {
        if (adapter == null) {
            return;
        }
        android.content.SharedPreferences sp =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        int field = sp.getInt(KEY_SORT_FIELD, LocalMusicAdapter.SORT_NONE);
        if (field < LocalMusicAdapter.SORT_NONE || field > LocalMusicAdapter.SORT_DATE) {
            field = LocalMusicAdapter.SORT_NONE; // 越界防御（未来字段删减）
        }
        boolean asc = sp.getBoolean(KEY_SORT_ASC, true);
        adapter.setSort(field, asc);
    }

    // ==================== Tab / 分组浏览 ====================

    /** 切换主 Tab。
     *  0=单曲（列表直通）；1/2/3=歌手/专辑/文件夹（分组页）。
     *  任何 Tab 点击都会退出组内浏览态 */
    private void switchTab(int tab) {
        if (currentTab == tab && browsingFromTab == -1) {
            return; // 已在该 Tab 顶级态
        }
        rememberTabScroll(); // 换 adapter 前把当前 Tab 位置存下来，切回去再还原
        currentTab = tab;
        browsingFromTab = -1;
        renderTab();
        restoreTabScroll(tab);
    }

    /** 各 Tab 的滚动位置快照（4 = 单曲/歌手/专辑/文件夹）。
     *  RecyclerView 只有一个，切 Tab 时 adapter 与 LayoutManager 都被换掉，
     *  列表位置会被清零——所以每个 Tab 的位置自己存、切回来自己还原。
     *  Parcelable 直接用 LayoutManager.onSaveInstanceState 的产物（位置+偏移） */
    private final android.os.Parcelable[] tabScrollState = new android.os.Parcelable[4];

    /** 记住当前 Tab 的滚动位置（切 Tab 前调用；列表还没布局时快照为 null，跳过即可） */
    private void rememberTabScroll() {
        if (musicRv == null || currentTab < 0 || currentTab >= tabScrollState.length) {
            return;
        }
        RecyclerView.LayoutManager lm = musicRv.getLayoutManager();
        if (lm != null) {
            tabScrollState[currentTab] = lm.onSaveInstanceState();
        }
    }

    /** 还原目标 Tab 的滚动位置：必须在 adapter/LayoutManager 都换好之后调用，
     *  LayoutManager 会把快照当 pending state 在下一帧布局时应用（内部会 requestLayout） */
    private void restoreTabScroll(int tab) {
        if (musicRv == null || tab < 0 || tab >= tabScrollState.length) {
            return;
        }
        android.os.Parcelable state = tabScrollState[tab];
        RecyclerView.LayoutManager lm = musicRv.getLayoutManager();
        if (state != null && lm != null) {
            lm.onRestoreInstanceState(state);
        }
    }

    /** 无守卫渲染当前 Tab（重扫后数据源变动时刷新）。
     *  每个 Tab 记住各自的滚动位置（切回恢复）。 */
    private void renderTab() {
        int tab = currentTab;
        if (tab == 0) {
            // 单曲：回歌曲列表（清组），工具栏全量显示
            if (adapter != null) {
                adapter.setGroup(null);
                // 搜索态切 Tab（对称补全）：分组页输入的搜索词同样重放给歌曲 adapter，
                // 否则从歌手/专辑切回时搜索词"丢失"，单曲列表显示全量
                if (searchEt != null && searchEt.getText().length() > 0) {
                    adapter.setFilter(searchEt.getText().toString());
                }
            }
            currentGroupAdapter = null;
            musicRv.setAdapter(adapter);
            toolbarView.setVisibility(View.VISIBLE);
            playAllText.setVisibility(View.VISIBLE);
            bindTabLayout(tab);
        } else {
            // 分组页：工具栏隐藏（播放全部/排序不适用），RV 换分组 adapter
            List<GroupAdapter.Group> groups = buildTabGroups(tab);
            int icon = tab == 1 ? R.drawable.ic_person
                    : tab == 2 ? R.drawable.ic_album : R.drawable.ic_folder;
            List<LocalMusicBean> src = musicService == null
                    ? java.util.Collections.<LocalMusicBean>emptyList()
                    : musicService.getMusicList();
            GroupAdapter ga = new GroupAdapter(this, groups, icon, tab == 2, src);
            // 搜索态切 Tab / 重扫重建：保持当前搜索词的过滤效果
            if (searchEt != null && searchEt.getText().length() > 0) {
                ga.setFilter(searchEt.getText().toString());
            }
            ga.setOnGroupClickListener(new GroupAdapter.OnGroupClickListener() {
                @Override
                public void onGroupClick(GroupAdapter.Group group) {
                    openGroupDetail(group);
                }
            });
            currentGroupAdapter = ga;
            musicRv.setAdapter(ga);
            toolbarView.setVisibility(View.GONE);
            bindTabLayout(tab);
        }
        updateTabStyles();
        updateCountText();
        refreshSideIndex();
        refreshGlass(); // 切 Tab 换 adapter/换分组数据：底纹同样必须重录
    }

    /** 各 Tab 独立的 LayoutManager（一个 Tab 一个实例：切 Tab 换 adapter+LayoutManager，
     *  滚动锚点天然隔离，互不串位；状态由实例自身持有，无需手动 save/restore） */
    private final LinearLayoutManager[] tabLayouts = new LinearLayoutManager[4];

    /** 取该 Tab 的 LayoutManager（无则建），并挂到 RV */
    private void bindTabLayout(int tab) {
        if (tabLayouts[tab] == null) {
            tabLayouts[tab] = new LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false);
        }
        musicRv.setLayoutManager(tabLayouts[tab]);
    }

    /** 构建分组数据：歌手 Tab 按歌手名、专辑 Tab 按专辑名（副标题=歌手）、
     *  文件夹 Tab 按歌曲完整父目录（同目录同名不合并：键=目录路径，标题=目录名，副标题=完整路径） */
    private List<GroupAdapter.Group> buildTabGroups(int tab) {
        List<LocalMusicBean> list = musicService == null
                ? java.util.Collections.<LocalMusicBean>emptyList() : musicService.getMusicList();
        GroupAdapter.KeyOf keyOf;
        if (tab == 1) {
            keyOf = new GroupAdapter.KeyOf() {
                @Override
                public String keyOf(LocalMusicBean b) {
                    return b.getSinger();
                }
            };
        } else if (tab == 2) {
            keyOf = new GroupAdapter.KeyOf() {
                @Override
                public String keyOf(LocalMusicBean b) {
                    return b.getAlbum();
                }
                // 副标题（组内首曲歌手）由调用方后处理填充
            };
        } else {
            keyOf = new GroupAdapter.KeyOf() {
                @Override
                public String keyOf(LocalMusicBean b) {
                    // 键=完整父目录路径（同名目录不同路径 → 不合并）
                    String p = b.getPath();
                    if (p == null) {
                        return "未知";
                    }
                    int slash = p.lastIndexOf('/');
                    return slash > 0 ? p.substring(0, slash) : "根目录";
                }

                @Override
                public String titleOf(String key) {
                    // 标题=目录名（路径末段）
                    int slash = key.lastIndexOf('/');
                    return slash >= 0 ? key.substring(slash + 1) : key;
                }

                @Override
                public String subtitleOf(String key) {
                    // 副标题=完整路径（区分同名目录）
                    return key;
                }
            };
        }
        List<GroupAdapter.Group> result = GroupAdapter.buildGroups(list, keyOf);
        if (tab == 2) {
            // 专辑 Tab：副标题=组内第一首的歌手
            for (GroupAdapter.Group g : result) {
                if (!g.indexes.isEmpty()) {
                    int first = g.indexes.get(0);
                    if (first >= 0 && first < list.size()) {
                        g.subtitle = list.get(first).getSinger();
                    }
                }
            }
        } else if (tab == 3) {
            // 文件夹副标题由 subtitleOf 提供（完整路径），无需后处理
        }
        return result;
    }

    /** 快速索引条初始化：触摸选字母→气泡跟随手指+列表定位；抬起收气泡；
     *  列表滚动反向高亮当前字母段（触摸中忽略，避免互抢） */
    private void setupSideIndex() {
        sideIndexBar = findViewById(R.id.local_music_side_index);
        indexBubble = findViewById(R.id.local_music_bubble);
        sideIndexBar.setOnLetterChangeListener(new SideIndexBar.OnLetterChangeListener() {
            @Override
            public void onLetterChanged(String letter, float touchY) {
                indexBubble.setText(letter);
                // 气泡 y 跟手指：索引条在父容器中的位置 + 触点 - 半高
                indexBubble.setTranslationY(sideIndexBar.getY() + touchY - indexBubble.getHeight() / 2f);
                indexBubble.setVisibility(View.VISIBLE);
                scrollToLetter(letter);
            }
        });
        sideIndexBar.setOnReleaseListener(new SideIndexBar.OnReleaseListener() {
            @Override
            public void onRelease() {
                indexBubble.setVisibility(View.GONE);
            }
        });
        // 列表滚动反向联动：取第一个可见分组的字母（共享 RV，四 Tab 都走，内部判 Tab）
        musicRv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView rv, int dx, int dy) {
                if (currentTab == 0 || currentGroupAdapter == null
                        || sideIndexBar.getVisibility() != View.VISIBLE || sideIndexBar.isTouching()) {
                    return;
                }
                LinearLayoutManager lm = tabLayouts[currentTab];
                if (lm == null) {
                    return;
                }
                int pos = lm.findFirstVisibleItemPosition();
                List<GroupAdapter.Group> shown = currentGroupAdapter.getShownGroups();
                if (pos >= 0 && pos < shown.size() && shown.get(pos).letter != null) {
                    sideIndexBar.setActiveQuiet(shown.get(pos).letter);
                }
            }
        });
    }

    /** 刷新索引条：仅歌手/专辑 Tab 且有显示数据时可见（文件夹 Tab 不用：目录名导航价值低）；
     *  字母集=当前显示分组（含搜索过滤命中）的拼音首字母，按出现顺序去重。
     *  显示时列表右侧让出条宽（paddingRight，行内容不被字母条压住），
     *  隐藏/其他 Tab 还原全宽（“N 首”位置回到原位） */
    private void refreshSideIndex() {
        if (sideIndexBar == null) {
            return; // 未初始化前（极端时序）防御
        }
        if (currentTab == 0 || currentTab == 3 || currentGroupAdapter == null) {
            sideIndexBar.setVisibility(View.GONE);
            indexBubble.setVisibility(View.GONE);
            musicRv.setPadding(0, musicRv.getPaddingTop(), 0, musicRv.getPaddingBottom());
            return;
        }
        List<GroupAdapter.Group> shown = currentGroupAdapter.getShownGroups();
        List<String> letters = new ArrayList<>();
        for (GroupAdapter.Group g : shown) {
            if (g.letter != null && !letters.contains(g.letter)) {
                letters.add(g.letter);
            }
        }
        if (letters.isEmpty()) {
            sideIndexBar.setVisibility(View.GONE);
            musicRv.setPadding(0, musicRv.getPaddingTop(), 0, musicRv.getPaddingBottom());
            return;
        }
        sideIndexBar.setLetters(letters);
        sideIndexBar.setVisibility(View.VISIBLE);
        // 行内容让位：右 padding = 条宽（分组行不与字母条重叠）
        musicRv.setPadding(0, musicRv.getPaddingTop(),
                sideIndexBar.getBarWidthPx(), musicRv.getPaddingBottom());
    }

    /** 索引条导航：滚到该字母第一个分组（显示集内查找，将该组置顶） */
    private void scrollToLetter(String letter) {
        if (currentGroupAdapter == null) {
            return;
        }
        List<GroupAdapter.Group> shown = currentGroupAdapter.getShownGroups();
        for (int i = 0; i < shown.size(); i++) {
            if (letter.equals(shown.get(i).letter)) {
                LinearLayoutManager lm = tabLayouts[currentTab];
                if (lm != null) {
                    lm.scrollToPositionWithOffset(i, 0);
                }
                return;
            }
        }
    }

    /** 点组名：新开组内歌曲页（独立 Activity，返回按钮/交互与播放页同款） */
    private void openGroupDetail(GroupAdapter.Group group) {
        openGroupDetail(group, currentTab);
    }

    /** 同上，但显式指定来源 Tab（搜索结果里的组可能来自任意一个分组 Tab） */
    private void openGroupDetail(GroupAdapter.Group group, int tab) {
        int[] idx = new int[group.indexes.size()];
        for (int i = 0; i < group.indexes.size(); i++) {
            idx[i] = group.indexes.get(i);
        }
        Intent it = new Intent(this, GroupDetailActivity.class);
        it.putExtra(GroupDetailActivity.EXTRA_TAB, tab);
        it.putExtra(GroupDetailActivity.EXTRA_TITLE, group.title);
        it.putExtra(GroupDetailActivity.EXTRA_INDEXES, idx);
        startActivity(it);
    }

    /** Tab 样式：选中红字+红条，未选灰字无条 */
    private void updateTabStyles() {
        int[][] tabTextBars = {
                {R.id.local_music_tab_single_text, R.id.local_music_tab_single_bar},
                {R.id.local_music_tab_artist_text, R.id.local_music_tab_artist_bar},
                {R.id.local_music_tab_album_text, R.id.local_music_tab_album_bar},
                {R.id.local_music_tab_folder_text, R.id.local_music_tab_folder_bar},
        };
        for (int i = 0; i < tabTextBars.length; i++) {
            boolean active = i == currentTab;
            TextView tv = findViewById(tabTextBars[i][0]);
            tv.setTextColor(active ? 0xFFEC4141 : 0xFF9B9B9B);
            tv.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            View bar = findViewById(tabTextBars[i][1]);
            bar.setBackgroundColor(active ? 0xFFEC4141 : 0x00000000);
        }
    }

    @Override
    public void onCoverLoaded(Bitmap cover) {
        miniBar.onCoverLoaded(cover);
    }

    /** 重建/绑定后从服务同步当前状态 */
    private void refreshUiFromService() {
        // 迷你栏一次全量同步（曲目信息 + 播放态/旋转 + 封面），四页同一入口
        miniBar.bind(musicService);
        if (musicService != null) {
            if (adapter != null) {
                adapter.setCurrentPlaying(musicService.getCurrentPlayPosition());
            }
        }
        // 关键：后台重扫/Activity 重建时监听器不在场，收不到 onListLoaded，
        // 重绑路径必须自己比对曲库版本把列表与计数一起补刷新。旧实现只补了
        // 计数——数字会变、单曲列表停在旧数据（用户可见的"列表不刷新"）
        syncMusicList(false);
        updateCountText();
        if (musicRv != null && adapter == null) {
            // 保险：onServiceConnected 里 adapter 一般已建好，此处兜底极端时序
        }
    }

    // ==================== 歌单区（同页切换） ====================

    /** 主页三分页切换（曲库/歌单/片库）：内容区互斥显隐，底栏高亮同步，迷你栏不动；
     *  进片库时按需引导视频读取权限并扫描（ensureVideoPermissionAndScan） */
    private void switchPage(int target) {
        if (pageMode == target) {
            return;
        }
        pageMode = target;
        // 离开歌单页退出歌单多选（工具条不跨页遗留）
        if (pageMode != PAGE_PLAYLIST && plSelectMode) {
            exitPlSelectMode();
        }
        homeContent.setVisibility(pageMode == PAGE_HOME ? View.VISIBLE : View.GONE);
        playlistContent.setVisibility(pageMode == PAGE_PLAYLIST ? View.VISIBLE : View.GONE);
        videoContent.setVisibility(pageMode == PAGE_VIDEO ? View.VISIBLE : View.GONE);
        updateNavHighlight();
        if (pageMode == PAGE_PLAYLIST) {
            reloadPlaylists();
            // 从搜索态回主页时收起键盘与搜索态
            if (titleSearch != null && titleSearch.getVisibility() == View.VISIBLE) {
                exitSearchMode();
            }
        } else if (pageMode == PAGE_VIDEO) {
            ensureVideoPermissionAndScan();
        }
        // 换页即换底纹：不显式重录的话，只能指望"内容在动/缓存过期"这类
        // 间接信号——从片库（背后是空页面，底纹最黑）切回曲库时，胶囊就会
        // 顶着一块黑底压在列表上
        refreshGlass();
    }

    /** 底部导航高亮（三分页）：当前页 Tab 红+粗体+灰阶胶囊底，其余灰；
     *  选上浮动效当前停用（注释保留，先看纯胶囊底的效果） */
    private void updateNavHighlight() {
        int homeColor = getColor(pageMode == PAGE_HOME ? R.color.neteas_red : R.color.grey_light);
        int plColor = getColor(pageMode == PAGE_PLAYLIST ? R.color.neteas_red : R.color.grey_light);
        int vColor = getColor(pageMode == PAGE_VIDEO ? R.color.neteas_red : R.color.grey_light);
        ImageView homeIcon = findViewById(R.id.nav_tab_home_icon);
        TextView homeText = findViewById(R.id.nav_tab_home_text);
        homeIcon.setColorFilter(homeColor, android.graphics.PorterDuff.Mode.SRC_IN);
        homeText.setTextColor(homeColor);
        homeText.setTypeface(null, pageMode == PAGE_HOME
                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        ImageView plIcon = findViewById(R.id.nav_tab_playlist_icon);
        TextView plText = findViewById(R.id.nav_tab_playlist_text);
        plIcon.setColorFilter(plColor, android.graphics.PorterDuff.Mode.SRC_IN);
        plText.setTextColor(plColor);
        plText.setTypeface(null, pageMode == PAGE_PLAYLIST
                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        // 片库（开关隐藏时着色无害——View 不在也不报错）
        ImageView vIcon = findViewById(R.id.nav_tab_video_icon);
        TextView vText = findViewById(R.id.nav_tab_video_text);
        if (vIcon != null && vText != null) {
            vIcon.setColorFilter(vColor, android.graphics.PorterDuff.Mode.SRC_IN);
            vText.setTextColor(vColor);
            vText.setTypeface(null, pageMode == PAGE_VIDEO
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        View homeTab = findViewById(R.id.nav_tab_home);
        View plTab = findViewById(R.id.nav_tab_playlist);
        View vTab = findViewById(R.id.nav_tab_video);
        homeTab.setSelected(pageMode == PAGE_HOME);
        plTab.setSelected(pageMode == PAGE_PLAYLIST);
        if (vTab != null) {
            vTab.setSelected(pageMode == PAGE_VIDEO);
        }
        // animateTab(homeTab, pageMode == PAGE_HOME);
        // animateTab(plTab, pageMode == PAGE_PLAYLIST);
        // animateTab(vTab, pageMode == PAGE_VIDEO);
    }

    /** 片库 Tab 显隐（设置页「视频页开关」控制；onResume 读新值即时生效）；
     *  开关关掉时若正停在片库页则退回曲库页 */
    private void applyVideoTabVisibility() {
        boolean on = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_VIDEO_PAGE_ENABLED, false);
        findViewById(R.id.nav_tab_video).setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on && pageMode == PAGE_VIDEO) {
            switchPage(PAGE_HOME);
        }
        refreshGlass(); // 底栏宽度随 Tab 增减而变，胶囊捕获区跟着变
    }

    /** 进片库时保证视频读取权限并扫描：
     *  - 已授权（全量或部分）→ 直接扫（并记「授权过一次」）；
     *  - 未授权且从未弹过 → 弹系统授权（记「已问过」）；
     *  - 未授权但授权过至少一次 → 授权被系统收回（「仅本次允许」到期，
     *    一次性的正确语义就是下次会话再问）→ 重新弹框；若是设置了硬拒绝，
     *    系统对 requestPermissions 自动不弹框、回调直接拒绝，不会骚扰；
     *  - 问过且从未授过（首次就硬拒）→ 不再弹，空态「去授权」跳系统设置 */
    private void ensureVideoPermissionAndScan() {
        if (hasVideoPermission()) {
            setVideoPermFlag(MusicService.KEY_VIDEO_PERM_GRANTED_ONCE, true);
            refreshVideoUi(true);
            reloadVideos();
            return;
        }
        android.content.SharedPreferences p =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        boolean asked = p.getBoolean(MusicService.KEY_VIDEO_PERM_ASKED, false);
        boolean grantedOnce = p.getBoolean(MusicService.KEY_VIDEO_PERM_GRANTED_ONCE, false);
        if (!asked || grantedOnce) {
            setVideoPermFlag(MusicService.KEY_VIDEO_PERM_ASKED, true);
            ActivityCompat.requestPermissions(this, videoPerms(), REQUEST_VIDEO_PERMISSION);
        }
        // 未授权（含弹窗中/被收回/拒过）：空态引导
        refreshVideoUi(false);
    }

    private void setVideoPermFlag(String key, boolean v) {
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(key, v).apply();
    }

    /** 视频权限请求集：Android 14+ 附带 VISUAL_USER_SELECTED（用户可选
     *  「选择照片和视频」部分授权——仅授权选中的视频，不带此项时该按钮不可用）；
     *  Android 13 仅 READ_MEDIA_VIDEO；更旧用读存储 */
    private String[] videoPerms() {
        if (Build.VERSION.SDK_INT >= 34) {
            return new String[]{Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED};
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_VIDEO};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    /** 视频读取权限：全量（READ_MEDIA_VIDEO）或部分（Android 14+ 用户选了
     *  「选择照片和视频」→ VISUAL_USER_SELECTED，MediaStore 仅能看到选中的）
     *  均算已授权（部分授权也是用户的明确选择，不是未授权） */
    private boolean hasVideoPermission() {
        if (Build.VERSION.SDK_INT >= 34) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO)
                    == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(this,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    == PackageManager.PERMISSION_GRANTED;
        }
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return ContextCompat.checkSelfPermission(this, perm)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Android 14+ 部分授权态（仅「选择照片和视频」）：能看到且只看到选中的视频 */
    private boolean isPartialVideoAccess() {
        return Build.VERSION.SDK_INT >= 34
                && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 后台扫描 MediaStore 视频集，回主线程刷列表与空态（点击项起播为全列表队列） */
    private void reloadVideos() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<VideoStore.VideoItem> loaded = VideoStore.loadAll(MainActivity.this);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        videos.clear();
                        videos.addAll(loaded);
                        refreshVideoUi(hasVideoPermission());
                    }
                });
            }
        }).start();
    }

    /** 刷片库列表/计数/空态；permGranted 决定空态文案与「去授权」按钮显隐 */
    private void refreshVideoUi(boolean permGranted) {
        videoAdapter.notifyDataSetChanged();
        // 部分授权（仅选中的视频可见）在计数处提示，让授权范围透明可感知
        videoCountTv.setText(videos.isEmpty() ? "" : (isPartialVideoAccess()
                ? "部分授权 · 选中 " + videos.size() + " 个" : "共 " + videos.size() + " 个"));
        boolean empty = videos.isEmpty();
        findViewById(R.id.video_empty).setVisibility(empty ? View.VISIBLE : View.GONE);
        videoRv.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) {
            if (permGranted) {
                videoEmptyGoVisibility(false);
                videoEmptyTitle.setText("没有找到视频");
                videoEmptySub.setText("确认手机中有视频文件，且已被系统媒体库收录");
            } else {
                videoEmptyGoVisibility(true);
                videoEmptyTitle.setText("未获得视频读取权限");
                videoEmptySub.setText("点击下方去系统设置开启，完成后重新进入片库");
            }
        } else {
            videoEmptyGoVisibility(false);
        }
        refreshGlass(); // 片库列表/空态切换：底纹跟着重录
    }

    private void videoEmptyGoVisibility(boolean show) {
        findViewById(R.id.video_empty_go).setVisibility(show ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_STORAGE_PERMISSION) {
            // 授权完成后补扫一次：首次安装时 ensureMusicLoaded 已在弹框期间
            // 跑过（无权限扫出空列表、listLoaded 已置位），不补扫的话列表
            // 保持空直到重启 app。重扫后无选中曲目自动选回上次的（无记录
            // 则第一首），不自动出声；拒绝授权不动作（空列表自说明）
            boolean granted = true;
            for (String p : storagePerms()) {
                if (ContextCompat.checkSelfPermission(this, p)
                        != PackageManager.PERMISSION_GRANTED) {
                    granted = false;
                    break;
                }
            }
            if (granted && musicService != null) {
                musicService.rescanAfterPermissionGranted();
                refreshUiFromService();
            }
            return;
        }
        if (requestCode == REQUEST_VIDEO_PERMISSION) {
            // 不看 grantResults（多权限请求顺序不定）：授权态以系统当前状态为准。
            // 授权成功（含部分授权）：记「授权过一次」并扫描；拒绝/被收回：空态
            // 自说明（含「去授权」），不再加 Toast 骚扰（硬拒绝下每次进片库都会
            // 触发一次静默回调，弹 Toast 会刷屏）
            if (hasVideoPermission()) {
                setVideoPermFlag(MusicService.KEY_VIDEO_PERM_GRANTED_ONCE, true);
                reloadVideos();
            } else {
                refreshVideoUi(false);
            }
        }
    }
    /** 选中 Tab 上浮 3dp（Overshoot 弹一下），未选中回落归位；
     *  位置未变时跳过，避免重复动画 */
    private void animateTab(View tab, boolean active) {
        if (tab == null) {
            return;
        }
        float target = active ? -dp(3) : 0f;
        if (tab.getTranslationY() != target) {
            tab.animate().translationY(target)
                    .setDuration(180)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(1.4f))
                    .start();
        }
    }

    /** 心动模式激活中：当前播放队列全部来自喜欢的音乐（默认歌单）。
     *  实现：shufflePlayFavorite 播放时置位，检测到队列顺序不再全是喜欢歌单内的曲目时复位 */
    private boolean heartbeatActive = false;

    /** 心动按钮配色（激活=红 EC4141，未激活=灰 B4B4B4） */
    private void updateHeartbeatIcon(ImageView iv) {
        // 注意 alpha 通道必须写全 8 位（0xFFEC4141）；上轮 0xEC4141 少了 alpha=00 → 图标隐形，
        // 即“点击后心动按钮不见”的根因
        iv.setColorFilter(heartbeatActive ? 0xFFEC4141 : 0xFFB4B4B4,
                android.graphics.PorterDuff.Mode.SRC_IN);
    }

    /** 心动：随机播放「我喜欢的音乐」——匹配本地曲目，打乱后设为队列从首播。
     *  顺手置心动模式标志（UI 同步变红；后续切回非心动队列自动复位） */
    private void shufflePlayFavorite(PlaylistStore.Playlist fav) {
        if (musicService == null) {
            Toast.makeText(this, "稍候再试", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.ArrayList<LocalMusicBean> matched = new java.util.ArrayList<>();
        for (PlaylistStore.Entry e : fav.entries) {
            LocalMusicBean b = musicService.findBeanByStableKey(e.stableKey);
            if (b != null) {
                matched.add(b);
            }
        }
        if (matched.isEmpty()) {
            Toast.makeText(this, "喜欢的音乐还没有可播曲目", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.Collections.shuffle(matched);
        heartbeatActive = true;
        // 只刷 favorite 行（position 0，图标变红），不整套重绑列表（避免封面重加载闪烁）
        if (playlistAdapter != null) {
            playlistAdapter.notifyItemChanged(0);
        }
        musicService.playAtFromList(matched, matched.get(0));
    }

    /** 重读歌单列表 */
    private void reloadPlaylists() {
        playlists = PlaylistStore.loadAll(this);
        applyPlaylistSort();
        if (playlistAdapter != null) {
            playlistAdapter.notifyDataSetChanged();
            playlistEmptyView.setVisibility(
                    playlists.isEmpty() ? View.VISIBLE : View.GONE);
        }
        refreshGlass(); // 歌单页列表重建：底纹跟着重录
    }

    // ==================== 歌单页排序（字段排序 + 手动拖动） ====================

    /**
     * 应用歌单排序（在 reloadPlaylists 里统一调用，是所有歌单增删改后的必经点）。
     *
     * 默认歌单（我喜欢的音乐）**永远置顶第 0 行**：它的红心图标、心动按钮、
     * 多选导出里"跳过默认歌单"的判定都依赖这个位置，排序只作用于其后的歌单。
     * 次级键统一用名称（数量/时间相同的两个歌单保持可预期顺序，不随载入顺序抖动）。
     */
    private void applyPlaylistSort() {
        if (playlists == null || playlists.size() <= 1) {
            return;
        }
        if (plSortField == PL_SORT_NONE) {
            // 手动序：拖过就用手动序列（收藏恒置顶，新歌单插在其后）；
            // 没拖过则原样返回，保持 PlaylistStore 原生序（收藏置顶 + 新建在前）
            PlaylistStore.applySavedOrder(this, playlists);
            return;
        }
        PlaylistStore.Playlist fav = null;
        List<PlaylistStore.Playlist> rest = new ArrayList<>();
        for (PlaylistStore.Playlist p : playlists) {
            if (PlaylistStore.isFavorite(p)) {
                fav = p;
            } else {
                rest.add(p);
            }
        }
        final int dir = plSortAsc ? 1 : -1;
        final java.text.Collator coll = java.text.Collator.getInstance(java.util.Locale.CHINA);
        java.util.Collections.sort(rest, new java.util.Comparator<PlaylistStore.Playlist>() {
            @Override
            public int compare(PlaylistStore.Playlist a, PlaylistStore.Playlist b) {
                String an = a.name == null ? "" : a.name;
                String bn = b.name == null ? "" : b.name;
                int cmp;
                switch (plSortField) {
                    case PL_SORT_NAME:
                        cmp = PinyinSortUtil.compare(an, bn, coll);
                        break;
                    case PL_SORT_COUNT:
                        cmp = Integer.compare(a.entries == null ? 0 : a.entries.size(),
                                b.entries == null ? 0 : b.entries.size());
                        if (cmp == 0) {
                            cmp = PinyinSortUtil.compare(an, bn, coll);
                        }
                        break;
                    case PL_SORT_DATE:
                    default:
                        cmp = Long.compare(a.createdAt, b.createdAt);
                        if (cmp == 0) {
                            cmp = PinyinSortUtil.compare(an, bn, coll);
                        }
                        break;
                }
                return cmp * dir;
            }
        });
        playlists.clear();
        if (fav != null) {
            playlists.add(fav);
        }
        playlists.addAll(rest);
    }

    /** 歌单页「更多」菜单：新建歌单 / 导入歌单 / 排序（排序再弹统一的 SortMenu） */
    private void showPlaylistMoreMenu(final View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        // 与行内三点菜单同款：图标 + 文字
        pm.getMenu().add(0, 0, 0, "新建歌单").setIcon(R.drawable.ic_ms_add);
        pm.getMenu().add(0, 1, 1, "导入歌单").setIcon(R.drawable.ic_mdi_import);
        pm.getMenu().add(0, 2, 2, "排序").setIcon(R.drawable.ic_ms_sort);
        setMenuIconsVisible(pm.getMenu());
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case 0:
                        showCreatePlaylistDialog();
                        return true;
                    case 1:
                        importPlaylistFile();
                        return true;
                    default:
                        showPlaylistSortMenu(anchor);
                        return true;
                }
            }
        });
        pm.show();
    }

    /** 歌单排序菜单：默认（含手动序）/名称/歌曲数/创建时间；当前项红字标出；
     *  点当前项切升降序；选择落 SP 持久化，下次启动回读 */
    private void showPlaylistSortMenu(View anchor) {
        final String dir = plSortAsc ? " ↑" : " ↓";
        String[] labels = {
                "默认",
                plSortField == PL_SORT_NAME ? "名称" + dir : "名称",
                plSortField == PL_SORT_COUNT ? "歌曲数" + dir : "歌曲数",
                plSortField == PL_SORT_DATE ? "创建时间" + dir : "创建时间",
        };
        int active = plSortField == PL_SORT_NAME ? 1
                : plSortField == PL_SORT_COUNT ? 2
                : plSortField == PL_SORT_DATE ? 3 : 0;
        SortMenu.show(this, anchor, labels, active, new SortMenu.OnPick() {
            @Override
            public void onPick(int index) {
                int f;
                boolean asc;
                switch (index) {
                    case 0:
                        f = PL_SORT_NONE;
                        asc = true;
                        break;
                    case 2:
                        f = PL_SORT_COUNT;
                        asc = plSortField != f || !plSortAsc;
                        break;
                    case 3:
                        f = PL_SORT_DATE;
                        asc = plSortField != f || !plSortAsc;
                        break;
                    default:
                        f = PL_SORT_NAME;
                        asc = plSortField != f || !plSortAsc;
                        break;
                }
                plSortField = f;
                plSortAsc = asc;
                savePlSortPref();
                reloadPlaylists(); // 内部再 applyPlaylistSort + notifyDataSetChanged
            }
        });
        /* 「手动排序」归在「默认」模式下（拖过就按手动序，没拖过按原生序），
         * 所以菜单不再单列「手动顺序 / 清除手动排序」。若以后想恢复这个出口，
         * 在这里加回一项即可（PlaylistStore.clearOrder(this) + 置 PL_SORT_NONE）。 */
    }

    /** 落盘排序偏好 + 刷新按钮染色（手动序/字段序都算"非默认"） */
    private void savePlSortPref() {
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                .putInt(KEY_PL_SORT_FIELD, plSortField)
                .putBoolean(KEY_PL_SORT_ASC, plSortAsc)
                .apply();
        updatePlSortButton();
    }

    /** 歌单排序按钮状态：非默认排序（字段/手动）染红，默认态用常规图标色。
     *  当前字段与方向由菜单里的「（当前）」+ ↑↓ 标记承担 */
    private void updatePlSortButton() {
        if (plSortBtn == null) {
            return;
        }
        // 手动序归「默认」模式：只有字段排序（名称/歌曲数/创建时间）算非默认染红
        boolean custom = plSortField != PL_SORT_NONE;
        plSortBtn.setImageTintList(android.content.res.ColorStateList.valueOf(
                getColor(custom ? R.color.neteas_red : R.color.back_icon)));
    }

    /** 启动时回读歌单排序偏好（越界防御：未来字段删减时退回默认序） */
    private void restorePlSortPref() {
        android.content.SharedPreferences sp =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        int field = sp.getInt(KEY_PL_SORT_FIELD, PL_SORT_NONE);
        if (field < PL_SORT_NONE || field > PL_SORT_DATE) {
            field = PL_SORT_NONE;
        }
        plSortField = field;
        plSortAsc = sp.getBoolean(KEY_PL_SORT_ASC, true);
        updatePlSortButton();
    }

    /**
     * 歌单页拖动排序（把手只在多选/排序态显示）。两条硬约束：
     *  1. 只能从把手起拖（isLongPressDragEnabled=false）——多选态点行是"勾选"，
     *     整行长按起拖会与它抢手势；
     *  2. 默认歌单（第 0 行）不可拖、也不能作为落点——它必须恒置顶，
     *     红心图标/心动按钮/多选导出"跳过默认歌单"都依赖这个位置。
     */
    private void setupPlaylistDragSort() {
        if (playlistRv == null) {
            return;
        }
        plTouchHelper = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override
            public boolean isLongPressDragEnabled() {
                return false; // 必须按把手
            }

            @Override
            public boolean canDropOver(RecyclerView rv, RecyclerView.ViewHolder current,
                                      RecyclerView.ViewHolder target) {
                return target.getBindingAdapterPosition() > 0; // 不许落到收藏歌单上面
            }

            @Override
            public int getMovementFlags(RecyclerView rv, RecyclerView.ViewHolder vh) {
                if (vh.getBindingAdapterPosition() <= 0) {
                    return makeMovementFlags(0, 0); // 收藏歌单不可拖
                }
                return super.getMovementFlags(rv, vh);
            }

            @Override
            public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder vh,
                                  RecyclerView.ViewHolder target) {
                int from = vh.getBindingAdapterPosition();
                int to = target.getBindingAdapterPosition();
                if (from <= 0 || to <= 0 || from == to || playlists == null
                        || from >= playlists.size() || to >= playlists.size()) {
                    return false;
                }
                // 同步内存顺序，否则松手重绑会闪回旧序
                PlaylistStore.Playlist moved = playlists.remove(from);
                playlists.add(to, moved);
                if (playlistAdapter != null) {
                    playlistAdapter.notifyItemMoved(from, to);
                }
                return true;
            }

            @Override
            public void onSwiped(RecyclerView.ViewHolder vh, int direction) {
                // 不支持滑动（删除走行首"更多"菜单，避免误删歌单）
            }

            @Override
            public void clearView(RecyclerView rv, RecyclerView.ViewHolder vh) {
                super.clearView(rv, vh);
                persistPlaylistOrder(); // 松手落库
            }
        });
        plTouchHelper.attachToRecyclerView(playlistRv);
    }

    /** 拖动结束：手动顺序落库，并把排序态切到"手动"（否则下次重读又按字段/默认序排） */
    private void persistPlaylistOrder() {
        if (playlists == null) {
            return;
        }
        List<String> ids = new ArrayList<>();
        for (PlaylistStore.Playlist p : playlists) {
            if (p != null && !PlaylistStore.isFavorite(p)) {
                ids.add(p.id);
            }
        }
        PlaylistStore.saveOrder(this, ids);
        plSortField = PL_SORT_NONE;
        plSortAsc = true;
        savePlSortPref();
    }

    /** 新建歌单弹窗 */
    private void showCreatePlaylistDialog() {
        final EditText et = new EditText(this);
        et.setHint("歌单名称");
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("新建歌单")
                .setView(wrapEdit(et))
                .setPositiveButton("创建", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        PlaylistStore.Playlist p =
                                PlaylistStore.create(MainActivity.this, et.getText().toString());
                        Toast.makeText(MainActivity.this, "已创建：" + p.name,
                                Toast.LENGTH_SHORT).show();
                        reloadPlaylists();
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    private View wrapEdit(EditText et) {
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(this);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(et, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    private static final int REQ_IMPORT_PLAYLIST = 10;
    private static final int REQ_EXPORT_PLAYLIST = 11;
    /** 每歌单一个文件的目录批量导出：选目标文件夹（ACTION_OPEN_DOCUMENT_TREE） */
    private static final int REQ_EXPORT_PLAYLIST_TREE = 12;
    private String pendingExportText;

    /** 导入歌单（SAF 选文件：JSON/M3U/M3U8/TXT/CSV 自动识别；支持多选）。
     *  不限 MIME：EXTRA_MIME_TYPES 是严格过滤，csv 这类 MIME 登记纷杂的文件
     *  （text/comma-separated-values / application/vnd.ms-excel /
     *  application/octet-stream…）不在名单里会被置灰选不了；
     *  内容格式由 importAny 嗅探，选错文件给明确提示 */
    private void importPlaylistFile() {
        Intent it = new Intent(Intent.ACTION_GET_CONTENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        // 多选：系统文件选择器（DocumentsUI）长按勾选多个文件，结果经
        // ClipData 返回；第三方文件管理器不支持时自然退化为单选
        it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(Intent.createChooser(it, "选择歌单文件"), REQ_IMPORT_PLAYLIST);
    }

    /** SAF uri → UTF-8 全文（导入解析用；异常向上抛给调用方计数） */
    private String readTextFromUri(android.net.Uri uri) throws java.io.IOException {
        java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        getContentResolver().openInputStream(uri), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        reader.close();
        return sb.toString();
    }

    /** 查 SAF 文件显示名（导入时 M3U/TXT/CSV 无名容器用它做歌单名） */
    private String queryFileName(android.net.Uri uri) {
        try {
            android.database.Cursor cur = getContentResolver().query(uri, null, null, null, null);
            if (cur != null) {
                try {
                    int idx = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0 && cur.moveToFirst()) {
                        return cur.getString(idx);
                    }
                } finally {
                    cur.close();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 「我喜欢的音乐」备份导入（JSON 带 favorite 标记）：
     *  收藏为空 → 原地恢复（并入默认收藏、去重，不建副本）；
     *  收藏非空 → 弹窗由用户选"合并进收藏 / 新建副本 / 取消"
     *  （App 内点红心永远进默认收藏，与"新建副本"的普通歌单无关） */
    private void importFavoriteBackup(String text) {
        java.util.List<PlaylistStore.Entry> entries = PlaylistStore.parseJsonEntries(text);
        if (entries == null) {
            Toast.makeText(this, "导入失败：不是有效的歌单文件", Toast.LENGTH_LONG).show();
            return;
        }
        if (PlaylistStore.isFavoriteEmpty(this)) {
            // 新装机器导入备份的典型路径：收藏空，直接原地恢复
            int added = PlaylistStore.mergeIntoFavorite(this, entries);
            Toast.makeText(this, "已恢复到收藏「" + PlaylistStore.FAVORITE_NAME
                    + "」，共 " + added + " 首", Toast.LENGTH_LONG).show();
            reloadPlaylists();
            return;
        }
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("恢复「" + PlaylistStore.FAVORITE_NAME + "」")
                .setMessage("当前收藏已有内容。并入收藏会自动跳过重复歌曲"
                        + "（备份共 " + entries.size() + " 首），"
                        + "也可新建独立歌单保留两份。")
                .setPositiveButton("合并进收藏", (d, w) -> {
                    int added = PlaylistStore.mergeIntoFavorite(this, entries);
                    int skipped = entries.size() - added;
                    String msg = added > 0
                            ? "已并入收藏，新增 " + added + " 首"
                            + (skipped > 0 ? "，跳过重复 " + skipped + " 首" : "")
                            : "收藏里都已有，未新增";
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    reloadPlaylists();
                })
                .setNeutralButton("新建副本", (d, w) -> {
                    PlaylistStore.Playlist p = PlaylistStore.importAny(this, text, null);
                    if (p != null) {
                        Toast.makeText(this, "已导入「" + p.name + "」，共 "
                                + p.entries.size() + " 首", Toast.LENGTH_LONG).show();
                        reloadPlaylists();
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_PLAYLIST) {
            if (resultCode == RESULT_OK && data != null) {
                // 多选：所选文件经 ClipData 携带（系统选择器）；单选仍走 getData
                java.util.ArrayList<android.net.Uri> uris = new java.util.ArrayList<>();
                if (data.getClipData() != null) {
                    for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                        android.net.Uri u = data.getClipData().getItemAt(i).getUri();
                        if (u != null) {
                            uris.add(u);
                        }
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
                if (uris.isEmpty()) {
                    return;
                }
                if (uris.size() == 1) {
                    // 单文件：沿用详细回执（歌单名/曲目数/失败原因）
                    try {
                        String text = readTextFromUri(uris.get(0));
                        // 收藏标记备份（本 App 导出的默认歌单）：走恢复分流——
                        // 收藏为空原地恢复；非空弹窗由用户选合并/新建副本
                        if (PlaylistStore.isFavoriteJson(text)) {
                            importFavoriteBackup(text);
                            return;
                        }
                        PlaylistStore.Playlist p = PlaylistStore.importAny(
                                this, text, queryFileName(uris.get(0)));
                        if (p == null) {
                            Toast.makeText(this, "导入失败：不是有效的歌单文件"
                                    + "（支持 JSON / M3U / M3U8 / TXT / CSV）",
                                    Toast.LENGTH_LONG).show();
                        } else if (p.importCount > 1) {
                            // 批量合集（多选导出的整包）：按导入总数回执
                            //（合集里的收藏备份若已原地恢复，计入且注明）
                            Toast.makeText(this, "已导入 " + p.importCount + " 个歌单"
                                    + (p.restoredFavorite ? "（含恢复到收藏）" : ""),
                                    Toast.LENGTH_LONG).show();
                            reloadPlaylists();
                        } else if (p.restoredFavorite) {
                            // 合集内仅一份收藏备份且收藏为空：纯恢复回执
                            Toast.makeText(this, "已恢复到收藏「"
                                    + PlaylistStore.FAVORITE_NAME + "」，共 "
                                    + p.entries.size() + " 首", Toast.LENGTH_LONG).show();
                            reloadPlaylists();
                        } else {
                            Toast.makeText(this, "已导入「" + p.name + "」，共 "
                                    + p.entries.size() + " 首（匹配状态进详情页查看）",
                                    Toast.LENGTH_LONG).show();
                            reloadPlaylists();
                        }
                    } catch (Exception e) {
                        Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                // 多文件：逐个导入（单文件失败不中断后续），汇总回执
                //（合集文件按展开后的歌单数计入）
                int imported = 0;
                int fileOk = 0;
                int fileFail = 0;
                for (android.net.Uri uri : uris) {
                    try {
                        String text = readTextFromUri(uri);
                        // 收藏标记 + 收藏为空：多文件场景不弹窗，直接原地恢复
                        //（备份整包首次搬家的典型路径）
                        if (PlaylistStore.isFavoriteJson(text)
                                && PlaylistStore.isFavoriteEmpty(this)) {
                            java.util.List<PlaylistStore.Entry> es =
                                    PlaylistStore.parseJsonEntries(text);
                            if (es != null) {
                                PlaylistStore.mergeIntoFavorite(this, es);
                                fileOk++;
                                imported++;
                                continue;
                            }
                        }
                        PlaylistStore.Playlist p = PlaylistStore.importAny(
                                this, text, queryFileName(uri));
                        if (p == null) {
                            fileFail++;
                        } else {
                            fileOk++;
                            imported += Math.max(1, p.importCount);
                        }
                    } catch (Exception e) {
                        fileFail++;
                    }
                }
                if (fileOk > 0) {
                    StringBuilder msg = new StringBuilder("已导入 ")
                            .append(imported).append(" 个歌单（来自 ")
                            .append(fileOk).append(" 个文件）");
                    if (fileFail > 0) {
                        msg.append("；").append(fileFail).append(" 个文件无法识别");
                    }
                    Toast.makeText(this, msg.toString(), Toast.LENGTH_LONG).show();
                    reloadPlaylists();
                } else {
                    Toast.makeText(this, "导入失败：所选文件均不是有效的歌单文件"
                            + "（支持 JSON / M3U / M3U8 / TXT / CSV）",
                            Toast.LENGTH_LONG).show();
                }
            }
            return;
        }
        if (requestCode == REQ_EXPORT_PLAYLIST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null
                    && pendingExportText != null) {
                try {
                    java.io.OutputStream os = getContentResolver()
                            .openOutputStream(data.getData(), "wt");
                    os.write(pendingExportText.getBytes("UTF-8"));
                    os.close();
                    Toast.makeText(this, "导出成功", Toast.LENGTH_SHORT).show();
                    // 歌单批量导出完成：退出多选态（单歌单导出不受影响）
                    if (pendingExportBatch) {
                        exitPlSelectMode();
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "写入失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
            pendingExportText = null;
            pendingExportBatch = false;
            return;
        }
        if (requestCode == REQ_EXPORT_PLAYLIST_TREE) {
            // 每歌单一个文件：选完目标文件夹，逐个建文件写入（DocumentsContract
            // 直用，不引 documentfile 库）；单个失败不中断，结束汇总回执。
            // 同名文件由系统 Provider 自动加序号后缀，不覆盖已有文件
            if (resultCode == RESULT_OK && data != null && data.getData() != null
                    && pendingTreeExport != null && pendingTreeExportFmt != null) {
                List<PlaylistStore.Playlist> sel = pendingTreeExport;
                String fmt = pendingTreeExportFmt;
                String mime = fmtToMime(fmt);
                int ok = 0;
                String failReason = null; // 首个失败原因（回执定位用）
                try {
                    android.net.Uri treeUri = data.getData();
                    // 持久化目录授权：临时 grant（挂在返回 intent 的 flag 上）在
                    // 部分定制 ROM（HyperOS/MIUI 等）不含子文档前缀授权，对 tree
                    // 建子文件时 SecurityException——"多选导出全失败而单歌单另存
                    // 正常"的根源；take 把授权落库（天然覆盖 tree 下全部后代 URI）。
                    // 返回 intent 没带 persistable 标志时 take 会抛：吞掉退回
                    // 临时授权继续尝试
                    try {
                        getContentResolver().takePersistableUriPermission(treeUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    } catch (Throwable ignored) {
                    }
                    // 目录 URI 必须用 UsingTree 变体构造（带 tree 段）：
                    // SAF 目录授权按 tree 段前缀匹配，裸 buildDocumentUri
                    // 生成的 URI 不带 tree 段，落在授权前缀之外——
                    // createDocument 必然 Permission Denial（复测"权限拒绝"的根源）
                    android.net.Uri dirUri = android.provider.DocumentsContract
                            .buildDocumentUriUsingTree(treeUri,
                                    android.provider.DocumentsContract.getTreeDocumentId(treeUri));
                    for (PlaylistStore.Playlist p : sel) {
                        try {
                            String body = PlaylistStore.exportText(this, p.id, fmt);
                            if (body == null) {
                                continue;
                            }
                            String name = (p.name == null || p.name.isEmpty() ? "playlist"
                                    : p.name.replaceAll("[\\\\/:*?\"<>|]", "_"));
                            android.net.Uri fileUri = android.provider.DocumentsContract
                                    .createDocument(getContentResolver(), dirUri,
                                            mime, name + "." + fmt);
                            if (fileUri == null) {
                                continue;
                            }
                            // "w" 而非 "wt"：个别 Provider 对 wt 模式支持不全
                            java.io.OutputStream os = getContentResolver()
                                    .openOutputStream(fileUri, "w");
                            os.write(body.getBytes("UTF-8"));
                            os.close();
                            ok++;
                        } catch (Exception e) {
                            if (failReason == null) {
                                failReason = e.getMessage() == null
                                        ? e.getClass().getSimpleName() : e.getMessage();
                            }
                            // 单个失败不中断，结束统一回执
                        }
                    }
                } catch (Exception e) {
                    if (failReason == null) {
                        failReason = e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage();
                    }
                }
                if (ok > 0) {
                    String msg = ok == sel.size() ? "已导出 " + ok + " 个文件到所选文件夹"
                            : "已导出 " + ok + "/" + sel.size() + " 个文件（其余失败）";
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    exitPlSelectMode();
                } else if (ok == 0) {
                    // 全失败带上首个真实原因，不再泛泛"未写入任何文件"（无法定位）
                    Toast.makeText(this, "导出失败："
                            + (failReason != null ? failReason : "未写入任何文件"),
                            Toast.LENGTH_LONG).show();
                }
            }
            pendingTreeExport = null;
            pendingTreeExportFmt = null;
            return;
        }
        // 批量匹配标签：从「所有文件访问」设置页回来——已授权则直接开跑，
        // 未授权则重走一遍提示（选中态仍在，用户可再决定）
        if (requestCode == REQ_BATCH_ALL_FILES) {
            if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
                batchMatchSelectedTags();
            } else {
                Toast.makeText(this, "未获得所有文件访问权限，无法批量写入标签",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
    }

    /** 歌单封面提取线程（低优先级，行级任务短小） */
    private final java.util.concurrent.ExecutorService coverExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 歌单列表适配器 */
    private class PlaylistListAdapter extends RecyclerView.Adapter<PlaylistVH> {

        @Override
        public PlaylistVH onCreateViewHolder(ViewGroup parent, int viewType) {
            return new PlaylistVH(LayoutInflater.from(MainActivity.this)
                    .inflate(R.layout.item_playlist, parent, false));
        }

        @Override
        public void onBindViewHolder(final PlaylistVH h, int position) {
            final PlaylistStore.Playlist p = playlists.get(position);
            final boolean isFav = PlaylistStore.isFavorite(p);
            // 兜底色块+首字（封面未加载/无匹配时保持这个状态）
            // 默认歌单：置空首字，头像换官方「我喜欢的音乐」封面风格（粉白渐变+红心）
            h.avatar.setText(isFav ? "" : (p.name.isEmpty() ? "♪" : p.name.substring(0, 1)));
            android.graphics.drawable.GradientDrawable bg;
            if (isFav) {
                // 粉白→浅粉红对角渐变（官方封面基调）：fav 背景回归纯渐变，
                // 红心居中直叠（信封样式已撤）
                bg = new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        new int[]{0xFFF8DEDE, 0xFFF1B0B4});
            } else {
                bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(p.color);
            }
            bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(8));
            h.avatar.setBackground(bg);
            h.avatar.setVisibility(View.VISIBLE);
            h.cover.setImageResource(R.drawable.wyy_cover_blank);
            // 自定义封面优先（详情页相册选图，base64 解码，量小直接同步解）；
            // 解码失败回退首曲封面/色块
            if (!isFav && p.cover != null) {
                try {
                    byte[] cv = android.util.Base64.decode(p.cover, android.util.Base64.NO_WRAP);
                    Bitmap cb = android.graphics.BitmapFactory.decodeByteArray(cv, 0, cv.length);
                    if (cb != null) {
                        h.avatar.setVisibility(View.GONE);
                        h.cover.setImageBitmap(cb);
                    }
                } catch (Throwable ignored) {
                }
            }
            // 默认歌单：官方红心（ic_wyy_fav_music）染品牌红，盖粉白渐变底最上层；
            // 其余歌单 icon 层复位隐藏（RecyclerView 复用保护）
            if (isFav) {
                h.icon.setImageResource(R.drawable.ic_wyy_fav_music);
                // 淡红（官方封面红心观感；品牌红已统一亮红，同值直染）
                h.icon.setColorFilter(0xFFEC4141, android.graphics.PorterDuff.Mode.SRC_IN);
                h.icon.setVisibility(View.VISIBLE);
                // 方案A：右下角小白心角标（与主心同源矢量，白色）
                h.iconBadge.setVisibility(View.VISIBLE);
            } else {
                h.icon.setVisibility(View.GONE);
                h.iconBadge.setVisibility(View.GONE);
            }
            // 首曲封面 = 默认封面（本地能匹配到的第一首；异步提取，tag 防重用错位）。
            // 默认歌单不走首曲封面：头像固定粉白渐变+官方红心；自定义封面已设则跳过。
            // 匹配链路与详情页同口径：stableKey → 歌名+歌手 → 反向（导入歌单
            // stableKey 为空/跨设备失效时也对得上；旧版只按 stableKey，导入的
            // 歌单在列表页永远色块而详情页有封面，两页不一致的根源）；
            // 会话缓存命中直接上屏，否者后台提取一次入缓存
            final String tag = p.id + ":" + p.entries.size();
            h.cover.setTag(tag);
            if (!isFav && p.cover == null && !p.entries.isEmpty() && musicService != null) {
                Bitmap cachedCover = plCoverCache.get(tag);
                if (cachedCover != null) {
                    h.cover.setImageBitmap(cachedCover);
                    h.avatar.setVisibility(View.GONE);
                } else {
                    for (final PlaylistStore.Entry e : p.entries) {
                        LocalMusicBean bean = musicService.findBeanByStableKey(e.stableKey);
                        if (bean == null) {
                            bean = musicService.findBeanByMeta(e.song, e.singer,
                                    e.album, e.duration);
                            if (bean == null && !e.singer.isEmpty()) {
                                bean = musicService.findBeanByMeta(e.singer, e.song,
                                        e.album, e.duration);
                            }
                        }
                        if (bean != null && bean.getPath() != null) {
                            final LocalMusicBean loadBean = bean;
                            coverExecutor.execute(new Runnable() {
                                @Override
                                public void run() {
                                    final Bitmap result =
                                            CoverLoader.load(MainActivity.this, loadBean, 192);
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (result != null) {
                                                plCoverCache.put(tag, result);
                                            }
                                            if (result != null && h.cover != null
                                                    && tag.equals(h.cover.getTag())) {
                                                h.cover.setImageBitmap(result);
                                                h.avatar.setVisibility(View.GONE);
                                            }
                                        }
                                    });
                                }
                            });
                            break; // 只取第一首匹配到的
                        }
                    }
                }
            }
            h.name.setText(p.name);
            java.text.SimpleDateFormat f =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA);
            h.sub.setText(p.entries.size() + " 首 · " + f.format(new java.util.Date(p.createdAt)));
            // 交互区分两态：多选=点行切换勾选圈（三点/心动隐藏）；常态=进详情+长按进多选
            if (plSelectMode) {
                boolean sel = plSelectedIds.contains(p.id);
                h.check.setVisibility(View.VISIBLE);
                android.graphics.drawable.GradientDrawable cbBg =
                        new android.graphics.drawable.GradientDrawable();
                cbBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                if (sel) {
                    cbBg.setColor(getColor(R.color.neteas_red));
                    h.check.setImageResource(R.drawable.ic_check_white);
                } else {
                    cbBg.setColor(0x00000000);
                    cbBg.setStroke(Math.max(1, (int) (1.2f * getResources()
                            .getDisplayMetrics().density)), getColor(R.color.grey_light));
                    h.check.setImageResource(android.R.color.transparent);
                }
                h.check.setBackground(cbBg);
                h.more.setVisibility(View.GONE);
                h.heartbeat.setVisibility(View.GONE);
                // 拖动把手：收藏歌单不给（恒置顶不可拖）；只从把手起拖，
                // 点行仍然是"勾选"，两者靠把手/整行分区不冲突
                if (isFav) {
                    h.drag.setVisibility(View.GONE);
                    h.drag.setOnTouchListener(null);
                } else {
                    h.drag.setVisibility(View.VISIBLE);
                    h.drag.setOnTouchListener(new View.OnTouchListener() {
                        @Override
                        public boolean onTouch(View v, android.view.MotionEvent e) {
                            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                                    && plTouchHelper != null) {
                                plTouchHelper.startDrag(h);
                            }
                            return false;
                        }
                    });
                }
                h.itemView.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (plSelectedIds.contains(p.id)) {
                            plSelectedIds.remove(p.id);
                        } else {
                            plSelectedIds.add(p.id);
                        }
                        if (playlistAdapter != null) {
                            playlistAdapter.notifyDataSetChanged();
                        }
                        updatePlSelectCount();
                    }
                });
                h.itemView.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        return true; // 多选态长按无操作
                    }
                });
            } else {
                h.check.setVisibility(View.GONE);
                // 复用修复：多选态把把手显示过，回常态必须显式隐藏并摘掉监听
                h.drag.setVisibility(View.GONE);
                h.drag.setOnTouchListener(null);
                h.itemView.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openPlaylistDetail(p.id);
                    }
                });
                // 长按进入歌单多选（批量导出）
                h.itemView.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        enterPlSelectMode(p.id);
                        return true;
                    }
                });
                h.more.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showPlaylistItemMenu(h.more, p);
                    }
                });
                // 复用修复：多选态曾把三点 GONE，屏幕内复用 holder 重绑时
                // 必须显式恢复（仅绑监听不恢复显隐，退出多选后三点不回来）
                h.more.setVisibility(View.VISIBLE);
                // 心动（仅默认歌单）：随机播放喜欢的音乐；图标态随心动模式
                // （激活=红 EC4141，未激活=灰 B4B4B4，尺寸 28dp）
                h.heartbeat.setVisibility(isFav ? View.VISIBLE : View.GONE);
                if (isFav) {
                    updateHeartbeatIcon(h.heartbeat);
                    h.heartbeat.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            shufflePlayFavorite(p);
                        }
                    });
                } else {
                    h.heartbeat.setOnClickListener(null);
                }
            }
        }

        @Override
        public int getItemCount() {
            return playlists == null ? 0 : playlists.size();
        }
    }

    private static class PlaylistVH extends RecyclerView.ViewHolder {
        TextView avatar, name, sub;
        ImageView more;
        ImageView icon; // 默认歌单主红心层（item_playlist_icon，favorite 时显示）
        ImageView iconBadge; // 方案A：右下角小白心角标（item_playlist_icon_badge）
        ImageView heartbeat; // 心动按钮（仅 favorite：随机播放喜欢的音乐）
        ImageView check; // 多选勾选圈（item_playlist_check，盖封面右上角）
        ImageView drag;  // 拖动排序把手（item_playlist_drag，仅多选/排序态显示）
        com.google.android.material.imageview.ShapeableImageView cover;

        PlaylistVH(View v) {
            super(v);
            avatar = v.findViewById(R.id.item_playlist_avatar);
            name = v.findViewById(R.id.item_playlist_name);
            sub = v.findViewById(R.id.item_playlist_sub);
            more = v.findViewById(R.id.item_playlist_more);
            cover = v.findViewById(R.id.item_playlist_cover);
            icon = v.findViewById(R.id.item_playlist_icon);
            iconBadge = v.findViewById(R.id.item_playlist_icon_badge);
            heartbeat = v.findViewById(R.id.item_playlist_heartbeat);
            check = v.findViewById(R.id.item_playlist_check);
            drag = v.findViewById(R.id.item_playlist_drag);
        }
    }

    /** 打开歌单详情（独立页，与组内页同款带返回键） */
    private void openPlaylistDetail(String playlistId) {
        startActivity(new Intent(this, PlaylistDetailActivity.class)
                .putExtra(PlaylistDetailActivity.EXTRA_ID, playlistId));
    }

    // ==================== 歌单多选（长按进入，批量导出） ====================

    /** 进入多选：标题栏切多选态，勾选长按行（选中集存歌单 id，重读列表不错位） */
    private void enterPlSelectMode(String firstId) {
        if (plSelectMode) {
            return;
        }
        plSelectMode = true;
        plSelectedIds.clear();
        plSelectedIds.add(firstId);
        findViewById(R.id.pl_title_normal).setVisibility(View.GONE);
        findViewById(R.id.pl_title_select).setVisibility(View.VISIBLE);
        if (playlistAdapter != null) {
            playlistAdapter.notifyDataSetChanged();
        }
        updatePlSelectCount();
        // 首次进入给一句用法提示：这个态身兼两职（勾选批量导出 / 拖把手手动排序）
        android.content.SharedPreferences sp =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        if (!sp.getBoolean(KEY_PL_DRAG_HINT, false)) {
            sp.edit().putBoolean(KEY_PL_DRAG_HINT, true).apply();
            Toast.makeText(this, "拖动右侧把手可手动排序；勾选可批量导出",
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** 退出多选（恢复常态标题栏；返回键/取消/切主页/导出完成都走这） */
    private void exitPlSelectMode() {
        if (!plSelectMode) {
            return;
        }
        plSelectMode = false;
        plSelectedIds.clear();
        findViewById(R.id.pl_title_select).setVisibility(View.GONE);
        findViewById(R.id.pl_title_normal).setVisibility(View.VISIBLE);
        if (playlistAdapter != null) {
            playlistAdapter.notifyDataSetChanged();
        }
    }

    /** 多选计数与全选勾选框态（已全选=红底白勾） */
    private void updatePlSelectCount() {
        if (plSelectCountTv != null) {
            int total = playlists == null ? 0 : playlists.size();
            plSelectCountTv.setText("已选 " + plSelectedIds.size() + " 个");
            if (plSelectAllIv != null) {
                paintSelectAllBox(plSelectAllIv,
                        total > 0 && plSelectedIds.size() >= total);
            }
        }
    }

    /** 批量删除选中歌单：确认弹窗（与单个删除同款样式与文案风格）；
     *  默认歌单（我喜欢的音乐）不可删，自动跳过——与三点菜单规则一致
     *  （默认歌单只有导出没有删除项）；全部选中都不可删时提示 */
    private void confirmBatchDeletePlaylists() {
        if (!plSelectMode || playlists == null) {
            return;
        }
        List<PlaylistStore.Playlist> sel = new java.util.ArrayList<>();
        for (PlaylistStore.Playlist p : playlists) {
            if (plSelectedIds.contains(p.id) && !PlaylistStore.isFavorite(p)) {
                sel.add(p);
            }
        }
        if (sel.isEmpty()) {
            Toast.makeText(this, "没有可删除的歌单", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<PlaylistStore.Playlist> toDelete = sel;
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("删除歌单")
                .setMessage("确定删除选中的 " + toDelete.size() + " 个歌单？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        // 先统计跳过的默认歌单（此刻选中集尚在，退出多选就清零了）
                        int skipped = 0;
                        for (PlaylistStore.Playlist p : playlists) {
                            if (plSelectedIds.contains(p.id)
                                    && PlaylistStore.isFavorite(p)) {
                                skipped++;
                            }
                        }
                        for (PlaylistStore.Playlist p : toDelete) {
                            PlaylistStore.delete(MainActivity.this, p.id);
                        }
                        // 删除后清空选中（被删歌单 id 不再有效）再退出多选
                        exitPlSelectMode();
                        reloadPlaylists();
                        // 全选时少删的数量来自默认歌单，回执说明免疑惑
                        String msg = "已删除 " + toDelete.size() + " 个歌单";
                        if (skipped > 0) {
                            msg += "，我喜欢的音乐不删除";
                        }
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 批量导出：两种方式二选——合集单文件（JSON 整包，可整包导回）/
     *  每个歌单一个文件（先选格式，再选目标文件夹逐个写入，分发/入他 App） */
    private void exportSelectedPlaylists() {
        if (!plSelectMode || playlists == null) {
            return;
        }
        if (plSelectedIds.isEmpty()) {
            Toast.makeText(this, "还没有选中歌单", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<PlaylistStore.Playlist> sel = new java.util.ArrayList<>();
        for (PlaylistStore.Playlist p : playlists) {
            if (plSelectedIds.contains(p.id)) {
                sel.add(p);
            }
        }
        if (sel.isEmpty()) {
            Toast.makeText(this, "还没有选中歌单", Toast.LENGTH_SHORT).show();
            return;
        }
        // 方式选择：改版为图标+主文案行（去括号说明、加粗更醒目；
        // 图标=官方素材：合集=歌单图标、独立文件=文件夹图标）
        java.util.List<java.util.Map<String, Object>> items = new java.util.ArrayList<>();
        java.util.Map<String, Object> rowOne = new java.util.HashMap<>();
        rowOne.put("icon", R.drawable.ic_playlist_tab);
        rowOne.put("text", "合集单文件");
        items.add(rowOne);
        java.util.Map<String, Object> rowEach = new java.util.HashMap<>();
        rowEach.put("icon", R.drawable.ic_folder);
        rowEach.put("text", "每个歌单一个文件");
        items.add(rowEach);
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("导出 " + sel.size() + " 个歌单")
                .setAdapter(new android.widget.SimpleAdapter(this, items,
                                R.layout.dialog_item_menu,
                                new String[]{"icon", "text"},
                                new int[]{R.id.dialog_item_icon, R.id.dialog_item_text}),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    exportBatchAsOne(sel);
                                } else {
                                    chooseFormatThenExportEach(sel);
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 方式一：合集单文件——全部选中歌单打包为一个 JSON（自家批量格式），
     *  SAF 另存（文件名可改）；写入成功后退出多选（onActivityResult 处理） */
    private void exportBatchAsOne(List<PlaylistStore.Playlist> sel) {
        String body = PlaylistStore.exportJsonBatch(sel);
        if (body == null) {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("application/json");
        it.putExtra(Intent.EXTRA_TITLE, "歌单合集.json");
        pendingExportText = body;
        pendingExportBatch = true;
        startActivityForResult(it, REQ_EXPORT_PLAYLIST);
    }

    /** 方式二：每个歌单一个文件——先选格式（同单歌单导出的五种），
     *  再 SAF 选目标文件夹（选一次，逐个建文件写入，不连弹另存框） */
    private void chooseFormatThenExportEach(final List<PlaylistStore.Playlist> sel) {
        final String[] fmts = {PlaylistStore.FMT_JSON, PlaylistStore.FMT_M3U8,
                PlaylistStore.FMT_M3U, PlaylistStore.FMT_TXT, PlaylistStore.FMT_CSV};
        final String[] labels = {"JSON", "M3U8", "M3U", "TXT", "CSV"};
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("每个歌单一个文件，选择格式")
                .setAdapter(new android.widget.ArrayAdapter<>(
                                this, R.layout.dialog_item_bold,
                                R.id.dialog_item_text, labels),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                pendingTreeExport = sel;
                                pendingTreeExportFmt = fmts[which];
                                Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                                startActivityForResult(it, REQ_EXPORT_PLAYLIST_TREE);
                            }
                        })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 导出格式 → MIME（单歌单另存/目录批量写共用） */
    private static String fmtToMime(String fmt) {
        return PlaylistStore.FMT_JSON.equals(fmt) ? "application/json"
                : PlaylistStore.FMT_CSV.equals(fmt) ? "text/csv"
                : PlaylistStore.FMT_TXT.equals(fmt) ? "text/plain"
                : "audio/x-mpegurl"; // m3u/m3u8
    }

    /** 歌单行三点菜单：重命名 / 导出 / 删除（默认歌单不可改不可删，只留导出）。
     *  图标：导出=官方分享箭头（ic_wyy_share）、删除=官方删除（ic_wyy_delete）、
     *  重命名=MDI 官方歌单编辑（ic_mdi_playlist_edit，开源 Apache 2.0）；
     *  tint 规则与曲库三点菜单同款（日夜自适应） */
    private void showPlaylistItemMenu(View anchor, final PlaylistStore.Playlist p) {
        androidx.appcompat.widget.PopupMenu pm =
                new androidx.appcompat.widget.PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 1, "导出");
        if (!PlaylistStore.isFavorite(p)) {
            pm.getMenu().add(0, 0, 0, "重命名");
            pm.getMenu().add(0, 2, 2, "删除");
        }
        pm.getMenu().findItem(1).setIcon(R.drawable.ic_wyy_share);
        if (pm.getMenu().findItem(2) != null) {
            pm.getMenu().findItem(2).setIcon(R.drawable.ic_wyy_delete);
        }
        // 重命名：MDI 官方 playlist-edit（歌单线+铅笔，替换井号占位）
        if (pm.getMenu().findItem(0) != null) {
            pm.getMenu().findItem(0).setIcon(R.drawable.ic_mdi_playlist_edit);
        }
        setMenuIconsVisible(pm.getMenu());
        pm.setOnMenuItemClickListener(new androidx.appcompat.widget.PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (item.getItemId() == 0) {
                    showRenamePlaylistDialog(p);
                } else if (item.getItemId() == 1) {
                    exportPlaylist(p);
                } else if (item.getItemId() == 2) {
                    confirmDeletePlaylist(p);
                }
                return true;
            }
        });
        pm.show();
    }

    private void showRenamePlaylistDialog(final PlaylistStore.Playlist p) {
        final EditText et = new EditText(this);
        et.setText(p.name);
        et.setSelection(et.getText().length());
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("重命名歌单")
                .setView(wrapEdit(et))
                .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String n = et.getText().toString().trim();
                        if (!n.isEmpty()) {
                            p.name = n;
                            PlaylistStore.update(MainActivity.this, p);
                            reloadPlaylists();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 导出：先选格式（去括号说明、加粗更醒目；格式含义见导出文件本身） */
    private void exportPlaylist(final PlaylistStore.Playlist p) {
        final String[] fmts = {PlaylistStore.FMT_JSON, PlaylistStore.FMT_M3U8,
                PlaylistStore.FMT_M3U, PlaylistStore.FMT_TXT, PlaylistStore.FMT_CSV};
        final String[] labels = {"JSON", "M3U8", "M3U", "TXT", "CSV"};
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("导出「" + p.name + "」为")
                .setAdapter(new android.widget.ArrayAdapter<>(
                                this, R.layout.dialog_item_bold,
                                R.id.dialog_item_text, labels),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                exportAs(p, fmts[which]);
                            }
                        })
                .setNegativeButton("取消", null)
                .show());
    }

    /** 按选定格式走 SAF 另存（mime/扩展名随格式，文件名用歌单名规范化） */
    private void exportAs(PlaylistStore.Playlist p, String fmt) {
        String body = PlaylistStore.exportText(this, p.id, fmt);
        if (body == null) {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType(fmtToMime(fmt));
        it.putExtra(Intent.EXTRA_TITLE,
                (p.name == null || p.name.isEmpty() ? "playlist"
                        : p.name.replaceAll("[\\\\/:*?\"<>|]", "_")) + "." + fmt);
        pendingExportText = body;
        pendingExportBatch = false;
        startActivityForResult(it, REQ_EXPORT_PLAYLIST);
    }

    private void confirmDeletePlaylist(final PlaylistStore.Playlist p) {
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("删除歌单")
                .setMessage("确定删除「" + p.name + "」？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        PlaylistStore.delete(MainActivity.this, p.id);
                        reloadPlaylists();
                    }
                })
                .setNegativeButton("取消", null)
                .show());
    }
}
