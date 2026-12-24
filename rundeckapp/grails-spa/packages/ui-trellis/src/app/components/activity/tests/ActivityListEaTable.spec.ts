import { enableAutoUnmount, mount } from "@vue/test-utils";
import Column from "primevue/column";
import ActivityListEaTable from "../ActivityListEaTable.vue";
import PtDataTable from "../../../../library/components/primeVue/PtDataTable/PtDataTable.vue";
import PtSelect from "../../../../library/components/primeVue/PtSelect/PtSelect.vue";
import { i18nMocks, mockReports } from "../mocks/mock";

interface MountOptions {
  props?: Record<string, unknown>;
}

const report = mockReports[0];
const emptyPage = { offset: 0, max: 10, total: 0 };

const createWrapper = async (options: MountOptions = {}) => {
  const wrapper = mount(ActivityListEaTable, {
    props: {
      reports: [report],
      pagination: { offset: 0, max: 10, total: 1 },
      loading: false,
      selectedIds: [],
      ...options.props,
    },
    global: {
      mocks: i18nMocks,
    },
  });
  await wrapper.vm.$nextTick();
  return wrapper;
};

/** A report with explicit start/end times, for duration and date cells. */
const timedReport = (startedMs: number, endedMs: number) => ({
  ...report,
  dateStarted: { unixtime: startedMs, date: new Date(startedMs).toISOString() },
  dateEnded: { unixtime: endedMs, date: new Date(endedMs).toISOString() },
});

/** Column fields in render order. */
const columnFields = (wrapper: Awaited<ReturnType<typeof createWrapper>>) =>
  wrapper.findAllComponents(Column).map((column) => column.props("field"));

describe("ActivityListEaTable", () => {
  enableAutoUnmount(afterEach);

  describe("layout", () => {
    const runningRow = () => ({
      ...report,
      id: 77,
      status: "running",
      dateEnded: undefined,
      dateStarted: {
        unixtime: Date.now() - 60000,
        date: new Date(Date.now() - 60000).toISOString(),
      },
      job: { ...report.job, averageDuration: 120000 },
    });

    it("leads with the execution ID column", async () => {
      const wrapper = await createWrapper({
        props: {
          selectable: false,
          columns: ["status", "id", "dateEnded", "duration"],
        },
      });

      expect(columnFields(wrapper)).toEqual([
        "id",
        "status",
        "dateEnded",
        "duration",
      ]);
    });

    it("keeps the consumer's column order when there is no execution ID column", async () => {
      const wrapper = await createWrapper({
        props: {
          selectable: false,
          columns: ["status", "dateEnded", "duration"],
        },
      });

      expect(columnFields(wrapper)).toEqual([
        "status",
        "dateEnded",
        "duration",
      ]);
    });

    it("drops the progress bar and percentage on running rows and explains them in a tooltip", async () => {
      const wrapper = await createWrapper({
        props: {
          reports: [],
          pinnedReports: [runningRow()],
          columns: ["status", "id", "duration"],
        },
      });

      expect(
        wrapper
          .find('[data-testid="activity-ea-progress-77"]')
          .findComponent({ name: "ProgressBar" })
          .exists(),
      ).toBe(false);
      const label = wrapper.find('[data-testid="activity-ea-active-label-77"]');
      expect(label.text()).toBe("Running");
      expect(label.attributes("title")).toMatch(
        /^Started: .+, Estimated Finish: .+/,
      );
      expect(
        wrapper
          .find('[data-testid="activity-ea-status-77"]')
          .attributes("title"),
      ).toBe(label.attributes("title"));
    });
  });

  it("renders the default Ad Hoc Step table", async () => {
    const wrapper = await createWrapper();
    const link = wrapper.find('[data-testid="activity-ea-execution-42"]');

    expect(
      wrapper.find('[data-testid="activity-ea-execution-count"]').text(),
    ).toBe("1 Execution");
    expect(wrapper.find('[data-testid="activity-ea-time-filter"]').text()).toBe(
      "Any time",
    );
    expect(
      wrapper.find('[data-testid="activity-ea-saved-filters"]').text(),
    ).toBe("Saved Filters");
    expect(
      wrapper
        .findAll('[data-testid^="activity-ea-header-"]')
        .map((header) => header.text()),
    ).toEqual([
      "Execution",
      "Date/Time",
      "Plugin",
      "Nodes",
      "Duration",
      "Executor",
    ]);
    expect(link.text()).toBe("#42");
    expect(link.attributes("target")).toBe("_blank");
    expect(link.attributes("rel")).toBe("noopener noreferrer");
    expect(wrapper.find('[data-testid="activity-ea-select-42"]').exists()).toBe(
      true,
    );
    expect(
      wrapper.find('[data-testid="activity-ea-data-table"]').text(),
    ).toContain("Showing 1 to 1 of 1 executions");
    expect(wrapper.findComponent(PtDataTable).props()).toMatchObject({
      paginator: true,
      alwaysShowPaginator: true,
      rowsPerPageOptions: [10, 20, 50],
      paginatorTemplate:
        "CurrentPageReport FirstPageLink PrevPageLink PageLinks NextPageLink LastPageLink RowsPerPageDropdown",
    });
    // Only columns backed by persisted fields sort on the server.
    expect(
      wrapper.findAllComponents(Column).map((column) => ({
        field: column.props("field"),
        sortable: column.props("sortable"),
      })),
    ).toEqual([
      { field: "id", sortable: true },
      { field: "dateEnded", sortable: true },
      { field: "plugin", sortable: false },
      { field: "nodes", sortable: false },
      { field: "duration", sortable: false },
      { field: "user", sortable: true },
    ]);
  });

  it.each([
    {
      name: "the server-backed result range",
      pagination: { offset: 0, max: 10, total: 30 },
      report: "Showing 1 to 10 of 30 executions",
      rowsPerPage: [10, 20, 50],
      totalRecords: 30,
    },
    {
      name: "the configured page size among the page sizes",
      pagination: { offset: 0, max: 30, total: 1 },
      report: "Showing 1 to 1 of 1 executions",
      rowsPerPage: [10, 20, 30, 50],
      totalRecords: 1,
    },
    {
      name: "a zero total while the count is unknown (-1)",
      pagination: { offset: 0, max: 10, total: -1 },
      report: null,
      rowsPerPage: [10, 20, 50],
      totalRecords: 0,
    },
  ])("reports $name", async (scenario) => {
    const wrapper = await createWrapper({
      props: {
        pagination: scenario.pagination,
        loading: scenario.report === null,
      },
    });
    const table = wrapper.findComponent(PtDataTable);

    if (scenario.report) {
      expect(
        wrapper.find('[data-testid="activity-ea-data-table"]').text(),
      ).toContain(scenario.report);
    }
    expect(table.props("rowsPerPageOptions")).toEqual(scenario.rowsPerPage);
    expect(table.props("totalRecords")).toBe(scenario.totalRecords);
  });

  it.each([
    { started: 0, ended: 8_000, text: "8s" },
    { started: 0, ended: 61_552, text: "1m 1s" },
    { started: 0, ended: 120_000, text: "2m" },
    { started: 0, ended: 3_900_000, text: "1h 5m" },
    { started: 0, ended: 7_200_000, text: "2h" },
  ])(
    "formats a duration of $ended ms as $text",
    async ({ started, ended, text }) => {
      const wrapper = await createWrapper({
        props: { reports: [timedReport(started, ended)] },
      });

      expect(
        wrapper.find('[data-testid="activity-ea-duration-42"]').text(),
      ).toBe(text);
    },
  );

  it("shows the plugin icon and title", async () => {
    const wrapper = await createWrapper({
      props: {
        reports: [
          {
            ...report,
            plugin: {
              title: "Jira / Issue / Comment",
              iconUrl: "/plugin/icon/WorkflowNodeStep/jira-comment",
            },
          },
        ],
      },
    });

    expect(wrapper.find('[data-testid="activity-ea-plugin-42"]').text()).toBe(
      "Jira / Issue / Comment",
    );
    expect(
      wrapper.find('[data-testid="plugin-icon-image"]').attributes("src"),
    ).toBe("/plugin/icon/WorkflowNodeStep/jira-comment");
    expect(
      wrapper
        .find('[data-testid="activity-ea-plugin-title-42"]')
        .attributes("title"),
    ).toBe("Jira / Issue / Comment");
  });

  it.each([
    { hasActiveFilters: false, hint: false },
    { hasActiveFilters: true, hint: true },
  ])(
    "shows the empty state (filters active: $hasActiveFilters)",
    async ({ hasActiveFilters, hint }) => {
      const wrapper = await createWrapper({
        props: { reports: [], pagination: emptyPage, hasActiveFilters },
      });
      const empty = wrapper.find('[data-testid="activity-ea-no-results"]');

      expect(empty.text()).toContain("No executions found");
      expect(
        empty.text().includes("Try adjusting or clearing your filters."),
      ).toBe(hint);
      const clear = wrapper.find('[data-testid="activity-ea-clear-filters"]');
      expect(clear.exists()).toBe(hint);

      if (hint) {
        await clear.trigger("click");
        expect(wrapper.emitted("clear-filters")).toEqual([[]]);
      }
    },
  );

  describe("loading", () => {
    beforeEach(() => {
      jest.useFakeTimers();
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    it("keeps the table shell and shows the loader only for slow initial loads", async () => {
      const wrapper = await createWrapper({
        props: { reports: [], pagination: emptyPage, loading: true },
      });

      expect(wrapper.find('[data-testid="activity-ea-loading"]').exists()).toBe(
        false,
      );
      expect(
        wrapper.find('[data-testid="activity-ea-no-results"]').exists(),
      ).toBe(false);
      expect(
        wrapper.find('[data-testid="activity-ea-header-execution"]').text(),
      ).toBe("Execution");

      jest.advanceTimersByTime(300);
      await wrapper.vm.$nextTick();

      const loading = wrapper.find('[data-testid="activity-ea-loading"]');
      expect(loading.text()).toBe("Loading executions…");
      expect(loading.attributes("role")).toBe("status");
    });

    it.each([
      {
        name: "keeps the current rows on a fast load",
        elapsed: 200,
        loader: false,
      },
      {
        name: "swaps in the loader on a slow load",
        elapsed: 300,
        loader: true,
      },
    ])("$name", async ({ elapsed, loader }) => {
      const wrapper = await createWrapper({
        props: { pagination: { offset: 0, max: 10, total: 30 } },
      });

      await wrapper.setProps({ loading: true });
      jest.advanceTimersByTime(elapsed);
      await wrapper.vm.$nextTick();

      expect(wrapper.find('[data-testid="activity-ea-loading"]').exists()).toBe(
        loader,
      );
      expect(
        wrapper.find('[data-testid="activity-ea-execution-42"]').exists(),
      ).toBe(!loader);

      await wrapper.setProps({ loading: false });
      jest.advanceTimersByTime(500);
      await wrapper.vm.$nextTick();

      expect(wrapper.find('[data-testid="activity-ea-loading"]').exists()).toBe(
        false,
      );
      expect(
        wrapper.find('[data-testid="activity-ea-execution-42"]').text(),
      ).toBe("#42");
    });

    it("disables select-all while a page is loading", async () => {
      const wrapper = await createWrapper({ props: { loading: true } });

      expect(
        wrapper
          .find('[data-testid="activity-ea-select-all"]')
          .find("input")
          .attributes("disabled"),
      ).toBeDefined();
    });
  });

  describe("paging and sorting", () => {
    it("emits the requested offset and page size", async () => {
      const wrapper = await createWrapper();

      await wrapper
        .findComponent(PtDataTable)
        .vm.$emit("page", { first: 10, rows: 20, page: 1, pageCount: 2 });

      expect(wrapper.emitted("page")).toEqual([
        [{ offset: 10, max: 20, sortField: "dateEnded", sortOrder: -1 }],
      ]);
    });

    it("updates the indicator and requests the first page after sorting", async () => {
      const wrapper = await createWrapper({
        props: { pagination: { offset: 20, max: 20, total: 45 } },
      });
      const table = wrapper.findComponent(PtDataTable);

      await table.vm.$emit("sort", {
        first: 20,
        rows: 20,
        sortField: "user",
        sortOrder: 1,
      });

      expect(table.props("sortField")).toBe("user");
      expect(table.props("sortOrder")).toBe(1);
      expect(wrapper.emitted("page")).toEqual([
        [{ offset: 0, max: 20, sortField: "user", sortOrder: 1 }],
      ]);
    });
  });

  describe("filters", () => {
    it("offers the relative periods and emits the selected value", async () => {
      const wrapper = await createWrapper({ props: { recentFilter: "1w" } });
      const timeSelect = wrapper.findAllComponents(PtSelect)[0];

      expect(
        wrapper.find('[data-testid="activity-ea-time-filter"]').text(),
      ).toBe("Last week");
      expect(timeSelect.props("options")).toEqual([
        { label: "Any time", value: "" },
        { label: "Last hour", value: "1h" },
        { label: "Last day", value: "1d" },
        { label: "Last week", value: "1w" },
        { label: "Last month", value: "1m" },
      ]);

      await timeSelect.vm.$emit("update:modelValue", "1w");

      expect(wrapper.emitted("update:recentFilter")).toEqual([["1w"]]);
    });

    it("selects and clears a saved Activity filter from the dropdown", async () => {
      const savedFilter = {
        filterName: "My failures",
        query: { statFilter: "fail" },
      };
      const wrapper = await createWrapper({
        props: { savedFilters: [savedFilter], savedFilterName: "My failures" },
      });
      const savedFilterSelect = wrapper.findAllComponents(PtSelect)[1];

      expect(savedFilterSelect.props("options")).toEqual([
        { label: "Saved Filters", value: "" },
        { label: "My failures", value: "My failures" },
      ]);
      expect(
        wrapper.find('[data-testid="activity-ea-saved-filters"]').text(),
      ).toBe("My failures");

      await savedFilterSelect.vm.$emit("update:modelValue", "My failures");
      expect(wrapper.emitted("select-saved-filter")).toEqual([[savedFilter]]);

      await savedFilterSelect.vm.$emit("update:modelValue", "");
      expect(wrapper.emitted("clear-saved-filter")).toEqual([[]]);

      await wrapper.setProps({ savedFilterName: "" });
      expect(
        wrapper.find('[data-testid="activity-ea-saved-filters"]').text(),
      ).toBe("Saved Filters");
    });
  });

  describe("selection", () => {
    it("emits selected IDs from a row checkbox and from select-all", async () => {
      const wrapper = await createWrapper({
        props: {
          reports: mockReports,
          pagination: { offset: 0, max: 10, total: 2 },
        },
      });

      await wrapper
        .find('[data-testid="activity-ea-select-42"]')
        .find("input")
        .trigger("change");
      await wrapper
        .find('[data-testid="activity-ea-select-all"]')
        .find("input")
        .trigger("change");

      expect(wrapper.emitted("update:selectedIds")).toEqual([
        [[42]],
        [[42, 43]],
      ]);
    });

    it("emits the execution of a clicked row, but not of a clicked link", async () => {
      const wrapper = await createWrapper();

      await wrapper
        .find('[data-testid="activity-ea-execution-42"]')
        .trigger("click");
      expect(wrapper.emitted("row-click")).toBeUndefined();

      await wrapper
        .findComponent(PtDataTable)
        .vm.$emit("row-click", { data: report });
      expect(wrapper.emitted("row-click")).toEqual([[report]]);
    });
  });

  describe("configuration", () => {
    it.each([
      {
        columns: ["status", "id", "user", "title", "args"],
        fields: ["__select", "id", "status", "user", "title", "argstring"],
      },
      {
        columns: ["user", "dateEnded", "id"],
        fields: ["__select", "id", "user", "dateEnded"],
      },
    ])(
      "renders the columns $columns in order, execution ID first",
      async ({ columns, fields }) => {
        const wrapper = await createWrapper({
          props: { columns, showToolbar: false },
        });

        expect(columnFields(wrapper)).toEqual(fields);
        expect(
          wrapper.find('[data-testid="activity-ea-execution-count"]').exists(),
        ).toBe(false);
      },
    );

    it("moves the checkboxes to a leading column when Execution is not first", async () => {
      const wrapper = await createWrapper({
        props: { columns: ["status", "dateEnded", "id"] },
      });

      expect(columnFields(wrapper)[0]).toBe("__select");
      expect(
        wrapper.find('[data-testid="activity-ea-select-42"]').exists(),
      ).toBe(true);
      expect(
        wrapper
          .find('[data-testid="activity-ea-execution-cell-42"]')
          .find('[data-testid="activity-ea-select-42"]')
          .exists(),
      ).toBe(false);
    });

    it("hides selection and sorting when the consumer turns them off", async () => {
      const wrapper = await createWrapper({
        props: { selectable: false, sortable: false },
      });

      expect(
        wrapper.find('[data-testid="activity-ea-select-all"]').exists(),
      ).toBe(false);
      expect(
        wrapper.find('[data-testid="activity-ea-select-42"]').exists(),
      ).toBe(false);
      expect(
        wrapper
          .findAllComponents(Column)
          .some((column) => column.props("sortable")),
      ).toBe(false);
    });

    it.each(["_blank", "_self"])(
      "opens the execution link with target %s",
      async (target) => {
        const wrapper = await createWrapper({
          props: { executionLinkTarget: target },
        });

        expect(
          wrapper
            .find('[data-testid="activity-ea-execution-42"]')
            .attributes("target"),
        ).toBe(target);
      },
    );
  });

  describe("Activity list behaviour", () => {
    it("adds the relative completion time, legacy tooltip and row classes", async () => {
      const wrapper = await createWrapper({
        props: {
          showRelativeDate: true,
          legacyRowClasses: true,
          highlightId: report.id,
          reports: [timedReport(1720195500000, 1720195561552)],
        },
      });
      const row = wrapper
        .find('[data-testid="activity-ea-execution-42"]')
        .element.closest("tr") as HTMLElement;

      expect(
        wrapper.find('[data-testid="activity-ea-date-relative-42"]').text(),
      ).not.toBe("");
      expect(
        wrapper.find('[data-testid="activity-ea-date-42"]').attributes("title"),
      ).toContain("Completed");
      expect([...row.classList]).toEqual(
        expect.arrayContaining([
          "activity_row",
          "autoclickable",
          "succeed",
          "job",
          "highlight",
          "ali-42",
        ]),
      );
    });

    it("shows the job title with referenced, deleted and custom status markers", async () => {
      const wrapper = await createWrapper({
        props: {
          columns: ["status", "title"],
          jobIdFilter: "parent-job",
          reports: [
            {
              ...report,
              id: 7,
              status: "needs-review",
              customStatus: "needs-review",
              job: { id: "child-job", name: "deploy", group: "ops" },
            },
            { ...report, id: 8, jobDeleted: true, description: "echo hi" },
          ],
        },
      });

      expect(wrapper.find('[data-testid="activity-ea-title-7"]').text()).toBe(
        "ops/deploy",
      );
      expect(
        wrapper.find('[data-testid="activity-ea-referenced-7"]').text(),
      ).toBe("Referenced");
      expect(
        wrapper.find('[data-testid="activity-ea-custom-status-7"]').text(),
      ).toBe("needs-review");
      expect(
        wrapper
          .find('[data-testid="activity-ea-status-7"]')
          .attributes("data-execstate"),
      ).toBe("OTHER");
      expect(wrapper.find('[data-testid="activity-ea-title-8"]').text()).toBe(
        "echo hi",
      );
      expect(
        wrapper.find('[data-testid="activity-ea-job-deleted-8"]').exists(),
      ).toBe(true);
    });

    it("uses the PrimeIcons node icons", async () => {
      const wrapper = await createWrapper({
        props: {
          columns: ["nodes"],
          reports: [{ ...report, node: { succeeded: 2, failed: 0 } }],
        },
      });

      expect(
        wrapper.find('[data-testid="activity-ea-node-icon-42"]').classes(),
      ).toEqual(
        expect.arrayContaining([
          "pi",
          "pi-check-circle",
          "activity-ea-table__node-icon",
        ]),
      );
    });

    it.each([
      {
        status: "running",
        icon: "fa-spin",
        label: "Running",
      },
      {
        status: "queued",
        icon: "fa-layer-group",
        label: "Queued",
      },
    ])(
      "pins a $status execution above the paged rows",
      async ({ status, icon, label }) => {
        const pinned = {
          ...report,
          id: 77,
          status,
          dateEnded: undefined,
          dateStarted: {
            unixtime: Date.now() - 1000,
            date: new Date().toISOString(),
          },
          job: { ...report.job, averageDuration: 0 },
        };
        const wrapper = await createWrapper({
          props: {
            columns: ["status", "id", "dateEnded", "duration"],
            pinnedReports: [pinned],
          },
        });

        expect(
          wrapper.find('[data-testid="activity-ea-status-77"]').classes(),
        ).toContain(icon);
        expect(
          wrapper.find('[data-testid="activity-ea-date-started-77"]').exists(),
        ).toBe(true);
        expect(
          wrapper.find('[data-testid="activity-ea-progress-77"]').text(),
        ).toBe(label);
        expect(
          wrapper
            .find('[data-testid="activity-ea-select-77"]')
            .find("input")
            .attributes("disabled"),
        ).toBeDefined();
        expect(
          wrapper.find('[data-testid="activity-ea-execution-42"]').exists(),
        ).toBe(true);
      },
    );

    it.each([
      { row: "a paged", id: 42, pinned: false },
      { row: "a pinned running", id: 77, pinned: true },
    ])(
      "opens $row execution in a new tab on a middle-click",
      async ({ id, pinned }) => {
        const open = jest.spyOn(window, "open").mockImplementation(() => null);
        const permalink = `/project/aaa/execution/show/${id}`;
        const row = {
          ...report,
          id,
          permalink,
          status: pinned ? "running" : report.status,
        };
        const wrapper = await createWrapper({
          props: {
            middleClickOpensTab: true,
            reports: pinned ? [report] : [row],
            pinnedReports: pinned ? [row] : [],
          },
        });

        await wrapper
          .find(`[data-testid="activity-ea-execution-cell-${id}"]`)
          .trigger("auxclick", { button: 1 });

        expect(open).toHaveBeenCalledWith(permalink, "_blank");
        open.mockRestore();
      },
    );

    it("opens a middle-clicked row in a new tab even when columns omit id", async () => {
      const open = jest.spyOn(window, "open").mockImplementation(() => null);
      const permalink = "/project/aaa/execution/show/42";
      const wrapper = await createWrapper({
        props: {
          columns: ["status", "title"],
          middleClickOpensTab: true,
          reports: [{ ...report, id: 42, permalink }],
        },
      });

      await wrapper
        .find('[data-testid="activity-ea-status-42"]')
        .trigger("auxclick", { button: 1 });

      expect(open).toHaveBeenCalledWith(permalink, "_blank");
      open.mockRestore();
    });
  });
});
