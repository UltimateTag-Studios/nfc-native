package com.siegetag.plugins.nfc;

import android.nfc.NfcAdapter;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Capacitor bridge — NDEF-only session logic in {@link NfcSessionController}. */
@CapacitorPlugin(name = "SiegetagNfc")
public class SiegetagNfcPlugin extends Plugin {

    private final ExecutorService nfcExecutor = Executors.newSingleThreadExecutor();
    private NfcAdapter nfcAdapter;
    private NfcSessionController controller;

    @Override
    public void load() {
        nfcAdapter = NfcAdapter.getDefaultAdapter(getContext());
        controller =
            new NfcSessionController(
                new NfcSessionHost() {
                    @Override
                    public android.app.Activity getActivity() {
                        return SiegetagNfcPlugin.this.getActivity();
                    }

                    @Override
                    public void resolveOnUiThread(PluginCall call, JSObject result) {
                        if (getActivity() != null) {
                            getActivity().runOnUiThread(() -> call.resolve(result));
                        } else {
                            call.resolve(result);
                        }
                    }

                    @Override
                    public void rejectOnUiThread(
                        PluginCall call, String message, Exception ex) {
                        if (getActivity() != null) {
                            getActivity().runOnUiThread(() -> call.reject(message, ex));
                        } else {
                            call.reject(message, ex);
                        }
                    }

                    @Override
                    public void notifyTagDiscovered(JSObject event) {
                        if (getActivity() == null || getBridge() == null) {
                            return;
                        }
                        getActivity()
                            .runOnUiThread(
                                () -> {
                                    if (getBridge() != null) {
                                        notifyListeners("tagDiscovered", event);
                                    }
                                });
                    }

                    @Override
                    public void notifyDiagnostic(String level, String message, String kind) {
                        if (getBridge() == null) {
                            return;
                        }
                        JSObject event = new JSObject();
                        event.put("level", level);
                        event.put("message", message);
                        event.put("kind", kind);
                        if (getActivity() != null) {
                            getActivity()
                                .runOnUiThread(
                                    () -> {
                                        if (getBridge() != null) {
                                            notifyListeners("sessionDiagnostic", event);
                                        }
                                    });
                        } else {
                            notifyListeners("sessionDiagnostic", event);
                        }
                    }
                },
                nfcAdapter,
                nfcExecutor);
    }

    @PluginMethod
    public void isSupported(PluginCall call) {
        controller.isSupported(call);
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        controller.getStatus(call);
    }

    @PluginMethod
    public void showSettings(PluginCall call) {
        if (getActivity() == null) {
            call.reject("Activity is not available");
            return;
        }
        try {
            android.content.Intent intent =
                new android.content.Intent(android.provider.Settings.ACTION_NFC_SETTINGS);
            getActivity().startActivity(intent);
            call.resolve();
        } catch (Exception ex) {
            call.reject("Failed to open NFC settings", ex);
        }
    }

    @PluginMethod
    public void startSession(PluginCall call) {
        controller.startSession(call);
    }

    @PluginMethod
    public void stopSession(PluginCall call) {
        controller.stopSession(call);
    }

    @PluginMethod
    public void cancelStopSession(PluginCall call) {
        controller.cancelStopSession(call);
    }

    @PluginMethod
    public void prepareForNextTag(PluginCall call) {
        controller.prepareForNextTag(call);
    }

    @PluginMethod
    public void writeNdef(PluginCall call) {
        controller.writeNdef(call);
    }

    /** Called from MainActivity when a foreground NFC dispatch intent arrives. */
    public boolean handleNfcIntent(android.content.Intent intent) {
        if (controller == null) {
            return false;
        }
        return controller.handleDispatchIntent(intent);
    }

    @Override
    public void handleOnPause() {
        if (controller != null) {
            controller.onActivityPause();
        }
    }

    @Override
    public void handleOnResume() {
        if (controller != null) {
            controller.onActivityResume();
        }
    }
}
