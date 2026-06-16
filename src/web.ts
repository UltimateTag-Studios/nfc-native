import { WebPlugin } from "@capacitor/core";

import type { NfcAvailabilityStatus } from "./definitions";

export class SiegetagNfcWeb extends WebPlugin {
  async isSupported(): Promise<{ supported: boolean; enabled?: boolean }> {
    throw this.unavailable("NFC is not available on web");
  }

  async getStatus(): Promise<{ status: NfcAvailabilityStatus }> {
    throw this.unavailable("NFC is not available on web");
  }

  async showSettings(): Promise<void> {
    throw this.unavailable("NFC is not available on web");
  }

  async startSession(): Promise<void> {
    throw this.unavailable("NFC is not available on web");
  }

  async stopSession(): Promise<{ cancelled?: boolean }> {
    throw this.unavailable("NFC is not available on web");
  }

  async cancelStopSession(): Promise<{ cancelled: boolean }> {
    throw this.unavailable("NFC is not available on web");
  }

  async prepareForNextTag(): Promise<void> {
    throw this.unavailable("NFC is not available on web");
  }

  async writeNdef(): Promise<void> {
    throw this.unavailable("NFC is not available on web");
  }
}
