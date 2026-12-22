// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import btm.m.auraplayer.data.PageBackgroundMode
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置页与底栏页面的背景层：
 * 默认系统分组灰 / 自定义颜色 / 当前播放封面取色 / 封面取色模糊 / 封面模糊。
 * 模糊使用磁盘缓存的预模糊纹理（不启用实时 RenderEffect），取色命中内存缓存，切换歌曲不会压主线程。
 */
@Composable
internal fun PageBackgroundLayer(
    mode: PageBackgroundMode,
    customColor: Int,
    coverArtwork: String,
    modifier: Modifier = Modifier,
    previewCustomColor: Int? = null,
) {
    val surface = MiuixTheme.colorScheme.surface
    val dark = surface.luminance() < 0.5f
    val defaultBackground = if (dark) Color(0xFF1C1C1E) else Color(0xFFF2F2F7)
    when {
        mode == PageBackgroundMode.DEFAULT -> Box(modifier.background(defaultBackground))
        mode == PageBackgroundMode.CUSTOM -> Box(modifier.background(Color(previewCustomColor ?: customColor)))
        coverArtwork.isBlank() -> Box(modifier.background(defaultBackground))
        else -> {
            val theme = rememberHomeBannerTheme(coverArtwork)
            val advancedMaterial = LocalAdvancedMaterialEnabled.current
            val colorFallback = Brush.verticalGradient(listOf(theme.auraStart, theme.surfaceColor, theme.auraEnd))
            when (mode) {
                PageBackgroundMode.COVER_COLOR -> Box(modifier.background(theme.surfaceColor))
                PageBackgroundMode.COVER_COLOR_BLUR -> {
                    val blurred = if (advancedMaterial) rememberBlurredPageBackground(coverArtwork, 40f) else null
                    if (blurred == null) {
                        Box(modifier.background(colorFallback))
                    } else {
                        Box(modifier.clipToBounds().background(theme.surfaceColor)) {
                            Image(
                                bitmap = blurred,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.matchParentSize().graphicsLayer {
                                    scaleX = 1.06f
                                    scaleY = 1.06f
                                },
                            )
                            val surfaceOverlay = theme.surfaceColor.copy(alpha = if (dark) 0.62f else 0.70f)
                            Box(
                                Modifier.matchParentSize().drawBehind {
                                    drawRect(
                                        Brush.verticalGradient(
                                            0f to theme.auraStart.copy(alpha = 0.24f),
                                            0.52f to surfaceOverlay,
                                            1f to theme.auraEnd.copy(alpha = 0.34f),
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
                PageBackgroundMode.COVER_BLUR -> {
                    val blurred = if (advancedMaterial) rememberBlurredPageBackground(coverArtwork, 44f) else null
                    if (blurred == null) {
                        Box(modifier.background(colorFallback))
                    } else {
                        Box(modifier.clipToBounds().background(theme.surfaceColor)) {
                            Image(
                                bitmap = blurred,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.matchParentSize().graphicsLayer {
                                    scaleX = 1.06f
                                    scaleY = 1.06f
                                },
                            )
                            Box(
                                Modifier.matchParentSize().background(surface.copy(alpha = if (dark) 0.50f else 0.55f)),
                            )
                        }
                    }
                }
                else -> Box(modifier.background(defaultBackground))
            }
        }
    }
}