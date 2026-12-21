import { shallowMount, flushPromises, VueWrapper } from "@vue/test-utils";
import { cloneDeep } from "lodash";

// --- Mock setup (before imports) ---

const mockEventBusOn = jest.fn();
const mockEventBusOff = jest.fn();
const mockEventBusEmit = jest.fn();
const mockSetSelectedFilter = jest.fn();
const mockFetchNodes = jest.fn();
const mockSearchJobsByName = jest.fn();

const createMockRootStore = () => {
  const uiItems: Array<{
    section: string;
    location: string;
    visible: boolean;
    widget?: unknown;
  }> = [];
  return {
    projects: {
      projects: [{ name: "testProject" }, { name: "otherProject" }],
      loaded: true,
      load: jest.fn(),
    },
    ui: {
      items: uiItems,
      itemsForLocation: (section: string, location: string) =>
        uiItems.filter(
          (i) =>
            i.section === section && (!location || i.location === location),
        ),
      addWatcher: jest.fn(),
      removeWatcher: jest.fn(),
    },
  };
};

let mockRootStore = createMockRootStore();

jest.mock("@/library/rundeckService", () => ({
  getRundeckContext: jest.fn().mockImplementation(() => ({
    rootStore: mockRootStore,
    projectName: "testProject",
    eventBus: {
      on: mockEventBusOn,
      off: mockEventBusOff,
      emit: mockEventBusEmit,
    },
    rdBase: "http://localhost:4440",
    data: null,
  })),
}));

jest.mock("@/library/services/jobBrowse", () => ({
  searchJobsByName: (...args: unknown[]) => mockSearchJobsByName(...args),
}));

jest.mock("@/library/stores/NodesStorePinia", () => ({
  useNodesStore: () => ({
    total: 5,
    nodeFilterStore: {
      filter: "",
      setSelectedFilter: mockSetSelectedFilter,
    },
    currentNodes: [
      { nodename: "node1", hostname: "host1" },
      { nodename: "node2", hostname: "host2" },
    ],
    lastCountFetched: 5,
    isResultsTruncated: false,
    fetchNodes: mockFetchNodes,
  }),
}));

jest.mock("@/library/components/utils/contextVariableUtils", () => ({
  getContextVariables: jest.fn().mockReturnValue([]),
  transformVariables: jest.fn().mockReturnValue([]),
}));

jest.mock("@/library/stores/contextVariables", () => ({
  ContextVariable: {},
}));

// --- Import component after mocks ---
import JobRefFormFields from "../JobRefFormFields.vue";
import PtEntityAutoComplete from "@/library/components/primeVue/PtEntityAutoComplete/PtEntityAutoComplete.vue";

// Stubs for child components
const NodeFilterInputStub = {
  name: "NodeFilterInput",
  template: `<div class="node-filter-input-stub">
    <input :value="value" @input="$emit('update:value', $event.target.value)" />
    <button @click="$emit('filter', { filter: value })">Search</button>
  </div>`,
  props: ["value", "project", "filterFieldName", "filterFieldId"],
  emits: ["update:value", "filter"],
};

const NodeListEmbedStub = {
  name: "NodeListEmbed",
  template: `<div class="node-list-embed-stub">
    <div v-for="node in nodes" :key="node.nodename">{{ node.nodename }}</div>
    <slot />
  </div>`,
  props: ["nodes"],
};

const PtAutoCompleteStub = {
  name: "PtAutoComplete",
  template: `<input :value="modelValue" @input="$emit('update:modelValue', $event.target.value)" />`,
  props: ["modelValue", "suggestions", "readOnly", "placeholder"],
  emits: ["update:modelValue"],
};

const UiSocketStub = {
  name: "UiSocket",
  template: `<div class="ui-socket-stub"></div>`,
  props: ["section", "location", "socketData"],
};

const ModalStub = {
  name: "Modal",
  template: `<div class="modal-stub" v-if="modelValue"><slot /></div>`,
  props: ["modelValue", "title", "size"],
  emits: ["update:modelValue"],
};

/** Jobs returned by the mocked name search: one grouped, one at the root. */
const jobSuggestions = [
  {
    name: "Deploy Web App",
    group: "release/prod",
    project: "testProject",
    id: "uuid-1",
  },
  { name: "Restart", group: "", project: "testProject", id: "uuid-2" },
];

const baseModelValue = {
  nodeStep: false,
  name: "",
  uuid: "",
  project: "testProject",
  group: "",
  args: "",
  failOnDisable: false,
  childNodes: false,
  importOptions: false,
  ignoreNotifications: false,
  nodefilters: {
    filter: "",
    dispatch: {
      threadcount: null,
      keepgoing: null,
      rankAttribute: null,
      rankOrder: null,
      nodeIntersect: null,
    },
  },
};

const lastEmittedModel = (w: VueWrapper<any>) => {
  const emitted = w.emitted("update:modelValue") ?? [];
  return emitted[emitted.length - 1]?.[0] as any;
};
/** The job name autocomplete rendered for the job reference name field. */
const nameAutocomplete = (w: VueWrapper<any>) =>
  w.findComponent(PtEntityAutoComplete);

describe("JobRefFormFields", () => {
  let wrapper: VueWrapper<any>;

  const createWrapper = (props = {}) => {
    return shallowMount(JobRefFormFields, {
      props: {
        modelValue: { ...baseModelValue },
        showValidation: false,
        extraAutocompleteVars: [],
        ...props,
      },
      global: {
        stubs: {
          NodeFilterInput: NodeFilterInputStub,
          NodeListEmbed: NodeListEmbedStub,
          PtAutoComplete: PtAutoCompleteStub,
          UiSocket: UiSocketStub,
          modal: ModalStub,
          Teleport: true, // Stub teleport to prevent body mutations during tests
        },
        mocks: {
          $t: (key: string, args?: any) => {
            if (args && Array.isArray(args)) return `${key}[${args.join(",")}]`;
            return key;
          },
        },
      },
    });
  };

  beforeEach(() => {
    jest.clearAllMocks();
    mockRootStore = createMockRootStore();
  });

  afterEach(() => {
    if (wrapper) {
      wrapper.unmount();
    }
  });

  describe("Component rendering", () => {
    it("renders the component", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(wrapper.find(".jobref-form-fields").exists()).toBe(true);
    });

    it("renders job reference radio buttons", async () => {
      wrapper = createWrapper();
      await flushPromises();

      const nameRadio = wrapper.find("#useNameTrue");
      const uuidRadio = wrapper.find("#useNameFalse");

      expect(nameRadio.exists()).toBe(true);
      expect(uuidRadio.exists()).toBe(true);
    });

    it("renders project selector with projects", async () => {
      wrapper = createWrapper();
      await flushPromises();

      const projectSelect = wrapper.find("#jobProjectField");
      expect(projectSelect.exists()).toBe(true);

      const options = projectSelect.findAll("option");
      expect(options).toHaveLength(2);
      expect(options[0].text()).toContain("testProject");
      expect(options[1].text()).toBe("otherProject");
    });

    it("renders job name and group inputs", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(nameAutocomplete(wrapper).exists()).toBe(true);
      expect(wrapper.find('[data-testid="jobGroupField"]').exists()).toBe(true);
    });

    it("renders job uuid input", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(wrapper.find('[data-testid="jobUuidField"]').exists()).toBe(true);
    });

    it("renders choose job button", async () => {
      wrapper = createWrapper();
      await flushPromises();

      const chooseBtn = wrapper.find(".act_choose_job");
      expect(chooseBtn.exists()).toBe(true);
      expect(chooseBtn.text()).toBe("choose.a.job...");
    });

    it("renders node step radio buttons", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(wrapper.find("#jobNodeStepFieldTrue").exists()).toBe(true);
      expect(wrapper.find("#jobNodeStepFieldFalse").exists()).toBe(true);
    });

    it("renders checkboxes for job options", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(wrapper.find("#importOptionsCheck").exists()).toBe(true);
      expect(wrapper.find("#ignoreNotificationsCheck").exists()).toBe(true);
      expect(wrapper.find("#failOnDisableCheck").exists()).toBe(true);
      expect(wrapper.find("#childNodesCheck").exists()).toBe(true);
    });
  });

  describe("Props handling", () => {
    it("displays modelValue data in fields", async () => {
      wrapper = createWrapper({
        modelValue: {
          ...baseModelValue,
          nodeStep: true,
          name: "Test Job",
          uuid: "abc-123",
          group: "test/group",
          args: "-flag value",
          failOnDisable: true,
          childNodes: true,
          importOptions: true,
          ignoreNotifications: true,
          nodefilters: {
            filter: "name: node.*",
            dispatch: {
              threadcount: 2,
              keepgoing: true,
              rankAttribute: "rank",
              rankOrder: "ascending",
              nodeIntersect: false,
            },
          },
        },
      });
      await flushPromises();

      expect(nameAutocomplete(wrapper).props("modelValue")).toBe("Test Job");

      const groupField = wrapper.find('[data-testid="jobGroupField"]') as any;
      expect(groupField.element.value).toBe("test/group");

      const projectField = wrapper.find("#jobProjectField") as any;
      expect(projectField.element.value).toBe("testProject");

      const nodeStepTrue = wrapper.find("#jobNodeStepFieldTrue") as any;
      expect(nodeStepTrue.element.checked).toBe(true);
    });

    it("shows validation errors when showValidation is true and name mode is selected", async () => {
      wrapper = createWrapper({
        showValidation: true,
        modelValue: {
          nodeStep: false,
          name: "",
          uuid: "",
          project: "testProject",
          group: "",
          args: "",
          failOnDisable: false,
          childNodes: false,
          importOptions: false,
          ignoreNotifications: false,
          nodefilters: {
            filter: "",
            dispatch: {
              threadcount: null,
              keepgoing: null,
              rankAttribute: null,
              rankOrder: null,
              nodeIntersect: null,
            },
          },
          useName: true,
        },
      });
      await flushPromises();

      expect(
        wrapper.find('[data-testid="jobNameFieldGroup"]').classes(),
      ).toContain("has-error");
    });
  });

  describe("modelValue updates", () => {
    it("emits update:modelValue with the edited name without mutating the prop", async () => {
      const modelValue = { ...baseModelValue, name: "Original" };
      wrapper = createWrapper({ modelValue });
      await flushPromises();

      await nameAutocomplete(wrapper).vm.$emit(
        "update:modelValue",
        "Updated Job",
      );
      await flushPromises();

      expect(lastEmittedModel(wrapper)).toEqual({
        ...baseModelValue,
        name: "Updated Job",
      });
      expect(modelValue.name).toBe("Original");
    });

    it("emits update:modelValue with the selected project", async () => {
      wrapper = createWrapper();
      await flushPromises();

      await wrapper
        .find('[data-testid="jobProjectField"]')
        .setValue("otherProject");
      await flushPromises();

      expect(lastEmittedModel(wrapper)).toEqual({
        ...baseModelValue,
        project: "otherProject",
      });
    });

    it("emits update:modelValue with nested node dispatch changes without mutating the prop", async () => {
      const modelValue = cloneDeep(baseModelValue);
      modelValue.nodefilters.filter = "name: node.*";
      wrapper = createWrapper({ modelValue });
      await flushPromises();

      await wrapper.find('[data-testid="nodeKeepgoingTrue"]').setValue(true);
      await flushPromises();

      expect(lastEmittedModel(wrapper).nodefilters.dispatch.keepgoing).toBe(
        true,
      );
      expect(modelValue.nodefilters.dispatch.keepgoing).toBeNull();
    });

    it("shows the new values when the parent replaces modelValue, without emitting", async () => {
      wrapper = createWrapper();
      await flushPromises();

      await wrapper.setProps({
        modelValue: { ...baseModelValue, name: "From Parent", group: "p/g" },
      });
      await wrapper.vm.$nextTick();

      const groupField = wrapper.find('[data-testid="jobGroupField"]');
      expect(nameAutocomplete(wrapper).props("modelValue")).toBe("From Parent");
      expect((groupField.element as HTMLInputElement).value).toBe("p/g");
      expect(wrapper.emitted("update:modelValue")).toBeUndefined();
    });
  });

  describe("Job browser modal", () => {
    it("opens job browser modal when choose button is clicked", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect((wrapper.vm as any).openJobSelectionModal).toBe(false);

      const chooseBtn = wrapper.find(".act_choose_job");
      await chooseBtn.trigger("click");

      expect((wrapper.vm as any).openJobSelectionModal).toBe(true);
    });

    it("registers event bus listeners on mount", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(mockEventBusOn).toHaveBeenCalledWith(
        expect.stringMatching(/^browser-job-item-selection:r_.+_$/),
        expect.any(Function),
      );
      expect(mockEventBusOn).toHaveBeenCalledWith(
        "browser-jobs-empty",
        expect.any(Function),
      );
    });

    it("unregisters event bus listeners on unmount", async () => {
      wrapper = createWrapper();
      await flushPromises();

      wrapper.unmount();

      expect(mockEventBusOff).toHaveBeenCalledWith(
        expect.stringMatching(/^browser-job-item-selection:r_.+_$/),
        expect.any(Function),
      );
      expect(mockEventBusOff).toHaveBeenCalledWith(
        "browser-jobs-empty",
        expect.any(Function),
      );
    });

    it("updates job selection when browser emits selection", async () => {
      const modelValue = {
        nodeStep: false,
        name: "",
        uuid: "",
        project: "testProject",
        group: "",
        args: "",
        failOnDisable: false,
        childNodes: false,
        importOptions: false,
        ignoreNotifications: false,
        nodefilters: {
          filter: "",
          dispatch: {
            threadcount: null,
            keepgoing: null,
            rankAttribute: null,
            rankOrder: null,
            nodeIntersect: null,
          },
        },
      };

      wrapper = createWrapper({ modelValue });
      await flushPromises();

      const job = {
        id: "job-uuid-123",
        jobName: "Selected Job",
        groupPath: "my/group",
      };

      const selectionHandler = mockEventBusOn.mock.calls.find(([event]) =>
        String(event).startsWith("browser-job-item-selection:"),
      )?.[1];
      selectionHandler(job);
      await flushPromises();

      expect(lastEmittedModel(wrapper)).toEqual(
        expect.objectContaining({
          uuid: "job-uuid-123",
          name: "Selected Job",
          group: "my/group",
        }),
      );
      expect(modelValue.uuid).toBe("");
      expect((wrapper.vm as any).openJobSelectionModal).toBe(false);
    });

    it("applies a job chosen for one form without changing a second open form", async () => {
      const startingJob = {
        ...baseModelValue,
        name: "testA",
        uuid: "id-a",
        group: "",
      };
      const first = createWrapper({ modelValue: { ...startingJob } });
      await flushPromises();
      const firstSelection = mockEventBusOn.mock.calls
        .map(([event]) => event)
        .find((event) =>
          String(event).startsWith("browser-job-item-selection"),
        );

      const callsBeforeSecond = mockEventBusOn.mock.calls.length;
      const second = createWrapper({ modelValue: { ...startingJob } });
      await flushPromises();
      const secondSelection = mockEventBusOn.mock.calls
        .slice(callsBeforeSecond)
        .map(([event]) => event)
        .find((event) =>
          String(event).startsWith("browser-job-item-selection"),
        );

      expect(firstSelection).toEqual(
        expect.stringMatching(/^browser-job-item-selection:r_.+_$/),
      );
      expect(secondSelection).toEqual(
        expect.stringMatching(/^browser-job-item-selection:r_.+_$/),
      );
      expect(firstSelection).not.toBe(secondSelection);

      const handler = mockEventBusOn.mock.calls.find(
        ([event]) => event === firstSelection,
      )?.[1];
      handler({ id: "id-b", jobName: "testB", groupPath: "ops" });
      await flushPromises();

      expect(lastEmittedModel(first)).toEqual(
        expect.objectContaining({
          uuid: "id-b",
          name: "testB",
          group: "ops",
        }),
      );
      expect(second.emitted("update:modelValue")).toBeUndefined();
      second.unmount();
    });
  });

  describe("Node filter functionality", () => {
    it("expands node filter section when clicking expand button", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect((wrapper.vm as any).nodeFilterOverrideExpanded).toBeFalsy();

      const expandBtn = wrapper.find('[data-testid="expandNodeFilterBtn"]');
      await expandBtn.trigger("click");

      expect((wrapper.vm as any).nodeFilterOverrideExpanded).toBe(true);
    });

    it("renders node filter section when expanded", async () => {
      wrapper = createWrapper();
      await flushPromises();

      (wrapper.vm as any).nodeFilterOverrideExpanded = true;
      await wrapper.vm.$nextTick();

      const nodeFilterContainer = wrapper.find(
        '[data-testid="nodeFilterContainer"]',
      );
      expect(nodeFilterContainer.classes()).toContain("in");
    });

    it("displays matched nodes count when filter is set", async () => {
      wrapper = createWrapper({
        modelValue: {
          nodeStep: false,
          name: "",
          uuid: "",
          project: "testProject",
          group: "",
          args: "",
          failOnDisable: false,
          childNodes: false,
          importOptions: false,
          ignoreNotifications: false,
          nodefilters: {
            filter: "name: node.*",
            dispatch: {
              threadcount: null,
              keepgoing: null,
              rankAttribute: null,
              rankOrder: null,
              nodeIntersect: null,
            },
          },
        },
      });
      await flushPromises();

      (wrapper.vm as any).filterLoaded = true;
      (wrapper.vm as any).nodeFilterOverrideExpanded = true;
      await wrapper.vm.$nextTick();

      expect((wrapper.vm as any).hasFilter).toBe(true);
      expect((wrapper.vm as any).total).toBe(5);
    });

    it("calls fetchNodes when triggerFetchNodes is called with a filter", async () => {
      wrapper = createWrapper({
        modelValue: {
          nodeStep: false,
          name: "",
          uuid: "",
          project: "testProject",
          group: "",
          args: "",
          failOnDisable: false,
          childNodes: false,
          importOptions: false,
          ignoreNotifications: false,
          nodefilters: {
            filter: "name: node.*",
            dispatch: {
              threadcount: null,
              keepgoing: null,
              rankAttribute: null,
              rankOrder: null,
              nodeIntersect: null,
            },
          },
        },
      });
      await flushPromises();

      await (wrapper.vm as any).triggerFetchNodes();

      expect(mockFetchNodes).toHaveBeenCalled();
    });

    it("updates node filter when NodeFilterInput emits update", async () => {
      const modelValue = {
        nodeStep: false,
        name: "",
        uuid: "",
        project: "testProject",
        group: "",
        args: "",
        failOnDisable: false,
        childNodes: false,
        importOptions: false,
        ignoreNotifications: false,
        nodefilters: {
          filter: "",
          dispatch: {
            threadcount: null,
            keepgoing: null,
            rankAttribute: null,
            rankOrder: null,
            nodeIntersect: null,
          },
        },
      };

      wrapper = createWrapper({ modelValue });
      await flushPromises();

      (wrapper.vm as any).updatedValue("name: updated.*");

      expect(mockSetSelectedFilter).toHaveBeenCalledWith("name: updated.*");
    });
  });

  describe("Lifecycle and initialization", () => {
    it("initializes with expanded node filter if filter exists", async () => {
      wrapper = createWrapper({
        modelValue: {
          nodeStep: false,
          name: "",
          uuid: "",
          project: "testProject",
          group: "",
          args: "",
          failOnDisable: false,
          childNodes: false,
          importOptions: false,
          ignoreNotifications: false,
          nodefilters: {
            filter: "name: node.*",
            dispatch: {
              threadcount: null,
              keepgoing: null,
              rankAttribute: null,
              rankOrder: null,
              nodeIntersect: null,
            },
          },
        },
      });
      await flushPromises();

      expect((wrapper.vm as any).nodeFilterOverrideExpanded).toBe(true);
    });

    it("initializes with expanded node filter if nodeIntersect is set", async () => {
      wrapper = createWrapper({
        modelValue: {
          nodeStep: false,
          name: "",
          uuid: "",
          project: "testProject",
          group: "",
          args: "",
          failOnDisable: false,
          childNodes: false,
          importOptions: false,
          ignoreNotifications: false,
          nodefilters: {
            filter: "",
            dispatch: {
              threadcount: null,
              keepgoing: null,
              rankAttribute: null,
              rankOrder: null,
              nodeIntersect: true,
            },
          },
        },
      });
      await flushPromises();

      expect((wrapper.vm as any).nodeFilterOverrideExpanded).toBe(true);
    });
  });

  describe("Use name vs UUID toggle", () => {
    it("shows name/group fields readonly by default (UUID mode)", async () => {
      wrapper = createWrapper();
      await flushPromises();

      expect(nameAutocomplete(wrapper).props("readOnly")).toBe(true);
      expect(
        wrapper.find('[data-testid="jobGroupField"]').attributes("readonly"),
      ).toBeDefined();
    });

    it("shows name/group fields editable when mounted with useName:true", async () => {
      wrapper = createWrapper({
        modelValue: { ...baseModelValue, useName: true },
      });
      await flushPromises();

      expect(nameAutocomplete(wrapper).props("readOnly")).toBe(false);
      expect(
        wrapper.find('[data-testid="jobGroupField"]').attributes("readonly"),
      ).toBeUndefined();
    });

    it("emits update:modelValue with useName:true when user selects name radio", async () => {
      wrapper = createWrapper({
        modelValue: { ...baseModelValue, useName: false },
      });
      await flushPromises();

      await wrapper.find('[data-testid="use-name-radio"]').setValue(true);

      const emitted = wrapper.emitted("update:modelValue");
      expect(emitted).toBeTruthy();
      expect((emitted?.[emitted.length - 1]?.[0] as any)?.useName).toBe(true);
    });

    it("emits update:modelValue with useName:false when user selects UUID radio", async () => {
      wrapper = createWrapper({
        modelValue: { ...baseModelValue, useName: true },
      });
      await flushPromises();

      await wrapper.find('[data-testid="use-uuid-radio"]').setValue(true);

      const emitted = wrapper.emitted("update:modelValue");
      expect(emitted).toBeTruthy();
      expect((emitted?.[emitted.length - 1]?.[0] as any)?.useName).toBe(false);
    });
  });

  describe("Job name autocomplete", () => {
    it("looks up suggestions for the project selected in the form", async () => {
      mockSearchJobsByName.mockResolvedValue(jobSuggestions);
      wrapper = createWrapper({
        modelValue: { ...baseModelValue, project: "otherProject" },
      });
      await flushPromises();

      await nameAutocomplete(wrapper).props("search")("Depl");

      expect(mockSearchJobsByName).toHaveBeenCalledWith("otherProject", "Depl");
    });

    it("falls back to the current project when the form has none selected", async () => {
      mockSearchJobsByName.mockResolvedValue(jobSuggestions);
      wrapper = createWrapper({
        modelValue: { ...baseModelValue, project: "" },
      });
      await flushPromises();

      await nameAutocomplete(wrapper).props("search")("any");

      expect(mockSearchJobsByName).toHaveBeenCalledWith("testProject", "any");
    });

    it("returns the jobs found for the typed query", async () => {
      mockSearchJobsByName.mockResolvedValue(jobSuggestions);
      wrapper = createWrapper();
      await flushPromises();

      await expect(
        nameAutocomplete(wrapper).props("search")("Depl"),
      ).resolves.toEqual(jobSuggestions);
    });

    it("populates name, group and uuid when a suggestion is selected", async () => {
      const modelValue = { ...baseModelValue, useName: true };
      wrapper = createWrapper({ modelValue });
      await flushPromises();

      await nameAutocomplete(wrapper).vm.$emit("select", jobSuggestions[0]);
      await flushPromises();

      expect(lastEmittedModel(wrapper)).toMatchObject({
        name: "Deploy Web App",
        group: "release/prod",
        uuid: "uuid-1",
      });
      expect(modelValue.name).toBe(baseModelValue.name);
    });

    it("clears the group when the selected job has no group path", async () => {
      const modelValue = {
        ...baseModelValue,
        useName: true,
        group: "stale/group",
      };
      wrapper = createWrapper({ modelValue });
      await flushPromises();

      await nameAutocomplete(wrapper).vm.$emit("select", jobSuggestions[1]);
      await flushPromises();

      expect(lastEmittedModel(wrapper)).toMatchObject({
        group: "",
        uuid: "uuid-2",
      });
      expect(modelValue.group).toBe("stale/group");
    });
  });
});
