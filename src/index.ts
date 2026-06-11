import { registerPlugin } from "@capacitor/core";

import type { SeigetagNfcPlugin } from "./definitions";

export * from "./definitions";

export const SeigetagNfc = registerPlugin<SeigetagNfcPlugin>("SeigetagNfc", {
  web: () => import("./web").then((m) => new m.SeigetagNfcWeb()),
});
