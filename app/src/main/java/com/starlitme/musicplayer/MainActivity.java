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
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.imageview.ShapeableImageView;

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
    private static final int REQUEST_NOTIFICATION_PERMISSION = 2;

    private TextView singerTv, songTv, countTv, qualityTv;
    private ImageView playIv, nextIv, lastIv, qualityIv;
    private ShapeableImageView miniCoverIv;
    private View miniBar, miniVinyl, titleNormal, titleSearch;
    private EditText searchEt;
    private RecyclerView musicRv;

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
                musicRv.setAdapter(adapter);
                musicRv.setLayoutManager(
                        new LinearLayoutManager(MainActivity.this, LinearLayoutManager.VERTICAL, false));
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
        playIv = findViewById(R.id.local_music_bottom_iv_play);
        nextIv = findViewById(R.id.local_music_bottom_iv_next);
        lastIv = findViewById(R.id.local_music_bottom_iv_last);
        singerTv = findViewById(R.id.local_music_bottom_iv_singer);
        songTv = findViewById(R.id.local_music_bottom_iv_song);
        qualityIv = findViewById(R.id.local_music_quality_icon);
        qualityTv = findViewById(R.id.local_music_quality_text);
        // 跑马灯：必须在 selected 状态下才会滚动（触屏设备焦点不可靠）
        songTv.setSelected(true);
        singerTv.setSelected(true);
        musicRv = findViewById(R.id.local_music_rv);
        countTv = findViewById(R.id.local_music_title_count);
        miniBar = findViewById(R.id.local_music_mini_bar);
        miniCoverIv = findViewById(R.id.local_music_mini_cover);
        miniVinyl = findViewById(R.id.local_music_mini_vinyl);
        miniSpin = ObjectAnimator.ofFloat(miniVinyl, View.ROTATION, 0f, 360f);
        miniSpin.setDuration(10000);
        miniSpin.setInterpolator(new LinearInterpolator());
        miniSpin.setRepeatCount(ValueAnimator.INFINITE);
        miniSpin.setRepeatMode(ValueAnimator.RESTART);
        playIv.setOnClickListener(this);
        nextIv.setOnClickListener(this);
        lastIv.setOnClickListener(this);
        // 右上角进入设置；设置键左边进入搜索
        findViewById(R.id.local_music_iv_settings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        titleNormal = findViewById(R.id.local_music_title_normal);
        titleSearch = findViewById(R.id.local_music_title_search);
        searchEt = findViewById(R.id.local_music_search_et);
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
                if (adapter != null) {
                    adapter.setFilter(s.toString());
                    updateCountText();
                }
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

    @Override
    public void onClick(View view) {
        if (musicService == null) {
            return;
        }
        switch (view.getId()) {
            case R.id.local_music_bottom_iv_last:
                musicService.previous();
                break;
            case R.id.local_music_bottom_iv_play:
                musicService.playPause();
                break;
            case R.id.local_music_bottom_iv_next:
                musicService.next();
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
        if (adapter != null) {
            adapter.setFilter("");
            updateCountText();
        }
    }

    /** 统计文字：过滤时显示命中数，否则显示总数 */
    private void updateCountText() {
        if (musicService == null || countTv == null) {
            return;
        }
        if (adapter != null && adapter.isFiltering()) {
            countTv.setText("找到 " + adapter.getItemCount() + " 首（共 "
                    + musicService.getMusicList().size() + " 首）");
        } else {
            countTv.setText("共 " + musicService.getMusicList().size() + " 首");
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
        playIv.setImageResource(playing ? R.drawable.ic_notif_pause : R.drawable.ic_notif_play);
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
        updateCountText();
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
            miniCoverIv.setImageResource(R.drawable.ic_default_cover);
        }
    }
}
