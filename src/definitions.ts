import type { PluginListenerHandle } from "@capacitor/core";

export type SiegetagNfcTagFamily = "nfc-a" | "nfc-v";

export type NfcAvailabilityStatus = "NFC_OK" | "NFC_DISABLED" | "NO_NFC";

export type NativeNdefRecord = {
  tnf: number;
  type: number[];
  id: number[];
  payload: number[];
};

export type SiegetagNfcTagDiscoveredEvent = {
  id: number[];
  family: SiegetagNfcTagFamily;
  ndefMessage?: NativeNdefRecord[];
};

export type SiegetagNfcSessionDiagnosticEvent = {
  level: "info" | "error";
  message: string;
  kind?: "session" | "tag" | "io" | "drain";
};

export interface SiegetagNfcPlugin {
  isSupported(): Promise<{ supported: boolean; enabled?: boolean }>;
  getStatus(): Promise<{ status: NfcAvailabilityStatus }>;
  showSettings(): Promise<void>;
  startSession(options?: { alertMessage?: string }): Promise<void>;
  stopSession(options?: {
    waitForTagRemoval?: boolean;
  }): Promise<{ cancelled?: boolean }>;
  cancelStopSession(): Promise<{ cancelled: boolean }>;
  prepareForNextTag(): Promise<void>;
  writeNdef(options: {
    records: NativeNdefRecord[];
    allowFormat?: boolean;
  }): Promise<void>;
  addListener(
    eventName: "tagDiscovered",
    listenerFunc: (event: SiegetagNfcTagDiscoveredEvent) => void,
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: "sessionDiagnostic",
    listenerFunc: (event: SiegetagNfcSessionDiagnosticEvent) => void,
  ): Promise<PluginListenerHandle>;
}
