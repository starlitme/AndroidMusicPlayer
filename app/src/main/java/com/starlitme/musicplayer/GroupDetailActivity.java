package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.IBinder;
import android.view.MenuItem;
import android.view.View;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.view.animation.LinearInterpolator;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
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
        setContentView(R.layout.activity_group_detail);

        final int tab = getIntent().getIntExtra(EXTRA_TAB, 1);
        final String title = getIntent().getStringExtra(EXTRA_TITLE);
        final int[] indexes = getIntent().getIntArrayExtra(EXTRA_INDEXES);

        titleTv = findViewById(R.id.group_detail_title);
        countTv = findViewById(R.id.group_detail_count);
        playAllText = findViewById(R.id.group_detail_play_all_text);
        sortBtn = findViewById(R.id.group_detail_sort);
        rv = findViewById(R.id.group_detail_rv);
        findViewById(R.id.group_detail_back).setOnClickListener(this);
        findViewById(R.id.group_detail_play_all).setOnClickListener(this);
        sortBtn.setOnClickListener(this);

        titleTv.setText(title);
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
                if (musicService != null) {
                    musicService.play(position);
                }
            }
        });
        adapter.setOnItemMoreClickListener(new LocalMusicAdapter.OnItemMoreClickListener() {
            @Override
            public void onItemMoreClick(View anchor, int position) {
                showItemMoreMenu(anchor, position);
            }
        });
        rv.setAdapter(adapter);
        rv.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false));

        // 排序按钮文案与持久化偏好一致（组内排序可独立调整，退出不回写主页）
        applySortFromPref();
        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        initMiniBar();
    }

    /** 迷你播放栏（与主页同款共享布局）：绑定按钮/手势/跑马灯/旋转 */
    private void initMiniBar() {
        miniBar = findViewById(R.id.group_detail_mini_bar);
        View bar = miniBar != null ? miniBar : findViewById(R.id.mini_bar);
        playIv = bar.findViewById(R.id.mini_bar_play);
        qualityIv = bar.findViewById(R.id.mini_bar_quality_icon);
        qualityTv = bar.findViewById(R.id.mini_bar_quality_text);
        songTv = bar.findViewById(R.id.mini_bar_song);
        singerTv = bar.findViewById(R.id.mini_bar_singer);
        miniCoverIv = bar.findViewById(R.id.mini_bar_cover);
        miniVinyl = bar.findViewById(R.id.mini_bar_vinyl);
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
            miniCoverIv.setImageResource(R.drawable.wyy_cover_blank);
        }
    }

    private void updatePlayAllText() {
        playAllText.setText("播放全部（" + adapter.getItemCount() + " 首）");
    }

    /** 排序按钮文案（与主页同规则但独立实例） */
    private void updateSortLabel() {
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
            default:
                sortBtn.setText("排序：默认");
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
        final boolean tagEditOn = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false);
        if (tagEditOn) {
            pm.getMenu().add(0, 2, 2, "音乐标签");
        }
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
            case R.id.group_detail_play_all:
                if (adapter.getItemCount() > 0 && musicService != null) {
                    musicService.play(adapter.getRealPosition(0));
                } else {
                    Toast.makeText(this, "列表为空", Toast.LENGTH_SHORT).show();
                }
                break;
            case R.id.group_detail_sort:
                showSortMenu(v);
                break;
            default:
                break;
        }
    }

    private void goBack() {
        finish();
    }

    @Override
    public void onBackPressed() {
        goBack();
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
            miniCoverIv.setImageResource(R.drawable.wyy_cover_blank);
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
