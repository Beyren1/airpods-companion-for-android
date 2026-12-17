import AppKit
import Carbon
import ServiceManagement
import PodsCore

@MainActor
final class StatusMenu: NSObject, NSMenuDelegate {
    private let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let controller: PodsController
    private var hotKey: EventHotKeyRef?
    private var handler: EventHandlerRef?

    init(controller: PodsController) {
        self.controller = controller
        super.init()
        let menu = NSMenu()
        menu.delegate = self
        menu.autoenablesItems = false
        item.menu = menu
        item.button?.image = NSImage(systemSymbolName: "airpodsmax", accessibilityDescription: "Pods Companion")
        NotificationCenter.default.addObserver(self, selector: #selector(toggle), name: Notification.Name("PodsSwitch"), object: nil)
        var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
        let result = InstallEventHandler(GetApplicationEventTarget(), { _, _, _ in
            NotificationCenter.default.post(name: Notification.Name("PodsSwitch"), object: nil)
            return noErr
        }, 1, &spec, nil, &handler)
        if result == noErr {
            let id = EventHotKeyID(signature: 0x504F4453, id: 1)
            if RegisterEventHotKey(UInt32(kVK_ANSI_P), UInt32(cmdKey | optionKey), id,
                                   GetApplicationEventTarget(), 0, &hotKey) != noErr { hotKey = nil }
        }
    }

    func menuNeedsUpdate(_ menu: NSMenu) {
        let c = controller
        c.paired.refresh()
        menu.removeAllItems()
        func row(_ label: String, _ action: Selector? = nil, value: String? = nil, checked: Bool = false) {
            let line = NSMenuItem(title: label, action: action, keyEquivalent: "")
            line.target = self
            line.representedObject = value
            line.state = checked ? .on : .off
            line.isEnabled = action != nil && !c.busy
            menu.addItem(line)
        }
        row(c.link.failure ?? c.status)
        if c.paired.current.isEmpty { row("Сначала выполни сопряжение в Bluetooth") }
        for p in c.paired.current {
            row(p.name, #selector(selectPair(_:)), value: p.hash, checked: c.selected?.address == p.address)
        }
        if let p = c.selected {
            let peers = c.targets(p)
            let names = peers.filter { $0.holding(p.hash) != nil }.map(\.name)
            row(p.connected ? "Подключены к Mac" : names.isEmpty ? "На Mac отключены" : names.joined(separator: ", "))
            if p.connected {
                if peers.isEmpty { row("Нет доступных устройств для передачи") }
                for peer in peers.sorted(by: { $0.name < $1.name }) {
                    row("Передать → \(peer.name)", #selector(sendTo(_:)), value: peer.id)
                }
            } else { row("Забрать на Mac", #selector(take)) }
        }
        row(hotKey == nil ? "⌘⌥P недоступна" : "Переключить · ⌘⌥P")
        menu.addItem(.separator())
        row(c.link.configured ? "Изменить код связи…" : "Ввести код связи…", #selector(configure))
        row("Обновить список", #selector(refresh))
        row("Запускать при входе", #selector(login), checked: SMAppService.mainApp.status == .enabled)
        row("Скопировать журнал", #selector(copyLog))
        row("Выйти", #selector(quit))
    }

    @objc private func toggle() { controller.toggle() }
    @objc private func take() { controller.take() }
    @objc private func selectPair(_ sender: NSMenuItem) {
        UserDefaults.standard.set(sender.representedObject as? String, forKey: "pair")
    }
    @objc private func sendTo(_ sender: NSMenuItem) {
        guard let id = sender.representedObject as? String,
              let peer = controller.link.activePeers.first(where: { $0.id == id }) else { return }
        controller.give(peer)
    }
    @objc private func refresh() { controller.link.discover() }
    @objc private func configure() {
        let dialog = NSAlert()
        dialog.messageText = "Код связи"
        dialog.informativeText = "Введи те же 16 символов, что на ПК и телефоне. Код сохранится в Связке ключей."
        let field = NSSecureTextField(frame: NSRect(x: 0, y: 0, width: 290, height: 24))
        dialog.accessoryView = field
        dialog.addButton(withTitle: "Сохранить")
        dialog.addButton(withTitle: "Отмена")
        NSApp.activate(ignoringOtherApps: true)
        dialog.window.initialFirstResponder = field
        guard dialog.runModal() == .alertFirstButtonReturn, !controller.busy else { return }
        let code = field.stringValue.uppercased().filter { !$0.isWhitespace && $0 != "-" }
        guard code.count == 16, code.allSatisfy({ "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".contains($0) }) else {
            controller.status = "Нужны 16 латинских букв или цифр"
            return
        }
        guard AppSettings.save(code) else { controller.status = "Ошибка Связки ключей"; return }
        controller.link.configure(code)
        controller.status = "Код сохранён · ищу устройства"
    }
    @objc private func login() {
        let service = SMAppService.mainApp
        do {
            if service.status == .enabled { try service.unregister() }
            else if service.status == .requiresApproval { SMAppService.openSystemSettingsLoginItems() }
            else { try service.register() }
        } catch { controller.status = error.localizedDescription }
    }
    @objc private func copyLog() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(AppLog.shared.text, forType: .string)
    }
    @objc private func quit() { NSApp.terminate(nil) }
}
