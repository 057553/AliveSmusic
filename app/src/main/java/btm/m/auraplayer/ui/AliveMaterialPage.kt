// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.ui.navigation.alive.AliveFusionScope
import btm.m.auraplayer.ui.navigation.alive.AliveMaterialSettings
import btm.m.auraplayer.ui.navigation.alive.AliveRole
import btm.m.auraplayer.ui.navigation.alive.AliveSurface
import btm.m.auraplayer.ui.navigation.alive.aliveContainerTint
import btm.m.auraplayer.ui.navigation.alive.rememberAliveInteractionState
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/** 材质 → Alive 材质：参数、融合演示与呼吸开关。 */
@Composable
internal fun AliveMaterialPage(model: AuraViewModel, padding: PaddingValues) {
    val store = (LocalContext.current.applicationContext as AuraApplication).aliveMaterial
    val settings by store.state.collectAsState()
    var confirmReset by remember { mutableStateOf(false) }
    DisposableEffect(store) { onDispose { store.save() } }

    WheelLazyColumn(pageContentModifier(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "alive-preview") {
            AliveFusionPreview(settings)
        }
        item(key = "alive-global") {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
                SwitchPreference(
                    title = tr("alive_breathing", "静息呼吸"),
                    summary = tr("alive_breathing_summary", "静息时内晕以 4 秒为周期轻微起伏"),
                    checked = settings.breathing,
                    onCheckedChange = { checked ->
                        store.update { it.copy(breathing = checked) }
                        store.save()
                    },
                )
            }
        }
        item(key = "alive-parameters") {
            Group(tr("alive_material_parameters", "Alive 参数")) {
                AlivePercent(tr("alive_blur", "模糊度"), settings.blur, 200, { value ->
                    store.update { it.copy(blur = value) }
                }, store::save)
                AlivePercent(tr("alive_tint", "着色强度"), settings.tint, 200, { value ->
                    store.update { it.copy(tint = value) }
                }, store::save)
                AlivePercent(tr("alive_glow", "内晕光"), settings.glow, 300, { value ->
                    store.update { it.copy(glow = value) }
                }, store::save)
                AlivePercent(tr("alive_light", "跟手光"), settings.light, 200, { value ->
                    store.update { it.copy(light = value) }
                }, store::save)
                AlivePercent(tr("alive_rim", "边缘高光"), settings.rim, 200, { value ->
                    store.update { it.copy(rim = value) }
                }, store::save)
                AlivePercent(tr("alive_fusion", "平滑融合"), settings.fusion, 200, { value ->
                    store.update { it.copy(fusion = value) }
                }, store::save)
                AlivePercent(tr("alive_warp", "触摸形变"), settings.warp, 300, { value ->
                    store.update { it.copy(warp = value) }
                }, store::save)
                AlivePercent(tr("alive_chip", "选中胶囊"), settings.chip, 300, { value ->
                    store.update { it.copy(chip = value) }
                }, store::save)
                AlivePercent(tr("alive_shadow", "阴影"), settings.shadow, 200, { value ->
                    store.update { it.copy(shadow = value) }
                }, store::save)
                Preference(tr("nav_material_reset", "恢复默认参数")) { confirmReset = true }
            }
        }
    }

    WindowDialog(
        confirmReset,
        title = tr("nav_material_reset", "恢复默认参数"),
        summary = tr("alive_reset_confirm", "确定恢复 Alive 材质的默认参数吗？"),
        titleTextAlign = TextAlign.Start,
        summaryTextAlign = TextAlign.Start,
        onDismissRequest = { confirmReset = false },
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GlassDialogButton({ confirmReset = false }, Modifier.weight(1f)) { Text(tr("cancel", "取消")) }
            GlassDialogButton({
                store.reset()
                confirmReset = false
            }, Modifier.weight(1f)) { Text(tr("nav_material_reset", "恢复默认参数")) }
        }
    }
}

@Composable
private fun AlivePercent(title: String, value: Int, max: Int, change: (Int) -> Unit, save: () -> Unit) {
    EditableSliderPreference(
        title = title,
        value = value.toFloat(),
        valueText = tr("nav_material_percent", "%d%%").format(value),
        valueRange = 0f..max.toFloat(),
        steps = max - 1,
        defaultValue = 100f,
        onValueChange = { change(it.roundToInt()) },
        onValueChangeFinished = save,
    )
}

/** 融合演示：三个表面，间距越小越接近液体连接，拉开自动断开。 */
@Composable
private fun AliveFusionPreview(settings: AliveMaterialSettings) {
    val backdrop = rememberLayerBackdrop()
    val surface = MiuixTheme.colorScheme.surfaceContainer
    val dark = MiuixTheme.colorScheme.surface.luminance() < .5f
    val accent = MiuixTheme.colorScheme.primary
    val material = settings.material()
    val policy = settings.policy()
    val state = rememberAliveInteractionState()
    var spread by remember { mutableFloatStateOf(0f) }
    val tint = aliveContainerTint(dark, accent, material.tintScale)
    val contentColor = MiuixTheme.colorScheme.onBackground

    SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
        Column {
            Box(Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(22.5.dp))) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .layerBackdrop(backdrop)
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    accent.copy(alpha = .62f),
                                    surface,
                                    accent.copy(alpha = .34f),
                                ),
                            ),
                        ),
                )
                AliveFusionScope(
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxSize(),
                    material = material,
                    policy = policy,
                    state = state,
                    dark = dark,
                    accent = accent,
                ) {
                    val gap = (2 + spread * 30).dp
                    Row(
                        Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AliveSurface(
                            id = "demo.left",
                            cornerRadius = 22.dp,
                            tint = tint,
                            role = AliveRole.Action,
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("A", color = contentColor, fontSize = 15.sp)
                            }
                        }
                        AliveSurface(
                            id = "demo.center",
                            cornerRadius = 24.dp,
                            tint = tint,
                            role = AliveRole.Container,
                            modifier = Modifier.size(width = 112.dp, height = 48.dp),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("Alive", color = contentColor, fontSize = 14.sp)
                            }
                        }
                        AliveSurface(
                            id = "demo.right",
                            cornerRadius = 22.dp,
                            tint = tint,
                            role = AliveRole.Action,
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("B", color = contentColor, fontSize = 15.sp)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            EditableSliderPreference(
                title = tr("alive_demo_gap", "演示间距"),
                value = spread,
                valueText = null,
                valueRange = 0f..100f,
                steps = 99,
                defaultValue = 0f,
                editable = false,
                onValueChange = { spread = it / 100f },
                onValueChangeFinished = {},
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(tr("alive_demo_fused", "融合"), color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 12.sp)
                Text(tr("alive_demo_separated", "分开"), color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 12.sp)
            }
        }
    }
}
