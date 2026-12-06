package com.starlitme.musicplayer;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.view.MenuItem;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.imageview.ShapeableImageView;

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
        implements View.OnClickListener, MusicService.OnStateChangedListener {

    private static final int REQUEST_STORAGE_PERMISSION = 1;
    /** 列表排序偏好持久化键（SP：music_settings） */
    private static final String KEY_SORT_FIELD = "sort_field";
    private static final String KEY_SORT_ASC = "sort_asc";
    private static final int REQUEST_NOTIFICATION_PERMISSION = 2;

    private TextView singerTv, songTv, qualityTv;
    private TextView playAllText, sortBtn;
    private ImageView playIv, nextIv, qualityIv, miniPlaylistIv;
    private ShapeableImageView miniCoverIv;
    private View miniBar, miniVinyl, titleNormal, titleSearch;
    private EditText searchEt;
    private RecyclerView musicRv;
    /** 分组页右侧快速索引条与导航气泡（仅分组 Tab 显示） */
    private SideIndexBar sideIndexBar;
    private TextView indexBubble;
    /** Tab/分组浏览 */
    private View toolbarView;
    private int currentTab = 0; // 0单曲 1歌手 2专辑 3文件夹
    /** 分组页当前 adapter（Tab≠0 时非空；搜索过滤按当前 Tab 分发用） */
    private GroupAdapter currentGroupAdapter;
    /** 组内浏览来源（已改独立页，保留字段防御性初始化） */
    private int browsingFromTab = -1;

    /** 迷你黑胶匀速旋转（暂停不丢角度） */
    private ObjectAnimator miniSpin;

    private LocalMusicAdapter adapter;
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
                adapter.setOnItemClickListener(new LocalMusicAdapter.OnItemClickListener() {
                    @Override
                    public void OnItemClick(View view, int position) {
                        musicService.play(position);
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
            } else {
                // Activity 重建（如深浅色切换）后刷新数据（含过滤态安全重建）
                adapter.onDataSetChanged();
            }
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
        requestNeededPermissions();
        // 记录文件管理器等外部"打开方式"传入的音频文件（解析后等列表加载完再播）
        resolveOpenIntent(getIntent());
        // 启动服务使其独立于 Activity 生命周期运行，随后绑定获取控制接口
        startService(new Intent(this, MusicService.class));
        bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            bound = true;
            bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
        } else if (musicService != null) {
            // 服务已连接（如从详情页/设置页返回）时主动补注册，不依赖 onServiceConnected 回调
            musicService.addUiListener(this);
            refreshUiFromService();
        }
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
    }

    @Override
    protected void onStop() {
        // 只移除监听不停服务，音乐继续播放，通知栏可继续控制；暂停迷你条的旋转动画
        if (miniSpin != null && miniSpin.isStarted()) {
            miniSpin.pause();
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
        if (miniSpin != null) {
            miniSpin.cancel();
        }
        super.onDestroy();
    }

    private void initView() {
        // 初始化控件的函数
        playIv = findViewById(R.id.mini_bar_play);
        miniPlaylistIv = findViewById(R.id.mini_bar_playlist);
        singerTv = findViewById(R.id.mini_bar_singer);
        songTv = findViewById(R.id.mini_bar_song);
        qualityIv = findViewById(R.id.mini_bar_quality_icon);
        qualityTv = findViewById(R.id.mini_bar_quality_text);
        // 跑马灯：必须在 selected 状态下才会滚动（触屏设备焦点不可靠）
        songTv.setSelected(true);
        singerTv.setSelected(true);
        musicRv = findViewById(R.id.local_music_rv);
        playAllText = findViewById(R.id.local_music_play_all_text);
        sortBtn = findViewById(R.id.local_music_btn_sort);
        miniBar = findViewById(R.id.local_music_mini_bar);
        miniCoverIv = findViewById(R.id.mini_bar_cover);
        miniVinyl = findViewById(R.id.mini_bar_vinyl);
        miniSpin = ObjectAnimator.ofFloat(miniVinyl, View.ROTATION, 0f, 360f);
        miniSpin.setDuration(10000);
        miniSpin.setInterpolator(new LinearInterpolator());
        miniSpin.setRepeatCount(ValueAnimator.INFINITE);
        miniSpin.setRepeatMode(ValueAnimator.RESTART);
        playIv.setOnClickListener(this);
        nextIv = findViewById(R.id.mini_bar_next);
        nextIv.setOnClickListener(this);
        miniPlaylistIv.setOnClickListener(this);
        // 迷你栏左右滑切歌：右滑=上一首，左滑=下一首（队列序）
        miniBar.setOnTouchListener(new MiniBarSwipeListener(new MiniBarSwipeListener.Callback() {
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
        // 快速索引条：分组页右侧拼音首字母导航（气泡+滚动）
        setupSideIndex();
        // 右上角进入设置；设置键左边进入搜索
        findViewById(R.id.local_music_iv_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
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
        titleNormal = findViewById(R.id.local_music_title_normal);
        titleSearch = findViewById(R.id.local_music_title_search);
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
                enterSearchMode();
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
        // 点击迷你条进入播放详情页
        miniBar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, NowPlayingActivity.class));
            }
        });
    }

    /** 按系统版本申请存储权限；Android 13+ 额外申请通知权限（通知栏控制依赖） */
    private void requestNeededPermissions() {
        String[] storagePerms;
        if (Build.VERSION.SDK_INT >= 33) {
            storagePerms = new String[]{Manifest.permission.READ_MEDIA_AUDIO};
        } else if (Build.VERSION.SDK_INT >= 29) {
            storagePerms = new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        } else {
            storagePerms = new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE};
        }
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

    private void showPlaylistPopup() {
        PlaylistPopup.show(this, musicService);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onClick(View view) {
        if (musicService == null) {
            return;
        }
        switch (view.getId()) {
            case R.id.mini_bar_play:
                musicService.playPause();
                break;
            case R.id.mini_bar_next:
                musicService.next();
                break;
            case R.id.mini_bar_playlist:
                showPlaylistPopup();
                break;
            default:
                break;
        }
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
            playAllText.setText("播放全部（共 " + musicService.getMusicList().size() + " 首）");
        }
        updateSortLabel();
    }

    /** 排序按钮文案：当前字段+方向（默认/名称↑/名称↓/…） */
    private void updateSortLabel() {
        if (adapter == null || sortBtn == null) {
            return;
        }
        switch (adapter.getSortField()) {
            case LocalMusicAdapter.SORT_TITLE:
                sortBtn.setText("排序：名称" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            case LocalMusicAdapter.SORT_ARTIST:
                sortBtn.setText("排序：歌手" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            case LocalMusicAdapter.SORT_DATE:
                sortBtn.setText("排序：时间" + (adapter.isSortAsc() ? "↑" : "↓"));
                break;
            case LocalMusicAdapter.SORT_NONE:
            default:
                sortBtn.setText("排序：默认");
                break;
        }
    }

    // ==================== MusicService 回调，刷新界面 ====================

    @Override
    public void onTrackChanged(int position) {
        updateTrackUi();
        if (adapter != null) {
            adapter.setCurrentPlaying(position);
        }
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        playIv.setImageResource(playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
        // 当前行音浪：播放时跳动、暂停时停住
        if (adapter != null) {
            adapter.setPlaying(playing);
        }
        // 迷你黑胶：播放旋转/暂停保持角度
        if (playing) {
            if (miniSpin.isStarted()) {
                miniSpin.resume();
            } else {
                miniSpin.start();
            }
        } else {
            if (miniSpin.isStarted()) {
                miniSpin.pause();
            }
        }
    }

    @Override
    public void onListLoaded() {
        if (adapter != null) {
            adapter.onDataSetChanged(); // 列表源变动（含过滤态）后安全重建
        }
        // 分组页显示中：数据源已变（重扫/过滤后增删曲目），重建分组列表
        if (currentTab != 0) {
            renderTab();
        }
        updateCountText();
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
        pm.getMenu().add(0, 0, 0, "下一首播放");
        pm.getMenu().add(0, 1, 1, "添加至播放列表");
        final boolean tagEditOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false);
        if (tagEditOn) {
            pm.getMenu().add(0, 2, 2, "音乐标签");
        }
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

    /** 播放全部：从当前展示顺序的第一首开始播（含搜索过滤/排序后的首行） */
    private void playAllFromVisibleHead() {
        if (musicService == null || adapter == null || adapter.getItemCount() == 0) {
            Toast.makeText(this, "列表为空", Toast.LENGTH_SHORT).show();
            return;
        }
        musicService.play(adapter.getRealPosition(0));
    }

    /** 排序菜单项文案：字段名 + 方向箭头；当前选中项加（当前）与方向 */
    private String sortLabelWithState(int field, String label) {
        if (adapter.getSortField() != field) {
            return label;
        }
        return label + (adapter.isSortAsc() ? " ↑（当前）" : " ↓（当前）");
    }

    /** 排序菜单：默认（媒体库序）/名称/歌手/时间；点当前已选字段 = 切换升↓降；
     *  选择落 SP 持久化，下次启动回读 */
    private void showSortMenu(View anchor) {
        if (adapter == null) {
            return;
        }
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 0, 0, "默认顺序"
                + (adapter.getSortField() == LocalMusicAdapter.SORT_NONE ? "（当前）" : ""));
        pm.getMenu().add(0, 1, 1, sortLabelWithState(LocalMusicAdapter.SORT_TITLE, "名称"));
        pm.getMenu().add(0, 2, 2, sortLabelWithState(LocalMusicAdapter.SORT_ARTIST, "歌手"));
        pm.getMenu().add(0, 3, 3, sortLabelWithState(LocalMusicAdapter.SORT_DATE, "时间"));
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
                    case 1:
                    default:
                        field = LocalMusicAdapter.SORT_TITLE;
                        asc = adapter.getSortField() != LocalMusicAdapter.SORT_TITLE
                                || !adapter.isSortAsc();
                        break;
                }
                adapter.setSort(field, asc);
                // 持久化排序偏好
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                        .putInt(KEY_SORT_FIELD, field)
                        .putBoolean(KEY_SORT_ASC, asc)
                        .apply();
                updateSortLabel();
                return true;
            }
        });
        pm.show();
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
        currentTab = tab;
        browsingFromTab = -1;
        renderTab();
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
        int[] idx = new int[group.indexes.size()];
        for (int i = 0; i < group.indexes.size(); i++) {
            idx[i] = group.indexes.get(i);
        }
        Intent it = new Intent(this, GroupDetailActivity.class);
        it.putExtra(GroupDetailActivity.EXTRA_TAB, currentTab);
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
        applyMiniCover(cover);
    }

    /** 重建/绑定后从服务同步当前状态 */
    private void refreshUiFromService() {
        updateTrackUi();
        if (musicService != null) {
            onPlaybackChanged(musicService.isPlaying());
            applyMiniCover(musicService.getCurrentCover());
            if (adapter != null) {
                adapter.setCurrentPlaying(musicService.getCurrentPlayPosition());
            }
        }
        // 关键：后台重扫/Activity 重建时监听器不在场，收不到 onListLoaded，
        // 重绑路径必须补刷新歌曲计数（否则数字停留在旧值或为空）
        updateCountText();
        if (musicRv != null && adapter == null) {
            // 保险：onServiceConnected 里 adapter 一般已建好，此处兜底极端时序
        }
    }

    private void updateTrackUi() {
        if (musicService == null) {
            return;
        }
        LocalMusicBean bean = musicService.getCurrentTrack();
        if (bean != null) {
            singerTv.setText(bean.getSinger());
            songTv.setText(bean.getSong());
            // 音质徽标：无数据（老列表项）则隐藏
            String q = bean.getQuality();
            boolean hasQ = q != null && !q.isEmpty();
            boolean hasBadge = "Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q);
            qualityIv.setVisibility(hasBadge ? View.VISIBLE : View.GONE);
            qualityTv.setVisibility(hasQ && !hasBadge ? View.VISIBLE : View.GONE);
            if (hasBadge) {
                if ("Hi-Res".equals(q)) {
                    // Hi-Res：官方矢量徽标（网页版 SVG 同源 pathData）
                    qualityIv.setImageResource(R.drawable.ic_wyy_hires);
                } else if ("无损".equals(q)) {
                    // SQ：无损使用官方 SQ 徽标
                    qualityIv.setImageResource(R.drawable.ic_wyy_sq);
                } else {
                    // HQ：320K 高品质官方 HQ 徽标
                    qualityIv.setImageResource(R.drawable.ic_wyy_hq);
                }
            } else if (hasQ) {
                // 192K/128K：描边胶囊文字标签
                qualityTv.setText(q);
            }
        }
    }

    private void applyMiniCover(Bitmap cover) {
        if (miniCoverIv == null) {
            return;
        }
        if (cover != null) {
            miniCoverIv.setImageBitmap(cover);
        } else {
            miniCoverIv.setImageResource(R.drawable.wyy_cover_blank);
        }
    }
}
