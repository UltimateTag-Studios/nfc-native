package com.seigetag.plugins.nfc;

/** User-facing NFC session diagnostics (dev log). */
final class NfcDiagnosticMessages {

    static final String WAITING_FOR_TAG_TO_LEAVE = "Waiting for tag leave";
    static final String TAG_STILL_IN_FIELD = "Tag in field";
    static final String TAG_LEFT_FIELD = "Tag left";
    static final String DRAIN_TIMED_OUT = "Drain timed out";
    static final String TAG_REENTERED_FIELD = "Tag reentered field";
    static final String TAG_DOES_NOT_SUPPORT_NDEF = "Tag does not support NDEF";
    static final String FAILED_RESTORE_READER_MODE = "Failed to restore reader mode: ";

    private NfcDiagnosticMessages() {}

    static String tagAbsentPoll(int count, int required) {
        return "Tag absent · poll " + count + "/" + required;
    }

    static String ndefReadElapsed(long elapsedMs) {
        return String.format("NDEF read (%d ms)", elapsedMs);
    }

    static String ndefWriteElapsed(long elapsedMs) {
        return String.format("NDEF write (%d ms)", elapsedMs);
    }

    static String ndefReadFailed(String message) {
        return "NDEF read failed · " + message;
    }

    static String ndefWriteFailed(String message) {
        return "NDEF write failed · " + message;
    }
}
