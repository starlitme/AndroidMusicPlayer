package com.starlitme.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 歌单存储：SP + JSON 单文件承载全部歌单（独立于音频文件存在）。
 *
 * 数据模型（核心需求：没有歌曲文件，歌曲信息也在）：
 * - 歌单 = 元信息（id/名称/创建时间/封面色）+ 曲目条目列表
 * - 曲目条目 = 元数据快照（歌名/歌手/专辑/时长/stableKey），不依赖文件存在；
 *   本地文件删除后再导入/重扫，按 stableKey 自动重链
 *
 * 匹配规则（由 PlaylistDetailActivity 消费）：用 stableKey 与 MusicService
 * 的 musicList 比对——匹配到则可播/显示正常，未匹配仅展示（灰态）不可播。
 *
 * 重扫同步：MusicService.rescan 后调用 relinkAll——条目 stableKey 永不变
 * （文件在=可播，文件删=保留元数据等回来），歌单永不因文件变动丢内容。
 */
public final class PlaylistStore {

    private static final String PREFS = MusicService.PREFS_NAME;
    private static final String KEY_PLAYLISTS = "playlists_json";

    /** 默认歌单「我喜欢的音乐」：固定 id（非 UUID），永远存在且置顶，不可删/不可改名 */
    public static final String FAVORITE_ID = "favorite";
    public static final String FAVORITE_NAME = "我喜欢的音乐";
    /** 默认歌单兜底色（品牌红；列表头像实际为 UI 层粉白渐变+红心，此色仅存储/导出兜底用） */
    public static final int FAVORITE_COLOR = 0xFFC20C0C;

    /** 是否默认歌单（我喜欢的音乐） */
    public static boolean isFavorite(Playlist p) {
        return p != null && FAVORITE_ID.equals(p.id);
    }

    private PlaylistStore() {
    }

    /** 歌单曲目条目：元数据快照（文件不存在也保留） */
    public static class Entry {
        public String song;      // 歌名
        public String singer;    // 歌手
        public String album;     // 专辑
        public String duration;  // 时长（展示格式 mm:ss）
        public String stableKey; // 匹配凭据（与 MusicService 同口径：uri 优先退 path）

        public Entry() {
        }

        public Entry(String song, String singer, String album,
                     String duration, String stableKey) {
            this.song = song;
            this.singer = singer;
            this.album = album;
            this.duration = duration;
            this.stableKey = stableKey;
        }
    }

    /** 单个歌单 */
    public static class Playlist {
        public String id;        // UUID（重命名不变，导出导入不变）
        public String name;      // 歌单名
        public long createdAt;   // 创建时间 epoch 毫秒
        /** 封面色（int 色值字符串）：歌单列表头像底色（无封面图时用色块+首字，
         *  对齐播放器整体矢量风格） */
        public int color;
        /** 自定义封面：JPEG base64（详情页相册选图，长边≤720/质量85 控制 SP 体积；
         *  null=未设置，显示顺序=自定义封面 > 首曲封面 > 色块） */
        public String cover;
        public List<Entry> entries = new ArrayList<>();
    }

    // ==================== 读写 ====================

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 全部歌单（默认歌单置顶，其后新建在前按创建时间倒序） */
    public static List<Playlist> loadAll(Context c) {
        List<Playlist> out = new ArrayList<>();
        try {
            String json = prefs(c).getString(KEY_PLAYLISTS, null);
            if (json != null && !json.isEmpty()) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject po = arr.getJSONObject(i);
                    Playlist p = new Playlist();
                    p.id = po.optString("id", UUID.randomUUID().toString());
                    p.name = po.optString("name", "未命名歌单");
                    p.createdAt = po.optLong("createdAt", System.currentTimeMillis());
                    p.color = Integer.parseInt(po.optString("color",
                            String.valueOf(0xFFCC3333)));
                    String cv = po.optString("cover", null);
                    p.cover = (cv == null || cv.isEmpty()) ? null : cv;
                    JSONArray es = po.optJSONArray("entries");
                    if (es != null) {
                        for (int j = 0; j < es.length(); j++) {
                            JSONObject eo = es.getJSONObject(j);
                            Entry e = new Entry();
                            e.song = eo.optString("song", "");
                            e.singer = eo.optString("singer", "");
                            e.album = eo.optString("album", "");
                            e.duration = eo.optString("duration", "");
                            e.stableKey = eo.optString("key", "");
                            p.entries.add(e);
                        }
                    }
                    out.add(p);
                }
            }
        } catch (Throwable ignored) {
        }
        ensureFavorite(out);
        return out;
    }

    /** 修补默认歌单：永远存在且置顶（内存保证，随首次写操作自然落盘）：
     *  1. 已有固定 id 的歌单 → 移到首位；
     *  2. 没有但存在同名自建歌单（老数据） → 收编：改固定 id 并置顶（曲目保留）；
     *  3. 完全没有 → 内核构造一个空默认歌单置顶（不落盘，写操作时持久化，幂等） */
    private static void ensureFavorite(List<Playlist> out) {
        if (!out.isEmpty() && FAVORITE_ID.equals(out.get(0).id)) {
            return;
        }
        Playlist fav = null;
        for (java.util.Iterator<Playlist> it = out.iterator(); it.hasNext(); ) {
            Playlist p = it.next();
            if (FAVORITE_ID.equals(p.id) || FAVORITE_NAME.equals(p.name)) {
                fav = p;
                it.remove();
                break;
            }
        }
        if (fav == null) {
            fav = new Playlist();
            fav.createdAt = System.currentTimeMillis();
        }
        fav.id = FAVORITE_ID;
        fav.name = FAVORITE_NAME;
        fav.color = FAVORITE_COLOR;
        out.add(0, fav);
    }

    /** 全量落盘（任何歌单变动后调用） */
    public static void saveAll(Context c, List<Playlist> list) {
        // 默认歌单永远排第一（存储顺序与展示顺序一致）
        for (int i = 0; i < list.size(); i++) {
            if (FAVORITE_ID.equals(list.get(i).id)) {
                if (i > 0) {
                    list.add(0, list.remove(i));
                }
                break;
            }
        }
        try {
            JSONArray arr = new JSONArray();
            for (Playlist p : list) {
                JSONObject po = new JSONObject();
                po.put("id", p.id);
                po.put("name", p.name);
                po.put("createdAt", p.createdAt);
                po.put("color", String.valueOf(p.color));
                if (p.cover != null) {
                    po.put("cover", p.cover);
                }
                JSONArray es = new JSONArray();
                for (Entry e : p.entries) {
                    JSONObject eo = new JSONObject();
                    eo.put("song", e.song);
                    eo.put("singer", e.singer);
                    eo.put("album", e.album);
                    eo.put("duration", e.duration);
                    eo.put("key", e.stableKey);
                    es.put(eo);
                }
                po.put("entries", es);
                arr.put(po);
            }
            prefs(c).edit().putString(KEY_PLAYLISTS, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    // ==================== CRUD 工具 ====================

    /** 新建歌单（自动落盘），返回新歌单 */
    public static Playlist create(Context c, String name) {
        List<Playlist> all = loadAll(c);
        Playlist p = new Playlist();
        p.id = UUID.randomUUID().toString();
        p.name = name == null || name.trim().isEmpty() ? "未命名歌单" : name.trim();
        p.createdAt = System.currentTimeMillis();
        // 封面色：固定色板轮转（避开主题红，用一组沉稳色）
        int[] palettes = {0xFF5C8AE6, 0xFF53B37D, 0xFFB8865C,
                0xFF8A7AD8, 0xFF4CA8B8, 0xFFC07AB8};
        p.color = palettes[(int) (p.createdAt % palettes.length)];
        all.add(0, p);
        saveAll(c, all);
        return p;
    }

    /** 按 id 查歌单 */
    public static Playlist find(Context c, String id) {
        if (id == null) {
            return null;
        }
        for (Playlist p : loadAll(c)) {
            if (id.equals(p.id)) {
                return p;
            }
        }
        return null;
    }

    /** 更新单个歌单（按 id 替换后落盘） */
    public static void update(Context c, Playlist target) {
        List<Playlist> all = loadAll(c);
        for (int i = 0; i < all.size(); i++) {
            if (target.id.equals(all.get(i).id)) {
                all.set(i, target);
                break;
            }
        }
        saveAll(c, all);
    }

    /** 删除歌单 */
    public static void delete(Context c, String id) {
        List<Playlist> all = loadAll(c);
        for (int i = all.size() - 1; i >= 0; i--) {
            if (id.equals(all.get(i).id)) {
                all.remove(i);
            }
        }
        saveAll(c, all);
    }

    /** 追加曲目到歌单（查重：同 stableKey 已存在则跳过），返回是否新增 */
    public static boolean addEntry(Context c, String playlistId, Entry e) {
        Playlist p = find(c, playlistId);
        if (p == null || e == null || e.stableKey == null) {
            return false;
        }
        for (Entry exists : p.entries) {
            if (e.stableKey.equals(exists.stableKey)) {
                return false;
            }
        }
        p.entries.add(e);
        update(c, p);
        return true;
    }

    /** 按曲目 stableKey 判断是否已在歌单中（喜欢态查询用） */
    public static boolean containsEntry(Context c, String playlistId, String stableKey) {
        Playlist p = find(c, playlistId);
        if (p == null || stableKey == null) {
            return false;
        }
        for (Entry e : p.entries) {
            if (stableKey.equals(e.stableKey)) {
                return true;
            }
        }
        return false;
    }

    /** 从歌单移除曲目（按 stableKey），返回是否有移除发生 */
    public static boolean removeEntry(Context c, String playlistId, String stableKey) {
        Playlist p = find(c, playlistId);
        if (p == null || stableKey == null) {
            return false;
        }
        boolean removed = false;
        for (java.util.Iterator<Entry> it = p.entries.iterator(); it.hasNext(); ) {
            if (stableKey.equals(it.next().stableKey)) {
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            update(c, p);
        }
        return removed;
    }

    // ==================== 导入导出 ====================

    /** 导出为 JSON 串（含全部歌单元数据，无文件依赖） */
    public static String exportJson(Context c, String playlistId) {
        Playlist p = find(c, playlistId);
        if (p == null) {
            return null;
        }
        try {
            JSONObject root = new JSONObject();
            root.put("format", "musicplayer-playlist");
            root.put("version", 1);
            root.put("name", p.name);
            root.put("createdAt", p.createdAt);
            root.put("color", String.valueOf(p.color));
            if (p.cover != null) {
                root.put("cover", p.cover);
            }
            JSONArray es = new JSONArray();
            for (Entry e : p.entries) {
                JSONObject eo = new JSONObject();
                eo.put("song", e.song);
                eo.put("singer", e.singer);
                eo.put("album", e.album);
                eo.put("duration", e.duration);
                eo.put("key", e.stableKey);
                es.put(eo);
            }
            root.put("entries", es);
            return root.toString(2);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从 JSON 串导入歌单（新建副本，id 重新生成防冲突），返回歌单或 null */
    public static Playlist importJson(Context c, String json) {
        try {
            JSONObject root = new JSONObject(json);
            if (!"musicplayer-playlist".equals(root.optString("format"))) {
                return null;
            }
            Playlist p = new Playlist();
            p.id = UUID.randomUUID().toString();
            String base = root.optString("name", "导入歌单");
            p.name = uniqueName(c, base);
            p.createdAt = System.currentTimeMillis();
            try {
                p.color = Integer.parseInt(root.optString("color",
                        String.valueOf(0xFF5C8AE6)));
            } catch (NumberFormatException e1) {
                p.color = 0xFF5C8AE6;
            }
            String cv = root.optString("cover", null);
            p.cover = (cv == null || cv.isEmpty()) ? null : cv;
            JSONArray es = root.optJSONArray("entries");
            if (es != null) {
                for (int j = 0; j < es.length(); j++) {
                    JSONObject eo = es.getJSONObject(j);
                    Entry e = new Entry();
                    e.song = eo.optString("song", "");
                    e.singer = eo.optString("singer", "");
                    e.album = eo.optString("album", "");
                    e.duration = eo.optString("duration", "");
                    e.stableKey = eo.optString("key", "");
                    if (!e.stableKey.isEmpty()) {
                        p.entries.add(e);
                    }
                }
            }
            List<Playlist> all = loadAll(c);
            all.add(0, p);
            saveAll(c, all);
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 同名歌单自动加后缀（导入多份时不互相覆盖） */
    private static String uniqueName(Context c, String base) {
        List<Playlist> all = loadAll(c);
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Playlist p : all) {
            names.add(p.name);
        }
        if (!names.contains(base)) {
            return base;
        }
        int n = 2;
        while (names.contains(base + " (" + n + ")")) {
            n++;
        }
        return base + " (" + n + ")";
    }
}
