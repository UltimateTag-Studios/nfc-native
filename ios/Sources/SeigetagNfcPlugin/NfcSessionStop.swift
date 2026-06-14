import Capacitor
import Foundation

/** Native session teardown — stop calls and sheet invalidation. iOS ignores waitForTagRemoval. */
final class NfcSessionStop {
    private weak var host: NfcSessionHost?
    private let state: NfcSessionState
    private let invalidateTagSession: () -> Void

    init(
        state: NfcSessionState,
        host: NfcSessionHost,
        invalidateTagSession: @escaping () -> Void
    ) {
        self.state = state
        self.host = host
        self.invalidateTagSession = invalidateTagSession
    }

    func stopSession(_ call: CAPPluginCall) {
        _ = call.getBool("waitForTagRemoval") ?? false

        state.lock.lock()
        state.sessionEpoch += 1
        state.pendingStopCalls.append(call)
        if state.sessionPhase == .idle {
            state.lock.unlock()
            resolvePendingStopCalls(cancelled: false)
            return
        }
        state.sessionPhase = .stopping
        let shouldSchedule = !state.stopCleanupScheduled
        state.stopCleanupScheduled = true
        state.lock.unlock()

        guard shouldSchedule else {
            return
        }

        state.sessionQueue.async {
            self.awaitDiscoveryIdle()
            DispatchQueue.main.async {
                self.invalidateTagSession()
                self.state.sessionQueue.async {
                    self.state.lock.lock()
                    self.state.closeConnectedTag()
                    self.state.lastNotifiedTagId = []
                    self.state.sessionPhase = .idle
                    self.state.stopCleanupScheduled = false
                    self.state.lock.unlock()
                    self.resolvePendingStopCalls(cancelled: false)
                }
            }
        }
    }

    func resolvePendingStopCallsFromInvalidate(cancelled: Bool) {
        resolvePendingStopCalls(cancelled: cancelled)
    }

    func awaitDiscoveryIdle() {
        for _ in 0..<200 {
            state.lock.lock()
            let discovering = state.sessionPhase == .discovering
            state.lock.unlock()
            if !discovering {
                return
            }
            Thread.sleep(forTimeInterval: 0.05)
        }
    }

    private func resolvePendingStopCalls(cancelled: Bool) {
        state.lock.lock()
        let calls = state.pendingStopCalls
        state.pendingStopCalls = []
        state.lock.unlock()
        for call in calls {
            call.resolve(["cancelled": cancelled])
        }
    }
}
