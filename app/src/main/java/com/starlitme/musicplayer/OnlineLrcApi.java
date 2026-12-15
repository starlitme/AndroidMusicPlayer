package com.starlitme.musicplayer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 在线歌词获取（候选联动直取）：歌曲候选被选中应用时后台自动拉歌词。
 *
 * 源配置与标签源统一在 OnlineTagApi（设置页同一折叠区管理）：
 * - QQ 候选 → songmid 直取 c.y.qq.com/lyric（需 Referer https://y.qq.com/）
 * - 网易云候选 → songId 直取 music.163.com/api/song/lyric
 * - 酷我候选 → songId（musicId）直取 m.kuwo.cn/newh5/singles/songinfoandlrc，
 *   逐行数组拼装成标准 LRC
 * - iTunes/Deezer/酷狗候选（无自家歌词 id）→ 酷狗歌词搜索兜底
 *   （krcs.kugou.com/search 歌名+时长加权 → lyrics.kugou.com/download base64 LRC）
 *   → 再兜 lrclib（欧美曲库强，syncedLyrics 直出）
 *
 * 产出统一为标准 LRC 文本（[mm:ss.xx] 时间轴），与内嵌歌词框、
 * LyricsReader/LrcView 播放链路完全同构。
 *
 * 本类被 JVM 单测直接调用：parse/extract/build 系列纯静态、不触 Android
 * 框架（base64 自实现，不用 android.util.Base64——它不可用于 JVM）。
 */
public final class OnlineLrcApi {

    private OnlineLrcApi() {
    }

    // ==================== 候选模型 ====================

    public static class LrcCandidate {
        public String sourceLabel;
        public String title;
        public String artist;
        public long durationMs;     // 0=未知
        public String lrc;          // 完整 LRC 文本
    }

    public interface LrcCallback {
        void onResult(List<LrcCandidate> list);
    }

    // ==================== 候选联动直取（异步入口） ====================

    /** 应用歌曲候选时后台自动拉最佳歌词（结果 0~1 条）：QQ/网易/酷我候选
     *  按平台 id 直取；其余候选按歌名+时长走酷狗搜索 → lrclib 兜底。
     *  歌词源开关沿用标签源同一份配置（OnlineTagApi）。回调固定切主线程 */
    public static void fetchForCandidateAsync(final Context c, final OnlineTagApi.Candidate cand,
                                              final LrcCallback cb) {
        final Context app = c.getApplicationContext();
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        pool.execute(new Runnable() {
            @Override
            public void run() {
                List<LrcCandidate> out = new ArrayList<>();
                String lrc = fetchDirect(cand);
                // 兜底链（iTunes/Deezer/酷狗标签候选或直取失败）
                if (lrc == null && cand != null) {
                    String kw = ((cand.title == null ? "" : cand.title) + " "
                            + (cand.artist == null ? "" : cand.artist)).trim();
                    int durSec = cand.durationMs > 0 ? (int) (cand.durationMs / 1000L) : 0;
                    if (!kw.isEmpty() && OnlineTagApi.isEnabled(app, OnlineTagApi.SRC_KUGOU)) {
                        try {
                            List<LrcCandidate> t = searchKugou(kw, durSec);
                            if (!t.isEmpty()) {
                                lrc = t.get(0).lrc;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (lrc == null && cand.title != null && !cand.title.trim().isEmpty()
                            && OnlineTagApi.isEnabled(app, OnlineTagApi.SRC_LRCLIB)) {
                        try {
                            List<LrcCandidate> t = searchLrclib(OnlineTagApi.baseUrl(
                                    app, OnlineTagApi.SRC_LRCLIB), cand.title, cand.artist);
                            if (!t.isEmpty()) {
                                lrc = t.get(0).lrc;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (lrc != null && !lrc.trim().isEmpty()) {
                    LrcCandidate one = new LrcCandidate();
                    one.sourceLabel = "在线";
                    one.lrc = lrc;
                    one.title = cand == null ? "" : cand.title;
                    one.artist = cand == null ? "" : cand.artist;
                    out.add(one);
                }
                main.post(() -> cb.onResult(out));
            }
        });
        pool.shutdown();
    }

    /** 平台 id 直取（QQ→songmid / 网易云→songId / 酷我→musicId），
     *  源不匹配或失败返回 null 走兜底链 */
    static String fetchDirect(OnlineTagApi.Candidate cand) {
        if (cand == null) {
            return null;
        }
        try {
            if (OnlineTagApi.SRC_QQ.equals(cand.sourceId)
                    && cand.songmid != null && !cand.songmid.isEmpty()) {
                return fetchQqLrc(cand.songmid);
            }
            if (OnlineTagApi.SRC_WY.equals(cand.sourceId)
                    && cand.songId != null && !cand.songId.isEmpty()) {
                return fetchWyLrc(cand.songId);
            }
            if (OnlineTagApi.SRC_KUWO.equals(cand.sourceId)
                    && cand.songId != null && !cand.songId.isEmpty()) {
                return fetchKuwoLrc(cand.songId);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 酷狗（歌词搜索兜底） ====================

    /** 酷狗搜索参数个数上限（每条都要二次 download 拿正文，控制请求数） */
    static final int KUGOU_MAX = 4;

    /** 酷狗歌词全链路：search（时长毫秒加权，同名 Live/DJ 自然靠后）→
     *  逐候选 download → base64 LRC 解码 */
    static List<LrcCandidate> searchKugou(String keyword, int durationSec) {
        List<LrcCandidate> out = new ArrayList<>();
        try {
            String kw = URLEncoder.encode(keyword, "UTF-8");
            String dur = durationSec > 0 ? String.valueOf(durationSec * 1000) : "";
            String url = "http://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=" + kw
                    + (dur.isEmpty() ? "" : "&duration=" + dur);
            String json = OnlineTagApi.httpGet(url, null);
            JSONArray cs = new JSONObject(json).optJSONArray("candidates");
            if (cs == null) {
                return out;
            }
            for (int i = 0; i < cs.length() && out.size() < KUGOU_MAX; i++) {
                JSONObject o = cs.getJSONObject(i);
                String id = o.optString("id", "");
                String ak = o.optString("accesskey", "");
                if (id.isEmpty() || ak.isEmpty()) {
                    continue;
                }
                try {
                    String dl = OnlineTagApi.httpGet(
                            "http://lyrics.kugou.com/download?ver=1&client=pc&id=" + id
                                    + "&accesskey=" + ak + "&fmt=lrc&charset=utf8", null);
                    String b64 = new JSONObject(dl).optString("content", "");
                    String lrc = decodeBase64Utf8(b64);
                    if (lrc == null || lrc.trim().isEmpty()) {
                        continue;
                    }
                    LrcCandidate c = new LrcCandidate();
                    c.sourceLabel = "酷狗";
                    c.title = o.optString("song", "");
                    c.artist = o.optString("singer", "");
                    c.durationMs = o.optLong("duration", 0);
                    c.lrc = lrc.trim();
                    out.add(c);
                } catch (Throwable ignored) {
                    // 单条失败不影响其余候选
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 极简 base64 解码（byte 输出）。不用 java.util.Base64（API 26+，minSdk 24 不够）
     * 与 android.util.Base64（JVM 单测不可用）；标准 alphabet + padding 忽略
     */
    static byte[] decodeBase64Bytes(String s) {
        if (s == null) {
            return null;
        }
        final String tbl = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        int[] buf = new int[4];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || Character.isWhitespace(c)) {
                continue;
            }
            int v = tbl.indexOf(c);
            if (v < 0) {
                continue;
            }
            buf[n++] = v;
            if (n == 4) {
                bos.write((buf[0] << 2) | (buf[1] >> 4));
                bos.write((buf[1] & 0xF) << 4 | (buf[2] >> 2));
                bos.write((buf[2] & 0x3) << 6 | buf[3]);
                n = 0;
            }
        }
        if (n == 2) {
            bos.write((buf[0] << 2) | (buf[1] >> 4));
        } else if (n == 3) {
            bos.write((buf[0] << 2) | (buf[1] >> 4));
            bos.write((buf[1] & 0xF) << 4 | (buf[2] >> 2));
        }
        return bos.toByteArray();
    }

    /** base64 → UTF-8 字符串（酷狗歌词正文） */
    static String decodeBase64Utf8(String s) {
        try {
            byte[] bs = decodeBase64Bytes(s);
            return bs == null ? null : new String(bs, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 酷我（musicId 直取） ====================

    /** 酷我歌词直取：songId（musicId）→ songinfoandlrc → 逐行数组拼 LRC */
    static String fetchKuwoLrc(String musicId) throws Exception {
        String json = OnlineTagApi.httpGet(
                "http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" + musicId, null);
        return buildKuwoLrc(parseKuwoLrcLines(json));
    }

    /** 酷我 newh5 响应 → 逐行 [文本,秒]（"lineLyric","time"） */
    static List<String[]> parseKuwoLrcLines(String json) {
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONObject(json).optJSONObject("data")
                    .optJSONArray("lrclist");
            if (arr == null) {
                return out;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new String[]{o.optString("lineLyric", ""), o.optString("time", "0")});
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 逐行数组 → 标准 LRC：秒（"1.7"/"75.979996"）→ [mm:ss.cc] */
    static String buildKuwoLrc(List<String[]> lines) {
        if (lines == null || lines.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String[] ln : lines) {
            double sec;
            try {
                sec = Double.parseDouble(ln[1]);
            } catch (Throwable t) {
                sec = 0;
            }
            sb.append(fmtLrcTime(sec)).append(ln[0].trim()).append('\n');
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 秒 → "[mm:ss.cc]"（酷我逐行时间转 LRC 时间轴；LrcView/LyricsReader 同构） */
    static String fmtLrcTime(double sec) {
        if (sec < 0) {
            sec = 0;
        }
        long total = Math.round(sec * 1000);
        long m = total / 60000;
        long s = (total % 60000) / 1000;
        long cs = (total % 1000) / 10;
        return String.format(Locale.US, "[%02d:%02d.%02d]", m, s, cs);
    }

    // ==================== lrclib（歌词搜索兜底） ====================

    /** lrclib /api/search：单次调用每条结果自带 syncedLyrics（无需二次请求）；
     *  artistName 可空串（宽松匹配）；syncedLyrics 为空的纯文本条目丢弃 */
    static List<LrcCandidate> searchLrclib(String base, String title, String artist) {
        List<LrcCandidate> out = new ArrayList<>();
        try {
            String url = base + "/api/search?track_name="
                    + URLEncoder.encode(title == null ? "" : title.trim(), "UTF-8")
                    + "&artist_name="
                    + URLEncoder.encode(artist == null ? "" : artist.trim(), "UTF-8");
            return parseLrclib(OnlineTagApi.httpGet(url, null));
        } catch (Throwable ignored) {
            return out;
        }
    }

    /** lrclib 响应数组 → 候选（纯静态；syncedLyrics 为空的纯文本条目丢弃） */
    static List<LrcCandidate> parseLrclib(String json) {
        List<LrcCandidate> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length() && out.size() < 6; i++) {
                JSONObject o = arr.getJSONObject(i);
                String synced = o.optString("syncedLyrics", "");
                if (synced.isEmpty()) {
                    continue; // plainLyrics 是纯文本无时间轴，对播放器无用
                }
                LrcCandidate c = new LrcCandidate();
                c.sourceLabel = "lrclib";
                c.title = o.optString("trackName", "");
                c.artist = o.optString("artistName", "");
                c.durationMs = o.optLong("duration", 0) * 1000L;
                c.lrc = synced.trim();
                out.add(c);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ==================== QQ / 网易直取解析 ====================

    /** QQ 歌词直取：songmid → 明文 LRC（裸访问 -1310，必须带 Referer） */
    static String fetchQqLrc(String songmid) throws Exception {
        String base = "https://c.y.qq.com"; // 与搜索源同域（自定义 QQ 地址不覆盖歌词域）
        String json = OnlineTagApi.httpGet(base
                        + "/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=" + songmid
                        + "&format=json&nobase64=1",
                "https://y.qq.com/");
        return extractQqLrc(json);
    }

    /** QQ 歌词响应解析：{lyric:"[00:..]..."}（nobase64 明文；retcode 非 0 抛异常） */
    static String extractQqLrc(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        if (o.optInt("retcode", 0) != 0) {
            throw new Exception("qq lyric retcode " + o.optInt("retcode", 0));
        }
        String lrc = o.optString("lyric", "");
        return lrc.isEmpty() ? null : lrc;
    }

    /** 网易歌词直取：songId → 标准带时间轴 LRC（实测免 Referer 直通） */
    static String fetchWyLrc(String songId) throws Exception {
        String json = OnlineTagApi.httpGet(
                "https://music.163.com/api/song/lyric?id=" + songId + "&lv=1&kv=1&tv=-1", null);
        return extractWyLrc(json);
    }

    /** 网易歌词响应解析：lrc.lyric 字段（还有 tlyric 翻译轨，暂不拼双语） */
    static String extractWyLrc(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        JSONObject lrc = o.optJSONObject("lrc");
        if (lrc == null) {
            throw new Exception("wy lyric missing");
        }
        String s = lrc.optString("lyric", "");
        return s.isEmpty() ? null : s;
    }

    // ==================== 工具 ====================

    /** LRC 有效行计数（填入回执用：空行/元数据行不算） */
    public static int lrcLineCount(String lrc) {
        if (lrc == null || lrc.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (String ln : lrc.split("\n")) {
            String s = ln.trim();
            if (s.matches(".*\\]\\s*\\S+.*")) {
                n++;
            }
        }
        return n;
    }
}
