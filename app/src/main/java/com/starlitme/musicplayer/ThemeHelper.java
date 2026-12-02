package com.starlitme.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.appcompat.app.AppCompatDelegate;

/**
 * 主题模式助手：跟随系统 / 手动深浅色。
 * 偏好存于 music_settings，App 启动时（MusicApp）与设置页改动时统一走 applySaved。
 */
public final class ThemeHelper {

    /** 跟随系统开关（默认开） */
    public static final String KEY_FOLLOW_SYSTEM = "theme_follow_system";
    /** 手动深色开关（仅跟随系统关闭时生效，默认浅色） */
    public static final String KEY_DARK = "theme_dark";

    private ThemeHelper() {
    }

    public static void applySaved(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(MusicService.PREFS_NAME, Context.MODE_PRIVATE);
        if (p.getBoolean(KEY_FOLLOW_SYSTEM, true)) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        } else {
            AppCompatDelegate.setDefaultNightMode(p.getBoolean(KEY_DARK, false)
                    ? AppCompatDelegate.MODE_NIGHT_YES
                    : AppCompatDelegate.MODE_NIGHT_NO);
        }
    }
}
