package com.seigetag.plugins.nfc;

import android.nfc.NdefMessage;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcV;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;

/** Tag discovery, NDEF read, and tagDiscovered events. */
final class NfcTagDiscovery {

    private final NfcSessionState state;
    private final NfcSessionHost host;
    private final NfcTagRemovalDrain tagRemovalDrain;

    NfcTagDiscovery(
        NfcSessionState state, NfcSessionHost host, NfcTagRemovalDrain tagRemovalDrain) {
        this.state = state;
        this.host = host;
        this.tagRemovalDrain = tagRemovalDrain;
    }

    void handleTagDiscovered(Tag tag) {
        byte[] tagId = tag.getId();

        state.lock.lock();
        try {
            if (state.draining) {
                tagRemovalDrain.resetConsecutiveAbsentPolls();
                if (tagId != null && tagId.length > 0) {
                    state.connectedRawTag = tag;
                    state.connectedTagId = tagId.clone();
                }
                return;
            }
            if (state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                return;
            }
        } finally {
            state.lock.unlock();
        }

        if (tagId == null || tagId.length == 0) {
            return;
        }

        boolean isNfcV = NfcV.get(tag) != null;
        Ndef ndef = Ndef.get(tag);
        NdefFormatable formatable = NdefFormatable.get(tag);

        state.lock.lock();
        try {
            if (state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                return;
            }
            if (state.connectedTagId != null && Arrays.equals(state.connectedTagId, tagId)) {
                state.connectedRawTag = tag;
                emitDiagnostic("info", NfcDiagnosticMessages.TAG_REENTERED_FIELD, "tag");
                return;
            }
            state.closeConnectedTag();
        } finally {
            state.lock.unlock();
        }

        if (ndef != null) {
            connectNdefTag(ndef, tag, tagId, isNfcV ? "nfc-v" : "nfc-a");
            return;
        }

        if (formatable != null) {
            connectFormatableTag(tag, tagId, isNfcV ? "nfc-v" : "nfc-a");
            return;
        }

        emitDiagnostic("error", NfcDiagnosticMessages.TAG_DOES_NOT_SUPPORT_NDEF, "tag");
    }

    private void connectNdefTag(Ndef ndef, Tag tag, byte[] tagId, String family) {
        state.lock.lock();
        final int discoveryEpoch = state.sessionEpoch;
        if (!state.beginDiscoveringLocked()) {
            state.lock.unlock();
            return;
        }
        state.lock.unlock();

        long startedAt = System.currentTimeMillis();

        try {
            ndef.connect();
            NdefMessage message = ndef.getNdefMessage();
            long elapsedMs = System.currentTimeMillis() - startedAt;
            emitDiagnostic("info", NfcDiagnosticMessages.ndefReadElapsed(elapsedMs), "io");

            state.lock.lock();
            try {
                if (state.draining) {
                    try {
                        ndef.close();
                    } catch (Exception ignored) {
                    }
                    state.endDiscoveringLocked();
                    return;
                }
                state.connectedNdef = ndef;
                state.connectedRawTag = tag;
                state.connectedFamily =
                    "nfc-v".equals(family)
                        ? NfcSessionState.ConnectedFamily.NFC_V
                        : NfcSessionState.ConnectedFamily.NFC_A;
                state.connectedTagId = tagId.clone();
                state.endDiscoveringLocked();
                if (state.canEmitForEpochLocked(discoveryEpoch)) {
                    emitTagDiscovered(tagId, family, NdefJsonBridge.recordsToJson(message));
                }
            } finally {
                state.lock.unlock();
            }
        } catch (Exception ex) {
            state.lock.lock();
            try {
                state.closeConnectedTag();
                state.endDiscoveringLocked();
            } finally {
                state.lock.unlock();
            }
            emitDiagnostic("error", NfcDiagnosticMessages.ndefReadFailed(ex.getMessage()), "io");
        }
    }

    private void connectFormatableTag(Tag tag, byte[] tagId, String family) {
        state.lock.lock();
        final int discoveryEpoch = state.sessionEpoch;
        if (!state.beginDiscoveringLocked()) {
            state.lock.unlock();
            return;
        }
        try {
            state.connectedNdef = null;
            state.connectedRawTag = tag;
            state.connectedFamily =
                "nfc-v".equals(family)
                    ? NfcSessionState.ConnectedFamily.NFC_V
                    : NfcSessionState.ConnectedFamily.NFC_A;
            state.connectedTagId = tagId.clone();
            state.endDiscoveringLocked();
            if (state.canEmitForEpochLocked(discoveryEpoch)) {
                emitTagDiscovered(tagId, family, new JSArray());
            }
        } finally {
            state.lock.unlock();
        }
    }

    private void emitTagDiscovered(byte[] tagId, String family, JSArray ndefMessage) {
        JSObject event = new JSObject();
        event.put("id", bytesToJsArray(tagId));
        event.put("family", family);
        if (ndefMessage != null) {
            event.put("ndefMessage", ndefMessage);
        }
        emitTagDiscoveredEvent(event, tagId);
    }

    private void emitTagDiscoveredEvent(JSObject event, byte[] tagId) {
        state.lock.lock();
        try {
            if (state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                return;
            }
            if (state.lastNotifiedTagId != null
                && Arrays.equals(state.lastNotifiedTagId, tagId)) {
                return;
            }
            state.lastNotifiedTagId = tagId.clone();
        } finally {
            state.lock.unlock();
        }
        host.notifyTagDiscovered(event);
    }

    private static JSArray bytesToJsArray(byte[] bytes) {
        JSArray array = new JSArray();
        if (bytes == null) {
            return array;
        }
        for (byte value : bytes) {
            array.put(value & 0xff);
        }
        return array;
    }

    private void emitDiagnostic(String level, String message, String kind) {
        host.notifyDiagnostic(level, message, kind);
    }
}
