package com.seigetag.plugins.nfc;

import android.app.Activity;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.os.Bundle;
import android.view.WindowManager;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.util.concurrent.ExecutorService;

/** Reader mode enable/disable, NDEF writes, and activity lifecycle restore. */
final class NfcReaderMode {

    private static final int READER_FLAGS =
        NfcAdapter.FLAG_READER_NFC_A
            | NfcAdapter.FLAG_READER_NFC_V
            | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS;

    private final NfcSessionState state;
    private final NfcSessionHost host;
    private final NfcAdapter nfcAdapter;
    private final ExecutorService nfcExecutor;
    private final NfcSessionStop sessionStop;

    NfcReaderMode(
        NfcSessionState state,
        NfcSessionHost host,
        NfcAdapter nfcAdapter,
        ExecutorService nfcExecutor,
        NfcSessionStop sessionStop) {
        this.state = state;
        this.host = host;
        this.nfcAdapter = nfcAdapter;
        this.nfcExecutor = nfcExecutor;
        this.sessionStop = sessionStop;
    }

    void startSession(PluginCall call, NfcAdapter.ReaderCallback readerCallback) {
        call.setKeepAlive(true);
        if (nfcAdapter == null) {
            finishStartSession(call, false);
            call.reject("NFC hardware not available");
            return;
        }
        if (!nfcAdapter.isEnabled()) {
            finishStartSession(call, false);
            call.reject("NFC is disabled");
            return;
        }
        if (host.getActivity() == null) {
            finishStartSession(call, false);
            call.reject("Activity is not available");
            return;
        }

        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);

        nfcExecutor.execute(
            () -> {
                state.lock.lock();
                try {
                    if (state.sessionPhase != NfcSessionState.SessionPhase.IDLE) {
                        state.lock.unlock();
                        finishStartSession(call, false);
                        call.reject("NFC session is already active");
                        return;
                    }
                    state.sessionPhase = NfcSessionState.SessionPhase.ENABLING;
                    state.closeConnectedTag();
                    state.lastNotifiedTagId = null;
                } finally {
                    state.lock.unlock();
                }

                host.getActivity()
                    .runOnUiThread(
                        () -> {
                            try {
                                Activity activity = host.getActivity();
                                if (activity == null) {
                                    state.lock.lock();
                                    try {
                                        state.sessionPhase = NfcSessionState.SessionPhase.IDLE;
                                    } finally {
                                        state.lock.unlock();
                                    }
                                    finishStartSession(call, false);
                                    call.reject("Activity is not available");
                                    return;
                                }
                                try {
                                    nfcAdapter.disableForegroundDispatch(activity);
                                } catch (Exception ignored) {
                                }
                                nfcAdapter.enableReaderMode(
                                    activity, readerCallback, READER_FLAGS, extras);
                                activity
                                    .getWindow()
                                    .addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                state.lock.lock();
                                try {
                                    state.sessionPhase = NfcSessionState.SessionPhase.LISTENING;
                                } finally {
                                    state.lock.unlock();
                                }
                                finishStartSession(call, true);
                                call.resolve();
                            } catch (Exception ex) {
                                state.lock.lock();
                                try {
                                    state.sessionPhase = NfcSessionState.SessionPhase.IDLE;
                                } finally {
                                    state.lock.unlock();
                                }
                                finishStartSession(call, false);
                                call.reject("Failed to start NFC session", ex);
                            }
                        });
            });
    }

    void writeNdef(PluginCall call) {
        call.setKeepAlive(true);
        JSArray records = call.getArray("records");
        boolean allowFormat = call.getBoolean("allowFormat", true);
        if (records == null) {
            finishWriteCall(call, false);
            host.rejectOnUiThread(call, "records is required", null);
            return;
        }

        nfcExecutor.execute(
            () -> {
                state.lock.lock();
                if (state.draining
                    || state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                    state.lock.unlock();
                    finishWriteCall(call, false);
                    host.rejectOnUiThread(call, "NFC session is not active", null);
                    return;
                }
                if (state.connectedTagId == null || state.connectedRawTag == null) {
                    state.lock.unlock();
                    finishWriteCall(call, false);
                    host.rejectOnUiThread(call, "No NDEF-capable tag connected", null);
                    return;
                }
                Ndef ndef = state.connectedNdef;
                android.nfc.Tag rawTag = state.connectedRawTag;
                state.sessionPhase = NfcSessionState.SessionPhase.WRITING;
                state.lock.unlock();

                try {
                    NdefMessage message = NdefJsonBridge.messageFromJson(records);
                    long startedAt = System.currentTimeMillis();
                    if (ndef != null) {
                        if (!ndef.isConnected()) {
                            ndef.connect();
                        }
                        if (!ndef.isWritable()) {
                            finishWriteCall(call, false);
                            host.rejectOnUiThread(call, "Tag is read-only", null);
                            return;
                        }
                        ndef.writeNdefMessage(message);
                        host.notifyDiagnostic(
                            "info",
                            NfcDiagnosticMessages.ndefWriteElapsed(
                                System.currentTimeMillis() - startedAt),
                            "io");
                        finishWriteCall(call, true);
                        host.resolveOnUiThread(call, new JSObject());
                        return;
                    }
                    if (!allowFormat) {
                        finishWriteCall(call, false);
                        host.rejectOnUiThread(call, "Tag is not NDEF formatted", null);
                        return;
                    }
                    NdefFormatable formatable = NdefFormatable.get(rawTag);
                    if (formatable == null) {
                        finishWriteCall(call, false);
                        host.rejectOnUiThread(
                            call, "Tag does not support NDEF formatting", null);
                        return;
                    }
                    formatable.connect();
                    formatable.format(message);
                    formatable.close();
                    host.notifyDiagnostic(
                        "info",
                        NfcDiagnosticMessages.ndefWriteElapsed(
                            System.currentTimeMillis() - startedAt),
                        "io");
                    state.lock.lock();
                    try {
                        state.connectedNdef = Ndef.get(rawTag);
                    } finally {
                        state.lock.unlock();
                    }
                    finishWriteCall(call, true);
                    host.resolveOnUiThread(call, new JSObject());
                } catch (Exception ex) {
                    finishWriteCall(call, false);
                    host.notifyDiagnostic(
                        "error", NfcDiagnosticMessages.ndefWriteFailed(ex.getMessage()), "io");
                    host.rejectOnUiThread(call, "NDEF write failed", ex);
                }
            });
    }

    void onActivityPause() {
        state.lock.lock();
        try {
            state.restoreReaderModeOnResume =
                state.draining
                    || state.sessionPhase == NfcSessionState.SessionPhase.LISTENING
                    || state.sessionPhase == NfcSessionState.SessionPhase.DISCOVERING
                    || state.sessionPhase == NfcSessionState.SessionPhase.WRITING;
        } finally {
            state.lock.unlock();
        }
    }

    void onActivityResume(NfcAdapter.ReaderCallback readerCallback) {
        state.lock.lock();
        boolean shouldRestore = state.restoreReaderModeOnResume;
        NfcSessionState.SessionPhase phase = state.sessionPhase;
        state.lock.unlock();

        if (!shouldRestore
            || phase == NfcSessionState.SessionPhase.IDLE
            || phase == NfcSessionState.SessionPhase.STOPPING) {
            return;
        }

        Activity activity = host.getActivity();
        if (activity == null || nfcAdapter == null) {
            return;
        }

        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);

        activity.runOnUiThread(
            () -> {
                try {
                    try {
                        nfcAdapter.disableForegroundDispatch(activity);
                    } catch (Exception ignored) {
                    }
                    nfcAdapter.enableReaderMode(activity, readerCallback, READER_FLAGS, extras);
                    state.lock.lock();
                    try {
                        if (state.sessionPhase == NfcSessionState.SessionPhase.STOPPING
                            || state.sessionPhase == NfcSessionState.SessionPhase.IDLE) {
                            return;
                        }
                        if (!state.draining
                            && state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                            state.sessionPhase = NfcSessionState.SessionPhase.LISTENING;
                        }
                        state.restoreReaderModeOnResume = false;
                    } finally {
                        state.lock.unlock();
                    }
                } catch (Exception ex) {
                    host.notifyDiagnostic(
                        "error",
                        NfcDiagnosticMessages.FAILED_RESTORE_READER_MODE + ex.getMessage(),
                        "session");
                }
            });
    }

    void prepareForNextTag(PluginCall call) {
        nfcExecutor.execute(
            () -> {
                sessionStop.awaitDiscoveryIdle();
                state.lock.lock();
                try {
                    if (state.draining
                        || state.sessionPhase != NfcSessionState.SessionPhase.LISTENING) {
                        call.reject("NFC session is not listening");
                        return;
                    }
                    state.closeConnectedTag();
                    state.lastNotifiedTagId = null;
                    call.resolve();
                } finally {
                    state.lock.unlock();
                }
            });
    }

    private void finishStartSession(PluginCall call, boolean keepAlive) {
        if (!keepAlive) {
            call.setKeepAlive(false);
        }
    }

    private void finishWriteCall(PluginCall call, boolean succeeded) {
        state.lock.lock();
        try {
            if (state.sessionPhase == NfcSessionState.SessionPhase.WRITING) {
                state.sessionPhase = NfcSessionState.SessionPhase.LISTENING;
            }
        } finally {
            state.lock.unlock();
        }
        call.setKeepAlive(false);
    }
}
