package btm.m.auraplayer.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import btm.m.auraplayer.ui.player.findCachedArtworkMemoryEntry
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private const val COVER_RATIO_CACHE_LIMIT = 512
private const val MIN_COVER_ASPECT_RATIO = 0.35f
private const val MAX_COVER_ASPECT_RATIO = 2.85f
private val coverAspectRatioCache = LinkedHashMap<String, Float>(64, 0.75f, true)

internal fun normalizeCoverAspectRatio(width: Float, height: Float): Float? {
    if (width <= 0f || height <= 0f) return null
    val ratio = (width / height).coerceIn(MIN_COVER_ASPECT_RATIO, MAX_COVER_ASPECT_RATIO)
    return if (abs(ratio - 1f) < 0.02f) 1f else ratio
}

internal fun recordCoverAspectRatio(uri: String, width: Float, height: Float): Float? {
    if (uri.isBlank()) return null
    val normalized = normalizeCoverAspectRatio(width, height) ?: return null
    synchronized(coverAspectRatioCache) {
        coverAspectRatioCache[uri] = normalized
        while (coverAspectRatioCache.size > COVER_RATIO_CACHE_LIMIT) {
            val oldest = coverAspectRatioCache.entries.firstOrNull()?.key ?: break
            coverAspectRatioCache.remove(oldest)
        }
    }
    return normalized
}

private fun peekCoverAspectRatio(uri: String): Float? {
    if (uri.isBlank()) return null
    synchronized(coverAspectRatioCache) {
        return coverAspectRatioCache[uri]
    }
}

private val coverRatioLoads = ConcurrentHashMap<String, CompletableDeferred<Float?>>()

private suspend fun resolveCoverAspectRatio(context: Context, uri: String): Float? {
    if (uri.isBlank()) return null
    peekCoverAspectRatio(uri)?.let { return it }
    val pending = CompletableDeferred<Float?>()
    val existing = coverRatioLoads.putIfAbsent(uri, pending)
    if (existing != null) return existing.await()
    try {
        val cachedImage = findCachedArtworkMemoryEntry(SingletonImageLoader.get(context), uri)?.image
        if (cachedImage != null) {
            val ratio = recordCoverAspectRatio(uri, cachedImage.width.toFloat(), cachedImage.height.toFloat())
            pending.complete(ratio)
            return ratio
        }
        val localRatio = decodeLocalBoundsRatio(context, uri)
        if (localRatio != null) {
            val ratio = recordCoverAspectRatio(uri, localRatio, 1f)
            pending.complete(ratio)
            return ratio
        }
        val image = runCatching {
            val result = SingletonImageLoader.get(context).execute(
                ImageRequest.Builder(context)
                    .data(uri)
                    .size(256)
                    .allowHardware(false)
                    .build(),
            )
            (result as? SuccessResult)?.image
        }.getOrNull()
        val ratio = image?.let { recordCoverAspectRatio(uri, it.width.toFloat(), it.height.toFloat()) }
        pending.complete(ratio)
        return ratio
    } catch (t: Throwable) {
        pending.complete(null)
        throw t
    } finally {
        coverRatioLoads.remove(uri, pending)
    }
}

private fun decodeLocalBoundsRatio(context: Context, uri: String): Float? = runCatching {
    val parsed = Uri.parse(uri)
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    when {
        parsed.scheme == "content" -> {
            context.contentResolver.openInputStream(parsed)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }
        parsed.scheme == "file" -> {
            parsed.path?.let { BitmapFactory.decodeFile(it, opts) }
        }
        parsed.scheme == null && File(uri).exists() -> {
            BitmapFactory.decodeFile(uri, opts)
        }
        else -> return@runCatching null
    }
    normalizeCoverAspectRatio(opts.outWidth.toFloat(), opts.outHeight.toFloat())
}.getOrNull()

@Composable
internal fun rememberCoverAspectRatio(
    uri: String,
    enabled: Boolean = LocalAdaptIrregularCovers.current,
): Float {
    if (!enabled || uri.isBlank()) return 1f
    val context = LocalContext.current
    // Only hit the in-memory ratio map on the main thread. Missing ratios are resolved on IO
    // (memory cache scan + bounds decode + one shared Coil request per URI), and a cached
    // ratio never spins up a coroutine or scans Coil's memory cache again.
    val initialRatio = remember(uri, enabled) {
        if (enabled) peekCoverAspectRatio(uri) else null
    }
    var resolved by remember(uri, enabled) { mutableStateOf(initialRatio) }
    LaunchedEffect(uri, enabled, initialRatio, context) {
        if (!enabled || uri.isBlank() || initialRatio != null) return@LaunchedEffect
        val ratio = withContext(Dispatchers.IO) { resolveCoverAspectRatio(context, uri) }
        if (ratio != null) resolved = ratio
    }
    return resolved ?: 1f
}

internal fun Modifier.fitCoverAspectRatio(ratio: Float): Modifier = layout { measurable, constraints ->
    val safeRatio = ratio.coerceIn(MIN_COVER_ASPECT_RATIO, MAX_COVER_ASPECT_RATIO)
    val maxW = constraints.maxWidth
    val maxH = constraints.maxHeight
    val (targetW, targetH) = when {
        maxW == Constraints.Infinity && maxH == Constraints.Infinity -> {
            constraints.minWidth.coerceAtLeast(1) to constraints.minHeight.coerceAtLeast(1)
        }
        maxH == Constraints.Infinity -> {
            val w = maxW.coerceAtLeast(1)
            w to (w / safeRatio).roundToInt().coerceAtLeast(1)
        }
        maxW == Constraints.Infinity -> {
            val h = maxH.coerceAtLeast(1)
            (h * safeRatio).roundToInt().coerceAtLeast(1) to h
        }
        else -> {
            val wByH = (maxH * safeRatio).roundToInt()
            if (wByH <= maxW) {
                wByH.coerceAtLeast(1) to maxH.coerceAtLeast(1)
            } else {
                maxW.coerceAtLeast(1) to (maxW / safeRatio).roundToInt().coerceAtLeast(1)
            }
        }
    }
    val placeable = measurable.measure(Constraints.fixed(targetW, targetH))
    layout(targetW, targetH) {
        placeable.placeRelative(0, 0)
    }
}
