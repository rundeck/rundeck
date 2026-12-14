import { createApp } from "vue";
import ToastService from "primevue/toastservice";
import PtToast from "../../../library/components/primeVue/PtToast/PtToast.vue";
import { configurePrimeVue } from "../../../library/utilities/primeVueConfig";

/** Id of the element the page's toast host is mounted into. */
export const TOAST_HOST_ID = "rd-toast-host";

/**
 * Mounts the page's single toast region (PtToast) into <body>, so any bundle
 * can call `showToast()` without importing or placing a toast component.
 * Runs once per page from `central`, which every base-layout page loads.
 */
export function mountToastHost(doc: Document = document): void {
  if (doc.getElementById(TOAST_HOST_ID)) {
    return;
  }
  const el = doc.createElement("div");
  el.id = TOAST_HOST_ID;
  doc.body.appendChild(el);

  const app = createApp(PtToast);
  configurePrimeVue(app);
  app.use(ToastService);
  app.mount(el);
}
