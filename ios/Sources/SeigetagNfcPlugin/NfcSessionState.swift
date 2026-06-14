import Capacitor
import CoreNFC
import Foundation

/** Shared mutable NFC session state — all fields guarded by lock. */
final class NfcSessionState {
    enum SessionPhase {
        case idle
        case enabling
        case listening
        case discovering
        case stopping
    }

    enum ConnectedFamily {
        case none
        case nfcA
        case nfcV
    }

    let lock = NSLock()
    let sessionQueue = DispatchQueue(label: "com.seigetag.nfc.session")

    var connectedFamily: ConnectedFamily = .none
    var connectedNdefTag: NFCNDEFTag?
    var connectedTagId: [UInt8] = []
    var lastNotifiedTagId: [UInt8] = []
    var pendingStopCalls: [CAPPluginCall] = []
    var sessionPhase: SessionPhase = .idle
    var sessionEpoch = 0
    var stopCleanupScheduled = false

    func closeConnectedTag() {
        connectedFamily = .none
        connectedNdefTag = nil
        connectedTagId = []
    }

    func isSessionLiveLocked() -> Bool {
        sessionPhase == .listening || sessionPhase == .discovering
    }

    func canEmit(forEpoch discoveryEpoch: Int) -> Bool {
        discoveryEpoch == sessionEpoch && sessionPhase == .listening
    }

    @discardableResult
    func beginDiscoveringLocked() -> Bool {
        guard sessionPhase == .listening else {
            return false
        }
        sessionPhase = .discovering
        return true
    }

    func endDiscoveringLocked() {
        if sessionPhase == .discovering {
            sessionPhase = .listening
        }
    }
}
