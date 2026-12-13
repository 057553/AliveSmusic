// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.shadow.Shadow

/**
 * Search is one material family: field, result card, filter bar and round action all
 * share the same edge treatment. Keeping the shadow recipe in one place prevents a
 * surface from silently falling back to the rectangular save-layer shadow.
 */
@Immutable
internal data class SearchSurfaceToken(
    val shadowRadius: Dp,
    val shadowAlpha: Float,
)

internal object SearchMaterialTokens {
    val Field = SearchSurfaceToken(shadowRadius = 14.dp, shadowAlpha = .24f)
    val Card = SearchSurfaceToken(shadowRadius = 14.dp, shadowAlpha = .26f)
    val Filter = SearchSurfaceToken(shadowRadius = 10.dp, shadowAlpha = .20f)
    val Button = SearchSurfaceToken(shadowRadius = 14.dp, shadowAlpha = .32f)
    val Toolbar = SearchSurfaceToken(shadowRadius = 10.dp, shadowAlpha = .26f)

    fun shadow(token: SearchSurfaceToken, dark: Boolean): Shadow = Shadow.Default.copy(
        radius = token.shadowRadius,
        alpha = token.shadowAlpha * if (dark) 1.8f else 1f,
    )
}
