package com.siegetag.plugins.nfc;

import android.app.Activity;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;

interface NfcSessionHost {
    Activity getActivity();

    void resolveOnUiThread(PluginCall call, JSObject result);

    void rejectOnUiThread(PluginCall call, String message, Exception ex);

    void notifyTagDiscovered(JSObject event);

    void notifyDiagnostic(String level, String message, String kind);
}
