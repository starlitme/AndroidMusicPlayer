package com.starlitme.musicplayer;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 设置页：扫描过滤时长 + 文件夹过滤 + 重新扫描 + 主题切换 + 状态栏歌词（开关/位置/字号/颜色） + 关于。
 *
 * 不绑定服务，直接以 startService + action 的方式通知 MusicService 重扫，
 * 避免多一个绑定的生命周期负担。
 */
public class SettingsActivity extends AppCompatActivity implements View.OnClickListener {

    /** 在线标签匹配折叠区展开状态 SP 键（与状态栏歌词配置折叠同存法） */
    private static final String KEY_MATCH_CFG_OPEN = "tag_match_cfg_open";

    private EditText minDurationEt;
    private SwitchCompat followSw, darkSw, sbLrcSw;
    /** 状态栏歌词配置折叠区与箭头（退出/返回设置页时统一收起） */
    private View cfgBox, cfgArrow;
    /** 状态栏歌词四项滑杆标签（实时显示当前值） */
    private TextView sbLrcYLabel, sbLrcXLabel, sbLrcWLabel, sbLrcFLabel;
    /** 音效行右侧状态小字（弹窗内拖动中就实时变——弹窗不触发页面 onResume） */
    private TextView audioFxStatus;
    /** 音效总开关变化监听：同步本页状态字（监听需持页存活期注册/反注册） */
    private final SharedPreferences.OnSharedPreferenceChangeListener fxStatusListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
                    if (AudioFxManager.KEY_FX_ON.equals(key) && audioFxStatus != null) {
                        refreshAudioFxStatus(prefs);
                    }
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        scaleMaterialSwitches(getWindow().getDecorView());
        // 返回键与标题栏返回一致（见 setupBackHandling 注释）
        setupBackHandling();
        minDurationEt = findViewById(R.id.settings_et_min_duration);
        findViewById(R.id.settings_iv_back).setOnClickListener(this);
        findViewById(R.id.settings_btn_save).setOnClickListener(this);
        findViewById(R.id.settings_btn_rescan).setOnClickListener(this);
        findViewById(R.id.settings_row_dirfilter).setOnClickListener(this);
        // 回显当前过滤时长与文件夹过滤状态
        SharedPreferences prefs = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        int cur = prefs.getInt(MusicService.KEY_MIN_DURATION_SEC, 60);
        minDurationEt.setText(String.valueOf(cur));
        minDurationEt.setSelection(minDurationEt.getText().length());
        updateDirFilterStatus();
        initThemeSwitches(prefs);
        initMixSwitch(prefs);
        initTagEditSwitch(prefs);
        initVideoPageSwitch(prefs);
        initLiquidGlassSwitch(prefs);
        initTagMatchSources(this, prefs);
        initStatusBarLrc(prefs);
        initAudioFx(prefs);
        initAbout();
    }

    /** 官方 MaterialSwitch 默认尺寸偏大（M3 规格轨道 52×32dp、滑块 32dp）：
     *  统一缩放 0.8 视觉调小。缩放围绕中心 → 右缘会内缩，布局后用实测宽
     *  把平移补偿回原右缘（右对齐的开关跟其他行右缘一致） */
    private void scaleMaterialSwitches(View root) {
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
        } else if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                scaleMaterialSwitches(g.getChildAt(i));
            }
        }
    }

    /** 音效行：点击开弹窗（与视频页设置菜单同一弹窗同一套设置） */
    private void initAudioFx(final SharedPreferences prefs) {
        audioFxStatus = findViewById(R.id.settings_tv_audiofx_status);
        refreshAudioFxStatus(prefs);
        // 弹窗拖动中实时同步状态字（弹窗不触发页面 onResume，只有监听能跟）
        prefs.registerOnSharedPreferenceChangeListener(fxStatusListener);
        findViewById(R.id.settings_row_audiofx).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                AudioFxDialog.show(SettingsActivity.this);
            }
        });
    }

    private void refreshAudioFxStatus(SharedPreferences prefs) {
        audioFxStatus.setText(prefs.getBoolean(AudioFxManager.KEY_FX_ON, false)
                ? "已启用" : "未启用");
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
        // 旧存量值 0~+160 语义不变、无需迁移，只是放开左半屏）。
        // 步进取偶：滑杆细拖不粘手，起手轻推也不易过冲
        SeekBar xBar = findViewById(R.id.settings_sb_sblrc_x);
        int marginDp = prefs.getInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X,
                StatusBarLrcService.DEFAULT_MARGIN_X_DP);
        xBar.setProgress(Math.max(0, Math.min(320, marginDp + 160)));
        xBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                // 舍入到偶数存档（单向取整：滑到哪都落到 2dp 栅格）
                int v = ((progress - 160) / 2) * 2;
                prefs.edit().putInt(StatusBarLrcService.KEY_SB_LRC_MARGIN_X, v).apply();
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

        // 字号 10~22sp（进度 0~12，滑一格变 1sp）
        SeekBar fBar = findViewById(R.id.settings_sb_sblrc_font);
        fBar.setMax(12);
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

        // 背景胶囊：开=悬浮条常驻半透明底（白背景/花色壁纸上文字更清晰）；
        // 关=仅配置展开预览时显示（定位用，保留原行为）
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
        //（位置样式只由设置页管，回填兜底外部页面改动）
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
        ((SeekBar) findViewById(R.id.settings_sb_sblrc_font)).setProgress(
                prefs.getInt(StatusBarLrcService.KEY_SB_LRC_FONT,
                        StatusBarLrcService.DEFAULT_FONT_SP) - 10);
        refreshSbLrcLabels(prefs);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 退出设置页即收起配置（服务端预览胶囊底随之消失）
        collapseSbLrcCfg(getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE));
    }

    @Override
    protected void onDestroy() {
        // 摘偏好监听防泄漏（音频 prefs 由 AudioFxManager 弹窗写入）
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(fxStatusListener);
        super.onDestroy();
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

    /** 关闭对话框，忽略"已关闭"等异常（Activity 可能已销毁） */
    private void dismissQuietly(android.app.Dialog d) {
        if (d == null) {
            return;
        }
        try {
            if (d.isShowing()) {
                d.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 发现新版本：展示版本/体积/更新说明，"前往下载"打开浏览器。
     *
     * 优先用 APK 直链（省用户一次点击），直链缺失时退回 release 页面。
     * 正文是 GitHub 上写的 Markdown，这里原样展示、不做渲染。
     */
    private void showUpdateDialog(final UpdateChecker.Result r) {
        StringBuilder msg = new StringBuilder();
        String size = UpdateChecker.readableSize(r.apkSize);
        msg.append("最新版本：").append(r.tag);
        if (!size.isEmpty()) {
            msg.append("（").append(size).append("）");
        }
        msg.append("\n\n");
        String notes = r.notes == null ? "" : r.notes.trim();
        if (notes.length() > 600) {
            notes = notes.substring(0, 600) + "…";
        }
        msg.append(notes.isEmpty() ? "（该版本未填写更新说明）" : notes);
        msg.append("\n\n将在浏览器中下载，请下载后手动安装。");

        DialogDim.attach(SettingsActivity.this, new AlertDialog.Builder(SettingsActivity.this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("发现新版本")
                .setMessage(msg.toString())
                .setPositiveButton("前往下载", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        String url = r.hasApk() ? r.apkUrl : r.pageUrl;
                        if (url == null || url.isEmpty()) {
                            Toast.makeText(SettingsActivity.this,
                                    "没有可用的下载地址", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        } catch (Exception e) {
                            Toast.makeText(SettingsActivity.this,
                                    "未找到可打开链接的应用", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("稍后", null)
                .show());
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

        // 检查更新：手动触发，读 GitHub Releases 最新发布。
        // 只做"检查 + 跳浏览器"，不在应用内下载安装——因此无需安装权限，
        // 也不受签名一致性约束。
        final String localVersion = versionName;
        final TextView updateStatus = findViewById(R.id.settings_tv_update_status);
        findViewById(R.id.settings_row_update).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                updateStatus.setText("检查中…");
                // 进度框可取消：网络不可达时最长会等约 12 秒（直连 6s + 备用 6s），
                // 没有取消入口会让人以为卡死。取消即中断请求，不再回主线程改 UI。
                // 必须用 androidx 的 AlertDialog：平台的 android.app.AlertDialog 不认
                // ThemeOverlay_MusicPlayer_AlertDialog，会退回系统默认（浅色）外观，
                // 在深色设置页上几乎看不见
                final AlertDialog progress = new AlertDialog.Builder(
                        SettingsActivity.this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                        .setTitle("检查更新")
                        .setMessage("正在获取最新版本…")
                        .setNegativeButton("取消", null)
                        .setCancelable(true)
                        .show();
                final UpdateChecker.Request req = UpdateChecker.check(localVersion,
                        new UpdateChecker.Callback() {
                    @Override
                    public void onResult(UpdateChecker.Result r) {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        dismissQuietly(progress);
                        if (!r.ok) {
                            updateStatus.setText("检查失败");
                            Toast.makeText(SettingsActivity.this,
                                    r.error == null ? "检查失败" : r.error,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (!r.newer) {
                            updateStatus.setText("已是最新");
                            Toast.makeText(SettingsActivity.this,
                                    "当前 v" + localVersion + " 已是最新版本",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        updateStatus.setText("有新版 " + r.tag);
                        showUpdateDialog(r);
                    }
                });
                progress.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(android.content.DialogInterface d) {
                        // 用户取消（或返回键关闭）：中断请求；状态文字回到可重试的样子
                        if (!req.isCancelled()) {
                            req.cancel();
                            updateStatus.setText("点击检查");
                        }
                    }
                });
            }
        });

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
                            Uri.parse(AppInfo.REPO_URL)));
                } catch (Exception e) {
                    Toast.makeText(SettingsActivity.this, "未找到可打开链接的应用", Toast.LENGTH_SHORT).show();
                }
            }
        });

        // Gitee 行：与 GitHub 行同款展开逻辑（国内镜像地址）
        final View giteeUrl = findViewById(R.id.settings_item_gitee_url);
        final View giteeArrow = findViewById(R.id.settings_gitee_arrow);
        findViewById(R.id.settings_item_gitee).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = giteeUrl.getVisibility() != View.VISIBLE;
                giteeUrl.setVisibility(show ? View.VISIBLE : View.GONE);
                giteeArrow.animate().rotation(show ? 90f : 0f).setDuration(150).start();
            }
        });
        giteeUrl.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse(AppInfo.REPO_URL_GITEE)));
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

    /** 音乐标签入口（默认关）：控制歌曲三点菜单里“音乐标签”项的显示。
     *  编辑写入音频文件本身，首次保存时引导授权音乐目录（SAF）。
     *  设置项措辞与菜单项同名（原“歌曲信息编辑入口”，2026-12 排布优化时改） */
    private void initTagEditSwitch(final SharedPreferences prefs) {
        SwitchCompat tagSw = findViewById(R.id.settings_sw_tagedit);
        tagSw.setChecked(prefs.getBoolean(MusicService.KEY_TAG_EDIT_ENABLED, false));
        tagSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(MusicService.KEY_TAG_EDIT_ENABLED, isChecked).apply();
            }
        });
    }

    /** 视频页开关（默认关）：控制主页底栏「片库」Tab 的显隐（读本地视频、
     *  独立播放页；关闭即回两 Tab 现状）。MainActivity.onResume 读取即时生效 */
    private void initVideoPageSwitch(final SharedPreferences prefs) {
        SwitchCompat vpSw = findViewById(R.id.settings_sw_videopage);
        vpSw.setChecked(prefs.getBoolean(MusicService.KEY_VIDEO_PAGE_ENABLED, false));
        vpSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(MusicService.KEY_VIDEO_PAGE_ENABLED, isChecked).apply();
            }
        });
    }

    /** 液态玻璃开关（默认关）：迷你栏/TAB 栏胶囊换半透明磨砂玻璃底
     *  （半透明白+白边高光，跟随日夜主题色）。MainActivity.onResume 读取应用 */
    private void initLiquidGlassSwitch(final SharedPreferences prefs) {
        SwitchCompat lgSw = findViewById(R.id.settings_sw_liquid_glass);
        lgSw.setChecked(prefs.getBoolean(MusicService.KEY_LIQUID_GLASS, false));
        lgSw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean(MusicService.KEY_LIQUID_GLASS, isChecked).apply();
            }
        });
    }

    /** 在线标签匹配（含歌词，标签与歌词共用源）：折叠配置区（同状态栏歌词
     *  的配置折叠模式）+ 七源开关。可配地址的源点行弹地址编辑
     *  （地址空串=恢复默认；副标题实时回显当前生效地址）；
     *  酷狗/酷我为多域复合接口不提供地址配置 */
    private void initTagMatchSources(final Context ctx, final SharedPreferences prefs) {
        // 折叠区状态恢复（默认收起）与切换（箭头与状态栏歌词同款转 90°）
        final View cfgBox = findViewById(R.id.settings_match_cfg);
        final ImageView cfgArrow = findViewById(R.id.settings_match_cfg_arrow);
        boolean cfgOpen = prefs.getBoolean(KEY_MATCH_CFG_OPEN, false);
        cfgBox.setVisibility(cfgOpen ? View.VISIBLE : View.GONE);
        cfgArrow.setRotation(cfgOpen ? 90f : 0f);
        findViewById(R.id.settings_match_cfg_toggle).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = cfgBox.getVisibility() != View.VISIBLE;
                cfgBox.setVisibility(show ? View.VISIBLE : View.GONE);
                cfgArrow.animate().rotation(show ? 90f : 0f).setDuration(150).start();
                prefs.edit().putBoolean(KEY_MATCH_CFG_OPEN, show).apply();
            }
        });
        // 八源开关：行/开关/地址控件 id 均按 settings_{row|sw|tv}_match_<源id> 规约
        for (final String[] d : OnlineTagApi.SOURCE_DEFS) {
            final String id = d[0];
            final String label = d[1];
            final boolean hasUrl = !d[2].isEmpty();
            int swId = getResId("settings_sw_match_" + id);
            SwitchCompat sw = findViewById(swId);
            sw.setChecked(prefs.getBoolean(OnlineTagApi.keyEnabled(id),
                    OnlineTagApi.defaultOn(id)));
            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    OnlineTagApi.setEnabled(ctx, id, isChecked);
                }
            });
            if (hasUrl) {
                // 可配地址源：副标题回显当前地址，行主体点击弹地址编辑
                final TextView urlTv = findViewById(getResId("settings_tv_match_" + id + "_url"));
                urlTv.setText(OnlineTagApi.baseUrl(ctx, id));
                findViewById(getResId("settings_row_match_" + id))
                        .setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                showMatchSrcUrlDialog(ctx, id, label, urlTv);
                            }
                        });
            }
        }
    }

    /** 由资源名查 id（七源控件 id 按 settings_*_match_<源id> 规约生成，
     *  循环注册用；查不到抛异常暴露配置错误） */
    private int getResId(String name) {
        int id = getResources().getIdentifier(name, "id", getPackageName());
        if (id == 0) {
            throw new IllegalStateException("missing view id: " + name);
        }
        return id;
    }

    /** 单源地址编辑：显示当前生效地址，保存=自定义（去尾斜杠），空串/恢复默认=官方地址。
     *  EditText 外包一层带水平 padding 的容器：AlertDialog 的 custom 槽宽度
     *  拉满弹窗内边距，文字与下划线会顶到弹窗左右边缘（超出标题对齐线）；
     *  容器 padding 让输入文字和下划线一起与标题左对齐 */
    private void showMatchSrcUrlDialog(final Context ctx, final String id, String label,
                                       final TextView urlTv) {
        final EditText et = new EditText(this);
        et.setSingleLine();
        et.setText(OnlineTagApi.baseUrl(ctx, id));
        et.setSelection(et.getText().length());
        et.setTextSize(14);
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(this);
        int hPad = (int) (22 * getResources().getDisplayMetrics().density);
        wrap.setPadding(hPad, 0, hPad, 0);
        wrap.addView(et, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        DialogDim.attach(this, new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle(label + " 地址")
                .setMessage("自定义源地址需带 https:// 前缀；留空恢复默认")
                .setView(wrap)
                .setPositiveButton("保存", (d, w) -> {
                    OnlineTagApi.setUrl(ctx, id, et.getText().toString());
                    if (urlTv != null) {
                        urlTv.setText(OnlineTagApi.baseUrl(ctx, id));
                    }
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("恢复默认", (d, w) -> {
                    OnlineTagApi.setUrl(ctx, id, "");
                    if (urlTv != null) {
                        urlTv.setText(OnlineTagApi.baseUrl(ctx, id));
                    }
                    Toast.makeText(this, "已恢复默认地址", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show());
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
                Toast.makeText(this, "已保存并扫描", Toast.LENGTH_SHORT).show();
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
            case R.id.settings_row_dirfilter:
                showDirFilterDialog();
                break;
            default:
                break;
        }
    }

    /** 系统返回键/手势与标题栏返回键行为保持一致（OnBackPressedCallback；
     *  targetSdk 33+ 预测性返回下废弃的 onBackPressed 不再回调） */
    private void setupBackHandling() {
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                goBack();
            }
        });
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

    // ==================== 文件夹过滤 ====================

    /** 入口行右侧状态小字：无隐藏目录=全部显示；有=已隐藏 N 个 */
    private void updateDirFilterStatus() {
        Set<String> excluded = getExcludedDirs();
        TextView tv = findViewById(R.id.settings_tv_dirfilter_status);
        if (tv != null) {
            tv.setText(excluded.isEmpty() ? "全部显示" : "已隐藏 " + excluded.size() + " 个");
        }
    }

    /** 当前已隐藏的目录集合（SP 只读副本） */
    private Set<String> getExcludedDirs() {
        return getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getStringSet(MusicService.KEY_EXCLUDED_DIRS, new HashSet<String>());
    }

    /** 含音乐的目录聚合（[绝对路径, 歌曲数]）：时长口径与歌曲列表一致，按歌曲数降序 */
    private List<Map.Entry<String, Integer>> aggregateMediaDirs() {
        Map<String, Integer> counts = new HashMap<>();
        int minMs = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getInt(MusicService.KEY_MIN_DURATION_SEC, 60) * 1000;
        try {
            Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.DURATION},
                    MediaStore.Audio.Media.DURATION + " >= ?",
                    new String[]{String.valueOf(minMs)}, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String p = c.getString(0);
                    if (p == null) {
                        continue;
                    }
                    int slash = p.lastIndexOf('/');
                    if (slash <= 0) {
                        continue;
                    }
                    String dir = p.substring(0, slash);
                    Integer old = counts.get(dir);
                    counts.put(dir, old == null ? 1 : old + 1);
                }
                c.close();
            }
        } catch (Exception ignored) {
        }
        List<Map.Entry<String, Integer>> list = new ArrayList<>(counts.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                // 歌曲数降序；同数量按路径排序稳定输出
                int cmp = b.getValue().compareTo(a.getValue());
                return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
            }
        });
        return list;
    }

    /** 文件夹多选对话框：勾选=显示，未勾选=隐藏（含子目录）；保存后立刻重扫生效 */
    private void showDirFilterDialog() {
        final List<Map.Entry<String, Integer>> dirs = aggregateMediaDirs();
        if (dirs.isEmpty()) {
            Toast.makeText(this, "媒体库中没有音频文件", Toast.LENGTH_SHORT).show();
            return;
        }
        // 工作副本：未勾选（将隐藏）的目录集合；retainAll 清洗已从媒体库消失的
        // 幽灵目录（文件夹删除后 SP 残留会永久隐藏其下歌曲且列表里无法再勾选）
        final Set<String> excludedNow = new HashSet<>(getExcludedDirs());
        Set<String> liveDirs = new HashSet<>();
        for (Map.Entry<String, Integer> e : dirs) {
            liveDirs.add(e.getKey());
        }
        excludedNow.retainAll(liveDirs);
        final LayoutInflater inflater = LayoutInflater.from(this);

        BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return dirs.size();
            }

            @Override
            public Object getItem(int position) {
                return dirs.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = inflater.inflate(R.layout.item_dir_filter, parent, false);
                }
                final Map.Entry<String, Integer> e = dirs.get(position);
                String dir = e.getKey();
                int slash = dir.lastIndexOf('/');
                ((TextView) convertView.findViewById(R.id.item_dir_name))
                        .setText(slash >= 0 ? dir.substring(slash + 1) : dir);
                ((TextView) convertView.findViewById(R.id.item_dir_path)).setText(dir);
                ((TextView) convertView.findViewById(R.id.item_dir_count))
                        .setText(e.getValue() + " 首");
                CheckBox cb = convertView.findViewById(R.id.item_dir_checkbox);
                cb.setChecked(!excludedNow.contains(dir));
                return convertView;
            }
        };

        ListView lv = new ListView(this);
        // 列表高度：屏高 55%（文件夹几十个时给足可视行数）。注意在此设
        // LayoutParams 无效——AlertDialog 的 custom 槽 addView 时会强制替换成
        // MATCH_PARENT/MATCH_PARENT（自带 lp 直接被丢），ListView 在 wrap 测量
        // 链下按内容全量展开：文件夹少=一两行迷你窗、多=撑爆窗体（按钮被
        // 挤出屏幕、列表全展开无需滚动）。真正生效的固定高度在 show() 后写回
        int lvHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
        // 表头：全选框（勾=全选显示/取消勾=全不选）+「文件夹/歌曲数量」列表题。
        // 全选框用 onClick 而非 onCheckedChange——行内勾选联动回写表头状态时
        // setChecked 不会误触 onClick，无监听环
        View header = inflater.inflate(R.layout.header_dir_filter, lv, false);
        final CheckBox headerCb = header.findViewById(R.id.header_dir_checkbox);
        headerCb.setChecked(excludedNow.isEmpty());
        headerCb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (headerCb.isChecked()) {
                    excludedNow.clear(); // 勾选：全部显示
                } else {
                    for (Map.Entry<String, Integer> e : dirs) {
                        excludedNow.add(e.getKey()); // 取消勾选：全部隐藏
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });
        lv.addHeaderView(header, null, false);
        lv.setAdapter(adapter);
        // 点整行切换勾选（CheckBox 设为不可点击，避免双重切换）；联动表头全选框状态。
        // position 含表头（表头=0、首行数据=1），换算回数据索引须先减去 header 数
        lv.setOnItemClickListener((parent, view, position, id) -> {
            int dataPos = position - lv.getHeaderViewsCount();
            if (dataPos < 0 || dataPos >= dirs.size()) {
                return; // 表头行（addHeaderView data 参数为 false，正常不会进来，防御）
            }
            String dir = dirs.get(dataPos).getKey();
            if (excludedNow.contains(dir)) {
                excludedNow.remove(dir);
            } else {
                excludedNow.add(dir);
            }
            headerCb.setChecked(excludedNow.isEmpty()); // 全显示才亮勾；部分/全不选都不亮
            adapter.notifyDataSetChanged();
        });

        AlertDialog dlg = new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("文件夹过滤")
                .setMessage("勾选要显示的文件夹，未勾选的（含子目录）将从歌曲列表隐藏")
                .setView(lv)
                // 按钮排布与重命名歌单弹窗同款（系统惯例）：取消 negative 居左、
                // 保存 positive 居右；positive 点击即 dismiss，与“保存完关闭”语义吻合
                .setPositiveButton("保存", (dialog, which) -> {
                    // 保存排除集合（新建集合，不持 SP 内部引用）
                    getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                            .edit().putStringSet(MusicService.KEY_EXCLUDED_DIRS,
                                    new HashSet<>(excludedNow)).apply();
                    updateDirFilterStatus();
                    Intent intent = new Intent(SettingsActivity.this, MusicService.class);
                    intent.setAction(MusicService.ACTION_RESCAN);
                    startService(intent);
                    Toast.makeText(SettingsActivity.this, "已保存并扫描", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
        // 遮罩同步渐变（DialogDim：卡片淡入淡出与背后遮罩同步，过渡自然）
        DialogDim.attach(this, dlg);
        // 列表固定高度写回：show() 后 custom 槽 addView 已完成，此时
        // setLayoutParams 触发重新测量必然生效——高度恒定 55% 屏高不随条目
        // 数量变化，条目多时列表内部滚动（按钮始终在屏幕内）
        ViewGroup.LayoutParams lvLp = lv.getLayoutParams();
        lvLp.height = lvHeight;
        lv.setLayoutParams(lvLp);
        // 按钮内缩：样式里的 margin 会被按钮栏 addView 重置（上一版零变化的原因），
        // show() 之后按钮已入容器，代码直改 MarginLayoutParams 必生效——
        // 保存（positive 靠右）右内缩，取消（negative 靠左）左内缩，24dp
        final int insetPx = (int) (24 * getResources().getDisplayMetrics().density);
        android.widget.Button saveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (saveBtn != null && saveBtn.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) saveBtn.getLayoutParams();
            lp.rightMargin = Math.max(lp.rightMargin, insetPx);
            saveBtn.setLayoutParams(lp);
        }
        android.widget.Button cancelBtn = dlg.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (cancelBtn != null && cancelBtn.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) cancelBtn.getLayoutParams();
            lp.leftMargin = Math.max(lp.leftMargin, insetPx);
            cancelBtn.setLayoutParams(lp);
        }
    }
}
