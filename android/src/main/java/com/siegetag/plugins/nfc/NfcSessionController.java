package com.siegetag.plugins.nfc;

import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.util.concurrent.ExecutorService;

/** NDEF-only session for NFC-A and NFC-V tags (Android reader mode). */
final class NfcSessionController implements NfcAdapter.ReaderCallback {

    private final NfcSessionHost host;
    private final NfcAdapter nfcAdapter;
    private final ExecutorService nfcExecutor;

    private final NfcSessionState state;
    private final NfcForegroundDispatch foregroundDispatch;
    private final NfcTagRemovalDrain tagRemovalDrain;
    private final NfcSessionStop sessionStop;
    private final NfcTagDiscovery tagDiscovery;
    private final NfcReaderMode readerMode;

    NfcSessionController(
        NfcSessionHost host, NfcAdapter nfcAdapter, ExecutorService nfcExecutor) {
        this.host = host;
        this.nfcAdapter = nfcAdapter;
        this.nfcExecutor = nfcExecutor;

        state = new NfcSessionState();
        foregroundDispatch = new NfcForegroundDispatch(state, nfcAdapter);
        NfcSessionStop[] sessionStopRef = new NfcSessionStop[1];
        tagRemovalDrain =
            new NfcTagRemovalDrain(
                state,
                host,
                nfcExecutor,
                () -> sessionStopRef[0].runStopCleanup());
        sessionStop =
            new NfcSessionStop(
                state, host, nfcAdapter, nfcExecutor, foregroundDispatch, tagRemovalDrain);
        sessionStopRef[0] = sessionStop;
        tagDiscovery = new NfcTagDiscovery(state, host, tagRemovalDrain);
        readerMode = new NfcReaderMode(state, host, nfcAdapter, nfcExecutor, sessionStop);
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
        readerMode.startSession(call, this);
    }

    void stopSession(PluginCall call) {
        sessionStop.stopSession(call, this::beginTagRemovalDrain);
    }

    private void beginTagRemovalDrain() {
        sessionStop.awaitDiscoveryIdle();
        tagRemovalDrain.beginDrain();
    }

    void cancelStopSession(PluginCall call) {
        nfcExecutor.execute(
            () -> {
                boolean didCancel;
                state.lock.lock();
                try {
                    if (!state.draining) {
                        didCancel = false;
                    } else {
                        tagRemovalDrain.cancelDrainLocked();
                        didCancel = true;
                    }
                } finally {
                    state.lock.unlock();
                }
                JSObject result = new JSObject();
                result.put("cancelled", didCancel);
                host.resolveOnUiThread(call, result);
            });
    }

    void prepareForNextTag(PluginCall call) {
        readerMode.prepareForNextTag(call);
    }

    boolean handleDispatchIntent(Intent intent) {
        return foregroundDispatch.handleDispatchIntent(intent);
    }

    void onActivityPause() {
        readerMode.onActivityPause();
    }

    void onActivityResume() {
        readerMode.onActivityResume(this);
    }

    void writeNdef(PluginCall call) {
        readerMode.writeNdef(call);
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        nfcExecutor.execute(() -> tagDiscovery.handleTagDiscovered(tag));
    }
}
