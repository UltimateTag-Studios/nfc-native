package com.seigetag.plugins.nfc;

import android.app.Activity;
import android.nfc.Tag;
import android.nfc.tech.NfcA;
import android.nfc.tech.NfcV;
import android.nfc.tech.TagTechnology;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.concurrent.ExecutorService;

/**
 * Polls RF presence while {@link NfcSessionState#draining} — reader stays on until the tag leaves
 * or drain is cancelled.
 */
final class NfcTagRemovalDrain {

    private static final int DRAIN_POLL_MS = 1_000;
    /** Continuous absence before declaring tag left (matches prior 3×1s poll debounce). */
    private static final int DRAIN_ABSENT_CONFIRM_MS = 2_000;
    private static final int DRAIN_MAX_MS = 30_000;
    /** Match NFC-V platform ISO15693 timeout (~100ms) so absent probes fail at similar speed. */
    private static final int DRAIN_PROBE_TIMEOUT_MS = 100;
    /** ISO15693 inventory (flags + one slot). */
    private static final byte[] NFC_V_INVENTORY_PROBE = {0x26, 0x01, 0x00};
    /** NFC Forum Type 2 READ page 0. */
    private static final byte[] NFC_A_TYPE2_READ_PROBE = {(byte) 0x30, (byte) 0x00};
    /** ISO14443-4 RATS — Type 4 tags that reject Type 2 READ. */
    private static final byte[] NFC_A_RATS_PROBE = {(byte) 0xE0, (byte) 0x00};

    private final NfcSessionState state;
    private final NfcSessionHost host;
    private final ExecutorService nfcExecutor;
    private final Runnable onDrainComplete;

    private Handler mainHandler;
    private Runnable tagAbsentRunnable;
    private Runnable drainTimeoutRunnable;

    NfcTagRemovalDrain(
        NfcSessionState state,
        NfcSessionHost host,
        ExecutorService nfcExecutor,
        Runnable onDrainComplete) {
        this.state = state;
        this.host = host;
        this.nfcExecutor = nfcExecutor;
        this.onDrainComplete = onDrainComplete;
    }

    void beginDrain() {
        state.lock.lock();
        try {
            state.tagAbsentSinceElapsedMs = 0;
            state.closeOpenTagConnectionsLocked();
        } finally {
            state.lock.unlock();
        }
        emitDiagnostic("info", NfcDiagnosticMessages.WAITING_FOR_TAG_TO_LEAVE, "drain");
        scheduleTagAbsentPoll();
        scheduleDrainTimeout();
    }

    void cancelDrainLocked() {
        state.draining = false;
        state.stopCleanupScheduled = false;
        cancelSchedules();
        NfcSessionStop.resolvePendingStopCallsUnlocked(state, host, true);
    }

    void cancelSchedules() {
        if (mainHandler == null) {
            return;
        }
        if (tagAbsentRunnable != null) {
            mainHandler.removeCallbacks(tagAbsentRunnable);
            tagAbsentRunnable = null;
        }
        if (drainTimeoutRunnable != null) {
            mainHandler.removeCallbacks(drainTimeoutRunnable);
            drainTimeoutRunnable = null;
        }
    }

    void resetTagAbsentTracking() {
        state.lock.lock();
        try {
            state.tagAbsentSinceElapsedMs = 0;
        } finally {
            state.lock.unlock();
        }
    }

    private void runTagAbsentPollTick() {
        state.lock.lock();
        boolean stillDraining = state.draining;
        state.lock.unlock();
        if (!stillDraining) {
            return;
        }

        scheduleNextPoll();

        if (isTagPresent()) {
            state.lock.lock();
            try {
                state.tagAbsentSinceElapsedMs = 0;
            } finally {
                state.lock.unlock();
            }
            emitDiagnostic("info", NfcDiagnosticMessages.TAG_STILL_IN_FIELD, "drain");
            return;
        }

        long absentMs;
        int absentSeconds;
        state.lock.lock();
        try {
            long now = SystemClock.elapsedRealtime();
            if (state.tagAbsentSinceElapsedMs == 0) {
                state.tagAbsentSinceElapsedMs = now;
            }
            absentMs = now - state.tagAbsentSinceElapsedMs;
            // First absent tick has absentMs=0; +1 yields 1s, 2s, 3s on ~1s poll cadence.
            absentSeconds = (int) (absentMs / DRAIN_POLL_MS) + 1;
        } finally {
            state.lock.unlock();
        }

        emitDiagnostic(
            "info", NfcDiagnosticMessages.tagAbsentSeconds(absentSeconds), "drain");

        if (absentMs >= DRAIN_ABSENT_CONFIRM_MS) {
            state.lock.lock();
            try {
                state.closeConnectedTag();
            } finally {
                state.lock.unlock();
            }
            emitDiagnostic("info", NfcDiagnosticMessages.TAG_LEFT_FIELD, "drain");
            finishDrainIfStillActive();
        }
    }

    /** Runs on {@link #nfcExecutor}. Short RF transceive only — no NDEF connect/read. */
    private boolean isTagPresent() {
        Tag rawTag;
        NfcSessionState.ConnectedFamily family;
        state.lock.lock();
        try {
            if (!state.draining || state.connectedRawTag == null) {
                return false;
            }
            state.closeOpenTagConnectionsLocked();
            rawTag = state.connectedRawTag;
            family = state.connectedFamily;
        } finally {
            state.lock.unlock();
        }

        if (rawTag == null) {
            return false;
        }

        if (family == NfcSessionState.ConnectedFamily.NFC_V) {
            return probeNfcVPresence(rawTag);
        }
        if (family == NfcSessionState.ConnectedFamily.NFC_A) {
            return probeNfcAPresence(rawTag);
        }
        if (NfcV.get(rawTag) != null) {
            return probeNfcVPresence(rawTag);
        }
        return probeNfcAPresence(rawTag);
    }

    private static boolean probeNfcVPresence(Tag rawTag) {
        NfcV nfcV = NfcV.get(rawTag);
        if (nfcV == null) {
            return false;
        }
        try {
            // NfcV has no setTimeout(); platform ISO15693 timeout is fixed (~100ms).
            nfcV.connect();
            nfcV.transceive(NFC_V_INVENTORY_PROBE);
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            closeQuietly(nfcV);
        }
    }

    private static boolean probeNfcAPresence(Tag rawTag) {
        NfcA nfcA = NfcA.get(rawTag);
        if (nfcA == null) {
            return false;
        }
        try {
            nfcA.setTimeout(DRAIN_PROBE_TIMEOUT_MS);
            nfcA.connect();
            try {
                nfcA.transceive(NFC_A_TYPE2_READ_PROBE);
            } catch (Exception ignored) {
                nfcA.transceive(NFC_A_RATS_PROBE);
            }
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            closeQuietly(nfcA);
        }
    }

    private static void closeQuietly(TagTechnology tech) {
        if (tech == null) {
            return;
        }
        try {
            tech.close();
        } catch (Exception ignored) {
        }
    }

    private void finishDrainIfStillActive() {
        cancelSchedules();
        state.lock.lock();
        try {
            if (!state.draining) {
                return;
            }
            state.draining = false;
            state.sessionPhase = NfcSessionState.SessionPhase.STOPPING;
        } finally {
            state.lock.unlock();
        }
        onDrainComplete.run();
    }

    private Handler mainHandler() {
        if (mainHandler == null) {
            Activity activity = host.getActivity();
            Looper looper = activity != null ? activity.getMainLooper() : Looper.getMainLooper();
            mainHandler = new Handler(looper);
        }
        return mainHandler;
    }

    private void scheduleNextPoll() {
        if (tagAbsentRunnable == null) {
            tagAbsentRunnable = () -> nfcExecutor.execute(this::runTagAbsentPollTick);
        }
        mainHandler().postDelayed(tagAbsentRunnable, DRAIN_POLL_MS);
    }

    private void scheduleTagAbsentPoll() {
        if (tagAbsentRunnable != null) {
            mainHandler().removeCallbacks(tagAbsentRunnable);
        }
        tagAbsentRunnable = () -> nfcExecutor.execute(this::runTagAbsentPollTick);
        mainHandler().postDelayed(tagAbsentRunnable, DRAIN_POLL_MS);
    }

    private void scheduleDrainTimeout() {
        if (drainTimeoutRunnable != null) {
            mainHandler().removeCallbacks(drainTimeoutRunnable);
        }
        drainTimeoutRunnable =
            () -> {
                state.lock.lock();
                boolean stillDraining = state.draining;
                state.lock.unlock();
                if (!stillDraining) {
                    return;
                }
                emitDiagnostic("info", NfcDiagnosticMessages.DRAIN_TIMED_OUT, "drain");
                finishDrainIfStillActive();
            };
        mainHandler().postDelayed(drainTimeoutRunnable, DRAIN_MAX_MS);
    }

    private void emitDiagnostic(String level, String message, String kind) {
        host.notifyDiagnostic(level, message, kind);
    }
}
