package btm.m.auraplayer.ui.player

import android.app.Activity
import android.content.Context
import btm.m.auraplayer.data.WindowRefreshRateCoordinator
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

internal const val PLAYER_LOW_REFRESH_RATE_HZ = 60f
internal const val PLAYER_IMMERSIVE_REFRESH_RATE_HZ = 30f
internal const val PLAYER_SIMULATED_AOD_REFRESH_RATE_HZ = 10f
internal const val PLAYER_AOD_REFRESH_RATE_HZ = 30f

/** 按当前场景统一决定窗口刷新率目标；null 表示交给系统最高可用刷新率。 */
internal enum class PlayerRefreshScene {
    SIMULATED_AOD,
    IMMERSIVE_LOW_POWER,
    IMMERSIVE,
    LYRICS_IDLE,
    LANDSCAPE_IDLE,
    ACTIVE,
}

internal fun playerRefreshTargetForScene(
    scene: PlayerRefreshScene,
    immersiveRefreshRateHz: Float,
): Float? = when (scene) {
    PlayerRefreshScene.SIMULATED_AOD -> PLAYER_SIMULATED_AOD_REFRESH_RATE_HZ
    PlayerRefreshScene.IMMERSIVE_LOW_POWER -> PLAYER_IMMERSIVE_REFRESH_RATE_HZ
    PlayerRefreshScene.IMMERSIVE -> immersiveRefreshRateHz
    PlayerRefreshScene.LYRICS_IDLE,
    PlayerRefreshScene.LANDSCAPE_IDLE,
    -> PLAYER_LOW_REFRESH_RATE_HZ
    PlayerRefreshScene.ACTIVE -> null
}

/**
 * 参考 md3Music 的窗口刷新率策略：
 * - API 30+ 只设置 preferredRefreshRate，且必须先清掉 preferredDisplayModeId；
 *   Android 官方规定同时设置 preferredDisplayModeId 时 preferredRefreshRate 会被忽略。
 * - API 23~29 只能通过 preferredDisplayModeId 指定同分辨率下最接近的显示模式。
 * - 回到前台/重新获得焦点时重新应用，避免被系统或 ROM 降回 60Hz。
 */
internal object PlayerRefreshRateController {
    private val defaultToken = Any()

    /** Backwards-compatible single-token setter (used by small previews/tests). */
    fun setTarget(activity: Activity?, targetFps: Float?) {
        setTarget(activity, defaultToken, targetFps)
    }

    /** Token-scoped target so overlapping screens cannot clear each other's requirement. */
    fun setTarget(activity: Activity?, token: Any, targetFps: Float?) {
        WindowRefreshRateCoordinator.setBaseTarget(activity, token, targetFps)
    }

    fun clearTarget(activity: Activity?, token: Any) {
        WindowRefreshRateCoordinator.removeBaseTarget(activity, token)
    }

    fun reapply(activity: Activity?) {
        WindowRefreshRateCoordinator.reapply(activity)
    }
}

@Composable
internal fun PlayerRefreshRateEffect(targetFps: Float?) {
    val activity = LocalView.current.context.findPlayerActivity()
    val token = remember(activity) { Any() }
    DisposableEffect(activity, token) {
        onDispose { PlayerRefreshRateController.clearTarget(activity, token) }
    }
    LaunchedEffect(activity, token, targetFps) {
        PlayerRefreshRateController.setTarget(activity, token, targetFps)
    }
}

private tailrec fun Context.findPlayerActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findPlayerActivity()
    else -> null
}