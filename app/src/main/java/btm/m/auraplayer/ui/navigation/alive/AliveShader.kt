// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import com.kyant.backdrop.RuntimeShader
import com.kyant.backdrop.asComposeShader
import com.kyant.backdrop.isRuntimeShaderSupported

/**
 * Alive 的单 shader 合成：一次求并集 SDF，再从并集上算着色、内晕、跟手光与边缘光。
 * 因为 rim / 内晕 / 阴影都取自并集，融合后的外轮廓只有一圈连续的光。
 */
internal object AliveShader {

    const val MAX_NODES = 6

    /** 遮罩通道：只输出并集覆盖率，配合 DstIn 裁掉融合域外的背景。 */
    const val MODE_MASK = 0

    /** 材质通道：着色 + 内晕 + 跟手光 + 边缘光。 */
    const val MODE_MATERIAL = 1

    /** 投影通道：对并集做解析软阴影，只投一次。 */
    const val MODE_SHADOW = 2

    private fun nodeUniforms(): String = buildString {
        for (i in 0 until MAX_NODES) {
            append("uniform float2 c$i;\n")
            append("uniform float2 h$i;\n")
            append("uniform float r$i;\n")
            append("uniform float k$i;\n")
            append("layout(color) uniform half4 tint$i;\n")
        }
    }

    private fun unionBody(): String = buildString {
        append("    float d = 100000.0;\n")
        for (i in 0 until MAX_NODES) {
            append("    if (nodeCount > $i) d = smin(d, sdRBox(p, c$i, h$i, r$i), k$i);\n")
        }
        append("    return d;\n")
    }

    private fun tintBody(): String = buildString {
        append("    float4 acc = float4(0.0);\n")
        append("    float aw = 0.0;\n")
        for (i in 1 until MAX_NODES) {
            append("    if (nodeCount > $i) {\n")
            append("        float w = 1.0 - smoothstep(0.0, chipFeather, sdRBox(pw, c$i, h$i, r$i));\n")
            append("        acc += float4(tint$i) * w;\n")
            append("        aw += w;\n")
            append("    }\n")
        }
        append("    float4 col = aw > 0.0001 ? mix(float4(tint0), acc / aw, clamp(aw, 0.0, 1.0)) : float4(tint0);\n")
    }

    val SOURCE: String = """
uniform int nodeCount;
uniform int mode;
${nodeUniforms()}
layout(color) uniform half4 glowColor;
layout(color) uniform half4 lightColor;
layout(color) uniform half4 rimColor;
uniform float glowAlpha;
uniform float glowWidth;
uniform float glowFalloff;
uniform float lightRadius;
uniform float lightIntensity;
uniform float rimAlpha;
uniform float rimWidth;
uniform float rimDirectionBoost;
uniform float chipFeather;
uniform float2 touch;
uniform float2 warpCenter;
uniform float warpAmount;
uniform float warpSigma;
uniform float2 shadowOffset;
uniform float shadowSoft;
uniform float shadowAlpha;
uniform float ditherAmount;

float sdRBox(float2 p, float2 c, float2 h, float r) {
    float2 q = abs(p - c) - h + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float smin(float a, float b, float k) {
    if (k < 0.01) return min(a, b);
    float hh = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
    return mix(b, a, hh) - k * hh * (1.0 - hh);
}

float2 warpAt(float2 p) {
    float2 d = warpCenter - p;
    float len = max(length(d), 1.0);
    float g = exp(-(len * len) / (2.0 * warpSigma * warpSigma));
    return (d / len) * warpAmount * g;
}

float unionDistance(float2 p) {
${unionBody()}}

float hash21(float2 p) {
    return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453);
}

half4 main(float2 p) {
    float2 pw = p - warpAt(p);
    float d = unionDistance(pw);

    if (mode == 0) {
        float a = 1.0 - smoothstep(-0.5, 0.5, d);
        return half4(0.0, 0.0, 0.0, half(a));
    }
    if (mode == 2) {
        float ds = unionDistance(p - shadowOffset);
        float a = (1.0 - smoothstep(-shadowSoft, shadowSoft, ds)) * shadowAlpha;
        return half4(0.0, 0.0, 0.0, half(a));
    }

    float inside = 1.0 - smoothstep(-0.5, 0.5, d);
${tintBody()}
    float a = col.a * inside;
    float3 rgb = col.rgb;

    float depth = max(-d, 0.0);
    float glow = pow(clamp(1.0 - smoothstep(0.0, glowWidth, depth), 0.0, 1.0), glowFalloff)
        * glowAlpha * inside;
    float ga = clamp(glow, 0.0, 1.0) * glowColor.a;
    rgb = rgb * (1.0 - ga) + glowColor.rgb * ga;
    a = a + ga * (1.0 - a);

    float nearTouch = 1.0 - smoothstep(0.0, lightRadius, distance(p, touch));
    float la = clamp(lightIntensity * nearTouch, 0.0, 1.0) * lightColor.a * inside;
    rgb = rgb * (1.0 - la) + lightColor.rgb * la;
    a = a + la * (1.0 - a);

    float rim = (1.0 - smoothstep(0.0, rimWidth, abs(d))) * rimAlpha;
    rim *= 1.0 + rimDirectionBoost * nearTouch;
    float ra = clamp(rim, 0.0, 1.0) * rimColor.a;
    rgb = rgb * (1.0 - ra) + rimColor.rgb * ra;
    a = a + ra * (1.0 - a);

    rgb += (hash21(p) - 0.5) * ditherAmount;
    rgb = clamp(rgb, 0.0, 1.0);
    return half4(half3(rgb * a), half(a));
}
""".trimIndent()
}

/** 一次绘制绑定一个 shader 实例；uniform 每帧重设。 */
internal class AliveShaderBinding {

    private val shader: RuntimeShader? =
        if (isRuntimeShaderSupported()) runCatching { RuntimeShader(AliveShader.SOURCE) }.getOrNull() else null

    val supported: Boolean get() = shader != null

    private val brush: ShaderBrush? = shader?.let { ShaderBrush(it.asComposeShader()) }

    fun begin(mode: Int) {
        val s = shader ?: return
        s.setIntUniform("nodeCount", 0)
        s.setIntUniform("mode", mode)
    }

    /** Switches the shader pass without re-uploading the node/optics uniforms bound for this frame. */
    fun selectMode(mode: Int, nodeCount: Int) {
        val s = shader ?: return
        s.setIntUniform("mode", mode)
        s.setIntUniform("nodeCount", nodeCount.coerceIn(0, AliveShader.MAX_NODES))
    }
    fun setNodeCount(count: Int) {
        shader?.setIntUniform("nodeCount", count.coerceIn(0, AliveShader.MAX_NODES))
    }

    fun setNode(index: Int, center: Offset, halfSize: Offset, radius: Float, neck: Float, tint: Color) {
        val s = shader ?: return
        if (index !in 0 until AliveShader.MAX_NODES) return
        s.setFloatUniform("c$index", center.x, center.y)
        s.setFloatUniform("h$index", halfSize.x, halfSize.y)
        s.setFloatUniform("r$index", radius)
        s.setFloatUniform("k$index", neck)
        s.setColorUniform("tint$index", tint)
    }

    fun setOptics(
        glowColor: Color,
        glowAlpha: Float,
        glowWidth: Float,
        glowFalloff: Float,
        lightColor: Color,
        lightRadius: Float,
        lightIntensity: Float,
        rimColor: Color,
        rimAlpha: Float,
        rimWidth: Float,
        rimDirectionBoost: Float,
        chipFeather: Float,
        touch: Offset,
    ) {
        val s = shader ?: return
        s.setColorUniform("glowColor", glowColor)
        s.setFloatUniform("glowAlpha", glowAlpha)
        s.setFloatUniform("glowWidth", glowWidth)
        s.setFloatUniform("glowFalloff", glowFalloff)
        s.setColorUniform("lightColor", lightColor)
        s.setFloatUniform("lightRadius", lightRadius)
        s.setFloatUniform("lightIntensity", lightIntensity)
        s.setColorUniform("rimColor", rimColor)
        s.setFloatUniform("rimAlpha", rimAlpha)
        s.setFloatUniform("rimWidth", rimWidth)
        s.setFloatUniform("rimDirectionBoost", rimDirectionBoost)
        s.setFloatUniform("chipFeather", chipFeather)
        s.setFloatUniform("touch", touch.x, touch.y)
    }

    fun setWarp(center: Offset, amount: Float, sigma: Float) {
        val s = shader ?: return
        s.setFloatUniform("warpCenter", center.x, center.y)
        s.setFloatUniform("warpAmount", amount)
        s.setFloatUniform("warpSigma", sigma)
    }

    fun setShadow(offset: Offset, soft: Float, alpha: Float) {
        val s = shader ?: return
        s.setFloatUniform("shadowOffset", offset.x, offset.y)
        s.setFloatUniform("shadowSoft", soft)
        s.setFloatUniform("shadowAlpha", alpha)
    }

    fun setDither(amount: Float) {
        shader?.setFloatUniform("ditherAmount", amount)
    }

    fun setMode(mode: Int) {
        shader?.setIntUniform("mode", mode)
    }

    /** 调用方在 DrawScope 里用这个 brush 画满区域。 */
    fun brushOrNull(): ShaderBrush? = brush
}
