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
    /** 默认歌单兜底色（品牌红统一亮红 #EC4141；列表头像实际为 UI 层粉白渐变+红心，此色仅存储/导出兜底用） */
    public static final int FAVORITE_COLOR = 0xFFEC4141;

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
        /** 导入回执计数（transient 不落盘）：批量合集一次导入的歌单总数，
         *  UI toast 区分单/批展示用 */
        public transient int importCount;
        /** 导入时 JSON 携带的收藏标记（transient 不落盘）：导出默认歌单时写入
         *  favorite:true，导入分流用（收藏空 → 原地恢复，不建带后缀副本） */
        public transient boolean favoriteMark;
        /** 导入回执：本次导入包含“收藏标记备份的原地恢复”（transient 不落盘） */
        public transient boolean restoredFavorite;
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

    // ==================== 手动排序（歌单页拖动） ====================

    /** 手动排序的 id 序列（JSON 数组串）。未设置过 = 走原生序（收藏置顶 + 新建在前） */
    private static final String KEY_PLAYLIST_ORDER = "playlist_order_json";

    /** 读取手动排序 id 序列；未设置/为空返回 null（调用方据此显示"默认顺序"） */
    public static List<String> loadOrder(Context c) {
        String json = prefs(c).getString(KEY_PLAYLIST_ORDER, null);
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            JSONArray arr = new JSONArray(json);
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.optString(i, "");
                if (!id.isEmpty()) {
                    out.add(id);
                }
            }
            return out.isEmpty() ? null : out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 保存手动排序（默认歌单不参与、恒置顶；空序列也落盘，表示"已切到手动但无他项"） */
    public static void saveOrder(Context c, List<String> ids) {
        JSONArray arr = new JSONArray();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.isEmpty()) {
                    arr.put(id);
                }
            }
        }
        prefs(c).edit().putString(KEY_PLAYLIST_ORDER, arr.toString()).apply();
    }

    /** 清除手动排序：恢复原生序（收藏置顶 + 新建在前） */
    public static void clearOrder(Context c) {
        prefs(c).edit().remove(KEY_PLAYLIST_ORDER).apply();
    }

    /**
     * 按手动排序重排（原地改 list）。
     *  - 默认歌单：恒置顶第 0 行；
     *  - 序列里有的：按序列顺序；
     *  - 序列里没有的（新创建/新导入的歌单）：按创建时间倒序插在默认歌单之后
     *    （与默认序的"新建在前"一致，不因为切了手动就沉到最底）。
     * 未设置过手动排序时原样不动，返回 false。
     */
    public static boolean applySavedOrder(Context c, List<Playlist> list) {
        List<String> order = loadOrder(c);
        if (order == null || list == null || list.size() <= 1) {
            return false;
        }
        final java.util.Map<String, Integer> pos = new java.util.HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            pos.put(order.get(i), i);
        }
        Playlist fav = null;
        List<Playlist> known = new ArrayList<>();
        List<Playlist> fresh = new ArrayList<>();
        for (Playlist p : list) {
            if (p == null) {
                continue;
            }
            if (isFavorite(p)) {
                fav = p;
            } else if (pos.containsKey(p.id)) {
                known.add(p);
            } else {
                fresh.add(p);
            }
        }
        if (known.isEmpty() && fresh.isEmpty()) {
            return false;
        }
        java.util.Collections.sort(fresh, new java.util.Comparator<Playlist>() {
            @Override
            public int compare(Playlist a, Playlist b) {
                int cmp = Long.compare(b.createdAt, a.createdAt); // 新建在前
                if (cmp == 0) {
                    cmp = nullSafe(a.name).compareTo(nullSafe(b.name));
                }
                return cmp;
            }
        });
        java.util.Collections.sort(known, new java.util.Comparator<Playlist>() {
            @Override
            public int compare(Playlist a, Playlist b) {
                return Integer.compare(pos.get(a.id), pos.get(b.id));
            }
        });
        list.clear();
        if (fav != null) {
            list.add(fav);
        }
        list.addAll(fresh);
        list.addAll(known);
        return true;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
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
            return playlistToJson(p).toString(2);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 歌单 → JSON 对象（自家单歌单导出结构；批量合集复用同构）。
     *  默认歌单额外写入 favorite:true（导入端据此识别“收藏备份”）；
     *  包级可见：单测直接调用 */
    static JSONObject playlistToJson(Playlist p) throws org.json.JSONException {
        JSONObject root = new JSONObject();
        root.put("format", "musicplayer-playlist");
        root.put("version", 1);
        root.put("name", p.name);
        if (isFavorite(p)) {
            root.put("favorite", true);
        }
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
        return root;
    }

    // ==================== 批量导出导入（多选歌单合集） ====================

    /** 自家批量合集容器的 format 标记（区别于单歌单 musicplayer-playlist） */
    public static final String FMT_BATCH = "musicplayer-playlists";

    /** 多选歌单批量导出：全部选中歌单打包为一个 JSON 合集（自家批量格式，
     *  单文件一次存下；可整包导回——importAny 自动识别逐个建副本） */
    public static String exportJsonBatch(List<Playlist> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject();
            root.put("format", FMT_BATCH);
            root.put("version", 1);
            JSONArray ps = new JSONArray();
            for (Playlist p : list) {
                ps.put(playlistToJson(p));
            }
            root.put("playlists", ps);
            return root.toString(2);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从 JSON 串导入歌单（新建副本，id 重新生成防冲突），返回歌单或 null */
    public static Playlist importJson(Context c, String json) {
        try {
            Playlist p = playlistFromJson(new JSONObject(json));
            if (p == null) {
                return null;
            }
            p.name = uniqueName(c, p.name);
            List<Playlist> all = loadAll(c);
            all.add(0, p);
            saveAll(c, all);
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 批量导入（自家合集格式）：逐个歌单新建副本（id 重生成、同名加后缀），
     *  一次落盘；返回首个歌单，importCount=本次导入总数（回执展示用）。
     *  特例：带收藏标记的歌单（默认歌单导出备份）在收藏当前为空时原地恢复
     *  ——整份并入默认收藏（stableKey 去重）不建副本；收藏非空则照旧新建
     *  副本（名字自动加后缀，不覆盖、不弹窗打扰） */
    public static Playlist importJsonBatch(Context c, String json) {
        try {
            JSONObject root = new JSONObject(json);
            if (!FMT_BATCH.equals(root.optString("format"))) {
                return null;
            }
            JSONArray ps = root.optJSONArray("playlists");
            if (ps == null || ps.length() == 0) {
                return null;
            }
            List<Playlist> all = loadAll(c);
            java.util.Set<String> names = new java.util.HashSet<>();
            Playlist fav = null;
            for (Playlist p : all) {
                names.add(p.name);
                if (FAVORITE_ID.equals(p.id)) {
                    fav = p;
                }
            }
            // 收藏标记备份的自动恢复条件：收藏当前为空（新装机器导入备份的
            // 典型场景）；favKeys 用于并入去重
            boolean favRecoverable = fav != null && fav.entries.isEmpty();
            java.util.Set<String> favKeys = new java.util.HashSet<>();
            if (fav != null) {
                for (Entry e : fav.entries) {
                    favKeys.add(e.stableKey);
                }
            }
            boolean favMerged = false;
            // 按文件内顺序收集后整批插到头部（逐个 add(0) 会把首个歌单倒到最后）
            List<Playlist> imported = new ArrayList<>();
            Playlist first = null;
            int count = 0;
            for (int i = 0; i < ps.length(); i++) {
                Playlist p = playlistFromJson(ps.getJSONObject(i));
                if (p == null) {
                    continue;
                }
                if (p.favoriteMark && favRecoverable) {
                    // 收藏备份 + 收藏为空：原地整份恢复（不建副本、不占名字）
                    for (Entry e : p.entries) {
                        if (e.stableKey != null && !e.stableKey.isEmpty()
                                && favKeys.add(e.stableKey)) {
                            fav.entries.add(e);
                        }
                    }
                    favMerged = true;
                    count++;
                    if (first == null) {
                        first = fav;
                    }
                    continue;
                }
                p.name = uniqueName(names, p.name);
                names.add(p.name);
                imported.add(p);
                if (first == null) {
                    first = p;
                }
                count++;
            }
            if (first == null) {
                return null;
            }
            if (!imported.isEmpty()) {
                all.addAll(0, imported);
            }
            saveAll(c, all); // 收藏恢复也要落盘（无新增时 saveAll 幂等无害）
            first.importCount = count;
            first.restoredFavorite = favMerged;
            return first;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 单歌单 JSON 是否带收藏标记（导入预分流：收藏空时可原地恢复） */
    public static boolean isFavoriteJson(String text) {
        try {
            JSONObject root = new JSONObject(text);
            return "musicplayer-playlist".equals(root.optString("format"))
                    && root.optBoolean("favorite", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 解析单歌单 JSON 的条目（不落盘；收藏标记备份的预解析用），失败返回 null */
    public static List<Entry> parseJsonEntries(String text) {
        try {
            Playlist p = playlistFromJson(new JSONObject(text));
            return p == null ? null : p.entries;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 默认收藏歌单当前是否为空（导入分流：空 → 带标记备份直接原地恢复） */
    public static boolean isFavoriteEmpty(Context c) {
        for (Playlist p : loadAll(c)) {
            if (FAVORITE_ID.equals(p.id)) {
                return p.entries.isEmpty();
            }
        }
        return true; // 理论不可达：loadAll 的 ensureFavorite 保证收藏存在
    }

    /** 合并条目进默认收藏歌单（按 stableKey 去重、重复跳过），返回实际新增条数 */
    public static int mergeIntoFavorite(Context c, List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        List<Playlist> all = loadAll(c);
        Playlist fav = null;
        for (Playlist p : all) {
            if (FAVORITE_ID.equals(p.id)) {
                fav = p;
                break;
            }
        }
        if (fav == null) {
            return 0; // 理论不可达
        }
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (Entry e : fav.entries) {
            keys.add(e.stableKey);
        }
        int added = 0;
        for (Entry e : entries) {
            if (e.stableKey != null && !e.stableKey.isEmpty() && keys.add(e.stableKey)) {
                fav.entries.add(e);
                added++;
            }
        }
        if (added > 0) {
            saveAll(c, all);
        }
        return added;
    }

    /** JSON 对象 → 歌单（id 重生成、字段宽表解析；不落盘不查重），
     *  非自家单歌单格式返回 null（单/批导出共用） */
    static Playlist playlistFromJson(JSONObject root) {
        try {
            if (!"musicplayer-playlist".equals(root.optString("format"))) {
                return null;
            }
            Playlist p = new Playlist();
            p.id = UUID.randomUUID().toString();
            p.name = root.optString("name", "导入歌单");
            p.favoriteMark = root.optBoolean("favorite", false);
            p.createdAt = root.optLong("createdAt", System.currentTimeMillis());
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
        return uniqueName(names, base);
    }

    /** 名字集上的后缀唯一化（批量导入在同一内存名集上逐个判重，不重复读盘） */
    private static String uniqueName(java.util.Set<String> names, String base) {
        if (!names.contains(base)) {
            return base;
        }
        int n = 2;
        while (names.contains(base + " (" + n + ")")) {
            n++;
        }
        return base + " (" + n + ")";
    }

    // ==================== 多格式导入导出（JSON/M3U/M3U8/TXT/CSV） ====================

    /** 导出格式：JSON（全信息备份，本 App 可无损重导入） */
    public static final String FMT_JSON = "json";
    /** 导出格式：M3U8（播放器通用清单，UTF-8，内容与 M3U 一致仅扩展名差异） */
    public static final String FMT_M3U8 = "m3u8";
    /** 导出格式：M3U（播放器通用清单，传统通用扩展名） */
    public static final String FMT_M3U = "m3u";
    /** 导出格式：TXT（纯文本人读分享） */
    public static final String FMT_TXT = "txt";
    /** 导出格式：CSV（表格，Excel/WPS 可直接打开） */
    public static final String FMT_CSV = "csv";

    /**
     * 按格式导出歌单为文本（找不到歌单/异常返回 null）。
     * - json：完整元数据（与 exportJson 同）
     * - m3u/m3u8：每首两行——#EXTINF:秒,歌手 - 歌名 + 文件名（其他播放器
     *   导入时可按 EXTINF 元数据/文件名匹配本地库；分享与互通的标准格式）
     * - txt：『歌单名（N 首）』+『序号. 歌名 - 歌手』逐行
     * - csv：表头『序号,歌名,歌手,专辑,时长』一行一首
     */
    public static String exportText(Context c, String playlistId, String fmt) {
        Playlist p = find(c, playlistId);
        if (p == null) {
            return null;
        }
        if (FMT_JSON.equals(fmt)) {
            return exportJson(c, playlistId);
        }
        StringBuilder sb = new StringBuilder();
        if (FMT_M3U8.equals(fmt) || FMT_M3U.equals(fmt)) {
            sb.append("#EXTM3U\n");
            for (Entry e : p.entries) {
                sb.append("#EXTINF:").append(timeToSec(e.duration))
                        .append(",").append(e.singer).append(" - ").append(e.song).append("\n");
                sb.append(safeFileName(e.song)).append(".mp3\n");
            }
        } else if (FMT_CSV.equals(fmt)) {
            sb.append("序号,歌名,歌手,专辑,时长\n");
            int i = 1;
            for (Entry e : p.entries) {
                sb.append(i++).append(',').append(csvCell(e.song)).append(',')
                        .append(csvCell(e.singer)).append(',')
                        .append(csvCell(e.album)).append(',').append(e.duration).append('\n');
            }
        } else { // TXT
            sb.append(p.name).append("（").append(p.entries.size()).append(" 首）\n");
            int i = 1;
            for (Entry e : p.entries) {
                sb.append(i++).append(". ").append(e.song).append(" - ")
                        .append(e.singer).append('\n');
            }
        }
        return sb.toString();
    }

    /** CSV 单元格：含逗号/引号/换行加双引号包裹（内嵌引号翻倍，标准转义） */
    private static String csvCell(String s) {
        if (s == null) {
            return "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    /** "mm:ss" → 秒（解析失败按 0，EXTINF 容忍 -1 但多数播放器 0 更安全） */
    private static int timeToSec(String mmss) {
        if (mmss == null || mmss.isEmpty()) {
            return 0;
        }
        try {
            String[] ps = mmss.split(":");
            int sec = 0;
            for (String part : ps) {
                sec = sec * 60 + Integer.parseInt(part.trim());
            }
            return sec;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 秒 → "mm:ss"（超 1h 保守 "mm:ss" 全分钟数折叠，与库内时长格式对齐） */
    private static String secToTime(int sec) {
        if (sec < 0) {
            sec = 0;
        }
        return String.format(java.util.Locale.CHINA, "%02d:%02d", sec / 60, sec % 60);
    }

    /** 文件名安全化（M3U 资源行用） */
    private static String safeFileName(String s) {
        return s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /** 去扩展名（导入时文件名兜底歌单名用） */
    private static String stripExt(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /**
     * 自动识别格式并导入（JSON 用内部歌单名；M3U/M3U8/TXT/CSV 无名容器，
     * 用文件名做歌单名）。识别不了/解析零条目返回 null。
     * 解析出的条目仅含元数据（stableKey 空）：详情页匹配时自动走
     * 歌名+歌手兜底（与跨设备 JSON 同链路）。
     */
    public static Playlist importAny(Context c, String text, String fileName) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            return null;
        }
        // JSON 族（{ 或 [ 开头）：先自家单歌单格式，再自家批量合集（多选
        // 歌单导出的整包），再外来 App 导出格式——宽松嗅探；都不成即失败，
        // 不落到文本解析（防 JSON 字符串里的『1. x - y』误判成条目）
        if (t.startsWith("{") || t.startsWith("[")) {
            Playlist p = importJson(c, text);
            if (p != null) {
                return p;
            }
            p = importJsonBatch(c, text);
            if (p != null) {
                return p;
            }
            return importForeignJson(c, text, fileName);
        }
        List<Entry> parsed = null;
        if (t.contains("#EXTM3U") || t.contains("#EXTINF")) {
            parsed = parseM3u(t); // M3U 与 M3U8 语法一致，同一解析
        } else if (t.contains("序号,歌名,歌手") || t.contains("序号，歌名，歌手")) {
            parsed = parseCsv(t);
        } else {
            parsed = parsePlainList(t); // TXT：『序号. 歌名 - 歌手』（兼容同类手写清单）
        }
        if (parsed == null || parsed.isEmpty()) {
            return null;
        }
        String base = stripExt(fileName).trim();
        if (base.isEmpty()) {
            base = "导入歌单";
        }
        Playlist p = new Playlist();
        p.id = UUID.randomUUID().toString();
        p.name = uniqueName(c, base);
        p.createdAt = System.currentTimeMillis();
        p.entries.addAll(parsed);
        List<Playlist> all = loadAll(c);
        all.add(0, p);
        saveAll(c, all);
        return p;
    }

    // ==================== 外来 JSON 歌单（宽松嗅探） ====================

    /** 条目歌名字段候选（按主流 App 命名惯例）：网易云 name / QQ songName /
     *  通用 title/song/musicName */
    private static final String[] FKEY_SONG = {
            "song", "name", "title", "songName", "musicName"};
    /** 条目歌手字段候选（字符串形态） */
    private static final String[] FKEY_SINGER = {
            "singer", "artist", "singerName", "artistName"};
    /** 歌手数组字段候选（对象数组形态：网易云 ar / QQ singer / 通用 artists） */
    private static final String[] FKEY_SINGERS_ARR = {"singer", "artists", "ar"};
    /** 专辑字段候选 */
    private static final String[] FKEY_ALBUM = {
            "albumName", "album", "al"};
    /** 条目容器键候选（根对象的子数组） */
    private static final String[] FKEY_ARRAYS = {
            "tracks", "songs", "list", "musics", "musicList", "entries", "songlist"};
    /** 歌单名字段候选（根/playlist/data 对象） */
    private static final String[] FKEY_PL_NAME = {"name", "title", "dissname"};

    /**
     * 外来 JSON 歌单导入（网易云/QQ 音乐/常用工具导出格式宽松嗅探）。
     * 不认 schema 只认结构：找到"对象数组且元素含歌名特征字段"即当曲目
     * 列表（常见包装 playlist.tracks / data.list / result.songs 等都扫得到），
     * 条目字段宽表逐名尝试。解析不出零条目返回 null。
     * 条目无 stableKey：详情页自动走歌名+歌手兜底匹配。
     */
    private static Playlist importForeignJson(Context c, String text, String fileName) {
        try {
            Object root = new org.json.JSONTokener(text).nextValue();
            List<JSONObject> items = new ArrayList<>();
            String plName = null;
            if (root instanceof JSONArray) {
                collectItemObjects((JSONArray) root, items);
            } else if (root instanceof JSONObject) {
                JSONObject obj = (JSONObject) root;
                plName = firstNonEmpty(jsonStr(obj, FKEY_PL_NAME));
                JSONArray arr = findItemArray(obj, 0);
                if (arr != null) {
                    collectItemObjects(arr, items);
                }
                if (plName == null || plName.isEmpty()) {
                    // 包装层歌单名：playlist.name / data.name / data.dissname
                    JSONObject wrap = obj.optJSONObject("playlist");
                    if (wrap == null) {
                        wrap = obj.optJSONObject("data");
                    }
                    if (wrap == null) {
                        wrap = obj.optJSONObject("result");
                    }
                    if (wrap != null) {
                        plName = firstNonEmpty(jsonStr(wrap, FKEY_PL_NAME));
                    }
                }
            }
            if (items.isEmpty()) {
                return null;
            }
            String base = (plName != null && !plName.trim().isEmpty()) ? plName.trim()
                    : stripExt(fileName).trim();
            if (base.isEmpty()) {
                base = "导入歌单";
            }
            Playlist p = new Playlist();
            p.id = UUID.randomUUID().toString();
            p.name = uniqueName(c, base);
            p.createdAt = System.currentTimeMillis();
            for (JSONObject it : items) {
                Entry e = entryFromForeignJson(it);
                if (e != null && !e.song.isEmpty()) {
                    p.entries.add(e);
                }
            }
            if (p.entries.isEmpty()) {
                return null;
            }
            List<Playlist> all = loadAll(c);
            all.add(0, p);
            saveAll(c, all);
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从对象数组挑出条目对象（JSONObject 且含任一歌名字段；非对象元素跳过） */
    private static void collectItemObjects(JSONArray arr, List<JSONObject> out) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && firstNonEmpty(jsonStr(o, FKEY_SONG)) != null) {
                out.add(o);
            }
        }
    }

    /**
     * 深扫找条目数组（≤5 层）：自身各键的数组象不象条目容器（≥1 个元素
     * 含歌名字段）；否则递归对象值。常见 tracks/songs/list 先按已知键名
     * 快路径试一遍再深扫。
     */
    private static JSONArray findItemArray(JSONObject obj, int depth) {
        if (obj == null || depth > 5) {
            return null;
        }
        // 快路径：已知容器键名（顶层优先，最省事也最准确）
        for (String k : FKEY_ARRAYS) {
            JSONArray a = obj.optJSONArray(k);
            if (a != null && looksLikeItems(a)) {
                return a;
            }
        }
        // 深扫一层：所有数组键
        java.util.Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            JSONArray a = obj.optJSONArray(keys.next());
            if (a != null && looksLikeItems(a)) {
                return a;
            }
        }
        // 再递归对象值（playlist.tracks / data.list / result.songs…）
        keys = obj.keys();
        while (keys.hasNext()) {
            JSONArray found = findItemArray(obj.optJSONObject(keys.next()), depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 数组象不象条目容器：任一元素（最多看前 10 个）是对象且含歌名字段 */
    private static boolean looksLikeItems(JSONArray a) {
        int n = Math.min(a.length(), 10);
        for (int i = 0; i < n; i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && firstNonEmpty(jsonStr(o, FKEY_SONG)) != null) {
                return true;
            }
        }
        return false;
    }

    /** 单条目提取：歌名/歌手/专辑/时长按字段宽表尝试；歌手数组拼接、
     *  时长毫秒（网易云 dt 等）/秒自适应 */
    private static Entry entryFromForeignJson(JSONObject o) {
        Entry e = new Entry();
        e.song = orEmpty(firstNonEmpty(jsonStr(o, FKEY_SONG)));
        e.singer = orEmpty(firstNonEmpty(jsonStr(o, FKEY_SINGER)));
        // 歌手对象数组：singer[{name}] / artists[{name}] / ar[{name}] 取 name 拼接
        if (e.singer.isEmpty()) {
            for (String k : FKEY_SINGERS_ARR) {
                JSONArray a = o.optJSONArray(k);
                if (a != null && a.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject so = a.optJSONObject(i);
                        if (so == null) {
                            continue;
                        }
                        String nm = firstNonEmpty(jsonStr(so, "name", "title"));
                        if (nm != null) {
                            if (sb.length() > 0) {
                                sb.append('/');
                            }
                            sb.append(nm);
                        }
                    }
                    e.singer = sb.toString();
                    if (!e.singer.isEmpty()) {
                        break;
                    }
                }
            }
        }
        // 专辑：albumName 字符串 / album·al 对象取其 name（纯字符串 album 直接用）
        for (String k : FKEY_ALBUM) {
            Object av = o.opt(k);
            if (av instanceof String) {
                e.album = orEmpty((String) av);
                if (!e.album.isEmpty()) {
                    break;
                }
            } else if (av instanceof JSONObject) {
                String nm = firstNonEmpty(jsonStr((JSONObject) av, "name", "title"));
                if (nm != null) {
                    e.album = nm;
                    break;
                }
            }
        }
        // 时长：duration/dt/interval，毫秒（>10000 判 ms）自适应转 mm:ss
        for (String k : new String[]{"duration", "dt", "interval"}) {
            Object dv = o.opt(k);
            if (dv instanceof Number) {
                long v = ((Number) dv).longValue();
                if (v > 0) {
                    int sec = v > 10000 ? (int) (v / 1000) : (int) v;
                    e.duration = secToTime(sec);
                    break;
                }
            }
        }
        return e;
    }

    /** 对象里按候选键取第一个非空字符串值 */
    private static String jsonStr(JSONObject o, String... keys) {
        if (o == null) {
            return null;
        }
        for (String k : keys) {
            String v = o.optString(k, "");
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    /** 第一个非空串 */
    private static String firstNonEmpty(String... vals) {
        if (vals == null) {
            return null;
        }
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    /** null→空串 */
    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    /**
     * M3U/M3U8 解析：#EXTINF:秒,标题 + 下一行资源。标题按『歌手 - 歌名』
     * 惯例优先拆（拆不动整串当歌名，歌手留空）；详情页兜底匹配会反向再试，
     * 拆反也能匹配上。无 EXTINF 的孤资源行取文件名（去扩展名）当歌名。
     */
    private static List<Entry> parseM3u(String text) {
        List<Entry> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        Entry pending = null; // 最近一个 EXTINF，等资源行合并
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                String meta = line.substring(8);
                int comma = meta.indexOf(',');
                Entry e = new Entry();
                String title = comma >= 0 ? meta.substring(comma + 1).trim() : meta.trim();
                e.duration = secToTime(parseSec(comma >= 0 ? meta.substring(0, comma) : "0"));
                int sep = title.indexOf(" - ");
                if (sep > 0 && sep + 3 < title.length()) {
                    e.singer = title.substring(0, sep).trim();
                    e.song = title.substring(sep + 3).trim();
                } else {
                    e.song = title;
                    e.singer = "";
                }
                pending = e; // 资源行（若有）同条合并；无资源行也独立成条
                out.add(e);
            } else if (!line.startsWith("#")) {
                String name = line;
                int slash = Math.max(line.lastIndexOf('/'), line.lastIndexOf('\\'));
                if (slash >= 0 && slash + 1 < line.length()) {
                    name = line.substring(slash + 1);
                }
                int dot = name.lastIndexOf('.');
                if (dot > 0) {
                    name = name.substring(0, dot);
                }
                name = name.trim();
                if (pending != null) {
                    // 有 EXTINF：资源名仅作歌名补充（标题拆失败填回）
                    if (pending.song.isEmpty()) {
                        pending.song = name;
                    }
                } else if (!name.isEmpty()) {
                    Entry e = new Entry();
                    e.song = name;
                    e.singer = "";
                    out.add(e);
                }
            }
            if (!line.startsWith("#EXTINF")) {
                pending = null;
            }
        }
        return out;
    }

    /** EXTINF 秒数容错解析（"-1"/空/非数字 → 0） */
    private static int parseSec(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** CSV 解析：跳过表头『序号,歌名,歌手,专辑,时长』，逐行取 2~5 列（序号列忽略） */
    private static List<Entry> parseCsv(String text) {
        List<Entry> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.contains("序号") || line.contains("歌单名")) {
                continue; // 表头/首行歌单名行（若有）
            }
            String[] cols = line.split(",", -1);
            if (cols.length < 3) {
                continue;
            }
            Entry e = new Entry();
            e.song = cols.length > 1 ? cols[1].trim() : "";
            e.singer = cols.length > 2 ? cols[2].trim() : "";
            e.album = cols.length > 3 ? cols[3].trim() : "";
            e.duration = cols.length > 4 ? cols[4].trim() : "";
            if (!e.song.isEmpty()) {
                out.add(e);
            }
        }
        return out;
    }

    /** TXT 解析（本 App 导出格式与手写清单兼容）：『序号. 歌名 - 歌手』逐行，
     *  序号前缀可省略（『歌名 - 歌手』直接开头），『 - 歌手』也可省略
     *  （纯歌名行整行当歌名、歌手留空，详情页按歌名兜底匹配）；
     *  歌单名行『xxx（N 首）』全/半角括号都显式跳过，不误收为条目。
     *  歌词正则不套用（同形文本按行收，宽松度与 CSV 对齐） */
    static List<Entry> parsePlainList(String text) {
        List<Entry> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        // 歌单名行（『xxx（N 首）』）
        java.util.regex.Pattern titlePat = java.util.regex.Pattern.compile(
                "[（(]\\s*\\d+\\s*首\\s*[)）]\\s*$");
        // 序号前缀（可省略）：『01.』『1、』『3)』『12）』
        java.util.regex.Pattern numPat = java.util.regex.Pattern.compile(
                "^\\d+\\s*[.、)）]\\s*");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || titlePat.matcher(line).find()) {
                continue;
            }
            String body = numPat.matcher(line).replaceFirst("").trim();
            if (body.isEmpty()) {
                continue;
            }
            Entry e = new Entry();
            int sep = body.indexOf(" - ");
            if (sep > 0 && sep + 3 < body.length()) {
                e.song = body.substring(0, sep).trim();
                e.singer = body.substring(sep + 3).trim();
            } else {
                e.song = body; // 纯歌名行：歌手留空
                e.singer = "";
            }
            if (!e.song.isEmpty()) {
                out.add(e);
            }
        }
        return out;
    }
}
