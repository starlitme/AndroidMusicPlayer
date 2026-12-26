package com.starlitme.musicplayer;

import android.content.Context;
import android.content.pm.PackageManager;

/**
 * 应用自身的固定信息（仓库地址 / 自报 UA / 版本号读取）。
 *
 * 单独成类的原因：{@link OnlineTagApi} 引用了大量 Android 类，而纯 JVM 单测
 * 只提供 android.jar 的 stub（方法体默认抛异常）；一旦 UpdateChecker 通过
 * 它取常量，就会把 Android 依赖带进单测。这些常量放在这里，UpdateChecker
 * 便可在纯 JVM 下测试。
 */
final class AppInfo {

    /** GitHub 仓库地址（主发布源） */
    static final String REPO_URL = "https://github.com/starlitme/AndroidMusicPlayer";

    /** Gitee 镜像仓库地址（国内可访问的备用） */
    static final String REPO_URL_GITEE = "https://gitee.com/starlitme/AndroidMusicPlayer";

    /** 自报 UA：GitHub 与 MusicBrainz 都要求带可识别的客户端标识 */
    static final String USER_AGENT = "AndroidMusicPlayer/1.0 (" + REPO_URL + ")";

    private AppInfo() {
    }

    /** 读取本机 versionName；失败返回 "未知" */
    static String versionName(Context c) {
        try {
            return c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "未知";
        }
    }
}
