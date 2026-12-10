package com.dropline.autodj.ui.components

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Size
import com.dropline.autodj.ui.theme.DL
import kotlin.math.max
import kotlin.math.min

/** YouTube thumbnail, centre-cropped (hqdefault is 4:3 with letterbox bars, so crop to a square). */
@Composable
fun Artwork(
    url: String?,
    seed: String,
    modifier: Modifier = Modifier,
    corner: Dp = 12.dp,
    iconSize: Dp = 22.dp,
) {
    val shape = RoundedCornerShape(corner)
    Box(modifier.clip(shape)) {
        ArtPlaceholder(seed, Modifier.fillMaxSize(), iconSize)
        if (url != null && !LocalInspectionMode.current) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(url).crossfade(250).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Deterministic hue for a title, used when there is no artwork (local files, tests, loading). */
fun seedHue(seed: String): Float {
    val h = seed.fold(7) { acc, c -> acc * 31 + c.code }
    // keep to the brand's warm/cool neon range: magenta -> violet -> blue -> cyan
    val palette = floatArrayOf(330f, 300f, 275f, 250f, 220f, 190f, 345f, 160f)
    return palette[((h % palette.size) + palette.size) % palette.size]
}

@Composable
fun ArtPlaceholder(seed: String, modifier: Modifier = Modifier, iconSize: Dp = 22.dp) {
    val hue = seedHue(seed)
    val c1 = Color.hsl(hue, 0.9f, 0.56f)
    val c2 = Color.hsl((hue + 330f) % 360f, 0.8f, 0.34f)
    val c3 = Color.hsl((hue + 300f) % 360f, 0.7f, 0.13f)
    Box(modifier.background(Brush.linearGradient(listOf(c1, c2, c3), start = Offset.Zero, end = Offset.Infinite)), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            // "vinyl" grooves + glow, so the placeholder reads as cover art rather than an empty box
            val r = min(size.width, size.height)
            val ctr = Offset(size.width * 0.78f, size.height * 0.82f)
            drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.22f), Color.Transparent), ctr, r * 0.9f), r * 0.9f, ctr)
            var rr = r * 0.18f
            while (rr < r * 1.1f) {
                drawCircle(Color.White.copy(alpha = 0.06f), rr, ctr, style = Stroke(max(1f, r / 160f)))
                rr += r * 0.07f
            }
        }
        Icon(Icons.Rounded.GraphicEq, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(iconSize))
    }
}

/**
 * The dominant vivid colour of the artwork (for the ambient backdrop). Falls back to a seed colour
 * while loading, for local files and in previews.
 */
@Composable
fun rememberArtworkColor(url: String?, seed: String): State<Color> {
    val fallback = Color.hsl(seedHue(seed), 0.85f, 0.5f)
    val state = remember(url, seed) { mutableStateOf(fallback) }
    val ctx = LocalContext.current
    if (url != null && !LocalInspectionMode.current) {
        LaunchedEffect(url) {
            val req = ImageRequest.Builder(ctx).data(url).allowHardware(false).size(Size(48, 36)).build()
            val res = ctx.imageLoader.execute(req)
            val bmp = ((res as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap ?: return@LaunchedEffect
            vividColor(bmp)?.let { state.value = it }
        }
    }
    return state
}

/** Saturation-weighted average colour, brightened to stay visible on the near-black theme. */
private fun vividColor(bmp: Bitmap): Color? {
    var r = 0.0; var g = 0.0; var b = 0.0; var wsum = 0.0
    val hsv = FloatArray(3)
    val y0 = bmp.height / 8; val y1 = bmp.height - y0   // skip hqdefault letterbox bars
    for (y in y0 until y1) for (x in 0 until bmp.width) {
        val p = bmp.getPixel(x, y)
        android.graphics.Color.colorToHSV(p, hsv)
        val w = (hsv[1] * hsv[1] * hsv[2]).toDouble() + 0.002
        r += ((p shr 16) and 0xFF) * w; g += ((p shr 8) and 0xFF) * w; b += (p and 0xFF) * w; wsum += w
    }
    if (wsum <= 0) return null
    android.graphics.Color.RGBToHSV((r / wsum).toInt(), (g / wsum).toInt(), (b / wsum).toInt(), hsv)
    hsv[1] = max(0.55f, hsv[1]); hsv[2] = max(0.75f, hsv[2])
    return Color(android.graphics.Color.HSVToColor(hsv))
}

/** Brand accent for "no artwork" UIs. */
val NoArtColor = DL.Violet
