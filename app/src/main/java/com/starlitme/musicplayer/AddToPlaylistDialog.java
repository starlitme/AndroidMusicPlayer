package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import java.util.List;

/**
 * 「加入歌单」弹窗（全局通用）：歌单选择 + 新建入口，选中即加。
 * 列表每行带歌单头像（与歌单页同款视觉：默认歌单=粉渐变+红心、
 * 普通歌单=存储色块+首字），歌单一眼可辨；
 * 新建后直接把歌加入新歌单。查重由 PlaylistStore.addEntry 保证（stableKey）。
 * 两种入口：show=单曲；showBatch=批量（多选模式用，完成后回调 onFinished）。
 * 调用方：MainActivity（曲库三点/多选批量）、GroupDetailActivity（组内页）、
 * NowPlayingActivity（播放页收藏按钮）。
 */
public final class AddToPlaylistDialog {

    private AddToPlaylistDialog() {
    }

    /** 单曲加入（bean 为本地曲库条目） */
    public static void show(final Context ctx, final LocalMusicBean bean) {
        show(ctx, bean, false);
    }

    /** 单曲加入；forceDark=播放页等恒深色场景用深色弹窗（与播放列表面板同款） */
    public static void show(final Context ctx, final LocalMusicBean bean, boolean forceDark) {
        buildAndShow(ctx, java.util.Collections.singletonList(bean), "加入歌单", null, forceDark);
    }

    /** 批量加入（多选模式）：全部加入目标歌单后回调 onFinished（取消不回调） */
    public static void showBatch(final Context ctx, final List<LocalMusicBean> beans,
                                 final Runnable onFinished) {
        showBatch(ctx, beans, onFinished, false);
    }

    /** 批量加入；forceDark=播放页等恒深色场景用深色弹窗 */
    public static void showBatch(final Context ctx, final List<LocalMusicBean> beans,
                                 final Runnable onFinished, boolean forceDark) {
        if (beans == null || beans.isEmpty()) {
            return;
        }
        buildAndShow(ctx, beans, "将 " + beans.size() + " 首加入歌单", onFinished, forceDark);
    }

    /** 统一构造：列表+新建入口+歌单行（单曲与批量共用同一视觉与交互）。
     *  forceDark：深色弹窗（播放页），配色与播放列表面板 THEME_FORCE_DARK 一致 */
    private static void buildAndShow(final Context ctx, final List<LocalMusicBean> beans,
                                     String title, final Runnable onFinished,
                                     final boolean forceDark) {
        final List<PlaylistStore.Playlist> all = PlaylistStore.loadAll(ctx);

        // 列表容器：ScrollView 内垂直排布（弹窗内容区，非 ListView 亦可——
        // 歌单数量通常十几级别，ScrollView 足够且实现简单、样式完全可控）
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        float d = ctx.getResources().getDisplayMetrics().density;
        int padH = (int) (8 * d);
        int padV = (int) (6 * d);
        list.setPadding(padH, padV, padH, padV);

        // 外层 ScrollView（内容容器建好后先包装，dlg 引用其作 view）
        final ScrollView scroll = new ScrollView(ctx);
        scroll.addView(list, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        // 先 create() 持有引用（行回调里关闭用），行加完再 show()
        final AlertDialog dlg = new AlertDialog.Builder(ctx, forceDark
                        ? R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark
                        : R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton("取消", null)
                .create();

        // 首行：新建歌单（主题红加粗；批量时新建后全部加入）。
        // 点新建即关选择弹窗（新建对话框替代之）；取消新建不回弹，符合网易云交互
        list.addView(makeRow(ctx, new Runnable() {
            @Override
            public void run() {
                dlg.dismiss();
                showCreateAndAdd(ctx, beans, onFinished, forceDark);
            }
        }, 0, "新建歌单", true, null, forceDark));

        // 歌单行：头像 + 名称（沿用歌单页绑定逻辑同源的视觉）；
        // 加入完成（成功/已在歌单）默认退出弹窗
        for (final PlaylistStore.Playlist p : all) {
            list.addView(makeRow(ctx, new Runnable() {
                @Override
                public void run() {
                    addToAll(ctx, p, beans);
                    if (onFinished != null) {
                        onFinished.run();
                    }
                    dlg.dismiss();
                }
            }, 0, p.name, false, p, forceDark));
        }

        dlg.show();
        // 遮罩同步渐变（DialogDim：卡片淡入淡出与背后遮罩同步；
        // ctx 不一定是 Activity（理论上），instanceof 岔路保平安）
        if (ctx instanceof android.app.Activity) {
            DialogDim.attach((android.app.Activity) ctx, dlg);
        }
        // 滚动区高度封顶（同文件夹过滤弹窗的坑：AlertDialog 的 custom 槽
        // addView 时把 custom view 的 LayoutParams 强制替换成 MATCH_PARENT/
        // MATCH_PARENT，ScrollView 在 wrap 测量链下按内容全量展开——歌单
        // 一多撑爆窗体：按钮挤出屏幕、内容全展开“无需滚动”但底部行不可见。
        // show() 后 addView 已完成，写回才生效）：先按弹窗常规宽测内容自然
        // 高度，与 55% 屏高取小——歌单少=内容高度（紧凑不空框），多=封顶
        // 滚动。测量宽取 0.85 屏宽（EXACTLY）比实际弹窗宽略窄，行更易换行、
        // 高度只会测大不测小（偏大安全：多留少量空白，绝不裁内容）
        int wSpec = View.MeasureSpec.makeMeasureSpec(
                (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.85f),
                View.MeasureSpec.EXACTLY);
        scroll.measure(wSpec, View.MeasureSpec.makeMeasureSpec(
                0, View.MeasureSpec.UNSPECIFIED));
        int cap = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.55f);
        android.view.ViewGroup.LayoutParams scrollLp = scroll.getLayoutParams();
        scrollLp.height = Math.min(scroll.getMeasuredHeight(), cap);
        scroll.setLayoutParams(scrollLp);
    }

    /**
     * 构造一行：40dp 头像 + 歌单名。
     * 新建行：加号图标染主题红、文字红加粗；
     * 歌单行：默认歌单=粉白渐变+红心（歌单页同款），普通歌单=存储色块+首字。
     * 点击行即回调。
     */
    private static View makeRow(final Context ctx, final Runnable onClick,
                                int createIconRes, String label, boolean isCreate,
                                final PlaylistStore.Playlist p, boolean forceDark) {
        // 文字/底色按弹窗模式分流（深色弹窗=播放页色板，与播放列表面板一致）
        final int textMain = forceDark ? 0xFFF2F2F2
                : ContextCompat.getColor(ctx, R.color.white);
        final int cellBg = forceDark ? 0xFF3B3B3B
                : ContextCompat.getColor(ctx, R.color.secondary_btn_bg);
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (12 * d);
        row.setPadding(pad, (int) (4 * d), pad, (int) (4 * d));
        row.setMinimumHeight((int) (52 * d));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onClick.run();
            }
        });

        // 头像 40dp（默认歌单 44dp 视觉大的一档，普通色块 40dp）
        FrameLayout avatarWrap = new FrameLayout(ctx);
        int avatarSize = (int) (40 * d);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(avatarSize, avatarSize);
        row.addView(avatarWrap, avLp);

        boolean isFav = p != null && PlaylistStore.isFavorite(p);
        // 自定义封面（详情页相册选图）：普通歌单优先显示真实封面图（解码失败回退色块）
        if (!isCreate && !isFav && p.cover != null) {
            try {
                byte[] cv = android.util.Base64.decode(p.cover, android.util.Base64.NO_WRAP);
                android.graphics.Bitmap cb =
                        android.graphics.BitmapFactory.decodeByteArray(cv, 0, cv.length);
                if (cb != null) {
                    com.google.android.material.imageview.ShapeableImageView civ =
                            new com.google.android.material.imageview.ShapeableImageView(ctx);
                    civ.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    civ.setShapeAppearanceModel(
                            com.google.android.material.shape.ShapeAppearanceModel.builder()
                                    .setAllCornerSizes(6 * d).build());
                    civ.setImageBitmap(cb);
                    avatarWrap.addView(civ, new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
                }
            } catch (Throwable ignored) {
            }
        }
        if (isCreate) {
            // 新建行：圆角浅灰底 + 官方加号图标染主题红（与其他行头像同格对齐）
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius((int) (6 * d));
            bg.setColor(cellBg);
            avatarWrap.setBackground(bg);
            ImageView plus = new ImageView(ctx);
            int plusSize = (int) (22 * d);
            FrameLayout.LayoutParams plusLp = new FrameLayout.LayoutParams(plusSize, plusSize,
                    Gravity.CENTER);
            avatarWrap.addView(plus, plusLp);
            plus.setImageResource(R.drawable.ic_wyy_add_playlist);
            plus.setColorFilter(ContextCompat.getColor(ctx, R.color.neteas_red),
                    android.graphics.PorterDuff.Mode.SRC_IN);
        } else if (isFav) {
            // 默认歌单：粉白→浅粉渐变 + 红心（与歌单页头像同款）；
            // 圆角 6dp 与其他歌单色块统一（GradientDrawable 渐变构造后补设圆角）
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFFF8DEDE, 0xFFF1B0B4});
            bg.setCornerRadius((int) (6 * d));
            avatarWrap.setBackground(bg);
            ImageView heart = new ImageView(ctx);
            int heartSize = (int) (28 * d);
            FrameLayout.LayoutParams heartLp = new FrameLayout.LayoutParams(heartSize, heartSize,
                    Gravity.CENTER);
            avatarWrap.addView(heart, heartLp);
            heart.setImageResource(R.drawable.ic_wyy_fav_music);
            heart.setColorFilter(0xFFEC4141, android.graphics.PorterDuff.Mode.SRC_IN);
        } else {
            // 普通歌单：存储色块 + 首字
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius((int) (6 * d));
            bg.setColor(p.color);
            avatarWrap.setBackground(bg);
            TextView letter = new TextView(ctx);
            letter.setTextColor(0xFFFFFFFF);
            letter.setTextSize(17);
            letter.setTypeface(null, android.graphics.Typeface.BOLD);
            letter.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams letterLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT);
            avatarWrap.addView(letter, letterLp);
            letter.setText(p.name.isEmpty() ? "♪" : p.name.substring(0, 1));
        }

        // 名称
        TextView name = new TextView(ctx);
        name.setTextSize(15);
        int nameMargin = (int) (14 * d);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = nameMargin;
        row.addView(name, nameLp);
        if (isCreate) {
            // 新建文字红：深色弹窗用夜间红 EC4141（亮），日间弹窗用主题红资源
            name.setTextColor(forceDark ? 0xFFEC4141
                    : ContextCompat.getColor(ctx, R.color.neteas_red));
            name.setTypeface(null, android.graphics.Typeface.BOLD);
        } else {
            name.setTextColor(textMain);
        }
        name.setText(label);
        return row;
    }

    /** 新建歌单并直接加入（单曲/批量统一：全部 beans 加入新歌单，
     *  完成后回调 onFinished） */
    private static void showCreateAndAdd(final Context ctx, final List<LocalMusicBean> beans,
                                         final Runnable onFinished, final boolean forceDark) {
        final EditText et = new EditText(ctx);
        et.setHint("歌单名称");
        View wrap = wrapEdit(ctx, et);
        androidx.appcompat.app.AlertDialog created = new AlertDialog.Builder(ctx, forceDark
                        ? R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark
                        : R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("新建歌单")
                .setView(wrap)
                .setPositiveButton("创建并加入",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dd, int ww) {
                                PlaylistStore.Playlist np =
                                        PlaylistStore.create(ctx, et.getText().toString());
                                addToAll(ctx, np, beans);
                                if (onFinished != null) {
                                    onFinished.run();
                                }
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
        // 遮罩同步渐变（DialogDim）
        if (ctx instanceof android.app.Activity) {
            DialogDim.attach((android.app.Activity) ctx, created);
        }
    }

    /** 把曲目列表加入目标歌单（stableKey 逐首查重；单曲与批量 Toast 文案自适应） */
    private static void addToAll(Context ctx, PlaylistStore.Playlist p,
                                 List<LocalMusicBean> beans) {
        int added = 0;
        for (LocalMusicBean bean : beans) {
            PlaylistStore.Entry e = new PlaylistStore.Entry(
                    bean.getSong(), bean.getSinger(), bean.getAlbum(),
                    bean.getDuration(), bean.getStableKey());
            if (PlaylistStore.addEntry(ctx, p.id, e)) {
                added++;
            }
        }
        int exists = beans.size() - added;
        if (beans.size() == 1) {
            // 单曲文案（与原版一致）
            Toast.makeText(ctx, added > 0 ? "已加入「" + p.name + "」" : "已在歌单中",
                    Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(ctx, "已加入「" + p.name + "」" + added + " 首"
                            + (exists > 0 ? "（" + exists + " 首已存在）" : ""),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** 输入框外边距包裹（与 MainActivity 弹窗同款视觉） */
    private static View wrapEdit(Context ctx, EditText et) {
        FrameLayout wrap = new FrameLayout(ctx);
        int pad = (int) (20 * ctx.getResources().getDisplayMetrics().density);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(et, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        return wrap;
    }
}
