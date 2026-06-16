import Foundation

protocol NfcSessionHost: AnyObject {
    func notifyTagDiscovered(_ event: [String: Any])
    func notifyDiagnostic(level: String, message: String, kind: String)
}
