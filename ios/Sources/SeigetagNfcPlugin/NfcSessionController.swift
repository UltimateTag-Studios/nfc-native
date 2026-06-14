import Capacitor
import CoreNFC
import Foundation

/** NDEF-only session for NFC-A and NFC-V tags (Core NFC reader sheet). */
final class NfcSessionController {
    private let state: NfcSessionState
    private let tagDiscovery: NfcTagDiscovery
    private let sessionStop: NfcSessionStop
    private let readerSession: NfcReaderSession

    init(host: NfcSessionHost) {
        state = NfcSessionState()
        tagDiscovery = NfcTagDiscovery(state: state, host: host)

        var readerSessionRef: NfcReaderSession!
        sessionStop = NfcSessionStop(state: state, host: host) {
            readerSessionRef.invalidateTagSession()
        }
        readerSessionRef = NfcReaderSession(
            state: state,
            host: host,
            tagDiscovery: tagDiscovery,
            sessionStop: sessionStop
        )
        readerSession = readerSessionRef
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
        readerSession.startSession(call)
    }

    func stopSession(_ call: CAPPluginCall) {
        sessionStop.stopSession(call)
    }

    /// Android-only API — iOS has no tag-removal drain; always resolves cancelled: false.
    func cancelStopSession(_ call: CAPPluginCall) {
        call.resolve(["cancelled": false])
    }

    func prepareForNextTag(_ call: CAPPluginCall) {
        readerSession.prepareForNextTag(call)
    }

    func writeNdef(_ call: CAPPluginCall) {
        readerSession.writeNdef(call)
    }
}
