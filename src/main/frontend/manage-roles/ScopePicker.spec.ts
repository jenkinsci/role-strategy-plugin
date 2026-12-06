import { describe, expect, it } from "vitest";
import {
  normalizeAgent,
  normalizeFolder,
  withPendingName,
} from "./ScopePicker.tsx";

describe("normalizeFolder", () => {
  it("strips surrounding whitespace and slashes", () => {
    expect(normalizeFolder("  /Team/Special/ ")).toBe("Team/Special");
  });

  it("keeps Unicode spaces that Java's String.trim keeps", () => {
    expect(normalizeFolder("\u00a0Team/Special\u2003")).toBe(
      "\u00a0Team/Special\u2003",
    );
    expect(normalizeFolder("\t/\u00a0Team/ ")).toBe("\u00a0Team");
  });
});

describe("normalizeAgent", () => {
  it("strips surrounding whitespace but keeps slashes", () => {
    expect(normalizeAgent("  linux-1\t")).toBe("linux-1");
    expect(normalizeAgent("/linux/")).toBe("/linux/");
  });
});

describe("withPendingName", () => {
  it("does not treat a name with a Unicode space as a duplicate", () => {
    expect(withPendingName("folder", ["Team"], "\u00a0Team")).toEqual([
      "Team",
      "\u00a0Team",
    ]);
  });

  it("adds a typed agent once", () => {
    expect(withPendingName("agent", ["a"], " b ")).toEqual(["a", "b"]);
    expect(withPendingName("agent", ["a"], " a ")).toEqual(["a"]);
  });
});
