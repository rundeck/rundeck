import { flushPromises, mount } from "@vue/test-utils";
import mitt from "mitt";
import PrimeVue from "primevue/config";
import ToastService from "primevue/toastservice";
import PtToast from "../PtToast.vue";
import { showToast, SUCCESS_TOAST_LIFE } from "../showToast";

const bus = mitt();

jest.mock("../../../../rundeckService", () => ({
  getRundeckContext: () => ({ eventBus: bus }),
}));

const mounted: ReturnType<typeof mount>[] = [];

const createWrapper = async (props: Record<string, unknown> = {}) => {
  const wrapper = mount(PtToast, {
    props,
    attachTo: document.body,
    global: { plugins: [PrimeVue, ToastService] },
  });
  mounted.push(wrapper);
  await flushPromises();
  return wrapper;
};

const toastMessages = () =>
  Array.from(
    document.body.querySelectorAll<HTMLElement>(
      '[data-testid="pt-toast-message"]',
    ),
  );

const onlyToast = () => {
  const messages = toastMessages();
  if (messages.length !== 1) {
    throw new Error(`expected one toast, found ${messages.length}`);
  }
  return messages[0];
};

const textOf = (root: HTMLElement, testId: string) => {
  const el = root.querySelector(`[data-testid="${testId}"]`);
  if (!el) {
    throw new Error(`${testId} not rendered`);
  }
  return String(el.textContent).trim();
};

describe("PtToast", () => {
  afterEach(() => {
    mounted.splice(0).forEach((wrapper) => wrapper.unmount());
    jest.useRealTimers();
  });

  it("shows a success toast as the compact success Message", async () => {
    await createWrapper();

    showToast({ severity: "success", summary: "Step discarded" });
    await flushPromises();

    const toast = onlyToast();
    expect(toast.querySelector(".p-message.p-message-success")).not.toBeNull();
    expect(toast.classList).toContain("pt-toast__message--compact");
    expect(textOf(toast, "pt-toast-summary")).toBe("Step discarded");
    expect(toast.querySelector('[data-testid="pt-toast-detail"]')).toBeNull();
    expect(toast.querySelector(".pi-check-circle")).not.toBeNull();
  });

  it("shows an error toast as the danger Message with title, detail and close", async () => {
    await createWrapper();

    showToast({
      severity: "error",
      summary: "Failed to discard step",
      detail: "Something went wrong. Please try again.",
    });
    await flushPromises();

    const toast = onlyToast();
    expect(toast.querySelector(".p-message.p-message-error")).not.toBeNull();
    expect(toast.classList).not.toContain("pt-toast__message--compact");
    expect(textOf(toast, "pt-toast-summary")).toBe("Failed to discard step");
    expect(textOf(toast, "pt-toast-detail")).toBe(
      "Something went wrong. Please try again.",
    );
    expect(toast.querySelector(".pi-times-circle")).not.toBeNull();
    expect(toast.querySelector(".p-message-close-button")).not.toBeNull();
  });

  it("removes the toast and emits close when the user closes it", async () => {
    const wrapper = await createWrapper();
    showToast({ severity: "error", summary: "Failed to clear steps" });
    await flushPromises();

    const close = onlyToast().querySelector<HTMLElement>(
      ".p-message-close-button",
    );
    if (!close) {
      throw new Error("close button not rendered");
    }
    close.click();
    await flushPromises();

    expect(toastMessages()).toHaveLength(0);
    expect(wrapper.emitted("close")).toHaveLength(1);
  });

  it("closes a success toast on its own after its life and emits life-end", async () => {
    jest.useFakeTimers();
    const wrapper = await createWrapper();
    showToast({ severity: "success", summary: "Output cleared" });
    await flushPromises();
    expect(toastMessages()).toHaveLength(1);

    jest.advanceTimersByTime(SUCCESS_TOAST_LIFE);
    await flushPromises();

    expect(toastMessages()).toHaveLength(0);
    expect(wrapper.emitted("life-end")).toHaveLength(1);
  });

  it("keeps an error toast until it is closed", async () => {
    jest.useFakeTimers();
    await createWrapper();
    showToast({ severity: "error", summary: "Failed to delete executions" });
    await flushPromises();

    jest.advanceTimersByTime(SUCCESS_TOAST_LIFE * 10);
    await flushPromises();

    expect(toastMessages()).toHaveLength(1);
  });

  it("only shows toasts requested for its own group", async () => {
    await createWrapper({ group: "side" });

    showToast({ severity: "success", summary: "Main region" });
    showToast({ severity: "success", summary: "Side region", group: "side" });
    await flushPromises();

    expect(textOf(onlyToast(), "pt-toast-summary")).toBe("Side region");
  });

  it("stops listening once unmounted", async () => {
    const wrapper = await createWrapper();
    wrapper.unmount();
    mounted.splice(mounted.indexOf(wrapper), 1);

    showToast({ severity: "success", summary: "Nobody listening" });
    await flushPromises();

    expect(toastMessages()).toHaveLength(0);
  });
});
