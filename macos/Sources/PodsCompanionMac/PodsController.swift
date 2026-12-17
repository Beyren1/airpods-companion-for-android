import AppKit
import PodsCore

@MainActor
final class PodsController: NSObject {
    let paired = PairedHeadphones()
    lazy var link = DeviceLink { [weak self] in
        self?.paired.current.map { LinkPods(hash: $0.hash, here: $0.connected) } ?? []
    }
    private var timer: Timer?
    private var job: Task<Void, Never>?
    private var sleeping = false
    var busy: Bool { job != nil || sleeping }
    var status = "Готово" { didSet { log(status) } }
    var selected: PairedPods? {
        let hash = UserDefaults.standard.string(forKey: "pair")
        return paired.current.first { $0.hash == hash } ?? (hash == nil && paired.current.count == 1 ? paired.current.first : nil)
    }

    func start() {
        paired.refresh()
        paired.onConnectionChanged = { [weak self] p in
            log("\(p.name) · Bluetooth \(p.connected ? "подключён" : "отключён")")
            self?.link.notifyChanged()
        }
        link.onRelease = { [weak self] hash in
            guard let self, let p = self.selected, p.hash == hash, !self.busy else { return }
            if p.connected { self.run { _ = try await self.detach(p) } }
            else { self.link.notifyChanged() }
        }
        link.onGive = { [weak self] hash in
            guard let self, self.selected?.hash == hash else { return }
            self.take(restore: false)
        }
        link.start()
        link.configure(AppSettings.read())
        timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.paired.refresh() }
        }
        let center = NSWorkspace.shared.notificationCenter
        center.addObserver(self, selector: #selector(sleepNow), name: NSWorkspace.willSleepNotification, object: nil)
        center.addObserver(self, selector: #selector(wake), name: NSWorkspace.didWakeNotification, object: nil)
    }

    @objc private func sleepNow() {
        sleeping = true
        job?.cancel()
        link.reset()
    }
    @objc private func wake() {
        sleeping = false
        paired.refresh()
        link.discover()
    }
    func stop() {
        sleepNow()
        timer?.invalidate()
        link.stop()
    }

    func targets(_ p: PairedPods) -> [LinkPeer] {
        link.activePeers.filter { peer in peer.pods.contains { $0.hash == p.hash } }
    }

    func toggle() {
        guard !busy else { return }
        paired.refresh()
        guard let p = selected else { status = "Выбери AirPods в меню"; return }
        if !p.connected { take(); return }
        let devices = targets(p)
        guard let index = Handoff.destination(devices.map(\.identity), last: UserDefaults.standard.string(forKey: p.hash)) else {
            status = "Выбери устройство в меню"
            return
        }
        give(devices[index])
    }

    private func run(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        job = Task {
            defer { job = nil }
            do { try Task.checkCancellation(); try await action() }
            catch { status = "Переключение прервано" }
        }
    }

    private func connected(_ p: PairedPods) -> Bool? {
        paired.refresh()
        return paired.current.first { $0.address == p.address }?.connected
    }

    private func wait(_ ticks: Int, until test: () -> Bool) async throws -> Bool {
        for _ in 0..<ticks {
            try await Task.sleep(nanoseconds: 250_000_000)
            if test() { return true }
        }
        return false
    }

    private func response(_ peer: LinkPeer, _ p: PairedPods, since date: Date, here: Bool) -> Bool {
        targets(p).contains { $0.id == peer.id && Handoff.confirmed(p.hash, in: $0.pods, seen: $0.lastSeen, after: date, here: here) }
    }

    private func free(_ peer: LinkPeer, _ p: PairedPods) async throws -> Bool {
        let date = Date()
        link.probe(peer)
        return try await wait(10) { self.response(peer, p, since: date, here: false) }
            && !targets(p).contains { $0.holding(p.hash) != nil }
            && connected(p) == false
    }

    private func attach(_ p: PairedPods) async throws -> Bool {
        for i in 1...3 {
            guard let local = connected(p) else { return false }
            if local { return true }
            guard !targets(p).contains(where: { $0.holding(p.hash) != nil }) else { return false }
            status = "Подключаю к Mac · \(i)/3"
            _ = paired.connect(p)
            if try await wait(20, until: { self.connected(p) == true }) {
                try await Task.sleep(nanoseconds: 800_000_000)
                if connected(p) == true { return true }
            }
        }
        return false
    }

    private func detach(_ p: PairedPods) async throws -> Bool {
        status = "Отключаю от Mac"
        paired.disconnect(p)
        let done = try await wait(24) { self.connected(p) == false }
        status = done ? "Отключены от Mac" : "Mac не отпустил AirPods"
        link.notifyChanged()
        return done
    }

    func take(restore: Bool = true) {
        guard let p = selected, !p.connected else { return }
        run { [self] in
            status = "Проверяю подключение"
            link.discover()
            try await Task.sleep(nanoseconds: 700_000_000)
            let owners = targets(p).filter { $0.holding(p.hash) != nil }
            guard owners.count <= 1 else { status = "Несколько владельцев · повтори позже"; return }
            if let owner = owners.first {
                guard owner.holding(p.hash)?.inCall != true else { status = "На устройстве идёт звонок"; return }
                status = "Жду отключения от \(owner.name)"
                let requested = Date()
                link.release(p.hash, from: owner)
                for _ in 0..<6 {
                    if try await wait(4, until: { self.response(owner, p, since: requested, here: false) }) { break }
                    link.probe(owner)
                }
                guard response(owner, p, since: requested, here: false) else {
                    status = "\(owner.name) не подтвердил отключение"
                    return
                }
                try await Task.sleep(nanoseconds: 900_000_000)
            }
            if try await attach(p) {
                status = "Bluetooth подключён к Mac"
                if let owner = owners.first { UserDefaults.standard.set(owner.identity, forKey: p.hash) }
            } else {
                status = "Не удалось подключить к Mac"
                if restore, let owner = owners.first, try await free(owner, p) {
                    link.give(p, to: owner)
                    status = "Запрошен возврат на \(owner.name)"
                }
            }
        }
    }

    func give(_ peer: LinkPeer) {
        guard let p = selected, p.connected else { return }
        run { [self] in
            status = "Проверяю связь с \(peer.name)"
            let start = Date()
            link.probe(peer)
            guard try await wait(12, until: { self.response(peer, p, since: start, here: false) }),
                  connected(p) == true else { status = "Нет подтверждения · оставляю на Mac"; return }
            guard try await detach(p) else { return }
            status = "Передаю на \(peer.name)"
            try await Task.sleep(nanoseconds: 600_000_000)
            guard connected(p) == false else { status = "Mac не подтвердил отключение"; return }
            let sent = Date()
            link.give(p, to: peer)
            for _ in 0..<8 {
                if try await wait(12, until: { self.response(peer, p, since: sent, here: true) }) {
                    UserDefaults.standard.set(peer.identity, forKey: p.hash)
                    status = "Подключены к \(peer.name)"
                    return
                }
                link.probe(peer)
            }
            if try await free(peer, p) {
                status = try await attach(p) ? "Передача не удалась · вернул на Mac" : "Не удалось вернуть на Mac"
            } else { status = "Передача без подтверждения · проверь Bluetooth" }
        }
    }
}

extension LinkPeer {
    var identity: String { kind.rawValue + ":" + name }
}
