package com.starlitme.musicplayer;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.android.material.imageview.ShapeableImageView;

/**
 * 悬浮迷你播放栏的**共享绑定组件**（主页 / 组内歌曲页 / 歌单详情页 / 搜索页共用）。
 *
 * 为什么抽出来：布局早就是共用的（{@code res/layout/view_floating_mini_bar.xml}，
 * 四页各自 {@code <include>}），但**绑定代码每页各抄了一份**——找控件、播放/暂停、
 * 下一首、打开播放列表面板、黑胶旋转与硬件层刷新、封面/音质、滑动切歌、跟随服务
 * 回调，四处副本行为已经开始漂移（比如"无封面回退图"有的判空有的不判、
 * 有的页面漏了 {@code MiniBarUtil.refreshLayer}）。收敛到这里后，界面行为只有
 * 一处事实来源，新页面接入也只剩"放 include + new 一个 controller"。
 *
 * 用法（页面侧）：
 * <pre>
 *   miniBar = new MiniBarController(this, R.id.xxx_mini_bar, 16);  // 无底部导航的页面 16dp
 *   ...
 *   public void onServiceConnected(...) { miniBar.bind(musicService); }   // 幂等
 *   public void onTrackChanged(int pos)        { miniBar.onTrackChanged(pos); }
 *   public void onPlaybackChanged(boolean p)   { miniBar.onPlaybackChanged(p); }
 *   public void onCoverLoaded(Bitmap cover)    { miniBar.onCoverLoaded(cover); }
 *   protected void onStop()    { miniBar.onHostStop(); }   // 暂停黑胶旋转
 *   protected void onDestroy() { miniBar.destroy(); }      // 取消动画
 * </pre>
 *
 * 底距（bottomPaddingDp）由调用方给：胶囊在布局里默认 {@code paddingBottom=72dp}，
 * 那是为了避开主页悬浮底部导航（56dp 高 + 8dp 底距 + 8dp 间隙）而设计的；
 * 组内页/歌单详情/搜索页没有底栏，传 16dp 让胶囊贴底。
 */
public final class MiniBarController {

    /** 胶囊主体（内部 LinearLayout，id {@code mini_bar}）——点击/滑动手势绑在它上面 */
    private final View capsule;
    private final androidx.appcompat.app.AppCompatActivity host;
    private final float density;

    private final View miniVinyl;
    private final ShapeableImageView miniCoverIv;
    private final TextView songTv, singerTv, qualityTv;
    private final ImageView playIv, qualityIv;
    private final ObjectAnimator miniSpin;

    /** 最近一次播放态：进页全量同步/切歌时重放图标与旋转动画要用 */
    private boolean playing;

    /**
     * @param host            宿主 Activity（弹播放列表面板、跳播放页、取 density 都要用）
     * @param includeRootId   {@code <include>} 的 id（即布局里 {@code android:id="@+id/xxx_mini_bar"}）
     * @param bottomPaddingDp 胶囊距屏底距离；主页让位底部导航用默认 72，无底栏页面用 16
     */
    public MiniBarController(androidx.appcompat.app.AppCompatActivity host, int includeRootId,
                             int bottomPaddingDp) {
        this.host = host;
        this.density = host.getResources().getDisplayMetrics().density;

        View includeRoot = host.findViewById(includeRootId);
        if (includeRoot == null) {
            // 布局里漏放 include：不能直接 NPE 崩页面，退化成"没有迷你栏"的空壳
            capsule = null;
            miniVinyl = null;
            miniCoverIv = null;
            songTv = null;
            singerTv = null;
            qualityTv = null;
            playIv = null;
            qualityIv = null;
            miniSpin = null;
            return;
        }

        // 底距：默认 72dp 是为主页避开悬浮底部导航；其余页面按传入值覆盖。
        // 只改 bottom，start/end 保留布局里的（或调用方自己设过的）值
        includeRoot.setPaddingRelative(
                includeRoot.getPaddingStart(), includeRoot.getPaddingTop(),
                includeRoot.getPaddingEnd(), Math.round(bottomPaddingDp * density));

        // include 的 id 会覆盖内布局根自己的 id：所以上面拿到的是 include 根，
        // 胶囊主体要再往里找一层。id 与 view_floating_mini_bar.xml 一一对应
        capsule = includeRoot.findViewById(R.id.mini_bar);
        miniVinyl = includeRoot.findViewById(R.id.mini_bar_vinyl);
        miniCoverIv = includeRoot.findViewById(R.id.mini_bar_cover);
        songTv = includeRoot.findViewById(R.id.mini_bar_song);
        singerTv = includeRoot.findViewById(R.id.mini_bar_singer);
        qualityTv = includeRoot.findViewById(R.id.mini_bar_quality_text);
        qualityIv = includeRoot.findViewById(R.id.mini_bar_quality_icon);
        playIv = includeRoot.findViewById(R.id.mini_bar_play);
        View nextIv = includeRoot.findViewById(R.id.mini_bar_next);
        View playlistIv = includeRoot.findViewById(R.id.mini_bar_playlist);

        // 跑马灯：必须在 selected 状态下才会滚动（触屏设备焦点不可靠）
        songTv.setSelected(true);
        singerTv.setSelected(true);

        // 旋转中的黑胶加硬件层缓存：否则每帧重绘整块半透明胶囊 + 其下的列表
        MiniBarUtil.cacheForRotation(miniVinyl);
        miniSpin = ObjectAnimator.ofFloat(miniVinyl, View.ROTATION, 0f, 360f);
        miniSpin.setDuration(10000);
        miniSpin.setInterpolator(new LinearInterpolator());
        miniSpin.setRepeatCount(ValueAnimator.INFINITE);
        miniSpin.setRepeatMode(ValueAnimator.RESTART);

        playIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (current() != null) {
                    current().playPause();
                }
            }
        });
        nextIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (current() != null) {
                    current().next();
                }
            }
        });
        playlistIv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (current() != null) {
                    PlaylistPopup.show(host, current());
                }
            }
        });
        // 纯点击进播放页；左右滑切歌（手势参数与判定见 MiniBarSwipeListener）
        capsule.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                host.startActivity(new Intent(host, NowPlayingActivity.class));
            }
        });
        capsule.setOnTouchListener(new MiniBarSwipeListener(new MiniBarSwipeListener.Callback() {
            @Override
            public void onSwipeNext() {
                if (current() != null) {
                    current().next();
                }
            }

            @Override
            public void onSwipePrevious() {
                if (current() != null) {
                    current().previous();
                }
            }
        }, density));
    }

    // ==================== 服务绑定 ====================

    /** 当前绑定的服务（由 bind() 传入；宿主 unbind 时字段被清空则由宿主再 bind(null)） */
    private MusicService service;

    private MusicService current() {
        return service;
    }

    /**
     * 服务连上 / 断开时调用（幂等）：一次同步曲目信息、播放态、封面。
     *
     * 为什么做成一次全量同步：四个页面的原实现都是"updateMiniBarTrack +
     * onPlaybackChanged + 上封面"三连，顺序与内容略有差别；统一成一次 bind()
     * 后进页/重连只有一条路径，也不会漏掉其中某一步（原歌单详情页就在
     * onServiceConnected 里手写了三行，而主页写在 refreshUiFromService 里）。
     */
    public void bind(MusicService service) {
        this.service = service;
        if (service == null) {
            return;
        }
        updateTrack();
        onPlaybackChanged(service.isPlaying());
        onCoverLoaded(service.getCurrentCover());
    }

    // ==================== 页面转发：三个服务回调 ====================

    /** 服务切歌：刷新歌名/歌手/音质徽标（封面上屏走 onCoverLoaded） */
    public void onTrackChanged(int position) {
        updateTrack();
    }

    /** 服务播放态变化：播放/暂停图标 + 黑胶旋转 */
    public void onPlaybackChanged(boolean playing) {
        this.playing = playing;
        if (playIv != null) {
            playIv.setImageResource(playing ? R.drawable.ic_wyy_pause : R.drawable.ic_wyy_play);
        }
        if (miniSpin == null) {
            return;
        }
        // 暂停只 pause（保留当前角度），继续播时 resume 而不是重头 start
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

    /** 服务提取好当前曲封面：上屏 + 让黑胶硬件层重录（否则旋转的仍是旧图） */
    public void onCoverLoaded(Bitmap cover) {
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

    // ==================== 宿主生命周期 ====================

    /**
     * 宿主 onStop：只暂停旋转动画不停服务（音乐继续播，通知栏可继续控制）。
     *
     * 为什么必须由宿主显式调：ObjectAnimator 不会因为 View 不可见而自动停，
     * 后台继续跑就是白烧 CPU；回前台 resume 保留角度不跳帧。
     */
    public void onHostStop() {
        if (miniSpin != null && miniSpin.isStarted()) {
            miniSpin.pause();
        }
    }

    /** 宿主 onDestroy：取消动画并解绑监听，避免 Animator 持有已销毁 View */
    public void destroy() {
        if (miniSpin != null) {
            miniSpin.cancel();
        }
        if (capsule != null) {
            capsule.setOnTouchListener(null);
            capsule.setOnClickListener(null);
        }
        service = null;
    }

    // ==================== 内部：曲目信息同步 ====================

    /** 歌名 / 歌手 / 音质徽标同步（进页与切歌共用） */
    private void updateTrack() {
        if (service == null || songTv == null) {
            return;
        }
        LocalMusicBean bean = service.getCurrentTrack();
        if (bean == null) {
            return;
        }
        songTv.setText(bean.getSong());
        singerTv.setText(bean.getSinger());
        // 音质徽标：无数据（老列表项）则隐藏。
        // Hi-Res / 无损 / 320K 走官方矢量徽标，其余（192K/128K）走描边胶囊文字标签
        String q = bean.getQuality();
        boolean hasQ = q != null && !q.isEmpty();
        boolean hasBadge = "Hi-Res".equals(q) || "无损".equals(q) || "320K".equals(q);
        qualityIv.setVisibility(hasBadge ? View.VISIBLE : View.GONE);
        qualityTv.setVisibility(hasQ && !hasBadge ? View.VISIBLE : View.GONE);
        if (hasBadge) {
            if ("Hi-Res".equals(q)) {
                qualityIv.setImageResource(R.drawable.ic_wyy_hires);
            } else if ("无损".equals(q)) {
                qualityIv.setImageResource(R.drawable.ic_wyy_sq);
            } else {
                qualityIv.setImageResource(R.drawable.ic_wyy_hq);
            }
        } else if (hasQ) {
            qualityTv.setText(q);
        }
    }
}
