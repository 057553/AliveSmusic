package btm.m.auraplayer.auramix

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AuraMixConfig(
    val enabled: Boolean = false,
    val mode: AuraMixMode = AuraMixMode.SMART,
    val durationMs: Long = 600L,
    /** v91: total duration of the true overlap mix (before the end of the current track), user selectable. */
    val overlapDurationMs: Long = 5_000L,
    val autoCalculate: Boolean = true,
    val loudnessMatch: Boolean = false,
    val targetLufs: Double = AuraMixGainController.TARGET_LUFS,
    /** True overlap mixing (next track's head mixed under the fading tail); false = sequential fade like v77. */
    val overlapMix: Boolean = true,
    /** v95: smart overlap duration follows the song's detected outro/ending instead of the fixed preset. */
    val adaptiveDuration: Boolean = true,
    /** v97: adaptive-duration gear — compact / balanced / long arranged bridge. */
    val adaptiveTier: AuraMixAdaptiveTier = AuraMixAdaptiveTier.LONG,
)

data class AuraMixVisualTransition(
    val fromArtwork: String,
    val fromTitle: String,
    val fromArtist: String,
    val toArtwork: String,
    val toTitle: String,
    val toArtist: String,
    val progress: Float,
)

class AuraMixSettings(context: Context) {
    private val prefs = context.getSharedPreferences("aura.mix.v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val state = mutable.asStateFlow()
    val gain = AuraMixGainController()
    private val visualMutable = MutableStateFlow<AuraMixVisualTransition?>(null)
    val visual = visualMutable.asStateFlow()

    init {
        gain.setLoudness(mutable.value.loudnessMatch, mutable.value.targetLufs)
        AuraMixDiag.init(context)
        val c = mutable.value
        AuraMixDiag.log(
            "settings init enabled=${c.enabled} overlap=${c.overlapMix} auto=${c.autoCalculate} " +
                "dur=${c.durationMs} overlapDur=${c.overlapDurationMs} adaptive=${c.adaptiveDuration} " +
                "tier=${c.adaptiveTier} loud=${c.loudnessMatch} " +
                "target=${c.targetLufs} mode=${c.mode}",
        )
    }

    fun update(change: (AuraMixConfig) -> AuraMixConfig) {
        val before = mutable.value
        val changed = change(before)
        val next = changed.copy(
            mode = if (changed.autoCalculate) AuraMixMode.SMART else AuraMixMode.TRADITIONAL,
            durationMs = changed.durationMs.coerceIn(120, 12_000),
            overlapDurationMs = changed.overlapDurationMs.coerceIn(3_000, 12_000),
            targetLufs = changed.targetLufs.coerceIn(-30.0, -8.0),
        )
        if (next != before) {
            AuraMixDiag.log(
                "settings update enabled=${next.enabled} overlap=${next.overlapMix} auto=${next.autoCalculate} " +
                    "dur=${next.durationMs} overlapDur=${next.overlapDurationMs} adaptive=${next.adaptiveDuration} " +
                    "tier=${next.adaptiveTier} loud=${next.loudnessMatch} " +
                    "target=${next.targetLufs} mode=${next.mode}",
            )
        }
        mutable.value = next
        gain.setLoudness(next.loudnessMatch, next.targetLufs)
        prefs.edit().putBoolean("transition_enabled_v2", next.enabled).putString("mode", next.mode.name)
            .putLong("duration", next.durationMs).putLong("overlapDuration", next.overlapDurationMs)
            .putBoolean("auto", next.autoCalculate)
            .putBoolean("loudness", next.loudnessMatch).putFloat("targetLufs", next.targetLufs.toFloat())
            .putBoolean("overlapMix", next.overlapMix)
            .putBoolean("adaptiveDuration", next.adaptiveDuration)
            .putString("adaptiveTier", next.adaptiveTier.name)
            .apply()
    }

    fun publishVisual(value: AuraMixVisualTransition?) { visualMutable.value = value }

    private fun load(): AuraMixConfig {
        val auto = prefs.getBoolean("auto", true)
        return AuraMixConfig(
            // New key so the old AuraMix (previously tied to 播放/暂停淡入淡出) stays off after upgrade.
            enabled = prefs.getBoolean("transition_enabled_v2", false),
            mode = if (auto) AuraMixMode.SMART else AuraMixMode.TRADITIONAL,
            durationMs = prefs.getLong("duration", 600L).coerceIn(120, 12_000),
            overlapDurationMs = prefs.getLong("overlapDuration", 5_000L).coerceIn(3_000, 12_000),
            autoCalculate = auto,
            loudnessMatch = prefs.getBoolean("loudness", false),
            targetLufs = prefs.getFloat("targetLufs", AuraMixGainController.TARGET_LUFS.toFloat()).toDouble().coerceIn(-30.0, -8.0),
            overlapMix = prefs.getBoolean("overlapMix", true),
            adaptiveDuration = prefs.getBoolean("adaptiveDuration", true),
            adaptiveTier = runCatching {
                AuraMixAdaptiveTier.valueOf(prefs.getString("adaptiveTier", AuraMixAdaptiveTier.LONG.name) ?: AuraMixAdaptiveTier.LONG.name)
            }.getOrDefault(AuraMixAdaptiveTier.LONG),
        )
    }
}