package at.quickme.prism.shared

import at.quickme.prism.rocky.qrModules

/**
 * A QR code to draw: [size] × [size] modules, row by row, without the quiet
 * zone, which the drawing leaves around them (four modules). Made by
 * rocky-prism-ffi's `qr_modules` (the `qrcode` crate), error correction
 * level M.
 */
class QrCode(val size: Int, private val modules: List<Boolean>) {
    fun dark(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        /** The QR code of [text], or null when it doesn't fit in one. */
        fun of(text: String): QrCode? = try {
            qrModules(text).let { QrCode(it.size.toInt(), it.modules) }
        } catch (e: at.quickme.prism.rocky.ReplicaException) {
            null
        }
    }
}
