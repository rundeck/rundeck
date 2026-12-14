import {
  getRundeckContext,
  getSynchronizerToken,
  RundeckBrowser,
} from "../../../library";
import { EventBus } from "../../../library";

import { RootStore } from "../../../library/stores/RootStore";
import { mountToastHost } from "./toastHost";

const context = getRundeckContext();
const token = getSynchronizerToken();

context.rundeckClient = new RundeckBrowser(
  token.TOKEN,
  token.URI,
  context.rdBase,
);
context.eventBus = EventBus;
context.rootStore = new RootStore(context.rundeckClient, context.appMeta);

// One toast region per page, so `showToast()` works from any bundle.
if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", () => mountToastHost());
} else {
  mountToastHost();
}
