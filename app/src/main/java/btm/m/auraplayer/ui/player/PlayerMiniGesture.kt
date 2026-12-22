// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.foundation.gestures.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.abs

internal enum class MiniPlayerDragAxis { TRACK, EXPAND }

/** Gesture-only values. Ownership transfers to the expansion animation before reset. */
@Stable
internal class MiniPlayerDragState {
    var axis by mutableStateOf<MiniPlayerDragAxis?>(null)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var horizontalOffset by mutableFloatStateOf(0f)
        private set
    private var origin = 0f
    private var distanceY = 0f

    fun begin(axis: MiniPlayerDragAxis, expansion: Float) {
        reset()
        this.axis = axis
        origin = expansion.coerceIn(0f, 1f)
        progress = origin
    }

    fun update(delta: Offset, range: Float, width: Float) {
        when (axis) {
            MiniPlayerDragAxis.EXPAND -> {
                distanceY += delta.y
                progress = (origin - distanceY / range.coerceAtLeast(1f)).coerceIn(0f, 1f)
            }
            MiniPlayerDragAxis.TRACK -> {
                val limit = width.coerceAtLeast(1f)
                horizontalOffset = (horizontalOffset + delta.x).coerceIn(-limit, limit)
            }
            null -> Unit
        }
    }

    fun reset() {
        axis = null
        progress = 0f
        horizontalOffset = 0f
        origin = 0f
        distanceY = 0f
    }
}

/** Lives on the morphing container, not on controls removed partway through expansion. */
@Composable
internal fun Modifier.playerMiniDragGesture(
    enabled: Boolean,
    allowTrackSwipe: Boolean,
    onStart: (MiniPlayerDragAxis) -> Unit,
    onDelta: (Offset) -> Unit,
    onEnd: (Boolean) -> Unit,
): Modifier {
    val canStart by rememberUpdatedState(enabled)
    val canSwipeTracks by rememberUpdatedState(allowTrackSwipe)
    val startCallback by rememberUpdatedState(onStart)
    val deltaCallback by rememberUpdatedState(onDelta)
    val endCallback by rememberUpdatedState(onEnd)
    // 用根坐标计算位移，避免容器在跟手展开时自身位置/尺寸变化导致局部坐标增量被抵消，出现拖到一半回弹。
    val coordinatesState = remember { mutableStateOf<LayoutCoordinates?>(null) }
    return this
        .onGloballyPositioned { coordinatesState.value = it }
        .pointerInput(Unit) {
            fun rootOf(pos: Offset): Offset {
                val coords = coordinatesState.value
                return if (coords != null && coords.isAttached) coords.localToRoot(pos) else pos
            }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!canStart) return@awaitEachGesture
                val downRoot = rootOf(down.position)
                var axis: MiniPlayerDragAxis? = null
                var startRoot = downRoot
                val start = awaitTouchSlopOrCancellation(down.id) { change, delta ->
                    axis = when {
                        abs(delta.x) > abs(delta.y) && canSwipeTracks -> MiniPlayerDragAxis.TRACK
                        abs(delta.y) >= abs(delta.x) && delta.y < 0f -> MiniPlayerDragAxis.EXPAND
                        else -> null
                    }
                    if (axis != null) {
                        startRoot = rootOf(change.position)
                        change.consume()
                    }
                } ?: return@awaitEachGesture
                var completed = false
                var lastRoot = startRoot
                try {
                    startCallback(axis ?: return@awaitEachGesture)
                    deltaCallback(startRoot - downRoot)
                    var released = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            released = true
                            change.consume()
                            break
                        }
                        val root = rootOf(change.position)
                        val deltaRoot = root - lastRoot
                        lastRoot = root
                        if (deltaRoot != Offset.Zero) deltaCallback(deltaRoot)
                        change.consume()
                    }
                    completed = true
                    endCallback(released)
                } finally {
                    if (!completed) endCallback(false)
                }
            }
        }
}
