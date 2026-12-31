package com.starlitme.musicplayer;

import android.os.Bundle;
import android.view.View;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import android.content.SharedPreferences;
import android.widget.CompoundButton;

/**
 * 状态栏歌词设置页（独立页，从设置页「状态栏歌词」区进入）。
 *
 * 为什么从设置页搬出来：原来除「启用」开关外的全部调节项（位置/宽度/字号/颜色/胶囊）
 * 都塞在设置页内的一段**折叠配置区**里，还额外维护一份展开状态
 * （{@code sb_lrc_cfg_open}）。功能一多，设置页要滚很久；折叠态的展开/收起还要在
 * onResume/onPause 里反复同步。现在本页**本身就是那个"展开态"**，没有收起逻辑。
 *
 * 关键行为保留：{@code StatusBarLrcService} 会读 {@code KEY_SB_LRC_CFG_OPEN}，
 * 为真时让悬浮歌词显示半透明胶囊底——原先是「把配置区展开」时用于定位，现在改成
 * **进本页期间**为真、离开即复位，这样拖滑杆时能实时看到歌词位置与底色预览。
 */
public class StatusBarLrcActivity extends AppCompatActivity {

    private TextView yLabel, xLabel, wLabel, fLabel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_sb_lrc);
        // 开关尺寸与设置页同口径（MaterialSwitch 默认偏大，统一缩 0.8 并补平移）
        ViewScaleUtil.scaleMaterialSwitches(findViewById(android.R.id.content));

        findViewById(R.id.sblrc_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        final SharedPreferences prefs =
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);

        // 四项滑杆标签（实时显示当前值）
        yLabel = findViewById(R.id.settings_tv_sblrc_y_label);
        xLabel = findViewById(R.id.settings_tv_sblrc_x_label);
        wLabel = findViewById(R.id.settings_tv_sblrc_w_label);
        fLabel = findViewById(R.id.settings_tv_sblrc_f_label);
        refreshLabels(prefs);

        // 距顶部 Y
        SeekBar yBar = findViewById(R.id.settings_sb_sblrc_y);
        yBar.setProgress(prefs.getInt(StatusBarLrcService.KEY_SB_LRC_Y,
                StatusBarLrcService.DEFAULT_Y_DP));
        yBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_Y, progress).apply();
                refreshLabels(prefs);
            }
        });

        // 左右偏移（有符号：滑杆 0~320 → -160~+160dp，负=左半屏 正=右半屏；
        // 旧存量值 0~+160 语义不变、无需迁移，只是放开左半屏）。
        // 步进取偶：滑杆细拖不粘手，起手轻推也不易过冲
        SeekBar xBar = findViewById(R.id.settings_sb_sblrc_x);
        int marginDp = prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                StatusBarLrcService.DEFAULT_MARGIN_X_DP);
        xBar.setProgress(Math.max(0, Math.min(320, marginDp + 160)));
        xBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                // 舍入到偶数存档（单向取整：滑到哪都落到 2dp 栅格）
                int v = ((progress - 160) / 2) * 2;
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X, v).apply();
                refreshLabels(prefs);
            }
        });

        // 宽度 30%~100%（进度0~70 → 0.3~1.0）
        SeekBar wBar = findViewById(R.id.settings_sb_sblrc_width);
        wBar.setProgress((int) ((prefs.getFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                StatusBarLrcService.DEFAULT_WIDTH) - 0.3f) * 100));
        wBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                        0.3f + progress / 100f).apply();
                refreshLabels(prefs);
            }
        });

        // 字号 10~22sp（进度 0~12，滑一格变 1sp）
        SeekBar fBar = findViewById(R.id.settings_sb_sblrc_font);
        fBar.setMax(12);
        fBar.setProgress(prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                StatusBarLrcService.DEFAULT_FONT_SP) - 10);
        fBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_FONT, 10 + progress).apply();
                refreshLabels(prefs);
            }
        });

        // 颜色候选（tag 色值随 View 走）：整体降亮柔化版（无阴影后避免过曝），
        // 末位仍为金黄（音质徽标同款官方金）；原亮黄位改紫
        int[] colors = {0xFFE0E0E0, 0xFFE8857F, 0xFF64B5D6, 0xFF7BC496, 0xFF9575CD, 0xFFD3A03B};
        android.view.ViewGroup colorRow = findViewById(R.id.settings_colors_sblrc);
        for (int i = 0; i < colorRow.getChildCount(); i++) {
            final int c = colors[i];
            colorRow.getChildAt(i).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_COLOR, c).apply();
                }
            });
        }

        // 背景胶囊：开=悬浮条常驻半透明底（浅色壁纸/白色内容上文字更清晰）；
        // 关=仅在本页预览时显示（定位用，保留原行为）
        SwitchCompat pillSw = findViewById(R.id.settings_sw_sblrc_pill);
        pillSw.setChecked(prefs.getBoolean(StatusBarLrcService.KEY_SB_LRC_PILL, false));
        pillSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_PILL, isChecked).apply();
            }
        });
    }

    /** 刷新四个滑杆标签的当前值（距顶部/左右边距/宽度/字号） */
    private void refreshLabels(SharedPreferences prefs) {
        if (yLabel == null) {
            return;
        }
        yLabel.setText("距顶部（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_Y,
                StatusBarLrcService.DEFAULT_Y_DP) + "dp）");
        xLabel.setText("左右边距（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                StatusBarLrcService.DEFAULT_MARGIN_X_DP) + "dp）");
        wLabel.setText("宽度（" + Math.round(prefs.getFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                StatusBarLrcService.DEFAULT_WIDTH) * 100) + "%）");
        fLabel.setText("字号（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                StatusBarLrcService.DEFAULT_FONT_SP) + "sp）");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 进本页 = 原来的"配置已展开"：让悬浮歌词显示胶囊底便于定位与调样式
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_CFG_OPEN, true).apply();
        // 回填（位置样式只由本页管，兜底外部改动/进程重建）
        SharedPreferences prefs = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_y)).setProgress(prefs.getInt(
                StatusBarLrcService.KEY_SB_LRC_Y, StatusBarLrcService.DEFAULT_Y_DP));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_x)).setProgress(Math.max(0, Math.min(320,
                prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                        StatusBarLrcService.DEFAULT_MARGIN_X_DP) + 160)));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_width)).setProgress((int) ((prefs.getFloat(
                StatusBarLrcService.KEY_SB_LRC_WIDTH, StatusBarLrcService.DEFAULT_WIDTH) - 0.3f) * 100));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_font)).setProgress(
                prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                        StatusBarLrcService.DEFAULT_FONT_SP) - 10);
        refreshLabels(prefs);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 离开本页即复位：预览胶囊底随之消失（与原「退出设置页统一收起」一致）
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_CFG_OPEN, false).apply();
    }

    /** 只关心进度变化的 SeekBar 监听：省掉两个空实现（四项参数都一样） */
    private abstract static class SimpleSeekListener
            implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }
}
