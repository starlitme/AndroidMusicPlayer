package com.starlitme.musicplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局搜索的查询内核（SearchActivity 用；纯静态、不依赖服务，方便单测/复用）。
 *
 * 命中规则：
 *  - 单曲：歌名 / 歌手 / 专辑 / 所在文件夹名 包含关键词，或拼音首字母命中
 *    （输 "mt" 能搜到「模特」，输 "ylxb" 能搜到「一路向北」）；
 *  - 歌单：歌单名同上；
 *  - 歌手 / 专辑 / 文件夹：组名命中，**或该组里有命中歌名的单曲**——所以搜一个
 *    歌名时，这首歌所在的专辑/歌手/文件夹会一并列出来。
 */
public final class SearchEngine {

    private SearchEngine() {
    }

    /** 关键词 → 结果行（含各分组标题）。kw 为空时返回一条输入提示 */
    public static List<SearchResultsAdapter.Row> search(List<LocalMusicBean> lib,
                                                        List<PlaylistStore.Playlist> playlists,
                                                        String keyword) {
        List<SearchResultsAdapter.Row> rows = new ArrayList<>();
        final String k = keyword == null ? "" : keyword.trim().toLowerCase();
        if (k.isEmpty()) {
            return rows; // 空关键词什么都不显示：提示只在搜索框的 hint 里，别处不放文案
        }
        List<LocalMusicBean> songs = lib == null
                ? Collections.<LocalMusicBean>emptyList() : lib;
        // ① 单曲
        List<SearchResultsAdapter.Row> songRows = new ArrayList<>();
        for (int i = 0; i < songs.size(); i++) {
            LocalMusicBean b = songs.get(i);
            if (!songHit(b, k)) {
                continue;
            }
            SearchResultsAdapter.Row r = new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_SONG);
            r.title = b.getSong();
            r.subtitle = b.getSinger() + " - " + b.getAlbum() + " · " + b.getDuration();
            r.song = b;
            r.songIndex = i;
            songRows.add(r);
        }
        // 顶部「播放全部（N 首）」：本次命中单曲的整队播放入口（无命中时不出现）
        if (!songRows.isEmpty()) {
            SearchResultsAdapter.Row playAll =
                    new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_PLAY_ALL);
            playAll.title = "播放全部（" + songRows.size() + " 首）";
            rows.add(playAll);
        }
        addGroup(rows, "单曲", songRows, true);
        // ② 歌单（按名字命中）
        List<SearchResultsAdapter.Row> plRows = new ArrayList<>();
        if (playlists != null) {
            for (PlaylistStore.Playlist p : playlists) {
                if (!textHit(p.name, k)) {
                    continue;
                }
                SearchResultsAdapter.Row r =
                        new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_PLAYLIST);
                r.title = p.name;
                r.subtitle = (p.entries == null ? 0 : p.entries.size()) + " 首";
                r.playlistId = p.id;
                plRows.add(r);
            }
        }
        addGroup(rows, "歌单", plRows, false);
        // ③④⑤ 歌手 / 专辑 / 文件夹
        addGroup(rows, "歌手", groupRows(songs, k, 1), false);
        addGroup(rows, "专辑", groupRows(songs, k, 2), false);
        addGroup(rows, "文件夹", groupRows(songs, k, 3), false);
        return rows;
    }

    /** 命中的单曲（"播放全部"在搜索页播放的就是这批，按曲库原序） */
    public static List<LocalMusicBean> hitSongs(List<LocalMusicBean> lib, String keyword) {
        List<LocalMusicBean> out = new ArrayList<>();
        if (lib == null) {
            return out;
        }
        final String k = keyword == null ? "" : keyword.trim().toLowerCase();
        if (k.isEmpty()) {
            return out;
        }
        for (LocalMusicBean b : lib) {
            if (songHit(b, k)) {
                out.add(b);
            }
        }
        return out;
    }

    // ==================== 内部 ====================

    /**
     * 追加一组结果：组前细灰分割线（首组不加，避免和「播放全部（N 首）」之间
     * 多一条线）+ 标题行「名称（条数）」+ 行；空组整块不占位。
     */
    private static void addGroup(List<SearchResultsAdapter.Row> out, String name,
                                 List<SearchResultsAdapter.Row> items, boolean first) {
        if (items.isEmpty()) {
            return;
        }
        if (!first) {
            out.add(new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_DIVIDER));
        }
        SearchResultsAdapter.Row header =
                new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_HEADER);
        header.title = name + "（" + items.size() + "）";
        out.add(header);
        out.addAll(items);
    }

    /**
     * 分组行（歌手 / 专辑 / 文件夹）：按 key 分桶，保持库内首次出现顺序
     * （与曲库分组 Tab 同口径）；组名命中或组内有命中单曲即入结果。
     */
    private static List<SearchResultsAdapter.Row> groupRows(List<LocalMusicBean> lib,
                                                            String k, int tab) {
        Map<String, List<Integer>> buckets = new LinkedHashMap<>();
        Map<String, String> titles = new LinkedHashMap<>();
        for (int i = 0; i < lib.size(); i++) {
            LocalMusicBean b = lib.get(i);
            String key;
            String title;
            if (tab == 1) {
                key = b.getSinger() == null || b.getSinger().isEmpty() ? "未知" : b.getSinger();
                title = key;
            } else if (tab == 2) {
                key = b.getAlbum() == null || b.getAlbum().isEmpty() ? "未知" : b.getAlbum();
                title = key;
            } else {
                key = parentDir(b.getPath());
                title = dirName(key);
            }
            List<Integer> list = buckets.get(key);
            if (list == null) {
                list = new ArrayList<>();
                buckets.put(key, list);
                titles.put(key, title);
            }
            list.add(i);
        }
        List<SearchResultsAdapter.Row> out = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> e : buckets.entrySet()) {
            String key = e.getKey();
            List<Integer> idxList = e.getValue();
            boolean hit = textHit(titles.get(key), k) || (tab == 3 && textHit(key, k));
            if (!hit) {
                for (Integer idx : idxList) {
                    if (idx != null && idx >= 0 && idx < lib.size()
                            && songHit(lib.get(idx), k)) {
                        hit = true;
                        break;
                    }
                }
            }
            if (!hit) {
                continue;
            }
            GroupAdapter.Group g = new GroupAdapter.Group(titles.get(key),
                    tab == 3 ? key : ""); // 文件夹组副标题放完整路径，便于区分同名目录
            g.indexes.addAll(idxList);
            SearchResultsAdapter.Row r =
                    new SearchResultsAdapter.Row(SearchResultsAdapter.TYPE_GROUP);
            r.title = g.title;
            r.subtitle = idxList.size() + " 首" + (tab == 3 ? " · " + key : "");
            r.group = g;
            r.groupTab = tab;
            out.add(r);
        }
        return out;
    }

    /** 单曲命中：歌名/歌手/专辑/所在目录名 命中 */
    private static boolean songHit(LocalMusicBean b, String k) {
        return b != null && (textHit(b.getSong(), k) || textHit(b.getSinger(), k)
                || textHit(b.getAlbum(), k) || textHit(dirName(parentDir(b.getPath())), k));
    }

    /** 文本命中：包含关键词（忽略大小写），或拼音首字母包含关键词 */
    private static boolean textHit(String text, String k) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (text.toLowerCase().contains(k)) {
            return true;
        }
        String initials = PinyinUtils.initialsOf(text);
        return !initials.isEmpty() && initials.contains(k);
    }

    /** 父目录（无分隔符返回原串） */
    private static String parentDir(String path) {
        if (path == null || path.isEmpty()) {
            return "未知";
        }
        int slash = path.lastIndexOf('/');
        return slash > 0 ? path.substring(0, slash) : path;
    }

    /** 目录名（取路径最后一段） */
    private static String dirName(String dir) {
        if (dir == null || dir.isEmpty()) {
            return "未知";
        }
        int slash = dir.lastIndexOf('/');
        return slash >= 0 && slash + 1 < dir.length() ? dir.substring(slash + 1) : dir;
    }
}
