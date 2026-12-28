package at.quickme.prism.mac.ui

import platform.AppKit.NSBezierPath
import platform.AppKit.NSColor
import platform.AppKit.NSImage
import platform.AppKit.NSLineCapStyleRound
import platform.AppKit.NSLineJoinStyleRound
import platform.AppKit.set
import platform.Foundation.NSMakePoint
import platform.Foundation.NSMakeSize

/** Prism's glyph as a template image: a beam into a triangular prism and three rays out of it. */
object PrismGlyph {
    /** Of a [height] of 16. */
    const val WIDTH = 21.0

    fun image(height: Double, lineWidth: Double): NSImage {
        val scale = height / 16
        fun point(x: Double, y: Double) = NSMakePoint(x * scale, y * scale)
        val image = NSImage.imageWithSize(NSMakeSize(WIDTH * scale, height), flipped = false) { _ ->
            NSColor.blackColor.set()
            NSBezierPath().apply {
                moveToPoint(point(4.5, 2.5))
                lineToPoint(point(15.5, 2.5))
                lineToPoint(point(10.0, 13.5))
                closePath()
                setLineWidth(lineWidth * scale)
                setLineJoinStyle(NSLineJoinStyleRound)
                stroke()
            }
            NSBezierPath().apply {
                moveToPoint(point(0.7, 6.0))
                lineToPoint(point(7.25, 8.0))
                for (y in listOf(10.6, 8.0, 5.4)) {
                    moveToPoint(point(12.75, 8.0))
                    lineToPoint(point(20.3, y))
                }
                setLineWidth(lineWidth * scale)
                setLineCapStyle(NSLineCapStyleRound)
                stroke()
            }
            true
        }
        image.template = true
        image.accessibilityDescription = "Prism"
        return image
    }
}
