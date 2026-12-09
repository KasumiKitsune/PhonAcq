@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.graphics

import android.graphics.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Converts the Desktop `android.graphics.Bitmap` bridge directly into a Compose `ImageBitmap`
 * via Skia `Image.makeRaster(...)`, avoiding intermediate `BufferedImage` allocations and extra pixel copies.
 */
fun Bitmap.asImageBitmap(): ImageBitmap {
    val safeW = width.coerceAtLeast(1)
    val safeH = height.coerceAtLeast(1)
    val pixelCount = safeW * safeH
    val bgraBytes = ByteArray(pixelCount * 4)
    val copyLen = minOf(pixels.size, pixelCount)
    if (copyLen > 0) {
        // Android ARGB int (0xAARRGGBB) in little-endian memory order equals Skia BGRA_8888 [B, G, R, A].
        ByteBuffer.wrap(bgraBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asIntBuffer()
            .put(pixels, 0, copyLen)
    }
    val alphaType = if (hasAlpha()) ColorAlphaType.UNPREMUL else ColorAlphaType.OPAQUE
    val info = ImageInfo(
        width = safeW,
        height = safeH,
        colorType = ColorType.BGRA_8888,
        alphaType = alphaType,
        colorSpace = ColorSpace.sRGB
    )
    return Image.makeRaster(info, bgraBytes, safeW * 4).use { skiaImage ->
        skiaImage.toComposeImageBitmap()
    }
}
