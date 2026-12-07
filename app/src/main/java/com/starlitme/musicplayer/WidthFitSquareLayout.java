package com.starlitme.musicplayer;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/**
 * 宽定正方形容器（移植自 RetroMusicPlayer WidthFitSquareLayout，GPLv3 开源）：
 * 高度恒等于宽度——方形皮肤封面的"满宽正方形"由布局自己保证，
 * 任意窗口尺寸（含小窗/分屏）无需 Java 计算高度。
 * 原项目：https://github.com/RetroMusicPlayer/RetroMusicPlayer
 */
public class WidthFitSquareLayout extends FrameLayout {

    public WidthFitSquareLayout(Context c) {
        super(c);
    }

    public WidthFitSquareLayout(Context c, AttributeSet s) {
        super(c, s);
    }

    public WidthFitSquareLayout(Context c, AttributeSet s, int def) {
        super(c, s, def);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // 用宽度测量规格同时测高（高度恒随宽度 = 正方形）
        super.onMeasure(widthMeasureSpec, widthMeasureSpec);
    }
}
