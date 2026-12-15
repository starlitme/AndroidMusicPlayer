package com.starlitme.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 在线标签匹配（单曲）：多源并发搜索 + 候选归一化 + 本地相似度排序。
 *
 * 源清单（设置页可开关，可配地址的源可改地址，全部走 HTTP GET + JSON；
 *  标签与歌词共用一套源配置——能力标记见 SOURCE_DEFS 第四列）：
 * - iTunes  https://itunes.apple.com  Apple 官方，字段最全：年份/音轨/流派/封面 600px
 * - QQ音乐  https://c.y.qq.com       中文曲库匹配质量最好（非官方公开接口，多年稳定）；
 *                                    封面由 albummid 拼官方 CDN 800px；songmid 可直取歌词；
 *                                    应用时详情二次请求（u.y.qq.com musicu.fcg，未加签模块）
 *                                    补 碟片/音轨；词曲作者模块已加签不做
 * - 网易云  https://music.163.com    中文曲库（非官方公开接口）；搜索无封面，
 *                                    选中应用时二次查 song/detail 拿 picUrl；songId 直取歌词
 * - Deezer  https://api.deezer.com   欧美曲库强（国内网络通常连不上，默认关）
 * - MusicBrainz https://musicbrainz.org 官方开放免key（ws/2 recording 搜索，需自报
 *                                    UA，限速约 1 次/秒）：歌名/歌手/专辑/年份/音轨/
 *                                    碟片/时长；欧美强、中文弱；无封面（Cover Art
 *                                    Archive 系 archive.org，国内网络普遍不可达）；
 *                                    无歌词直取 id（应用时走酷狗搜索→lrclib 兑底）
 * - 酷狗    mobilecdn v3 搜索        歌名/歌手/专辑/时长/封面（{size}→480 多域固定不可配地址）；
 *                                    歌词走 krcs 搜索兜底链（OnlineLrcApi.searchKugou）
 * - 酷我    search.kuwo.cn r.s       歌名/歌手/专辑/时长/年份（单引号 JSON 清洗）；
 *                                    musicId 可直取歌词（OnlineLrcApi.fetchKuwoLrc）
 * - lrclib  https://lrclib.net       仅歌词（选中应用时的最后兜底），不作标签搜索源
 *
 * 评分（同一候选集内排序，正分）：标题全等 +100 / 包含 +60；歌手全等 +80 / 包含 +40；
 * 时长差 ≤5s +40~30 / ≤15s +15 / >30s 减分。不依赖评分做任何静默写入——
 * 候选永远进列表由用户挑选，应用只填表单不落盘，保存仍走既有手动流程。
 *
 * 本类被 JVM 单测直接调用：parse 系列与 scoreOf/scoreAndSort 均为纯静态、不触
 * Android 框架类（不 import android.util.Log，异常一律吞掉返回空集）。
 */
public final class OnlineTagApi {

    private OnlineTagApi() {
    }

    // ==================== 源定义与配置 ====================

    public static final String SRC_ITUNES = "itunes";
    public static final String SRC_QQ = "qq";
    public static final String SRC_WY = "wy";
    public static final String SRC_DEEZER = "deezer";
    public static final String SRC_MB = "mb";
    public static final String SRC_KUGOU = "kugou";
    public static final String SRC_KUWO = "kuwo";
    public static final String SRC_LRCLIB = "lrclib";

    /** 能力标记：仅标签 / 标签+歌词（候选自带 id 直取歌词）/ 仅歌词（兑底库） */
    static final String CAP_TAG = "tag";
    static final String CAP_TAG_LRC = "tag+lrc";
    static final String CAP_LRC = "lrc";

    /** 源注册表（顺序=设置页展示顺序）：
     *  {id, 展示名, 可配地址（空=多域复合接口不可自定）, 能力}。
     *  标签与歌词共用一套配置——酷狗/酷我既是标签源（搜索元数据）
     *  也是歌词源（各自的歌词直取/搜索链路），见 OnlineLrcApi */
    static final String[][] SOURCE_DEFS = {
            {SRC_ITUNES, "iTunes", "https://itunes.apple.com", CAP_TAG},
            {SRC_QQ, "QQ音乐", "https://c.y.qq.com", CAP_TAG_LRC},
            {SRC_WY, "网易云", "https://music.163.com", CAP_TAG_LRC},
            {SRC_DEEZER, "Deezer", "https://api.deezer.com", CAP_TAG},
            {SRC_MB, "MusicBrainz", "https://musicbrainz.org", CAP_TAG},
            {SRC_KUGOU, "酷狗", "", CAP_TAG_LRC},
            {SRC_KUWO, "酷我", "", CAP_TAG_LRC},
            {SRC_LRCLIB, "lrclib", "https://lrclib.net", CAP_LRC},
    };

    /** 源开关 SP 键（PREFS_NAME 与音乐服务共享一份） */
    static String keyEnabled(String srcId) {
        return "tag_src_" + srcId + "_on";
    }

    /** 源地址 SP 键 */
    static String keyUrl(String srcId) {
        return "tag_src_" + srcId + "_url";
    }

    /** 源默认启用：仅 QQ音乐/网易云 开（中文曲库两大主力，标签+歌词+封面
     *  能力齐）；iTunes/Deezer/酷狗/酷我/lrclib 默认关，需要时设置页自开 */
    static boolean defaultOn(String srcId) {
        return SRC_QQ.equals(srcId) || SRC_WY.equals(srcId);
    }

    /** 是否标签源（参与在线匹配的搜索；lrclib 仅歌词不算） */
    static boolean isTagSource(String srcId) {
        for (String[] d : SOURCE_DEFS) {
            if (d[0].equals(srcId)) {
                return !CAP_LRC.equals(d[3]);
            }
        }
        return false;
    }

    /** 源开关读取（设置页与歌词兑底链共用同一份配置） */
    public static boolean isEnabled(Context c, String srcId) {
        return prefs(c).getBoolean(keyEnabled(srcId), defaultOn(srcId));
    }

    /** 读源地址（空/未配回默认地址） */
    public static String baseUrl(Context c, String srcId) {
        String def = null;
        for (String[] d : SOURCE_DEFS) {
            if (d[0].equals(srcId)) {
                def = d[2];
                break;
            }
        }
        if (def == null) {
            return "";
        }
        String v = prefs(c).getString(keyUrl(srcId), "");
        if (v == null || v.trim().isEmpty()) {
            return def;
        }
        // 去尾斜杠，拼接时统一补
        return v.trim().endsWith("/") ? v.trim().substring(0, v.trim().length() - 1) : v.trim();
    }

    /** 当前启用的标签源数量（0 时标签编辑页在线匹配引导去设置；lrclib 仅歌词不计） */
    public static int enabledSourceCount(Context c) {
        int n = 0;
        for (String[] d : SOURCE_DEFS) {
            if (isTagSource(d[0]) && prefs(c).getBoolean(keyEnabled(d[0]), defaultOn(d[0]))) {
                n++;
            }
        }
        return n;
    }

    /** 写回源开关（设置页专用） */
    public static void setEnabled(Context c, String srcId, boolean on) {
        prefs(c).edit().putBoolean(keyEnabled(srcId), on).apply();
    }

    /** 写回源地址（空串=恢复默认） */
    public static void setUrl(Context c, String srcId, String url) {
        prefs(c).edit().putString(keyUrl(srcId), url == null ? "" : url.trim()).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(MusicService.PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ==================== 候选模型 ====================

    /** 归一化候选（各源统一口径；空字段=源没提供，应用时跳过不动表单） */
    public static class Candidate {
        public String sourceId;      // itunes/qq/wy/deezer
        public String sourceLabel;   // iTunes/QQ音乐/网易云/Deezer
        public String title;
        public String artist;        // 多歌手 "、" 拼接
        public String album;
        public String albumArtist;   // 仅 iTunes 合集提供，普通为空
        public String year;          // 4 位年份字符串
        public String trackNo;       // iTunes trackNumber / Deezer track_position（"3/11" 简化为 "3"）
        public String genre;         // 仅 iTunes 提供
        public String disc;          // 碟片号：iTunes discNumber / Deezer disk_number（其余源不给）
        public long durationMs;      // 0=未知
        public String coverUrl;      // 可空：应用时按需下载
        public String songId;        // 网易云：查详情封面/歌词用（QQ 用 songmid）
        public String songmid;       // QQ：歌词直取接口参数（fcg_query_lyric 用）
        public int score;            // scoreAndSort 填充
    }

    // ==================== 搜索入口（异步并发） ====================

    // 注意：不持有 Handler/ExecutorService 静态字段——单测纯 JVM 环境无
    // Looper，静态初始化会直接 ExceptionInInitializerError；以下均为
    // searchAsync 调用期局部创建（真机上主 Looper 天然存在）
    private static final String UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36"
            + " (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    public interface Callback {
        void onResult(List<Candidate> candidates);
    }

    /** 多源并发搜索（全部源失败/超时也回调，列表可能为空）。
     *  回调固定切主线程 */
    public static void searchAsync(final Context c, final String qTitle, final String qArtist,
                                   final int localDurationSec, final Callback cb) {
        final Context app = c.getApplicationContext();
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        pool.execute(new Runnable() {
            @Override
            public void run() {
                final List<Candidate> out = new ArrayList<>();
                String rawTerm = (qTitle == null ? "" : qTitle.trim())
                        + " " + (qArtist == null ? "" : qArtist).trim();
                final String term = rawTerm.trim();
                if (term.isEmpty()) {
                    main.post(() -> cb.onResult(out));
                    return;
                }
                List<Runnable> jobs = new ArrayList<>();
                final Object lock = new Object();
                for (String[] d : SOURCE_DEFS) {
                    if (!isTagSource(d[0])
                            || !prefs(app).getBoolean(keyEnabled(d[0]), defaultOn(d[0]))) {
                        continue;
                    }
                    final String id = d[0], label = d[1];
                    final String base = baseUrl(app, id);
                    if (base.isEmpty() && !SRC_KUGOU.equals(id) && !SRC_KUWO.equals(id)) {
                        continue; // 酷狗/酷我为多域固定接口不走可配地址
                    }
                    jobs.add(new Runnable() {
                        @Override
                        public void run() {
                            List<Candidate> got = null;
                            try {
                                if (SRC_ITUNES.equals(id)) {
                                    got = parseItunes(httpGet(buildItunesUrl(base, term), null));
                                } else if (SRC_QQ.equals(id)) {
                                    got = parseQq(httpGet(buildQqUrl(base, term), "https://y.qq.com/"));
                                } else if (SRC_WY.equals(id)) {
                                    got = parseWy(httpGet(buildWyUrl(base, term), null));
                                    if (got != null && !got.isEmpty()) {
                                        // 搜索结果无封面：一次批量详情请求补齐 picUrl
                                        //（词圈/图圈能力与 QQ、酷我对齐）
                                        try {
                                            applyWyCovers(httpGet(
                                                    buildWyDetailUrl(base, got), null), got);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                } else if (SRC_DEEZER.equals(id)) {
                                    got = parseDeezer(httpGet(buildDeezerUrl(base, term), null));
                                } else if (SRC_MB.equals(id)) {
                                    // MusicBrainz 官方礼仪要求自报 UA（浏览器 UA 可能被限速）；
                                    // 限速约 1 次/秒，503 会被 per-source catch 吞掉静默降级
                                    got = parseMbTag(httpGet(buildMbUrl(base, term), null, MB_UA));
                                } else if (SRC_KUGOU.equals(id)) {
                                    got = parseKugouTag(httpGet(buildKugouUrl(term), null));
                                } else if (SRC_KUWO.equals(id)) {
                                    got = parseKuwoTag(httpGet(buildKuwoUrl(term), null));
                                }
                            } catch (Throwable ignored) {
                            }
                            if (got != null && !got.isEmpty()) {
                                for (Candidate cd : got) {
                                    cd.sourceId = id;
                                    cd.sourceLabel = label;
                                }
                                synchronized (lock) {
                                    out.addAll(got);
                                }
                            }
                        }
                    });
                }
                // 每源独立线程并发（各源超时独立，整体最坏 ~12s 总闸）
                if (!jobs.isEmpty()) {
                    List<Thread> ts = new ArrayList<>();
                    final java.util.concurrent.CountDownLatch done =
                            new java.util.concurrent.CountDownLatch(jobs.size());
                    for (Runnable j : jobs) {
                        Thread t = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    j.run();
                                } finally {
                                    done.countDown();
                                }
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                        ts.add(t);
                    }
                    try {
                        done.await(12, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                scoreAndSort(out, qTitle, qArtist, localDurationSec);
                main.post(() -> cb.onResult(out));
            }
        });
        pool.shutdown(); // 单任务池用完即收（排队任务仍会执行），防线程泄漏
    }

    // ==================== 各源 URL 构造 ====================

    static String buildItunesUrl(String base, String term) throws Exception {
        return base + "/search?term=" + URLEncoder.encode(term, "UTF-8")
                + "&media=music&entity=song&limit=8";
    }

    static String buildQqUrl(String base, String term) throws Exception {
        return base + "/soso/fcgi-bin/client_search_cp?w="
                + URLEncoder.encode(term, "UTF-8") + "&format=json&n=8";
    }

    static String buildWyUrl(String base, String term) throws Exception {
        return base + "/api/search/get?s=" + URLEncoder.encode(term, "UTF-8")
                + "&type=1&limit=8";
    }

    /** 网易云批量详情 URL：一次查多首拿封面（ids=[a,b,c] URL 编码，
     *  songId 为纯数字无需再编；上限 8 首避免 url 过长） */
    static String buildWyDetailUrl(String base, List<Candidate> wyCandidates) {
        StringBuilder ids = new StringBuilder();
        for (Candidate c : wyCandidates) {
            if (c.songId == null || c.songId.isEmpty()) {
                continue;
            }
            if (ids.length() > 0) {
                ids.append(',');
            }
            ids.append(c.songId);
            if (ids.length() > 60) { // ~8 首
                break;
            }
        }
        return base + "/api/song/detail/?ids=%5B" + ids + "%5D";
    }

    static String buildDeezerUrl(String base, String term) throws Exception {
        return base + "/search?q=" + URLEncoder.encode(term, "UTF-8") + "&limit=8";
    }

    /** MusicBrainz ws/2 recording 自由文本搜索（fmt=json；limit 上限官方 100，取 8） */
    static String buildMbUrl(String base, String term) throws Exception {
        return base + "/ws/2/recording?query=" + URLEncoder.encode(term, "UTF-8")
                + "&fmt=json&limit=8";
    }

    /** 酷狗标签搜索（多域固定接口，不可自配地址） */
    static String buildKugouUrl(String term) throws Exception {
        return "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword="
                + URLEncoder.encode(term, "UTF-8") + "&pagesize=8&page=1";
    }

    /** 酷我标签搜索（r.s 老接口，多域固定，不可自配地址） */
    static String buildKuwoUrl(String term) throws Exception {
        return "http://search.kuwo.cn/r.s?all=" + URLEncoder.encode(term, "UTF-8")
                + "&ft=music&itemset=web_2013&mask=7&pn=0&rn=8&rformat=json&encoding=utf8";
    }

    /** HTTP GET → UTF-8 文本（8s 超时；非 200 抛异常） */
    static String httpGet(String urlStr, String referer) throws Exception {
        return httpGet(urlStr, referer, null);
    }

    /** 同上，可指定 UA（MusicBrainz 官方礼仪：需带 App 名/版本/联系方式，
     *  匿名浏览器 UA 会被限速甚至 403/503） */
    static String httpGet(String urlStr, String referer, String ua) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent",
                    ua == null || ua.isEmpty() ? UA : ua);
            conn.setRequestProperty("Accept", "application/json");
            if (referer != null) {
                conn.setRequestProperty("Referer", referer);
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new Exception("http " + code);
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    /** MusicBrainz 官方要求的自报 UA（App 名/版本 + 联系方式） */
    static final String MB_UA =
            "AndroidMusicPlayer/1.0 (https://github.com/starlitme/AndroidMusicPlayer)";

    // ==================== 各源解析（纯静态，单测覆盖） ====================

    /** iTunes Search API results[] → 候选 */
    static List<Candidate> parseItunes(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray rs = root.optJSONArray("results");
            if (rs == null) {
                return out;
            }
            for (int i = 0; i < rs.length(); i++) {
                JSONObject o = rs.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("trackName", "");
                c.artist = o.optString("artistName", "");
                c.album = o.optString("collectionName", "");
                String ca = o.optString("collectionArtistName", "");
                c.albumArtist = ca.isEmpty() ? "" : ca;
                c.genre = o.optString("primaryGenreName", "");
                c.durationMs = o.optLong("trackTimeMillis", 0);
                int tn = o.optInt("trackNumber", 0);
                c.trackNo = tn > 0 ? String.valueOf(tn) : "";
                int dn = o.optInt("discNumber", 0);
                c.disc = dn > 0 ? String.valueOf(dn) : "";
                String rd = o.optString("releaseDate", "");
                c.year = rd.length() >= 4 ? rd.substring(0, 4) : "";
                // 100x100 → 600x600bb.jpg：Apple 封面 CDN 的尺寸替换约定
                String art = o.optString("artworkUrl100", "");
                if (!art.isEmpty()) {
                    c.coverUrl = art.contains("100x100bb")
                            ? art.replace("100x100bb", "600x600bb") : art;
                }
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** QQ client_search_cp data.song.list[] → 候选（interval 秒、pubtime 秒、
     *  封面由 albummid 拼官方 CDN，与 API base 无关——镜像源也走官方图床） */
    static List<Candidate> parseQq(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONObject data = root.optJSONObject("data");
            if (data == null) {
                return out;
            }
            JSONObject song = data.optJSONObject("song");
            if (song == null) {
                return out;
            }
            JSONArray list = song.optJSONArray("list");
            if (list == null) {
                return out;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("songname", "");
                JSONArray sgs = o.optJSONArray("singer");
                StringBuilder sb = new StringBuilder();
                if (sgs != null) {
                    for (int j = 0; j < sgs.length(); j++) {
                        String nm = sgs.getJSONObject(j).optString("name", "");
                        if (!nm.isEmpty()) {
                            if (sb.length() > 0) {
                                sb.append('、');
                            }
                            sb.append(nm);
                        }
                    }
                }
                c.artist = sb.toString();
                c.album = o.optString("albumname", "");
                c.durationMs = o.optLong("interval", 0) * 1000L;
                c.year = yearFromSec(o.optLong("pubtime", 0));
                c.songmid = o.optString("songmid", "");
                String albummid = o.optString("albummid", "");
                if (!albummid.isEmpty()) {
                    c.coverUrl = "https://y.qq.com/music/photo_new/T002R800x800M000"
                            + albummid + ".jpg";
                }
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ==================== QQ 详情二次请求（应用候选时补 碟片/音轨） ====================

    /** QQ 详情回调（主线程；空串=没拿到，调用方按增量填入规则跳过） */
    public interface QqDetailCallback {
        void onResult(String disc, String trackNo);
    }

    /** musicu.fcg 详情请求（固定 u.y.qq.com——自定义 QQ 搜索地址不覆盖此域；
     *  get_song_detail_yqq 为未加签模块，浏览器 UA + Referer 可直连，实测通过。
     *  词曲作者模块（musicWiki.songInfoOfSong）已加签名墙（zzb/AES-GCM 逆向
     *  方案），作曲/作词/编曲不追——签名算法随时会变，不值当） */
    static String buildQqDetailUrl(String songmid) {
        String data = "{\"comm\":{\"ct\":19,\"cv\":0,\"uin\":0},\"req_0\":"
                + "{\"module\":\"music.pf_song_detail_svr\",\"method\":\"get_song_detail_yqq\","
                + "\"param\":{\"song_mid\":\"" + songmid + "\",\"r_type\":1}}}";
        try {
            return "https://u.y.qq.com/cgi-bin/musicu.fcg?data="
                    + URLEncoder.encode(data, "UTF-8");
        } catch (Throwable e) {
            return null;
        }
    }

    /** musicu.fcg 详情响应 → {碟片, 音轨}：req_0.data.track_info，
     *  index_cd 0 基（+1 成碟片号）、index_album 1 基（实测晴天=叶惠美第 3 首
     *  返回 index_cd=0/index_album=3）。失败/缺字段回空串 */
    static String[] parseQqDetail(String json) {
        String[] out = {"", ""};
        try {
            JSONObject root = new JSONObject(json);
            JSONObject ti = root.optJSONObject("req_0")
                    .optJSONObject("data").optJSONObject("track_info");
            if (ti == null) {
                return out;
            }
            int cd = ti.optInt("index_cd", -1);
            if (cd >= 0) {
                out[0] = String.valueOf(cd + 1);
            }
            int tr = ti.optInt("index_album", 0);
            if (tr > 0) {
                out[1] = String.valueOf(tr);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** QQ 候选应用时后台取详情补 碟片/音轨（搜索接口不返回这两个字段）。
     *  回调固定切主线程；网络失败静默降级回空串（字段保持不动） */
    public static void fetchQqDetailAsync(final Context c, final String songmid,
                                          final QqDetailCallback cb) {
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        pool.execute(new Runnable() {
            @Override
            public void run() {
                String[] r = {"", ""};
                try {
                    String url = buildQqDetailUrl(songmid);
                    if (url != null) {
                        r = parseQqDetail(httpGet(url, "https://y.qq.com/"));
                    }
                } catch (Throwable ignored) {
                }
                final String[] res = r;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onResult(res[0], res[1]);
                    }
                });
            }
        });
    }

    /** 网易云 api/search/get result.songs[] → 候选（搜索结果无封面，
     *  应用时用 songId 二次查 /api/song/detail/ 拿 picUrl） */
    static List<Candidate> parseWy(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONObject result = root.optJSONObject("result");
            if (result == null) {
                return out;
            }
            JSONArray songs = result.optJSONArray("songs");
            if (songs == null) {
                return out;
            }
            for (int i = 0; i < songs.length(); i++) {
                JSONObject o = songs.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("name", "");
                JSONArray ars = o.optJSONArray("artists");
                StringBuilder sb = new StringBuilder();
                if (ars != null) {
                    for (int j = 0; j < ars.length(); j++) {
                        String nm = ars.getJSONObject(j).optString("name", "");
                        if (!nm.isEmpty()) {
                            if (sb.length() > 0) {
                                sb.append('、');
                            }
                            sb.append(nm);
                        }
                    }
                }
                c.artist = sb.toString();
                JSONObject alb = o.optJSONObject("album");
                if (alb != null) {
                    c.album = alb.optString("name", "");
                    c.year = yearFromMs(alb.optLong("publishTime", 0));
                }
                c.durationMs = o.optLong("duration", 0);
                c.songId = String.valueOf(o.optLong("id", 0));
                c.coverUrl = null; // 搜索接口不返回 picUrl
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 网易云批量详情响应 → 按歌曲 id 回填候选 coverUrl（songs[].album.picUrl）。
     *  返回成功回填的候选数；解析失败静默返回 0（候选无封面不影响应用） */
    static int applyWyCovers(String json, List<Candidate> wyCandidates) {
        try {
            JSONArray songs = new JSONObject(json).optJSONArray("songs");
            if (songs == null) {
                return 0;
            }
            java.util.Map<String, String> idToPic = new java.util.HashMap<>();
            for (int i = 0; i < songs.length(); i++) {
                JSONObject s = songs.getJSONObject(i);
                JSONObject alb = s.optJSONObject("album");
                String pic = alb == null ? "" : alb.optString("picUrl", "");
                if (!pic.isEmpty()) {
                    idToPic.put(String.valueOf(s.optLong("id", 0)), pic);
                }
            }
            int filled = 0;
            for (Candidate c : wyCandidates) {
                String pic = idToPic.get(c.songId);
                if (pic != null) {
                    c.coverUrl = pic;
                    filled++;
                }
            }
            return filled;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Deezer /search data[] → 候选 */
    static List<Candidate> parseDeezer(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray data = root.optJSONArray("data");
            if (data == null) {
                return out;
            }
            for (int i = 0; i < data.length(); i++) {
                JSONObject o = data.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("title", "");
                JSONObject ar = o.optJSONObject("artist");
                if (ar != null) {
                    c.artist = ar.optString("name", "");
                }
                JSONObject alb = o.optJSONObject("album");
                if (alb != null) {
                    c.album = alb.optString("title", "");
                    String cv = alb.optString("cover_big", "");
                    if (cv.isEmpty()) {
                        cv = alb.optString("cover_medium", "");
                    }
                    c.coverUrl = cv.isEmpty() ? null : cv;
                }
                c.durationMs = o.optLong("duration", 0) * 1000L;
                // 搜索响应自带 track_position/disk_number（其余源搜索不给，Deezer 白送）
                int tp = o.optInt("track_position", 0);
                c.trackNo = tp > 0 ? String.valueOf(tp) : "";
                int dk = o.optInt("disk_number", 0);
                c.disc = dk > 0 ? String.valueOf(dk) : "";
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** MusicBrainz ws/2 recording 搜索 → 候选：artist-credit 名字以「、」拼接（与
     *  QQ/网易云口径一致）；首个 release 取 专辑/年份（date 前 4 位，可为空）/
     *  碟片（media.position）/音轨（track.number，黑胶 A1 类取数字）；length 毫秒。
     *  无封面（Cover Art Archive 系 archive.org，国内网络普遍不可达，不挂投机链接
     *  免得图 badge 说谎）；无歌词直取 id（应用时走酷狗搜索→lrclib 兜底链，
     *  同 iTunes/Deezer） */
    static List<Candidate> parseMbTag(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray rs = root.optJSONArray("recordings");
            if (rs == null) {
                return out;
            }
            for (int i = 0; i < rs.length(); i++) {
                JSONObject o = rs.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("title", "");
                StringBuilder sb = new StringBuilder();
                JSONArray ac = o.optJSONArray("artist-credit");
                if (ac != null) {
                    for (int k = 0; k < ac.length(); k++) {
                        JSONObject a = ac.optJSONObject(k);
                        String nm = a == null ? "" : a.optString("name", "");
                        if (nm.isEmpty()) {
                            continue;
                        }
                        if (sb.length() > 0) {
                            sb.append('、');
                        }
                        sb.append(nm);
                    }
                }
                c.artist = sb.toString();
                c.durationMs = o.optLong("length", 0);
                JSONArray rels = o.optJSONArray("releases");
                if (rels != null && rels.length() > 0) {
                    JSONObject r0 = rels.getJSONObject(0);
                    c.album = r0.optString("title", "");
                    String date = r0.optString("date", "");
                    c.year = date.length() >= 4 ? date.substring(0, 4) : "";
                    JSONArray media = r0.optJSONArray("media");
                    if (media != null && media.length() > 0) {
                        JSONObject m0 = media.getJSONObject(0);
                        int pos = m0.optInt("position", 0);
                        c.disc = pos > 0 ? String.valueOf(pos) : "";
                        JSONArray tracks = m0.optJSONArray("track");
                        if (tracks != null && tracks.length() > 0) {
                            // 搜索响应只带与该 recording 对应的一条 track（实测确认），
                            // 其 number 即本曲音轨号；黑胶 A1/B3 类取数字部分
                            c.trackNo = tracks.getJSONObject(0)
                                    .optString("number", "").replaceAll("\\D", "");
                        }
                    }
                }
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 酷狗 mobilecdn v3 → 候选：songname/singername/album_name/duration(秒)；
     *  trans_param.union_cover 的 {size} 占位→480（官方支持 150/240/400/480）。
     *  无年份/音轨/流派（酷狗不给）。songId 语义这里不填（歌词走酷狗搜索链路） */
    static List<Candidate> parseKugouTag(String json) {
        List<Candidate> out = new ArrayList<>();
        try {
            JSONObject data = new JSONObject(json).optJSONObject("data");
            if (data == null) {
                return out;
            }
            JSONArray info = data.optJSONArray("info");
            if (info == null) {
                return out;
            }
            for (int i = 0; i < info.length(); i++) {
                JSONObject o = info.getJSONObject(i);
                Candidate c = new Candidate();
                c.title = o.optString("songname", "");
                c.artist = o.optString("singername", "");
                c.album = o.optString("album_name", "");
                c.durationMs = o.optLong("duration", 0) * 1000L;
                JSONObject tp = o.optJSONObject("trans_param");
                if (tp != null) {
                    String uc = tp.optString("union_cover", "");
                    if (!uc.isEmpty()) {
                        c.coverUrl = uc.contains("{size}")
                                ? uc.replace("{size}", "480") : uc;
                    }
                }
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 酷我 r.s → 候选：单引号 JSON 清洗（'→"、&nbsp;→空格）；
     *  MUSICRID MUSIC_xxx → songId（歌词直取用）；SONGNAME/ARTIST/ALBUM/DURATION；
     *  web_timingonline 前 4 位=年份（部分条目为空）。值内撇号破坏结构时整体丢弃 */
    static List<Candidate> parseKuwoTag(String raw) {
        List<Candidate> out = new ArrayList<>();
        try {
            String json = raw.replace('\'', '"').replace("&nbsp;", " ");
            JSONArray arr = new JSONObject(json).optJSONArray("abslist");
            if (arr == null) {
                return out;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String rid = o.optString("MUSICRID", "");
                String id = rid.startsWith("MUSIC_") ? rid.substring(6) : "";
                String name = o.optString("SONGNAME", "");
                if (id.isEmpty() || name.isEmpty()) {
                    continue;
                }
                Candidate c = new Candidate();
                c.songId = id;
                c.title = name;
                c.artist = o.optString("ARTIST", "");
                c.album = o.optString("ALBUM", "");
                try {
                    c.durationMs = Long.parseLong(o.optString("DURATION", "0")) * 1000L;
                } catch (Throwable ignored) {
                }
                String rel = o.optString("web_timingonline", "");
                c.year = rel.length() >= 4 ? rel.substring(0, 4) : "";
                if (!c.title.isEmpty()) {
                    out.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ==================== 评分与排序（纯静态，单测覆盖） ====================

    /** 距离词归一的比较串：去首尾空白、小写、压空白（标题/歌手匹配用） */
    static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    static String yearFromSec(long sec) {
        return yearFromMs(sec * 1000L);
    }

    static String yearFromMs(long ms) {
        if (ms <= 0) {
            return "";
        }
        return String.format(Locale.US, "%tY", ms);
    }

    static int scoreOf(Candidate c, String localTitle, String localArtist, int localDurationSec) {
        int s = 0;
        String lt = norm(localTitle);
        String ct = norm(c.title);
        if (!lt.isEmpty() && !ct.isEmpty()) {
            if (ct.equals(lt)) {
                s += 100;
            } else if (ct.contains(lt) || lt.contains(ct)) {
                s += 60; // "晴天 (Live)" / "晴天（伴奏版）" 类包含命中
            }
        }
        String la = norm(localArtist);
        String ca = norm(c.artist);
        if (!la.isEmpty() && !ca.isEmpty()) {
            if (ca.equals(la)) {
                s += 80;
            } else if (ca.contains(la) || la.contains(ca)) {
                s += 40;
            }
        }
        if (localDurationSec > 0 && c.durationMs > 0) {
            int diff = Math.abs(localDurationSec - (int) (c.durationMs / 1000L));
            if (diff <= 5) {
                s += 40 - diff * 2;
            } else if (diff <= 15) {
                s += 15;
            } else if (diff > 30) {
                s -= 20; // 时长明显不符（同名翻唱/Live/铃声）压后
            }
        }
        return s;
    }

    /** 就地评分+排序（分高在前；并列稳定保序） */
    static void scoreAndSort(List<Candidate> list, String localTitle, String localArtist,
                             int localDurationSec) {
        if (list == null) {
            return;
        }
        for (Candidate c : list) {
            c.score = scoreOf(c, localTitle, localArtist, localDurationSec);
        }
        Collections.sort(list, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return Integer.compare(b.score, a.score);
            }
        });
    }

    /** mm:ss 展示（候选行用） */
    public static String fmtDuration(long ms) {
        long sec = ms / 1000L;
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    // ==================== 应用期二次请求 ====================

    /** 候选列表缩略图低清 URL（节省流量与内存，应用时仍用原始高清地址）：
     *  QQ 800→300 / 酷狗 480→150 / iTunes 600→100 / Deezer 500→250；
     *  不匹配的地址原样返回（自定义镜像等），无封面返回 null（占位图） */
    public static String thumbUrlOf(Candidate c) {
        if (c == null || c.coverUrl == null || c.coverUrl.isEmpty()) {
            return null;
        }
        String u = c.coverUrl;
        if (!u.isEmpty()) {
            if (SRC_QQ.equals(c.sourceId)) {
                return u.replace("R800x800M000", "R300x300M000");
            }
            if (SRC_KUGOU.equals(c.sourceId)) {
                return u.replace("/480/", "/150/");
            }
        }
        if (u.contains("600x600bb")) {
            return u.replace("600x600bb", "100x100bb");
        }
        if (u.contains("/500x500")) {
            return u.replace("/500x500", "/250x250");
        }
        return u;
    }

    /** 下载封面字节（候选选中应用时；失败返回 null） */
    public static byte[] downloadImage(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            try {
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", UA);
                if (conn.getResponseCode() != 200) {
                    return null;
                }
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                in.close();
                byte[] raw = bos.toByteArray();
                return raw.length == 0 ? null : raw;
            } finally {
                conn.disconnect();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** 网易云歌曲详情 → 封面 picUrl（搜索结果无封面，选中应用时二次查） */
    public static String fetchWyCoverUrl(String base, String songId) {
        try {
            String json = httpGet(base + "/api/song/detail/?ids=%5B" + songId + "%5D", null);
            JSONObject root = new JSONObject(json);
            JSONArray songs = root.optJSONArray("songs");
            if (songs != null && songs.length() > 0) {
                JSONObject alb = songs.getJSONObject(0).optJSONObject("album");
                if (alb != null) {
                    String u = alb.optString("picUrl", "");
                    return u.isEmpty() ? null : u;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
