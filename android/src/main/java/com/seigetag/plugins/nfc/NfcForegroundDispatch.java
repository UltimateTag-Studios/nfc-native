package com.seigetag.plugins.nfc;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.nfc.NfcAdapter;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcV;

/** Swallows system NFC dispatch intents while a session owns the reader. */
final class NfcForegroundDispatch {

    private final NfcSessionState state;
    private final NfcAdapter nfcAdapter;

    private PendingIntent foregroundDispatchPendingIntent;
    private IntentFilter[] foregroundDispatchFilters;
    private String[][] foregroundDispatchTechLists;
    private boolean foregroundDispatchEnabled = false;

    NfcForegroundDispatch(NfcSessionState state, NfcAdapter nfcAdapter) {
        this.state = state;
        this.nfcAdapter = nfcAdapter;
    }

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
        state.lock.lock();
        try {
            return state.sessionPhase != NfcSessionState.SessionPhase.IDLE;
        } finally {
            state.lock.unlock();
        }
    }

    void enableForegroundDispatch(Activity activity) {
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

    void disableForegroundDispatch(Activity activity) {
        if (nfcAdapter == null || activity == null || !foregroundDispatchEnabled) {
            return;
        }
        try {
            nfcAdapter.disableForegroundDispatch(activity);
        } catch (Exception ignored) {
        }
        foregroundDispatchEnabled = false;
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
}
