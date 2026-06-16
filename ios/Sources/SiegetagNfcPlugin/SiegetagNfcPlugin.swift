import Capacitor
import Foundation
import UIKit

@objc(SiegetagNfcPlugin)
public class SiegetagNfcPlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "SiegetagNfcPlugin"
    public let jsName = "SiegetagNfc"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "isSupported", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "getStatus", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "showSettings", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "startSession", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "stopSession", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "cancelStopSession", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "prepareForNextTag", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "writeNdef", returnType: CAPPluginReturnPromise),
    ]

    private var controller: NfcSessionController?

    public override func load() {
        controller = NfcSessionController(host: self)
    }

    @objc public func isSupported(_ call: CAPPluginCall) {
        controller?.isSupported(call)
    }

    @objc public func getStatus(_ call: CAPPluginCall) {
        controller?.getStatus(call)
    }

    @objc public func showSettings(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            if let url = URL(string: UIApplication.openSettingsURLString) {
                UIApplication.shared.open(url)
            }
            call.resolve()
        }
    }

    @objc public func startSession(_ call: CAPPluginCall) {
        controller?.startSession(call)
    }

    @objc public func stopSession(_ call: CAPPluginCall) {
        controller?.stopSession(call)
    }

    @objc public func cancelStopSession(_ call: CAPPluginCall) {
        controller?.cancelStopSession(call)
    }

    @objc public func prepareForNextTag(_ call: CAPPluginCall) {
        controller?.prepareForNextTag(call)
    }

    @objc public func writeNdef(_ call: CAPPluginCall) {
        controller?.writeNdef(call)
    }
}

extension SiegetagNfcPlugin: NfcSessionHost {
    func notifyTagDiscovered(_ event: [String: Any]) {
        notifyListeners("tagDiscovered", data: event)
    }

    func notifyDiagnostic(level: String, message: String, kind: String) {
        notifyListeners("sessionDiagnostic", data: ["level": level, "message": message, "kind": kind])
    }
}
