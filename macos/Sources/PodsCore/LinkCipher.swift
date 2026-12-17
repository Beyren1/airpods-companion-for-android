import CryptoKit
import Foundation

// Same packet layout and labels as LinkCipher.kt and LinkCipher.cs.
// Accessed serially by DeviceLink on the main actor.
public final class LinkCipher {
    private let udp: SymmetricKey
    private let signal: SymmetricKey
    private var seen: [Data: UInt64] = [:]

    public init(_ code: String) {
        func key(_ label: String) -> SymmetricKey {
            SymmetricKey(data: SHA256.hash(data: Data("pods/\(label)/\(code)".utf8)))
        }
        udp = key("udp")
        signal = key("ble")
    }

    public func seal(_ text: String, now: UInt64 = UInt64(Date().timeIntervalSince1970)) -> [UInt8]? {
        let data = withUnsafeBytes(of: now.bigEndian) { Data($0) } + Data(text.utf8)
        guard let packet = try? AES.GCM.seal(data, using: udp).combined else { return nil }
        return Array(packet)
    }

    public func open(_ bytes: [UInt8], now: UInt64 = UInt64(Date().timeIntervalSince1970)) -> String? {
        guard (37...2048).contains(bytes.count),
              let box = try? AES.GCM.SealedBox(combined: Data(bytes)),
              let data = try? AES.GCM.open(box, using: udp) else { return nil }
        let stamp = data.prefix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        let nonce = Data(bytes.prefix(12))
        guard max(now, stamp) - min(now, stamp) <= 60, seen[nonce] == nil else { return nil }
        seen = seen.filter { $0.value >= now }
        guard seen.count < 4096 else { return nil }
        seen[nonce] = stamp + 60
        return String(data: data.dropFirst(8), encoding: .utf8)
    }

    public func signSignal(_ payload: [UInt8], now: UInt32 = UInt32(Date().timeIntervalSince1970)) -> [UInt8] {
        let body = payload + withUnsafeBytes(of: now.bigEndian) { Array($0) }
        return body + Array(HMAC<SHA256>.authenticationCode(for: Data(body), using: signal).prefix(8))
    }
}
