package com.starlitme.musicplayer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网易云风格歌词视图：当前行居中高亮加粗，其余行按离中心距离淡出，自动平滑滚动。
 * 支持 LRC（多时间标签一行、[offset:] 整体偏移）；无时间标签的纯文本按未同步歌词逐行展示。
 */
public class LrcView extends View {

    /** [mm:ss] 或 [mm:ss.xx] 时间标签 */
    private static final Pattern TAG_TIME =
            Pattern.compile("\\[(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)\\]");
    /** 元数据标签行，如 [ti:歌名] */
    private static final Pattern TAG_META = Pattern.compile("^\\[[a-zA-Z]+:.*\\]$");
    /** [offset:±ms] 整体时间偏移 */
    private static final Pattern TAG_OFFSET = Pattern.compile("\\[offset:\\s*([+-]?\\d+)\\s*\\]");

    private static final int ALPHA_NORMAL = 0x99;
    private static final int ALPHA_EMPTY = 0x80;

    /** 一行歌词（或一句未同步文本） */
    private static class Line {
        long time;
        String text;
        StaticLayout layout;
        StaticLayout layoutHl;
        float top;
        float height;
    }

    private final List<Line> lines = new ArrayList<>();
    private boolean empty = true;
    private boolean synced = false;
    private int current = -1;

    /** 当前滚动位置（内容坐标） */
    private float scrollY;
    private ValueAnimator scroller;

    private final TextPaint paintNormal = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
    private final TextPaint paintHl = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);

    public LrcView(Context context) {
        this(context, null);
    }

    public LrcView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public LrcView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        setClickable(true);
        paintNormal.setColor(0xFFFFFFFF);
        paintNormal.setAlpha(ALPHA_NORMAL);
        paintNormal.setTextSize(dp(16));
        paintHl.setColor(0xFFFFFFFF);
        paintHl.setTextSize(dp(18));
        paintHl.setFakeBoldText(true);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 设置歌词原文（LRC 或纯文本）；null/空则显示"暂无歌词"。须在主线程调用 */
    public void setLrcText(String raw) {
        lines.clear();
        current = -1;
        scrollY = 0;
        if (scroller != null) {
            scroller.cancel();
        }
        empty = raw == null || raw.trim().isEmpty();
        if (!empty) {
            parse(raw.trim());
            empty = lines.isEmpty();
            if (!empty) {
                rebuild();
            }
        }
        invalidate();
    }

    /** 按播放进度（ms）刷新当前行与滚动 */
    public void updateTime(long posMs) {
        if (empty || !synced) {
            return;
        }
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).time <= posMs) {
                idx = i;
            } else {
                break;
            }
        }
        if (idx != current) {
            current = idx;
            animateTo(targetScroll(current));
        }
    }

    private float targetScroll(int idx) {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return 0;
        }
        if (idx < 0) {
            // 播放前：回到开头（第一行置于顶部偏中心）
            Line first = lines.get(0);
            return Math.max(0, first.height / 2f - getHeight() / 2f);
        }
        Line l = lines.get(idx);
        // 当前行中心对齐视图中心
        return Math.max(0, l.top + l.height / 2f - getHeight() / 2f);
    }

    private void animateTo(float target) {
        if (getHeight() == 0) {
            scrollY = target;
            return;
        }
        if (scroller != null && scroller.isRunning()) {
            scroller.cancel();
        }
        scroller = ValueAnimator.ofFloat(scrollY, target);
        scroller.setDuration(320);
        scroller.setInterpolator(new DecelerateInterpolator());
        scroller.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                scrollY = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        scroller.start();
    }

    // ==================== 解析 ====================

    private void parse(String raw) {
        long offset = 0;
        Matcher om = TAG_OFFSET.matcher(raw);
        if (om.find()) {
            try {
                offset = Long.parseLong(om.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        boolean hasTimeTag = TAG_TIME.matcher(raw).find();
        List<Line> parsed = new ArrayList<>();
        for (String ln : raw.split("\\r?\\n")) {
            String line = ln.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (hasTimeTag) {
                Matcher m = TAG_TIME.matcher(line);
                List<Long> times = new ArrayList<>();
                while (m.find()) {
                    long min = Long.parseLong(m.group(1));
                    float sec = Float.parseFloat(m.group(2));
                    times.add((long) (min * 60000 + sec * 1000) - offset);
                }
                String text = TAG_TIME.matcher(line).replaceAll("").trim();
                if (times.isEmpty() || text.isEmpty()) {
                    continue;
                }
                for (long t : times) {
                    Line e = new Line();
                    e.time = t;
                    e.text = text;
                    parsed.add(e);
                }
            } else {
                // 无时间标签：跳过元数据行，其余按未同步文本逐行展示
                if (TAG_META.matcher(line).matches()) {
                    continue;
                }
                Line e = new Line();
                e.time = -1;
                e.text = line;
                parsed.add(e);
            }
        }
        if (hasTimeTag) {
            Collections.sort(parsed, new Comparator<Line>() {
                @Override
                public int compare(Line a, Line b) {
                    return Long.compare(a.time, b.time);
                }
            });
        }
        synced = hasTimeTag;
        lines.addAll(parsed);
    }

    // ==================== 布局与绘制 ====================

    private void rebuild() {
        int w = getWidth() - getPaddingLeft() - getPaddingRight();
        if (w <= 0) {
            return;
        }
        float spacing = dp(16);
        float y = 0;
        for (Line l : lines) {
            l.layout = build(l.text, paintNormal, w);
            l.layoutHl = build(l.text, paintHl, w);
            l.top = y;
            l.height = Math.max(l.layout.getHeight(), l.layoutHl.getHeight());
            y += l.height + spacing;
        }
    }

    private StaticLayout build(String text, TextPaint p, int w) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), p, w)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.1f)
                .setIncludePad(false)
                .build();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (!empty) {
            rebuild();
            scrollY = targetScroll(current);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (empty) {
            String tip = "暂无歌词";
            paintNormal.setAlpha(ALPHA_EMPTY);
            canvas.drawText(tip, getWidth() / 2f - paintNormal.measureText(tip) / 2,
                    getHeight() / 2f, paintNormal);
            paintNormal.setAlpha(ALPHA_NORMAL);
            return;
        }
        float cy = getHeight() / 2f;
        float contentW = getWidth() - getPaddingLeft() - getPaddingRight();
        canvas.save();
        canvas.translate(getPaddingLeft(), getPaddingTop() - scrollY);
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            if (l.layout == null) {
                continue;
            }
            float screenCy = l.top + l.height / 2f - scrollY + getPaddingTop();
            if (screenCy < -l.height || screenCy > getHeight() + l.height) {
                continue; // 视口外不画
            }
            StaticLayout sl = (i == current) ? l.layoutHl : l.layout;
            float tx = (contentW - sl.getWidth()) / 2f;
            if (i == current) {
                canvas.save();
                canvas.translate(tx, l.top + (l.height - sl.getHeight()) / 2f);
                sl.draw(canvas);
                canvas.restore();
            } else {
                // 离中心越远越淡
                float d = Math.abs(screenCy - cy) / (getHeight() * 0.6f);
                int alpha = (int) (ALPHA_NORMAL * Math.max(0f, 1f - d));
                paintNormal.setAlpha(alpha);
                canvas.save();
                canvas.translate(tx, l.top + (l.height - sl.getHeight()) / 2f);
                sl.draw(canvas);
                canvas.restore();
            }
        }
        paintNormal.setAlpha(ALPHA_NORMAL);
        canvas.restore();
    }
}
