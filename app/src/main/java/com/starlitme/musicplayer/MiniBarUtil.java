package com.starlitme.musicplayer;

import android.view.View;

/**
 * 迷你栏 / 播放页唱片旋转相关的公共工具。
 */
final class MiniBarUtil {

    private MiniBarUtil() {
    }

    /**
     * 给旋转中的唱片加**硬件层缓存**。
     *
     * 为什么必要（实测数据）：黑胶用无限循环的 ObjectAnimator 旋转，每帧改变
     * ROTATION 会触发重绘；而唱片处在半透明胶囊浮层里、浮层又压在整个列表之上，
     * 于是**每帧都要重画列表背景**。实测播放中界面完全静止也有 **49fps**、
     * RenderThread 占 **44%**、进程 CPU **59%**；把旋转停掉后立刻降到
     * **0fps / 0% / 3.8%** —— 即"转一个小圆盘"吃掉了约 55 个百分点的 CPU。
     *
     * 加层后唱片子 View 只渲进一张纹理，旋转变成移动这张已缓存纹理，
     * 不再每帧重画。
     *
     * 注意：内容变化（换封面/换歌）后需要让它重录一次，见 refreshLayer()。
     */
    static void cacheForRotation(View disc) {
        if (disc == null) {
            return;
        }
        disc.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    }

    /**
     * 唱片内容变了（换了封面）之后让缓存层重录一次。
     *
     * 通常子 View 内容变化会自动向上失效、硬件层会重录；这里显式再调一次
     * 作为兜底，避免出现"封面已换、旋转的仍是旧图"。
     */
    static void refreshLayer(View disc) {
        if (disc == null) {
            return;
        }
        disc.invalidate();
    }
}
