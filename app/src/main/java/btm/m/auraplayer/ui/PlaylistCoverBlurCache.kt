// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.player.findCachedArtworkMemoryEntry
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Half-resolution blurred playlist-cover texture cache.
 *
 * The playlist hero and the pull-to-refresh stretch layer used to apply a full-size
 * `Modifier.blur(24.dp)` RenderEffect to the same artwork twice. That work landed when the
 * seamless expansion settled and both layers mounted, dropping a frame right at the end of
 * the transition. We now prepare one half-resolution blurred bitmap during the expansion
 * (off the main thread) and both layers only draw the cached texture.
 */
internal object PlaylistCoverBlurCache {
    // 按字节而不是条目数计预算：不同页面的预模糊纹理尺寸差异很大（220px 到 720px），
    // 固定 12 条既可能超内存也可能在小图上浪费预算。上限取堆的 1/32，限制在 8–24MB。
    private val maxBytes = (Runtime.getRuntime().maxMemory() / 32L)
        .coerceIn(8L * 1024 * 1024, 24L * 1024 * 1024)
        .toInt()
    private val cache = object : LruCache<String, ImageBitmap>(maxBytes) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            val bytes = value.width.toLong() * value.height.toLong() * 4L
            return bytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    fun peek(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }
}

private data class PlaylistBlurSpec(val width: Int, val height: Int, val radiusPx: Float)

@Composable
internal fun rememberBlurredPlaylistCover(coverUri: String, enabled: Boolean = true): ImageBitmap? {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, density) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        val targetWidth = (screenWidthPx / 2).coerceIn(240, 640)
        val targetHeight = (targetWidth * .56f).roundToInt().coerceAtLeast(1)
        // The texture is half (or lower) resolution, so scale the blur radius to match the
        // original 24dp full-size blur instead of over-blurring larger screens.
        val radiusPx = with(density) { 24.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetHeight, radiusPx.coerceAtLeast(1f))
    }
    return rememberBlurredTexture(
        context = context,
        uri = coverUri,
        keyPrefix = "playlist-cover",
        spec = spec,
        specKey = spec.cacheKey(),
        enabled = enabled,
    )
}

private fun PlaylistBlurSpec.cacheKey(): String = "${width}x${height}r${radiusPx.roundToInt()}"

/** 云首页 COLOR_BLUR 背景的缓存预模糊纹理，替代实时 `Modifier.blur(backgroundBlurDp)`。 */
@Composable
internal fun rememberBlurredPageBackground(
    bannerUri: String,
    blurDp: Float,
    enabled: Boolean = true,
): ImageBitmap? {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, configuration.screenHeightDp, density, blurDp) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        // 背景本身会被压暗并叠主色，低分辨率足够；按屏幕比例保留纵横比避免拉伸。
        val targetWidth = (screenWidthPx * 0.36f).roundToInt().coerceIn(220, 420)
        val aspect = (configuration.screenHeightDp.toFloat() / configuration.screenWidthDp.coerceAtLeast(1))
            .coerceIn(1.2f, 2.4f)
        val targetHeight = (targetWidth * aspect).roundToInt().coerceAtLeast(1)
        val radiusPx = with(density) { blurDp.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetHeight, radiusPx.coerceAtLeast(1f))
    }
    return rememberBlurredTexture(
        context = context,
        uri = bannerUri,
        keyPrefix = "page-background",
        spec = spec,
        specKey = spec.cacheKey(),
        enabled = enabled,
    )
}

/** 专辑详情页顶部的预模糊背景，替代 512px 原图 + 48dp 实时 RenderEffect。 */
@Composable
internal fun rememberBlurredAlbumBackdrop(coverUri: String, enabled: Boolean = true): ImageBitmap? {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, density) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        val targetWidth = (screenWidthPx * 0.42f).roundToInt().coerceIn(260, 480)
        val targetHeight = (targetWidth * 0.72f).roundToInt().coerceAtLeast(1)
        val radiusPx = with(density) { 48.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetHeight, radiusPx.coerceAtLeast(1f))
    }
    return rememberBlurredTexture(
        context = context,
        uri = coverUri,
        keyPrefix = "album-backdrop",
        spec = spec,
        specKey = spec.cacheKey(),
        enabled = enabled,
    )
}

/** 首页堆叠横幅背卡的小尺寸预模糊封面：背卡不再解码全尺寸封面，也不做实时模糊。 */
@Composable
internal fun rememberBlurredBannerBackCard(artworkUri: String, enabled: Boolean = true): ImageBitmap? {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, density) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        val targetWidth = (screenWidthPx * 0.62f).roundToInt().coerceIn(200, 300)
        val targetHeight = (targetWidth * 0.44f).roundToInt().coerceAtLeast(1)
        val radiusPx = with(density) { 7.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetHeight, radiusPx.coerceAtLeast(1f))
    }
    return rememberBlurredTexture(
        context = context,
        uri = artworkUri,
        keyPrefix = "banner-stack-back",
        spec = spec,
        specKey = spec.cacheKey(),
        enabled = enabled,
    )
}

/** 空间封面预览页的全屏背景：从已解码封面直接生成小尺寸预模糊图，替代 60dp 实时模糊。 */
@Composable
internal fun rememberBlurredSpatialBackdrop(
    sourceKey: String,
    source: ImageBitmap?,
    blurDp: Float = 60f,
    enabled: Boolean = true,
): ImageBitmap? {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, density, blurDp) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        val targetWidth = (screenWidthPx * 0.36f).roundToInt().coerceIn(220, 420)
        val radiusPx = with(density) { blurDp.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetWidth, radiusPx.coerceAtLeast(1f))
    }
    val key = remember(sourceKey, spec) { "spatial-backdrop|$sourceKey|${spec.cacheKey()}" }
    var bitmap by remember(key) { mutableStateOf(PlaylistCoverBlurCache.peek(key)) }
    LaunchedEffect(key, enabled, source) {
        if (!enabled || bitmap != null || source == null) return@LaunchedEffect
        val prepared = withContext(Dispatchers.IO) {
            runCatching {
                val androidSource = source.asAndroidBitmap().let { bitmap ->
                    if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
                } ?: return@runCatching null
                renderBlurredBitmap(androidSource, spec).asImageBitmap()
            }.getOrNull()
        }
        if (prepared != null) {
            PlaylistCoverBlurCache.put(key, prepared)
            bitmap = prepared
        }
    }
    return bitmap
}

/** 首页 AURORA 卡片背景的预模糊纹理：替代原先 28dp 实时 RenderEffect 模糊。 */
@Composable
internal fun rememberBlurredBannerCard(bannerUri: String, enabled: Boolean = true): ImageBitmap? {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val spec = remember(configuration.screenWidthDp, density) {
        val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
            .roundToInt().coerceAtLeast(1)
        val targetWidth = (screenWidthPx / 2).coerceIn(280, 720)
        val targetHeight = (targetWidth * .48f).roundToInt().coerceAtLeast(1)
        val radiusPx = with(density) { 28.dp.toPx() } * (targetWidth.toFloat() / screenWidthPx)
        PlaylistBlurSpec(targetWidth, targetHeight, radiusPx.coerceAtLeast(1f))
    }
    return rememberBlurredTexture(
        context = context,
        uri = bannerUri,
        keyPrefix = "banner-card",
        spec = spec,
        specKey = spec.cacheKey(),
        enabled = enabled,
    )
}

@Composable
private fun rememberBlurredTexture(
    context: Context,
    uri: String,
    keyPrefix: String,
    spec: PlaylistBlurSpec,
    specKey: String,
    enabled: Boolean,
): ImageBitmap? {
    val key = remember(uri, specKey) { "$keyPrefix|$uri|$specKey" }
    var bitmap by remember(key) { mutableStateOf(PlaylistCoverBlurCache.peek(key)) }
    LaunchedEffect(key, enabled) {
        if (!enabled || bitmap != null || uri.isBlank()) return@LaunchedEffect
        val prepared = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val disk = blurDiskFile(appContext, keyPrefix, uri, specKey)
            if (disk.exists()) {
                runCatching { BitmapFactory.decodeFile(disk.absolutePath)?.asImageBitmap() }.getOrNull()
            } else {
                runCatching { buildBlurredPlaylistCover(appContext, uri, spec) }.getOrNull()?.also { built ->
                    runCatching {
                        val tmp = File(disk.parentFile, "${disk.name}.tmp")
                        FileOutputStream(tmp).use { out ->
                            built.asAndroidBitmap().compress(Bitmap.CompressFormat.JPEG, 90, out)
                        }
                        if (disk.exists()) disk.delete()
                        if (!tmp.renameTo(disk)) tmp.delete()
                        trimBlurDiskCache(disk.parentFile)
                    }
                }
            }
        }
        if (prepared != null) {
            PlaylistCoverBlurCache.put(key, prepared)
            bitmap = prepared
        }
    }
    return bitmap
}

private suspend fun buildBlurredPlaylistCover(
    context: Context,
    coverUri: String,
    spec: PlaylistBlurSpec,
): ImageBitmap? {
    val loader = SingletonImageLoader.get(context)
    val placeholderKey = findCachedArtworkMemoryEntry(loader, coverUri)?.key
    val request = ImageRequest.Builder(context)
        .data(coverUri)
        .size(384)
        .precision(Precision.INEXACT)
        .allowHardware(false)
        .apply { if (placeholderKey != null) placeholderMemoryCacheKey(placeholderKey) }
        .build()
    val result = loader.execute(request) as? SuccessResult ?: return null
    val decoded = result.image.toBitmap()
    val source = if (decoded.config == Bitmap.Config.HARDWARE) {
        decoded.copy(Bitmap.Config.ARGB_8888, false) ?: return null
    } else decoded
    if (source.width <= 0 || source.height <= 0) return null
    return renderBlurredBitmap(source, spec).asImageBitmap()
}

private fun renderBlurredBitmap(source: Bitmap, spec: PlaylistBlurSpec): Bitmap {
    val width = spec.width
    val height = spec.height
    val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    // Match the old ContentScale.Crop + 1.16x scale so blur edges stay filled.
    val scale = max(width / source.width.toFloat(), height / source.height.toFloat()) * 1.16f
    val drawnWidth = source.width * scale
    val drawnHeight = source.height * scale
    val left = (width - drawnWidth) * .5f
    val top = (height - drawnHeight) * .5f
    canvas.drawBitmap(source, null, RectF(left, top, left + drawnWidth, top + drawnHeight), paint)

    val pixels = IntArray(width * height)
    output.getPixels(pixels, 0, width, 0, 0, width, height)
    boxBlurPixels(pixels, width, height, spec.radiusPx.roundToInt().coerceAtLeast(1))
    output.setPixels(pixels, 0, width, 0, 0, width, height)
    return output
}

/** Three separable box passes give a smooth Gaussian-like result with no GPU RenderEffect. */
private fun boxBlurPixels(pixels: IntArray, width: Int, height: Int, radius: Int) {
    val r = radius.coerceAtMost(max(1, minOf(width, height) / 2))
    val scratch = IntArray(pixels.size)
    repeat(3) {
        blurHorizontal(pixels, scratch, width, height, r)
        blurVertical(scratch, pixels, width, height, r)
    }
}

private fun blurHorizontal(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = radius * 2 + 1
    val half = window / 2
    for (y in 0 until height) {
        val row = y * width
        var a = 0; var r = 0; var g = 0; var b = 0
        for (i in -radius..radius) {
            val p = src[row + i.coerceIn(0, width - 1)]
            a += (p ushr 24) and 0xff
            r += (p shr 16) and 0xff
            g += (p shr 8) and 0xff
            b += p and 0xff
        }
        for (x in 0 until width) {
            dst[row + x] = (((a + half) / window) shl 24) or
                (((r + half) / window) shl 16) or
                (((g + half) / window) shl 8) or
                ((b + half) / window)
            val out = src[row + (x - radius).coerceIn(0, width - 1)]
            val inn = src[row + (x + radius + 1).coerceIn(0, width - 1)]
            a += ((inn ushr 24) and 0xff) - ((out ushr 24) and 0xff)
            r += ((inn shr 16) and 0xff) - ((out shr 16) and 0xff)
            g += ((inn shr 8) and 0xff) - ((out shr 8) and 0xff)
            b += (inn and 0xff) - (out and 0xff)
        }
    }
}

private fun blurVertical(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = radius * 2 + 1
    val half = window / 2
    for (x in 0 until width) {
        var a = 0; var r = 0; var g = 0; var b = 0
        for (i in -radius..radius) {
            val p = src[i.coerceIn(0, height - 1) * width + x]
            a += (p ushr 24) and 0xff
            r += (p shr 16) and 0xff
            g += (p shr 8) and 0xff
            b += p and 0xff
        }
        for (y in 0 until height) {
            dst[y * width + x] = (((a + half) / window) shl 24) or
                (((r + half) / window) shl 16) or
                (((g + half) / window) shl 8) or
                ((b + half) / window)
            val out = src[(y - radius).coerceIn(0, height - 1) * width + x]
            val inn = src[(y + radius + 1).coerceIn(0, height - 1) * width + x]
            a += ((inn ushr 24) and 0xff) - ((out ushr 24) and 0xff)
            r += ((inn shr 16) and 0xff) - ((out shr 16) and 0xff)
            g += ((inn shr 8) and 0xff) - ((out shr 8) and 0xff)
            b += (inn and 0xff) - (out and 0xff)
        }
    }
}

private fun blurDiskFile(context: Context, prefix: String, uri: String, specKey: String): File {
    val dir = File(context.cacheDir, "blurred_textures").apply { mkdirs() }
    val digest = java.security.MessageDigest.getInstance("SHA-1")
        .digest("$prefix|$uri|$specKey".toByteArray())
        .joinToString("") { "%02x".format(it) }
    return File(dir, "$digest.jpg")
}

private fun trimBlurDiskCache(dir: File?) {
    val files = dir?.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
    if (files.size <= 80) return
    files.sortedBy { it.lastModified() }.take(files.size - 80).forEach { runCatching { it.delete() } }
}
