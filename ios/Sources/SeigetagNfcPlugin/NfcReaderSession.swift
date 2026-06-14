import Capacitor
import CoreNFC
import Foundation

/** NFCTagReaderSession ownership and delegate callbacks. */
final class NfcReaderSession: NSObject, NFCTagReaderSessionDelegate {
    private weak var host: NfcSessionHost?
    private let state: NfcSessionState
    private let tagDiscovery: NfcTagDiscovery
    private weak var sessionStop: NfcSessionStop?

    private var tagSession: NFCTagReaderSession?
    private var pendingStartCall: CAPPluginCall?

    init(
        state: NfcSessionState,
        host: NfcSessionHost,
        tagDiscovery: NfcTagDiscovery,
        sessionStop: NfcSessionStop
    ) {
        self.state = state
        self.host = host
        self.tagDiscovery = tagDiscovery
        self.sessionStop = sessionStop
        super.init()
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

        state.lock.lock()
        guard state.sessionPhase == .idle else {
            state.lock.unlock()
            call.reject("NFC session is already active")
            return
        }
        state.sessionPhase = .enabling
        state.closeConnectedTag()
        state.lastNotifiedTagId = []
        state.lock.unlock()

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

    func prepareForNextTag(_ call: CAPPluginCall) {
        state.sessionQueue.async {
            self.sessionStop?.awaitDiscoveryIdle()
            self.state.lock.lock()
            defer { self.state.lock.unlock() }
            guard self.state.sessionPhase == .listening else {
                call.reject("NFC session is not listening")
                return
            }
            self.state.closeConnectedTag()
            self.state.lastNotifiedTagId = []
            call.resolve()
        }
    }

    func writeNdef(_ call: CAPPluginCall) {
        state.lock.lock()
        guard state.isSessionLiveLocked() else {
            state.lock.unlock()
            call.reject("NFC session is not active")
            return
        }
        guard state.connectedNdefTag != nil else {
            state.lock.unlock()
            call.reject("No NDEF-capable tag connected")
            return
        }
        let ndefTag = state.connectedNdefTag
        state.lock.unlock()

        guard let records = call.getArray("records") as? [[String: Any]] else {
            call.reject("records is required")
            return
        }

        do {
            let message = try NdefJsonBridge.messageFromJson(records)
            let startedAt = DispatchTime.now()
            ndefTag?.writeNDEF(message) { [weak self] error in
                let elapsedMs = Int(
                    (DispatchTime.now().uptimeNanoseconds - startedAt.uptimeNanoseconds)
                        / 1_000_000
                )
                if let error {
                    self?.host?.notifyDiagnostic(
                        level: "error",
                        message: NfcDiagnosticMessages.ndefWriteFailed(
                            error.localizedDescription
                        ),
                        kind: "io"
                    )
                    call.reject("NDEF write failed", nil, error)
                    return
                }
                self?.host?.notifyDiagnostic(
                    level: "info",
                    message: NfcDiagnosticMessages.ndefWriteElapsed(elapsedMs),
                    kind: "io"
                )
                call.resolve()
            }
        } catch {
            host?.notifyDiagnostic(
                level: "error",
                message: NfcDiagnosticMessages.ndefWriteFailed(error.localizedDescription),
                kind: "io"
            )
            call.reject("NDEF write failed", nil, error)
        }
    }

    func invalidateTagSession() {
        tagSession?.invalidate()
        tagSession = nil
    }

    func tagReaderSessionDidBecomeActive(_ session: NFCTagReaderSession) {
        state.lock.lock()
        state.sessionPhase = .listening
        state.lock.unlock()
        pendingStartCall?.resolve()
        pendingStartCall = nil
    }

    func tagReaderSession(_ session: NFCTagReaderSession, didInvalidateWithError error: Error) {
        state.lock.lock()
        state.closeConnectedTag()
        tagSession = nil
        state.sessionPhase = .idle
        state.stopCleanupScheduled = false
        state.lock.unlock()
        if let call = pendingStartCall {
            call.reject("NFC session failed", nil, error)
            pendingStartCall = nil
        }
        sessionStop?.resolvePendingStopCallsFromInvalidate(cancelled: false)
    }

    func tagReaderSession(_ session: NFCTagReaderSession, didDetect tags: [NFCTag]) {
        state.lock.lock()
        guard state.sessionPhase == .listening else {
            state.lock.unlock()
            return
        }
        state.lock.unlock()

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
                self.host?.notifyDiagnostic(
                    level: "error",
                    message: error.localizedDescription,
                    kind: "tag"
                )
                return
            }
            self.state.lock.lock()
            let listening = self.state.sessionPhase == .listening
            self.state.lock.unlock()
            guard listening else {
                return
            }
            self.tagDiscovery.handleConnectedTag(firstTag)
        }
    }
}
