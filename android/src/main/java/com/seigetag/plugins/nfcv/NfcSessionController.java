package com.seigetag.plugins.nfcv;

import android.app.Activity;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcV;
import android.os.Bundle;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.ReentrantLock;

/** NDEF-only session for NFC-A and NFC-V tags (Android reader mode). */
final class NfcSessionController implements NfcAdapter.ReaderCallback {

    interface Host {
        Activity getActivity();

        void resolveOnUiThread(PluginCall call);

        void rejectOnUiThread(PluginCall call, String message, Exception ex);

        void notifyTagDiscovered(JSObject event);

        void notifyDiagnostic(String level, String message);
    }

    private static final int READER_FLAGS =
        NfcAdapter.FLAG_READER_NFC_A
            | NfcAdapter.FLAG_READER_NFC_V
            | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS;

    private enum SessionPhase {
        IDLE,
        ENABLING,
        LISTENING,
        DISCOVERING,
        STOPPING
    }

    private enum ConnectedFamily {
        NONE,
        NFC_V,
        NFC_A
    }

    private final Host host;
    private final NfcAdapter nfcAdapter;
    private final ExecutorService nfcExecutor;
    private final ReentrantLock lock = new ReentrantLock();

    private ConnectedFamily connectedFamily = ConnectedFamily.NONE;
    private Ndef connectedNdef;
    private Tag connectedRawTag;
    private byte[] connectedTagId;
    private byte[] lastNotifiedTagId;
    private SessionPhase sessionPhase = SessionPhase.IDLE;
    private int sessionEpoch = 0;
    private boolean stopCleanupScheduled = false;
    private final List<PluginCall> pendingStopCalls = new ArrayList<>();

    NfcSessionController(Host host, NfcAdapter nfcAdapter, ExecutorService nfcExecutor) {
        this.host = host;
        this.nfcAdapter = nfcAdapter;
        this.nfcExecutor = nfcExecutor;
    }

    void isSupported(PluginCall call) {
        JSObject result = new JSObject();
        boolean supported = nfcAdapter != null;
        result.put("supported", supported);
        result.put("enabled", supported && nfcAdapter.isEnabled());
        call.resolve(result);
    }

    void getStatus(PluginCall call) {
        JSObject result = new JSObject();
        if (nfcAdapter == null) {
            result.put("status", "NO_NFC");
        } else if (!nfcAdapter.isEnabled()) {
            result.put("status", "NFC_DISABLED");
        } else {
            result.put("status", "NFC_OK");
        }
        call.resolve(result);
    }

    void startSession(PluginCall call) {
        if (nfcAdapter == null) {
            call.reject("NFC hardware not available");
            return;
        }
        if (!nfcAdapter.isEnabled()) {
            call.reject("NFC is disabled");
            return;
        }
        if (host.getActivity() == null) {
            call.reject("Activity is not available");
            return;
        }

        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 0);

        nfcExecutor.execute(
            () -> {
                lock.lock();
                try {
                    if (sessionPhase != SessionPhase.IDLE) {
                        call.reject("NFC session is already active");
                        return;
                    }
                    sessionPhase = SessionPhase.ENABLING;
                    closeConnectedTagInternal();
                    lastNotifiedTagId = null;
                } finally {
                    lock.unlock();
                }

                host.getActivity()
                    .runOnUiThread(
                        () -> {
                            try {
                                nfcAdapter.enableReaderMode(
                                    host.getActivity(), this, READER_FLAGS, extras);
                                lock.lock();
                                try {
                                    sessionPhase = SessionPhase.LISTENING;
                                } finally {
                                    lock.unlock();
                                }
                                emitDiagnostic("info", "Reader mode enabled");
                                call.resolve();
                            } catch (Exception ex) {
                                lock.lock();
                                try {
                                    sessionPhase = SessionPhase.IDLE;
                                } finally {
                                    lock.unlock();
                                }
                                call.reject("Failed to start NFC session", ex);
                            }
                        });
            });
    }

    void stopSession(PluginCall call) {
        lock.lock();
        try {
            sessionEpoch++;
            pendingStopCalls.add(call);
            if (sessionPhase == SessionPhase.IDLE) {
                resolvePendingStopCalls();
                return;
            }
            sessionPhase = SessionPhase.STOPPING;
            if (stopCleanupScheduled) {
                return;
            }
            stopCleanupScheduled = true;
        } finally {
            lock.unlock();
        }

        nfcExecutor.execute(this::runStopCleanup);
    }

    void writeNdef(PluginCall call) {
        JSArray records = call.getArray("records");
        boolean allowFormat = call.getBoolean("allowFormat", true);
        if (records == null || records.length() == 0) {
            call.reject("records is required");
            return;
        }

        nfcExecutor.execute(
            () -> {
                lock.lock();
                if (!isSessionLiveLocked()) {
                    lock.unlock();
                    call.reject("NFC session is not active");
                    return;
                }
                if (connectedTagId == null) {
                    lock.unlock();
                    call.reject("No NDEF-capable tag connected");
                    return;
                }
                Ndef ndef = connectedNdef;
                Tag rawTag = connectedRawTag;
                lock.unlock();

                try {
                    NdefMessage message = NfcANdefHelper.messageFromJson(records);
                    if (ndef != null) {
                        if (!ndef.isConnected()) {
                            ndef.connect();
                        }
                        if (!ndef.isWritable()) {
                            call.reject("Tag is read-only");
                            return;
                        }
                        ndef.writeNdefMessage(message);
                        call.resolve();
                        return;
                    }
                    if (!allowFormat) {
                        call.reject("Tag is not NDEF formatted");
                        return;
                    }
                    if (rawTag == null) {
                        call.reject("No NDEF-capable tag connected");
                        return;
                    }
                    NdefFormatable formatable = NdefFormatable.get(rawTag);
                    if (formatable == null) {
                        call.reject("Tag does not support NDEF formatting");
                        return;
                    }
                    formatable.connect();
                    formatable.format(message);
                    formatable.close();
                    call.resolve();
                } catch (Exception ex) {
                    call.reject("NDEF write failed", ex);
                }
            });
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        lock.lock();
        try {
            if (sessionPhase != SessionPhase.LISTENING) {
                return;
            }
        } finally {
            lock.unlock();
        }
        handleTagDiscovered(tag);
    }

    private void handleTagDiscovered(Tag tag) {
        byte[] tagId = tag.getId();
        if (tagId == null || tagId.length == 0) {
            return;
        }

        boolean isNfcV = NfcV.get(tag) != null;
        Ndef ndef = Ndef.get(tag);
        NdefFormatable formatable = NdefFormatable.get(tag);

        lock.lock();
        try {
            if (sessionPhase != SessionPhase.LISTENING) {
                return;
            }
            if (connectedTagId != null && Arrays.equals(connectedTagId, tagId)) {
                connectedRawTag = tag;
                emitDiagnostic("info", "Tag still in field");
                return;
            }
            closeConnectedTagInternal();
        } finally {
            lock.unlock();
        }

        if (ndef != null) {
            connectNdefTag(ndef, tag, tagId, isNfcV ? "nfc-v" : "nfc-a");
            return;
        }

        if (formatable != null) {
            connectFormatableTag(tag, tagId, isNfcV ? "nfc-v" : "nfc-a");
            return;
        }

        emitDiagnostic("error", "Tag does not support NDEF");
    }

    private void connectNdefTag(Ndef ndef, Tag tag, byte[] tagId, String family) {
        lock.lock();
        final int discoveryEpoch = sessionEpoch;
        if (!beginDiscoveringLocked()) {
            lock.unlock();
            return;
        }
        lock.unlock();

        long startedAt = System.currentTimeMillis();
        emitDiagnostic("info", "Tag in field — reading NDEF");

        try {
            ndef.connect();
            NdefMessage message = ndef.getNdefMessage();
            long elapsedMs = System.currentTimeMillis() - startedAt;
            emitDiagnostic("info", String.format("NDEF read (%d ms)", elapsedMs));

            lock.lock();
            try {
                connectedNdef = ndef;
                connectedRawTag = tag;
                connectedFamily =
                    "nfc-v".equals(family) ? ConnectedFamily.NFC_V : ConnectedFamily.NFC_A;
                connectedTagId = tagId.clone();
                endDiscoveringLocked();
                if (canEmitForEpochLocked(discoveryEpoch)) {
                    emitTagDiscovered(tagId, family, NfcANdefHelper.recordsToJson(message));
                }
            } finally {
                lock.unlock();
            }
        } catch (Exception ex) {
            lock.lock();
            try {
                closeConnectedTagInternal();
                endDiscoveringLocked();
            } finally {
                lock.unlock();
            }
            emitDiagnostic("error", "NDEF read failed: " + ex.getMessage());
        }
    }

    private void connectFormatableTag(Tag tag, byte[] tagId, String family) {
        lock.lock();
        final int discoveryEpoch = sessionEpoch;
        if (!beginDiscoveringLocked()) {
            lock.unlock();
            return;
        }
        try {
            connectedNdef = null;
            connectedRawTag = tag;
            connectedFamily =
                "nfc-v".equals(family) ? ConnectedFamily.NFC_V : ConnectedFamily.NFC_A;
            connectedTagId = tagId.clone();
            endDiscoveringLocked();
            emitDiagnostic("info", "NDEF read (blank tag, 0 ms)");
            if (canEmitForEpochLocked(discoveryEpoch)) {
                emitTagDiscovered(tagId, family, new JSArray());
            }
        } finally {
            lock.unlock();
        }
    }

    private void runStopCleanup() {
        awaitDiscoveryIdle();

        Activity activity = host.getActivity();
        if (activity != null && nfcAdapter != null) {
            activity.runOnUiThread(
                () -> {
                    try {
                        nfcAdapter.disableReaderMode(activity);
                        emitDiagnostic("info", "Reader mode disabled");
                    } catch (Exception ignored) {
                    }
                    nfcExecutor.execute(this::finishStopAfterReaderDisabled);
                });
        } else {
            finishStopAfterReaderDisabled();
        }
    }

    private void finishStopAfterReaderDisabled() {
        lock.lock();
        try {
            closeConnectedTagInternal();
            lastNotifiedTagId = null;
            emitDiagnostic("info", "Link closed");
        } finally {
            lock.unlock();
        }
        finishStopCleanup();
    }

    private void awaitDiscoveryIdle() {
        for (int attempt = 0; attempt < 200; attempt++) {
            lock.lock();
            boolean discovering = sessionPhase == SessionPhase.DISCOVERING;
            lock.unlock();
            if (!discovering) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void finishStopCleanup() {
        lock.lock();
        try {
            sessionPhase = SessionPhase.IDLE;
            stopCleanupScheduled = false;
            resolvePendingStopCalls();
        } finally {
            lock.unlock();
        }
    }

    private void resolvePendingStopCalls() {
        List<PluginCall> calls = new ArrayList<>(pendingStopCalls);
        pendingStopCalls.clear();
        for (PluginCall pending : calls) {
            host.resolveOnUiThread(pending);
        }
    }

    private boolean isSessionLiveLocked() {
        return sessionPhase == SessionPhase.LISTENING
            || sessionPhase == SessionPhase.DISCOVERING;
    }

    private boolean canEmitForEpochLocked(int discoveryEpoch) {
        return discoveryEpoch == sessionEpoch && sessionPhase == SessionPhase.LISTENING;
    }

    private boolean beginDiscoveringLocked() {
        if (sessionPhase != SessionPhase.LISTENING) {
            return false;
        }
        sessionPhase = SessionPhase.DISCOVERING;
        return true;
    }

    private void endDiscoveringLocked() {
        if (sessionPhase == SessionPhase.DISCOVERING) {
            sessionPhase = SessionPhase.LISTENING;
        }
    }

    private void closeConnectedTagInternal() {
        if (connectedNdef != null) {
            try {
                connectedNdef.close();
            } catch (IOException ignored) {
            }
        }
        connectedNdef = null;
        connectedRawTag = null;
        connectedFamily = ConnectedFamily.NONE;
        connectedTagId = null;
    }

    private void emitDiagnostic(String level, String message) {
        host.notifyDiagnostic(level, message);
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
        lock.lock();
        try {
            if (sessionPhase != SessionPhase.LISTENING) {
                return;
            }
            if (lastNotifiedTagId != null && Arrays.equals(lastNotifiedTagId, tagId)) {
                return;
            }
            lastNotifiedTagId = tagId.clone();
        } finally {
            lock.unlock();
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
}
