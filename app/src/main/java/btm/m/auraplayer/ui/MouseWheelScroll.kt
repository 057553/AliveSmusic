// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel

/**
 * 带鼠标滚轮支持的垂直 LazyColumn。
 * 平板/手机连接鼠标后，滚轮事件在 Initial pass 中直接换算为列表滚动，避免被外层手势或自定义下拉刷新吞掉，
 * 同时兼容触屏拖动、惯性滚动和现有 overscroll 效果。
 */
@Composable
fun WheelLazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    reverseLayout: Boolean = false,
    verticalArrangement: Arrangement.Vertical =
        if (!reverseLayout) Arrangement.Top else Arrangement.Bottom,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    flingBehavior: FlingBehavior = ScrollableDefaults.flingBehavior(),
    userScrollEnabled: Boolean = true,
    overscrollEffect: OverscrollEffect? = rememberOverscrollEffect(),
    content: LazyListScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val stepPx = with(density) { 64.dp.toPx() }
    val stateRef = rememberUpdatedState(state)
    val scrollEnabledRef = rememberUpdatedState(userScrollEnabled)
    val wheelEvents = remember { Channel<Float>(Channel.UNLIMITED) }
    LaunchedEffect(wheelEvents) {
        for (first in wheelEvents) {
            // Coalesce a burst of wheel events into one scroll step instead of launching a
            // coroutine per event (trackpads can emit dozens per frame).
            var total = first
            while (true) {
                total += wheelEvents.tryReceive().getOrNull() ?: break
            }
            stateRef.value.scrollBy(total)
        }
    }
    val wheelModifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll || !scrollEnabledRef.value) continue
                if (event.changes.any { it.isConsumed }) continue
                val change = event.changes.firstOrNull { it.scrollDelta != Offset.Zero } ?: continue
                val delta = change.scrollDelta.y * stepPx
                if (delta == 0f) continue
                val current = stateRef.value
                val canScroll = if (delta > 0f) current.canScrollForward else current.canScrollBackward
                if (!canScroll) continue
                event.changes.forEach { it.consume() }
                wheelEvents.trySend(delta)
            }
        }
    }
    LazyColumn(
        modifier = modifier.then(wheelModifier),
        state = state,
        contentPadding = contentPadding,
        reverseLayout = reverseLayout,
        verticalArrangement = verticalArrangement,
        horizontalAlignment = horizontalAlignment,
        flingBehavior = flingBehavior,
        userScrollEnabled = userScrollEnabled,
        overscrollEffect = overscrollEffect,
        content = content,
    )
}
