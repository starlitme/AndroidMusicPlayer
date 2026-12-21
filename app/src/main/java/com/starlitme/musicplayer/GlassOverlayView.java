package com.starlitme.musicplayer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.AttributeSet;
import android.view.View;

/**
 * 液态玻璃覆盖层（API 33+）：迷你栏 / TAB 栏胶囊的「真·液态玻璃」。
 *
 * 做法（对标 Kyant0/AndroidLiquidGlass，Apache-2.0）：
 *  1. 背景捕获：把内容层（列表/封面）录进一个 RenderNode 当 backdrop；
 *     玻璃不再是半透明白色，而是透过它看到被处理过的真实下层画面；
 *  2. 模糊：RenderEffect.createBlurEffect；
 *  3. 折射：AGSL RuntimeShader —— 圆角矩形 SDF 距离场，靠近边缘的像素沿
 *     法线方向按 circleMap 曲线偏移采样（边缘把背景向内弯折=透镜感）；
 *  4. 高光：顶部线性渐隐白光 + 胶囊描边（模拟受光边反光）。
 * 三层用 RenderEffect.createChainEffect 串链：content → blur → refraction。
 *
 * 低于 API 33 没有 RuntimeShader，本层不参与（MainActivity 让胶囊退回
 * 原来的半透明 tint 假玻璃 drawable）；API 31~32 可退化为纯模糊（未接）。
 *
 * 自驱动：onDraw 末尾 postInvalidateOnAnimation() 每帧重录 backdrop 并重绘，
 * 列表滚动/封面加载等下层变化即时反映（仅开关开启期间活跃）。
 */
public class GlassOverlayView extends View {

    /**
     * 圆角矩形折射（AGSL）。移植自 Kyant0/AndroidLiquidGlass 的
     * RoundedRectRefractionShaderString（Apache License 2.0）：
     * uniform shader content 由 RenderEffect.createRuntimeShaderEffect 注入，
     * 提供被捕获的背景画面。边缘 refractionHeight 内：d = circleMap(1 - |sd|/h)
     * * amount，采样坐标沿 SDF 梯度外推（lens 弯折）；范围外原样采样。
     */
    private static final String REFRACTION_SHADER =
            "uniform shader content;\n" +
            "uniform float2 size;\n" +
            "uniform float2 offset;\n" +
            "uniform float4 cornerRadii;\n" +
            "uniform float refractionHeight;\n" +
            "uniform float refractionAmount;\n" +
            "uniform float depthEffect;\n" +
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
            "float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {\n" +
            "    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));\n" +
            "    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {\n" +
            "        return sign(coord) * normalize(max(cornerCoord, 0.0));\n" +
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
            "    if (-sd >= refractionHeight) {\n" +
            "        return content.eval(coord);\n" +
            "    }\n" +
            "    sd = min(sd, 0.0);\n" +
            "    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;\n" +
            "    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));\n" +
            "    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));\n" +
            "    float2 refractedCoord = coord + d * grad;\n" +
            "    return content.eval(refractedCoord);\n" +
            "}\n";

    private View contentView;
    private View[] capsules = new View[0];

    private RenderNode[] nodes;
    private RuntimeShader[] shaders;
    private final Path[] paths = {new Path(), new Path()};

    private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean glassOn;
    private final float density;
    private int backdropColor;
    private int tintColor;
    private int highlightColor;
    private int strokeColor;

    public GlassOverlayView(Context context) {
        this(context, null);
    }

    public GlassOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        backdropColor = context.getColor(R.color.black_light);
        tintColor = context.getColor(R.color.glass_overlay_tint);
        highlightColor = context.getColor(R.color.glass_overlay_highlight);
        // 描边用玻璃专用色：亮色=白亮边（荣耀音乐观感：白边在亮底上形成亮圈），
        // 夜间=淡白描边（见 values-night）；另叠一圈更宽的柔光晕模拟白边辉光
        strokeColor = context.getColor(R.color.glass_overlay_stroke);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(1.2f * density);
        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(3f * density);
        int sa = (strokeColor >>> 24) & 0xFF;
        glowPaint.setColor((strokeColor & 0x00FFFFFF) | (Math.max(8, sa / 3) << 24));
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
    }

    /** 绑定内容层（背景捕获来源）与要画玻璃的胶囊视图（迷你栏/TAB 栏） */
    public void bind(View content, View... capsuleViews) {
        contentView = content;
        capsules = capsuleViews == null ? new View[0] : capsuleViews;
        nodes = new RenderNode[capsules.length];
        shaders = new RuntimeShader[capsules.length];
        invalidate();
    }

    /** 背景兜底色（内容透明处垫底用）：组内/歌单详情页背景是封面取色动态设置的
     *  card 色，不是 black_light——由页面在取色后调用传入当前卡片色 */
    public void setBackdropColor(int color) {
        backdropColor = color;
    }

    /** 开关（MainActivity.applyLiquidGlass 调用；API<33 时不会启用） */
    public void setGlassEnabled(boolean on) {
        if (glassOn != on) {
            glassOn = on;
            invalidate();
        }
        if (on && Build.VERSION.SDK_INT >= 33) {
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!glassOn || contentView == null || Build.VERSION.SDK_INT < 33) {
            return;
        }
        int[] selfLoc = new int[2];
        getLocationInWindow(selfLoc);
        for (int i = 0; i < capsules.length; i++) {
            View cap = capsules[i];
            if (cap == null || !cap.isShown() || cap.getWidth() <= 0 || cap.getHeight() <= 0) {
                continue;
            }
            drawOne(canvas, i, cap, selfLoc);
        }
        // 自驱动下一帧（滚动/封面加载等下层变化即时反映；仅开启期间活跃）
        postInvalidateOnAnimation();
    }

    private void drawOne(Canvas canvas, int i, View cap, int[] selfLoc) {
        int[] cl = new int[2];
        cap.getLocationInWindow(cl);
        int left = cl[0] - selfLoc[0];
        int top = cl[1] - selfLoc[1];
        int w = cap.getWidth();
        int h = cap.getHeight();
        if (w <= 0 || h <= 0 || left >= getWidth() || top >= getHeight()) {
            return;
        }
        float radius = h / 2f; // 胶囊：半径=半高

        // 1) 捕获背景：内容层录进 RenderNode（节点坐标 = 胶囊局部坐标）
        RenderNode node = nodes[i];
        if (node == null) {
            node = new RenderNode("glass" + i);
            nodes[i] = node;
        }
        node.setPosition(left, top, left + w, top + h);
        RecordingCanvas rc = node.beginRecording();
        rc.drawColor(backdropColor); // 内容透明处垫页面底色（与根背景一致）
        rc.translate(-left, -top);
        contentView.draw(rc);
        node.endRecording();

        // 2) 折射 shader  uniforms（尺寸/圆角/弯曲范围与强度）
        RuntimeShader shader = shaders[i];
        if (shader == null) {
            shader = new RuntimeShader(REFRACTION_SHADER);
            shaders[i] = shader;
        }
        float refractionHeight = Math.min(12f * density, h * 0.35f);
        float refractionAmount = 10f * density;
        shader.setFloatUniform("size", w, h);
        shader.setFloatUniform("offset", 0f, 0f);
        shader.setFloatUniform("cornerRadii", radius, radius, radius, radius);
        shader.setFloatUniform("refractionHeight", refractionHeight);
        shader.setFloatUniform("refractionAmount", -refractionAmount);
        shader.setFloatUniform("depthEffect", 0f);

        // 3) 串链：content → blur → refraction
        RenderEffect refraction = RenderEffect.createRuntimeShaderEffect(shader, "content");
        // 模糊：再降一档（3dp → 1.5dp）——整体更通透、几乎不糊，只留轻微柔化
        float blurPx = 1.5f * density;
        RenderEffect blur = RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP);
        node.setRenderEffect(Build.VERSION.SDK_INT >= 31
                ? RenderEffect.createChainEffect(refraction, blur) : refraction);

        // 4) 裁剪到胶囊形状绘制
        Path path = paths[i];
        path.reset();
        path.addRoundRect(left, top, left + w, top + h, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(path);
        canvas.drawRenderNode(node);
        // 玻璃体几乎不加白 tint（荣耀音乐观感 = 纯背景透出，更透明）
        tintPaint.setColor(tintColor);
        canvas.drawRect(left, top, left + w, top + h, tintPaint);
        // 不加高亮层：荣耀音乐的“亮”来自透出的背景色本身，不叠白光渐变
        canvas.restore();
        // 胶囊描边：宽柔光晕 + 细亮边（白边辉光感，贴近荣耀音乐的亮色玻璃边缘）
        canvas.drawPath(path, glowPaint);
        strokePaint.setColor(strokeColor);
        canvas.drawPath(path, strokePaint);
    }
}