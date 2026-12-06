package com.starlitme.musicplayer;

import android.view.MotionEvent;
import android.view.View;

/**
 * 迷你栏左右滑切歌手势（主页/组内歌曲页共用）：
 * 右滑=上一首，左滑=下一首。
 * 触发双条件（满足其一即切歌）：横向位移 ≥60dp，或快甩（|velocityX| ≥800dp/s
 * 且位移方向与速度方向一致）。
 * 消费门槛 40dp+横向主导（1.5 倍）——一旦跨过即视为滑动手势：
 * UP 时无论是否达到切歌阈值都消费，不再触发 click（滑动永不进播放页），
 * 只有纯点击（未跨门槛）才放行给 onClick 进播放页。
 */
public final class MiniBarSwipeListener implements View.OnTouchListener {

    /** 切歌动作回调 */
    public interface Callback {
        void onSwipeNext();

        void onSwipePrevious();
    }

    private final Callback cb;
    private final float density;

    public MiniBarSwipeListener(Callback cb, float density) {
        this.cb = cb;
        this.density = density;
    }

    private float downX, downY;
    private boolean moved;
    private android.view.VelocityTracker vt;

    private int dp(float v) {
        return Math.round(v * density);
    }

    @Override
    public boolean onTouch(View v, MotionEvent event) {
        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                moved = false;
                vt = android.view.VelocityTracker.obtain();
                vt.addMovement(event);
                return false; // 不消费按下，click 链继续
            case MotionEvent.ACTION_MOVE:
                if (vt != null) {
                    vt.addMovement(event);
                }
                // 消费门槛：横向 ≥40dp 且明显横向主导（≥纵向 1.5 倍）——
                // 轻微蹭动/斜向误触不吞点击，仍可正常点进播放页
                float adx = Math.abs(event.getX() - downX);
                float ady = Math.abs(event.getY() - downY);
                if (adx > dp(40) && adx > ady * 1.5f) {
                    moved = true;
                    return true; // 明确横向拖动中：消费，阻断 click
                }
                return false;
            case MotionEvent.ACTION_UP:
                if (moved && cb != null) {
                    float dx = event.getX() - downX;
                    // 速度判定：快甩（位移短但速度高）也触发
                    float vx = 0;
                    if (vt != null) {
                        vt.addMovement(event);
                        vt.computeCurrentVelocity(1000); // 像素/秒
                        vx = vt.getXVelocity();
                    }
                    boolean fast = Math.abs(vx) >= dp(800)
                            && (dx < 0) == (vx < 0); // 方向一致才算（防回弹手势误判）
                    if (dx < -dp(60) || (fast && dx < 0)) {
                        cb.onSwipeNext();      // 左滑/左甩：下一首
                    } else if (dx > dp(60) || (fast && dx > 0)) {
                        cb.onSwipePrevious();  // 右滑/右甩：上一首
                    }
                }
                if (vt != null) {
                    vt.recycle();
                    vt = null;
                }
                return moved; // 已判定为滑动：无论是否切歌都消费，绝不透传 click
            case MotionEvent.ACTION_CANCEL:
                if (vt != null) {
                    vt.recycle();
                    vt = null;
                }
                return false;
            default:
                return false;
        }
    }
}
