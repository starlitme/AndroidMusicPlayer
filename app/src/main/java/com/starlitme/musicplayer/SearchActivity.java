package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

/**
 * 独立搜索页：歌名 / 歌手 / 专辑 / 文件夹 / 歌单 五类分组结果。
 *
 * 入口：曲库标题栏搜索图标、歌单页标题栏搜索图标（都直接开这一页）。
 * 结果查询在 SearchEngine（纯静态），本页只负责：绑定服务拿曲库、渲染结果、跳转。
 */
public class SearchActivity extends AppCompatActivity
        implements MusicService.OnStateChangedListener {

    private EditText searchEt;
    private SearchResultsAdapter adapter;
    /** 底部悬浮迷你播放栏（与主页/组内页/歌单详情页共用绑定逻辑） */
    private MiniBarController miniBar;
    /** 迷你栏胶囊距屏底 dp（本页无底部导航，与组内列表一致） */
    private static final int MINI_BAR_BOTTOM_PADDING_DP = 16;
    /** 液态玻璃真效果覆盖层（API33+）：与主页/组内页/歌单详情页同款 */
    private GlassOverlayView glassOverlay;
    /** 液态玻璃是否生效（设置开关 + API33+）；与键盘态一起决定覆盖层显隐 */
    private boolean glassOn;
    /** 键盘当前是否弹起（决定迷你栏/覆盖层显隐） */
    private boolean imeUp;

    /** 单曲结果点击要播放 → 与其他页面同款绑定服务 */
    private MusicService musicService;
    private boolean bound = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            musicService.ensureMusicLoaded(); // 幂等：服务可能刚被拉起
            // 迷你栏同步 + 订阅服务：本页原来只是"借服务播歌"，没有订阅回调，
            // 所以切歌/暂停后迷你栏不会动；接上监听后与其它三页行为一致
            musicService.addUiListener(SearchActivity.this);
            miniBar.bind(musicService);
            runSearch();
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
        setContentView(R.layout.activity_search);

        // 迷你栏：与组内页/歌单详情页同款（底距 16dp）。结果列表底 padding 已按它让位
        miniBar = new MiniBarController(this, R.id.search_mini_bar,
                MINI_BAR_BOTTOM_PADDING_DP);
        initGlassOverlay();
        setupMiniBarImeHide();

        searchEt = findViewById(R.id.search_et);
        RecyclerView rv = findViewById(R.id.search_rv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new SearchResultsAdapter(this);
        adapter.setCallbacks(new SearchResultsAdapter.Callbacks() {
            @Override
            public void onSongClick(SearchResultsAdapter.Row row) {
                if (musicService == null || row.songIndex < 0) {
                    Toast.makeText(SearchActivity.this, "曲库还没就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                musicService.play(row.songIndex);
            }

            @Override
            public void onPlaylistClick(SearchResultsAdapter.Row row) {
                if (row.playlistId == null) {
                    return;
                }
                startActivity(new Intent(SearchActivity.this, PlaylistDetailActivity.class)
                        .putExtra(PlaylistDetailActivity.EXTRA_ID, row.playlistId));
            }

            @Override
            public void onGroupClick(SearchResultsAdapter.Row row) {
                if (row.group == null) {
                    return;
                }
                int[] idx = new int[row.group.indexes.size()];
                for (int i = 0; i < row.group.indexes.size(); i++) {
                    idx[i] = row.group.indexes.get(i);
                }
                startActivity(new Intent(SearchActivity.this, GroupDetailActivity.class)
                        .putExtra(GroupDetailActivity.EXTRA_TAB, row.groupTab)
                        .putExtra(GroupDetailActivity.EXTRA_TITLE, row.group.title)
                        .putExtra(GroupDetailActivity.EXTRA_INDEXES, idx));
            }

            @Override
            public void onPlayAllClick() {
                // 播放本次命中的全部单曲（与曲库"播放全部"同一条通道：整队重建）
                if (musicService == null) {
                    return;
                }
                java.util.List<LocalMusicBean> hits = SearchEngine.hitSongs(
                        musicService.getMusicList(),
                        searchEt.getText() == null ? "" : searchEt.getText().toString());
                if (hits.isEmpty()) {
                    Toast.makeText(SearchActivity.this, "没有命中的单曲",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                musicService.playAtFromList(new java.util.ArrayList<>(hits), hits.get(0));
            }
        });
        rv.setAdapter(adapter);

        findViewById(R.id.search_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        findViewById(R.id.search_clear).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                searchEt.setText("");
                searchEt.requestFocus();
            }
        });
        // 「搜索」= 提交：收起键盘并重跑一次（结果本身是边输边出，这一步主要给个明确反馈）
        findViewById(R.id.search_go).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(searchEt.getWindowToken(), 0);
                }
                runSearch();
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
                // ✕ 只在有内容时出现（框内右侧）
                View clear = findViewById(R.id.search_clear);
                if (clear != null) {
                    clear.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                }
                runSearch();
            }
        });
        runSearch(); // 先出输入提示
        searchEt.requestFocus();

        // 绑定服务拿曲库：先 started 再 bind（与主页同款，退后台不被顺手销毁）
        Intent it = new Intent(this, MusicService.class);
        startService(it);
        bound = true;
        bindService(it, connection, Context.BIND_AUTO_CREATE);
    }

    /**
     * 键盘弹起时隐藏迷你栏、收起后恢复。
     *
     * 判定方式：内容区**实测高度** vs 窗口**可用高度**（rootWindowInsets 去掉
     * 状态栏/导航栏后剩下的高度）。
     *   - 键盘收起：内容区就是从标题栏底到屏底，两者相等；
     *   - 键盘弹起：本页根布局 fitsSystemWindows 把 IME inset 让成内边距 / 或窗口
     *     被缩，内容区实测高度都会明显小于可用高度（实测 1552 vs 2274）。
     * 用「实测高度」而不是固定基线比：分屏/旋屏/多窗口都会改变基线，比绝对值脆。
     *
     * 为什么不用 setOnApplyWindowInsetsListener 直接读 IME inset（试过，不行）：
     * 根布局的 fitsSystemWindows 会在根处就把 window insets **消费掉**，不再向下
     * 派发——把监听挂在迷你栏（根的子节点）上从来不会被回调（实测 logcat 零输出），
     * 迷你栏因此一直显示、被键盘顶到键盘上方。实测环境 API 37。
     *
     * 监听挂在迷你栏自己上（onLayoutChange 只在布局真的变了才回调，开销可忽略，
     * 且不碰根布局的 insets 链，状态栏让位不受影响）。
     */
    private void setupMiniBarImeHide() {
        final View bar = findViewById(R.id.search_mini_bar);
        final View content = findViewById(R.id.search_content);
        final View root = findViewById(R.id.search_root);
        content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int usable = usableHeight(root, bar);
            boolean up = usable > 0 && v.getHeight() < usable - dp(80);
            applyImeVisibility(up);
        });
    }

    /**
     * 键盘态切换时，迷你栏与液态玻璃覆盖层**一起**显隐。
     *
     * 覆盖层必须跟着走：它只负责在迷你栏胶囊位置画玻璃，胶囊藏了它再留着没有任何意义；
     * 而且键盘弹起时内容区被压成"只剩标题栏"（实测 2205 → 1402），覆盖层若还画在底部，
     * 抓到的底纹就是标题栏之下那片空白——正是 GlassOverlayView 注释里记过的"录到空白=黑块"。
     * 恢复时显式 invalidateBackdrop()：玻璃不做无条件每帧重绘，重新出现必须自己要求重录一帧。
     */
    private void applyImeVisibility(boolean imeUp) {
        this.imeUp = imeUp;
        View bar = findViewById(R.id.search_mini_bar);
        bar.setVisibility(imeUp ? View.GONE : View.VISIBLE);
        // 覆盖层 = 开关生效 && 键盘收起。两个条件都记在字段里，显隐由状态推导，
        // 不去"读当前可见性再倒推"——那会把"开关关闭"误当成"键盘藏起来了"
        if (glassOverlay != null) {
            boolean show = glassOn && !imeUp;
            glassOverlay.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                // 玻璃不做无条件每帧重绘：重新出现要自己要求重录一帧底纹
                glassOverlay.invalidateBackdrop();
            }
        }
    }

    /** 窗口可用高度：去掉状态栏/导航栏（不含 IME），拿不到时回 0 表示"未知" */
    private int usableHeight(View root, View probe) {
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(probe);
        if (insets == null) {
            return 0;
        }
        return root.getHeight()
                - insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
                - insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom;
    }

    // ==================== 液态玻璃（与主页/组内页/歌单详情页同款） ====================

    /** 覆盖层初始化：绑定内容层（背景捕获来源）与迷你栏胶囊 */
    private void initGlassOverlay() {
        glassOverlay = findViewById(R.id.search_glass_overlay);
        if (glassOverlay == null) {
            return;
        }
        glassOverlay.bind(findViewById(R.id.search_content), findViewById(R.id.mini_bar));
        // 垫底色取根布局实色背景（black_light，日 F0F0F0 / 夜 1E1E1E）。
        // 内容透明处若只留纯黑，胶囊边缘会露黑边，故必须显式垫上
        glassOverlay.setBackdropColor(glassBackdropOf(findViewById(R.id.search_root),
                R.color.black_light));
    }

    /** 读 view 背景色，取不到（非 ColorDrawable/全透明）时退回资源色 */
    private int glassBackdropOf(View view, int fallbackRes) {
        if (view != null) {
            android.graphics.drawable.Drawable bg = view.getBackground();
            if (bg instanceof ColorDrawable) {
                int c = ((ColorDrawable) bg).getColor();
                if ((c >>> 24) != 0) {
                    return c;
                }
            }
        }
        return getColor(fallbackRes);
    }

    /**
     * 液态玻璃开关（设置页）：API33+ 走真玻璃覆盖层（抓背景→模糊→AGSL 折射→高光），
     * 胶囊背景换成全透明轮廓（只留阴影、给覆盖层让位）；API<33 没有 RuntimeShader，
     * 退回半透明 tint 玻璃 drawable（无模糊折射）。默认关 = 原实底胶囊观感。
     *
     * 与键盘态叠加：键盘弹起时覆盖层同样要藏（见 applyImeVisibility 的说明）。
     */
    private void applyLiquidGlass() {
        boolean prefOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_LIQUID_GLASS, false);
        glassOn = prefOn && Build.VERSION.SDK_INT >= 33 && glassOverlay != null;

        View capsule = findViewById(R.id.mini_bar);
        if (capsule != null) {
            capsule.setBackgroundResource(glassOn
                    ? R.drawable.floating_mini_bar_glass_outline
                    : (prefOn ? R.drawable.floating_mini_bar_glass_bg
                            : R.drawable.floating_mini_bar_bg));
        }
        if (glassOverlay != null) {
            glassOverlay.setGlassEnabled(glassOn);
            // 显隐统一交给键盘态那一处推导，避免两处各写一遍判断而打架
            applyImeVisibility(imeUp);
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 液态玻璃开关（从设置页返回即时生效）；内部会一并按当前键盘态决定显隐
        // 并触发 invalidateBackdrop()，故此处无需再手动推一次
        applyLiquidGlass();
    }

    @Override
    protected void onStop() {
        // 只暂停黑胶旋转动画，不停服务也不摘监听（回前台继续转，不跳帧）
        if (miniBar != null) {
            miniBar.onHostStop();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (musicService != null) {
            musicService.removeUiListener(this);
        }
        if (bound) {
            try {
                unbindService(connection);
            } catch (Throwable ignored) {
            }
            bound = false;
        }
        // 取消黑胶旋转动画并解绑手势，避免 Animator 持有已销毁 View
        if (miniBar != null) {
            miniBar.destroy();
        }
        super.onDestroy();
    }

    // ===== MusicService 回调：全部转发给迷你栏 =====

    @Override
    public void onTrackChanged(int position) {
        miniBar.onTrackChanged(position);
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        miniBar.onPlaybackChanged(playing);
    }

    @Override
    public void onCoverLoaded(Bitmap cover) {
        miniBar.onCoverLoaded(cover);
    }

    @Override
    public void onListLoaded() {
        // 曲库重扫（后台扫描/标签回填）后命中集合会变：重跑一次当前关键词。
        // 关键词没变但歌名/歌手/专辑刚回填完时，结果也会从无到有
        runSearch();
    }

    /** 重算结果：曲库未就绪时先只用歌单（绑定完成后 onServiceConnected 会再跑一次） */
    private void runSearch() {
        String kw = searchEt == null || searchEt.getText() == null
                ? "" : searchEt.getText().toString();
        java.util.List<LocalMusicBean> lib = musicService == null
                ? java.util.Collections.<LocalMusicBean>emptyList()
                : musicService.getMusicList();
        adapter.setRows(SearchEngine.search(lib, PlaylistStore.loadAll(this), kw));
    }
}
