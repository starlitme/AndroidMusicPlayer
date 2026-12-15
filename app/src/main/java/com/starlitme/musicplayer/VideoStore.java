package com.starlitme.musicplayer;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Parcel;
import android.os.Parcelable;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地视频库数据层：MediaStore 单次扫描 + 视频条目模型（Parcelable 传播放页）。
 *
 * 与音乐扫描同口径：只读（遍历 MediaStore 通用视频集合，不触碰文件本身），
 * 按 DATE_MODIFIED 倒序（最近加入的排前面）。扫描属轻量 IO，
 * 调用方自行放后台线程（MainActivity.reloadVideos）。
 *
 * 模型含 分辨率（width/height）——播放页方向跟随视频要靠它起判，
 * 拿不到（=0）时播放页以 MediaPlayer onPrepared 的真实尺寸为准。
 */
public final class VideoStore {

    private VideoStore() {
    }

    /** 单条视频（MediaStore 行快照；uri 为 MediaStore content uri） */
    public static class VideoItem implements Parcelable {
        public long id;
        public String title;
        public long durationMs;
        public long size;
        public int width;   // 0=未知
        public int height;  // 0=未知
        public Uri uri;

        public VideoItem() {
        }

        protected VideoItem(Parcel in) {
            id = in.readLong();
            title = in.readString();
            durationMs = in.readLong();
            size = in.readLong();
            width = in.readInt();
            height = in.readInt();
            uri = in.readParcelable(Uri.class.getClassLoader());
        }

        @Override
        public void writeToParcel(Parcel dest, int flags) {
            dest.writeLong(id);
            dest.writeString(title);
            dest.writeLong(durationMs);
            dest.writeLong(size);
            dest.writeInt(width);
            dest.writeInt(height);
            dest.writeParcelable(uri, flags);
        }

        @Override
        public int describeContents() {
            return 0;
        }

        public static final Creator<VideoItem> CREATOR = new Creator<VideoItem>() {
            @Override
            public VideoItem createFromParcel(Parcel in) {
                return new VideoItem(in);
            }

            @Override
            public VideoItem[] newArray(int size) {
                return new VideoItem[size];
            }
        };
    }

    /** 扫描本机视频（DATE_MODIFIED 倒序）；异常/无权限返回空列表，
     *  调用方按“未授权或无视频”统一走空态展示 */
    public static List<VideoItem> loadAll(Context c) {
        List<VideoItem> out = new ArrayList<>();
        try {
            Cursor cur = c.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Video.Media._ID,
                            MediaStore.Video.Media.TITLE,
                            MediaStore.Video.Media.DURATION,
                            MediaStore.Video.Media.SIZE,
                            MediaStore.Video.Media.WIDTH,
                            MediaStore.Video.Media.HEIGHT,
                            MediaStore.Video.Media.DATE_MODIFIED,
                    },
                    null, null,
                    MediaStore.Video.Media.DATE_MODIFIED + " DESC");
            if (cur == null) {
                return out;
            }
            while (cur.moveToNext()) {
                VideoItem it = new VideoItem();
                it.id = cur.getLong(0);
                String t = cur.getString(1);
                // 无标题（文件管理器导入的裸文件）退回显示文件名——TITLE 一般都有值
                it.title = t == null || t.trim().isEmpty()
                        ? ("视频 " + it.id) : t.trim();
                it.durationMs = cur.getLong(2);
                it.size = cur.getLong(3);
                it.width = cur.getInt(4);
                it.height = cur.getInt(5);
                it.uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, it.id);
                out.add(it);
            }
            cur.close();
        } catch (Throwable ignored) {
            // 无权限/安全异常：空列表，空态文案引导授权
        }
        return out;
    }

    /** 文件大小格式化：B/KB/MB/GB（保留一位小数，1.0 以下不显示小数） */
    public static String fmtSize(long bytes) {
        if (bytes < 0) {
            return "";
        }
        double v = bytes;
        String[] units = {"B", "KB", "MB", "GB"};
        int u = 0;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        if (u == 0) {
            return (long) v + "B";
        }
        return String.format(Locale.CHINA, "%.1f%s", v, units[u]);
    }
}
