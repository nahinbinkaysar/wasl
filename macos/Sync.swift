import AppKit
import CryptoKit
import Network
import Observation

struct PhoneNotif: Identifiable {
    let id, app, title, text: String
    let time: Date

    init?(_ m: [String: Any]) {
        guard let id = m["id"] as? String else { return nil }
        self.id = id
        app = m["app"] as? String ?? ""
        title = m["title"] as? String ?? ""
        text = m["text"] as? String ?? ""
        time = (m["time"] as? Double).map { Date(timeIntervalSince1970: $0 / 1000) } ?? .now
    }
}

// ponytail: everything runs on the main queue; traffic is a few small frames, no need for more.
@Observable final class Sync {
    private(set) var peers = 0
    private(set) var relayUp = false
    private(set) var phoneNotifs: [PhoneNotif] = [] // newest first
    let key = Keychain.pairingKey()
    let notifications = PhoneNotifications()

    private var conns: [NWConnection] = [] { didSet { peers = conns.count } }
    private var listener: NWListener?
    private var relay: NWConnection?
    private var lastChange = NSPasteboard.general.changeCount
    /// Cleared here but not yet confirmed gone by the phone (it may have been offline). Saved across restarts.
    private var pendingDismiss = Set(UserDefaults.standard.stringArray(forKey: "pendingDismiss") ?? []) {
        didSet { UserDefaults.standard.set(Array(pendingDismiss), forKey: "pendingDismiss") }
    }

    init() {
        notifications.onDismiss = { [weak self] id in self?.clear(id) }
        startListener()
        connectRelay()
        // NSPasteboard has no change event; polling changeCount is what every clipboard app does.
        Timer.scheduledTimer(withTimeInterval: 0.3, repeats: true) { [weak self] _ in self?.pollClipboard() }
    }

    var pairingCode: String { key.withUnsafeBytes { Data($0) }.base64EncodedString() }

    var room: String {
        let digest = SHA256.hash(data: Data("wasl-room".utf8) + key.withUnsafeBytes { Data($0) })
        return digest.map { String(format: "%02x", $0) }.joined().prefix(32).description
    }

    // MARK: LAN

    private func startListener(fixedPort: Bool = true) {
        // A fixed port means the phone's remembered address still works after Wasl restarts.
        let params = Self.wsParams(tls: false)
        params.allowLocalEndpointReuse = true
        guard let l = fixedPort ? try? NWListener(using: params, on: 47390) : try? NWListener(using: params) else { return }
        l.stateUpdateHandler = { [weak self, weak l] state in
            guard case .failed = state, fixedPort else { return }
            l?.cancel()
            self?.startListener(fixedPort: false) // port taken: any port still works via Bonjour
        }
        l.service = NWListener.Service(name: Host.current().localizedName, type: "_wasl._tcp")
        l.newConnectionHandler = { [weak self] c in
            guard let self else { return }
            c.stateUpdateHandler = { [weak self, weak c] state in
                guard let self, let c else { return }
                if case .failed = state { c.cancel() }
                if case .cancelled = state { self.conns.removeAll { $0 === c } }
            }
            conns.append(c)
            c.start(queue: .main)
            receive(c)
        }
        l.start(queue: .main)
        listener = l
    }

    // MARK: Relay

    func connectRelay() {
        let old = relay
        relay = nil
        old?.cancel()
        relayUp = false
        let d = UserDefaults.standard
        guard let base = d.string(forKey: "relayURL"), let token = d.string(forKey: "relayToken"),
              !base.isEmpty, var url = URLComponents(string: base) else { return }
        url.path = "/ws"
        url.queryItems = [.init(name: "room", value: room), .init(name: "token", value: token)]
        guard let u = url.url else { return }

        let c = NWConnection(to: .url(u), using: Self.wsParams(tls: u.scheme == "wss"))
        relay = c
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c, c === self.relay else { return }
            switch state {
            case .ready: relayUp = true
            case .failed: c.cancel()
            case .cancelled:
                relayUp = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                    if self?.relay === c { self?.connectRelay() }
                }
            default: break
            }
        }
        c.start(queue: .main)
        receive(c)
    }

    // MARK: Frames

    private func receive(_ c: NWConnection) {
        c.receiveMessage { [weak self] data, _, _, error in
            guard let self else { return }
            if let data, !data.isEmpty, !handle(data) { c.cancel(); return }
            if error == nil { receive(c) } else { c.cancel() }
        }
    }

    /// Returns false when the frame isn't ours (wrong key / tampered).
    private func handle(_ frame: Data) -> Bool {
        guard let box = try? AES.GCM.SealedBox(combined: frame),
              let plain = try? AES.GCM.open(box, using: key) else { return false }
        guard let msg = try? JSONSerialization.jsonObject(with: plain) as? [String: Any] else { return true }
        switch msg["t"] as? String {
        case "clip":
            guard let text = msg["text"] as? String else { break }
            let pb = NSPasteboard.general
            pb.clearContents()
            pb.setString(text, forType: .string)
            lastChange = pb.changeCount
        case "notif":
            guard let n = PhoneNotif(msg), !pendingDismiss.contains(n.id) else { break }
            // The phone decides, using Android's own rules (channel importance, alert-once, Do Not Disturb).
            // Silent posts and updates change the text quietly and keep their place; alerts move to the top.
            let alert = msg["alert"] as? Bool ?? true
            if let i = phoneNotifs.firstIndex(where: { $0.id == n.id }) {
                if alert {
                    phoneNotifs.remove(at: i)
                    phoneNotifs.insert(n, at: 0)
                } else {
                    phoneNotifs[i] = n
                }
            } else {
                phoneNotifs.insert(n, at: 0)
            }
            notifications.show(msg, quiet: !alert)
        case "notifs":
            // The phone sends its full list right after (re)connecting: re-send clears it may have missed,
            // forget the ones it no longer has, and keep cleared ones hidden until it confirms.
            let all = msg["items"] as? [[String: Any]] ?? []
            pendingDismiss.formIntersection(all.compactMap { $0["id"] as? String })
            for id in pendingDismiss { broadcast(["t": "dismiss", "id": id]) }
            let items = all.filter { !pendingDismiss.contains($0["id"] as? String ?? "") }
            phoneNotifs = items.compactMap(PhoneNotif.init).sorted { $0.time > $1.time }
            notifications.replaceAll(items)
        case "notif_removed":
            guard let id = msg["id"] as? String else { break }
            pendingDismiss.remove(id)
            phoneNotifs.removeAll { $0.id == id }
            notifications.remove(id)
        default: break
        }
        return true
    }

    private func broadcast(_ msg: [String: Any]) {
        guard let plain = try? JSONSerialization.data(withJSONObject: msg),
              let frame = try? AES.GCM.seal(plain, using: key).combined else { return }
        let ctx = NWConnection.ContentContext(identifier: "frame",
                                              metadata: [NWProtocolWebSocket.Metadata(opcode: .binary)])
        for c in conns + [relay].compactMap({ $0 }) {
            c.send(content: frame, contentContext: ctx, isComplete: true, completion: .idempotent)
        }
    }

    // MARK: Clipboard

    private func pollClipboard() {
        let pb = NSPasteboard.general
        guard pb.changeCount != lastChange else { return }
        lastChange = pb.changeCount
        // Password managers mark secrets as concealed/transient (nspasteboard.org); never sync those.
        let types = Set(pb.types?.map(\.rawValue) ?? [])
        guard types.isDisjoint(with: ["org.nspasteboard.ConcealedType", "org.nspasteboard.TransientType"]),
              let text = pb.string(forType: .string) else { return }
        broadcast(["t": "clip", "text": text])
    }

    /// Clears one notification here, in Notification Center, and on the phone.
    func clear(_ id: String) {
        phoneNotifs.removeAll { $0.id == id }
        notifications.remove(id)
        pendingDismiss.insert(id) // until the phone confirms with notif_removed
        broadcast(["t": "dismiss", "id": id])
    }

    func clearAll() {
        for n in phoneNotifs { clear(n.id) }
    }

    func clearApp(_ app: String) {
        for n in phoneNotifs where n.app == app { clear(n.id) }
    }

    /// One group per app; phoneNotifs is newest first, so the app that notified last comes first.
    var byApp: [(app: String, items: [PhoneNotif])] {
        var order: [String] = []
        var groups: [String: [PhoneNotif]] = [:]
        for n in phoneNotifs {
            if groups[n.app] == nil { order.append(n.app) }
            groups[n.app, default: []].append(n)
        }
        return order.map { ($0, groups[$0]!) }
    }

    func copyPairingCode() {
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(pairingCode, forType: .string)
        pb.setString("", forType: .init("org.nspasteboard.ConcealedType"))
    }

    private static func wsParams(tls: Bool) -> NWParameters {
        let tcp = NWProtocolTCP.Options()
        // A phone that vanishes (Wi-Fi off, out of range) can't say goodbye; notice within ~15s.
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 5
        tcp.keepaliveInterval = 3
        tcp.keepaliveCount = 3
        let params = tls ? NWParameters(tls: .init(), tcp: tcp) : NWParameters(tls: nil, tcp: tcp)
        let ws = NWProtocolWebSocket.Options()
        ws.autoReplyPing = true
        ws.maximumMessageSize = 1 << 20
        params.defaultProtocolStack.applicationProtocols.insert(ws, at: 0)
        return params
    }
}

enum Keychain {
    static func pairingKey() -> SymmetricKey {
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                    kSecAttrService as String: "wasl",
                                    kSecAttrAccount as String: "pairing-key"]
        var out: CFTypeRef?
        let lookup = query.merging([kSecReturnData as String: true]) { $1 }
        if SecItemCopyMatching(lookup as CFDictionary, &out) == errSecSuccess, let data = out as? Data {
            return SymmetricKey(data: data)
        }
        let key = SymmetricKey(size: .bits256)
        SecItemAdd(query.merging([kSecValueData as String: key.withUnsafeBytes { Data($0) }]) { $1 } as CFDictionary, nil)
        return key
    }
}
