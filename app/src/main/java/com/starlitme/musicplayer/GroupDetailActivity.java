package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.IBinder;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.palette.graphics.Palette;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.imageview.ShapeableImageView;

import java.util.ArrayList;
import java.util.List;

/**
 * 组内歌曲页（新开 Activity，像播放页一样独立页面）：
 * 从主页分组页点组名进入，展示该组（歌手/专辑/文件夹）的歌曲。
 * 复用 LocalMusicAdapter：三点菜单、排序（组内独立实例，不回写主页）、搜索不适用。
 * 返回按钮与播放页同款（ic_player_back）。
 */
public class GroupDetailActivity extends AppCompatActivity
        implements View.OnClickListener, MusicService.OnStateChangedListener {

    public static final String EXTRA_TAB = "tab";          // 1歌手 2专辑 3文件夹
    public static final String EXTRA_TITLE = "title";      // 组名
    public static final String EXTRA_INDEXES = "indexes";  // musicList 真实索引集（int[]）

    private MusicService musicService;
    private boolean bound = false;
    private LocalMusicAdapter adapter;
    private RecyclerView rv;
    private TextView playAllText, sortBtn, titleTv, countTv;
    /** 组索引快照（进页时 musicList 真实索引集） */
    private List<Integer> groupIndexes;
    /** 取色渐变背景根容器 + 标题栏渐显控件（歌单详情页同款）。
     *  headerTintView=顶部 189dp 取色渐变覆盖层（标题栏+头部区），
     *  root 本身是纯卡片色 */
    private View rootLayout, titleBar, titleDivider, headerTintView;
    /** 液态玻璃真效果覆盖层（API33+：抓内容层背景→模糊→折射→描边） */
    private GlassOverlayView glassOverlay;
    /** 组头部 adapter（ConcatAdapter 首段：大封面+组名+计数） */
    private GroupHeaderAdapter headerAdapter;
    /** 播放全部行 adapter（ConcatAdapter 第二段：挪进歌曲列表卡片首行） */
    private PlayAllAdapter playAllAdapter;
    /** 组首曲封面缓存（加载后每次 bind 同步上屏，防重置闪烁） */
    private Bitmap groupCover;
    private boolean coverLoading;
    /** 组类型：1歌手 2专辑 3文件夹（取色兑底色用） */
    private int groupTab;
    private String groupTitle;
    /** 取色主题顶部色缓存（多选态标题栏无缝配色用） */
    private int themeTopColor;
    // ===== 吸顶播放全部行（滑上去钉在标题栏下） =====
    private View stickyBar;
    private TextView stickyPlayAllTv, stickySortTv;
    private View stickyRow;
    // ===== 迷你播放栏 =====
    private View miniBar;
    private android.widget.ImageView playIv, qualityIv;
    private android.widget.TextView songTv, singerTv, qualityTv;
    private com.google.android.material.imageview.ShapeableImageView miniCoverIv;
    private View miniVinyl;
    private ObjectAnimator miniSpin;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            musicService.addUiListener(GroupDetailActivity.this);
            bound = true;
            refreshUi();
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
        // 返回键：多选态优先退出（OnBackPressedCallback；targetSdk 33+ 预测性
        // 返回下废弃的 onBackPressed 不再回调）
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (adapter != null && adapter.isSelectMode()) {
                    exitSelectMode();
                    return;
                }
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
                setEnabled(true);
            }
        });
        setContentView(R.layout.activity_group_detail);

        final int tab = getIntent().getIntExtra(EXTRA_TAB, 1);
        final String title = getIntent().getStringExtra(EXTRA_TITLE);
        final int[] indexes = getIntent().getIntArrayExtra(EXTRA_INDEXES);

        groupTab = tab;
        groupTitle = title;
        titleTv = findViewById(R.id.group_detail_title);
        countTv = findViewById(R.id.group_detail_count);
        rv = findViewById(R.id.group_detail_rv);
        rootLayout = findViewById(R.id.group_detail_root);
        headerTintView = findViewById(R.id.group_header_tint);
        titleBar = findViewById(R.id.group_title_bar);
        titleDivider = findViewById(R.id.group_title_divider);
        findViewById(R.id.group_detail_back).setOnClickListener(this);
        // 多选态工具条
        findViewById(R.id.group_select_all).setOnClickListener(this);
        findViewById(R.id.group_select_add).setOnClickListener(this);
        findViewById(R.id.group_select_cancel).setOnClickListener(this);

        titleTv.setText(title);
        // 沉浸头：初始列表在顶，标题栏与文字/计数透明（滚动后逐步现出）
        titleTv.setAlpha(0f);
        countTv.setAlpha(0f);
        // 标题行小字：N 首（tab 前缀）
        String tabName = tab == 2 ? "专辑" : tab == 3 ? "文件夹" : "歌手";
        countTv.setText(tabName + " · " + (indexes == null ? 0 : indexes.length) + " 首");

        // 组索引快照（进页时对 musicList 的真实索引），refreshUi 校验后交给 adapter
        groupIndexes = new ArrayList<>();
        if (indexes != null) {
            for (int i : indexes) {
                groupIndexes.add(i);
            }
        }
        adapter = new LocalMusicAdapter(this, new ArrayList<LocalMusicBean>());
        adapter.setOnItemClickListener(new LocalMusicAdapter.OnItemClickListener() {
            @Override
            public void OnItemClick(View view, int position) {
                if (adapter.isSelectMode()) {
                    // 多选态：adapter 已切选中，同步计数（不播放）
                    updateSelectCount();
                    return;
                }
                if (musicService != null) {
                    // 回调 position = musicList 全库索引（adapter 统一传 realPosition），
                    // 直接按全库取 bean；队列为本组展示序（getVisibleList）。
                    List<LocalMusicBean> visible = getVisibleList();
                    if (position < 0 || position >= musicService.getMusicList().size()) {
                        return;
                    }
                    LocalMusicBean bean = musicService.getMusicList().get(position);
                    if (!visible.contains(bean)) {
                        return; // 防御：过滤态下点击的曲目不在当前展示序中
                    }
                    musicService.playAtFromList(visible, bean);
                }
            }
        });
        // 长按进入多选（组内批量加入歌单）
        adapter.setOnItemLongClickListener(new LocalMusicAdapter.OnItemLongClickListener() {
            @Override
            public void onItemLongClick(View view, int position) {
                enterSelectMode(position);
            }
        });
        adapter.setOnItemMoreClickListener(new LocalMusicAdapter.OnItemMoreClickListener() {
            @Override
            public void onItemMoreClick(View anchor, int position) {
                showItemMoreMenu(anchor, position);
            }
        });
        rv.setAdapter(new ConcatAdapter(headerAdapter = new GroupHeaderAdapter(),
                playAllAdapter = new PlayAllAdapter(), adapter));
        // 歌曲行卡片装饰（本页专用：拼圆角卡片+8dp 边距；主页曲库实例不受影响）
        adapter.setCardDecor(true);
        rv.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false));
        // 标题栏渐显：header 随列表上滚时标题栏逐步现出实底+组名（歌单详情页同款）
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                updateTitleBarFade();
                updateStickyBar();
            }
        });

        // 吸顶播放全部行：覆盖层控件，点击行为与卡片内同款
        stickyBar = findViewById(R.id.group_sticky_bar);
        stickyPlayAllTv = findViewById(R.id.gsa_text);
        stickySortTv = findViewById(R.id.gsa_sort);
        stickyRow = findViewById(R.id.gsa_row);
        stickyRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                playAllFromHeader();
            }
        });
        stickySortTv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSortMenu(v);
            }
        });

        // 排序按钮文案与持久化偏好一致（组内排序可独立调整，退出不回写主页）
        applySortFromPref();
        // 初始背景：无封面退组类型兑底色；bind 时取色渐变替换
        applyCoverTheme(null);
        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        initMiniBar();
        initGlassOverlay();
    }

    /** 液态玻璃覆盖层：绑定组内内容层与迷你栏胶囊 */
    private void initGlassOverlay() {
        glassOverlay = findViewById(R.id.group_detail_glass_overlay);
        if (glassOverlay == null) {
            return;
        }
        glassOverlay.bind(findViewById(R.id.group_detail_content), findViewById(R.id.mini_bar));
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

    /** 迷你播放栏（与主页同款共享布局）：绑定按钮/手势/跑马灯/旋转 */
    private void initMiniBar() {
        miniBar = findViewById(R.id.group_detail_mini_bar);
        View bar = miniBar != null ? miniBar : findViewById(R.id.mini_bar);
        // 组内页无底部导航：悬浮胶囊贴底 16dp 即可（默认 72 是为避开底部导航设计）
        if (miniBar != null && miniBar instanceof android.widget.FrameLayout) {
            miniBar.setPaddingRelative(
                    miniBar.getPaddingStart(), miniBar.getPaddingTop(),
                    miniBar.getPaddingEnd(), (int) (16 * getResources().getDisplayMetrics().density));
        }
        playIv = bar.findViewById(R.id.mini_bar_play);
        qualityIv = bar.findViewById(R.id.mini_bar_quality_icon);
        qualityTv = bar.findViewById(R.id.mini_bar_quality_text);
        songTv = bar.findViewById(R.id.mini_bar_song);
        singerTv = bar.findViewById(R.id.mini_bar_singer);
        miniCoverIv = bar.findViewById(R.id.mini_bar_cover);
        miniVinyl = bar.findViewById(R.id.mini_bar_vinyl);
        // 旋转中的黑胶加硬件层缓存：否则每帧重绘整块半透明胶囊+其下的列表
        MiniBarUtil.cacheForRotation(miniVinyl);
        songTv.setSelected(true);
        singerTv.setSelected(true);
        miniSpin = ObjectAnimator.ofFloat(miniVinyl, View.ROTATION, 0f, 360f);
        miniSpin.setDuration(10000);
        miniSpin.setInterpolator(new LinearInterpolator());
        miniSpin.setRepeatCount(ValueAnimator.INFINITE);
        miniSpin.setRepeatMode(ValueAnimator.RESTART);
        playIv.setOnClickListener(this);
        bar.findViewById(R.id.mini_bar_next).setOnClickListener(this);
        bar.findViewById(R.id.mini_bar_playlist).setOnClickListener(this);
        // 点击迷你栏进播放页；左右滑切歌（与主页同款手势参数）
        bar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(GroupDetailActivity.this, NowPlayingActivity.class));
            }
        });
        bar.setOnTouchListener(new MiniBarSwipeListener(new MiniBarSwipeListener.Callback() {
            @Override
            public void onSwipeNext() {
                if (musicService != null) {
                    musicService.next();
                }
            }

            @Override
            public void onSwipePrevious() {
                if (musicService != null) {
                    musicService.previous();
                }
            }
        }, getResources().getDisplayMetrics().density));
    }

    /** 当前展示顺序的曲目列表（经排序/过滤后的组内序列），供整队重建用 */
    private List<LocalMusicBean> getVisibleList() {
        List<LocalMusicBean> out = new ArrayList<>();
        if (adapter == null || musicService == null) {
            return out;
        }
        List<LocalMusicBean> src = musicService.getMusicList();
        for (int i = 0; i < adapter.getItemCount(); i++) {
            int real = adapter.getRealPosition(i);
            if (real >= 0 && real < src.size()) {
                out.add(src.get(real));
            }
        }
        return out;
    }

    /** 回读全局排序偏好作为组内初始排序（与主页一致的体验） */
    private void applySortFromPref() {
        android.content.SharedPreferences sp =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        int field = sp.getInt("sort_field", LocalMusicAdapter.SORT_NONE);
        boolean asc = sp.getBoolean("sort_asc", true);
        if (field < LocalMusicAdapter.SORT_NONE || field > LocalMusicAdapter.SORT_DATE) {
            field = LocalMusicAdapter.SORT_NONE;
        }
        adapter.setSort(field, asc);
        updateSortLabel();
    }

    private void refreshUi() {
        if (musicService == null) {
            return;
        }
        List<LocalMusicBean> list = musicService.getMusicList();
        // 索引快照校验：任一索引越界说明服务列表已重建（重扫过），快照失效 → 退页
        for (Integer i : groupIndexes) {
            if (i == null || i < 0 || i >= list.size()) {
                Toast.makeText(this, "列表已更新，请重新进入", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
        }
        // 数据源换成服务真列表（同一对象；后续服务重扫走 onListLoaded 退页）
        adapter.setDatas(list);
        adapter.setGroup(groupIndexes);
        adapter.setCurrentPlaying(musicService.getCurrentPlayPosition());
        if (musicService.isPlaying()) {
            adapter.setPlaying(true);
        }
        updatePlayAllText();
        // 头部同步（计数随排序过滤变化）
        if (headerAdapter != null) {
            headerAdapter.notifyDataSetChanged();
        }
        // 迷你栏同步（进页时当前曲目/播放态/封面）
        updateMiniBarTrack();
        onPlaybackChanged(musicService.isPlaying());
        applyMiniCover(musicService.getCurrentCover());
    }

    private void applyMiniCover(Bitmap cover) {
        if (miniCoverIv == null) {
            return;
        }
        if (cover != null) {
            miniCoverIv.setImageBitmap(cover);
        } else {
            // 迷你栏无封面回退：专用小图素材（播放页大封面用 wyy_cover_blank）
            miniCoverIv.setImageResource(R.drawable.wyy_cover_blank_small);
        }
        // 黑胶有硬件层缓存：封面变了要让缓存层重录，否则旋转的仍是旧图
        MiniBarUtil.refreshLayer(miniVinyl);
    }

    private void updatePlayAllText() {
        if (playAllAdapter != null) {
            playAllAdapter.notifyDataSetChanged();
        }
    }

    // ==================== 沉浸头部（歌单详情页同款） ====================

    /** 播放全部行 ViewHolder（卡片首行：红渐变圆键+文案+排序，文字随日夜双态） */
    private static class PlayAllVH extends RecyclerView.ViewHolder {
        final TextView playAllTv, sortTv;
        final View row;

        PlayAllVH(View v) {
            super(v);
            playAllTv = v.findViewById(R.id.gpa_text);
            sortTv = v.findViewById(R.id.gpa_sort);
            row = v.findViewById(R.id.gpa_row);
        }
    }

    /** 播放全部行 adapter（ConcatAdapter 第二段）：从 header 挪进歌曲列表卡片
     *  首行——播放全部属于列表卡片而非标题区（网易云同款） */
    private class PlayAllAdapter extends RecyclerView.Adapter<PlayAllVH> {

        @Override
        public PlayAllVH onCreateViewHolder(ViewGroup parent, int viewType) {
            return new PlayAllVH(LayoutInflater.from(GroupDetailActivity.this)
                    .inflate(R.layout.item_group_play_all, parent, false));
        }

        @Override
        public void onBindViewHolder(final PlayAllVH h, int position) {
            // 播放全部/排序控件字段引用改指向本轮实例（滚回来复用同 VH，安全）；
            // 吸顶行文案同步（吸顶时显示的就是这份计数/排序状态）
            playAllText = h.playAllTv;
            sortBtn = h.sortTv;
            String paText = "播放全部（" + adapter.getItemCount() + " 首）";
            h.playAllTv.setText(paText);
            if (stickyPlayAllTv != null) {
                stickyPlayAllTv.setText(paText);
            }
            h.row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    playAllFromHeader();
                }
            });
            h.sortTv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showSortMenu(v);
                }
            });
            updateSortLabel();
        }

        @Override
        public int getItemCount() {
            return 1;
        }
    }

    /** 头部 ViewHolder：大封面 + 组名/计数（播放全部/排序已挪进卡片首行） */
    private static class GroupHeaderVH extends RecyclerView.ViewHolder {
        final ShapeableImageView coverIv;
        final TextView avatarTv, nameTv, countTv;

        GroupHeaderVH(View v) {
            super(v);
            coverIv = v.findViewById(R.id.gh_cover);
            avatarTv = v.findViewById(R.id.gh_avatar);
            nameTv = v.findViewById(R.id.gh_name);
            countTv = v.findViewById(R.id.gh_count);
        }
    }

    /** 头部 adapter（ConcatAdapter 首段；不动 LocalMusicAdapter 内部 position 语义） */
    private class GroupHeaderAdapter extends RecyclerView.Adapter<GroupHeaderVH> {

        @Override
        public GroupHeaderVH onCreateViewHolder(ViewGroup parent, int viewType) {
            return new GroupHeaderVH(LayoutInflater.from(GroupDetailActivity.this)
                    .inflate(R.layout.item_group_header, parent, false));
        }

        @Override
        public void onBindViewHolder(final GroupHeaderVH h, int position) {
            h.nameTv.setText(groupTitle);
            String tabName = groupTab == 2 ? "专辑" : groupTab == 3 ? "文件夹" : "歌手";
            int n = groupIndexes == null ? 0 : groupIndexes.size();
            h.countTv.setText(tabName + " · " + n + " 首");

            // 封面：组首曲（专辑组=专辑封面）；已缓存直接上屏，首次异步加载
            GradientDrawable fall = new GradientDrawable();
            fall.setShape(GradientDrawable.RECTANGLE);
            fall.setCornerRadius(dp(8));
            fall.setColor(fallbackColor());
            h.avatarTv.setText(groupTitle == null || groupTitle.isEmpty()
                    ? "♪" : groupTitle.substring(0, 1));
            h.avatarTv.setBackground(fall);
            h.avatarTv.setVisibility(View.VISIBLE);
            h.coverIv.setImageResource(R.drawable.wyy_cover_blank);
            if (groupCover != null) {
                h.avatarTv.setVisibility(View.GONE);
                h.coverIv.setImageBitmap(groupCover);
                return;
            }
            if (!coverLoading && musicService != null) {
                List<LocalMusicBean> vis = getVisibleList();
                if (!vis.isEmpty()) {
                    final LocalMusicBean bean = vis.get(0);
                    if (bean.getPath() != null) {
                        coverLoading = true;
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                final Bitmap bm = CoverLoader.load(
                                        GroupDetailActivity.this, bean, 720);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        coverLoading = false;
                                        if (bm != null) {
                                            groupCover = bm;
                                            applyCoverTheme(bm);
                                            if (headerAdapter != null) {
                                                headerAdapter.notifyItemChanged(0);
                                            }
                                        }
                                    }
                                });
                            }
                        }).start();
                    }
                }
            }
        }

        @Override
        public int getItemCount() {
            return 1;
        }
    }

    /** 组类型兑底色：无封面时背景取色的基准（歌手蓝 / 专辑绿 / 文件夹棕） */
    private int fallbackColor() {
        if (groupTab == 2) {
            return 0xFF53B37D;
        }
        if (groupTab == 3) {
            return 0xFFB8865C;
        }
        return 0xFF5C8AE6;
    }

    /** 取色渐变背景（歌单详情页同款）：组封面 Palette 主色 → 日间淡彩 / 夜间压暗 */
    private void applyCoverTheme(Bitmap src) {
        int base = fallbackColor();
        if (src == null) {
            src = groupCover;
        }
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
            // 日间淡彩基调（与歌单详情页同口径）：12% 基色浓度，避免整页偏深
            top = mixWhite(base, 0.12f);
        }
        // 背景双层：root=纯卡片色（列表再短/滚到底/底部 padding 区均与列表
        // 同色，卡片圆角在同色下隐形浑然一体）；取色渐变只在顶部 189dp 覆盖层
        // （=标题栏 57+头部 132，恰好在卡片顶边处渐变到位卡片色→无缝衔接）
        int card = getColor(R.color.group_card_bg);
        rootLayout.setBackgroundColor(card);
        if (headerTintView != null) {
            headerTintView.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, card}));
        }
        themeTopColor = top;
    }

    private static int mixWhite(int color, float keep) {
        return Color.rgb((int) (Color.red(color) * keep + 255 * (1 - keep)),
                (int) (Color.green(color) * keep + 255 * (1 - keep)),
                (int) (Color.blue(color) * keep + 255 * (1 - keep)));
    }

    private static int darken(int color, float factor) {
        return Color.rgb((int) (Color.red(color) * factor),
                (int) (Color.green(color) * factor),
                (int) (Color.blue(color) * factor));
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 吸顶播放全部行显隐：卡片内播放全部行（ConcatAdapter 全局 position 1）
     *  滚出顶部时显示吸顶钉在标题栏下；回滚到顶部时隐藏恢复原行；
     *  多选态隐藏（工具条顶替其位） */
    private void updateStickyBar() {
        if (stickyBar == null) {
            return;
        }
        boolean show;
        if (adapter != null && adapter.isSelectMode()) {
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

    /** 标题栏渐显：header 消失比例控制实底/文字透明度；多选态固定实底（歌单详情页同款） */
    private void updateTitleBarFade() {
        if (adapter != null && adapter.isSelectMode()) {
            return; // 多选态实底由 enter/exit 控制
        }
        float t = 1f;
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof LinearLayoutManager
                && ((LinearLayoutManager) lm).findFirstVisibleItemPosition() == 0) {
            View v0 = ((LinearLayoutManager) lm).findViewByPosition(0);
            if (v0 != null) {
                t = -v0.getTop() / (float) dp(150);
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

    /** 播放全部（原工具栏逻辑，头部行触发）：队列换成本组展示序整队重建 */
    private void playAllFromHeader() {
        if (adapter.getItemCount() > 0 && musicService != null) {
            List<LocalMusicBean> visible = getVisibleList();
            musicService.playAtFromList(visible, visible.get(0));
        } else {
            Toast.makeText(this, "列表为空", Toast.LENGTH_SHORT).show();
        }
    }

    /** 排序按钮文案（与主页同规则但独立实例）；卡片内与吸顶行两处同步 */
    private void updateSortLabel() {
        switch (adapter.getSortField()) {
            case LocalMusicAdapter.SORT_TITLE:
                setSortText("排序：名称" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            case LocalMusicAdapter.SORT_ARTIST:
                setSortText("排序：歌手" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            case LocalMusicAdapter.SORT_DATE:
                setSortText("排序：时间" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            default:
                setSortText("排序：默认");
        }
    }

    /** 排序文案同时写入卡片内与吸顶行两处 */
    private void setSortText(String text) {
        if (sortBtn != null) {
            sortBtn.setText(text);
        }
        if (stickySortTv != null) {
            stickySortTv.setText(text);
        }
    }

    /** 三个排序菜单（组内独立，不写 SP——主页偏好不被动染） */
    private void showSortMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 0, 0, "默认顺序"
                + (adapter.getSortField() == LocalMusicAdapter.SORT_NONE ? "（当前）" : ""));
        pm.getMenu().add(0, 1, 1, sortLabel(LocalMusicAdapter.SORT_TITLE, "名称"));
        pm.getMenu().add(0, 2, 2, sortLabel(LocalMusicAdapter.SORT_ARTIST, "歌手"));
        pm.getMenu().add(0, 3, 3, sortLabel(LocalMusicAdapter.SORT_DATE, "时间"));
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                int field;
                boolean asc;
                switch (item.getItemId()) {
                    case 0:
                        field = LocalMusicAdapter.SORT_NONE;
                        asc = true;
                        break;
                    case 2:
                        field = LocalMusicAdapter.SORT_ARTIST;
                        asc = adapter.getSortField() != LocalMusicAdapter.SORT_ARTIST
                                || !adapter.isSortAsc();
                        break;
                    case 3:
                        field = LocalMusicAdapter.SORT_DATE;
                        asc = adapter.getSortField() != LocalMusicAdapter.SORT_DATE
                                || !adapter.isSortAsc();
                        break;
                    default:
                        field = LocalMusicAdapter.SORT_TITLE;
                        asc = adapter.getSortField() != LocalMusicAdapter.SORT_TITLE
                                || !adapter.isSortAsc();
                        break;
                }
                adapter.setSort(field, asc);
                updateSortLabel();
                return true;
            }
        });
        pm.show();
    }

    private String sortLabel(int field, String label) {
        if (adapter.getSortField() != field) {
            return label;
        }
        return label + (adapter.isSortAsc() ? " ↑（当前）" : " ↓（当前）");
    }

    /** 三点菜单（与主页同款） */
    private void showItemMoreMenu(View anchor, final int position) {
        if (musicService == null) {
            return;
        }
        final List<LocalMusicBean> list = musicService.getMusicList();
        if (position < 0 || position >= list.size()) {
            return;
        }
        final String song = list.get(position).getSong();
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 0, 0, "下一首播放");
        pm.getMenu().add(0, 1, 1, "添加至播放列表");
        // 菜单顺序与主页一致：加入歌单第三位、音乐标签第四位（开关控制）；
        // 图标与主页三点菜单同款：下一首/播放列表/收藏到歌单
        pm.getMenu().add(0, 2, 2, "加入歌单");
        final boolean tagEditOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false);
        if (tagEditOn) {
            pm.getMenu().add(0, 3, 3, "音乐标签");
        }
        pm.getMenu().findItem(0).setIcon(R.drawable.ic_wyy_next);
        pm.getMenu().findItem(1).setIcon(R.drawable.ic_wyy_playlist);
        pm.getMenu().findItem(2).setIcon(R.drawable.ic_wyy_collect_playlist);
        // 音乐标签（开关态才存在）：MDI 官方价格标签图标（与主页同款，替换井号占位）
        if (pm.getMenu().findItem(3) != null) {
            pm.getMenu().findItem(3).setIcon(R.drawable.ic_mdi_tag);
        }
        MainActivity.applyMenuIcons(pm.getMenu(), this);
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                if (musicService == null) {
                    return true;
                }
                if (item.getItemId() == 0) {
                    Toast.makeText(GroupDetailActivity.this,
                            musicService.playNextAt(position) ? "下一首播放：" + song : "这首正在播放",
                            Toast.LENGTH_SHORT).show();
                } else if (item.getItemId() == 2) {
                    // 加入歌单（与主页三点菜单同款弹窗）
                    AddToPlaylistDialog.show(GroupDetailActivity.this, list.get(position));
                } else if (item.getItemId() == 3) {
                    // 标签编辑（与主页三点菜单同款）
                    LocalMusicBean tb = list.get(position);
                    Intent it = new Intent(GroupDetailActivity.this, TagEditActivity.class);
                    it.putExtra(TagEditActivity.EXTRA_PATH, tb.getPath());
                    it.putExtra(TagEditActivity.EXTRA_URI, tb.getUri());
                    it.putExtra(TagEditActivity.EXTRA_SONG, tb.getSong());
                    it.putExtra(TagEditActivity.EXTRA_SINGER, tb.getSinger());
                    it.putExtra(TagEditActivity.EXTRA_ALBUM, tb.getAlbum());
                    startActivity(it);
                } else {
                    Toast.makeText(GroupDetailActivity.this,
                            musicService.moveToQueueEnd(position) ? "已添加至列表末尾：" + song : "已在列表末尾",
                            Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });
        pm.show();
    }

    @Override
    public void onClick(View v) {
        switch (v.getId()) {
            case R.id.group_detail_back:
                goBack();
                break;
            case R.id.group_select_all:
                if (adapter != null && adapter.isSelectMode()) {
                    if (adapter.isAllSelected()) {
                        adapter.clearSelection();
                    } else {
                        adapter.selectAllVisible();
                    }
                    updateSelectCount();
                }
                break;
            case R.id.group_select_add:
                batchAddSelected();
                break;
            case R.id.group_select_cancel:
                exitSelectMode();
                break;
            case R.id.mini_bar_play:
                if (musicService != null) {
                    musicService.playPause();
                }
                break;
            case R.id.mini_bar_next:
                if (musicService != null) {
                    musicService.next();
                }
                break;
            case R.id.mini_bar_playlist:
                PlaylistPopup.show(this, musicService);
                break;
            default:
                break;
        }
    }

    // ==================== 组内多选（长按进入，批量加入歌单） ====================

    private View titleNormalV, titleSelectV;
    private TextView selectCountTv;

    private void enterSelectMode(int firstRealPos) {
        if (adapter == null || adapter.isSelectMode()) {
            return;
        }
        if (titleNormalV == null) {
            titleNormalV = findViewById(R.id.group_title_normal);
            titleSelectV = findViewById(R.id.group_title_select);
            selectCountTv = findViewById(R.id.group_select_count);
        }
        titleNormalV.setVisibility(View.GONE);
        titleSelectV.setVisibility(View.VISIBLE);
        // 多选态标题栏固定取色实底（与页面顶部无缝；渐显逻辑由 exit 恢复）
        if (titleBar != null) {
            titleBar.setBackgroundColor(themeTopColor != 0
                    ? themeTopColor : getColor(R.color.black));
        }
        adapter.enterSelectMode(firstRealPos);
        updateSelectCount();
        updateStickyBar();
    }

    private void exitSelectMode() {
        if (adapter == null || !adapter.isSelectMode()) {
            return;
        }
        adapter.exitSelectMode();
        titleSelectV.setVisibility(View.GONE);
        titleNormalV.setVisibility(View.VISIBLE);
        // 回到滚动位置对应的渐显态
        if (titleBar != null) {
            updateTitleBarFade();
        }
        updateStickyBar();
    }

    private void updateSelectCount() {
        if (selectCountTv != null && adapter != null) {
            selectCountTv.setText("已选 " + adapter.getSelectedSet().size() + " 首");
            // 全选勾选框画态（与列表行勾选圈同款视觉）
            paintSelectAllBox((ImageView) findViewById(R.id.group_select_all),
                    adapter.isAllSelected());
        }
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

    /** 批量加入：选中曲目（全库索引→bean）走统一弹窗；完成回调退出多选 */
    private void batchAddSelected() {
        if (adapter == null || !adapter.isSelectMode() || musicService == null) {
            return;
        }
        java.util.List<LocalMusicBean> beans = new ArrayList<>();
        List<LocalMusicBean> lib = musicService.getMusicList();
        for (Integer p : adapter.getSelectedSet()) {
            if (p != null && p >= 0 && p < lib.size()) {
                LocalMusicBean b = lib.get(p);
                if (getVisibleList().contains(b)) {
                    beans.add(b);
                }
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

    private void goBack() {
        finish();
    }

    // ===== Service 回调（列表变动/播放状态同步） =====

    @Override
    public void onTrackChanged(int position) {
        adapter.setCurrentPlaying(position);
        updateMiniBarTrack();
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        adapter.setPlaying(playing);
        if (playIv != null) {
            playIv.setImageResource(playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
        }
        if (miniSpin != null) {
            if (playing) {
                if (miniSpin.isStarted()) {
                    miniSpin.resume();
                } else {
                    miniSpin.start();
                }
            } else if (miniSpin.isStarted()) {
                miniSpin.pause();
            }
        }
    }

    @Override
    public void onListLoaded() {
        // 服务重扫会导致本页的组索引失效：直接关页回主页最安全
        Toast.makeText(this, "列表已更新，请重新进入", Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override
    public void onPlayModeChanged(int mode) {
    }

    @Override
    public void onCoverLoaded(Bitmap cover) {
        if (cover != null) {
            miniCoverIv.setImageBitmap(cover);
        } else {
            // 迷你栏无封面回退：专用小图素材（播放页大封面用 wyy_cover_blank）
            miniCoverIv.setImageResource(R.drawable.wyy_cover_blank_small);
        }
    }

    /** 迷你栏曲目信息同步（进页/切歌） */
    private void updateMiniBarTrack() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean != null && songTv != null) {
            songTv.setText(bean.getSong());
            singerTv.setText(bean.getSinger());
            String q = bean.getQuality();
            boolean hasQ = q != null && !q.isEmpty();
            qualityIv.setVisibility(hasQ && ("Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q))
                    ? View.VISIBLE : View.GONE);
            qualityTv.setVisibility(hasQ && !("Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q))
                    ? View.VISIBLE : View.GONE);
            if (qualityIv.getVisibility() == View.VISIBLE) {
                qualityIv.setImageResource("Hi-Res".equals(q) ? R.drawable.ic_wyy_hires
                        : "无损".equals(q) ? R.drawable.ic_wyy_sq : R.drawable.ic_wyy_hq);
            } else if (hasQ) {
                qualityTv.setText(q);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 液态玻璃开关（从设置页返回即时生效）
        applyLiquidGlass();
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
    protected void onDestroy() {
        if (bound) {
            if (musicService != null) {
                musicService.removeUiListener(this);
            }
            unbindService(connection);
            bound = false;
        }
        super.onDestroy();
    }
}
