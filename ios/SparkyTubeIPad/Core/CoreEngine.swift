import Foundation

/// Swift wrapper over the portable SparkyCore C-ABI (LazyLuno, HostIndex, NetFilter, LunoFX, ed25519).
final class CoreEngine {
    static let shared = CoreEngine()

    private(set) var hostsLoaded: Int = 0
    private(set) var filterRulesLoaded: Int = 0
    private var fxHandle: SparkyFxHandle?

    private init() {
        sparky_core_set_http_backend(sparkyHostHttpBridge)
        fxHandle = sparky_fx_create()
        sparky_fx_configure(fxHandle, 48_000, 2)
        loadBundledAdBlock()
    }

    deinit {
        if let h = fxHandle { sparky_fx_destroy(h) }
    }

    private func loadBundledAdBlock() {
        if let hostsURL = Bundle.main.url(forResource: "blocklist_hosts", withExtension: "bin") {
            let n = hostsURL.path.withCString { sparky_hosts_open($0) }
            if n > 0 { hostsLoaded = Int(n) }
            LogStore.shared.i("AdBlock", "host index: \(hostsLoaded) hosts")
        }
        if let filterURL = Bundle.main.url(forResource: "filters_network", withExtension: "txt") {
            let n = filterURL.path.withCString { sparky_filter_load($0) }
            if n > 0 { filterRulesLoaded = Int(n) }
            LogStore.shared.i("AdBlock", "filter rules: \(filterRulesLoaded)")
        }
    }

    func isHostBlocked(_ host: String) -> Bool {
        host.withCString { sparky_hosts_is_blocked($0) }
    }

    func matchFilter(url: String, pageHost: String, resourceType: Int = 512) -> Int {
        Int(url.withCString { u in
            pageHost.withCString { p in
                sparky_filter_match(u, p, Int32(resourceType))
            }
        })
    }

    func resolveLazyLunoJSON(
        videoId: String,
        cookie: String = "",
        hl: String = Locale.current.language.languageCode?.identifier ?? "en",
        gl: String = Locale.current.region?.identifier ?? "US",
        clients: String = "",
        visitorData: String = "",
        poToken: String = ""
    ) -> [String: Any]? {
        let ptr: UnsafeMutablePointer<CChar>? =
            videoId.withCString { vidC in
                cookie.withCString { ckC in
                    hl.withCString { hlC in
                        gl.withCString { glC in
                            clients.withCString { clC in
                                visitorData.withCString { vdC in
                                    poToken.withCString { ptC in
                                        sparky_lazyluno_resolve(vidC, ckC, hlC, glC, clC, vdC, ptC)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        guard let ptr else { return nil }
        defer { sparky_free_string(ptr) }
        let jsonStr = String(cString: ptr)
        guard let data = jsonStr.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return obj
    }

    func applyAudioFx(_ fx: AudioFxState) {
        var eq = fx.eq
        if eq.count < 10 { eq += Array(repeating: 0, count: 10 - eq.count) }
        eq.withUnsafeBufferPointer { buf in
            sparky_fx_set_all(
                fx.enabled,
                buf.baseAddress,
                fx.bass,
                fx.width,
                fx.reverbMix,
                fx.reverbRoom,
                fx.reverbDamp,
                fx.pan8DEnabled,
                fx.pan8DPeriod,
                fx.pan8DDepth,
                fx.normalizeEnabled,
                fx.normalizeTargetDb
            )
        }
    }

    func verifyEd25519(message: Data, signature: Data, publicKey: Data) -> Bool {
        guard signature.count == 64, publicKey.count == 32 else { return false }
        return message.withUnsafeBytes { mBuf in
            signature.withUnsafeBytes { sBuf in
                publicKey.withUnsafeBytes { pBuf in
                    sparky_ed25519_verify(
                        mBuf.bindMemory(to: UInt8.self).baseAddress,
                        message.count,
                        sBuf.bindMemory(to: UInt8.self).baseAddress,
                        pBuf.bindMemory(to: UInt8.self).baseAddress
                    )
                }
            }
        }
    }
}

/// C-convention HTTP bridge backed by Apple URLSession (supports HTTP/3 / QUIC natively on iPadOS).
private let sparkyHostHttpBridge: SparkyHttpCallback = { methodC, urlC, headersC, bodyC, connectMs, timeoutMs in
    let method = methodC.map { String(cString: $0) } ?? "GET"
    let urlStr = urlC.map { String(cString: $0) } ?? ""
    let hdrStr = headersC.map { String(cString: $0) } ?? ""
    let bodyStr = bodyC.map { String(cString: $0) } ?? ""

    guard let url = URL(string: urlStr) else {
        return strdup("0\ninvalid url")
    }

    var req = URLRequest(url: url)
    req.httpMethod = method
    req.timeoutInterval = max(4.0, Double(timeoutMs) / 1000.0)
    for line in hdrStr.split(separator: "\n") {
        if let idx = line.firstIndex(of: ":") {
            let k = line[..<idx].trimmingCharacters(in: .whitespaces)
            let v = line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
            if !k.isEmpty { req.setValue(v, forHTTPHeaderField: k) }
        }
    }
    if method == "POST" && !bodyStr.isEmpty {
        req.httpBody = bodyStr.data(using: .utf8)
        if req.value(forHTTPHeaderField: "Content-Type") == nil {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
    }

    let cfg = URLSessionConfiguration.ephemeral
    cfg.timeoutIntervalForRequest = max(3.0, Double(connectMs) / 1000.0 + 3.0)
    cfg.timeoutIntervalForResource = max(5.0, Double(timeoutMs) / 1000.0)
    let session = URLSession(configuration: cfg)

    let sem = DispatchSemaphore(value: 0)
    var result = "0\ntimeout"
    let task = session.dataTask(with: req) { data, response, error in
        defer { sem.signal() }
        if let error = error {
            result = "0\n\(error.localizedDescription)"
            return
        }
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        let body = data.flatMap { String(data: $0, encoding: .utf8) } ?? ""
        result = "\(code)\n\(body)"
    }
    task.resume()
    let waitSec = max(5.0, Double(timeoutMs) / 1000.0 + 2.0)
    if sem.wait(timeout: .now() + waitSec) == .timedOut {
        task.cancel()
        result = "0\ntimeout"
    }
    session.invalidateAndCancel()
    return strdup(result)
}
