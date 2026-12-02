package com.starlitme.musicplayer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * 歌词读取（优先级）：
 * 1) 歌曲内嵌：MP3 的 ID3v2 USLT/ULT 帧、FLAC 的 VorbisComment（LYRICS / UNSYNCEDLYRICS）
 * 2) 同目录同名 .lrc 文件（UTF-8 / GBK 自适应）
 *
 * 说明：MediaMetadataRetriever 的 METADATA_KEY_LYRICS 是框架隐藏 API 不可用，
 * 故按标签格式自行解析。
 */
public final class LyricsReader {

    private LyricsReader() {
    }

    public static String read(String path) {
        String emb = readEmbedded(path);
        if (emb != null && !emb.trim().isEmpty()) {
            return emb;
        }
        return readSidecarLrc(path);
    }

    // ==================== 同目录同名 .lrc ====================

    private static String readSidecarLrc(String path) {
        int dot = path.lastIndexOf('.');
        String base = dot > 0 ? path.substring(0, dot) : path;
        File f = new File(base + ".lrc");
        if (!f.exists()) {
            f = new File(base + ".LRC");
        }
        if (!f.exists()) {
            return null;
        }
        try {
            byte[] all = readAll(f);
            String utf8 = new String(all, "UTF-8");
            // 出现替换符多半是 GBK 编码，重读一次
            return utf8.contains("\uFFFD") ? new String(all, "GBK") : utf8;
        } catch (IOException e) {
            return null;
        }
    }

    // ==================== 内嵌歌词 ====================

    private static String readEmbedded(String path) {
        String name = path.toLowerCase();
        if (name.endsWith(".flac")) {
            return readFlacLyrics(new File(path));
        }
        if (name.endsWith(".mp3")) {
            return readId3Lyrics(new File(path));
        }
        return null;
    }

    /** MP3：解析 ID3v2（2.2/2.3/2.4）标签，找歌词帧 USLT / ULT */
    private static String readId3Lyrics(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] head = new byte[10];
            if (readFully(in, head) != 10) {
                return null;
            }
            if (head[0] != 'I' || head[1] != 'D' || head[2] != '3') {
                return null;
            }
            int ver = head[3] & 0xff;
            if (ver < 2 || ver > 4) {
                return null;
            }
            int flags = head[5] & 0xff;
            int size = ((head[6] & 0x7f) << 21) | ((head[7] & 0x7f) << 14)
                    | ((head[8] & 0x7f) << 7) | (head[9] & 0x7f);
            if (size <= 0 || size > 8 * 1024 * 1024) {
                return null;
            }
            byte[] tag = new byte[size];
            if (readFully(in, tag) != size) {
                return null;
            }
            // 反同步化（罕见）：FF 00 -> FF
            if ((flags & 0x80) != 0) {
                tag = deUnsync(tag);
            }
            int pos = 0;
            // 跳过扩展头
            if ((flags & 0x40) != 0 && ver >= 3 && tag.length >= 4) {
                if (ver == 4) {
                    pos = ((tag[0] & 0x7f) << 21) | ((tag[1] & 0x7f) << 14)
                            | ((tag[2] & 0x7f) << 7) | (tag[3] & 0x7f);
                } else {
                    pos = 4 + (((tag[0] & 0xff) << 24) | ((tag[1] & 0xff) << 16)
                            | ((tag[2] & 0xff) << 8) | (tag[3] & 0xff));
                }
            }
            while (pos < tag.length) {
                if (ver == 2) {
                    if (pos + 6 > tag.length) {
                        break;
                    }
                    String id = new String(tag, pos, 3, "ISO-8859-1");
                    if (!id.matches("[A-Z0-9]{3}")) {
                        break; // padding
                    }
                    int fsize = ((tag[pos + 3] & 0xff) << 16)
                            | ((tag[pos + 4] & 0xff) << 8) | (tag[pos + 5] & 0xff);
                    pos += 6;
                    if (fsize > 0 && pos + fsize <= tag.length) {
                        if (id.equals("ULT")) {
                            return parseLyricsFrame(tag, pos, fsize);
                        }
                        pos += fsize;
                    } else {
                        break;
                    }
                } else {
                    if (pos + 10 > tag.length) {
                        break;
                    }
                    char c0 = (char) (tag[pos] & 0xff);
                    if (c0 < 'A' || c0 > 'Z') {
                        break; // padding
                    }
                    String id = new String(tag, pos, 4, "ISO-8859-1");
                    int fsize;
                    if (ver == 4) {
                        fsize = ((tag[pos + 4] & 0x7f) << 21) | ((tag[pos + 5] & 0x7f) << 14)
                                | ((tag[pos + 6] & 0x7f) << 7) | (tag[pos + 7] & 0x7f);
                    } else {
                        fsize = ((tag[pos + 4] & 0xff) << 24) | ((tag[pos + 5] & 0xff) << 16)
                                | ((tag[pos + 6] & 0xff) << 8) | (tag[pos + 7] & 0xff);
                    }
                    pos += 10;
                    if (fsize <= 0 || pos + fsize > tag.length) {
                        break;
                    }
                    if (id.equals("USLT")) {
                        return parseLyricsFrame(tag, pos, fsize);
                    }
                    pos += fsize;
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        } finally {
            close(in);
        }
    }

    /** USLT 帧体：[编码1B][语言3B][内容描述符(终结)][歌词正文] */
    private static String parseLyricsFrame(byte[] tag, int pos, int len) {
        if (len < 5) {
            return null;
        }
        int enc = tag[pos] & 0xff;
        int start = pos + 4; // 跳过语言
        int limit = pos + len;
        int textPos;
        if (enc == 1 || enc == 2) {
            textPos = skipTerminator16(tag, start, limit);
        } else {
            textPos = skipTerminator8(tag, start, limit);
        }
        if (textPos < 0 || textPos >= limit) {
            return null;
        }
        byte[] text = new byte[limit - textPos];
        System.arraycopy(tag, textPos, text, 0, text.length);
        try {
            switch (enc) {
                case 1:
                    return new String(text, "UTF-16");
                case 2:
                    return new String(text, "UTF-16BE");
                case 3:
                    return new String(text, "UTF-8");
                default:
                    // enc=0 规范是 ISO-8859-1，但国内文件多为 GBK 落盘：
                    // 纯 ASCII 两种解释一致；含高位字节按 GBK 解（中文场景主导）
                    return new String(text, "GBK");
            }
        } catch (IOException e) {
            return null;
        }
    }

    private static int skipTerminator8(byte[] b, int from, int limit) {
        for (int i = from; i < limit; i++) {
            if (b[i] == 0) {
                return i + 1;
            }
        }
        return -1;
    }

    private static int skipTerminator16(byte[] b, int from, int limit) {
        for (int i = from; i + 1 < limit; i += 2) {
            if (b[i] == 0 && b[i + 1] == 0) {
                return i + 2;
            }
        }
        return -1;
    }

    private static byte[] deUnsync(byte[] src) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(src.length);
        for (int i = 0; i < src.length; i++) {
            bos.write(src[i]);
            if ((src[i] & 0xff) == 0xff && i + 1 < src.length && src[i + 1] == 0) {
                i++; // 跳过插入的 0
            }
        }
        return bos.toByteArray();
    }

    /** FLAC：解析 VorbisComment 块（type=4），取 LYRICS / UNSYNCEDLYRICS 字段 */
    private static String readFlacLyrics(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] magic = new byte[4];
            if (readFully(in, magic) != 4
                    || magic[0] != 'f' || magic[1] != 'L' || magic[2] != 'a' || magic[3] != 'C') {
                return null;
            }
            while (true) {
                int h = in.read();
                if (h < 0) {
                    return null;
                }
                boolean last = (h & 0x80) != 0;
                int type = h & 0x7f;
                byte[] lenB = new byte[3];
                if (readFully(in, lenB) != 3) {
                    return null;
                }
                int len = ((lenB[0] & 0xff) << 16) | ((lenB[1] & 0xff) << 8) | (lenB[2] & 0xff);
                if (len < 0 || len > 16 * 1024 * 1024) {
                    return null;
                }
                if (type == 4) {
                    byte[] data = new byte[len];
                    if (readFully(in, data) != len) {
                        return null;
                    }
                    return parseVorbisLyrics(data);
                }
                long skipped = 0;
                while (skipped < len) {
                    long n = in.skip(len - skipped);
                    if (n <= 0) {
                        return null;
                    }
                    skipped += n;
                }
                if (last) {
                    return null;
                }
            }
        } catch (IOException e) {
            return null;
        } finally {
            close(in);
        }
    }

    private static String parseVorbisLyrics(byte[] d) {
        if (d.length < 8) {
            return null;
        }
        int pos = 4 + (int) leInt(d, 0); // 跳过 vendor 串
        if (d.length < pos + 4) {
            return null;
        }
        int count = (int) leInt(d, pos);
        pos += 4;
        for (int i = 0; i < count; i++) {
            if (d.length < pos + 4) {
                return null;
            }
            int len = (int) leInt(d, pos);
            pos += 4;
            if (len < 0 || d.length < pos + len) {
                return null;
            }
            String kv;
            try {
                kv = new String(d, pos, len, "UTF-8");
            } catch (IOException e) {
                return null;
            }
            pos += len;
            int eq = kv.indexOf('=');
            if (eq > 0) {
                String key = kv.substring(0, eq).toUpperCase();
                if (key.equals("LYRICS") || key.equals("UNSYNCEDLYRICS")) {
                    String v = kv.substring(eq + 1);
                    if (!v.trim().isEmpty()) {
                        return v;
                    }
                }
            }
        }
        return null;
    }

    // ==================== IO 工具 ====================

    private static long leInt(byte[] d, int p) {
        return (d[p] & 0xffL) | ((d[p + 1] & 0xffL) << 8)
                | ((d[p + 2] & 0xffL) << 16) | ((d[p + 3] & 0xffL) << 24);
    }

    private static int readFully(FileInputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) {
                return off;
            }
            off += n;
        }
        return off;
    }

    private static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void close(FileInputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}
