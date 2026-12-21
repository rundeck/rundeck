import {
  i18nMocks,
  mockEventBus,
  mockReports,
  rundeckClientMock,
  rundeckServiceMock,
  mockQueryRunning,
  mockQueryExecutions,
} from "../mocks/mock";
import { flushPromises, shallowMount } from "@vue/test-utils";
import { cloneDeep } from "lodash";
import { Btn, Modal } from "uiv";
import ActivityList from "../activityList.vue";
import ActivityFilter from "../activityFilter.vue";
import ActivityListEaTable from "../ActivityListEaTable.vue";
import OffsetPagination from "../../../../library/components/utils/OffsetPagination.vue";
import { loadJsonData } from "../../../utilities/loadJsonData";
import { api } from "../../../../library/services/api";

jest.mock("../../../../library/services/executions", () => ({
  queryRunning: mockQueryRunning,
  getExecutions: mockQueryExecutions,
}));
jest.mock("../../../../library/rundeckService", () => rundeckServiceMock);
jest.mock("@rundeck/client", () => rundeckClientMock);
jest.mock("../../../../library/services/api", () => ({
  api: { post: jest.fn(), get: jest.fn(), put: jest.fn() },
}));
jest.mock("../../../utilities/loadJsonData", () => ({
  loadJsonData: jest.fn(),
}));

const mountActivityList = async (uiType: string, alphaUi = true) => {
  (loadJsonData as jest.Mock).mockReturnValue({ uiType });
  (api.get as jest.Mock).mockImplementation(async (url: string) =>
    url === "/feature/alphaUi" ? { data: { enabled: alphaUi } } : { data: {} },
  );
  const wrapper = shallowMount(ActivityList, {
    props: { eventBus: mockEventBus, displayMode: "mode" },
    global: {
      components: { OffsetPagination, Modal, Btn },
      stubs: { modal: false, btn: false, "i18n-t": true, ProgressBar: true },
      mocks: { ...i18nMocks },
      directives: { tooltip: () => {} },
    },
  });
  await flushPromises();
  return wrapper;
};

describe("ActivityList new history table behind alphaUi", () => {
  beforeEach(() => {
    mockQueryRunning.mockResolvedValue({
      results: [],
      paging: { max: 20, offset: 0, total: 0, count: 0 },
    });
    mockQueryExecutions.mockResolvedValue({
      results: cloneDeep(mockReports),
      paging: { max: 10, offset: 0, total: 20, count: 2 },
    });
  });

  afterEach(() => {
    jest.clearAllMocks();
  });

  it("shows the new table on a next UI page when alphaUi is on", async () => {
    const wrapper = await mountActivityList("next", true);

    expect(wrapper.findComponent(ActivityListEaTable).exists()).toBe(true);
    expect(
      wrapper.find('[data-testid="activity-list-history-rows"]').exists(),
    ).toBe(false);
  });

  it("keeps the legacy table on a next UI page when alphaUi is off", async () => {
    const wrapper = await mountActivityList("next", false);

    expect(wrapper.findComponent(ActivityListEaTable).exists()).toBe(false);
    expect(
      wrapper.find('[data-testid="activity-list-history-rows"]').exists(),
    ).toBe(true);
    expect(wrapper.findComponent(OffsetPagination).exists()).toBe(true);
  });

  it("keeps the legacy table on a legacy page even when alphaUi is on", async () => {
    const wrapper = await mountActivityList("current", true);

    expect(wrapper.findComponent(ActivityListEaTable).exists()).toBe(false);
    expect(
      wrapper.find('[data-testid="activity-list-history-rows"]').exists(),
    ).toBe(true);
    expect(api.get).not.toHaveBeenCalledWith("/feature/alphaUi");
  });
});

describe("ActivityList next UI table", () => {
  beforeEach(() => {
    mockQueryRunning.mockResolvedValue({
      results: [],
      paging: { max: 20, offset: 0, total: 0, count: 0 },
    });
    mockQueryExecutions.mockResolvedValue({
      results: cloneDeep(mockReports),
      paging: { max: 10, offset: 0, total: 20, count: 2 },
    });
  });

  afterEach(() => {
    jest.clearAllMocks();
  });

  it("keeps the legacy history table when the next UI is off", async () => {
    const wrapper = await mountActivityList("current");

    expect(wrapper.findComponent(ActivityListEaTable).exists()).toBe(false);
    expect(
      wrapper.find('[data-testid="activity-list-history-rows"]').exists(),
    ).toBe(true);
    expect(wrapper.findComponent(OffsetPagination).exists()).toBe(true);
  });

  it("renders the shared table with the Activity columns in the next UI", async () => {
    const wrapper = await mountActivityList("next");
    const table = wrapper.findComponent(ActivityListEaTable);

    expect(table.exists()).toBe(true);
    expect(table.props("columns")).toEqual([
      "status",
      "dateEnded",
      "nodes",
      "duration",
      "user",
      "title",
      "args",
      "id",
    ]);
    expect(table.props("showRelativeDate")).toBe(true);
    expect(table.props("legacyRowClasses")).toBe(true);
    expect(table.props("middleClickOpensTab")).toBe(true);
    expect(table.props("executionLinkTarget")).toBe("_self");
    expect(wrapper.find('[data-testid="page-info"]').exists()).toBe(false);
    expect(table.props("showToolbar")).toBe(false);
    expect(table.props("selectable")).toBe(false);
    expect(table.props("selectedIds")).toEqual([]);
    expect(table.props("reports")).toHaveLength(mockReports.length);
    expect(
      wrapper.find('[data-testid="activity-list-history-rows"]').exists(),
    ).toBe(false);
    expect(wrapper.findComponent(OffsetPagination).exists()).toBe(false);
  });

  it("navigates to the execution permalink when a row is clicked in the next UI", async () => {
    const wrapper = await mountActivityList("next");
    const permalink = "/project/aaa/execution/show/42";

    await wrapper
      .findComponent(ActivityListEaTable)
      .vm.$emit("row-click", { ...cloneDeep(mockReports[0]), permalink });
    await flushPromises();

    expect(window.location.pathname).toBe(permalink);
  });

  it("renders the columns a page asks for", async () => {
    (loadJsonData as jest.Mock).mockReturnValue({ uiType: "next" });
    const wrapper = shallowMount(ActivityList, {
      props: {
        eventBus: mockEventBus,
        nextUiColumns: ["status", "id", "title"],
      },
      global: {
        components: { OffsetPagination, Modal, Btn },
        stubs: { modal: false, btn: false, "i18n-t": true, ProgressBar: true },
        mocks: { ...i18nMocks },
        directives: { tooltip: () => {} },
      },
    });
    await flushPromises();

    expect(wrapper.findComponent(ActivityListEaTable).props("columns")).toEqual(
      ["status", "id", "title"],
    );
  });

  it("does not request execution summaries unless the page asks", async () => {
    await mountActivityList("next");

    expect(mockQueryExecutions).toHaveBeenLastCalledWith(
      expect.anything(),
      expect.not.objectContaining({ executionSummary: "true" }),
    );
  });

  it("requests the sorted page from the executions API", async () => {
    const wrapper = await mountActivityList("next");

    await wrapper.findComponent(ActivityListEaTable).vm.$emit("page", {
      offset: 0,
      max: 20,
      sortField: "dateEnded",
      sortOrder: 1,
    });
    await flushPromises();

    expect(mockQueryExecutions).toHaveBeenLastCalledWith(
      expect.anything(),
      expect.objectContaining({
        offset: 0,
        max: 20,
        sortBy: "dateCompleted",
        sortOrder: "ascending",
      }),
    );
  });

  it("feeds the table selection into the existing bulk delete flow", async () => {
    const wrapper = await mountActivityList("next");

    await wrapper
      .find('[data-testid="activity-list-bulk-delete"]')
      .trigger("click");
    const table = wrapper.findComponent(ActivityListEaTable);
    expect(table.props("selectable")).toBe(true);

    await table.vm.$emit("update:selectedIds", [42]);

    expect(
      wrapper.findComponent(ActivityListEaTable).props("selectedIds"),
    ).toEqual([42]);
    expect(
      wrapper
        .find('[data-testid="delete-selected-executions"]')
        .attributes("disabled"),
    ).toBeUndefined();
  });

  it("ignores a superseded history response", async () => {
    const wrapper = await mountActivityList("next");
    let resolveOlder: (value: unknown) => void = () => undefined;
    mockQueryExecutions
      .mockReturnValueOnce(
        new Promise((resolve) => {
          resolveOlder = resolve;
        }),
      )
      .mockResolvedValueOnce({
        results: [{ ...cloneDeep(mockReports[0]), id: 99 }],
        paging: { max: 10, offset: 10, total: 20, count: 1 },
      });
    const table = wrapper.findComponent(ActivityListEaTable);

    await table.vm.$emit("page", { offset: 0, max: 10 });
    await table.vm.$emit("page", { offset: 10, max: 10 });
    await flushPromises();
    resolveOlder({
      results: cloneDeep(mockReports),
      paging: { max: 10, offset: 0, total: 20, count: 2 },
    });
    await flushPromises();

    expect(
      wrapper
        .findComponent(ActivityListEaTable)
        .props("reports")
        .map((report: { id: number }) => report.id),
    ).toEqual([99]);
  });

  it("clears the history error after a successful retry", async () => {
    mockQueryExecutions.mockRejectedValueOnce(new Error("boom"));
    const wrapper = await mountActivityList("next");
    expect(wrapper.find('[data-testid="error-message"]').exists()).toBe(true);

    await wrapper
      .findComponent(ActivityListEaTable)
      .vm.$emit("page", { offset: 0, max: 10 });
    await flushPromises();

    expect(wrapper.find('[data-testid="error-message"]').exists()).toBe(false);
  });

  it("pins running executions in the shared table instead of the legacy one", async () => {
    mockQueryRunning.mockResolvedValue({
      results: [{ ...cloneDeep(mockReports[0]), id: 501, status: "running" }],
      paging: { max: 20, offset: 0, total: 1, count: 1 },
    });
    const wrapper = await mountActivityList("next");

    expect(
      wrapper
        .findComponent(ActivityListEaTable)
        .props("pinnedReports")
        .map((report: { id: number }) => report.id),
    ).toEqual([501]);
    expect(
      wrapper.find('[data-testid="activity-list-running-rows"]').exists(),
    ).toBe(false);
    expect(
      wrapper.find('[data-testid="activity-list-legacy-table"]').exists(),
    ).toBe(false);
  });

  it("treats user filters, not the job context, as active filters", async () => {
    const wrapper = await mountActivityList("next");
    const vm = wrapper.vm as unknown as {
      query: Record<string, string>;
    };

    vm.query = { ...vm.query, jobIdFilter: "job-1" };
    await wrapper.vm.$nextTick();
    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(false);

    vm.query = { ...vm.query, recentFilter: "1d" };
    await wrapper.vm.$nextTick();
    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(true);
  });

  it("clears user filters but keeps the job context", async () => {
    const wrapper = await mountActivityList("next");
    const vm = wrapper.vm as unknown as {
      query: Record<string, string>;
    };
    vm.query = {
      ...vm.query,
      jobIdFilter: "job-1",
      recentFilter: "1d",
      statFilter: "fail",
    };
    await flushPromises();
    mockQueryExecutions.mockClear();

    await wrapper.findComponent(ActivityListEaTable).vm.$emit("clear-filters");
    await flushPromises();

    expect(vm.query.jobIdFilter).toBe("job-1");
    expect(vm.query.recentFilter).toBe("");
    expect(vm.query.statFilter).toBe("");
    expect(mockQueryExecutions).toHaveBeenCalled();
  });

  it("keeps the Commands page's adhoc context when clearing filters", async () => {
    const wrapper = await mountActivityList("next");
    const vm = wrapper.vm as unknown as { query: Record<string, unknown> };
    vm.query = { ...vm.query, adhoc: true, statFilter: "fail" };
    await flushPromises();

    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(true);

    await wrapper.findComponent(ActivityListEaTable).vm.$emit("clear-filters");
    await flushPromises();

    expect(vm.query.adhoc).toBe(true);
    expect(vm.query.statFilter).toBe("");
    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(false);
  });

  it("treats a job ID as a user filter on the Activity page", async () => {
    (loadJsonData as jest.Mock).mockReturnValue({ uiType: "next" });
    const wrapper = shallowMount(ActivityList, {
      props: { eventBus: mockEventBus, isActivityPage: true },
      global: {
        components: { OffsetPagination, Modal, Btn },
        stubs: { modal: false, btn: false, "i18n-t": true, ProgressBar: true },
        mocks: { ...i18nMocks },
        directives: { tooltip: () => {} },
      },
    });
    await flushPromises();
    const vm = wrapper.vm as unknown as { query: Record<string, string> };
    vm.query = { ...vm.query, jobIdFilter: "job-1" };
    await flushPromises();

    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(true);

    await wrapper.findComponent(ActivityListEaTable).vm.$emit("clear-filters");
    await flushPromises();

    expect(vm.query.jobIdFilter).toBe("");
  });

  it("surfaces running-executions load errors in the next UI independently of history reloads", async () => {
    mockQueryRunning.mockRejectedValueOnce(
      new Error("running endpoint unavailable"),
    );
    const wrapper = await mountActivityList("next");

    expect(wrapper.find('[data-testid="error-message"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="error-message"]').text()).toContain(
      "running endpoint unavailable",
    );

    await wrapper
      .findComponent(ActivityListEaTable)
      .vm.$emit("page", { offset: 0, max: 10 });
    await flushPromises();
    await wrapper.vm.$nextTick();

    expect(wrapper.find('[data-testid="error-message"]').exists()).toBe(true);
  });

  it("ignores disabled date-filter flags and saved-filter metadata when checking active filters", async () => {
    const wrapper = await mountActivityList("next");

    await wrapper.findComponent(ActivityFilter).vm.$emit("update:modelValue", {
      filterName: "My Saved Filter",
      dostartafterFilter: "false",
      dostartbeforeFilter: "false",
      doendafterFilter: "false",
      doendbeforeFilter: "false",
    });
    await flushPromises();
    await wrapper.vm.$nextTick();

    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(false);
  });

  it('treats a search for the literal text "false" as an active filter', async () => {
    const wrapper = await mountActivityList("next");

    await wrapper.findComponent(ActivityFilter).vm.$emit("update:modelValue", {
      titleFilter: "false",
    });
    await flushPromises();
    await wrapper.vm.$nextTick();

    expect(
      wrapper.findComponent(ActivityListEaTable).props("hasActiveFilters"),
    ).toBe(true);
  });

  it("ignores clicks on pinned active rows while in bulk edit mode", async () => {
    mockQueryRunning.mockResolvedValue({
      results: [
        { ...cloneDeep(mockReports[0]), id: "501", status: "running" },
        { ...cloneDeep(mockReports[0]), id: "502", status: "queued" },
        { ...cloneDeep(mockReports[0]), id: "503", status: "scheduled" },
      ],
      paging: { max: 20, offset: 0, total: 3, count: 3 },
    });
    const wrapper = await mountActivityList("next");
    await wrapper
      .find('[data-testid="activity-list-bulk-delete"]')
      .trigger("click");

    const table = wrapper.findComponent(ActivityListEaTable);
    expect(table.props("selectable")).toBe(true);
    await table.vm.$emit("row-click", { id: "501", status: "running" });
    await table.vm.$emit("row-click", { id: "502", status: "queued" });
    await table.vm.$emit("row-click", { id: "503", status: "scheduled" });
    await table.vm.$emit("row-click", { id: "42", status: "succeeded" });
    await wrapper.vm.$nextTick();

    expect(table.props("selectedIds")).toEqual([42]);
  });
});
