package com.starlitme.musicplayer;

public class LocalMusicBean {

    private String id;//歌曲id
    private String song;//歌曲名称
    private String singer;//歌手名称
    private String album;//专辑名称
    private String duration;//歌曲时长
    private String path;//歌曲路径（展示/歌词查找用；播放一律用 uri）
    /** 播放用稳定引用：content:// 形式，targetSdk 35+ 下 DATA 列废弃后的唯一可靠凭据 */
    private String uri;
    /** 音质标签：无损 / 320K / 192K / 128K（按扩展名+平均码率推算） */
    private String quality;
    /** 添加时间（epoch 秒，MediaStore.DATE_ADDED）：列表“按时间排序”用；旧数据为 0 */
    private long dateAddedSec;

    public long getDateAddedSec() {
        return dateAddedSec;
    }

    public void setDateAddedSec(long dateAddedSec) {
        this.dateAddedSec = dateAddedSec;
    }

    public LocalMusicBean() {
    }

    public LocalMusicBean(String id, String song, String singer, String album, String duration, String path) {
        this.id = id;
        this.song = song;
        this.singer = singer;
        this.album = album;
        this.duration = duration;
        this.path = path;
    }

    public LocalMusicBean(String id, String song, String singer, String album, String duration, String path, String uri) {
        this(id, song, singer, album, duration, path);
        this.uri = uri;
    }

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    /** 稳定识别（重扫定位/持久化）：优先 uri，无 uri 时退回 path */
    public String getStableKey() {
        return uri != null ? uri : path;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getQuality() {
        return quality;
    }

    public void setQuality(String quality) {
        this.quality = quality;
    }

    public String getSong() {
        return song;
    }

    public void setSong(String song) {
        this.song = song;
    }

    public String getSinger() {
        return singer;
    }

    public void setSinger(String singer) {
        this.singer = singer;
    }

    public String getAlbum() {
        return album;
    }

    public void setAlbum(String album) {
        this.album = album;
    }

    public String getDuration() {
        return duration;
    }

    public void setDuration(String duration) {
        this.duration = duration;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }
}
