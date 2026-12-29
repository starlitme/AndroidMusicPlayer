package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

/**
 * 液态玻璃覆盖层（API 33+）：迷你栏 / TAB 栏胶囊的「真·液态玻璃」。
 *
 * 做法（对标 Kyant0/AndroidLiquidGlass，Apache-2.0）：
 *  1. 背景捕获：把内容层录进一个 RenderNode 当 backdrop；
 *     玻璃不再是半透明白色，而是透过它看到被处理过的真实下层画面；
 *  2. 折射：AGSL RuntimeShader —— 圆角矩形 SDF 距离场，靠近边缘的像素沿
 *     法线方向按 circleMap 曲线偏移采样（边缘把背景向内弯折=透镜感），
 *     并带一点色散（R/B 通道反向偏移 1.5px）模拟真实玻璃的彩边；
 *  3. 模糊：RenderEffect.createBlurEffect，串在折射之后（透镜边缘被柔化，
 *     不会出现硬切边）；
 *  4. 材质：**通透配方**——体色刻意压到极低（日 5% 黑、夜 7% 黑，见 colors.xml），
 *     底色几乎原样透出，玻璃的"存在感"由上缘亮边 + 外圈柔光晕 + 边缘折射承担。
 *
 * 为什么体色用暗色而不是白色：透出的是深色列表（#1E1E1E 系），叠白色会变成
 * 灰白雾（旧版"有点白"就是这个）。改用暗色 tint 只压暗透出的画面，
 * 既保持通透、又让迷你栏的浅色文字与列表文字拉开层次——这才是通透玻璃的可用形态。
 * 亮度对照：通透配方胶囊区中位数约 64，旧的白磨砂配方约 89，纯页面底约 38。
 *
 * 本轮相对旧版的关键修正：
 *  - 修掉 normalize(centeredCoord) 在胶囊正中心（为零向量）产生 NaN 的缺陷；
 *  - 折射强度按胶囊高度自适应并改小到位（旧版位移 30px > 透镜带 18px，会把
 *    滚过胶囊的文字揉烂）；折射带收窄到每边 9dp（且不超过半高的 30%）；
 *  - 捕获区按折射/模糊采样半径外扩，不再靠 Shader.TileMode.CLAMP 兜底；
 *  - 去掉无条件 postInvalidateOnAnimation 游戏循环：只在内容真的变了
 *    （滚动、数据刷新、视图树重绘）时重录 backdrop，静止后自动停止出帧；
 *  - 圆角从胶囊背景 drawable 读取，不再写死 h/2，可复用到圆角卡片；
 *  - 每帧不再分配 int[2] 等临时对象；
 *  - 【关键】每轮遍历都必须把玻璃画进显示列表：显示列表是整份替换的，
 *    任何一次"跳过绘制"都会把上一帧的玻璃抹掉，画面按帧忽有忽无（实测闪烁）。
 *    昂贵的背景重录单独按"内容在动 / 缓存过期"节流，与"是否上屏"解耦。
 *
 * 低于 API 33 没有 RuntimeShader，本层不参与（调用方让胶囊退回半透明 tint
 * 玻璃 drawable）；API 31~32 有 RenderEffect 但无法采样下层做透镜，故未实现。
 */
public class GlassOverlayView extends View {

    // ============================================================ AGSL 折射
    /**
     * 圆角矩形折射（AGSL）。移植自 Kyant0/AndroidLiquidGlass 的
     * RoundedRectRefractionShaderString（Apache License 2.0），并做三处改进：
     *  - safeNormalize 替代裸 normalize：胶囊正中心 centeredCoord 是零向量，
     *    裸 normalize 结果未定义（NaN / 黑点）——旧版即踩此坑；
     *  - 形状外像素的深度钳到 0，不会采到形状外的空白；
     *  - R/B 通道反向偏移一点做色散。
     */
    private static final String REFRACTION_SHADER =
            "uniform shader content;\n" +
            "uniform float2 size;\n" +
            "uniform float2 offset;\n" +
            "uniform float4 cornerRadii;\n" +
            "uniform float refractionHeight;\n" +
            "uniform float refractionAmount;\n" +
            "\n" +
            "float radiusAt(float2 centeredCoord, float4 radii) {\n" +
            "    if (centeredCoord.x >= 0.0) {\n" +
            "        if (centeredCoord.y <= 0.0) return radii.y;\n" +
            "        else return radii.z;\n" +
            "    } else {\n" +
            "        if (centeredCoord.y <= 0.0) return radii.x;\n" +
            "        else return radii.w;\n" +
            "    }\n" +
            "}\n" +
            "\n" +
            "float sdRoundedRect(float2 coord, float2 halfSize, float radius) {\n" +
            "    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));\n" +
            "    float outside = length(max(cornerCoord, 0.0)) - radius;\n" +
            "    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);\n" +
            "    return outside + inside;\n" +
            "}\n" +
            "\n" +
            "float2 safeNormalize(float2 v, float2 fallback) {\n" +
            "    float len = length(v);\n" +
            "    return len > 1e-5 ? v / len : fallback;\n" +
            "}\n" +
            "\n" +
            "float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {\n" +
            "    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));\n" +
            "    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {\n" +
            "        return sign(coord) * safeNormalize(max(cornerCoord, 0.0), float2(0.0, 1.0));\n" +
            "    } else {\n" +
            "        float gradX = step(cornerCoord.y, cornerCoord.x);\n" +
            "        return sign(coord) * float2(gradX, 1.0 - gradX);\n" +
            "    }\n" +
            "}\n" +
            "\n" +
            "float circleMap(float x) {\n" +
            "    return 1.0 - sqrt(1.0 - x * x);\n" +
            "}\n" +
            "\n" +
            "half4 main(float2 coord) {\n" +
            "    float2 halfSize = size * 0.5;\n" +
            "    float2 centeredCoord = (coord + offset) - halfSize;\n" +
            "    float radius = radiusAt(centeredCoord, cornerRadii);\n" +
            "    float sd = sdRoundedRect(centeredCoord, halfSize, radius);\n" +
            "\n" +
            "    // 透镜带之外：原样透出\n" +
            "    if (-sd >= refractionHeight) {\n" +
            "        return content.eval(coord);\n" +
            "    }\n" +
            "\n" +
            "    // 只在形状内侧取深度（形状外的像素本来就会被裁掉）\n" +
            "    float edgeDepth = clamp(-sd, 0.0, refractionHeight) / refractionHeight;\n" +
            "    float d = circleMap(1.0 - edgeDepth) * refractionAmount;\n" +
            "\n" +
            "    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));\n" +
            "    float2 grad = safeNormalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius),\n" +
            "                                float2(0.0, -1.0));\n" +
            "    // 旧版这里写的是 normalize(gradSd + depthEffect * normalize(centeredCoord))：\n" +
            "    // 中心处 inner normalize 为零向量 -> NaN。depthEffect 恒为 0，直接去掉该层。\n" +
            "\n" +
            "    float2 refractedCoord = coord + d * grad;\n" +
            "\n" +
            "    half4 base = content.eval(refractedCoord);\n" +
            "    // 色散：R 与 B 反向偏移一点，边缘出现极淡的彩边\n" +
            "    half baseR = content.eval(refractedCoord + grad * 1.5).r;\n" +
            "    half baseB = content.eval(refractedCoord - grad * 1.5).b;\n" +
            "    return half4(baseR, base.g, baseB, base.a);\n" +
            "}\n";

    private static final int MAX_CAPSULES = 4;
    /**
     * 热身窗口（ms）：开启玻璃 / 回到前台 / 尺寸变化后，在这段时间内持续重绘。
     * 冷启动时本视图在一次遍历里通常只被绘制一遍，而那一帧列表往往还没布局完成，
     * 抓到的背景是错的（表现为胶囊完全透明）。热身期保证内容就位后再补若干帧。
     */
    private static final long WARMUP_MS = 900L;
    /** 热身期背景重录间隔（ms）：给列表布局留出时间，避免抓到未就绪的内容 */
    private static final long WARMUP_RECORD_MS = 120L;
    /**
     * 显式刷新（{@link #invalidateBackdrop()}：切页/切 Tab/列表重建）后的热身窗口。
     * 比冷启动热身短：只需覆盖"新页面从 setVisibility 到测量布局完成"的
     * 一两帧，不必像冷启动那样等整棵列表铺完。
     */
    private static final long REFRESH_WARMUP_MS = 400L;
    /** 内容移动中的背景重录间隔（ms）：~30fps 跟随，肉眼察觉不到但省近半开销 */
    private static final long MOTION_RECORD_MS = 33L;
    /**
     * 背景缓存最长有效期（ms）。超过它，下一次绘制会重录背景。
     * 静止时本视图通常根本不被遍历，所以这个值只决定「偶尔的刷新」
     * 会让背景滞后多久，不影响静止状态的耗电（空闲实测 0 帧）。
     */
    private static final long BACKDROP_MAX_AGE_MS = 1200L;
    /** 运动信号中断多久后判定内容已静止、彻底停止出帧（ms） */
    private static final long IDLE_STOP_MS = 250L;

    private View contentView;
    private View[] capsules = new View[MAX_CAPSULES];
    private int capsuleCount;

    private final RenderNode[] nodes = new RenderNode[MAX_CAPSULES];
    private final RuntimeShader[] shaders = new RuntimeShader[MAX_CAPSULES];
    private final Path[] paths = new Path[MAX_CAPSULES];
    private final RectF[] nodeRects = new RectF[MAX_CAPSULES];
    private final float[] cornerRadii = new float[MAX_CAPSULES];
    private final LinearGradient[] sheenGradients = new LinearGradient[MAX_CAPSULES];
    private final float[] sheenAnchors = new float[MAX_CAPSULES];

    private final Paint solidPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect clipBounds = new Rect();
    private final int[] selfLoc = new int[2];
    private final int[] capsuleLoc = new int[2];

    private boolean glassOn;
    private long lastMotionAt;
    private long warmupUntil;
    private long lastRecordAt;
    /** 上一次看到的可滚动内容位置：只有它变化才算「内容在动」 */
    private int lastScrollOffset = Integer.MIN_VALUE;
    /** 内容层里真正会滚动的子视图（RecyclerView），滚动跟随与偏移检测都靠它 */
    private View scrollTarget;
    /** 各胶囊上一次录制的节点位置与尺寸（复用缓存时算 shader 偏移用） */
    private final int[] recordedLeft = new int[MAX_CAPSULES];
    private final int[] recordedTop = new int[MAX_CAPSULES];
    private final int[] recordedW = new int[MAX_CAPSULES];
    private final int[] recordedH = new int[MAX_CAPSULES];
    /** 上一次看到的胶囊可见性：显隐变化必须让玻璃重绘，否则会留下"永远钉住"的残影 */
    private final boolean[] capsuleShown = new boolean[MAX_CAPSULES];

    private final float density;
    private int backdropColor;
    /**
     * 背景模糊强度（以 dp 计，乘 density 使用）。越小越通透。
     * 通透配方的关键参数之一：模糊越大越像磨砂白板，越小越能看清底色形状。
     */
    private float blurDp = 1.2f;
    private int fillColor;
    private int sheenColor;
    private int rimColor;
    private int shadowColor;
    private int borderColor;

    /**
     * 视图树马上要重绘：说明下层内容可能变了（列表滚动/切歌/图片加载完成）。
     * 只在「确实在动」时才推动重录——列表滚动时 RecyclerView 每帧都会重绘，
     * 这个回调就成了滚动跟随信号。若不设这道闸，跑马灯/进度条这类自身
     * 每帧 invalidate 的控件会把整棵内容树的重绘一路带起来，
     * 玻璃就又变成每帧空转（正是旧版 postInvalidateOnAnimation 的老问题）。
     */
    private final ViewTreeObserver.OnPreDrawListener preDrawListener =
            new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    // 内容树即将重绘 ≠ 内容真的变了：本视图自己 invalidate 引起的遍历
                    // 也会走到这里，若无条件再 invalidate 就变成自驱动的死循环
                    //（实测空闲时 6 秒画了 325 帧）。所以只在「可滚动内容的位置真的
                    // 变了」时才认作运动信号——这正是滚动跟随所需要的那一个信号。
                    int off = scrollOffset();
                    if (off != lastScrollOffset) {
                        lastScrollOffset = off;
                        noteMotion();
                        invalidate();
                    }
                    return true;
                }
            };

    /**
     * 滚动回调：抬手后的惯性滑动（fling）不一定每次都重绘内容视图，
     * 但 onScrollChange 必定逐帧回调，用它保证滚动全程玻璃跟得上。
     */
    private final OnScrollChangeListener scrollListener = new OnScrollChangeListener() {
        @Override
        public void onScrollChange(View v, int scrollX, int scrollY, int oldScrollX, int oldScrollY) {
            noteMotion();
            invalidate();
        }
    };

    /**
     * 布局遍历结束后检查各胶囊显隐。
     *
     * 胶囊的显隐由各页面直接 setVisibility 控制，不会通知本视图；而玻璃的显示列表
     * 是整份替换的，被隐藏的胶囊若没能让玻璃重绘一次，那份玻璃会一直留在显示列表里
     *（表现为"已经隐藏了但玻璃还钉在原位"）。这里发现显隐变化就补一次重绘。
     */
    private final ViewTreeObserver.OnGlobalLayoutListener layoutListener =
            new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    if (!glassOn) {
                        return;
                    }
                    boolean changed = false;
                    for (int i = 0; i < capsuleCount; i++) {
                        View cap = capsules[i];
                        boolean shown = cap != null && cap.isAttachedToWindow()
                                && cap.getVisibility() == VISIBLE
                                && cap.getWidth() > 0 && cap.getHeight() > 0;
                        if (capsuleShown[i] != shown) {
                            capsuleShown[i] = shown;
                            changed = true;
                        }
                    }
                    if (changed) {
                        noteMotion();
                        invalidate();
                    }
                }
            };

    public GlassOverlayView(Context context) {
        this(context, null);
    }

    public GlassOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        backdropColor = context.getColor(R.color.black_light);
        fillColor = context.getColor(R.color.glass_fill);
        sheenColor = context.getColor(R.color.glass_sheen);
        rimColor = context.getColor(R.color.glass_rim);
        shadowColor = context.getColor(R.color.glass_shadow);
        borderColor = context.getColor(R.color.glass_border);
        for (int i = 0; i < MAX_CAPSULES; i++) {
            paths[i] = new Path();
            nodeRects[i] = new RectF();
            sheenAnchors[i] = Float.NaN;
            cornerRadii[i] = -1f;
        }
        rimPaint.setStyle(Paint.Style.STROKE);
        shadowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(0.75f * density);
        borderPaint.setColor(borderColor);
        // 外圈柔光晕：比亮边宽一档、淡一档，模拟玻璃边缘的白光溢出
        glowPaint.setStrokeWidth(3.5f * density);
        int rimAlpha = (rimColor >>> 24) & 0xFF;
        glowPaint.setColor((rimColor & 0x00FFFFFF) | (Math.max(6, rimAlpha / 5) << 24));
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
    }

    /** 绑定内容层（背景捕获来源）与要画玻璃的胶囊视图（迷你栏/TAB 栏） */
    public void bind(View content, View... capsuleViews) {
        contentView = content;
        int n = capsuleViews == null ? 0 : Math.min(capsuleViews.length, MAX_CAPSULES);
        for (int i = 0; i < MAX_CAPSULES; i++) {
            capsules[i] = i < n ? capsuleViews[i] : null;
            cornerRadii[i] = -1f;
            sheenAnchors[i] = Float.NaN;
        }
        capsuleCount = n;
        startWarmup();
        if (isAttachedToWindow()) {
            detachListeners();
            attachListeners();
        }
        invalidate();
    }

    /** 背景兜底色（内容透明处垫底用）：组内/歌单详情页背景是封面取色动态设置的
     *  card 色，不是 black_light——由页面在取色后调用传入当前卡片色 */
    public void setBackdropColor(int color) {
        if (backdropColor != color) {
            backdropColor = color;
            invalidate();
        }
    }

    /** 开关（各页面 applyLiquidGlass 调用；API<33 时不会启用） */
    public void setGlassEnabled(boolean on) {
        if (glassOn != on) {
            glassOn = on;
            startWarmup();
            invalidate();
        }
    }

    /** 内容已经变化（滚动/切歌/列表刷新/主题重设）：立即重录 backdrop 并出帧 */
    public void invalidateBackdrop() {
        // 切页后真正在滚的往往是另一个列表（片库=video_rv、歌单=playlist_rv），
        // 而滚动跟随只挂在绑定那一刻找到的那个 RecyclerView 上——不重找，
        // 新页面的滚动完全不产生运动信号，底纹会一直停在切页那一帧。
        refreshScrollTarget();
        noteMotion();
        startWarmup(REFRESH_WARMUP_MS);
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attachListeners();
        startWarmup();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        detachListeners();
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible && glassOn) {
            // 回到前台重新热身（后台期间内容可能已经变了）
            startWarmup();
            invalidate();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        startWarmup();
        noteMotion();
        for (int i = 0; i < MAX_CAPSULES; i++) {
            cornerRadii[i] = -1f;
            sheenAnchors[i] = Float.NaN;
        }
    }

    /** 进入热身期：接下来 WARMUP_MS 内持续重绘，直到抓到内容已就位的那一帧 */
    private void startWarmup() {
        startWarmup(WARMUP_MS);
    }

    /** 指定时长的热身窗口（ms） */
    private void startWarmup(long ms) {
        warmupUntil = System.nanoTime() / 1_000_000L + ms;
        noteMotion();
    }

    /**
     * 重找内容层里真正会滚动的子视图。
     *
     * 页面容器是互斥显隐的（曲库/歌单/片库各一个 RecyclerView），绑定那一刻
     * 只能找到当时可见的那个；切页后必须重找并搬走滚动监听，否则：
     *  - 新页面的滚动不产生运动信号 → 底纹停在上次录制的那一帧（画面与
     *    手指下的内容对不上，观感上就是"胶囊糊着一块不动的东西"）；
     *  - 旧页面的滚动监听留在已经 GONE 的列表上，白跑。
     */
    private void refreshScrollTarget() {
        if (contentView == null || !isAttachedToWindow()) {
            return;
        }
        View found = findScrollable(contentView);
        if (found == scrollTarget) {
            return;
        }
        if (scrollTarget != null) {
            scrollTarget.setOnScrollChangeListener(null);
        }
        scrollTarget = found;
        lastScrollOffset = Integer.MIN_VALUE;
        if (scrollTarget != null) {
            scrollTarget.setOnScrollChangeListener(scrollListener);
        }
    }

    /**
     * 内容层是否已经布局出可画的东西。
     *
     * 切页那一帧新容器刚从 GONE 变 VISIBLE：还没测量布局（宽高为 0），
     * 这帧录出来的底纹等于只有 {@code drawColor(backdropColor)} 垫的页面底色，
     * 胶囊就变成一块死黑的平面；而且底纹有 1.2s 缓存有效期、又没有运动信号，
     * 这一帧往往会一直留着——"切 TAB 后迷你栏/TAB 栏变黑"的成因。
     * 未就绪时宁可不录，沿用上一份底纹，等热身期下一轮再录。
     */
    private boolean contentReady() {
        View root = contentView;
        if (root == null || root.getWidth() <= 0 || root.getHeight() <= 0) {
            return false;
        }
        if (!(root instanceof ViewGroup)) {
            return true;
        }
        ViewGroup group = (ViewGroup) root;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child != null && child.getVisibility() == VISIBLE
                    && child.getWidth() > 0 && child.getHeight() > 0) {
                return true; // 当前显示的那个页面容器已布局
            }
        }
        return false;
    }

    /** 记录「内容刚刚动过」：玻璃据此决定要不要继续逐帧重录 */
    private void noteMotion() {
        lastMotionAt = System.nanoTime() / 1_000_000L;
    }

    /** 内容是否仍在动：最近 IDLE_STOP_MS 内有过运动信号 */
    private boolean isMoving() {
        return System.nanoTime() / 1_000_000L - lastMotionAt < IDLE_STOP_MS;
    }

    /**
     * 内容层的滚动位置。用反射调 computeVerticalScrollOffset（避免硬依赖
     * RecyclerView 包），取不到返回一个不会与真实偏移相等的哨兵值。
     */
    private int scrollOffset() {
        View scroller = scrollTarget;
        if (scroller == null || !scroller.isAttachedToWindow()) {
            return Integer.MIN_VALUE;
        }
        try {
            Object v = scroller.getClass().getMethod("computeVerticalScrollOffset").invoke(scroller);
            return v instanceof Integer ? (Integer) v : Integer.MIN_VALUE;
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    private void attachListeners() {
        if (contentView == null) {
            return;
        }
        ViewTreeObserver vto = contentView.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(preDrawListener);
        }
        // 显隐检测挂在父容器上：胶囊是本视图的兄弟节点，挂在自己的观察者上
        // 收不到兄弟的显隐变化；挂父容器才能在同一棵树的布局遍历里被发现
        android.view.ViewParent parent = getParent();
        attachLayoutListener(parent instanceof View ? (View) parent : null);
        scrollTarget = findScrollable(contentView);
        lastScrollOffset = Integer.MIN_VALUE;
        // 滚动回调挂在真正会滚的那个子视图上（内容根是普通 LinearLayout，
        // 它自己永远不会触发 onScrollChange）
        if (scrollTarget != null) {
            scrollTarget.setOnScrollChangeListener(scrollListener);
        }
    }

    private void detachListeners() {
        if (contentView != null) {
            ViewTreeObserver vto = contentView.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.removeOnPreDrawListener(preDrawListener);
            }
        }
        detachLayoutListener();
        if (scrollTarget != null) {
            scrollTarget.setOnScrollChangeListener(null);
        }
    }

    private View layoutListenerHost;

    private void attachLayoutListener(View host) {
        if (host == null) {
            return;
        }
        ViewTreeObserver vto = host.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnGlobalLayoutListener(layoutListener);
            layoutListenerHost = host;
        }
    }

    private void detachLayoutListener() {
        if (layoutListenerHost != null) {
            ViewTreeObserver vto = layoutListenerHost.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.removeOnGlobalLayoutListener(layoutListener);
            }
            layoutListenerHost = null;
        }
    }

    /** 在内容层里找可滚动子视图（RecyclerView）：不引入对该包的编译期依赖 */
    private View findScrollable(View root) {
        if (!(root instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) root;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (child.getClass().getName().endsWith("RecyclerView")) {
                return child;
            }
            View nested = findScrollable(child);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!glassOn || contentView == null || Build.VERSION.SDK_INT < 33) {
            return;
        }
        long now = System.nanoTime() / 1_000_000L;
        boolean warming = now < warmupUntil;

        // 【必须每轮遍历都画】，绝不能在这里"跳过本帧"：本视图的显示列表是整份
        // 替换的，任何一次没画玻璃的遍历都会把上一帧的玻璃抹掉，于是画面按帧
        // 忽有忽无——这就是滚动时看到的闪烁（录屏实测：玻璃 85 / 页面 37
        // 两态逐帧交替）。玻璃本身复用已录背景时只是合成，代价很低；
        // 真正贵的是重录背景，所以只把它按"内容在动 / 缓存过期"节流。
        long age = now - lastRecordAt;
        // 运动中也限速重录（~33ms ≈ 30fps 跟随）：滚动 1~2 帧的背景滞后在视觉上
        // 察觉不到，但能省掉近一半的「重录整棵内容树」开销——这个开销与玻璃本身
        // 无关，是重放列表绘制操作的成本。
        long minInterval = warming ? WARMUP_RECORD_MS
                : (isMoving() ? MOTION_RECORD_MS : BACKDROP_MAX_AGE_MS);
        // 内容没就绪（切页后新容器尚未测量布局）就不录：那一帧只能录到页面
        // 底色，胶囊会变成一块死黑（见 contentReady 注释）
        boolean ready = contentReady();
        boolean record = ready && (lastRecordAt == 0L || age >= minInterval);
        if (record) {
            lastRecordAt = now;
        }

        getLocationInWindow(selfLoc);
        boolean visibilityChanged = false;
        for (int i = 0; i < capsuleCount; i++) {
            View cap = capsules[i];
            boolean drawable = cap != null && cap.isAttachedToWindow()
                    && cap.getVisibility() == VISIBLE
                    && cap.getWidth() > 0 && cap.getHeight() > 0;
            // 胶囊显隐由 Activity 直接控制，不会通知本视图。这里顺手比对一次：
            // 一旦发现变化就追加一轮无效化，确保隐藏的胶囊不会把玻璃残留在
            // 显示列表里（否则回滚到顶部后玻璃仍钉在原位）。
            if (capsuleShown[i] != drawable) {
                capsuleShown[i] = drawable;
                visibilityChanged = true;
            }
            if (!drawable) {
                continue;
            }
            drawOne(canvas, i, cap, record);
        }
        // 内容移动中（滚动/惯性）主动排下一帧，保证跟随不依赖外部 invalidate；
        // 静止后自然停下，不存在空转。
        if (warming || isMoving() || visibilityChanged) {
            invalidate();
        }
    }

    /**
     * 把玻璃「下面」的内容绘制进捕获画布。
     *
     * 以前是 contentView.draw(rc)——整棵内容树重放一遍。页面内容多时（详情页列表
     * 能到几十个子视图）代价很高，而黑胶旋转这类只在左下角的小动画会不断触发
     * 重录，等于为了一个 52dp 胶囊的底纹反复重绘整页。
     *
     * 现在改为：若 contentView 就是本浮层的兄弟容器（主页/详情页都是这种结构），
     * 只绘制排在浮层之前的兄弟视图——那正是玻璃背后可见的部分；浮层之后的兄弟
     * （迷你栏/吸顶条等）本来就在玻璃之上，不该进入底纹。结构不匹配时退回整树绘制。
     */
    private void drawBackdrop(Canvas rc) {
        View parent = (View) getParent();
        if (parent instanceof ViewGroup && contentView != null && contentView == parent) {
            ViewGroup group = (ViewGroup) parent;
            int myIndex = group.indexOfChild(this);
            boolean drewAny = false;
            for (int i = 0; i < myIndex; i++) {
                View sibling = group.getChildAt(i);
                if (sibling != null && sibling.getVisibility() != View.GONE) {
                    sibling.draw(rc);
                    drewAny = true;
                }
            }
            if (drewAny) {
                return;
            }
        }
        contentView.draw(rc);
    }

    private void drawOne(Canvas canvas, int i, View cap, boolean record) {
        cap.getLocationInWindow(capsuleLoc);
        int left = capsuleLoc[0] - selfLoc[0];
        int top = capsuleLoc[1] - selfLoc[1];
        int w = cap.getWidth();
        int h = cap.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float radius = cornerRadiusOf(i, cap);

        // 透镜参数按胶囊高度自适应；捕获区要外扩到「折射位移 + 模糊半径」之外，
        // 否则边缘像素只能采到形状外的空白（靠 CLAMP 兜底会糊掉边缘）。
        // 9dp 带宽 + 30% 高度上限：64dp 高的胶囊上每边约 9dp，透镜只出现在边缘，
        // 中间大面积仍是干净的磨砂面（旧版带宽 14dp、位移 10dp，位移比带宽还宽）
        float refractionHeight = Math.min(9f * density, h * 0.30f);
        float refractionAmount = 5f * density;
        float blurPx = blurDp * density;
        float pad = Math.max(refractionAmount, refractionHeight) + blurPx + 2f * density;

        RectF r = nodeRects[i];
        canvas.getClipBounds(clipBounds);
        r.set(left - pad, top - pad, left + w + pad, top + h + pad);
        if (!r.intersect(clipBounds.left, clipBounds.top, clipBounds.right, clipBounds.bottom)) {
            return;
        }
        int rw = Math.round(r.width());
        int rh = Math.round(r.height());
        if (rw <= 1 || rh <= 1) {
            return;
        }
        int nl = Math.round(r.left);
        int nt = Math.round(r.top);

        // 1) 捕获背景：内容层录进 RenderNode（节点坐标以节点左上角为原点）。
        //    record=false 时直接复用上一轮录好的节点内容（GPU 纹理已在，
        //    重画只是合成，代价极低），这样每轮遍历都能把玻璃留在显示列表里。
        RenderNode node = nodes[i];
        if (node == null) {
            node = new RenderNode("glass" + i);
            nodes[i] = node;
        }
        if (record || !node.hasDisplayList()) {
            // 重录：节点位置=当前捕获区，并记下它，供后续复用轮次计算 shader 偏移
            node.setPosition(nl, nt, nl + rw, nt + rh);
            RecordingCanvas rc = node.beginRecording(rw, rh);
            rc.drawColor(backdropColor);  // 内容透明处垫页面底色（与根背景一致）
            rc.translate(-nl, -nt);
            drawBackdrop(rc);
            node.endRecording();
            recordedLeft[i] = nl;
            recordedTop[i] = nt;
            recordedW[i] = rw;
            recordedH[i] = rh;
        } else {
            // 复用缓存的背景内容：必要时把节点摆到新的捕获区位置。
            // 只挪位置不重录——胶囊位置通常不变，这条极少走到。
            if (recordedLeft[i] != nl || recordedTop[i] != nt) {
                node.setPosition(nl, nt, nl + recordedW[i], nt + recordedH[i]);
            }
        }

        // 2) 折射 shader uniforms（尺寸/圆角/弯曲范围与强度）
        RuntimeShader shader = shaders[i];
        if (shader == null) {
            shader = new RuntimeShader(REFRACTION_SHADER);
            shaders[i] = shader;
        }
        shader.setFloatUniform("size", (float) w, (float) h);
        shader.setFloatUniform("offset", (float) (nl - left), (float) (nt - top));
        shader.setFloatUniform("cornerRadii", radius, radius, radius, radius);
        shader.setFloatUniform("refractionHeight", refractionHeight);
        shader.setFloatUniform("refractionAmount", -refractionAmount);

        // 3) 串链：content → 折射 → 模糊（模糊放最后，透镜边缘被柔化，无硬切边）
        RenderEffect refraction = RenderEffect.createRuntimeShaderEffect(shader, "content");
        RenderEffect blur = RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP);
        node.setRenderEffect(RenderEffect.createChainEffect(refraction, blur));

        // 4) 裁剪到胶囊形状：玻璃体 + 顶部受光渐变
        Path path = paths[i];
        path.reset();
        path.addRoundRect(left, top, left + w, top + h, radius, radius, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(path);
        canvas.drawRenderNode(node);
        solidPaint.setColor(fillColor);
        canvas.drawRect(left, top, left + w, top + h, solidPaint);
        float anchor = top;
        if (sheenGradients[i] == null || sheenAnchors[i] != anchor) {
            sheenGradients[i] = new LinearGradient(0f, top, 0f, top + h,
                    sheenColor, sheenColor & 0x00FFFFFF, Shader.TileMode.CLAMP);
            sheenAnchors[i] = anchor;
        }
        sheenPaint.setShader(sheenGradients[i]);
        canvas.drawRect(left, top, left + w, top + h, sheenPaint);
        canvas.restore();

        // 5) 边缘光照：上缘亮白亮边（只画上半段）+ 下缘极淡内阴影（只画下半段）+ 外圈柔光晕
        float rimW = 1.15f * density;
        rimPaint.setStrokeWidth(rimW);
        rimPaint.setColor(rimColor);
        shadowPaint.setStrokeWidth(1.6f * density);
        shadowPaint.setColor(shadowColor);
        canvas.save();
        canvas.clipRect(left, top, left + w, top + h);
        canvas.save();
        canvas.clipRect(left, top, left + w, top + h * 0.5f);
        canvas.drawPath(path, rimPaint);
        canvas.restore();
        canvas.save();
        canvas.clipRect(left, top + h * 0.45f, left + w, top + h);
        canvas.drawPath(path, shadowPaint);
        canvas.restore();
        canvas.restore();

        canvas.drawPath(path, glowPaint);
        canvas.drawPath(path, borderPaint);
    }

    /**
     * 胶囊圆角：优先从背景 drawable（GradientDrawable，如 floating_nav_bar_bg
     * 的 28dp / floating_mini_bar_bg 的 31dp）读取，读不到才退回半高（全胶囊）。
     * 这样把玻璃复用到圆角卡片上也无需改代码。
     */
    private float cornerRadiusOf(int i, View cap) {
        float r = cornerRadii[i];
        if (r > 0f) {
            return r;
        }
        r = -1f;
        try {
            android.graphics.drawable.Drawable bg = cap.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                android.graphics.drawable.GradientDrawable gd =
                        (android.graphics.drawable.GradientDrawable) bg;
                float[] radii = gd.getCornerRadii();
                if (radii != null && radii.length > 0) {
                    r = radii[0];
                } else {
                    r = gd.getCornerRadius();
                }
            }
        } catch (Throwable ignored) {
        }
        if (r <= 0f) {
            r = cap.getHeight() * 0.5f;
        }
        cornerRadii[i] = r;
        return r;
    }
}
