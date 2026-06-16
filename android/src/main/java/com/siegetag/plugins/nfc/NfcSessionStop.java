package com.siegetag.plugins.nfc;

import android.app.Activity;
import android.nfc.NfcAdapter;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** Native session teardown — stop calls, reader disable, pending stop resolution. */
final class NfcSessionStop {

    private final NfcSessionState state;
    private final NfcSessionHost host;
    private final NfcAdapter nfcAdapter;
    private final ExecutorService nfcExecutor;
    private final NfcForegroundDispatch foregroundDispatch;
    private final NfcTagRemovalDrain tagRemovalDrain;

    NfcSessionStop(
        NfcSessionState state,
        NfcSessionHost host,
        NfcAdapter nfcAdapter,
        ExecutorService nfcExecutor,
        NfcForegroundDispatch foregroundDispatch,
        NfcTagRemovalDrain tagRemovalDrain) {
        this.state = state;
        this.host = host;
        this.nfcAdapter = nfcAdapter;
        this.nfcExecutor = nfcExecutor;
        this.foregroundDispatch = foregroundDispatch;
        this.tagRemovalDrain = tagRemovalDrain;
    }

    void stopSession(PluginCall call, Runnable scheduleDrain) {
        call.setKeepAlive(true);
        boolean waitForTagRemoval = call.getBoolean("waitForTagRemoval", false);

        state.lock.lock();
        boolean shouldScheduleDrain = false;
        try {
            state.sessionEpoch++;
            state.restoreReaderModeOnResume = false;
            state.pendingStopCalls.add(call);
            if (state.sessionPhase == NfcSessionState.SessionPhase.IDLE) {
                resolvePendingStopCallsUnlocked(false);
                return;
            }
            if (state.stopCleanupScheduled) {
                return;
            }
            state.stopCleanupScheduled = true;

            if (waitForTagRemoval && state.sessionPhase != NfcSessionState.SessionPhase.IDLE) {
                if (state.connectedRawTag != null) {
                    state.draining = true;
                    shouldScheduleDrain = true;
                } else {
                    state.sessionPhase = NfcSessionState.SessionPhase.STOPPING;
                }
            } else {
                state.sessionPhase = NfcSessionState.SessionPhase.STOPPING;
            }
        } finally {
            state.lock.unlock();
        }

        if (shouldScheduleDrain) {
            nfcExecutor.execute(scheduleDrain);
        } else {
            nfcExecutor.execute(this::runStopCleanup);
        }
    }

    void runStopCleanup() {
        tagRemovalDrain.cancelSchedules();
        awaitDiscoveryIdle();

        Activity activity = host.getActivity();
        if (activity != null && nfcAdapter != null) {
            activity.runOnUiThread(
                () -> {
                    try {
                        nfcAdapter.disableReaderMode(activity);
                        foregroundDispatch.enableForegroundDispatch(activity);
                    } catch (Exception ignored) {
                    }
                    finishStopAfterReaderDisabled();
                });
        } else {
            finishStopAfterReaderDisabled();
        }
    }

    void awaitDiscoveryIdle() {
        for (int attempt = 0; attempt < 200; attempt++) {
            state.lock.lock();
            boolean busy =
                state.sessionPhase == NfcSessionState.SessionPhase.DISCOVERING
                    || state.sessionPhase == NfcSessionState.SessionPhase.WRITING;
            state.lock.unlock();
            if (!busy) {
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

    void resolvePendingStopCalls(boolean cancelled) {
        state.lock.lock();
        try {
            resolvePendingStopCallsUnlocked(cancelled);
        } finally {
            state.lock.unlock();
        }
    }

    private void resolvePendingStopCallsUnlocked(boolean cancelled) {
        resolvePendingStopCallsUnlocked(state, host, cancelled);
    }

    static void resolvePendingStopCallsUnlocked(
        NfcSessionState state, NfcSessionHost host, boolean cancelled) {
        List<PluginCall> calls = new ArrayList<>(state.pendingStopCalls);
        state.pendingStopCalls.clear();
        JSObject result = new JSObject();
        result.put("cancelled", cancelled);
        for (PluginCall pending : calls) {
            pending.setKeepAlive(false);
            host.resolveOnUiThread(pending, result);
        }
    }

    private void finishStopAfterReaderDisabled() {
        Activity activity = host.getActivity();
        if (activity != null) {
            activity.runOnUiThread(
                () -> {
                    try {
                        activity
                            .getWindow()
                            .clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    } catch (Exception ignored) {
                    }
                    nfcExecutor.execute(this::finishStopAfterWindowFlags);
                });
        } else {
            finishStopAfterWindowFlags();
        }
    }

    private void finishStopAfterWindowFlags() {
        state.lock.lock();
        try {
            state.closeConnectedTag();
            state.lastNotifiedTagId = null;
        } finally {
            state.lock.unlock();
        }
        finishStopCleanup();
    }

    private void finishStopCleanup() {
        Activity activity = host.getActivity();
        state.lock.lock();
        try {
            state.sessionPhase = NfcSessionState.SessionPhase.IDLE;
            state.draining = false;
            state.stopCleanupScheduled = false;
            resolvePendingStopCallsUnlocked(false);
        } finally {
            state.lock.unlock();
        }
        if (activity != null) {
            activity.runOnUiThread(() -> foregroundDispatch.disableForegroundDispatch(activity));
        }
    }
}
