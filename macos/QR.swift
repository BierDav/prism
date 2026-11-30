// QR codes of the publications' links (`prism publish`), made with CoreImage's
// CIQRCodeGenerator: black modules on white with the generator's quiet zone,
// scaled by whole pixels so they stay sharp, for the Machines tab's popover
// and the publication.live notification.

import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins
import UniformTypeIdentifiers
import UserNotifications

enum QR {
    private static let context = CIContext(options: [.useSoftwareRenderer: false])

    /// The QR code of `text` at least `side` pixels wide (error correction M).
    static func image(_ text: String, side: CGFloat = 512) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let code = filter.outputImage else { return nil }
        let scale = max(1, (side / code.extent.width).rounded(.up))
        let scaled = code.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        return context.createCGImage(scaled, from: scaled.extent)
    }

    /// A PNG of the QR code in a new temporary file, as a notification
    /// attachment (which moves the file into the notification's store).
    static func attachment(_ text: String, identifier: String) -> UNNotificationAttachment? {
        guard let image = image(text) else { return nil }
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("prism-qr-\(UUID().uuidString).png")
        guard let png = NSBitmapImageRep(cgImage: image).representation(using: .png, properties: [:]),
              (try? png.write(to: url)) != nil
        else { return nil }
        return try? UNNotificationAttachment(
            identifier: identifier, url: url,
            options: [UNNotificationAttachmentOptionsTypeHintKey: UTType.png.identifier])
    }
}
