import Foundation

/** User-facing NFC session diagnostics (dev log). */
enum NfcDiagnosticMessages {
    static let tagReenteredField = "Tag reentered field"
    static let tagDoesNotSupportNdef = "Tag does not support NDEF"
    static let tagHasNoIdentifier = "Tag has no identifier"

    static func ndefReadElapsed(_ elapsedMs: Int) -> String {
        "NDEF read (\(elapsedMs) ms)"
    }

    static func ndefWriteElapsed(_ elapsedMs: Int) -> String {
        "NDEF write (\(elapsedMs) ms)"
    }

    static func ndefReadFailed(_ message: String) -> String {
        "NDEF read failed · \(message)"
    }

    static func ndefWriteFailed(_ message: String) -> String {
        "NDEF write failed · \(message)"
    }
}
