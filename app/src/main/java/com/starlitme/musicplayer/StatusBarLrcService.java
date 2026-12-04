package com.starlitme.musicplayer;

import android.annotation.SuppressLint;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.text.Layout;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 状态栏歌词悬浮窗服务：
 * - 监听 MusicService 的 ACTION_STATUSBAR_LRC 广播（当前歌词行 + 显/隐）：
 *   播放中显示当前句（前奏等空句显示♪占位），暂停/停止隐藏悬浮条；
 * - 启动时主动发 ACTION_STATUSBAR_LRC_QUERY 查询当前状态（应答即一条
 *   STATUSBAR_LRC 广播），避免播放中开开关要空窗到下一句歌词变化才显示；
 * - 位置（上下/左右边距/宽度比例）、字号、颜色从 SharedPreferences 读，设置页可调；
 * - 超长句跑马灯：文本超宽才滚动（短句居中静止），超宽句锤定行首向左滚动，换句重滚；
 * - 拖动悬浮条可直接调整左右位置（实时持久化、无任何提示）；
 * - 粗体 + 透明背景 + 文字阴影；设置页「配置」展开或拖动悬浮条时进入预览模式：显示半透明
 *   胶囊底，未播放时再挂占位歌词提供位置参考（播放中用真实当前句）；
 * - 无权限（SYSTEM_ALERT_WINDOW）时设置页不会启动本服务。
 *
 * 生命周期：开关打开→startService；开关关闭→stopService；播放停止仅隐藏
 * 悬浮条，服务保留待下次播放（MusicService 播放时也会兜底拉起本服务）。
 */
public class StatusBarLrcService extends Service {

    /** 配置键（与设置页约定） */
    public static final String KEY_SB_LRC_ON = MusicService.KEY_STATUSBAR_LRC;
    public static final String KEY_SB_LRC_Y = "sb_lrc_y";            // 顶部位置 dp
    public static final String KEY_SB_LRC_MARGIN_X = "sb_lrc_margin_x"; // 相对屏幕中心的水平偏移 dp（负=左 正=右）
    public static final String KEY_SB_LRC_WIDTH = "sb_lrc_width";    // 宽度占屏比 0.3~1.0
    public static final String KEY_SB_LRC_FONT = "sb_lrc_font";      // 字号 sp
    public static final String KEY_SB_LRC_COLOR = "sb_lrc_color";    // 颜色 int
    public static final int DEFAULT_Y_DP = 4;
    public static final int DEFAULT_MARGIN_X_DP = 16;
    public static final float DEFAULT_WIDTH = 0.8f;
    public static final int DEFAULT_FONT_SP = 13;
    public static final int DEFAULT_COLOR = 0xFFFFFFFF;
    /** 设置页「配置」是否展开（展开=预览模式，悬浮条显示胶囊底便于定位） */
    public static final String KEY_SB_LRC_CFG_OPEN = "sb_lrc_cfg_open";

    private WindowManager windowManager;
    private TextView lrcText;
    private boolean added = false;
    /** 正在拖动悬浮条（拖动期间临时显示胶囊底便于定位） */
    private boolean draggingBar = false;
    /** 播放中（最近一次广播的显隐态）：未播放时预览用占位歌词代替 */
    private boolean playingVisible = false;
    /** 预览期间因未播放而挂上的占位歌词 */
    private boolean placeholderShown = false;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
                    if (KEY_SB_LRC_CFG_OPEN.equals(key)) {
                        applyPreview();
                    } else if (KEY_SB_LRC_Y.equals(key) || KEY_SB_LRC_MARGIN_X.equals(key)
                            || KEY_SB_LRC_WIDTH.equals(key) || KEY_SB_LRC_FONT.equals(key)
                            || KEY_SB_LRC_COLOR.equals(key)) {
                        applyStyle();
                    }
                }
            };

    private final BroadcastReceiver lrcReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (MusicService.ACTION_STATUSBAR_LRC.equals(intent.getAction()) && lrcText != null) {
                // visible=true 显示当前句（空句显示♪占位），false 隐藏悬浮条
                boolean visible = intent.getBooleanExtra(MusicService.EXTRA_LRC_VISIBLE, false);
                if (visible) {
                    playingVisible = true;
                    placeholderShown = false; // 真实歌词接管，不再属于占位态
                    String text = intent.getStringExtra(MusicService.EXTRA_LRC_TEXT);
                    lrcText.setText(text == null || text.isEmpty() ? "♪" : text);
                    lrcText.setVisibility(View.VISIBLE);
                    scheduleGravityCheck(); // 换句后重测超宽并重滚跑马灯
                } else {
                    playingVisible = false;
                    lrcText.setVisibility(View.GONE);
                    applyPreview(); // 预览中：未播放也要有占位参考
                }
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 双重防御：无悬浮窗权限时直接不挂窗，避免 BadTokenException
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return;
        }
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        addOverlayView();
        // 自定义 action 的接收器：targetSdk 34+ 在 Android 14+ 上必须显式声明
        // RECEIVER_NOT_EXPORTED（仅本 App 可投递），否则注册时直接 SecurityException
        IntentFilter f = new IntentFilter(MusicService.ACTION_STATUSBAR_LRC);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(lrcReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(lrcReceiver, f);
        }
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(prefListener);
        // 注册完接收器再发查询，应答不会漏收；应答会把“当前句+显隐”立即对齐
        Intent q = new Intent(MusicService.ACTION_STATUSBAR_LRC_QUERY);
        q.setPackage(getPackageName());
        sendBroadcast(q);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void addOverlayView() {
        lrcText = new TextView(this);
        lrcText.setGravity(Gravity.CENTER);
        lrcText.setSingleLine(true);
        // 超长句跑马灯：文本超宽才滚动，短句不受影响；悬浮窗拿不到窗口焦点，
        // 用选中态驱动滚动（换句后由 gravityCheck 开关一次选中态，从行头重滚）
        lrcText.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        lrcText.setMarqueeRepeatLimit(-1); // 无限循环
        lrcText.setSelected(true);
        lrcText.setTypeface(Typeface.DEFAULT_BOLD); // 粗体：小字号下确定可见的加粗
        // 透明背景：靠文字阴影保证任何壁纸/内容之上可读
        lrcText.setShadowLayer(3f, 0f, 1f, 0x99000000);
        lrcText.setPadding((int) dp(10), (int) dp(2), (int) dp(10), (int) dp(2));
        // 挂窗即应用已保存的字号/颜色（否则先按 TextView 默认 14sp 显示，
        // 首次改设置时会肉眼可见地跳变），并按预览状态初始化胶囊底
        // 初始隐藏：等 MusicService 的显/隐广播（启动时的查询应答会立即对齐）；
        // 预览模式（配置展开）下 applyPreview 会以占位歌词显示
        lrcText.setVisibility(View.GONE);
        applyTextStyle();
        applyPreview();

        // 首次挂窗即用完整样式参数：否则默认 MATCH_PARENT 造成全屏窗口、文字居中显示，
        // 要点一下/拖动才收缩归位（已修的 bug）
        final WindowManager.LayoutParams lp = styledParams();
        lrcText.setOnTouchListener(new View.OnTouchListener() {
            float downX;
            int downMargin;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downMargin = currentMarginX();
                        draggingBar = true;
                        applyPreview();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                    case MotionEvent.ACTION_UP: {
                        // 拖动换算成相对屏幕中心的水平偏移（CENTER_HORIZONTAL 下
                        // x 正=右/负=左），钳制 ±半屏宽保证文字始终可见
                        int delta = (int) ((e.getRawX() - downX) / dp(1));
                        int halfDp = (int) (getResources().getDisplayMetrics().widthPixels / 2 / dp(1));
                        int margin = clamp(downMargin + delta, -halfDp, halfDp);
                        if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                            SharedPreferences p = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
                            p.edit().putInt(KEY_SB_LRC_MARGIN_X, margin).apply();
                            applyStyle();
                        } else {
                            draggingBar = false;
                            applyPreview();
                        }
                        return true;
                    }
                    default:
                        return false;
                }
            }
        });
        windowManager.addView(lrcText, lp);
        added = true;
        scheduleGravityCheck(); // 挂窗后首页走一次超宽检测（含预览占位场景）
    }

    private WindowManager.LayoutParams buildParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                // HyperOS 会把三方悬浮窗的窗口框硬钳在状态栏（本机 135px）之下，
                // 单用 LAYOUT_IN_SCREEN 不够；配合 NO_LIMITS 才能顶开钳制，
                // y=0 即屏幕物理顶，胶囊可压进状态栏区域（实测生效）
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        // 挖孔屏：允许窗口延伸进挖孔/状态栏区域（本机状态栏因挖孔加高到 135px）
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        return lp;
    }

    /** 按当前配置生成完整窗口参数（挂窗与改样式共用，杜绝默认 MATCH_PARENT 全屏窗口） */
    private WindowManager.LayoutParams styledParams() {
        SharedPreferences p = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        float density = getResources().getDisplayMetrics().density;
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        WindowManager.LayoutParams lp = buildParams();
        lp.width = (int) (screenWidth * p.getFloat(KEY_SB_LRC_WIDTH, DEFAULT_WIDTH));
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.y = (int) (p.getInt(KEY_SB_LRC_Y, DEFAULT_Y_DP) * density);
        // x = 相对屏幕中心的水平偏移（负=左半屏、正=右半屏）
        lp.x = (int) (p.getInt(KEY_SB_LRC_MARGIN_X, DEFAULT_MARGIN_X_DP) * density);
        return lp;
    }

    /** 依配置重算尺寸/位置/字号/颜色（设置页改动即时生效） */
    private void applyStyle() {
        if (lrcText == null || !added) {
            return;
        }
        SharedPreferences p = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        windowManager.updateViewLayout(lrcText, styledParams());
        applyTextStyle();
    }

    /** 应用保存的字号/颜色（挂窗时与调节时共用，杜绝先默认后跳变） */
    private void applyTextStyle() {
        SharedPreferences p = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE);
        lrcText.setTextSize(p.getInt(KEY_SB_LRC_FONT, DEFAULT_FONT_SP));
        lrcText.setTextColor(p.getInt(KEY_SB_LRC_COLOR, DEFAULT_COLOR));
        scheduleGravityCheck(); // 字号变化会改变文本宽度，重测是否超宽
    }

    /** 布局完成后重测“超宽句锤定 + 跑马灯”的重力规则：
     *  - marquee 要求文本锤定行首（START），否则 CENTER 居中会把超宽行两侧同裁、
     *    只能从中间滚起，行头永远露不出来；短句仍居中美观；
     *  - 文本宽 > 可视宽 才切换 START，反之回 CENTER；换句/占位/字号/宽度变化都会触发重测；
     *  - 选中态开-关-开一次，触发换句后 marquee 从行头重滚。 */
    private final Runnable gravityCheck = new Runnable() {
        @Override
        public void run() {
            TextView tv = lrcText;
            if (tv == null || !added || tv.getVisibility() != View.VISIBLE) {
                return;
            }
            Layout layout = tv.getLayout();
            if (layout == null || tv.getWidth() == 0) {
                tv.post(this); // 尚未完成排版：下一帧再试（VISIBLE 下必然量出来）
                return;
            }
            float textWidth = layout.getLineWidth(0);
            float availWidth = tv.getWidth() - tv.getCompoundPaddingLeft() - tv.getCompoundPaddingRight();
            int target = textWidth - availWidth > 0.5f
                    ? Gravity.START | Gravity.CENTER_VERTICAL
                    : Gravity.CENTER;
            if (tv.getGravity() != target) {
                tv.setGravity(target);
            }
            // 重置选中态触发 marquee 换句重滚
            tv.setSelected(false);
            tv.setSelected(true);
        }
    };

    /** 排一次超宽检测（换句/占位/字号或宽度变化后） */
    private void scheduleGravityCheck() {
        if (lrcText != null && added) {
            lrcText.post(gravityCheck);
        }
    }

    /** 预览模式：设置页「配置」展开或拖动悬浮条时显示半透明胶囊底便于定位；
     *  未播放时额外挂占位歌词（否则没有位置参考），播放中仍用真实当前句 */
    private void applyPreview() {
        if (lrcText == null) {
            return;
        }
        boolean preview = draggingBar || getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_SB_LRC_CFG_OPEN, false);
        if (preview && lrcText.getBackground() == null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x42000000);
            bg.setCornerRadius(dp(14));
            lrcText.setBackground(bg);
        } else if (!preview && lrcText.getBackground() != null) {
            lrcText.setBackground(null);
        }
        if (preview && !playingVisible) {
            // 预览但未播放：占位歌词常驻显示，给配置一个位置参考
            placeholderShown = true;
            lrcText.setText("状态栏歌词");
            lrcText.setVisibility(View.VISIBLE);
            scheduleGravityCheck(); // 占位挂上后同样对齐重力规则
        } else if (placeholderShown) {
            // 预览结束或已开始播放：交还控制权（真实歌词由广播接管）
            placeholderShown = false;
            lrcText.setText("");
            if (!playingVisible) {
                lrcText.setVisibility(View.GONE);
            }
        }
    }

    private int currentMarginX() {
        return getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .getInt(KEY_SB_LRC_MARGIN_X, DEFAULT_MARGIN_X_DP);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    public void onDestroy() {
        try {
            unregisterReceiver(lrcReceiver);
        } catch (Exception ignored) {
        }
        getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(prefListener);
        if (added && lrcText != null) {
            try {
                windowManager.removeView(lrcText);
            } catch (Exception ignored) {
            }
            added = false;
        }
        super.onDestroy();
    }
}
