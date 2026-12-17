import type { Meta, StoryObj } from "@storybook/vue3";
import PtToast from "./PtToast.vue";
import PtButton from "../PtButton/PtButton.vue";
import { showToast } from "./showToast";
import { EventBus } from "../../../utilities/vueEventBus";

// Storybook has no Rundeck page context; give showToast() the shared bus the
// app's `central` bundle would normally provide.
const win = window as unknown as { _rundeck?: Record<string, unknown> };
win._rundeck = { ...(win._rundeck || {}), eventBus: EventBus };

const meta: Meta<typeof PtToast> = {
  title: "Toast",
  component: PtToast,
  parameters: {
    componentSubtitle:
      "Toasts rendered as the Rundeck Message: success is the compact one-liner, error has a title and detail. On real pages one PtToast is mounted per page; call showToast() from anywhere.",
    actions: { disable: true },
    controls: { disable: true },
  },
  argTypes: {
    position: {
      options: [
        "top-right",
        "top-left",
        "top-center",
        "bottom-right",
        "bottom-left",
        "bottom-center",
        "center",
      ],
      control: { type: "select" },
      description: "Where toasts appear. Default `top-right`.",
    },
    group: {
      control: { type: "text" },
      description:
        "Only shows toasts requested with the same `group`, for pages with more than one region.",
    },
    baseZIndex: {
      control: { type: "number" },
      description: "Base z-index, so toasts stay above open modals.",
    },
    onClose: {
      description: "`close`: the user closed a toast.",
    },
    onLifeEnd: {
      description: "`life-end`: a toast closed on its own after its `life`.",
    },
  },
};

export default meta;

type Story = StoryObj<typeof PtToast>;

const render =
  (buttons: { label: string; onClick: () => void }[]): Story["render"] =>
  (args) => ({
    components: { PtToast, PtButton },
    setup() {
      return { args, buttons };
    },
    template: `<div>
      <PtToast v-bind="args" />
      <PtButton v-for="b in buttons" :key="b.label" :label="b.label" style="margin-right: 8px" @click="b.onClick" />
    </div>`,
  });

export const Playground: Story = {
  name: "Playground",
  tags: ["!dev"],
  render: render([
    {
      label: "Show success",
      onClick: () =>
        showToast({ severity: "success", summary: "Step discarded" }),
    },
    {
      label: "Show error",
      onClick: () =>
        showToast({
          severity: "error",
          summary: "Failed to discard step",
          detail: "Something went wrong. Please try again.",
        }),
    },
  ]),
};

/** Compact success Message; closes itself after 3 seconds. */
export const Success: Story = {
  render: render([
    {
      label: "Show success",
      onClick: () =>
        showToast({ severity: "success", summary: "Step discarded" }),
    },
  ]),
};

/** Danger Message with a title and detail; stays until closed. */
export const Error: Story = {
  render: render([
    {
      label: "Show error",
      onClick: () =>
        showToast({
          severity: "error",
          summary: "Failed to discard step",
          detail: "Something went wrong. Please try again.",
        }),
    },
  ]),
};

/** Several toasts stack in the top-right corner. */
export const Stacked: Story = {
  render: render([
    {
      label: "Show three",
      onClick: () => {
        showToast({ severity: "success", summary: "Output cleared" });
        showToast({ severity: "success", summary: "Deleted 3 executions" });
        showToast({
          severity: "error",
          summary: "Failed to delete executions",
          detail: "Something went wrong. Please try again.",
        });
      },
    },
  ]),
};
