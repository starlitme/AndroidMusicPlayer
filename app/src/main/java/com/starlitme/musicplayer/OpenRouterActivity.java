package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.util.List;

/**
 * 外部“打开方式”路由页（透明主题，无动画）：文件管理器选本应用播放音频时，
 * 直接在这里等列表就绪→定位播放→跳播放页，全程不渲染主界面
 * （旧版经 MainActivity 中转，主界面会闪一帧再进播放页）。
 *
 * 流程：resolve URI → bind MusicService → onServiceConnected 里
 * ensureMusicLoaded()（同步 MediaStore 查询）→ 定位（路径/文件名两级匹配，
 * 与 MainActivity.playPendingIfReady 同规则）→ play + 进播放页。
 *
 * 兜底：列表空/找不到曲目 → Toast 后打开主页（权限引导/时长过滤说明
 * 沿用主页既有行为），路由页自毁不留栈。
 */
public class OpenRouterActivity extends AppCompatActivity {

    /** 解析出的目标：本地路径，或 "NAME:文件名"（仅拿到显示名时按名匹配） */
    private String pendingPath;
    private MusicService musicService;
    private boolean bound;
    /** 一次性阀门（onServiceConnected 与超时兜底并发防双跳） */
    private boolean done;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            bound = true;
            route();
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
        // 居中小菊花（透明窗上唯一可见元素，冷启动扫描中给用户“正在打开”反馈）
        FrameLayout box = new FrameLayout(this);
        box.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ProgressBar pb = new ProgressBar(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        pb.setLayoutParams(lp);
        box.addView(pb);
        setContentView(box);

        pendingPath = resolveIntent(getIntent());
        if (pendingPath == null) {
            finish();
            return;
        }
        startService(new Intent(this, MusicService.class));
        bindService(new Intent(this, MusicService.class), connection, Context.BIND_AUTO_CREATE);
        // 兜底超时：列表迟迟不就绪（如权限流程卡住）8 秒后放弃直接回主页
        pb.postDelayed(new Runnable() {
            @Override
            public void run() {
                fallback("打开超时");
            }
        }, 8000);
    }

    /** 解析 VIEW intent 音频 URI → 路径（file:// 直接取；content:// 查 _data，
     *  回退按文件名），与 MainActivity.resolveOpenIntent 同规则 */
    private String resolveIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) {
            return null;
        }
        Uri uri = intent.getData();
        if (uri == null) {
            return null;
        }
        if ("file".equals(uri.getScheme())) {
            return uri.getPath();
        }
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int di = c.getColumnIndex(android.provider.MediaStore.Audio.Media.DATA);
                if (di >= 0 && c.getString(di) != null) {
                    return c.getString(di);
                }
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (ni >= 0 && c.getString(ni) != null) {
                    return "NAME:" + c.getString(ni);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return null;
    }

    /** 列表就绪后的定位播放与跳转（一次性） */
    private void route() {
        if (done || musicService == null) {
            return;
        }
        musicService.ensureMusicLoaded();
        List<LocalMusicBean> list = musicService.getMusicList();
        if (list.isEmpty()) {
            // 未授权/媒体库为空：回主页走权限引导
            fallback("尚未扫描到音乐，请先在应用内授权后重试");
            return;
        }
        int idx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (pendingPath.equals(list.get(i).getPath())) {
                idx = i;
                break;
            }
        }
        if (idx == -1 && pendingPath.startsWith("NAME:")) {
            String nm = pendingPath.substring(5);
            for (int i = 0; i < list.size(); i++) {
                String p = list.get(i).getPath();
                if (p.endsWith("/" + nm) || p.endsWith("\\" + nm)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx >= 0) {
            done = true;
            musicService.play(idx);
            startActivity(new Intent(this, NowPlayingActivity.class));
            releaseAndFinish();
            return;
        }
        fallback("该文件不在音乐列表中，可能被时长过滤");
    }

    /** 兜底：Toast 提示 + 打开主页（权限引导/扫描入口都在主页），路由页销毁 */
    private void fallback(String msg) {
        if (done) {
            return;
        }
        done = true;
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        releaseAndFinish();
    }

    private void releaseAndFinish() {
        if (bound) {
            try {
                unbindService(connection);
            } catch (Throwable ignored) {
            }
            bound = false;
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        super.onDestroy();
    }
}
