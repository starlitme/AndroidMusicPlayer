package com.starlitme.musicplayer;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/**
 * AlertDialog 宿主遮罩同步渐变（弹窗过渡自然化）。
 *
 * 背景：主题已关闭系统自带 dim（backgroundDimEnabled=false——Android 12+
 * 系统遮罩不跟随窗体动画，开场/收场时遮罩瞬间盖/掀一帧，与弹窗自身的
 * fade 动画不同步，观感割裂）。本类接管遮罩：在宿主窗口 decor 顶层叠一层
 * 全屏 View，与弹窗的渐入/渐出动画（res/anim/dialog_fade_in|out.xml，
 * 200ms/160ms 同参同曲线）同步做 alpha 动画——卡片浮现的同时背后同步
 * 变暗，退出时同步变亮，全程无缝。
 *
 * 遮罩浓度 0.35 与 PlaylistPopup 宿主 dim 同档，全 App 遮罩观感统一。
 *
 * 用法（builder 链式 show() 外包一层即可）：
 *   DialogDim.attach(this, new AlertDialog.Builder(this, T)...show());
 *
 * 连续开关（如 加入歌单→点新建歌单 链式弹窗）两块遮罩一进一出，两条
 * 曲线（一减速出一加速进）叠加大致守恒，视觉无拉扯。
 */
public final class DialogDim {

    /** 遮罩浓度（与 PlaylistPopup 宿主 dim 0.35 同档，全 App 统一） */
    private static final float TARGET = 0.35f;
    /** 进/出动画时长（与 res/anim/dialog_fade_in|out.xml 严格同参同步） */
    private static final long IN_MS = 200L;
    private static final long OUT_MS = 160L;

    private DialogDim() {
    }

    /**
     * 给弹窗挂同步遮罩（show() 之后调用；dismissed 时自动退场并移除遮罩）。
     * host 一般传当前 Activity；dlg 必须是尚未 dismiss 的 Dialog。
     * 同一 Dialog 只 attach 一次（会占用其 OnDismissListener）。
     */
    public static void attach(Activity host, Dialog dlg) {
        attach(host, dlg, null);
    }

    /**
     * 同上，但保留调用方的 OnDismissListener（attach 占用的是 dialog 唯一的
     * dismiss 监听位——进度框这类自带取消检测逻辑的弹窗必须用本重载，
     * 否则后 set 的监听顶掉蒙版退场逻辑，取消后灰色遮罩残留不散）。
     * user 在蒙版退场动画启动前同步先执行。
     */
    public static void attach(Activity host, Dialog dlg,
                              final DialogInterface.OnDismissListener user) {
        if (host == null || dlg == null || host.getWindow() == null) {
            // 仍执行用户监听注册（host 无效时 dialog 照常工作）
            if (dlg != null && user != null) {
                dlg.setOnDismissListener(user);
            }
            return;
        }
        final ViewGroup decor = (ViewGroup) host.getWindow().getDecorView();
        if (decor == null) {
            if (user != null) {
                dlg.setOnDismissListener(user);
            }
            return;
        }
        final View scrim = new View(host);
        scrim.setBackgroundColor(0xFF000000);
        scrim.setAlpha(0f);
        // 纯视觉层：不拦截触摸（弹窗本身是模态层，输入由弹窗窗口接管）
        scrim.setClickable(false);
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        decor.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 进场：0→0.35（减速曲线，与弹窗 fade_in 同步开始同速收尾）
        scrim.animate().alpha(TARGET).setDuration(IN_MS)
                .setInterpolator(new DecelerateInterpolator()).start();

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (user != null) {
                    user.onDismiss(d); // 先跑调用方逻辑（取消标记等）再退场
                }
                // 退场：→0（加速曲线，与弹窗 fade_out 同步）后自移除
                scrim.animate().alpha(0f).setDuration(OUT_MS)
                        .setInterpolator(new AccelerateInterpolator())
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                decor.removeView(scrim);
                            }
                        }).start();
            }
        });
    }
}
