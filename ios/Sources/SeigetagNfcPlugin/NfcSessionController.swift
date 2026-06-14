import Capacitor
import CoreNFC
import Foundation

final class NfcSessionController: NSObject, NFCTagReaderSessionDelegate {
    protocol Host: AnyObject {
        func notifyTagDiscovered(_ event: [String: Any])
        func notifyDiagnostic(level: String, message: String)
    }

    private enum SessionPhase {
        case idle
        case enabling
        case listening
        case discovering
        case stopping
    }

    private enum ConnectedFamily {
        case none
        case nfcA
        case nfcV
    }

    private weak var host: Host?
    private let sessionQueue = DispatchQueue(label: "com.seigetag.nfc.session")
    private let lock = NSLock()

    private var tagSession: NFCTagReaderSession?
    private var connectedFamily: ConnectedFamily = .none
    private var connectedNdefTag: NFCNDEFTag?
    private var connectedTagId: [UInt8] = []
    private var lastNotifiedTagId: [UInt8] = []
    private var pendingStartCall: CAPPluginCall?
    private var pendingStopCalls: [CAPPluginCall] = []
    private var sessionPhase: SessionPhase = .idle
    private var sessionEpoch = 0
    private var stopCleanupScheduled = false

    init(host: Host) {
        self.host = host
    }

    func isSupported(_ call: CAPPluginCall) {
        #if targetEnvironment(simulator)
        call.resolve(["supported": false, "enabled": false])
        #else
        let supported = NFCTagReaderSession.readingAvailable
        call.resolve(["supported": supported, "enabled": supported])
        #endif
    }

    func getStatus(_ call: CAPPluginCall) {
        #if targetEnvironment(simulator)
        call.resolve(["status": "NO_NFC"])
        #else
        if NFCTagReaderSession.readingAvailable {
            call.resolve(["status": "NFC_OK"])
        } else {
            call.resolve(["status": "NO_NFC"])
        }
        #endif
    }

    func startSession(_ call: CAPPluginCall) {
        #if targetEnvironment(simulator)
        call.reject("NFC is not available in the simulator")
        return
        #endif

        guard NFCTagReaderSession.readingAvailable else {
            call.reject("NFC tag reading is not available on this device")
            return
        }

        lock.lock()
        guard sessionPhase == .idle else {
            lock.unlock()
            call.reject("NFC session is already active")
            return
        }
        sessionPhase = .enabling
        closeConnectedTagLocked()
        lastNotifiedTagId = []
        lock.unlock()

        pendingStartCall = call
        DispatchQueue.main.async {
            let message = call.getString("alertMessage") ?? "Hold a tag near your iPhone."
            self.tagSession = NFCTagReaderSession(
                pollingOption: [.iso14443, .iso15693],
                delegate: self,
                queue: nil
            )
            self.tagSession?.alertMessage = message
            self.tagSession?.begin()
        }
    }

    func stopSession(_ call: CAPPluginCall) {
        lock.lock()
        sessionEpoch += 1
        pendingStopCalls.append(call)
        if sessionPhase == .idle {
            lock.unlock()
            resolvePendingStopCalls(cancelled: false)
            return
        }
        sessionPhase = .stopping
        let shouldSchedule = !stopCleanupScheduled
        stopCleanupScheduled = true
        lock.unlock()

        guard shouldSchedule else {
            return
        }

        sessionQueue.async {
            self.awaitDiscoveryIdle()
            DispatchQueue.main.async {
                self.host?.notifyDiagnostic(level: "info", message: "Invalidating reader session")
                self.tagSession?.invalidate()
                self.tagSession = nil
                self.sessionQueue.async {
                    self.lock.lock()
                    self.closeConnectedTagLocked()
                    self.lastNotifiedTagId = []
                    self.sessionPhase = .idle
                    self.stopCleanupScheduled = false
                    self.host?.notifyDiagnostic(level: "info", message: "Link closed")
                    self.lock.unlock()
                    self.resolvePendingStopCalls(cancelled: false)
                }
            }
        }
    }

    func prepareForNextTag(_ call: CAPPluginCall) {
        sessionQueue.async {
            self.awaitDiscoveryIdle()
            self.lock.lock()
            defer { self.lock.unlock() }
            guard self.sessionPhase == .listening else {
                call.reject("NFC session is not listening")
                return
            }
            self.closeConnectedTagLocked()
            self.lastNotifiedTagId = []
            self.host?.notifyDiagnostic(level: "info", message: "Ready for next tag")
            call.resolve()
        }
    }

    func writeNdef(_ call: CAPPluginCall) {
        lock.lock()
        guard isSessionLiveLocked() else {
            lock.unlock()
            call.reject("NFC session is not active")
            return
        }
        guard connectedNdefTag != nil else {
            lock.unlock()
            call.reject("No NDEF-capable tag connected")
            return
        }
        let ndefTag = connectedNdefTag
        lock.unlock()

        guard let records = call.getArray("records") as? [[String: Any]] else {
            call.reject("records is required")
            return
        }

        do {
            let message = try NdefJsonBridge.messageFromJson(records)
            host?.notifyDiagnostic(
                level: "info",
                message: "Writing NDEF (\(message.records.count) record\(message.records.count == 1 ? "" : "s"))…"
            )
            ndefTag?.writeNDEF(message) { error in
                if let error {
                    call.reject("NDEF write failed", nil, error)
                    return
                }
                call.resolve()
            }
        } catch {
            call.reject("NDEF write failed", nil, error)
        }
    }

    func tagReaderSessionDidBecomeActive(_ session: NFCTagReaderSession) {
        lock.lock()
        sessionPhase = .listening
        lock.unlock()
        host?.notifyDiagnostic(level: "info", message: "Reader session active")
        pendingStartCall?.resolve()
        pendingStartCall = nil
    }

    func tagReaderSession(_ session: NFCTagReaderSession, didInvalidateWithError error: Error) {
        lock.lock()
        closeConnectedTagLocked()
        tagSession = nil
        sessionPhase = .idle
        stopCleanupScheduled = false
        lock.unlock()
        if let call = pendingStartCall {
            call.reject("NFC session failed", nil, error)
            pendingStartCall = nil
        }
        resolvePendingStopCalls(cancelled: false)
    }

    func cancelStopSession(_ call: CAPPluginCall) {
        call.resolve(["cancelled": false])
    }

    func tagReaderSession(_ session: NFCTagReaderSession, didDetect tags: [NFCTag]) {
        lock.lock()
        guard sessionPhase == .listening else {
            lock.unlock()
            return
        }
        lock.unlock()

        if tags.count > 1 {
            session.invalidate(errorMessage: "More than one tag detected.")
            return
        }

        guard let firstTag = tags.first else {
            return
        }

        session.connect(to: firstTag) { [weak self] error in
            guard let self else {
                return
            }
            if let error {
                self.host?.notifyDiagnostic(level: "error", message: error.localizedDescription)
                return
            }
            self.lock.lock()
            let listening = self.sessionPhase == .listening
            self.lock.unlock()
            guard listening else {
                return
            }
            self.handleConnectedTag(firstTag)
        }
    }

    private func handleConnectedTag(_ tag: NFCTag) {
        let tagId = tagIdentifier(for: tag)
        guard !tagId.isEmpty else {
            host?.notifyDiagnostic(level: "error", message: "Tag has no identifier")
            return
        }

        lock.lock()
        if !connectedTagId.isEmpty && connectedTagId == tagId {
            host?.notifyDiagnostic(level: "info", message: "Tag still in field")
            lock.unlock()
            return
        }
        closeConnectedTagLocked()
        connectedTagId = tagId
        lock.unlock()

        guard let resolved = resolveNdefTag(from: tag) else {
            host?.notifyDiagnostic(level: "error", message: "Tag does not support NDEF")
            return
        }

        readNdef(from: resolved.ndefTag, tagId: tagId, family: resolved.family)
    }

    private func resolveNdefTag(from tag: NFCTag) -> (ndefTag: NFCNDEFTag, family: String)? {
        switch tag {
        case .miFare(let miFareTag):
            return (miFareTag, "nfc-a")
        case .iso7816(let iso7816Tag):
            return (iso7816Tag, "nfc-a")
        case .iso15693(let iso15693Tag):
            if let ndefTag = iso15693Tag as? NFCNDEFTag {
                return (ndefTag, "nfc-v")
            }
            return nil
        default:
            return nil
        }
    }

    private func readNdef(from ndefTag: NFCNDEFTag, tagId: [UInt8], family: String) {
        lock.lock()
        let discoveryEpoch = sessionEpoch
        guard beginDiscoveringLocked() else {
            lock.unlock()
            return
        }
        connectedFamily = family == "nfc-v" ? .nfcV : .nfcA
        connectedNdefTag = ndefTag
        lock.unlock()

        host?.notifyDiagnostic(level: "info", message: "Tag in field — reading NDEF")
        let startedAt = DispatchTime.now()

        ndefTag.readNDEF { [weak self] message, error in
            guard let self else {
                return
            }
            defer { self.endDiscoveringAsync() }

            let elapsedMs =
                Int((DispatchTime.now().uptimeNanoseconds - startedAt.uptimeNanoseconds) / 1_000_000)

            var event: [String: Any] = [
                "id": tagId.map { Int($0) },
                "family": family,
            ]

            if let error {
                self.host?.notifyDiagnostic(
                    level: "error",
                    message: "NDEF read failed: \(error.localizedDescription)"
                )
                event["ndefMessage"] = []
            } else {
                self.host?.notifyDiagnostic(
                    level: "info",
                    message: "NDEF read (\(elapsedMs) ms)"
                )
                event["ndefMessage"] = NdefJsonBridge.recordsToJson(message)
            }

            self.lock.lock()
            defer { self.lock.unlock() }
            guard self.canEmit(forEpoch: discoveryEpoch) else {
                self.closeConnectedTagLocked()
                return
            }
            self.emitTagDiscovered(event, tagId: tagId)
        }
    }

    private func tagIdentifier(for tag: NFCTag) -> [UInt8] {
        switch tag {
        case .iso15693(let isoTag):
            return Array(isoTag.identifier)
        case .miFare(let miFareTag):
            return Array(miFareTag.identifier)
        case .iso7816(let iso7816Tag):
            return Array(iso7816Tag.identifier)
        case .feliCa(let feliCaTag):
            return Array(feliCaTag.currentIDm)
        @unknown default:
            return []
        }
    }

    private func isSessionLiveLocked() -> Bool {
        sessionPhase == .listening || sessionPhase == .discovering
    }

    private func canEmit(forEpoch discoveryEpoch: Int) -> Bool {
        discoveryEpoch == sessionEpoch && sessionPhase == .listening
    }

    @discardableResult
    private func beginDiscoveringLocked() -> Bool {
        guard sessionPhase == .listening else {
            return false
        }
        sessionPhase = .discovering
        return true
    }

    private func endDiscoveringAsync() {
        lock.lock()
        if sessionPhase == .discovering {
            sessionPhase = .listening
        }
        lock.unlock()
    }

    private func awaitDiscoveryIdle() {
        for _ in 0..<200 {
            lock.lock()
            let discovering = sessionPhase == .discovering
            lock.unlock()
            if !discovering {
                return
            }
            Thread.sleep(forTimeInterval: 0.05)
        }
    }

    private func resolvePendingStopCalls(cancelled: Bool) {
        let calls = pendingStopCalls
        pendingStopCalls = []
        for call in calls {
            call.resolve(["cancelled": cancelled])
        }
    }

    private func emitTagDiscovered(_ event: [String: Any], tagId: [UInt8]) {
        guard sessionPhase == .listening else {
            return
        }
        if !lastNotifiedTagId.isEmpty && lastNotifiedTagId == tagId {
            return
        }
        lastNotifiedTagId = tagId
        host?.notifyTagDiscovered(event)
    }

    private func closeConnectedTagLocked() {
        connectedFamily = .none
        connectedNdefTag = nil
        connectedTagId = []
    }
}
