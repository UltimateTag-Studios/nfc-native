import { registerPlugin } from "@capacitor/core";

import type { SiegetagNfcPlugin } from "./definitions";

export * from "./definitions";

export const SiegetagNfc = registerPlugin<SiegetagNfcPlugin>("SiegetagNfc", {
  web: () => import("./web").then((m) => new m.SiegetagNfcWeb()),
});
