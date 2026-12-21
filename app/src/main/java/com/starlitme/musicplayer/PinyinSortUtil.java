package com.starlitme.musicplayer;

import java.text.Collator;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;

/**
 * 拼音归一化排序工具：中文按拼音与英文同序混排（"阿"="a"="A"）。
 *
 * 背景：Collator(Locale.CHINA)（JDK 实测/android.icu 同）把全部汉字排在
 * 全部拉丁字母之后——"曹操" > "Zara"，中英文各自成段不混排，与直觉
 * （拼音 a 与字母 A 同桶）不符。分组页索引条按 PinyinUtils 首字母分桶
 * 时中英已同桶（阿与 ABC 同在 A），列表排序必须同样混排才对得上。
 *
 * 方案：android.icu.text.Transliterator("Han-Latin") 把汉字段转全拼
 * （含声调符），NFD 分解去附加符、去空白、转小写后与英文原文直接
 * String.compareTo —— "阿宝"→"abao" 与 "alone" 同序比较。
 * Transliterator 构建较重，按原串记忆化（LRU 简化版：超容量整体清空，
 * 排序场景键集一次性装入）。
 *
 * JVM 单测环境没有 android.icu 实现（stub 方法直接抛错）：初始化失败
 * 回退原文小写比较（仍稳定，仅失去拼音归一），单测覆盖此回退路径。
 */
public final class PinyinSortUtil {

    private PinyinSortUtil() {
    }

    /** 汉字转拉丁的转写器（进程级单例；不可用时置 null 走回退） */
    private static final Object INIT_LOCK = new Object();
    private static volatile Object translit; // android.icu.text.Transliterator

    /** 原串 → 拼音键缓存（主线程排序调用；超容量清空防长期驻留膨胀） */
    private static final Map<String, String> CACHE = new HashMap<>();
    private static final int CACHE_MAX = 8192;

    /** 取排序键：汉字→无声调全拼、拉丁保留、统一小写去空白 */
    public static String key(String s) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        synchronized (CACHE) {
            String hit = CACHE.get(trimmed);
            if (hit != null) {
                return hit;
            }
        }
        String k = normalize(transliterate(trimmed));
        synchronized (CACHE) {
            if (CACHE.size() >= CACHE_MAX) {
                CACHE.clear();
            }
            CACHE.put(trimmed, k);
        }
        return k;
    }

    /** 拼音混排比较：先比拼音键（中英同序），键相同再按 Collator 分先后
     *  （如"阿宝"vs"啊宝"键同为 abao，原串 Collator 决出稳定次序） */
    public static int compare(String a, String b, Collator coll) {
        int cmp = key(a).compareTo(key(b));
        if (cmp != 0) {
            return cmp;
        }
        String na = a == null ? "" : a;
        String nb = b == null ? "" : b;
        return coll.compare(na, nb);
    }

    /** Transliterator 惰性构建（首次调用约几十 ms；失败永久回退） */
    private static String transliterate(String s) {
        Object t = translit;
        if (t == null) {
            synchronized (INIT_LOCK) {
                t = translit;
                if (t == null) {
                    try {
                        t = android.icu.text.Transliterator.getInstance("Han-Latin");
                    } catch (Throwable err) {
                        t = ""; // 标记不可用（非 null 占位，避免重复尝试）
                    }
                    translit = t;
                }
            }
        }
        if (t instanceof android.icu.text.Transliterator) {
            try {
                return ((android.icu.text.Transliterator) t).transliterate(s);
            } catch (Throwable ignored) {
                // 个体串转写失败：按原文继续归一化
            }
        }
        return s;
    }

    /** 去声调附加符/空白/统一小写："ā bǎo" → "abao" */
    private static String normalize(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        try {
            String nfd = Normalizer.normalize(s, Normalizer.Form.NFD);
            for (int i = 0; i < nfd.length(); i++) {
                int type = Character.getType(nfd.charAt(i));
                if (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK) {
                    continue; // 声调符丢弃
                }
                char c = nfd.charAt(i);
                if (Character.isWhitespace(c)) {
                    continue; // 音节间空白丢弃（abao 连写，与英文单词同形）
                }
                sb.append(Character.toLowerCase(c));
            }
        } catch (Throwable ignored) {
            return s.toLowerCase();
        }
        return sb.toString();
    }
}
