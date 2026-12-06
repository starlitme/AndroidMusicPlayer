package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 分组页右侧快速索引条（自绘 View，字母集由外部按当前数据刷新）：
 * - 竖排显示当前 Tab 实际存在的拼音首字母（含 '#'，按传入顺序）；
 * - 按住/滑动按 y 分桶选中，回调当前字母与触点 y（配合导航气泡跟随手指），
 *   触摸事件全量消费，不透传给列表；
 * - 列表滚动时可反向 setActiveQuiet 高亮当前段（不回调，触摸中被忽略）；
 * - 当前字母红色加粗放大，其余灰色。
 */
public class SideIndexBar extends View {

    /** 触摸选中回调（down/move 均触发：字母定位 + 气泡 y 都要跟手） */
    public interface OnLetterChangeListener {
        void onLetterChanged(String letter, float touchY);
    }

    /** 手指抬起回调（隐藏气泡用） */
    public interface OnReleaseListener {
        void onRelease();
    }

    private final List<String> letters = new ArrayList<>();
    private int activeIndex = -1;
    private boolean touching = false;
    private OnLetterChangeListener letterListener;
    private OnReleaseListener releaseListener;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final int textNormalColor;
    private final int textActiveColor;

    /** 触摸热区宽（dp）：字母绘制区居中 */
    private static final float WIDTH_DP = 30f;

    /** 条宽（px）：外部用来给列表让位（RV 右侧 padding） */
    public int getBarWidthPx() {
        return (int) (WIDTH_DP * density);
    }
    /** 字母区上下留白（dp） */
    private static final float PAD_V_DP = 10f;
    private static final float TEXT_SIZE_DP = 10.5f;
    private static final float TEXT_SIZE_ACTIVE_DP = 12.5f;

    public SideIndexBar(Context context) {
        this(context, null);
    }

    public SideIndexBar(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        textNormalColor = context.getColor(R.color.grey_light);
        textActiveColor = context.getColor(R.color.neteas_red);
    }

    public void setOnLetterChangeListener(OnLetterChangeListener l) {
        this.letterListener = l;
    }

    public void setOnReleaseListener(OnReleaseListener l) {
        this.releaseListener = l;
    }

    /** 刷新字母集（按数据出现顺序传入），默认高亮第一个 */
    public void setLetters(List<String> ls) {
        letters.clear();
        if (ls != null) {
            letters.addAll(ls);
        }
        activeIndex = letters.isEmpty() ? -1 : 0;
        invalidate();
    }

    /** 列表滚动反向联动：仅改高亮不回调；触摸中以外都忽略 */
    public void setActiveQuiet(String letter) {
        if (touching) {
            return;
        }
        int idx = letters.indexOf(letter);
        if (idx >= 0 && idx != activeIndex) {
            activeIndex = idx;
            invalidate();
        }
    }

    public boolean isTouching() {
        return touching;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = (int) (WIDTH_DP * density);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (letters.isEmpty()) {
            return;
        }
        float pad = PAD_V_DP * density;
        float cell = (getHeight() - pad * 2f) / letters.size();
        float cx = getWidth() * 0.5f;
        for (int i = 0; i < letters.size(); i++) {
            boolean active = i == activeIndex;
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize((active ? TEXT_SIZE_ACTIVE_DP : TEXT_SIZE_DP) * density);
            paint.setFakeBoldText(active);
            paint.setColor(active ? textActiveColor : textNormalColor);
            // 垂直居中：ascent/descent 均值修正基线
            float y = pad + cell * i + cell * 0.5f - (paint.ascent() + paint.descent()) / 2f;
            canvas.drawText(letters.get(i), cx, y, paint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (letters.isEmpty()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touching = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                hit(event.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touching) {
                    hit(event.getY());
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (touching) {
                    touching = false;
                    invalidate();
                    if (releaseListener != null) {
                        releaseListener.onRelease();
                    }
                }
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /** 触点 y → 字母桶（clamp 到首尾），更新高亮并回调（touchY 同步 clamp 供气泡定位） */
    private void hit(float y) {
        float pad = PAD_V_DP * density;
        float cell = (getHeight() - pad * 2f) / letters.size();
        if (cell <= 0) {
            return;
        }
        int idx = (int) ((y - pad) / cell);
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= letters.size()) {
            idx = letters.size() - 1;
        }
        if (idx != activeIndex) {
            activeIndex = idx;
            invalidate();
        }
        if (letterListener != null) {
            float cy = Math.max(pad, Math.min(getHeight() - pad, y));
            letterListener.onLetterChanged(letters.get(idx), cy);
        }
    }
}
