// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.shadow.Shadow
import top.yukonga.miuix.kmp.material.GlassShadow

/** Applies the shared material shadow multiplier to MIUIX glass shadows. */
internal fun GlassShadow.withMaterialShadow(scale: Float): GlassShadow {
    val clamped = scale.coerceIn(0f, 2f)
    if (clamped >= .999f && clamped <= 1.001f) return this
    val tint: Color = color
    return copy(
        color = tint.copy(alpha = (tint.alpha * clamped).coerceIn(0f, 1f)),
        radius = radius * (.68f + .32f * clamped),
    )
}

/** Applies the shared material shadow multiplier to Kyant backdrop shadows. */
internal fun Shadow.withMaterialShadow(scale: Float): Shadow {
    val clamped = scale.coerceIn(0f, 2f)
    if (clamped >= .999f && clamped <= 1.001f) return this
    return copy(
        alpha = (alpha * clamped).coerceIn(0f, 1f),
        radius = radius * (.68f + .32f * clamped),
    )
}


/**
 * Draws a real rounded drop shadow instead of letting the glass layer blur its
 * rectangular save-layer bounds. Shared by cards, search fields, buttons and the
 * settings toolbar so every floating surface uses the same falloff.
 */
internal fun Modifier.materialSurfaceShadow(
    shape: Shape,
    shadow: Shadow?,
    scale: Float = 1f,
): Modifier {
    if (shadow == null) return this
    val factor = scale.coerceIn(0f, 2f)
    if (factor <= 0.001f) return this
    val tint = shadow.color.copy(alpha = (shadow.alpha * factor).coerceIn(0f, 1f))
    val elevation = (shadow.radius * (0.68f + 0.32f * factor)).coerceAtLeast(0.dp)
    return this.shadow(
        elevation = elevation,
        shape = shape,
        clip = false,
        ambientColor = tint,
        spotColor = tint,
    )
}
