package com.starlitme.musicplayer;

import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

/**
 * 在线标签匹配设置页（独立页，从设置页「标签」区进入）。
 *
 * 为什么从设置页里搬出来：原来它是设置页内的一段**折叠配置区**（点「在线标签匹配」
 * 行展开），多条源开关 + 每源地址回显挤在设置页中段；功能一多，设置页要滚很久才能
 * 看到别的区块，折叠态还额外记一份展开状态（{@code tag_match_cfg_open}）。
 * 现在改成「设置页只留一行入口 → 点进本页」，与「权限申请与使用情况说明」同款式。
 *
 * 源行不再各写一段 XML，而是按 {@link OnlineTagApi#SOURCE_DEFS} 逐条 inflate
 * {@code item_tag_source_row}：开关仍是布局里的 MaterialSwitch（保留
 * {@code android:theme=ThemeOverlay.MusicPlayer.SwitchM3}，M3 组件的色令牌不能少），
 * 只把「这是哪个源」交给代码填。加源只改 SOURCE_DEFS 一行。
 *
 * 三种形态已逐条核对，与搬走前的 XML 完全一致：
 *   - 有地址的源（iTunes/QQ音乐/网易云/Deezer/MusicBrainz/lrclib）：副标题=当前生效地址，
 *     点整行弹地址编辑；
 *   - 酷狗/酷我：SOURCE_DEFS 里地址为空（搜索+下载多域复合接口，不可自定），
 *     副标题显示「标签与歌词分域接入」；
 *   - 其余（如 MusicBrainz）：无副标题，整行收起。
 */
public class TagMatchActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tag_match);

        findViewById(R.id.tagmatch_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        final Context ctx = this;
        final LinearLayout box = findViewById(R.id.tagmatch_sources);
        final LayoutInflater li = LayoutInflater.from(this);
        for (final String[] d : OnlineTagApi.SOURCE_DEFS) {
            final String srcId = d[0];
            final String label = d[1];
            final boolean hasUrl = !d[2].isEmpty();
            final boolean bothCaps = OnlineTagApi.CAP_TAG_LRC.equals(d[3]);

            View row = li.inflate(R.layout.item_tag_source_row, box, false);
            TextView name = row.findViewById(R.id.tag_source_name);
            final TextView sub = row.findViewById(R.id.tag_source_sub);
            com.google.android.material.materialswitch.MaterialSwitch sw =
                    row.findViewById(R.id.tag_source_switch);

            name.setText(label);

            // 副标题：可配地址 → 当前生效地址；双能力源 → 说明文案；否则整行收起
            if (hasUrl) {
                sub.setText(OnlineTagApi.baseUrl(ctx, srcId));
            } else if (bothCaps) {
                sub.setText("标签与歌词分域接入");
            } else {
                sub.setVisibility(View.GONE);
            }

            sw.setChecked(getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(OnlineTagApi.keyEnabled(srcId), OnlineTagApi.defaultOn(srcId)));
            sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton buttonView,
                                             boolean isChecked) {
                    OnlineTagApi.setEnabled(ctx, srcId, isChecked);
                }
            });

            if (hasUrl) {
                // 只有可配地址的源点行才有反馈（不可配地址的源点了不弹东西，
                // 所以不给它 selectableItemBackground，免得像"点了没反应"）
                row.setBackgroundResource(getSelectableItemBackground());
                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showSourceUrlDialog(ctx, srcId, label, sub);
                    }
                });
            }
            box.addView(row);
        }
        // 开关尺寸与设置页同口径（MaterialSwitch 默认偏大，统一缩 0.8 并补平移）
        ViewScaleUtil.scaleMaterialSwitches(findViewById(android.R.id.content));
    }

    /** 取主题里的可点水波纹（等价于 XML 的 ?attr/selectableItemBackground） */
    private int getSelectableItemBackground() {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        return tv.resourceId;
    }

    /**
     * 单源地址编辑：显示当前生效地址，保存=自定义（去尾斜杠），留空/恢复默认=官方地址。
     *
     * EditText 外包一层带水平 padding 的容器：AlertDialog 的 custom 槽宽度拉满弹窗
     * 内边距，文字与下划线会顶到弹窗左右边缘（超出标题对齐线）；容器 padding 让输入
     * 文字和下划线一起与标题左对齐。（随功能从设置页原样搬来）
     */
    private void showSourceUrlDialog(final Context ctx, final String id, String label,
                                     final TextView urlTv) {
        final EditText et = new EditText(this);
        et.setSingleLine();
        et.setText(OnlineTagApi.baseUrl(ctx, id));
        et.setSelection(et.getText().length());
        et.setTextSize(14);
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(this);
        int hPad = dp(22);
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

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
