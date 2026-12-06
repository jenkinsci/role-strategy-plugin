import { describe, expect, it } from "vitest";

import { agentPattern, roleScope } from "./roleScope.ts";

describe("roleScope", () => {
  it("shows the folders of a folder-scoped role instead of its derived pattern", () => {
    expect(
      roleScope({
        name: "r",
        pattern: "^(?:\\QA\\E|\\QB/C\\E)(?s:/.*)?$",
        folders: ["A", "B/C"],
        permissionIds: [],
      }),
    ).toBe("A, B/C");
  });

  it("shows the agents of an agent-scoped role instead of its derived pattern", () => {
    expect(
      roleScope({
        name: "r",
        pattern: agentPattern(["a", "b"]),
        agents: ["a", "b"],
        permissionIds: [],
      }),
    ).toBe("a, b");
  });

  it("shows the pattern of a pattern role", () => {
    expect(roleScope({ name: "r", pattern: "dev-.*", permissionIds: [] })).toBe(
      "dev-.*",
    );
  });

  it("shows nothing for a global role", () => {
    expect(roleScope({ name: "r", permissionIds: [] })).toBeUndefined();
  });
});

describe("agentPattern", () => {
  it("derives the same regex as Role.agentPattern", () => {
    expect(agentPattern(["linux-1", "a\\Eb"])).toBe(
      "^(?:\\Qlinux-1\\E|\\Qa\\E\\\\E\\Qb\\E)$",
    );
  });
});
