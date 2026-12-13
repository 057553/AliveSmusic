// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle
import btm.m.auraplayer.ui.navigation.InteractiveHighlight
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Lives in AppPage's floating slot, outside the content layer it samples. */
@Composable
internal fun NavigationAppSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = tr("appNavigationSearchHint", "搜索应用名或包名"),
    floating: Boolean = true,
    drawSurface: Boolean = true,
    surfaceBackdrop: Backdrop? = null,
    requestFocus: Boolean = false,
    enabled: Boolean = true,
    onSubmit: () -> Unit = {},
) {
    val backdrop = surfaceBackdrop ?: LocalToolbarBackdrop.current
    val uiStyle = LocalAppUiStyle.current
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    // Search keeps one material family even when the rest of the app uses Material/One UI.
    val solidSurface = !advancedMaterial || !isRuntimeShaderSupported()
    val colorStyle = LocalAppInterfaceStyle.current == AppInterfaceStyle.COLOR
    val shape = remember { Capsule(RoundedCornerStyle.Continuous) }
    val surface = MiuixTheme.colorScheme.surfaceContainer
    val light = surface.luminance() > .5f
    val glassAvailable = !solidSurface && backdrop != null
    val tint = if (uiStyle == AppUiStyle.ONE) {
        Color(rememberActiveOneUiPalette().cardAlt)
    } else if (uiStyle == AppUiStyle.MATERIAL) {
        MiuixTheme.colorScheme.surfaceContainerHigh
    } else if (!advancedMaterial) {
        if (light) Color(0xFFF5F5F5) else Color(0xFF242424)
    } else (if (light) Color(0xFFF8F8F8) else surface)
        .copy(alpha = if (glassAvailable && colorStyle) .62f else if (glassAvailable) .30f else .90f)
    // Search is a single material family: always use the soft navigation glass when the
    // backdrop shader is available, instead of mixing Liquid/Alive/Hyper surfaces per widget.
    val softMaterial = btm.m.auraplayer.ui.LocalSoftGlassNavigationMaterial.current
    val glass = if (!drawSurface) Modifier else if (glassAvailable) {
        Modifier.materialSurfaceShadow(
            shape,
            SearchMaterialTokens.shadow(SearchMaterialTokens.Field, !light),
            softMaterial.shadowScale(),
        ).softGlassSurface(
            backdrop, shape,
            fill = surface,
            shadow = null,
        )
    } else Modifier.materialSurfaceShadow(
        shape,
        SearchMaterialTokens.shadow(SearchMaterialTokens.Field, !light),
        softMaterial.shadowScale(),
    ).clip(shape).background(tint)
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val navigationInsets = WindowInsets.navigationBars
    val animationScope = rememberCoroutineScope()
    val highlight = remember(animationScope) {
        InteractiveHighlight(animationScope) { size, offset ->
            androidx.compose.ui.geometry.Offset(offset.x.coerceIn(0f, size.width), offset.y.coerceIn(0f, size.height))
        }
    }
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
    Box(
        modifier.then(if (floating) Modifier
            // Move only the capsule; keeping its measured slot stable avoids an IME-sized
            // toolbar container and makes empty/nonempty input use the same placement.
            .offset {
                IntOffset(0, -(imeInsets.getBottom(density) - navigationInsets.getBottom(density)).coerceAtLeast(0))
            }
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .widthIn(max = 560.dp)
            .fillMaxWidth() else Modifier),
    ) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).then(glass).clip(shape)
                .then(highlight.gestureModifier).then(highlight.modifier)
                .clickable(enabled = enabled, interactionSource = null, indication = null) {
                    focusRequester.requestFocus()
                    keyboard?.show()
                }
                .padding(start = 18.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                MiuixIcons.Symbol.Search.toImageVector(), contentDescription = null, modifier = Modifier.size(22.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.width(12.dp))
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .focusRequester(focusRequester).semantics { contentDescription = hint },
                singleLine = true,
                enabled = enabled,
                textStyle = MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    onSubmit()
                }),
                decorationBox = { input ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                hint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MiuixTheme.textStyles.body1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        input()
                    }
                },
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = { if (enabled) onQueryChange("") }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        MiuixIcons.Symbol.Close1.toImageVector(), tr("category_search_clear", "清除"), Modifier.size(20.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            } else Spacer(Modifier.width(12.dp))
        }
    }
}
