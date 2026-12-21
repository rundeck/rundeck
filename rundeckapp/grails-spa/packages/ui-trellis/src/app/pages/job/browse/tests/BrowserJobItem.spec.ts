import { mount } from "@vue/test-utils";

const mockEmit = jest.fn();

jest.mock("@/library", () => ({
  getRundeckContext: () => ({
    rdBase: "http://localhost:4440",
    projectName: "testProject",
    eventBus: {
      emit: mockEmit,
      on: jest.fn(),
      off: jest.fn(),
    },
  }),
}));

jest.mock("@/library/stores/JobPageStore", () => ({
  JobPageStoreInjectionKey: Symbol("JobPageStore"),
}));

import BrowserJobItem from "../tree/BrowserJobItem.vue";

const job = {
  id: "job-1",
  uuid: "job-1",
  jobName: "testB",
  groupPath: "ops",
  description: "",
  meta: [],
};

const mountItem = (provide: Record<string, unknown> = {}) =>
  mount(BrowserJobItem, {
    props: { job },
    global: {
      provide: {
        showJobsAsLinks: false,
        ...provide,
      },
      stubs: {
        UiSocket: true,
      },
    },
  });

describe("BrowserJobItem job selection", () => {
  beforeEach(() => {
    mockEmit.mockClear();
  });

  it("emits a scoped selection when a form provides a scope", async () => {
    const wrapper = mountItem({ jobSelectionScope: "r_1_" });

    await wrapper.find('[data-testid="browser-job-select"]').trigger("click");

    expect(mockEmit).toHaveBeenCalledWith(
      "browser-job-item-selection:r_1_",
      job,
    );
    expect(mockEmit).not.toHaveBeenCalledWith(
      "browser-job-item-selection",
      job,
    );
  });

  it("emits the global selection when no form scope is provided", async () => {
    const wrapper = mountItem();

    await wrapper.find('[data-testid="browser-job-select"]').trigger("click");

    expect(mockEmit).toHaveBeenCalledWith("browser-job-item-selection", job);
  });
});
