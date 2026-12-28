// Apple's SF Symbols and other AppKit images in Compose.

package at.quickme.prism.mac.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo
import platform.AppKit.NSBitmapImageRep
import platform.AppKit.NSCompositingOperation
import platform.AppKit.NSDeviceRGBColorSpace
import platform.AppKit.NSFontWeightBold
import platform.AppKit.NSFontWeightMedium
import platform.AppKit.NSFontWeightRegular
import platform.AppKit.NSFontWeightSemibold
import platform.AppKit.NSGraphicsContext
import platform.AppKit.NSImage
import platform.AppKit.NSImageSymbolConfiguration
import platform.Foundation.NSMakeRect
import platform.posix.memcpy
import kotlin.math.ceil

private class Drawn(val image: ImageBitmap, val size: DpSize)

private data class SymbolKey(val name: String, val size: Float, val weight: Int, val scale: Float)

/** Symbols are few and small, and each is drawn once per size. */
private val drawn = HashMap<SymbolKey, Drawn?>()

private fun weightOf(weight: FontWeight): Double = when {
    weight.weight >= 700 -> NSFontWeightBold
    weight.weight >= 600 -> NSFontWeightSemibold
    weight.weight >= 500 -> NSFontWeightMedium
    else -> NSFontWeightRegular
}

private fun draw(image: NSImage, width: Double, height: Double, scale: Float): Drawn? {
    val wide = ceil(width * scale).toInt()
    val high = ceil(height * scale).toInt()
    if (wide <= 0 || high <= 0) return null
    val bitmap = NSBitmapImageRep(
        bitmapDataPlanes = null, pixelsWide = wide.toLong(), pixelsHigh = high.toLong(), bitsPerSample = 8,
        samplesPerPixel = 4, hasAlpha = true, isPlanar = false, colorSpaceName = NSDeviceRGBColorSpace,
        bytesPerRow = wide * 4L, bitsPerPixel = 32,
    )
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.setCurrentContext(NSGraphicsContext.graphicsContextWithBitmapImageRep(bitmap))
    image.drawInRect(
        NSMakeRect(0.0, 0.0, wide.toDouble(), high.toDouble()), NSMakeRect(0.0, 0.0, 0.0, 0.0),
        NSCompositingOperation.NSCompositingOperationSourceOver, 1.0,
    )
    NSGraphicsContext.restoreGraphicsState()
    val bytes = ByteArray(wide * high * 4)
    bytes.usePinned { memcpy(it.addressOf(0), bitmap.bitmapData, bytes.size.toULong()) }
    val info = ImageInfo(wide, high, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
    return Drawn(SkiaImage.makeRaster(info, bytes, wide * 4).toComposeImageBitmap(), DpSize(width.dp, height.dp))
}

private fun symbol(name: String, size: Dp, weight: FontWeight, scale: Float): Drawn? =
    drawn.getOrPut(SymbolKey(name, size.value, weight.weight, scale)) {
        val configuration = NSImageSymbolConfiguration.configurationWithPointSize(size.value.toDouble(), weightOf(weight))
        val image = NSImage.imageWithSystemSymbolName(name, null)?.imageWithSymbolConfiguration(configuration)
        image?.size?.useContents { draw(image, width, height, scale) }
    }

/** @param size the point size of the text that the symbol belongs to, as for Font.system(size:) */
@Composable
fun Symbol(name: String, size: Dp, tint: Color, modifier: Modifier = Modifier, weight: FontWeight = FontWeight.Medium, label: String? = null) {
    val scale = LocalDensity.current.density
    val symbol = remember(name, size, weight, scale) { symbol(name, size, weight, scale) } ?: return
    Image(symbol.image, label, modifier.size(symbol.size), contentScale = ContentScale.Fit, colorFilter = ColorFilter.tint(tint))
}

/** An AppKit image in its own colours, or a template image in [tint]. */
@Composable
fun NativeImage(image: NSImage, size: DpSize, modifier: Modifier = Modifier, tint: Color? = null) {
    val scale = LocalDensity.current.density
    val picture = remember(image, size, scale) { draw(image, size.width.value.toDouble(), size.height.value.toDouble(), scale) } ?: return
    Image(picture.image, null, modifier.size(size), colorFilter = tint?.let { ColorFilter.tint(it) })
}
