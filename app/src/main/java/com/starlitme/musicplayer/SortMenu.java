package com.starlitme.musicplayer;

import android.content.Context;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.MenuItem;
import android.view.View;
import android.widget.ImageView;
import android.widget.PopupMenu;

import androidx.core.content.ContextCompat;

/**
 * 全 App 统一的排序菜单（曲库单曲 / 组内页 / 歌单详情 / 歌单页四处共用）。
 *
 * 约定：
 *  - 选项文案由调用方给全（首项固定「默认」，其后 名称/歌名/歌手/歌曲数/创建时间…，
 *    方向箭头只拼当前字段的，例如「名称 ↑」）；
 *  - **当前生效项整条染主题红**（替代旧版「（当前）」后缀，眼睛一扫就知道现在是哪种序）；
 *  - 点当前项 = 切换升降序，由调用方的语义决定（本类只回传被点的下标）。
 */
public final class SortMenu {

    private SortMenu() {
    }

    /** 选项被点击（index 与 labels 下标一致） */
    public interface OnPick {
        void onPick(int index);
    }

    /** 弹排序菜单：labels[activeIndex] 用主题红标出 */
    public static void show(Context ctx, View anchor, String[] labels, int activeIndex, OnPick onPick) {
        if (ctx == null || anchor == null || labels == null || labels.length == 0) {
            return;
        }
        PopupMenu pm = new PopupMenu(ctx, anchor);
        for (int i = 0; i < labels.length; i++) {
            String text = labels[i] == null ? "" : labels[i];
            MenuItem item = pm.getMenu().add(0, i, i, text);
            if (i == activeIndex) {
                SpannableString span = new SpannableString(text);
                span.setSpan(new ForegroundColorSpan(
                                ContextCompat.getColor(ctx, R.color.neteas_red)),
                        0, span.length(), Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
                item.setTitle(span);
            }
        }
        pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                onPick.onPick(item.getItemId());
                return true;
            }
        });
        pm.show();
    }

    /** 排序图标染色：非默认排序时染主题红，默认态用常规图标色（四处统一口径） */
    public static void tintSortIcon(Context ctx, ImageView iv, boolean custom) {
        if (ctx == null || iv == null) {
            return;
        }
        iv.setImageTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(ctx, custom ? R.color.neteas_red : R.color.back_icon)));
    }
}
