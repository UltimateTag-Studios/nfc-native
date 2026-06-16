#import <Capacitor/Capacitor.h>

CAP_PLUGIN(SiegetagNfcPlugin, "SiegetagNfc",
           CAP_PLUGIN_METHOD(isSupported, CAPPluginReturnPromise);
           CAP_PLUGIN_METHOD(getStatus, CAPPluginReturnPromise);
           CAP_PLUGIN_METHOD(showSettings, CAPPluginReturnPromise);
           CAP_PLUGIN_METHOD(startSession, CAPPluginReturnPromise);
           CAP_PLUGIN_METHOD(stopSession, CAPPluginReturnPromise);
           CAP_PLUGIN_METHOD(writeNdef, CAPPluginReturnPromise);
)
