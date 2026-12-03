import Foundation
import SafariServices

// The containing app registers this per-user Mach service in the shared App Group.
@objc(PassVaultBrowserBroker) protocol PassVaultBrowserBroker {
    func exchange(_ frame: Data, profile: String, reply: @escaping (Data?) -> Void)
}

final class SafariWebExtensionHandler: NSObject, NSExtensionRequestHandling {
    private static let maxEnvelopeBytes = 65_536

    func beginRequest(with context: NSExtensionContext) {
        guard let info = (context.inputItems.first as? NSExtensionItem)?.userInfo,
              let message = info[SFExtensionMessageKey] as? [String: Any],
              let group = Bundle.main.object(forInfoDictionaryKey: "PassVaultAppGroup") as? String,
              FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) != nil,
              let request = try? JSONSerialization.data(withJSONObject: message),
              request.count <= Self.maxEnvelopeBytes else {
            context.cancelRequest(withError: CocoaError(.coderInvalidValue))
            return
        }
        let connection = NSXPCConnection(machServiceName: group + ".broker", options: [])
        let queue = DispatchQueue(label: "PassVault.Safari.exchange")
        var completed = false
        func finish(_ response: Data?) {
            queue.async {
                guard !completed else { return }
                completed = true
                connection.invalidate()
                guard let response, response.count <= Self.maxEnvelopeBytes,
                      let frame = try? JSONSerialization.jsonObject(with: response, options: .fragmentsAllowed) else {
                    context.cancelRequest(withError: CocoaError(.coderReadCorrupt))
                    return
                }
                let item = NSExtensionItem()
                item.userInfo = [SFExtensionMessageKey: frame]
                context.completeRequest(returningItems: [item])
            }
        }
        connection.remoteObjectInterface = NSXPCInterface(with: PassVaultBrowserBroker.self)
        connection.interruptionHandler = { finish(nil) }
        connection.invalidationHandler = { finish(nil) }
        connection.resume()
        var profile = "default"
        if #available(macOS 14, *) {
            profile = (info[SFExtensionProfileKey] as? UUID)?.uuidString ?? "default"
        }
        guard let broker = connection.remoteObjectProxyWithErrorHandler({ _ in finish(nil) }) as? PassVaultBrowserBroker else {
            finish(nil)
            return
        }
        broker.exchange(request, profile: profile, reply: finish)
        queue.asyncAfter(deadline: .now() + 30) { finish(nil) }
    }
}
