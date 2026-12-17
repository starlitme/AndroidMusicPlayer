package com.starlitme.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;

/**
 * 系统音效（均衡器/低音增强/声场扩展/响度增益）的统一挂接与设置存取。
 *
 * 背景：杜比/DTS 的处理引擎均为私有授权（只对签约 OEM 开放，无公开
 * SDK），第三方应用做不了内嵌杜比——能用的是系统 audiofx 全家桶，
 * 设备出厂授权（荣耀机自带杜比全景声也由系统 DSP 在外层统一处理，
 * 与本类叠加不冲突）。
 *
 * 双链路：音乐（MusicService 长驻 player）与视频（VideoPlayerActivity
 * 每次换片重建的 player）是两个独立 audioSession，各挂一条效果链
 * （chains[role]）。会话 id 由播放器事件 onAudioSessionIdChanged 推来
 * （ExoPlayer 音轨建立时生成），同一 role 收到新 id 即整链释放重建
 * （旧会话已死，效果对象挂在死会话上失效）；设置变更（弹窗拖动实时
 * 提交）经 applySettings 广播到所有在挂链路即时生效。
 *
 * 均衡器预设由设备 DSP 提供（数量与名称随机型而异，只有效果实例能读），
 * 用一个挂在 generateAudioSessionId 生成的空会话上的探测实例列举——
 * 空会话无音频流过，零音染。
 *
 * 偏好键全部存 MusicService.PREFS_NAME（与全 App 设置同仓）。
 */
public final class AudioFxManager {

    /** 角色：音乐链 / 视频链（两个 player 两个会话，互不串味） */
    public static final int ROLE_MUSIC = 0;
    public static final int ROLE_VIDEO = 1;

    // ---------- 偏好键（仓储 MusicService.PREFS_NAME） ----------
    /** 音效总开关（关闭时全部效果仅绕行，链路保留便于秒开） */
    public static final String KEY_FX_ON = "fx_on";
    /** 均衡器单独开关（总开关开启时的子项） */
    public static final String KEY_FX_EQ_ON = "fx_eq_on";
    /** 均衡器预设下标（机型相关；落链时按设备实际预设数夹取防越界）。
     *  -1 = 自定义（逐频段手动调节，eqBands 生效） */
    public static final String KEY_FX_EQ_PRESET = "fx_eq_preset";
    /** 自定义频段电平（毫贝 CSV，与设备频段数对齐；超出的忽略、不足的取 0） */
    public static final String KEY_FX_EQ_BANDS = "fx_eq_bands";
    /** 低音增强强度 0..1000（BassBoost 原始量纲） */
    public static final String KEY_FX_BASS = "fx_bass";
    /** 声场扩展强度 0..1000（Virtualizer 原始量纲） */
    public static final String KEY_FX_VIRT = "fx_virt";
    /** 响度增益 0..1000 毫贝（0..10dB；LoudnessEnhancer 原始量纲） */
    public static final String KEY_FX_LOUD = "fx_loud";

    /** 默认值：低音/声场 20%（增量感明显又不糊）、响度 0dB（不放大） */
    public static final int DEFAULT_BASS = 200;
    public static final int DEFAULT_VIRT = 200;
    public static final int DEFAULT_LOUD = 0;
    /** 预设下标哨兵：自定义（逐频段手动调节，eqBands 生效） */
    public static final int PRESET_CUSTOM = -1;

    /** 纯值设置快照（弹窗回显与「取消恢复进弹窗值」共用的数据结构） */
    public static final class Settings {
        public boolean on = false;
        public boolean eqOn = true;
        /** PRESET_CUSTOM=-1 为自定义（eqBands 生效），其余为设备预设下标 */
        public int preset = 0;
        /** 自定义频段电平（毫贝；null=未存过，按全 0 平直处理） */
        public int[] eqBands;
        public int bass = DEFAULT_BASS;
        public int virt = DEFAULT_VIRT;
        /** 毫贝（1dB=100mB） */
        public int loud = DEFAULT_LOUD;

        public static Settings load(Context ctx) {
            SharedPreferences p = ctx.getSharedPreferences(
                    MusicService.PREFS_NAME, Context.MODE_PRIVATE);
            Settings s = new Settings();
            s.on = p.getBoolean(KEY_FX_ON, false);
            s.eqOn = p.getBoolean(KEY_FX_EQ_ON, true);
            s.preset = p.getInt(KEY_FX_EQ_PRESET, 0);
            s.eqBands = parseBands(p.getString(KEY_FX_EQ_BANDS, null));
            s.bass = p.getInt(KEY_FX_BASS, DEFAULT_BASS);
            s.virt = p.getInt(KEY_FX_VIRT, DEFAULT_VIRT);
            s.loud = p.getInt(KEY_FX_LOUD, DEFAULT_LOUD);
            return s;
        }

        public void save(Context ctx) {
            ctx.getSharedPreferences(MusicService.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_FX_ON, on)
                    .putBoolean(KEY_FX_EQ_ON, eqOn)
                    .putInt(KEY_FX_EQ_PRESET, preset)
                    .putString(KEY_FX_EQ_BANDS,
                            eqBands == null ? "" : joinBands(eqBands))
                    .putInt(KEY_FX_BASS, bass)
                    .putInt(KEY_FX_VIRT, virt)
                    .putInt(KEY_FX_LOUD, loud)
                    .apply();
        }
    }

    /** 毫贝 CSV → int[]（空/坏值返回 null；负值合法如 -1500） */
    private static int[] parseBands(String csv) {
        if (csv == null || csv.isEmpty()) {
            return null;
        }
        try {
            String[] parts = csv.split(",");
            int[] r = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                r[i] = Integer.parseInt(parts[i].trim());
            }
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String joinBands(int[] v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.toString();
    }

    /** 单链：一个 audioSession 上的四个效果实例。谁创建失败谁置空，
     *  其余照常——个别 ROM/会话缺某类效果时整体不塌 */
    private static final class Chain {
        int sessionId = 0; // 0 = 未挂
        Equalizer eq;
        BassBoost bass;
        Virtualizer virt;
        LoudnessEnhancer loud;

        void bind(Context app, int sid) {
            if (sid == sessionId) {
                return; // 同会话（音轨重建未换实例）：链上对象还活着，仅重刷参数
            }
            release();
            sessionId = sid;
            try {
                eq = new Equalizer(0, sid);
            } catch (Throwable t) {
                eq = null;
            }
            try {
                bass = new BassBoost(0, sid);
            } catch (Throwable t) {
                bass = null;
            }
            try {
                virt = new Virtualizer(0, sid);
            } catch (Throwable t) {
                virt = null;
            }
            // LoudnessEnhancer 无 priority 参数（单参构造）
            try {
                loud = new LoudnessEnhancer(sid);
            } catch (Throwable t) {
                loud = null;
            }
        }

        void apply(Settings s) {
            if (eq != null) {
                try {
                    if (s.preset >= 0) {
                        int cnt = eq.getNumberOfPresets();
                        if (cnt > 0) {
                            int p = Math.max(0, Math.min(s.preset, cnt - 1));
                            eq.usePreset((short) p);
                        }
                    } else {
                        // 自定义：逐频段落数（毫贝）；未存的段取 0（平直）。
                        //  getBandLevelRange 返回 short[]（API 原始签名）
                        short bands = eq.getNumberOfBands();
                        short[] range = eq.getBandLevelRange();
                        if (range != null && range.length >= 2 && bands > 0) {
                            for (short b = 0; b < bands; b++) {
                                int lv = s.eqBands != null && b < s.eqBands.length
                                        ? s.eqBands[b] : 0;
                                lv = Math.max(range[0], Math.min(range[1], lv));
                                eq.setBandLevel(b, (short) lv);
                            }
                        }
                    }
                    eq.setEnabled(s.on && s.eqOn);
                } catch (Throwable ignored) {
                }
            }
            if (bass != null) {
                try {
                    bass.setStrength((short) clamp(s.bass));
                    bass.setEnabled(s.on && s.bass > 0);
                } catch (Throwable ignored) {
                }
            }
            if (virt != null) {
                try {
                    virt.setStrength((short) clamp(s.virt));
                    virt.setEnabled(s.on && s.virt > 0);
                } catch (Throwable ignored) {
                }
            }
            if (loud != null) {
                try {
                    loud.setTargetGain(clamp(s.loud));
                    loud.setEnabled(s.on && s.loud > 0);
                } catch (Throwable ignored) {
                }
            }
        }

        void release() {
            try {
                if (eq != null) {
                    eq.release();
                }
                if (bass != null) {
                    bass.release();
                }
                if (virt != null) {
                    virt.release();
                }
                if (loud != null) {
                    loud.release();
                }
            } catch (Throwable ignored) {
            }
            eq = null;
            bass = null;
            virt = null;
            loud = null;
            sessionId = 0;
        }
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(v, 1000));
    }

    private static volatile AudioFxManager instance;

    private final Context appCtx;
    private final Chain[] chains = {new Chain(), new Chain()};
    /** 设备均衡器预设名（读一次缓存；探测实例见类注释） */
    private Equalizer probe;
    private String[] presetNames;

    private AudioFxManager(Context appCtx) {
        this.appCtx = appCtx;
    }

    public static AudioFxManager get(Context ctx) {
        AudioFxManager m = instance;
        if (m == null) {
            synchronized (AudioFxManager.class) {
                if (instance == null) {
                    instance = new AudioFxManager(ctx.getApplicationContext());
                }
                m = instance;
            }
        }
        return m;
    }

    /** 播放器会话建立/变更（onAudioSessionIdChanged 推来）：挂链并重刷参数 */
    public void attach(int role, int audioSessionId) {
        if (role < 0 || role >= chains.length || audioSessionId <= 0) {
            return;
        }
        synchronized (this) {
            Chain c = chains[role];
            c.bind(appCtx, audioSessionId);
            c.apply(Settings.load(appCtx));
        }
    }

    /** 播放器销毁（Activity/Service onDestroy）：整链释放 */
    public void detach(int role) {
        if (role < 0 || role >= chains.length) {
            return;
        }
        synchronized (this) {
            chains[role].release();
        }
    }

    /** 设置已变（弹窗实时提交）：全体在挂链路重刷参数（未挂链下次挂时自然生效） */
    public void applySettings() {
        Settings s = Settings.load(appCtx);
        synchronized (this) {
            for (Chain c : chains) {
                if (c.sessionId != 0) {
                    c.apply(s);
                }
            }
        }
    }

    /** 设备均衡器预设名（机型相关）。null = 本机不可用（弹窗预设行降级显示
     *  「默认」且不可点）；挂任何播放前的空窗期也能列出（探测实例） */
    public synchronized String[] getPresetNames() {
        if (presetNames != null) {
            return presetNames;
        }
        Equalizer src = probe();
        if (src == null) {
            return null;
        }
        try {
            int cnt = src.getNumberOfPresets();
            if (cnt <= 0) {
                return null;
            }
            String[] names = new String[cnt];
            for (short i = 0; i < cnt; i++) {
                String n = src.getPresetName(i);
                names[i] = n == null || n.trim().isEmpty() ? ("预设 " + (i + 1)) : n;
            }
            presetNames = names;
            return names;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 预设名探测实例（generateAudioSessionId 的空会话，惰性建一次随进程活） */
    private Equalizer probe() {
        if (probe != null) {
            return probe;
        }
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return null;
            }
            int sid = am.generateAudioSessionId();
            if (sid <= 0) {
                return null;
            }
            probe = new Equalizer(0, sid);
            return probe;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 频段数（机型相关，典型 5）；0 = 本机无均衡器（弹窗频段区降级隐藏）。
     *  探测实例只读元数据、挂在无音频流的空会话上，零音染 */
    public synchronized int getBandCount() {
        Equalizer src = probe();
        if (src == null) {
            return 0;
        }
        try {
            return src.getNumberOfBands();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 频段电平量程（毫贝）[min,max]，典型 [-1500,1500]；null=不可用
     *  （底层返回 short[]，转 int[] 便统一处理） */
    public synchronized int[] getBandLevelRange() {
        Equalizer src = probe();
        if (src == null) {
            return null;
        }
        try {
            short[] r = src.getBandLevelRange();
            return r != null && r.length >= 2 ? new int[]{r[0], r[1]} : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 各频段中心频率（毫赫兹，1000mHz=1Hz；显示时换算 Hz/kHz） */
    public synchronized int[] getCenterFreqs() {
        Equalizer src = probe();
        int bands = getBandCount();
        if (src == null || bands <= 0) {
            return null;
        }
        try {
            int[] r = new int[bands];
            for (short b = 0; b < bands; b++) {
                r[b] = src.getCenterFreq(b);
            }
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读某预设的频段曲线（毫贝数组）：在探测实例上 usePreset 后逐段
     *  读回——弹窗选预设时滑条按此对位显示（探测空会话无音频流，
     *  usePreset 只改 DSP 曲线状态，不出声不污染）；失败返回 null */
    public synchronized int[] readPresetLevels(int presetIdx) {
        Equalizer src = probe();
        int bands = getBandCount();
        if (src == null || bands <= 0) {
            return null;
        }
        try {
            src.usePreset((short) presetIdx);
            int[] r = new int[bands];
            for (short b = 0; b < bands; b++) {
                r[b] = src.getBandLevel(b);
            }
            // 探测实例回归平直（下次读另一预设前状态干净；空会话无副作用）
            src.usePreset((short) 0);
            return r;
        } catch (Throwable t) {
            return null;
        }
    }
}
