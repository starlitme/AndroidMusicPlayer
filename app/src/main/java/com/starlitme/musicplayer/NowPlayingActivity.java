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
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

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
    private PopupWindow playlistPopup;

    /** 唱片区基准尺寸（dp）：disc_area 为 276dp 方形（唱片+唱臂同层） */
    private static final float DISC_AREA_DP = 276f;
    /** 唱片区顶部留白（dp）：布局 marginTop，不参与缩放，缩放计算时预留 */
    private static final float DISC_TOP_MARGIN_DP = 84f;
    /** 唱臂顶端出界量（dp）：armView marginTop=-63，唱臂顶比组顶高 63dp */
    private static final float ARM_OVERHANG_DP = 63f;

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
        tonearmIv = findViewById(R.id.now_playing_tonearm);
        playIv = findViewById(R.id.now_playing_iv_play);
        coverIv = findViewById(R.id.now_playing_cover);
        discView = findViewById(R.id.now_playing_disc);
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
        findViewById(R.id.now_playing_iv_playlist).setOnClickListener(this);
        playIv.setOnClickListener(this);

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

    /** 返回键避让状态栏：marginTop = 状态栏高度 + 12dp（不写死：刘海屏/异形屏状态栏高度不一） */
    private void applyBackButtonInset() {
        View back = findViewById(R.id.now_playing_back);
        int sbh = 0;
        int rid = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (rid > 0) {
            sbh = getResources().getDimensionPixelSize(rid);
        }
        float density = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) back.getLayoutParams();
        lp.topMargin = sbh + (int) (12 * density);
        back.setLayoutParams(lp);
    }

    /**
     * 唱片组响应式缩放：disc_area（唱片+唱臂，含官方唱臂向上出界 72dp）作为一个
     * 整体等比缩放——刚体变换保证唱针永远落在唱片上同一相对位置
     * （正常窗口合适的几何，缩到多小都"相对位置一致"），再把唱片顶钉
     * 在正常位置 84dp：任意窗口下的效果 = 正常窗口整块等比缩小。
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
        final View switcherView = findViewById(R.id.now_playing_switcher);
        switcherView.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                int availW = switcherView.getWidth();
                int availH = switcherView.getHeight();
                if (availW <= 0 || availH <= 0 || discView.getWidth() <= 0) {
                    return;
                }
                // 缩放比：高度按"唱片顶钉 70dp 后剩余空间容纳唱片盒"，
                // 宽度按扣除左右垫后的可用宽；正常窗口两者 ≥1 取 1（零改动）
                float byHeight = (availH - topMarginPx - padPx) / boxPx;
                float byWidth = (availW - 2 * padPx) / boxPx;
                float scale = Math.min(1f, Math.min(byHeight, byWidth));
                if (scale < minScale) {
                    scale = minScale;
                }
                // pivot 用内层唱片帧（固定 276dp、不受父容器 AT_MOST 裁剪）的
                // 实测中心，不用 discAreaView 外壳getHeight/2——wrap 外壳在压缩
                // 窗口会被裁小，其半高≠唱片真实中心，上版 ty 错位的根源
                float pivotPy = discView.getTop() + discView.getHeight() / 2f;
                float pivotPx = discView.getLeft() + discView.getWidth() / 2f;
                // 平移量候选一：唱片顶（唱片帧局部 y=0）钉在 70dp
                float tyTopPin = topMarginPx - (topMarginPx + pivotPy - pivotPy * scale);
                // 平移量候选二：唱片底（=盒底）钉在 availH-7dp（极端矮窗防溢出）
                float tyBottomPin = (availH - padPx)
                        - (topMarginPx + pivotPy + (boxPx - pivotPy) * scale);
                // 取更小值：常规取顶钉；唱片底超出可用区时退让为贴底
                float ty = Math.min(tyTopPin, tyBottomPin);
                if (Math.abs(scale - discAreaView.getScaleX()) < 0.001f
                        && Math.abs(ty - discAreaView.getTranslationY()) < 1f) {
                    return; // 尺寸没变就不重复设置，避免无谓重绘
                }
                discAreaView.setPivotX(pivotPx);
                discAreaView.setPivotY(pivotPy);
                discAreaView.setScaleX(scale);
                discAreaView.setScaleY(scale);
                discAreaView.setTranslationY(ty);
            }
        });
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
        discSpin.cancel();
        progressHandler.removeCallbacks(progressRunnable);
        lrcExecutor.shutdown();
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
                finish();
                break;
            case R.id.now_playing_iv_mode:
                musicService.cyclePlayMode();
                break;
            case R.id.now_playing_iv_playlist:
                showPlaylistPopup();
                break;
            default:
                break;
        }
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
        applyCover(cover);
    }

    // ==================== 界面刷新 ====================

    private void refreshAll() {
        updateTrackInfo();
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
        }
        int duration = musicService.getSongDuration();
        seekBar.setMax(duration);
        totalTv.setText(formatTime(duration));
        loadLyrics(bean);
    }

    // ==================== 歌词 ====================

    /**
     * 黑胶页 / 歌词页 切换。
     * 唱片页瞬时切换（唱臂负 margin 伸出容器，做 alpha 会因单独光栅化闪烁半截）；
     * 歌词页保持淡入淡出。
     */
    private void toggleLyricsPage() {
        lyricsMode = !lyricsMode;
        if (lyricsMode) {
            discAreaView.setVisibility(View.GONE);
            lrcView.setAlpha(0f);
            lrcView.setVisibility(View.VISIBLE);
            lrcView.animate().alpha(1f).setDuration(250).start();
        } else {
            lrcView.animate().alpha(0f).setDuration(250).withEndAction(new Runnable() {
                @Override
                public void run() {
                    // 快速连点保护：仅当仍处于唱片页时才收尾隐藏
                    if (!lyricsMode) {
                        lrcView.setVisibility(View.GONE);
                        lrcView.setAlpha(1f);
                    }
                }
            }).start();
            discAreaView.setVisibility(View.VISIBLE);
        }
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

    /** 底部弹出播放列表（网易云风格），点行直接点播，点外部关闭 */
    private void showPlaylistPopup() {
        if (musicService == null) {
            return;
        }
        final java.util.List<LocalMusicBean> list = musicService.getMusicList();
        if (list.isEmpty()) {
            return;
        }
        int cur = musicService.getCurrentPlayPosition();

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xFF33333A);

        TextView title = new TextView(this);
        title.setText("播放列表（" + list.size() + "）");
        title.setTextColor(0xFFB4B4B4);
        title.setTextSize(14);
        title.setPadding(dp(20), dp(14), dp(20), dp(10));
        panel.addView(title);

        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setPadding(0, 0, 0, dp(10));
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, android.R.id.text1, titles(list)) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                TextView tv = (TextView) v.findViewById(android.R.id.text1);
                tv.setTextSize(15);
                tv.setSingleLine(true);
                tv.setPadding(dp(20), dp(11), dp(20), dp(11));
                tv.setTextColor(position == cur ? 0xFFEC4141 : 0xFFF2F2F2);
                return v;
            }
        };
        lv.setAdapter(ad);
        lv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                musicService.play(position);
                playlistPopup.dismiss();
            }
        });
        panel.addView(lv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        playlistPopup = new PopupWindow(panel,
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420), true);
        playlistPopup.setBackgroundDrawable(new GradientDrawable());
        playlistPopup.showAtLocation(rootLayout, Gravity.BOTTOM, 0, 0);
        // 当前曲目滚动到可视区
        if (cur >= 3) {
            lv.setSelection(cur - 3);
        }
        // 背景变暗，关闭恢复
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.dimAmount = 0.4f;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().setAttributes(lp);
        playlistPopup.setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                WindowManager.LayoutParams l2 = getWindow().getAttributes();
                l2.dimAmount = 0f;
                getWindow().setAttributes(l2);
            }
        });
    }

    private java.util.List<String> titles(java.util.List<LocalMusicBean> list) {
        java.util.List<String> r = new java.util.ArrayList<>();
        for (LocalMusicBean b : list) {
            r.add(b.getSong() + " - " + b.getSinger());
        }
        return r;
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
            coverIv.setImageBitmap(cover);
            // 封面取色，生成暗色渐变背景（网易云播放页效果）
            Palette.from(cover).generate(new Palette.PaletteAsyncListener() {
                @Override
                public void onGenerated(Palette palette) {
                    if (palette == null || gen != bgGeneration) {
                        // 过期回调（期间已切到别的歌）：丢弃
                        return;
                    }
                    int base = palette.getDarkVibrantColor(0xFF3E3E3E);
                    base = palette.getDarkMutedColor(base);
                    int darker = darken(base, 0.65f);
                    GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                            new int[]{base, darker});
                    rootLayout.setBackground(bg);
                }
            });
        } else {
            coverIv.setImageResource(R.drawable.wyy_cover_blank);
            // 无封面：背景必须回默认色（否则一直停留在上一首的取色渐变，直到重进页面）
            rootLayout.setBackgroundResource(R.color.player_bg);
        }
    }

    private void updateProgress() {
        if (musicService == null || seeking) {
            return;
        }
        int position = musicService.getSongPosition();
        int duration = musicService.getSongDuration();
        if (duration != seekBar.getMax()) {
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
