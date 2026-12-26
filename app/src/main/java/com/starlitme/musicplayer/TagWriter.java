package com.starlitme.musicplayer;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 音频标签写入器（从 TagEditActivity 原样抽出，逻辑零改动）。
 *
 * 抽出来的原因：批量匹配标签需要与单曲编辑**完全一致**的写入行为，
 * 而这些方法（直写 / ID3v1→v2.3 升级 / 封面三态 / MediaStore 行同步）
 * 原本是 TagEditActivity 的私有方法，批量侧无法复用。
 *
 * 写盘策略（与单曲编辑保持一致）：
 *  - Android 11+ 已授「所有文件访问」、或 Android 9-：File 直写（JAudioTagger 原地改标签）
 *  - Android 10：先复制到缓存改标签，再以 "wt" 覆盖回写原媒体 uri
 *    （保持文件身份不换 MediaStore 行）
 */
public final class TagWriter {

    /** 封面三态：与 TagEditActivity 的常量取值保持一致 */
    public static final int COVER_UNTOUCHED = 0;
    public static final int COVER_CHANGED = 1;
    public static final int COVER_REMOVED = 2;

    private TagWriter() {
    }

    /** 一次写入所需的全部字段（封面三态见常量） */
    public static final class Edit {
        public String title = "";
        public String artist = "";
        public String album = "";
        public String albumArtist = "";
        public String year = "";
        public String track = "";
        public String disc = "";
        public String genre = "";
        public String composer = "";
        public String lyricist = "";
        public String arranger = "";
        public String comment = "";
        public String lyrics = "";
        public int coverOp = COVER_UNTOUCHED;
        public byte[] coverBytes;
    }

    /**
     * 写回统一链路：Android 11+ 已授所有文件访问 / Android 9- → File 直写
     * （JAudioTagger 原地改标签零拷贝）；Android 10 → MediaStore uri 覆盖回写。
     *
     * @param filePath 音频文件绝对路径
     * @param fileUri  媒体库 uri（Android 10 回写用；可空）
     */
    public static void write(Context ctx, String filePath, String fileUri, Edit e) throws Exception {
        boolean fastPath = Build.VERSION.SDK_INT < 29
                || (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager());
        if (fastPath) {
            writeDirect(filePath, e);
            return;
        }
        // Android 10：MediaStore uri 覆盖回写（临时副本中转）
        File tmp = null;
        try {
            String name = new File(filePath).getName();
            tmp = new File(ctx.getCacheDir(),
                    "tag_edit_" + System.currentTimeMillis() + "_" + name);
            copyToTmp(filePath, fileUri, ctx, tmp);

            AudioFile af = AudioFileIO.read(tmp);
            Tag tag = af.getTag();
            if (tag == null) {
                tag = af.createDefaultTag();
            }
            tag = ensureV2Tag(af, tag); // ID3v1-only 老文件升级 v2.3（防中文变问号）
            applyEdits(tag, e);
            AudioFileIO.write(af);

            // 回写原媒体 uri（truncate 模式覆盖，保持文件身份不换 MediaStore 行）
            OutputStream os = ctx.getContentResolver().openOutputStream(
                    Uri.parse(fileUri), "wt");
            if (os == null) {
                throw new Exception("无法打开文件写入");
            }
            FileInputStream fin = new FileInputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            try {
                while ((n = fin.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
                os.flush();
            } finally {
                fin.close();
                os.close();
            }
        } finally {
            if (tmp != null && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** 低版本直写：File 原地改标签（JAudioTagger 内部重排标签区，不动音频帧） */
    public static void writeDirect(String filePath, Edit e) throws Exception {
        File f = new File(filePath);
        if (!f.exists()) {
            throw new Exception("文件不存在");
        }
        AudioFile af = AudioFileIO.read(f);
        Tag tag = af.getTag();
        if (tag == null) {
            tag = af.createDefaultTag();
        }
        tag = ensureV2Tag(af, tag);
        applyEdits(tag, e);
        AudioFileIO.write(af);
    }

    /** ID3v1-only 文件升级：老 MP3（网易/早期下载）常见只有 ID3v1——定长 30 字节
     *  且不支持中文，JAudioTagger 把中文字段写进 ID3v1 会逐字替换为问号
     *  （实测手机端《愿与愁》乱码根因）。检测到 v1 tag 时新建 ID3v2.3 承载
     *  全部字段（UTF-16），原 v1 里可读的 ASCII 字段先迁移，乱码字段丢弃。
     *  返回实际使用的 tag（含升级） */
    private static Tag ensureV2Tag(AudioFile af, Tag tag) {
        if (!(tag instanceof org.jaudiotagger.tag.id3.ID3v1Tag)
                && !(tag instanceof org.jaudiotagger.tag.id3.ID3v11Tag)) {
            return tag;
        }
        try {
            org.jaudiotagger.tag.id3.ID3v23Tag v2 = new org.jaudiotagger.tag.id3.ID3v23Tag();
            String[][] migrate = {
                    {safeFirst(tag, FieldKey.TITLE), "TITLE"},
                    {safeFirst(tag, FieldKey.ARTIST), "ARTIST"},
                    {safeFirst(tag, FieldKey.ALBUM), "ALBUM"},
                    {safeFirst(tag, FieldKey.YEAR), "YEAR"},
                    {safeFirst(tag, FieldKey.GENRE), "GENRE"},
            };
            for (String[] m : migrate) {
                String v = m[0];
                if (v != null && !v.trim().isEmpty() && v.matches("\\p{ASCII}+")) {
                    try {
                        v2.setField(FieldKey.valueOf(m[1]), v);
                    } catch (Throwable ignored) {
                    }
                }
            }
            af.setTag(v2);
            return v2;
        } catch (Throwable ignored) {
            return tag;
        }
    }

    /** 统一的应用编辑：空值=删字段，有值=覆盖写入；封面三态处理。
     *  两条写路径共用，保证行为一致 */
    static void applyEdits(Tag tag, Edit e) {
        setOrDelete(tag, FieldKey.TITLE, e.title);
        setOrDelete(tag, FieldKey.ARTIST, e.artist);
        setOrDelete(tag, FieldKey.ALBUM, e.album);
        setOrDelete(tag, FieldKey.ALBUM_ARTIST, e.albumArtist);
        setOrDelete(tag, FieldKey.YEAR, e.year);
        setOrDelete(tag, FieldKey.TRACK, e.track);
        setOrDelete(tag, FieldKey.DISC_NO, e.disc);
        setOrDelete(tag, FieldKey.GENRE, e.genre);
        setOrDelete(tag, FieldKey.COMPOSER, e.composer);
        setOrDelete(tag, FieldKey.LYRICIST, e.lyricist);
        setOrDelete(tag, FieldKey.ARRANGER, e.arranger);
        setOrDelete(tag, FieldKey.COMMENT, e.comment);
        setOrDelete(tag, FieldKey.LYRICS, e.lyrics);
        try {
            if (e.coverOp == COVER_REMOVED) {
                tag.deleteArtworkField();
            } else if (e.coverOp == COVER_CHANGED && e.coverBytes != null && e.coverBytes.length > 0) {
                org.jaudiotagger.tag.images.Artwork art =
                        new org.jaudiotagger.tag.images.AndroidArtwork();
                art.setBinaryData(e.coverBytes);
                art.setMimeType("image/jpeg");
                art.setPictureType(org.jaudiotagger.tag.reference.PictureTypes.DEFAULT_ID);
                tag.deleteArtworkField();
                tag.setField(art);
            }
        } catch (Throwable t) {
            Log.d("TagWriter", "cover write skipped: " + t);
        }
    }

    private static void copyToTmp(String filePath, String fileUri, Context ctx, File tmp) throws Exception {
        InputStream in = null;
        try {
            in = new FileInputStream(filePath);
        } catch (Exception e) {
            if (fileUri != null && !fileUri.isEmpty()) {
                in = ctx.getContentResolver().openInputStream(Uri.parse(fileUri));
            }
        }
        if (in == null) {
            throw new Exception("无法读取原文件");
        }
        OutputStream out = new FileOutputStream(tmp);
        byte[] buf = new byte[64 * 1024];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            in.close();
            out.close();
        }
    }

    /** 空值=删字段，有值=覆盖写入 */
    private static void setOrDelete(Tag tag, FieldKey key, String value) {
        try {
            if (value == null || value.trim().isEmpty()) {
                tag.deleteField(key);
            } else {
                tag.setField(key, value);
            }
        } catch (Throwable ignored) {
            // 个别格式不支持的字段跳过（如 WAV），不影响其余字段保存
        }
    }

    /** MediaStore 行同步：标题/歌手/专辑直接 UPDATE 到媒体库行。
     *  列表页显示的就是这些列，双写后立即生效，不依赖系统 extractor
     *  重提取（部分 ROM 对 ID3v2.4+UTF-16 提取失败或根本不重扫导致列表旧值/乱码）。
     *
     *  filePath 用于兜底：实测出现过「用列表里记的 uri 更新返回 0 行」的情况
     *  （uri 对应的行仍在，但更新不生效），此时按路径重新定位该行再写一次。
     *  返回更新的行数 */
    public static int syncMediaStoreRow(Context ctx, String fileUri, String filePath,
                                        String title, String artist, String album) {
        if (Build.VERSION.SDK_INT < 29 || fileUri == null || fileUri.isEmpty()) {
            return -1;
        }
        ContentValues cv = new ContentValues();
        if (title != null && !title.isEmpty()) {
            cv.put(MediaStore.Audio.Media.TITLE, title);
        }
        if (artist != null && !artist.isEmpty()) {
            cv.put(MediaStore.Audio.Media.ARTIST, artist);
        }
        if (album != null && !album.isEmpty()) {
            cv.put(MediaStore.Audio.Media.ALBUM, album);
        }
        if (cv.size() == 0) {
            return 0;
        }
        int n = updateRow(ctx, Uri.parse(fileUri), cv);
        Log.d("TagWriter", "mediaStore sync rows=" + n + " uri=" + fileUri);
        if (n > 0) {
            return n;
        }
        // 兜底：按文件路径重新定位该行（uri 可能已过期/跨卷），再写一次
        Uri byPath = findRowByPath(ctx, filePath);
        if (byPath != null) {
            int n2 = updateRow(ctx, byPath, cv);
            Log.d("TagWriter", "mediaStore sync fallback rows=" + n2 + " uri=" + byPath);
            return n2;
        }
        return n;
    }

    private static int updateRow(Context ctx, Uri uri, ContentValues cv) {
        try {
            return ctx.getContentResolver().update(uri, cv, null, null);
        } catch (Throwable t) {
            // 首次写该行系统可能要求用户确认（RecoverableSecurityException）
            Log.d("TagWriter", "mediaStore update failed: " + t + " uri=" + uri);
            return -2;
        }
    }

    /** 按文件路径在音频库中定位该行（跨卷都试），失败返回 null */
    private static Uri findRowByPath(Context ctx, String filePath) {
        if (filePath == null || filePath.isEmpty()) {
            return null;
        }
        String[] cols = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA};
        // DATA 在 targetSdk 35+ 已废弃但仍可查；用 selection 让系统做匹配，
        // 避免把整表读进内存
        try {
            android.database.Cursor c = ctx.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                    MediaStore.Audio.Media.DATA + " = ?", new String[]{filePath}, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        long id = c.getLong(0);
                        return Uri.withAppendedPath(
                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable t) {
            Log.d("TagWriter", "findRowByPath failed: " + t);
        }
        return null;
    }

    /** 下载的封面字节 → JPEG 统一口径（JPEG 透传；PNG/WebP 等重编 95），
     *  与相册选图同规则（嵌入 mime 恒 image/jpeg） */
    public static byte[] toJpeg(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        boolean jpeg = raw.length >= 3 && (raw[0] & 0xFF) == 0xFF
                && (raw[1] & 0xFF) == 0xD8 && (raw[2] & 0xFF) == 0xFF;
        if (jpeg) {
            return raw;
        }
        try {
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) {
                return null;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out);
            bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String safeFirst(Tag tag, FieldKey key) {
        try {
            return tag.getFirst(key);
        } catch (Throwable t) {
            return "";
        }
    }
}
