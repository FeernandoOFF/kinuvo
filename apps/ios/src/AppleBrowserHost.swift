import CryptoKit
import KotlinModules
import UIKit
import WebKit

/** WKWebView tabs for the Browser plugin. Every WebKit call runs on the main thread; replies are "ok:<value>" or "error:<message>". */
final class AppleBrowserHost: NSObject, IosBrowserHost {
    private static let size = CGSize(width: 1280, height: 800)
    private var tabs: [String: BrowserTab] = [:]
    private var stores: [String: WKWebsiteDataStore] = [:]
    private var window: UIWindow?
    private var listener: ((String, String) -> Void)?

    private func main(_ work: @escaping () -> Void) {
        if Thread.isMainThread { work() } else { DispatchQueue.main.async(execute: work) }
    }

    func listen(listener: @escaping (String, String) -> Void) { main { self.listener = listener } }

    func create(tab: String, agent: String, completion: @escaping (String) -> Void) {
        main {
            guard let host = self.container() else { return completion("error:No window scene is available for the browser") }
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = self.store(agent)
            configuration.allowsInlineMediaPlayback = true
            configuration.defaultWebpagePreferences.preferredContentMode = .desktop
            configuration.defaultWebpagePreferences.allowsContentJavaScript = true
            self.register(tab, configuration, in: host)
            completion("ok:")
        }
    }

    @discardableResult
    private func register(_ id: String, _ configuration: WKWebViewConfiguration, in host: UIView) -> BrowserTab {
        let record = BrowserTab(id: id, configuration: configuration, notify: { [weak self] id, event in self?.listener?(id, event) }, popup: { [weak self] parent, configuration in
            guard let self, self.tabs.count < 8, let host = self.container() else { return nil }
            let child = self.register(Uuid.next(), configuration, in: host)
            self.listener?(parent, "popup:" + child.id)
            return child.view
        })
        host.addSubview(record.view)
        tabs[id] = record
        return record
    }

    func control(tab: String, held: Bool) { main { self.tabs[tab]?.controlled = held } }

    func load(tab: String, url: String, completion: @escaping (String) -> Void) {
        main {
            guard let record = self.tabs[tab] else { return completion("error:Browser tab is closed") }
            guard let target = URL(string: url), BrowserTab.allowed(target) else { return completion("error:Navigation blocked: only HTTP(S) or about:blank without credentials") }
            record.start(completion) { record.view.load(URLRequest(url: target)) }
        }
    }

    func history(tab: String, back: Bool, completion: @escaping (String) -> Void) {
        main {
            guard let record = self.tabs[tab] else { return completion("error:Browser tab is closed") }
            let view = record.view
            guard back ? view.canGoBack : view.canGoForward else { return completion("ok:") }
            record.start(completion) { _ = back ? view.goBack() : view.goForward() }
        }
    }

    func stop(tab: String) {
        main {
            guard let record = self.tabs[tab] else { return }
            record.view.stopLoading()
            record.finish("error:Navigation cancelled")
        }
    }

    func evaluate(tab: String, script: String, completion: @escaping (String) -> Void) {
        main {
            guard let record = self.tabs[tab] else { return completion("error:Browser tab is closed") }
            record.view.evaluateJavaScript(script) { value, error in
                if let error { completion("error:\(error.localizedDescription)") }
                else if let text = value as? String { completion("ok:" + text) }
                else { completion("error:Browser script returned no value") }
            }
        }
    }

    func snapshot(tab: String, completion: @escaping (String) -> Void) {
        main {
            guard let record = self.tabs[tab] else { return completion("error:Browser tab is closed") }
            let configuration = WKSnapshotConfiguration()
            configuration.rect = CGRect(origin: .zero, size: Self.size)
            configuration.snapshotWidth = NSNumber(value: Double(Self.size.width))
            record.view.takeSnapshot(with: configuration) { image, error in
                guard let image else { return completion("error:\(error?.localizedDescription ?? "No Browser frame available")") }
                let format = UIGraphicsImageRendererFormat()
                format.scale = 1
                format.opaque = true
                let flat = UIGraphicsImageRenderer(size: Self.size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: Self.size)) }
                for quality in [0.65, 0.45, 0.25] as [CGFloat] {
                    if let data = flat.jpegData(compressionQuality: quality), data.count <= 700_000 { return completion("ok:" + data.base64EncodedString()) }
                }
                completion("error:Browser frame exceeds delivery budget")
            }
        }
    }

    func info(tab: String, completion: @escaping (String) -> Void) {
        main {
            guard let record = self.tabs[tab] else { return completion("error:Browser tab is closed") }
            let value: [String: String] = ["title": record.view.title ?? "", "url": record.view.url?.absoluteString ?? "about:blank"]
            let data = (try? JSONSerialization.data(withJSONObject: value)) ?? Data("{}".utf8)
            completion("ok:" + String(decoding: data, as: UTF8.self))
        }
    }

    func close(tab: String) {
        main {
            guard let record = self.tabs.removeValue(forKey: tab) else { return }
            record.shutdown()
        }
    }

    func deleteAgent(agent: String, completion: @escaping (String) -> Void) {
        main {
            self.stores[agent] = nil
            let id = Self.identifier(agent)
            Task { @MainActor in
                for attempt in 0..<3 {
                    if (try? await WKWebsiteDataStore.remove(forIdentifier: id)) != nil { break }
                    if attempt < 2 { try? await Task.sleep(nanoseconds: 1_000_000_000) }
                }
                completion("ok:")
            }
        }
    }

    func clearData(agent: String, completion: @escaping (String) -> Void) {
        main {
            self.stores[agent] = nil
            let id = Self.identifier(agent)
            Task { @MainActor in
                for attempt in 0..<3 {
                    if (try? await WKWebsiteDataStore.remove(forIdentifier: id)) != nil { return completion("ok:") }
                    if attempt < 2 { try? await Task.sleep(nanoseconds: 1_000_000_000) }
                }
                let store = WKWebsiteDataStore(forIdentifier: id)
                await store.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
                let left = await store.dataRecords(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes())
                completion(left.isEmpty ? "ok:" : "error:Some browsing data could not be removed")
            }
        }
    }

    private func store(_ agent: String) -> WKWebsiteDataStore {
        if let existing = stores[agent] { return existing }
        let created = WKWebsiteDataStore(forIdentifier: Self.identifier(agent))
        stores[agent] = created
        return created
    }

    private static func identifier(_ agent: String) -> UUID {
        let bytes = Array(SHA256.hash(data: Data("kinuvo-browser-agent:\(agent)".utf8)).prefix(16))
        return UUID(uuid: (bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7], bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]))
    }

    /** A near-transparent window behind the app, so WebKit keeps rendering without showing anything. */
    private func container() -> UIView? {
        if let window { return window.rootViewController?.view }
        guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return nil }
        let created = UIWindow(windowScene: scene)
        created.frame = CGRect(origin: .zero, size: Self.size)
        created.windowLevel = UIWindow.Level(rawValue: -1)
        created.alpha = 0.01
        created.isUserInteractionEnabled = false
        created.rootViewController = UIViewController()
        created.isHidden = false
        window = created
        return created.rootViewController?.view
    }
}

private final class BrowserTab: NSObject, WKNavigationDelegate, WKUIDelegate {
    let id: String
    let view: WKWebView
    private var pending: ((String) -> Void)?
    private var token = 0
    private var provisional = false
    var controlled = false
    private let popup: (String, WKWebViewConfiguration) -> WKWebView?
    private var titleObservation: NSKeyValueObservation?
    private let notify: (String, String) -> Void

    init(id: String, configuration: WKWebViewConfiguration, notify: @escaping (String, String) -> Void, popup: @escaping (String, WKWebViewConfiguration) -> WKWebView?) {
        self.id = id
        self.notify = notify
        self.popup = popup
        view = WKWebView(frame: CGRect(x: 0, y: 0, width: 1280, height: 800), configuration: configuration)
        super.init()
        view.isInspectable = false
        view.navigationDelegate = self
        view.uiDelegate = self
        view.allowsBackForwardNavigationGestures = false
        titleObservation = view.observe(\.title) { [weak self] _, _ in if let self { self.notify(self.id, "title") } }
    }

    static func allowed(_ url: URL) -> Bool {
        if url.absoluteString == "about:blank" { return true }
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return false }
        return !(url.host ?? "").isEmpty && url.user == nil && url.password == nil
    }

    func start(_ completion: @escaping (String) -> Void, _ action: () -> Void) {
        finish("error:Navigation replaced")
        pending = completion
        provisional = false
        token += 1
        let current = token, before = view.url
        action()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self, self.token == current, self.pending != nil, !self.provisional, self.view.url != before else { return }
            self.finish("ok:")
            self.notify(self.id, "finished")
        }
    }

    func finish(_ result: String) {
        let completion = pending
        pending = nil
        completion?(result)
    }

    func shutdown() {
        finish("error:Browser tab closed")
        titleObservation = nil
        view.stopLoading()
        view.navigationDelegate = nil
        view.uiDelegate = nil
        view.removeFromSuperview()
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard action.targetFrame?.isMainFrame == false || action.request.url.map(Self.allowed) == true else {
            decisionHandler(.cancel)
            finish("error:Navigation blocked: only HTTP(S) or about:blank without credentials")
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) { provisional = true; notify(id, "started") }
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { finish("ok:"); notify(id, "finished") }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { finish("error:\(error.localizedDescription)") }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) { finish("error:\(error.localizedDescription)") }
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        finish("error:Browser renderer exited")
        notify(id, "gone")
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let child = popup(id, configuration) { return child }
        notify(id, "dialog:pop-up blocked (tab limit)")
        return nil
    }
    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping () -> Void) {
        ask(message, confirm: false, field: nil) { _, _ in
            self.notify(self.id, "dialog:alert \"\(message.prefix(200))\" -> dismissed")
            completionHandler()
        }
    }
    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (Bool) -> Void) {
        ask(message, confirm: true, field: nil) { ok, _ in
            self.notify(self.id, "dialog:confirm \"\(message.prefix(200))\" -> \(ok ? "accepted" : "dismissed")")
            completionHandler(ok)
        }
    }
    func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (String?) -> Void) {
        ask(prompt, confirm: true, field: defaultText ?? "") { ok, text in
            self.notify(self.id, "dialog:prompt \"\(prompt.prefix(200))\" -> \(ok ? "answered" : "dismissed")")
            completionHandler(ok ? text : nil)
        }
    }

    /// While the user holds Take over, the site's dialog shows over the app for them to answer; otherwise it's declined.
    private func ask(_ message: String, confirm: Bool, field: String?, done: @escaping (Bool, String?) -> Void) {
        guard controlled, let top = Self.topController() else { return done(false, nil) }
        let alert = UIAlertController(title: webViewHost, message: message, preferredStyle: .alert)
        notify(id, "dialog-open")
        let done: (Bool, String?) -> Void = { ok, text in self.notify(self.id, "dialog-closed"); done(ok, text) }
        if let field { alert.addTextField { $0.text = field } }
        if confirm { alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in done(false, nil) }) }
        alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in done(true, alert.textFields?.first?.text) })
        top.present(alert, animated: true)
    }

    private var webViewHost: String? { view.url?.host }

    private static func topController() -> UIViewController? {
        let window = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows).first { $0.isKeyWindow }
        var top = window?.rootViewController
        while let next = top?.presentedViewController { top = next }
        return top
    }
}

private enum Uuid {
    static func next() -> String { UUID().uuidString.lowercased() }
}
