import { getRundeckContext } from "../../../rundeckService";

/** Event the page's toast host listens to on the shared Rundeck event bus. */
export const TOAST_EVENT = "ui:toast";

/** How long a success toast stays before closing itself, in milliseconds. */
export const SUCCESS_TOAST_LIFE = 3000;

/** A toast request. */
export interface ToastOptions {
  /** `success` renders the compact Message; `error` the Message with a title and detail. */
  severity: "success" | "info" | "warn" | "error";
  /** Main line (bold when a detail follows). */
  summary: string;
  /** Optional second part shown after the summary. */
  detail?: string;
  /**
   * Milliseconds before the toast closes itself. Defaults to
   * {@link SUCCESS_TOAST_LIFE} for success; other severities stay until closed.
   */
  life?: number;
  /** Toast region to show it in, when a page hosts more than one. */
  group?: string;
}

/**
 * Shows a toast in the page's toast host, from any bundle (Rundeck pages or
 * Pro widgets): the request travels on the window-wide Rundeck event bus, so
 * callers don't import or mount a toast component themselves.
 */
export function showToast(options: ToastOptions): void {
  const life =
    options.life ??
    (options.severity === "success" ? SUCCESS_TOAST_LIFE : undefined);
  getRundeckContext().eventBus.emit(TOAST_EVENT, { ...options, life });
}
