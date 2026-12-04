package com.starlitme.musicplayer;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

/**
 * 设置页：扫描过滤时长 + 重新扫描 + 主题切换 + 状态栏歌词（开关/位置/字号/颜色） + 关于。
 *
 * 不绑定服务，直接以 startService + action 的方式通知 MusicService 重扫，
 * 避免多一个绑定的生命周期负担。
 */
public class SettingsActivity extends AppCompatActivity implements View.OnClickListener {

    private EditText minDurationEt;
    private SwitchCompat followSw, darkSw, sbLrcSw;
    /** 状态栏歌词配置折叠区与箭头（退出/返回设置页时统一收起） */
    private View cfgBox, cfgArrow;
    /** 状态栏歌词四项滑杆标签（实时显示当前值） */
    private TextView sbLrcYLabel, sbLrcXLabel, sbLrcWLabel, sbLrcFLabel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        minDurationEt = findViewById(R.id.settings_et_min_duration);
        findViewById(R.id.settings_iv_back).setOnClickListener(this);
        findViewById(R.id.settings_btn_save).setOnClickListener(this);
        findViewById(R.id.settings_btn_rescan).setOnClickListener(this);
        // 回显当前过滤时长
        SharedPreferences prefs = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        int cur = prefs.getInt(MusicService.KEY_MIN_DURATION_SEC, 60);
        minDurationEt.setText(String.valueOf(cur));
        minDurationEt.setSelection(minDurationEt.getText().length());
        initThemeSwitches(prefs);
        initMixSwitch(prefs);
        initStatusBarLrc(prefs);
        initAbout();
    }

    /** 状态栏歌词：开关（无权限时回弹并直接跳授权页，无文字提示）；
     *  其余调节项折叠在“配置”行内（点按展开/收起） */
    private void initStatusBarLrc(final SharedPreferences prefs) {
        sbLrcSw = findViewById(R.id.settings_sw_sblrc);

        // 配置折叠：除开关外的调节项默认收起；展开时服务端临时显示胶囊底便于定位；
        // 退出设置页（onPause）统一收起，预览胶囊底随之消失
        cfgBox = findViewById(R.id.settings_sblrc_cfg);
        cfgArrow = findViewById(R.id.settings_sblrc_cfg_arrow);
        collapseSbLrcCfg(prefs);
        findViewById(R.id.settings_sblrc_cfg_toggle).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = cfgBox.getVisibility() != View.VISIBLE;
                cfgBox.setVisibility(show ? View.VISIBLE : View.GONE);
                cfgArrow.animate().rotation(show ? 90f : 0f).setDuration(150).start();
                prefs.edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_CFG_OPEN, show).apply();
            }
        });

        sbLrcSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (isChecked && !Settings.canDrawOverlays(SettingsActivity.this)) {
                    // 未授权：开关回弹，直接跳系统授权页（不加文字提示）
                    sbLrcSw.setChecked(false);
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                    }
                    return;
                }
                prefs.edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_ON, isChecked).apply();
                Intent it = new Intent(SettingsActivity.this, StatusBarLrcService.class);
                if (isChecked) {
                    startService(it);
                } else {
                    stopService(it);
                }
            }
        });

        // 四项滑杆标签（实时显示当前值）
        sbLrcYLabel = findViewById(R.id.settings_tv_sblrc_y_label);
        sbLrcXLabel = findViewById(R.id.settings_tv_sblrc_x_label);
        sbLrcWLabel = findViewById(R.id.settings_tv_sblrc_w_label);
        sbLrcFLabel = findViewById(R.id.settings_tv_sblrc_f_label);
        refreshSbLrcLabels(prefs);

        // 距顶部 Y
        SeekBar yBar = findViewById(R.id.settings_sb_sblrc_y);
        yBar.setProgress(prefs.getInt(StatusBarLrcService.KEY_SB_LRC_Y,
                StatusBarLrcService.DEFAULT_Y_DP));
        yBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_Y, progress).apply();
                refreshSbLrcLabels(prefs);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 左右偏移（有符号：滑杆 0~320 → -160~+160dp，负=左半屏 正=右半屏；
        // 旧存量值 0~+160 语义不变、无需迁移，只是放开左半屏）
        SeekBar xBar = findViewById(R.id.settings_sb_sblrc_x);
        int marginDp = prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                StatusBarLrcService.DEFAULT_MARGIN_X_DP);
        xBar.setProgress(Math.max(0, Math.min(320, marginDp + 160)));
        xBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X, progress - 160).apply();
                refreshSbLrcLabels(prefs);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 宽度 30%~100%（进度0~70 → 0.3~1.0）
        SeekBar wBar = findViewById(R.id.settings_sb_sblrc_width);
        wBar.setProgress((int) ((prefs.getFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                StatusBarLrcService.DEFAULT_WIDTH) - 0.3f) * 100));
        wBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                        0.3f + progress / 100f).apply();
                refreshSbLrcLabels(prefs);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 字号 10~22sp（进度0~12）
        SeekBar fBar = findViewById(R.id.settings_sb_sblrc_font);
        fBar.setProgress(prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                StatusBarLrcService.DEFAULT_FONT_SP) - 10);
        fBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_FONT, 10 + progress).apply();
                refreshSbLrcLabels(prefs);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        // 颜色候选（tag 色值随 View 走）；末位为金黄（音质徽标同款官方金）
        int[] colors = {0xFFFFFFFF, 0xFFFF3A3A, 0xFF00D0FF, 0xFF3AE06B, 0xFFFFC13A, 0xFFD3A03B};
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
    }

    /** 刷新四个滑杆标签的当前值（距顶部/左右边距/宽度/字号） */
    private void refreshSbLrcLabels(SharedPreferences prefs) {
        if (sbLrcYLabel == null) {
            return;
        }
        sbLrcYLabel.setText("距顶部（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_Y,
                StatusBarLrcService.DEFAULT_Y_DP) + "dp）");
        sbLrcXLabel.setText("左右边距（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                StatusBarLrcService.DEFAULT_MARGIN_X_DP) + "dp）");
        sbLrcWLabel.setText("宽度（" + Math.round(prefs.getFloat(StatusBarLrcService.KEY_SB_LRC_WIDTH,
                StatusBarLrcService.DEFAULT_WIDTH) * 100) + "%）");
        sbLrcFLabel.setText("字号（" + prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                StatusBarLrcService.DEFAULT_FONT_SP) + "sp）");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统授权页/桌面返回时回填：开关状态、配置区收起、滑杆与标签按最新偏好
        //（桌面拖动悬浮条也会改左右偏移，需同步）
        SharedPreferences prefs = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        collapseSbLrcCfg(prefs);
        if (sbLrcSw != null) {
            sbLrcSw.setChecked(prefs.getBoolean(StatusBarLrcService.KEY_SB_LRC_ON, false));
        }
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_y)).setProgress(prefs.getInt(
                StatusBarLrcService.KEY_SB_LRC_Y, StatusBarLrcService.DEFAULT_Y_DP));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_x)).setProgress(Math.max(0, Math.min(320,
                prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                        StatusBarLrcService.DEFAULT_MARGIN_X_DP) + 160)));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_width)).setProgress((int) ((prefs.getFloat(
                StatusBarLrcService.KEY_SB_LRC_WIDTH, StatusBarLrcService.DEFAULT_WIDTH) - 0.3f) * 100));
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_font)).setProgress(prefs.getInt(
                StatusBarLrcService.KEY_SB_LRC_FONT, StatusBarLrcService.DEFAULT_FONT_SP) - 10);
        refreshSbLrcLabels(prefs);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 退出设置页即收起配置（服务端预览胶囊底随之消失）
        collapseSbLrcCfg(getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE));
    }

    /** 收起状态栏歌词配置区（箭头复位 + 预览胶囊底状态清除） */
    private void collapseSbLrcCfg(SharedPreferences prefs) {
        if (cfgBox != null) {
            cfgBox.setVisibility(View.GONE);
        }
        if (cfgArrow != null) {
            cfgArrow.setRotation(0f);
        }
        prefs.edit().putBoolean(StatusBarLrcService.KEY_SB_LRC_CFG_OPEN, false).apply();
    }

    /** 关于区：回读 App 实际版本号（与 build.gradle 同步，无需手改）；GitHub 行点击拉起浏览器 */
    private void initAbout() {        TextView versionTv = findViewById(R.id.settings_tv_version);
        String versionName;
        try {
            versionName = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            versionName = "未知";
        }
        versionTv.setText("v" + versionName);

        // GitHub 行：与“配置”同款展开逻辑；展开后点链接才拉起浏览器
        final View githubUrl = findViewById(R.id.settings_item_github_url);
        final View githubArrow = findViewById(R.id.settings_github_arrow);
        findViewById(R.id.settings_item_github).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = githubUrl.getVisibility() != View.VISIBLE;
                githubUrl.setVisibility(show ? View.VISIBLE : View.GONE);
                githubArrow.animate().rotation(show ? 90f : 0f).setDuration(150).start();
            }
        });
        githubUrl.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/starlitme/AndroidMusicPlayer")));
                } catch (Exception e) {
                    Toast.makeText(SettingsActivity.this, "未找到可打开链接的应用", Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    /** 与其他应用同时播放（默认关）：开=播放不再请求/响应音频焦点，
     *  本应用与他应用互不打断、可同时出声；播放中切换由 MusicService 的 SP 监听即时生效 */
    private void initMixSwitch(final SharedPreferences prefs) {
        SwitchCompat mixSw = findViewById(R.id.settings_sw_mix);
        mixSw.setChecked(prefs.getBoolean(MusicService.KEY_MIX_AUDIO, false));
        mixSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(MusicService.KEY_MIX_AUDIO, isChecked).apply();
            }
        });
    }

    /** 主题双开关：跟随系统（默认开）关闭后才能手动选深浅色 */
    private void initThemeSwitches(final SharedPreferences prefs) {
        followSw = findViewById(R.id.settings_sw_follow);
        darkSw = findViewById(R.id.settings_sw_dark);
        // 先回显，再挂监听（避免初始化触发回调）
        boolean follow = prefs.getBoolean(ThemeHelper.KEY_FOLLOW_SYSTEM, true);
        followSw.setChecked(follow);
        darkSw.setEnabled(!follow);
        darkSw.setChecked(prefs.getBoolean(ThemeHelper.KEY_DARK, false));

        followSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(ThemeHelper.KEY_FOLLOW_SYSTEM, isChecked).apply();
                darkSw.setEnabled(!isChecked);
                ThemeHelper.applySaved(SettingsActivity.this); // 切换即时生效（Activity 自动重建）
            }
        });
        darkSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(ThemeHelper.KEY_DARK, isChecked).apply();
                ThemeHelper.applySaved(SettingsActivity.this);
            }
        });
    }

    @Override
    public void onClick(View view) {
        switch (view.getId()) {
            case R.id.settings_iv_back:
                goBack();
                break;
            case R.id.settings_btn_save: {
                int sec = parseSeconds();
                if (sec < 0) {
                    Toast.makeText(this, "请输入 0~99999 之间的整数", Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent intent = new Intent(this, MusicService.class);
                intent.setAction(MusicService.ACTION_RESCAN);
                intent.putExtra(MusicService.EXTRA_MIN_DURATION_SEC, sec);
                startService(intent);
                Toast.makeText(this, "已保存并重新扫描", Toast.LENGTH_SHORT).show();
                goBack();
                break;
            }
            case R.id.settings_btn_rescan: {
                Intent intent = new Intent(this, MusicService.class);
                intent.setAction(MusicService.ACTION_RESCAN);
                startService(intent);
                Toast.makeText(this, "正在重新扫描", Toast.LENGTH_SHORT).show();
                goBack();
                break;
            }
            default:
                break;
        }
    }

    /** 系统返回键/手势与标题栏返回键行为保持一致 */
    @Override
    public void onBackPressed() {
        goBack();
    }

    /** 返回：正常栈内有来源页（点进来）用 finish；后台恢复等场景栈底是设置页本身，回主页兜底 */
    private void goBack() {
        if (isTaskRoot()) {
            startActivity(new Intent(this, MainActivity.class));
        }
        finish();
    }

    /** 解析输入的秒数，非法返回 -1；空输入按默认 60 处理 */
    private int parseSeconds() {
        CharSequence text = minDurationEt.getText();
        if (TextUtils.isEmpty(text)) {
            return 60;
        }
        try {
            int v = Integer.parseInt(text.toString().trim());
            if (v < 0 || v > 99999) {
                return -1;
            }
            return v;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
