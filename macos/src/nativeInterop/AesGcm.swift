// AES-256-GCM, which has no public C API, so only Swift can call it. Seals
// `data` into ciphertext and tag, or opens that again. Returns the size of the
// result, or -1 if it doesn't open.

import CryptoKit
import Foundation

@_cdecl("prism_gcm")
public func gcm(
    _ isSealing: Bool, _ key: UnsafePointer<UInt8>, _ nonce: UnsafePointer<UInt8>, _ type: UInt8,
    _ data: UnsafePointer<UInt8>, _ size: Int, _ out: UnsafeMutablePointer<UInt8>
) -> Int {
    let key = SymmetricKey(data: UnsafeRawBufferPointer(start: key, count: 32))
    let data = UnsafeRawBufferPointer(start: data, count: size)
    guard let nonce = try? AES.GCM.Nonce(data: UnsafeRawBufferPointer(start: nonce, count: 12)) else { return -1 }
    if isSealing {
        guard let box = try? AES.GCM.seal(data, using: key, nonce: nonce, authenticating: [type]) else { return -1 }
        box.ciphertext.copyBytes(to: out, count: box.ciphertext.count)
        box.tag.copyBytes(to: out + box.ciphertext.count, count: box.tag.count)
        return box.ciphertext.count + box.tag.count
    }
    guard size >= 16, let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: data.dropLast(16), tag: data.suffix(16)),
          let plain = try? AES.GCM.open(box, using: key, authenticating: [type]) else { return -1 }
    plain.copyBytes(to: out, count: plain.count)
    return plain.count
}
