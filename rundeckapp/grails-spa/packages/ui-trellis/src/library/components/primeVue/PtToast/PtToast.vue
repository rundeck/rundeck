<template>
  <Toast
    class="pt-toast"
    :class="`pt-toast--${position}`"
    unstyled
    :position="position"
    :group="group"
    :base-z-index="baseZIndex"
    data-testid="pt-toast"
    @close="$emit('close', $event)"
    @life-end="$emit('life-end', $event)"
  >
    <template #container="{ message, closeCallback }">
      <div
        class="pt-toast__message"
        :class="{ 'pt-toast__message--compact': !message.detail }"
        data-testid="pt-toast-message"
      >
        <Message
          :severity="message.severity"
          :icon="iconFor(message.severity)"
          :closable="message.closable !== false"
          @close="closeCallback"
        >
          <span class="pt-toast__summary" data-testid="pt-toast-summary">
            {{ message.summary }}
          </span>
          <span
            v-if="message.detail"
            class="p-message-subtitle pt-toast__detail"
            data-testid="pt-toast-detail"
          >
            {{ message.detail }}
          </span>
        </Message>
      </div>
    </template>
  </Toast>
</template>

<script lang="ts">
import { defineComponent, type PropType } from "vue";
import Toast from "primevue/toast";
import Message from "primevue/message";
import type { ToastMessageOptions } from "primevue/toast";
import { useToast } from "primevue/usetoast";
import { getRundeckContext } from "../../../rundeckService";
import { TOAST_EVENT, type ToastOptions } from "./showToast";
import "../Message/message.scss";

const SEVERITY_ICONS: Record<string, string> = {
  success: "pi pi-check-circle",
  info: "pi pi-info-circle",
  warn: "pi pi-exclamation-triangle",
  error: "pi pi-times-circle",
};

/**
 * Toast region that renders each toast as the Rundeck-styled Message
 * (success = compact one-liner, error = bold title + detail), top-right by
 * default. It shows the toasts requested with `showToast()` on the shared
 * Rundeck event bus, so one instance per page serves every bundle; the page
 * host in `central` mounts it, callers never need to.
 */
export default defineComponent({
  name: "PtToast",
  components: { Toast, Message },
  props: {
    /** Where toasts appear on screen. */
    position: {
      type: String as PropType<
        | "top-right"
        | "top-left"
        | "top-center"
        | "bottom-right"
        | "bottom-left"
        | "bottom-center"
        | "center"
      >,
      default: "top-right",
    },
    /** Only shows toasts requested for this group, when a page has several regions. */
    group: {
      type: String,
      default: undefined,
    },
    /** Base z-index, so toasts stay above open modals. */
    baseZIndex: {
      type: Number,
      default: 0,
    },
  },
  emits: ["close", "life-end"],
  // useToast() is typed everywhere this compiles; `$toast` isn't declared in
  // every consumer's TypeScript setup (e.g. the Pro bundle).
  setup() {
    return { toast: useToast() };
  },
  mounted() {
    getRundeckContext().eventBus.on(TOAST_EVENT, this.onToastRequest);
  },
  unmounted() {
    getRundeckContext().eventBus.off(TOAST_EVENT, this.onToastRequest);
  },
  methods: {
    /** Adds a toast requested on the event bus. */
    onToastRequest(options: ToastOptions) {
      if ((options.group ?? undefined) !== this.group) {
        return;
      }
      const message: ToastMessageOptions = {
        severity: options.severity,
        summary: options.summary,
        detail: options.detail,
        life: options.life,
        group: options.group,
      };
      this.toast.add(message);
    },
    /** Message icon for a severity. */
    iconFor(severity: string | undefined): string | undefined {
      return severity ? SEVERITY_ICONS[severity] : undefined;
    },
  },
});
</script>

<!-- eslint-disable-next-line vue/enforce-style-attribute -- PrimeVue teleports the toast to <body>, outside scoped styles -->
<style lang="scss">
// The toast is PrimeVue's Toast in unstyled mode: PrimeVue only queues and
// times the messages, every toast looks exactly like the Rundeck Message.
// So the only styles here are placement, stacking and the Message fixes below.
.pt-toast {
  position: fixed;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: calc(100vw - 40px);

  &--top-right {
    top: 20px;
    right: 20px;
    align-items: flex-end;
  }

  &--top-left {
    top: 20px;
    left: 20px;
    align-items: flex-start;
  }

  &--top-center {
    top: 20px;
    left: 50%;
    align-items: center;
    transform: translateX(-50%);
  }

  &--bottom-right {
    right: 20px;
    bottom: 20px;
    align-items: flex-end;
  }

  &--bottom-left {
    bottom: 20px;
    left: 20px;
    align-items: flex-start;
  }

  &--bottom-center {
    bottom: 20px;
    left: 50%;
    align-items: center;
    transform: translateX(-50%);
  }

  &--center {
    top: 50%;
    left: 50%;
    align-items: center;
    transform: translate(-50%, -50%);
  }

  .pt-toast__message {
    min-width: 320px;
    max-width: 640px;

    .p-message {
      box-shadow: 0 2px 8px rgba(0, 0, 0, 0.12);
    }
  }

  // Every row in the Message is centred on one line: icon, text, close.
  .p-message-content,
  .p-message-text {
    display: flex;
    align-items: center;
  }

  // Message sizes its text in rem, which the app's 10px root font shrinks.
  .p-message-text {
    gap: 8px;
    font-size: 14px;
    line-height: 21px;
  }

  // Padding from the QA frames (rounded): the error Message is the full size,
  // success the compact one-liner. Message's own padding is in rem, too small here.
  .pt-toast__message .p-message-content {
    padding: 18px 24px;
  }

  .pt-toast__message--compact .p-message-content {
    padding: 10px 12px;
  }

  .pt-toast__summary {
    font-weight: var(--fontWeights-bold);
  }

  .pt-toast__message--compact .pt-toast__summary {
    font-weight: var(--fontWeights-normal);
  }
}
</style>
