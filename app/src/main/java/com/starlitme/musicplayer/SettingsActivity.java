package com.starlitme.musicplayer;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

/**
 * 设置页：扫描过滤时长 + 重新扫描 + 主题切换 + 关于（版本/作者/GitHub）。
 *
 * 不绑定服务，直接以 startService + action 的方式通知 MusicService 重扫，
 * 避免多一个绑定的生命周期负担。
 */
public class SettingsActivity extends AppCompatActivity implements View.OnClickListener {

    private EditText minDurationEt;
    private SwitchCompat followSw, darkSw;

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
        initAbout();
    }

    /** 关于区：回读 App 实际版本号（与 build.gradle 同步，无需手改）；GitHub 行点击拉起浏览器 */
    private void initAbout() {
        TextView versionTv = findViewById(R.id.settings_tv_version);
        String versionName;
        try {
            versionName = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            versionName = "未知";
        }
        versionTv.setText("v" + versionName);

        findViewById(R.id.settings_item_github).setOnClickListener(new View.OnClickListener() {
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
