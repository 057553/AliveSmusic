package btm.m.auraplayer.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

/**
 * 歌词沉浸低功耗 / 模拟 AOD 调低当前窗口亮度（不改系统亮度设置），退出/熄屏/折叠播放器时恢复原值。
 *
 * 以进入沉浸前的当前亮度为基准，只乘一个小于 1 的系数，并把结果钳制为不超过基准亮度，
 * 这样系统处于极低亮度时也不会因为亮度曲线或默认值反而变亮。亮度来自窗口自身的
 * screenBrightness 覆盖，因此无需 WRITE_SETTINGS 权限。
 */
internal object PlayerImmersiveDimController {
    /** 沉浸低功耗 / 模拟 AOD：按进入前的当前亮度调暗 50%。 */
    internal const val DIM_FACTOR = 0.5f

    private val savedBrightness = WeakHashMap<Activity, Float>()

    @Synchronized
    fun setDimFactor(activity: Activity?, factor: Float?) {
        if (activity == null) return
        try {
            val window = activity.window ?: return
            val lp = window.attributes
            if (factor != null) {
                if (!savedBrightness.containsKey(activity)) {
                    savedBrightness[activity] = lp.screenBrightness
                }
                val original = savedBrightness[activity] ?: lp.screenBrightness
                // 如果应用本来就有窗口亮度覆盖，以覆盖值为基准；否则读取系统当前亮度档位。
                // 读取失败时不强行覆盖，避免回退到固定值后把低亮度屏幕提亮。
                val current = if (original in 0f..1f) original else readSystemBrightness(activity)
                if (current == null) return
                val target = (current * factor.coerceIn(0f, 1f))
                    .coerceAtMost(current)
                    .coerceIn(0f, 1f)
                lp.screenBrightness = target
            } else {
                val original = savedBrightness.remove(activity) ?: return
                lp.screenBrightness = original
            }
            window.attributes = lp
        } catch (_: Throwable) {
            // 个别 ROM 限制窗口亮度覆盖时退化为仅做内容侧动效降级。
        }
    }

    /** Settings.System.SCREEN_BRIGHTNESS 为 0..255 的当前亮度档位。 */
    private fun readSystemBrightness(activity: Activity): Float? {
        return try {
            val value = Settings.System.getInt(
                activity.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
            )
            if (value in 0..255) value / 255f else null
        } catch (_: Throwable) {
            null
        }
    }
}

@Composable
internal fun PlayerImmersiveDimEffect(dimFactor: Float?) {
    val activity = LocalView.current.context.findHostActivity()
    DisposableEffect(activity) {
        onDispose { PlayerImmersiveDimController.setDimFactor(activity, null) }
    }
    LaunchedEffect(activity, dimFactor) {
        PlayerImmersiveDimController.setDimFactor(activity, dimFactor)
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}