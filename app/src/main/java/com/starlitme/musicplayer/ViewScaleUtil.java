package com.starlitme.musicplayer;

import android.view.View;
import android.view.ViewGroup;

/**
 * 视图尺寸微调工具（跨页共用）。
 */
final class ViewScaleUtil {

    private ViewScaleUtil() {
    }

    /**
     * 官方 MaterialSwitch 默认尺寸偏大（M3 规格轨道 52×32dp、滑块 32dp）：统一缩放
     * 0.8 视觉调小。缩放围绕中心 → 右缘会内缩，布局后用实测宽把平移补偿回原右缘
     * （右对齐的开关跟同一页其他行右缘对齐）。
     *
     * 抽出来共用：设置页、在线标签匹配页、状态栏歌词页都有 MaterialSwitch，
     * 三处必须同口径，否则同一个控件在不同页大小不一致。
     */
    static void scaleMaterialSwitches(View root) {
        if (root instanceof com.google.android.material.materialswitch.MaterialSwitch) {
            root.setScaleX(0.8f);
            root.setScaleY(0.8f);
            final View sw = root;
            sw.post(new Runnable() {
                @Override
                public void run() {
                    sw.setTranslationX(sw.getWidth() * (1f - 0.8f) / 2f);
                }
            });
        } else if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                scaleMaterialSwitches(g.getChildAt(i));
            }
        }
    }
}
