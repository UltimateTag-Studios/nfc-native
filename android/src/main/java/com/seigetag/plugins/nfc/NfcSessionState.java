package com.seigetag.plugins.nfc;

import android.nfc.Tag;
import android.nfc.tech.Ndef;
import com.getcapacitor.PluginCall;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/** Shared mutable NFC session state — all fields guarded by {@link #lock}. */
final class NfcSessionState {

    enum SessionPhase {
        IDLE,
        ENABLING,
        LISTENING,
        DISCOVERING,
        WRITING,
        STOPPING
    }

    enum ConnectedFamily {
        NONE,
        NFC_V,
        NFC_A
    }

    final ReentrantLock lock = new ReentrantLock();

    ConnectedFamily connectedFamily = ConnectedFamily.NONE;
    Ndef connectedNdef;
    Tag connectedRawTag;
    byte[] connectedTagId;
    byte[] lastNotifiedTagId;
    SessionPhase sessionPhase = SessionPhase.IDLE;
    int sessionEpoch = 0;
    boolean stopCleanupScheduled = false;
    boolean restoreReaderModeOnResume = false;
    boolean draining = false;
    /** {@link android.os.SystemClock#elapsedRealtime()} when absence streak started; 0 = present. */
    long tagAbsentSinceElapsedMs = 0;
    final List<PluginCall> pendingStopCalls = new ArrayList<>();

    void closeConnectedTag() {
        closeOpenTagConnectionsLocked();
        connectedRawTag = null;
        connectedFamily = ConnectedFamily.NONE;
        connectedTagId = null;
    }

    /** Close connected tech handles; keep {@link #connectedRawTag} for drain RF probes. */
    void closeOpenTagConnectionsLocked() {
        if (connectedNdef != null) {
            try {
                connectedNdef.close();
            } catch (Exception ignored) {
                // Stale Tag handles throw SecurityException ("out of date") after
                // reader-mode presence cycles; clearing references is enough.
            }
            connectedNdef = null;
        }
    }

    boolean isSessionLiveLocked() {
        return sessionPhase == SessionPhase.LISTENING
            || sessionPhase == SessionPhase.DISCOVERING
            || sessionPhase == SessionPhase.WRITING;
    }

    boolean canEmitForEpochLocked(int discoveryEpoch) {
        return discoveryEpoch == sessionEpoch && sessionPhase == SessionPhase.LISTENING;
    }

    boolean beginDiscoveringLocked() {
        if (sessionPhase != SessionPhase.LISTENING) {
            return false;
        }
        sessionPhase = SessionPhase.DISCOVERING;
        return true;
    }

    void endDiscoveringLocked() {
        if (sessionPhase == SessionPhase.DISCOVERING) {
            sessionPhase = SessionPhase.LISTENING;
        }
    }
}
