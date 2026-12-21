package com.starlitme.musicplayer;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Space;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

/**
 * 音效设置弹窗（音乐/视频共用同一套 UI、同一份设置）。
 * 入口：设置页「音效」行、视频页设置菜单「音效」项。
 *
 * 交互完全对齐「歌词字号」弹窗（NowPlayingActivity.showLrcFontDialog）：
 *  拖杆/开关改值即时生效并持久化（audiofx 链路实时重刷）、「取消」恢复
 *  进弹窗时的快照、行首与标题左对齐（布局后实测标题左缘——厂商弹窗
 *  内边距不可硬编码，量完即摘监听）；外层 ScrollView 兜底横屏矮窗，
 *  内容高出弹窗上限也能滚动。
 *
 *  两种风格（双入口背景性质不同）：
 *  - 视频页入口（darkStyle=true）：恒深弹层（Dark 主题）——视频页
 *    底恒纯黑，白色弹窗（浅色模式）与背景不搭；文字用面板同色恒浅值
 *  - 设置页入口（darkStyle=false）：日夜自适应弹层（自适应主题）
 *    —— 设置页背景随主题，与全 App 弹窗同规范；文字用主题资源色
 *
 * 效果能力由设备决定：均衡器预设随机型而异（AudioFxManager 探测），
 * 无预设可读时预设行降级为纯展示；总开关关闭时高级区整体置灰禁用但
 * 链路保留（开启秒生效）。
 */
public final class AudioFxDialog {

    private AudioFxDialog() {
    }

    /** 深色风格弹窗体文字（Dark 主题面板同源：正文 #FFF2F2F2/标题灰
     *  #FFB4B4B4，见 themes.xml 播放页弹窗定义；不随主题） */
    private static final int DARK_TEXT_MAIN = 0xFFF2F2F2;
    private static final int DARK_TEXT_SUB = 0xFFB4B4B4;

    /** 自适应风格（设置页入口）：随全 App 弹窗主题日白/夜深 */
    public static void show(final Activity host) {
        show(host, false);
    }

    /** darkStyle：视频页入口传 true（恒深弹层，页面底恒纯黑） */
    public static void show(final Activity host, final boolean darkStyle) {
        if (host == null || host.isFinishing()) {
            return;
        }
        final AudioFxManager mgr = AudioFxManager.get(host);
        // 弹窗体文字色：深色风格用面板同源恒浅值；自适应风格用主题资源
        //（日深灰/夜浅灰，随弹窗底自动适配）
        final int colorMain = darkStyle ? DARK_TEXT_MAIN
                : ContextCompat.getColor(host, R.color.white);
        final int colorSub = darkStyle ? DARK_TEXT_SUB
                : ContextCompat.getColor(host, R.color.grey_light);
        final int dialogTheme = darkStyle
                ? R.style.ThemeOverlay_MusicPlayer_AlertDialog_Dark
                : R.style.ThemeOverlay_MusicPlayer_AlertDialog;
        // 快照（取消恢复用）与当前值（实时改）分开两份
        final AudioFxManager.Settings opened = AudioFxManager.Settings.load(host);
        final AudioFxManager.Settings cur = AudioFxManager.Settings.load(host);
        final String[] presets = mgr.getPresetNames();
        final float density = host.getResources().getDisplayMetrics().density;

        // ScrollView > 竖排容器（结构同 LrcFont 弹窗，仅多一层横屏兜底）
        final ScrollView scroll = new ScrollView(host);
        final LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (22 * density), (int) (12 * density),
                (int) (22 * density), (int) (8 * density));
        scroll.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 改值即落盘并全链刷新（所有控件的统一提交口）
        final Runnable commit = new Runnable() {
            @Override
            public void run() {
                cur.save(host);
                mgr.applySettings();
            }
        };

        // —— 总开关行（48dp 行高，主文字 15sp 加粗——设置页行规格）
        LinearLayout rowMaster = new LinearLayout(host);
        rowMaster.setOrientation(LinearLayout.HORIZONTAL);
        rowMaster.setGravity(Gravity.CENTER_VERTICAL);
        rowMaster.setMinimumHeight((int) (48 * density));
        box.addView(rowMaster, matchWrap());
        rowMaster.addView(tv(host, "启用音效", 15f, colorMain, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final SwitchCompat swMaster = mkSwitch(host);
        rowMaster.addView(swMaster, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // —— 高级区：总开关关闭时整体置灰禁用（链路保留，开启即生效）
        final LinearLayout adv = new LinearLayout(host);
        adv.setOrientation(LinearLayout.VERTICAL);
        box.addView(adv, matchWrap());

        // 均衡器开关行（44dp）
        LinearLayout rowEq = new LinearLayout(host);
        rowEq.setOrientation(LinearLayout.HORIZONTAL);
        rowEq.setGravity(Gravity.CENTER_VERTICAL);
        rowEq.setMinimumHeight((int) (44 * density));
        adv.addView(rowEq, matchWrap());
        rowEq.addView(tv(host, "均衡器", 14f, colorMain, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final SwitchCompat swEq = mkSwitch(host);
        rowEq.addView(swEq, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 预设行（44dp 点击行，右侧小字显示当前预设名）
        final LinearLayout rowPreset = new LinearLayout(host);
        rowPreset.setOrientation(LinearLayout.HORIZONTAL);
        rowPreset.setGravity(Gravity.CENTER_VERTICAL);
        rowPreset.setMinimumHeight((int) (44 * density));
        TypedValue ripple = new TypedValue();
        host.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
        rowPreset.setBackgroundResource(ripple.resourceId);
        rowPreset.setPadding(0, 0, (int) (4 * density), 0);
        adv.addView(rowPreset, matchWrap());
        rowPreset.addView(tv(host, "均衡器预设", 14f, colorMain, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView presetValue = tv(host, presetLabel(presets, cur.preset),
                13f, colorSub, false);
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvLp.leftMargin = (int) (12 * density);
        rowPreset.addView(presetValue, pvLp);

        // —— 频段滑条区（机型相关，典型 5 段）：选中预设时滑条对位显示
        //  该曲线（readPresetLevels 探测读回）；拖动任意滑条即切自定义并落盘。
        //  竖向 SeekBar：横向建（170dp长×44dp高）旋转 270°，视觉底=频段起点
        final int bands = mgr.getBandCount();
        final int[] bandRange = mgr.getBandLevelRange();
        final int[] centerFreqs = mgr.getCenterFreqs();
        final SeekBar[] bandBars = new SeekBar[bands > 0 ? bands : 0];
        // 每列顶部实时 dB 值（拖动/预设对位同步刷新——主流均衡器同构：
        // 顶部当前值、中间竖向滑条叠 0dB 基准线、底部频率标签）
        final TextView[] bandValueTvs = new TextView[bands > 0 ? bands : 0];
        if (bands > 0 && bandRange != null) {
            // 初始曲线：预设模式读预设曲线，自定义读存档（无则全 0 平直）
            int[] initLevels = null;
            if (cur.preset >= 0) {
                initLevels = mgr.readPresetLevels(cur.preset);
            }
            if (initLevels == null) {
                initLevels = new int[bands];
                if (cur.preset < 0 && cur.eqBands != null) {
                    for (int b = 0; b < bands && b < cur.eqBands.length; b++) {
                        initLevels[b] = cur.eqBands[b];
                    }
                }
            }
            // 区顶说明：量程 dB
            int rangeDb = Math.round(bandRange[1] / 1000f);
            adv.addView(tv(host, "频段调节（±" + rangeDb + " dB，拖动即自定义）",
                    12f, colorSub, false), matchWrap());
            LinearLayout rowSliders = new LinearLayout(host);
            rowSliders.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rsLp = matchWrap();
            rsLp.topMargin = (int) (4 * density);
            rsLp.bottomMargin = (int) (4 * density);
            adv.addView(rowSliders, rsLp);
            for (int b = 0; b < bands; b++) {
                LinearLayout cell = new LinearLayout(host);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                LinearLayout.LayoutParams cellLp =
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                rowSliders.addView(cell, cellLp);
                // 顶部：当前 dB 值（实时刷新）
                int lv = b < initLevels.length
                        ? Math.max(bandRange[0], Math.min(bandRange[1], initLevels[b])) : 0;
                TextView valTv = tv(host, dbValText(lv), 11f, colorSub, false);
                cell.addView(valTv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                // 中部：竖向滑条容器（固定 44×170dp），滑条旋转后恰好铺满，
                // 0dB 基准线叠在视觉中线（=量程中点）
                FrameLayout barBox = new FrameLayout(host);
                LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(
                        (int) (44 * density), (int) (170 * density));
                bbLp.topMargin = (int) (4 * density);
                cell.addView(barBox, bbLp);
                View midLine = new View(host);
                midLine.setBackgroundColor(darkStyle ? 0x40FFFFFF : 0x1A000000);
                barBox.addView(midLine, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density),
                        Gravity.CENTER));
                SeekBar bar = new SeekBar(host);
                bar.setMax(Math.round((bandRange[1] - bandRange[0]) / 100f));
                bar.setProgress((lv - bandRange[0]) / 100);
                bar.setRotation(270f);
                if (darkStyle) {
                    bar.setProgressTintList(
                            android.content.res.ColorStateList.valueOf(0xFFEC4141));
                    bar.setProgressBackgroundTintList(
                            android.content.res.ColorStateList.valueOf(0x4DFFFFFF));
                    bar.setThumbTintList(
                            android.content.res.ColorStateList.valueOf(0xFFF2F2F2));
                }
                barBox.addView(bar, new FrameLayout.LayoutParams(
                        (int) (170 * density), (int) (44 * density), Gravity.CENTER));
                // 底部：频率标签
                TextView freq = tv(host, freqLabel(centerFreqs == null || b >= centerFreqs.length
                        ? 0 : centerFreqs[b]), 12f, colorSub, false);
                LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                fLp.topMargin = (int) (6 * density);
                cell.addView(freq, fLp);
                bandBars[b] = bar;
                bandValueTvs[b] = valTv;
                final int bi = b;
                bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                        if (!fromUser) {
                            return; // 程序化对位（选预设同步滑条）不算用户调节
                        }
                        // 拖动即自定义：全段落数（未动的段取当前滑条位置）
                        if (cur.eqBands == null || cur.eqBands.length != bands) {
                            cur.eqBands = new int[bands];
                        }
                        for (int k = 0; k < bands; k++) {
                            cur.eqBands[k] = bandBars[k] == null ? 0
                                    : bandRange[0] + bandBars[k].getProgress() * 100;
                        }
                        cur.preset = AudioFxManager.PRESET_CUSTOM;
                        presetValue.setText("自定义");
                        valTv.setText(dbValText(cur.eqBands[bi]));
                        commit.run();
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar seekBar) {
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar seekBar) {
                    }
                });
            }
        }

        // 对位辅助：把某曲线（预设读回/存档）同步到全部滑条与顶部 dB 值
        // （程序化 setProgress 不触发提交，不误判为用户拖动）
        final Runnable[] applyBandsToBars = new Runnable[1];
        applyBandsToBars[0] = new Runnable() {
            @Override
            public void run() {
                if (bands <= 0 || bandRange == null) {
                    return;
                }
                int[] levels = cur.preset >= 0 ? mgr.readPresetLevels(cur.preset) : cur.eqBands;
                for (int k = 0; k < bands; k++) {
                    if (bandBars[k] == null) {
                        continue;
                    }
                    int lv = levels == null || k >= levels.length
                            ? 0 : Math.max(bandRange[0], Math.min(bandRange[1], levels[k]));
                    bandBars[k].setProgress((lv - bandRange[0]) / 100);
                    if (bandValueTvs[k] != null) {
                        bandValueTvs[k].setText(dbValText(lv));
                    }
                }
            }
        };

        // 三条滑杆（低音/声场 0..100%，响度 0..10dB；标签实时刷新）
        final TextView bassLabel = tv(host, pctText("低音增强", cur.bass), 14f, colorMain, false);
        adv.addView(bassLabel, matchWrap());
        addSlider(adv, bassLabel, new SliderSink() {
            @Override
            public String label(int pct) {
                return pctText("低音增强", pct * 10);
            }

            @Override
            public void setValue(AudioFxManager.Settings s, int pct) {
                s.bass = pct * 10;
            }
        }, cur, commit, cur.bass / 10, darkStyle);

        final TextView virtLabel = tv(host, pctText("声场扩展", cur.virt), 14f, colorMain, false);
        adv.addView(virtLabel, matchWrap());
        addSlider(adv, virtLabel, new SliderSink() {
            @Override
            public String label(int pct) {
                return pctText("声场扩展", pct * 10);
            }

            @Override
            public void setValue(AudioFxManager.Settings s, int pct) {
                s.virt = pct * 10;
            }
        }, cur, commit, cur.virt / 10, darkStyle);

        final TextView loudLabel = tv(host, dbText(cur.loud), 14f, colorMain, false);
        adv.addView(loudLabel, matchWrap());
        addSlider(adv, loudLabel, new SliderSink() {
            @Override
            public String label(int pct) {
                return dbText(pct * 10);
            }

            @Override
            public void setValue(AudioFxManager.Settings s, int pct) {
                s.loud = pct * 10;
            }
        }, cur, commit, cur.loud / 10, darkStyle);

        // 尾留白，收口节奏
        int tail = (int) (4 * density);
        adv.addView(new Space(host), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, tail));

        // —— 总开关：切高级区可视/可点状态（先摆初值再挂监听——
        //  setChecked 换值会触发监听，避免打开弹窗空跑一次提交）
        swMaster.setChecked(cur.on);
        adv.setAlpha(cur.on ? 1f : 0.4f);
        setDeepEnabled(adv, cur.on);
        swMaster.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                cur.on = isChecked;
                adv.setAlpha(isChecked ? 1f : 0.4f);
                setDeepEnabled(adv, isChecked);
                commit.run();
            }
        });

        // —— 均衡器开关（预设行保持可点：关闭期间也能先选好，开了就用）
        swEq.setChecked(cur.eqOn);
        swEq.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                cur.eqOn = isChecked;
                commit.run();
            }
        });

        // —— 预设选择：单选列表弹窗（点选即生效即关闭——全 App 单选弹窗同交互）。
        //  首项固定「自定义」，其余为设备预设；选中预设 → 滑条对位显示该曲线
        rowPreset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (presets == null || presets.length == 0) {
                    return; // 本机读不到预设：行降级纯展示（滑条区仍可自定义）
                }
                java.util.List<String> items = new java.util.ArrayList<>();
                items.add("自定义");
                items.addAll(java.util.Arrays.asList(presets));
                int sel = cur.preset < 0 ? 0 : Math.min(cur.preset + 1, items.size() - 1);
                AlertDialog pick = new AlertDialog.Builder(host, dialogTheme)
                        .setTitle("均衡器预设")
                        .setSingleChoiceItems(items.toArray(new String[0]), sel,
                                new android.content.DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(android.content.DialogInterface d, int which) {
                                        if (which == 0) {
                                            cur.preset = AudioFxManager.PRESET_CUSTOM;
                                            presetValue.setText("自定义");
                                        } else {
                                            cur.preset = which - 1;
                                            presetValue.setText(presets[cur.preset]);
                                            // 存一份曲线快照（自定义切回时沿用当前视觉）
                                            int[] lv = mgr.readPresetLevels(cur.preset);
                                            if (lv != null && lv.length == bands) {
                                                cur.eqBands = lv;
                                            }
                                            if (cur.eqBands == null || cur.eqBands.length != bands) {
                                                cur.eqBands = new int[bands];
                                            }
                                        }
                                        applyBandsToBars[0].run(); // 滑条对位新曲线
                                        commit.run();
                                        d.dismiss();
                                    }
                                })
                        .setNegativeButton("取消", null)
                        .show();
                DialogDim.attach(host, pick);
            }
        });

        final AlertDialog dlg = new AlertDialog.Builder(host, dialogTheme)
                .setTitle("音效")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .setNegativeButton("取消", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        // 恢复进弹窗时的值（不保留本次调节——同 LrcFont 弹窗）
                        opened.save(host);
                        mgr.applySettings();
                    }
                })
                .show();
        DialogDim.attach(host, dlg);

        // 行首与标题左对齐：布局完成后量标题在窗内的实际左缘
        //（HyperOS 等厂商主题可能改框架内边距，硬编码不可靠），量完即摘监听
        box.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        box.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        TextView title = (TextView) dlg.findViewById(
                                androidx.appcompat.R.id.alertTitle);
                        if (title == null) {
                            return; // 拿不到标题（极端主题）：维持原内边距
                        }
                        int[] tp = new int[2];
                        int[] bp = new int[2];
                        title.getLocationOnScreen(tp);
                        box.getLocationOnScreen(bp);
                        int inset = tp[0] + title.getPaddingLeft() - bp[0];
                        if (inset >= 0 && inset != box.getPaddingLeft()) {
                            box.setPadding(inset, box.getPaddingTop(),
                                    Math.max(inset, box.getPaddingRight()),
                                    box.getPaddingBottom());
                        }
                    }
                });
    }

    // ==================== 私有构件 ====================

    /** 滑杆块的数据回路：标签文案 + 写值（0..100 进度 → 各自量纲） */
    private interface SliderSink {
        String label(int pct);

        void setValue(AudioFxManager.Settings s, int pct);
    }

    /** 标签下挂一条 100 级拉杆（同 LrcFont 弹窗的 12dp/8dp 疏密节奏），
     *  拖动实时改标签、写 cur 并提交生效。
     *  darkTint：深色弹窗下 Material 日间默认滑杆色（深灰轨道）在深底
     *  上对比不足，改挂品牌红进度 + 白点拖拽钮 + 半透白轨道 */
    private static void addSlider(final LinearLayout parent, final TextView label,
                                  final SliderSink sink, final AudioFxManager.Settings cur,
                                  final Runnable commit, int progressPct, boolean darkTint) {
        final SeekBar bar = new SeekBar(parent.getContext());
        bar.setMax(100);
        bar.setProgress(progressPct);
        if (darkTint) {
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFFEC4141));
            bar.setProgressBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(0x4DFFFFFF));
            bar.setThumbTintList(
                    android.content.res.ColorStateList.valueOf(0xFFF2F2F2));
        }
        Context ctx = parent.getContext();
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = (int) (12 * ctx.getResources().getDisplayMetrics().density);
        lp.bottomMargin = (int) (8 * ctx.getResources().getDisplayMetrics().density);
        parent.addView(bar, lp);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int pct, boolean fromUser) {
                label.setText(sink.label(pct));
                if (fromUser) {
                    sink.setValue(cur, pct);
                    commit.run();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
    }

    private static TextView tv(Context ctx, String text, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        return t;
    }

    /** 设置页同款开关：官方 MaterialSwitch（M3 令牌由局部 ThemeOverlay 提供，
     *  与设置页 16 个开关同一套配色与规格） */
    private static SwitchCompat mkSwitch(Context ctx) {
        Context themed = new androidx.appcompat.view.ContextThemeWrapper(
                ctx, R.style.ThemeOverlay_MusicPlayer_SwitchM3);
        com.google.android.material.materialswitch.MaterialSwitch sw =
                new com.google.android.material.materialswitch.MaterialSwitch(themed);
        // 与设置页同款缩放（官方 M3 默认尺寸偏大）
        sw.setScaleX(0.8f);
        sw.setScaleY(0.8f);
        return sw;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** 递归启停（含容器自身）：总开关关闭时高级区整体禁点 */
    private static void setDeepEnabled(View v, boolean en) {
        v.setEnabled(en);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                setDeepEnabled(g.getChildAt(i), en);
            }
        }
    }

    private static String presetLabel(String[] presets, int idx) {
        if (idx < 0) {
            return "自定义";
        }
        if (presets == null || presets.length == 0) {
            return "默认";
        }
        return presets[Math.max(0, Math.min(idx, presets.length - 1))];
    }

    /** 中心频率（毫赫兹）→ 频段标签：60 / 230 / 910 / 3.6k / 14k */
    private static String freqLabel(int milliHz) {
        if (milliHz <= 0) {
            return "-";
        }
        int hz = milliHz / 1000;
        if (hz >= 1000) {
            float k = hz / 1000f;
            return (k == Math.floor(k) ? String.valueOf((int) k)
                    : String.format(java.util.Locale.CHINA, "%.1f", k)) + "k";
        }
        return String.valueOf(hz);
    }

    /** 频段当前值（毫贝）→ dB 文本（一位小数，负值自然带号） */
    private static String dbValText(int mB) {
        return String.format(java.util.Locale.CHINA, "%.1f", mB / 100f);
    }

    /** 百分比标签（原始量纲 0..1000 → 0..100%） */
    private static String pctText(String name, int raw) {
        return name + "（" + (raw / 10) + "%）";
    }

    /** 响度标签（毫贝 0..1000 → 0..10dB，一位小数） */
    private static String dbText(int mB) {
        return "响度增益（" + String.format(java.util.Locale.CHINA, "%.1f", mB / 1000f) + " dB）";
    }
}
