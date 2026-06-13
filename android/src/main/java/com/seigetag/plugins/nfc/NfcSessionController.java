package com.seigetag.plugins.nfc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcV;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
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

    /**
     * Reader mode fires repeated presence callbacks while a tag stays in field
     * ({@link NfcAdapter#EXTRA_READER_PRESENCE_CHECK_DELAY}). There is no onTagRemoved API —
     * release reader mode only after this long without a successful probe or callback.
     */
    private static final int TAG_ABSENT_MS = 2_500;

    private static final int TAG_ABSENT_POLL_MS = 200;

    private static final int DRAIN_MAX_MS = 30_000;

    private enum SessionPhase {
        IDLE,
        ENABLING,
        LISTENING,
        DISCOVERING,
        WRITING,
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
    private boolean restoreReaderModeOnResume = false;
    private boolean awaitingTagRemoval = false;
    private Handler mainHandler;
    private Runnable tagAbsentRunnable;
    private Runnable drainTimeoutRunnable;
    private long lastTagPresenceAtMs = 0;
    private PendingIntent foregroundDispatchPendingIntent;
    private IntentFilter[] foregroundDispatchFilters;
    private String[][] foregroundDispatchTechLists;
    private boolean foregroundDispatchEnabled = false;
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
                lock.lock();
                try {
                    if (sessionPhase != SessionPhase.IDLE) {
                        lock.unlock();
                        finishStartSession(call, false);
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
                                Activity activity = host.getActivity();
                                if (activity == null) {
                                    lock.lock();
                                    try {
                                        sessionPhase = SessionPhase.IDLE;
                                    } finally {
                                        lock.unlock();
                                    }
                                    finishStartSession(call, false);
                                    call.reject("Activity is not available");
                                    return;
                                }
                                try {
                                    nfcAdapter.disableForegroundDispatch(activity);
                                } catch (Exception ignored) {
                                }
                                nfcAdapter.enableReaderMode(activity, this, READER_FLAGS, extras);
                                activity
                                    .getWindow()
                                    .addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                                lock.lock();
                                try {
                                    sessionPhase = SessionPhase.LISTENING;
                                } finally {
                                    lock.unlock();
                                }
                                emitDiagnostic("info", "Reader mode enabled");
                                finishStartSession(call, true);
                                call.resolve();
                            } catch (Exception ex) {
                                lock.lock();
                                try {
                                    sessionPhase = SessionPhase.IDLE;
                                } finally {
                                    lock.unlock();
                                }
                                finishStartSession(call, false);
                                call.reject("Failed to start NFC session", ex);
                            }
                        });
            });
    }

    private void finishStartSession(PluginCall call, boolean keepAlive) {
        if (!keepAlive) {
            call.setKeepAlive(false);
        }
    }

    void stopSession(PluginCall call) {
        call.setKeepAlive(true);
        boolean waitForTagRemoval = call.getBoolean("waitForTagRemoval", false);

        lock.lock();
        boolean scheduleDrain = false;
        try {
            sessionEpoch++;
            restoreReaderModeOnResume = false;
            pendingStopCalls.add(call);
            if (sessionPhase == SessionPhase.IDLE) {
                resolvePendingStopCalls();
                return;
            }
            if (stopCleanupScheduled) {
                return;
            }
            stopCleanupScheduled = true;

            if (waitForTagRemoval && sessionPhase != SessionPhase.IDLE) {
                awaitingTagRemoval = true;
                scheduleDrain = true;
            } else {
                sessionPhase = SessionPhase.STOPPING;
            }
        } finally {
            lock.unlock();
        }

        if (scheduleDrain) {
            nfcExecutor.execute(this::beginDrainForTagRemoval);
        } else {
            nfcExecutor.execute(this::runStopCleanup);
        }
    }

    /** Clears tag dedup so the same tag can fire again while reader mode stays on. */
    void prepareForNextTag(PluginCall call) {
        nfcExecutor.execute(
            () -> {
                awaitDiscoveryIdle();
                lock.lock();
                try {
                    if (awaitingTagRemoval || sessionPhase != SessionPhase.LISTENING) {
                        call.reject("NFC session is not listening");
                        return;
                    }
                    closeConnectedTagInternal();
                    lastNotifiedTagId = null;
                    emitDiagnostic("info", "Ready for next tag");
                    call.resolve();
                } finally {
                    lock.unlock();
                }
            });
    }

    /** Swallow NFC dispatch intents while a session is active (including teardown handoff). */
    boolean handleDispatchIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        String action = intent.getAction();
        if (!NfcAdapter.ACTION_TAG_DISCOVERED.equals(action)
            && !NfcAdapter.ACTION_NDEF_DISCOVERED.equals(action)
            && !NfcAdapter.ACTION_TECH_DISCOVERED.equals(action)) {
            return false;
        }
        lock.lock();
        boolean draining;
        try {
            draining = awaitingTagRemoval;
            if (sessionPhase == SessionPhase.IDLE) {
                return false;
            }
        } finally {
            lock.unlock();
        }
        if (draining) {
            noteTagPresenceWhileDraining();
        }
        emitDiagnostic("info", "Consumed NFC dispatch intent");
        return true;
    }

    private void initForegroundDispatch(Activity activity) {
        if (foregroundDispatchPendingIntent != null) {
            return;
        }
        Intent launchIntent =
            new Intent(activity, activity.getClass()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        foregroundDispatchPendingIntent =
            PendingIntent.getActivity(activity, 0, launchIntent, PendingIntent.FLAG_MUTABLE);
        IntentFilter tagDiscovered = new IntentFilter(NfcAdapter.ACTION_TAG_DISCOVERED);
        IntentFilter ndefDiscovered = new IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED);
        try {
            ndefDiscovered.addDataType("*/*");
        } catch (IntentFilter.MalformedMimeTypeException ignored) {
        }
        IntentFilter techDiscovered = new IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED);
        foregroundDispatchFilters =
            new IntentFilter[] {tagDiscovered, ndefDiscovered, techDiscovered};
        foregroundDispatchTechLists =
            new String[][] {
                new String[] {NfcV.class.getName()},
                new String[] {Ndef.class.getName()},
                new String[] {NdefFormatable.class.getName()}
            };
    }

    private void enableForegroundDispatch(Activity activity) {
        if (nfcAdapter == null || activity == null) {
            return;
        }
        initForegroundDispatch(activity);
        try {
            nfcAdapter.enableForegroundDispatch(
                activity,
                foregroundDispatchPendingIntent,
                foregroundDispatchFilters,
                foregroundDispatchTechLists);
            foregroundDispatchEnabled = true;
        } catch (Exception ignored) {
        }
    }

    private void disableForegroundDispatch(Activity activity) {
        if (nfcAdapter == null || activity == null || !foregroundDispatchEnabled) {
            return;
        }
        try {
            nfcAdapter.disableForegroundDispatch(activity);
        } catch (Exception ignored) {
        }
        foregroundDispatchEnabled = false;
    }

    /** Hold reader mode until the tag leaves the antenna (probe + reader callbacks). */
    private void beginDrainForTagRemoval() {
        lastTagPresenceAtMs = System.currentTimeMillis();
        emitDiagnostic("info", "Waiting for tag to leave the reader");
        refreshReaderModeForDrain();
        scheduleTagAbsentPoll();
        scheduleDrainTimeout();
    }

    /** Re-enable reader mode so presence checks restart after NDEF write / route handoff. */
    private void refreshReaderModeForDrain() {
        Activity activity = host.getActivity();
        if (activity == null || nfcAdapter == null) {
            return;
        }

        lock.lock();
        try {
            closeConnectedTagInternal();
            lastNotifiedTagId = null;
        } finally {
            lock.unlock();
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
                    nfcAdapter.disableReaderMode(activity);
                    nfcAdapter.enableReaderMode(activity, this, READER_FLAGS, extras);
                    emitDiagnostic("info", "Reader mode refreshed while waiting for tag removal");
                } catch (Exception ex) {
                    emitDiagnostic(
                        "error", "Failed to refresh reader mode: " + ex.getMessage());
                }
            });
    }

    private void probeTagPresenceWhileDraining() {
        nfcExecutor.execute(
            () -> {
                lock.lock();
                boolean draining = awaitingTagRemoval;
                Tag rawTag = connectedRawTag;
                Ndef ndef = connectedNdef;
                lock.unlock();
                if (!draining) {
                    return;
                }

                if (rawTag == null && ndef == null) {
                    return;
                }

                try {
                    if (ndef != null) {
                        if (!ndef.isConnected()) {
                            ndef.connect();
                        }
                        noteTagPresenceWhileDraining();
                        emitDiagnostic("info", "Tag still in field (ndef probe)");
                        return;
                    }

                    if (rawTag != null) {
                        Ndef freshNdef = Ndef.get(rawTag);
                        if (freshNdef != null) {
                            freshNdef.connect();
                            lock.lock();
                            try {
                                connectedNdef = freshNdef;
                                connectedRawTag = rawTag;
                                connectedTagId =
                                    rawTag.getId() != null ? rawTag.getId().clone() : null;
                            } finally {
                                lock.unlock();
                            }
                            noteTagPresenceWhileDraining();
                            emitDiagnostic("info", "Tag still in field (ndef probe)");
                            return;
                        }

                        NfcV nfcV = NfcV.get(rawTag);
                        if (nfcV != null) {
                            nfcV.connect();
                            nfcV.close();
                            noteTagPresenceWhileDraining();
                            emitDiagnostic("info", "Tag still in field (nfc-v probe)");
                        }
                    }
                } catch (Exception ex) {
                    emitDiagnostic("info", "Tag not reachable: " + ex.getMessage());
                }
            });
    }

    private Handler mainHandler() {
        if (mainHandler == null) {
            Activity activity = host.getActivity();
            Looper looper = activity != null ? activity.getMainLooper() : Looper.getMainLooper();
            mainHandler = new Handler(looper);
        }
        return mainHandler;
    }

    private void noteTagPresenceWhileDraining() {
        lastTagPresenceAtMs = System.currentTimeMillis();
        Activity activity = host.getActivity();
        if (activity != null) {
            activity.runOnUiThread(this::scheduleTagAbsentPoll);
        } else {
            scheduleTagAbsentPoll();
        }
    }

    private void scheduleTagAbsentPoll() {
        if (tagAbsentRunnable != null) {
            mainHandler().removeCallbacks(tagAbsentRunnable);
        }
        tagAbsentRunnable =
            () -> {
                lock.lock();
                boolean stillDraining = awaitingTagRemoval;
                lock.unlock();
                if (!stillDraining) {
                    return;
                }
                probeTagPresenceWhileDraining();
                lock.lock();
                stillDraining = awaitingTagRemoval;
                lock.unlock();
                if (!stillDraining) {
                    return;
                }
                long elapsed = System.currentTimeMillis() - lastTagPresenceAtMs;
                if (elapsed >= TAG_ABSENT_MS) {
                    cancelDrainSchedules();
                    nfcExecutor.execute(this::finishDrainAndStop);
                    return;
                }
                long delay = Math.min(TAG_ABSENT_POLL_MS, TAG_ABSENT_MS - elapsed);
                mainHandler().postDelayed(tagAbsentRunnable, delay);
            };
        mainHandler().postDelayed(tagAbsentRunnable, TAG_ABSENT_POLL_MS);
    }

    private void scheduleDrainTimeout() {
        if (drainTimeoutRunnable != null) {
            mainHandler().removeCallbacks(drainTimeoutRunnable);
        }
        drainTimeoutRunnable =
            () -> {
                lock.lock();
                boolean stillDraining = awaitingTagRemoval;
                lock.unlock();
                if (!stillDraining) {
                    return;
                }
                emitDiagnostic("info", "Releasing reader — remove tag next time");
                cancelDrainSchedules();
                nfcExecutor.execute(this::finishDrainAndStop);
            };
        mainHandler().postDelayed(drainTimeoutRunnable, DRAIN_MAX_MS);
    }

    private void cancelDrainSchedules() {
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

    private void finishDrainAndStop() {
        lock.lock();
        try {
            if (!awaitingTagRemoval) {
                return;
            }
            awaitingTagRemoval = false;
            sessionPhase = SessionPhase.STOPPING;
        } finally {
            lock.unlock();
        }
        runStopCleanup();
    }

    void onActivityPause() {
        lock.lock();
        try {
            restoreReaderModeOnResume =
                awaitingTagRemoval
                    || sessionPhase == SessionPhase.LISTENING
                    || sessionPhase == SessionPhase.DISCOVERING
                    || sessionPhase == SessionPhase.WRITING;
        } finally {
            lock.unlock();
        }
    }

    void onActivityResume() {
        lock.lock();
        boolean shouldRestore = restoreReaderModeOnResume;
        SessionPhase phase = sessionPhase;
        lock.unlock();

        if (!shouldRestore
            || phase == SessionPhase.IDLE
            || phase == SessionPhase.STOPPING) {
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
                    nfcAdapter.enableReaderMode(activity, this, READER_FLAGS, extras);
                    lock.lock();
                    try {
                        if (sessionPhase == SessionPhase.STOPPING
                            || sessionPhase == SessionPhase.IDLE) {
                            return;
                        }
                        if (!awaitingTagRemoval && sessionPhase != SessionPhase.LISTENING) {
                            sessionPhase = SessionPhase.LISTENING;
                        }
                        restoreReaderModeOnResume = false;
                    } finally {
                        lock.unlock();
                    }
                    emitDiagnostic("info", "Reader mode restored");
                } catch (Exception ex) {
                    emitDiagnostic("error", "Failed to restore reader mode: " + ex.getMessage());
                }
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
                lock.lock();
                if (awaitingTagRemoval || sessionPhase != SessionPhase.LISTENING) {
                    lock.unlock();
                    finishWriteCall(call, false);
                    host.rejectOnUiThread(call, "NFC session is not active", null);
                    return;
                }
                if (connectedTagId == null || connectedRawTag == null) {
                    lock.unlock();
                    finishWriteCall(call, false);
                    host.rejectOnUiThread(call, "No NDEF-capable tag connected", null);
                    return;
                }
                Ndef ndef = connectedNdef;
                Tag rawTag = connectedRawTag;
                sessionPhase = SessionPhase.WRITING;
                lock.unlock();

                try {
                    NdefMessage message = NdefJsonBridge.messageFromJson(records);
                    emitDiagnostic(
                        "info",
                        String.format(
                            "Writing NDEF (%d record%s)…",
                            message.getRecords().length,
                            message.getRecords().length == 1 ? "" : "s"));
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
                        finishWriteCall(call, true);
                        host.resolveOnUiThread(call);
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
                    lock.lock();
                    try {
                        connectedNdef = Ndef.get(rawTag);
                    } finally {
                        lock.unlock();
                    }
                    finishWriteCall(call, true);
                    host.resolveOnUiThread(call);
                } catch (Exception ex) {
                    finishWriteCall(call, false);
                    host.rejectOnUiThread(call, "NDEF write failed", ex);
                }
            });
    }

    private void finishWriteCall(PluginCall call, boolean succeeded) {
        lock.lock();
        try {
            if (sessionPhase == SessionPhase.WRITING) {
                sessionPhase = SessionPhase.LISTENING;
            }
        } finally {
            lock.unlock();
        }
        if (!succeeded) {
            call.setKeepAlive(false);
        } else {
            call.setKeepAlive(false);
        }
    }

    @Override
    public void onTagDiscovered(Tag tag) {
        nfcExecutor.execute(() -> handleTagDiscovered(tag));
    }

    private void handleTagDiscovered(Tag tag) {
        byte[] tagId = tag.getId();

        lock.lock();
        try {
            if (awaitingTagRemoval) {
                if (tagId != null && tagId.length > 0) {
                    connectedRawTag = tag;
                    connectedTagId = tagId.clone();
                    connectedNdef = Ndef.get(tag);
                }
                noteTagPresenceWhileDraining();
                return;
            }
            if (sessionPhase != SessionPhase.LISTENING) {
                return;
            }
        } finally {
            lock.unlock();
        }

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
                if (awaitingTagRemoval) {
                    noteTagPresenceWhileDraining();
                }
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
                    emitTagDiscovered(tagId, family, NdefJsonBridge.recordsToJson(message));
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
        cancelDrainSchedules();
        awaitDiscoveryIdle();

        Activity activity = host.getActivity();
        if (activity != null && nfcAdapter != null) {
            activity.runOnUiThread(
                () -> {
                    try {
                        nfcAdapter.disableReaderMode(activity);
                        enableForegroundDispatch(activity);
                        emitDiagnostic("info", "Reader mode disabled");
                    } catch (Exception ignored) {
                    }
                    finishStopAfterReaderDisabled();
                });
        } else {
            finishStopAfterReaderDisabled();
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
                            .clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    } catch (Exception ignored) {
                    }
                    nfcExecutor.execute(this::finishStopAfterWindowFlags);
                });
        } else {
            finishStopAfterWindowFlags();
        }
    }

    private void finishStopAfterWindowFlags() {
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
            boolean busy =
                sessionPhase == SessionPhase.DISCOVERING
                    || sessionPhase == SessionPhase.WRITING;
            lock.unlock();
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

    private void finishStopCleanup() {
        Activity activity = host.getActivity();
        lock.lock();
        try {
            sessionPhase = SessionPhase.IDLE;
            awaitingTagRemoval = false;
            stopCleanupScheduled = false;
            resolvePendingStopCalls();
        } finally {
            lock.unlock();
        }
        if (activity != null) {
            activity.runOnUiThread(() -> disableForegroundDispatch(activity));
        }
    }

    private void resolvePendingStopCalls() {
        List<PluginCall> calls = new ArrayList<>(pendingStopCalls);
        pendingStopCalls.clear();
        for (PluginCall pending : calls) {
            pending.setKeepAlive(false);
            host.resolveOnUiThread(pending);
        }
    }

    private boolean isSessionLiveLocked() {
        return sessionPhase == SessionPhase.LISTENING
            || sessionPhase == SessionPhase.DISCOVERING
            || sessionPhase == SessionPhase.WRITING;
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
            } catch (Exception ignored) {
                // Stale Tag handles throw SecurityException ("out of date") after
                // reader-mode presence cycles; clearing references is enough.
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
