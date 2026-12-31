package com.starlitme.musicplayer;

/**
 * 汉字 → 拼音首字母：GB2312 编码区间查表（纯静态表，零依赖零数据文件）。
 * 供分组页右侧快速索引条分桶用（歌手/专辑/文件夹组名取首字母）。
 * 说明：区间按常用读音划分，覆盖 GB2312 一二级字库全部 6763 个汉字，
 * 多音字取常用音（如"曾"→C），仅作索引导航用途；
 * 数字/符号/日文假名等非汉字非字母开头一律归 '#'。
 */
public final class PinyinUtils {

    private PinyinUtils() {
    }

    /** 区间起点对应的拼音首字母（与 BOUNDS 一一对应；GB2312 拼音无 I/U/V 开头） */
    private static final char[] LETTERS = {
            'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'J', 'K', 'L', 'M',
            'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'W', 'X', 'Y', 'Z'};

    /** 各首字母汉字区间的起始编码（GB2312 十六进制，严格升序） */
    private static final int[] BOUNDS = {
            0xB0A1, 0xB0C5, 0xB2C1, 0xB4EF, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
            0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
            0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1};

    /** GB2312 汉字区编码上限（二级字库末） */
    private static final int MAX_CODE = 0xD7F9;

    /** 取串的拼音首字母（大写）：首字符为汉字→区间查表；英文→大写；其他（数字/符号/空）→'#' */
    public static char firstLetter(String s) {
        if (s == null) {
            return '#';
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return '#';
        }
        char c = t.charAt(0);
        if (c >= 'A' && c <= 'Z') {
            return c;
        }
        if (c >= 'a' && c <= 'z') {
            return (char) (c - 'a' + 'A');
        }
        try {
            byte[] b = String.valueOf(c).getBytes("GB2312");
            if (b.length == 2) {
                int code = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
                if (code >= BOUNDS[0] && code <= MAX_CODE) {
                    // 落在最后一个起点 ≤code 的区间
                    int i = 0;
                    while (i + 1 < BOUNDS.length && BOUNDS[i + 1] <= code) {
                        i++;
                    }
                    return LETTERS[i];
                }
            }
        } catch (Exception ignored) {
        }
        return '#';
    }

    /**
     * 取整串的拼音首字母串（小写、只留 a-z）：汉字逐个查表，英文按单词取首字母。
     * 例："孙燕姿"→"syz"、"一路向北"→"ylxb"、"Celine Dion"→"cd"。
     * 供搜索框的"拼音首字母"匹配用：输 ylxb 能搜到「一路向北」。
     */
    public static String initialsOf(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 'a' && c <= 'z') {
                // 英文单词：只在词首取（前一个字符不是字母/汉字）
                if (i == 0 || !isWordChar(t.charAt(i - 1))) {
                    sb.append(c);
                }
            } else {
                char f = firstLetter(String.valueOf(c));
                if (f >= 'A' && f <= 'Z') {
                    sb.append(Character.toLowerCase(f));
                }
            }
        }
        return sb.toString();
    }

    /** 是否属于"词内字符"（英文字母或汉字）：判断英文单词边界用 */
    private static boolean isWordChar(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
            return true;
        }
        return c >= 0x4E00 && c <= 0x9FFF;
    }
}
