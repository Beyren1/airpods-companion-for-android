import Foundation
import PodsCore
import SystemConfiguration

/// Телефон или другой компьютер, который слышно в сети: pods — какие наушники у него и в каком состоянии.
struct LinkPeer {
    let id: String
    let kind: LinkMessage.Kind
    let name: String
    let address: IPv4
    let pods: [LinkPods]
    let lastSeen: Date

    func holding(_ hash: String) -> LinkPods? { pods.first { $0.hash == hash && $0.here } }
}

/// Постоянная связь с приложением на телефоне и с программой на других компьютерах (UDP, порт 47820).
/// Тот же протокол, что DeviceLink.cs у программы для Windows: телефон видит Mac как ещё один «ПК».
/// Раз в 30 с и при каждом изменении сообщаем, какие наушники подключены к Mac: широковещательно
/// и напрямую каждому известному устройству. Кто забирает наушники, сначала просит держателя отпустить.
@MainActor
final class DeviceLink {
    static let helloPeriod: TimeInterval = 30
    /// Сколько устройство считается на связи без новых сообщений.
    static let peerTimeout: TimeInterval = 90

    private let id = String(format: "%08x", UInt32.random(in: 0...UInt32.max))
    private var peers: [String: LinkPeer] = [:]
    private var cipher: LinkCipher?
    private var recent = [String: Date]()
    private var generation = 0

    func reset() {
        generation += 1
        peers.removeAll()
    }

    func configure(_ code: String) {
        reset()
        cipher = code.count == 16 ? LinkCipher(code) : nil
        if cipher != nil { sayHello(.hi) }
    }
    var configured: Bool { cipher != nil }
    private let socket = UdpSocket()
    private var timer: Timer?
    private let ownPods: () -> [LinkPods]
    private(set) var failure: String?

    /// Телефон или другой компьютер просит отпустить наушники с этим хэшем.
    var onRelease: ((String) -> Void)?
    /// Телефон или ПК отдаёт наушники компьютеру (кнопка «⇄» в виджете).
    var onGive: ((String) -> Void)?


    init(ownPods: @escaping () -> [LinkPods]) {
        self.ownPods = ownPods
    }

    static var computerName: String {
        (SCDynamicStoreCopyComputerName(nil, nil) as String?) ?? Host.current().localizedName ?? "Mac"
    }

    var activePeers: [LinkPeer] {
        let now = Date()
        return peers.values.filter { now.timeIntervalSince($0.lastSeen) < Self.peerTimeout }
    }

    func start() {
        if let error = socket.open(port: LinkMessage.port) {
            failure = error
            log("связь с телефоном недоступна: \(error)")
            return
        }
        socket.onReceive = { [weak self] bytes, from in self?.receive(bytes, from: from) }
        log("связь с телефоном: слушаю UDP \(LinkMessage.port)")
        sayHello(.hi)
        timer = Timer.scheduledTimer(withTimeInterval: Self.helloPeriod, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.sayHello(.hi) }
        }
    }

    func stop() {
        timer?.invalidate()
        socket.close()
    }

    /// Наше состояние поменялось: сразу сообщаем остальным.
    func notifyChanged() { sayHello(.hello) }

    func discover() { sayHello(.hi) }

    func probe(_ peer: LinkPeer) {
        send(message(.hi, ownPods()), to: peer.address)
    }

    func release(_ hash: String, from peer: LinkPeer) {
        sendRepeated(message(.release, [LinkPods(hash: hash, here: false)]), to: peer.address)
    }

    func give(_ pods: PairedPods, to peer: LinkPeer) {
        if peer.kind == .pc {
            sendRepeated(message(.give, [LinkPods(hash: pods.hash, here: false)]), to: peer.address)
        } else {
            let bytes = PhoneSignal.payload(address: pods.address, nonce: .random(in: 1...UInt16.max))
            guard let packet = cipher?.signSignal(bytes) else { return }
            repeatPacket(packet, to: peer.address)
        }
    }

    private func repeatPacket(_ packet: [UInt8], to address: IPv4) {
        let version = generation
        for delay in [0.0, 0.15, 0.4] {
            after(delay) { [weak self] in
                guard let self, self.generation == version else { return }
                _ = self.socket.send(packet, to: address, port: LinkMessage.port)
            }
        }
    }

    private func message(_ type: LinkMessage.MessageType, _ pods: [LinkPods]) -> LinkMessage {
        LinkMessage(type: type, id: id, kind: .pc, pods: pods, name: Self.computerName)
    }

    private func targets() -> [IPv4] {
        var list = IPv4.broadcastAddresses()
        list.append(.broadcast)
        list.append(contentsOf: activePeers.map(\.address))
        var seen = Set<IPv4>()
        return list.filter { seen.insert($0).inserted }
    }

    private func sayHello(_ type: LinkMessage.MessageType) {
        guard configured else { return }
        let message = message(type, ownPods())
        for target in targets() { send(message, to: target) }
    }

    /// Просьбы шлём трижды (0, 150, 400 мс): в Wi-Fi один пакет иногда теряется. Повтор безопасен.
    private func sendRepeated(_ message: LinkMessage, to address: IPv4) {
        if let packet = cipher?.seal(message.encode()) { repeatPacket(packet, to: address) }
    }

    private var sendFailureLogged = false

    private func send(_ message: LinkMessage, to address: IPv4) {
        guard let packet = cipher?.seal(message.encode()) else { return }
        let error = socket.send(packet, to: address, port: LinkMessage.port)
        if error != 0, !sendFailureLogged {
            sendFailureLogged = true
            log("не отправилось на \(address): \(String(cString: strerror(error)))")
        } else if error == 0 {
            sendFailureLogged = false
        }
    }

    private func receive(_ bytes: [UInt8], from: IPv4) {
        guard let raw = cipher?.open(bytes), let m = LinkMessage.parse(raw), m.id != id else { return }
        let now = Date()
        if m.type == .hi || m.type == .hello {
            peers = peers.filter { now.timeIntervalSince($0.value.lastSeen) < Self.peerTimeout }
            if peers[m.id] == nil { log("на связи: \(m.name)") }
            peers[m.id] = LinkPeer(id: m.id, kind: m.kind, name: m.name, address: from, pods: m.pods, lastSeen: now)
            if m.type == .hi { send(message(.hello, ownPods()), to: from) }
            return
        }
        guard m.type == .give || m.type == .release, m.pods.count == 1, let p = m.pods.first else { return }
        recent = recent.filter { now.timeIntervalSince($0.value) < 3 }
        let key = m.id + ":" + m.type.rawValue + ":" + p.hash
        guard recent.updateValue(now, forKey: key) == nil else { return }
        log("\(m.name): \(m.type.rawValue)")
        if m.type == .give { onGive?(p.hash) } else { onRelease?(p.hash) }
    }
}
