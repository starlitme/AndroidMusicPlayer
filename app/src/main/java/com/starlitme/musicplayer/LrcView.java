package com.starlitme.musicplayer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网易云风格歌词视图：当前行居中高亮加粗，其余行按离中心距离淡出，自动平滑滚动。
 * 支持 LRC（多时间标签一行、[offset:] 整体偏移）；无时间标签的纯文本按未同步歌词逐行展示。
 *
 * 手动浏览（方案B）：手指上下拖动进入浏览态——跟唱暂停、当前行高亮继续随播放推进；
 * 中央显示指示线与“从这行播放”▶按钮（点按跳播到指示行，回调外部 seek），底部显示
 * “回到当前行”胶囊（点按滚回当前行恢复跟唱）；拖动带惯性滑动、边界钳制；
 * 未同步纯文本歌词仅可拖动浏览、无指示线与按钮；空白单击仍为切页（交给外部
 * OnClickListener，行为不变）。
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

    // ==================== 手动浏览（方案B：拖动 + 点行跳播） ====================

    /** 点“从这行播放”回调：外部负责 seek 到该时间戳并恢复进度刷新 */
    public interface OnLrcSeekListener {
        void onLrcSeek(long timeMs);
    }

    private OnLrcSeekListener lrcSeekListener;

    public void setOnLrcSeekListener(OnLrcSeekListener l) {
        lrcSeekListener = l;
    }

    /** 手动浏览态：跟唱暂停（不自动居中），当前行高亮仍随播放推进 */
    private boolean userScrolling = false;
    /** 惯性滑动器 */
    private final OverScroller fling;
    private VelocityTracker velocity;
    private final int touchSlop;
    /** 按下时的屏幕 Y（点击容差判定）与最近一次移动的屏幕 Y */
    private float downY;
    private float lastMoveY;
    /** 本次触摸是否已判定为拖动 */
    private boolean dragging = false;
    /** 歌词内容总高度（rebuild 时更新） */
    private float contentH = 0f;
    /** 覆盖层（指示线/按钮/胶囊）渐显透明度 */
    private float overlayAlpha = 0f;
    private ValueAnimator overlayFade;
    /** ▶ 与 ▾ 的命中区域（onDraw 绘制时更新） */
    private final RectF playRect = new RectF();
    private final RectF backRect = new RectF();
    /** 覆盖层画笔（线条/圆形/路径/胶囊文字共用） */
    private final Paint overlayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tmpPath = new Path();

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
        fling = new OverScroller(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        paintNormal.setColor(0xFFFFFFFF);
        paintNormal.setAlpha(ALPHA_NORMAL);
        paintNormal.setTextSize(dp(16));
        // 当前行柔白（#FFE0E0E0）：比普通行（白 60% alpha≈#AAAA 观感）
        // 明显亮一档、层次拉开——B4B4B4 与普通行过近分不清；
        // 与播放页按钮灰属同一灰阶家族（E0 为高亮、B4 为按钮）
        paintHl.setColor(0xFFE0E0E0);
        paintHl.setTextSize(dp(18));
        paintHl.setFakeBoldText(true);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 设置歌词字号（sp；高亮行=字号+2 加粗）。改变后重建布局并保持
     *  当前行锚点/浏览位置；播放页“更多-歌词字号”实时调节用 */
    public void setLrcTextSizeSp(int sp) {
        float n = dp(sp);
        float h = dp(sp + 2);
        if (paintNormal.getTextSize() == n && paintHl.getTextSize() == h) {
            return;
        }
        paintNormal.setTextSize(n);
        paintHl.setTextSize(h);
        if (!empty && !lines.isEmpty()) {
            rebuild();
            scrollY = userScrolling ? clampScroll(scrollY) : targetScroll(current);
        }
        invalidate();
    }

    /** 设置歌词原文（LRC 或纯文本）；null/空则显示"暂无歌词"。须在主线程调用 */
    public void setLrcText(String raw) {
        lines.clear();
        current = -1;
        scrollY = 0;
        userScrolling = false;
        dragging = false;
        overlayAlpha = 0f;
        if (overlayFade != null) {
            overlayFade.cancel();
        }
        if (scroller != null) {
            scroller.cancel();
        }
        if (!fling.isFinished()) {
            fling.abortAnimation();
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
            if (userScrolling) {
                // 手动浏览：只推进高亮，不抢滚动位置
                invalidate();
            } else {
                animateTo(targetScroll(current));
            }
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

    // ==================== 手动浏览：触摸、惯性与覆盖层控制 ====================

    /** 可滚动的最大位置（内容不足一屏时为 0，此时不允许进入浏览态） */
    private float maxScroll() {
        return Math.max(0f, contentH - (getHeight() - getPaddingTop() - getPaddingBottom()));
    }

    private float clampScroll(float v) {
        float max = maxScroll();
        if (v < 0f) {
            return 0f;
        }
        return v > max ? max : v;
    }

    /** 手指按下时终止跟唱动画与惯性，避免与拖动打架 */
    private void stopAnimations() {
        if (scroller != null && scroller.isRunning()) {
            scroller.cancel();
        }
        if (!fling.isFinished()) {
            fling.abortAnimation();
        }
    }

    /** 进入浏览态（首次判定为拖动时调用），覆盖层渐显 */
    private void enterManual() {
        if (userScrolling) {
            return;
        }
        userScrolling = true;
        fadeOverlay(1f);
    }

    /** 退出浏览态并平滑滚回当前行，恢复跟唱 */
    private void exitManual() {
        userScrolling = false;
        fadeOverlay(0f);
        animateTo(targetScroll(current));
    }

    private void fadeOverlay(float target) {
        if (overlayFade != null && overlayFade.isRunning()) {
            overlayFade.cancel();
        }
        overlayFade = ValueAnimator.ofFloat(overlayAlpha, target);
        overlayFade.setDuration(160);
        overlayFade.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                overlayAlpha = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        overlayFade.start();
    }

    /** 指示线当前压住（离屏幕中心最近）的行号，无行返回 -1 */
    private int centeredLineIndex() {
        float cy = getHeight() / 2f;
        int best = -1;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            float d = Math.abs(l.top + l.height / 2f - scrollY + getPaddingTop() - cy);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private boolean hitBackButton(float x, float y) {
        return !backRect.isEmpty() && backRect.contains(x, y);
    }

    private boolean hitPlayButton(float x, float y) {
        return !playRect.isEmpty() && playRect.contains(x, y);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (empty) {
            return super.onTouchEvent(event); // “暂无歌词”占位：保留原点击行为
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = lastMoveY = event.getY();
                dragging = false;
                stopAnimations();
                if (velocity == null) {
                    velocity = VelocityTracker.obtain();
                }
                velocity.clear();
                velocity.addMovement(event);
                return true;
            case MotionEvent.ACTION_MOVE: {
                velocity.addMovement(event);
                float y = event.getY();
                float dy = lastMoveY - y;
                lastMoveY = y;
                if (!dragging && Math.abs(y - downY) > touchSlop) {
                    if (maxScroll() > 0f) {
                        dragging = true;
                        enterManual();
                        getParent().requestDisallowInterceptTouchEvent(true);
                    } else {
                        return true; // 内容不满一屏：滑动既不浏览也不当点击
                    }
                }
                if (dragging) {
                    scrollY = clampScroll(scrollY + dy);
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                velocity.addMovement(event);
                velocity.computeCurrentVelocity(1000,
                        ViewConfiguration.get(getContext()).getScaledMaximumFlingVelocity());
                float vy = velocity.getYVelocity();
                velocity.recycle();
                velocity = null;
                if (dragging) {
                    // 惯性滑动：手指向上甩（vy 为负）→ 内容继续向上滚（scrollY 增大），故取负号
                    if (Math.abs(vy) > ViewConfiguration.get(getContext())
                            .getScaledMinimumFlingVelocity()) {
                        fling.fling(0, (int) scrollY, 0, (int) (-vy),
                                0, 0, 0, (int) maxScroll());
                        postInvalidateOnAnimation();
                    }
                    return true;
                }
                // 超出点击容差且未成拖动：既不切页也不触发按钮
                if (Math.abs(event.getY() - downY) > touchSlop) {
                    return true;
                }
                // 单击：先给浏览态覆盖层，未命中再走原切页点击
                if (userScrolling && hitBackButton(event.getX(), event.getY())) {
                    exitManual();
                    return true;
                }
                if (userScrolling && synced && hitPlayButton(event.getX(), event.getY())) {
                    int idx = centeredLineIndex();
                    if (idx >= 0 && lines.get(idx).time >= 0) {
                        long t = lines.get(idx).time;
                        userScrolling = false;
                        fadeOverlay(0f);
                        current = idx;
                        animateTo(targetScroll(idx));
                        if (lrcSeekListener != null) {
                            lrcSeekListener.onLrcSeek(t);
                        }
                    }
                    return true;
                }
                performClick();
                return true;
            }
            default:
                if (velocity != null) {
                    velocity.addMovement(event);
                }
                if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    dragging = false;
                    if (velocity != null) {
                        velocity.recycle();
                        velocity = null;
                    }
                }
                return true;
        }
    }

    @Override
    public void computeScroll() {
        super.computeScroll();
        if (fling.computeScrollOffset()) {
            scrollY = clampScroll(fling.getCurrY());
            postInvalidateOnAnimation();
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick(); // 触发外部 OnClickListener（切页），行为不变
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
        float spacing = dp(24);
        float y = 0;
        for (Line l : lines) {
            l.layout = build(l.text, paintNormal, w);
            l.layoutHl = build(l.text, paintHl, w);
            l.top = y;
            l.height = Math.max(l.layout.getHeight(), l.layoutHl.getHeight());
            y += l.height + spacing;
        }
        contentH = y;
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
            // 分屏/自由窗口尺寸变化：浏览态保留当前位置（只钳制到新边界），跟唱态照旧居中
            scrollY = userScrolling ? clampScroll(scrollY) : targetScroll(current);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // 硬裁剪：所有绘制（含行文字/覆盖层胶囊）限制在 padding 区内，
        // 防止滚动边界处的行画出控件外压到进度条（父层 clipChildren 全关，
        // 不裁剪时静态分析看不出来但实际会溢出绘制）
        canvas.save();
        canvas.clipRect(getPaddingLeft(), getPaddingTop(),
                getWidth() - getPaddingRight(), getHeight() - getPaddingBottom());
        if (empty) {
            String tip = "暂无歌词";
            paintNormal.setAlpha(ALPHA_EMPTY);
            canvas.drawText(tip, getWidth() / 2f - paintNormal.measureText(tip) / 2,
                    getHeight() / 2f, paintNormal);
            paintNormal.setAlpha(ALPHA_NORMAL);
            canvas.restore();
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
            // 上下边缘渐隐：行接近内容区顶/底时线性淡出（48dp 行程到 0）——
            // 与居中淡化叠加，保证边缘处完全消隐，无硬切割感
            float edge = edgeFadeMul(screenCy);
            if (i == current) {
                paintHl.setAlpha(Math.round(0xFF * edge));
                canvas.save();
                canvas.translate(tx, l.top + (l.height - sl.getHeight()) / 2f);
                sl.draw(canvas);
                canvas.restore();
                paintHl.setAlpha(0xFF);
            } else {
                // 离中心越远越淡
                float d = Math.abs(screenCy - cy) / (getHeight() * 0.6f);
                int alpha = Math.round(ALPHA_NORMAL * Math.max(0f, 1f - d) * edge);
                paintNormal.setAlpha(alpha);
                canvas.save();
                canvas.translate(tx, l.top + (l.height - sl.getHeight()) / 2f);
                sl.draw(canvas);
                canvas.restore();
            }
        }
        paintNormal.setAlpha(ALPHA_NORMAL);
        canvas.restore();
        drawOverlay(canvas);
        canvas.restore(); // 释放裁剪 save（含 overlay 全部绘制都受 clip 保护）
    }

    /** 行中心在内容区的边缘渐隐乘数（0~1）：距顶/底 48dp 内线性到 0 */
    private float edgeFadeMul(float screenCy) {
        float top = getPaddingTop();
        float bot = getHeight() - getPaddingBottom();
        float fade = dp(48f);
        float m = 1f;
        if (screenCy < top + fade) {
            m *= Math.max(0f, (screenCy - top) / fade);
        }
        if (screenCy > bot - fade) {
            m *= Math.max(0f, (bot - screenCy) / fade);
        }
        return Math.min(1f, m);
    }

    /** 浏览态覆盖层：中央指示线 + ▶从这行播放 + 底部▾回到当前行胶囊（仅同步歌词且非空） */
    private void drawOverlay(Canvas canvas) {
        if (!synced || empty || overlayAlpha <= 0.01f) {
            playRect.setEmpty();
            backRect.setEmpty();
            return;
        }
        float w = getWidth();
        float cy = getHeight() / 2f;

        // 中央指示线（右端给 ▶ 按钮留位）
        float playR = dp(11);
        float playCx = w - getPaddingRight() - dp(16) - playR;
        float lineRight = playCx - playR - dp(10);
        overlayPaint.setStyle(Paint.Style.STROKE);
        overlayPaint.setStrokeWidth(dp(1));
        overlayPaint.setColor(overlayColor(0x4D));
        canvas.drawLine(getPaddingLeft(), cy, lineRight, cy, overlayPaint);

        // ▶ 圆底 + 三角（从指示线所在行开始播放）
        overlayPaint.setStyle(Paint.Style.FILL);
        overlayPaint.setColor(overlayColor(0x33));
        canvas.drawCircle(playCx, cy, playR, overlayPaint);
        overlayPaint.setColor(overlayColor(0xE6));
        float s = dp(5.5f);
        tmpPath.reset();
        tmpPath.moveTo(playCx - s * 0.7f, cy - s);
        tmpPath.lineTo(playCx - s * 0.7f, cy + s);
        tmpPath.lineTo(playCx + s * 0.9f, cy);
        tmpPath.close();
        canvas.drawPath(tmpPath, overlayPaint);
        playRect.set(playCx - playR - dp(10), cy - playR - dp(10),
                playCx + playR + dp(10), cy + playR + dp(10));

        // 底部“回到当前行”胶囊：贴裁剪区底（尊重 paddingBottom，防溢出压进度条）
        String label = "回到当前行";
        float fontSize = dp(12);
        overlayPaint.setTextSize(fontSize);
        float textW = overlayPaint.measureText(label);
        float chevW = dp(9);
        float padH = dp(12);
        float padV = dp(7);
        float capW = padH + chevW + dp(6) + textW + padH;
        float capH = fontSize + padV * 2;
        float capBottom = getHeight() - getPaddingBottom() - dp(4);
        float left = w / 2f - capW / 2f;
        backRect.set(left, capBottom - capH, left + capW, capBottom);
        overlayPaint.setStyle(Paint.Style.FILL);
        overlayPaint.setColor(overlayColor(0x40));
        canvas.drawRoundRect(backRect, capH / 2, capH / 2, overlayPaint);
        Paint.FontMetrics fm = overlayPaint.getFontMetrics();
        float baseline = backRect.top + (capH - fm.bottom - fm.top) / 2f;
        overlayPaint.setColor(overlayColor(0xF2));
        canvas.drawText(label, left + padH + chevW + dp(6), baseline, overlayPaint);
        float ax = left + padH + chevW / 2f;
        float ay = backRect.centerY();
        tmpPath.reset();
        tmpPath.moveTo(ax - chevW / 2f, ay - dp(2));
        tmpPath.lineTo(ax + chevW / 2f, ay - dp(2));
        tmpPath.lineTo(ax, ay + dp(3.5f));
        tmpPath.close();
        canvas.drawPath(tmpPath, overlayPaint);
    }

    /** 覆盖层颜色：白色 + 基础透明度 × 渐显进度 */
    private int overlayColor(int baseAlpha) {
        return ((int) (baseAlpha * overlayAlpha) << 24) | 0xFFFFFF;
    }
}
