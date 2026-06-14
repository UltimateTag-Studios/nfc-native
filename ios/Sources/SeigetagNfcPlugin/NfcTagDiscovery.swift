import Capacitor
import CoreNFC
import Foundation

/** Tag discovery, NDEF read, and tagDiscovered events. */
final class NfcTagDiscovery {
    private weak var host: NfcSessionHost?
    private let state: NfcSessionState

    init(state: NfcSessionState, host: NfcSessionHost) {
        self.state = state
        self.host = host
    }

    func handleConnectedTag(_ tag: NFCTag) {
        let tagId = tagIdentifier(for: tag)
        guard !tagId.isEmpty else {
            host?.notifyDiagnostic(
                level: "error",
                message: NfcDiagnosticMessages.tagHasNoIdentifier,
                kind: "tag"
            )
            return
        }

        state.lock.lock()
        if !state.connectedTagId.isEmpty && state.connectedTagId == tagId {
            host?.notifyDiagnostic(
                level: "info",
                message: NfcDiagnosticMessages.tagReenteredField,
                kind: "tag"
            )
            state.lock.unlock()
            return
        }
        state.closeConnectedTag()
        state.connectedTagId = tagId
        state.lock.unlock()

        guard let resolved = resolveNdefTag(from: tag) else {
            host?.notifyDiagnostic(
                level: "error",
                message: NfcDiagnosticMessages.tagDoesNotSupportNdef,
                kind: "tag"
            )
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
        state.lock.lock()
        let discoveryEpoch = state.sessionEpoch
        guard state.beginDiscoveringLocked() else {
            state.lock.unlock()
            return
        }
        state.connectedFamily = family == "nfc-v" ? .nfcV : .nfcA
        state.connectedNdefTag = ndefTag
        state.lock.unlock()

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
                    message: NfcDiagnosticMessages.ndefReadFailed(error.localizedDescription),
                    kind: "io"
                )
                event["ndefMessage"] = []
            } else {
                self.host?.notifyDiagnostic(
                    level: "info",
                    message: NfcDiagnosticMessages.ndefReadElapsed(elapsedMs),
                    kind: "io"
                )
                event["ndefMessage"] = NdefJsonBridge.recordsToJson(message)
            }

            self.state.lock.lock()
            defer { self.state.lock.unlock() }
            guard self.state.canEmit(forEpoch: discoveryEpoch) else {
                self.state.closeConnectedTag()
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

    private func endDiscoveringAsync() {
        state.lock.lock()
        state.endDiscoveringLocked()
        state.lock.unlock()
    }

    private func emitTagDiscovered(_ event: [String: Any], tagId: [UInt8]) {
        guard state.sessionPhase == .listening else {
            return
        }
        if !state.lastNotifiedTagId.isEmpty && state.lastNotifiedTagId == tagId {
            return
        }
        state.lastNotifiedTagId = tagId
        host?.notifyTagDiscovered(event)
    }
}
