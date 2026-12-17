import { mount } from "@vue/test-utils";
import ActivitySection from "../ActivitySection.vue";
import ActivityList from "../../activity/activityList.vue";

jest.mock("../../../../library/services/api", () => ({
  apiClient: jest.fn(() => ({
    get: jest.fn(),
    post: jest.fn(),
  })),
}));

jest.mock("../../../../library", () => ({
  getRundeckContext: jest.fn().mockReturnValue({
    apiVersion: "44",
    projectName: "test-project",
    rdBase: "http://localhost:4440",
    data: {
      jobslistDateFormatMoment: "YYYY-MM-DD",
      runningDateFormatMoment: "YYYY-MM-DD HH:mm:ss",
    },
  }),
}));

describe("ActivitySection", () => {
  const mockEventBus = {
    on: jest.fn(),
    emit: jest.fn(),
    off: jest.fn(),
  };

  it("should render correctly", () => {
    const wrapper = mount(ActivitySection, {
      props: {
        eventBus: mockEventBus,
      },
    });

    expect(wrapper.find(".card").exists()).toBe(true);
    expect(wrapper.find(".card-title").exists()).toBe(true);
  });

  it("should pass eventBus to activity-list", () => {
    const wrapper = mount(ActivitySection, {
      props: {
        eventBus: mockEventBus,
      },
    });

    const activityList = wrapper.findComponent(ActivityList);
    expect(activityList.exists()).toBe(true);
    expect(activityList.props("eventBus")).toStrictEqual(mockEventBus);
  });

  it("does not show the Options column for ad hoc commands", () => {
    const wrapper = mount(ActivitySection, {
      props: {
        eventBus: mockEventBus,
      },
    });

    const columns = wrapper
      .findComponent(ActivityList)
      .props("nextUiColumns") as string[];
    expect(columns).not.toContain("args");
    expect(columns).toContain("title");
  });

  it("asks for execution summaries so commands show their text", () => {
    const wrapper = mount(ActivitySection, {
      props: {
        eventBus: mockEventBus,
      },
    });

    expect(
      wrapper.findComponent(ActivityList).props("includeExecutionSummary"),
    ).toBe(true);
  });
});
