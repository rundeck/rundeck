import { executionState, isCustomStatus } from "../executionState";

describe("executionState", () => {
  it("normalizes known statuses", () => {
    expect(executionState("succeed")).toBe("succeeded");
    expect(executionState("cancel")).toBe("aborted");
    expect(executionState("retry")).toBe("failed-with-retry");
  });

  it.each(["constructor", "toString", "__proto__", "hasOwnProperty"])(
    "maps the inherited key %s to other, not an Object member",
    (status) => {
      expect(executionState(status)).toBe("other");
      expect(isCustomStatus(status)).toBe(true);
    },
  );

  it("maps a missing status to other", () => {
    expect(executionState(undefined)).toBe("other");
  });
});
