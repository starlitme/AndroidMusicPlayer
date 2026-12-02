package com.starlitme.musicplayer;

import android.app.Application;

/**
 * 应用入口：任何 Activity 布局加载前应用已保存的主题模式。
 */
public class MusicApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        ThemeHelper.applySaved(this);
    }
}
