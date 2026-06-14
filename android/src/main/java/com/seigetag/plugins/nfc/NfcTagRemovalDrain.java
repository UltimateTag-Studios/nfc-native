package com.seigetag.plugins.nfc;

import android.app.Activity;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.nfc.tech.NfcV;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;

/**
 * Polls RF presence while {@link NfcSessionState#draining} — reader stays on until the tag leaves
 * or drain is cancelled.
 */
final class NfcTagRemovalDrain {

    private static final int DRAIN_POLL_MS = 1_000;
    private static final int DRAIN_ABSENT_POLLS_REQUIRED = 3;
    private static final int DRAIN_MAX_MS = 30_000;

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
        state.consecutiveAbsentPolls = 0;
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

    void resetConsecutiveAbsentPolls() {
        state.consecutiveAbsentPolls = 0;
    }

    private void runTagAbsentPollTick() {
        state.lock.lock();
        boolean stillDraining = state.draining;
        state.lock.unlock();
        if (!stillDraining) {
            return;
        }

        if (isTagPresent()) {
            state.consecutiveAbsentPolls = 0;
            emitDiagnostic("info", NfcDiagnosticMessages.TAG_STILL_IN_FIELD, "drain");
        } else {
            state.consecutiveAbsentPolls++;
            if (state.consecutiveAbsentPolls < DRAIN_ABSENT_POLLS_REQUIRED) {
                emitDiagnostic(
                    "info",
                    NfcDiagnosticMessages.tagAbsentPoll(
                        state.consecutiveAbsentPolls, DRAIN_ABSENT_POLLS_REQUIRED),
                    "drain");
            } else {
                state.lock.lock();
                try {
                    state.closeConnectedTag();
                } finally {
                    state.lock.unlock();
                }
                emitDiagnostic("info", NfcDiagnosticMessages.TAG_LEFT_FIELD, "drain");
                cancelSchedules();
                finishDrainAndStop();
                return;
            }
        }

        state.lock.lock();
        stillDraining = state.draining;
        state.lock.unlock();
        if (!stillDraining) {
            return;
        }

        mainHandler().postDelayed(tagAbsentRunnable, DRAIN_POLL_MS);
    }

    /** Runs on {@link #nfcExecutor}. Read-only RF probe — does not mutate session tag refs. */
    private boolean isTagPresent() {
        state.lock.lock();
        boolean draining = state.draining;
        Tag rawTag = state.connectedRawTag;
        Ndef existingNdef = state.connectedNdef;
        state.lock.unlock();
        if (!draining || rawTag == null) {
            return false;
        }

        if (existingNdef != null) {
            try {
                if (!existingNdef.isConnected()) {
                    existingNdef.connect();
                }
                existingNdef.getNdefMessage();
                return true;
            } catch (Exception ignored) {
                try {
                    existingNdef.close();
                } catch (Exception ignoredClose) {
                }
                state.lock.lock();
                try {
                    if (state.connectedNdef == existingNdef) {
                        state.connectedNdef = null;
                    }
                } finally {
                    state.lock.unlock();
                }
            }
        }

        Ndef probeNdef = null;
        NfcV probeNfcV = null;
        try {
            probeNdef = Ndef.get(rawTag);
            if (probeNdef != null) {
                probeNdef.connect();
                probeNdef.getNdefMessage();
                return true;
            }

            probeNfcV = NfcV.get(rawTag);
            if (probeNfcV != null) {
                probeNfcV.connect();
                probeNfcV.transceive(new byte[] {0x26, 0x01, 0x00});
                return true;
            }
        } catch (Exception ignored) {
            // Absence is counted by {@link #runTagAbsentPollTick}.
        } finally {
            if (probeNdef != null) {
                try {
                    probeNdef.close();
                } catch (Exception ignored) {
                }
            }
            if (probeNfcV != null) {
                try {
                    probeNfcV.close();
                } catch (Exception ignored) {
                }
            }
        }

        return false;
    }

    private void finishDrainAndStop() {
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
                cancelSchedules();
                nfcExecutor.execute(this::finishDrainAndStop);
            };
        mainHandler().postDelayed(drainTimeoutRunnable, DRAIN_MAX_MS);
    }

    private void emitDiagnostic(String level, String message, String kind) {
        host.notifyDiagnostic(level, message, kind);
    }
}
