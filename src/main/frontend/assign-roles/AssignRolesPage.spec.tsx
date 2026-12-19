import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import type { StrategyClient } from "../common/api/strategy.ts";
import { checkSidName } from "../common/api/validation.ts";
import type {
  AssignRolesBootstrap,
  AssignRoleTypeBootstrap,
} from "../common/types/bootstrap.ts";
import { AssignRolesPage } from "./AssignRolesPage.tsx";

vi.mock("../common/api/validation.ts", () => ({
  checkSidName: vi.fn().mockResolvedValue(""),
}));

const typeBootstrap = (
  overrides: Partial<AssignRoleTypeBootstrap> = {},
): AssignRoleTypeBootstrap => ({
  visible: true,
  canEdit: true,
  roles: [{ name: "admin", permissionIds: [] }],
  entries: [],
  permissionGroups: [],
  ...overrides,
});

const bootstrap = (
  overrides: Partial<AssignRolesBootstrap> = {},
): AssignRolesBootstrap => ({
  globalRoles: typeBootstrap({
    roles: [
      { name: "admin", permissionIds: [] },
      { name: "reader", permissionIds: [] },
    ],
    entries: [{ name: "alice", type: "USER", roles: ["admin"] }],
  }),
  projectRoles: typeBootstrap({
    roles: [{ name: "dev", pattern: "dev-.*", permissionIds: [] }],
    entries: [{ name: "devs", type: "GROUP", roles: ["dev"] }],
  }),
  slaveRoles: typeBootstrap({ roles: [], entries: [] }),
  pageSize: 50,
  canCheckRealm: true,
  ...overrides,
});

const createClient = (): StrategyClient => ({
  addTemplate: vi.fn(),
  removeTemplates: vi.fn(),
  addRole: vi.fn(),
  removeRoles: vi.fn(),
  getMatchingJobs: vi.fn(),
  getFolders: vi.fn(),
  getAgents: vi.fn(),
  getMatchingAgents: vi.fn(),
  assignSidRole: vi.fn().mockResolvedValue(undefined),
  unassignSidRole: vi.fn().mockResolvedValue(undefined),
  deleteSidEntry: vi.fn().mockResolvedValue(undefined),
  getRoleAssignments: vi.fn().mockResolvedValue([]),
  getSidsInfo: vi.fn().mockResolvedValue([]),
});

const renderPage = (
  b: AssignRolesBootstrap = bootstrap(),
  client: StrategyClient = createClient(),
) => {
  render(
    <AssignRolesPage
      bootstrap={b}
      client={client}
      checkSidNameUrl="/checkSidName"
    />,
  );
  return client;
};

const cardOf = (sid: string) => {
  const name = screen.getByText(sid, { selector: "[data-sid]" });
  const card = name.closest(".rsp-card");
  if (!(card instanceof HTMLElement)) throw new Error(`No card for ${sid}`);
  return card;
};

const expandCard = async (
  user: ReturnType<typeof userEvent.setup>,
  sid: string,
) => {
  const card = cardOf(sid);
  await user.click(within(card).getByRole("button", { expanded: false }));
  return card;
};

describe("AssignRolesPage", () => {
  let addButton: HTMLButtonElement;

  beforeEach(() => {
    // The add buttons are rendered by Jelly in the app-bar, outside React.
    addButton = document.createElement("button");
    addButton.id = "rsp-add-sid-btn";
    document.body.append(addButton);
    vi.stubGlobal("dialog", {
      confirm: vi.fn().mockResolvedValue(true),
    });
  });

  afterEach(() => {
    addButton.remove();
    vi.unstubAllGlobals();
    window.location.hash = "";
  });

  it("renders entries per tab and switches between them", async () => {
    const user = userEvent.setup();
    renderPage();

    expect(screen.getAllByRole("tab")).toHaveLength(3);
    expect(screen.getByText("alice")).toBeInTheDocument();
    expect(screen.queryByText("devs")).not.toBeInTheDocument();

    await user.click(screen.getByRole("tab", { name: "Item roles" }));
    expect(screen.getByText("devs")).toBeInTheDocument();
    expect(screen.queryByText("alice")).not.toBeInTheDocument();
  });

  it("always shows the built-in anonymous and authenticated entries", () => {
    renderPage();
    expect(screen.getByText("anonymous")).toBeInTheDocument();
    expect(screen.getByText("authenticated")).toBeInTheDocument();
    expect(screen.getAllByText("Built-in")).toHaveLength(2);
    // Built-in entries have no remove action.
    expect(
      within(cardOf("anonymous")).queryByLabelText(/Remove/),
    ).not.toBeInTheDocument();
  });

  it("shows the assigned roles read-only in the expanded card", async () => {
    const user = userEvent.setup();
    renderPage();

    const card = await expandCard(user, "alice");

    expect(
      within(card).getByText("admin", { selector: ".rsp-assign__chip" }),
    ).toBeInTheDocument();
    expect(within(card).queryByRole("checkbox")).not.toBeInTheDocument();
  });

  it("shows a role's permissions in a tooltip next to its chip and in the role picker", async () => {
    const user = userEvent.setup();
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [
            {
              name: "admin",
              permissionIds: ["hudson.model.item.build"],
            },
          ],
          entries: [{ name: "alice", type: "USER", roles: ["admin"] }],
          permissionGroups: [
            {
              title: "Item",
              permissions: [
                {
                  id: "hudson.model.item.build",
                  name: "Build",
                  description: "",
                  impliedByList: [],
                },
              ],
            },
          ],
        }),
      }),
    );

    const card = await expandCard(user, "alice");
    expect(
      within(card).getByRole("img", { name: "Item/Build" }),
    ).toBeInTheDocument();

    await user.click(within(cardOf("alice")).getByLabelText("Edit roles"));
    expect(await screen.findByText("Edit roles: alice")).toBeInTheDocument();
    const dialogEl = screen.getByRole("dialog");
    expect(
      within(dialogEl).getByRole("img", { name: "Item/Build" }),
    ).toBeInTheDocument();
  });

  it("assigns and unassigns roles through the edit dialog", async () => {
    const user = userEvent.setup();
    const client = renderPage();

    await user.click(within(cardOf("alice")).getByLabelText("Edit roles"));
    expect(await screen.findByText("Edit roles: alice")).toBeInTheDocument();
    expect(screen.getByRole("checkbox", { name: /admin/ })).toBeChecked();

    await user.click(screen.getByRole("checkbox", { name: /reader/ }));
    await user.click(screen.getByRole("checkbox", { name: /admin/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(client.assignSidRole).toHaveBeenCalledWith(
        "globalRoles",
        "reader",
        "alice",
        "USER",
      ),
    );
    expect(client.unassignSidRole).toHaveBeenCalledWith(
      "globalRoles",
      "admin",
      "alice",
      "USER",
    );
    expect(within(cardOf("alice")).getByText("reader")).toBeInTheDocument();
  });

  it("shows the folders of a folder-scoped role rather than its derived pattern", async () => {
    const user = userEvent.setup();
    const derived = "^(?:\\QTeam/Special\\E|\\QTeam/Ops\\E)(?s:/.*)?$";
    renderPage(
      bootstrap({
        projectRoles: typeBootstrap({
          roles: [
            {
              name: "special-builders",
              pattern: derived,
              folders: ["Team/Ops", "Team/Special"],
              permissionIds: [],
            },
          ],
          entries: [
            {
              name: "special-team",
              type: "GROUP",
              roles: ["special-builders"],
            },
          ],
        }),
      }),
    );

    await user.click(screen.getByRole("tab", { name: "Item roles" }));
    // The assigned roles with their scope show in the expanded card body.
    await user.click(
      screen.getByText("special-team", { selector: "[data-sid]" }),
    );
    const card = within(cardOf("special-team"));
    // One chip per folder, not a single comma-joined chip.
    expect(card.getByText("Team/Ops")).toHaveClass("rsp-card__pattern");
    expect(card.getByText("Team/Special")).toHaveClass("rsp-card__pattern");

    await user.click(
      within(cardOf("special-team")).getByLabelText("Edit roles"),
    );
    expect(
      screen.getByRole("checkbox", {
        name: /special-builders\s+Team\/Ops\s+Team\/Special/,
      }),
    ).toBeInTheDocument();
    expect(screen.queryByText(derived)).not.toBeInTheDocument();
  });

  it("dispatches group edits to the group endpoint", async () => {
    const user = userEvent.setup();
    const client = renderPage(
      bootstrap({
        projectRoles: typeBootstrap({
          roles: [
            { name: "dev", pattern: "dev-.*", permissionIds: [] },
            { name: "qa", pattern: "qa-.*", permissionIds: [] },
          ],
          entries: [{ name: "devs", type: "GROUP", roles: ["dev", "qa"] }],
        }),
      }),
    );

    await user.click(screen.getByRole("tab", { name: "Item roles" }));
    await user.click(within(cardOf("devs")).getByLabelText("Edit roles"));
    await user.click(screen.getByRole("checkbox", { name: /dev/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(client.unassignSidRole).toHaveBeenCalledWith(
        "projectRoles",
        "dev",
        "devs",
        "GROUP",
      ),
    );
  });

  it("shows the error in the dialog and resyncs when saving fails", async () => {
    const user = userEvent.setup();
    const client = createClient();
    vi.mocked(client.assignSidRole).mockRejectedValue(new Error("boom"));
    vi.mocked(client.getRoleAssignments).mockResolvedValue([
      { name: "alice", type: "USER", roles: ["admin"] },
    ]);
    renderPage(bootstrap(), client);

    await user.click(within(cardOf("alice")).getByLabelText("Edit roles"));
    await user.click(screen.getByRole("checkbox", { name: /reader/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(
      await screen.findByText("Failed to save the assignment."),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(client.getRoleAssignments).toHaveBeenCalledWith("globalRoles"),
    );
    // The dialog stays open for a retry.
    expect(screen.getByText("Edit roles: alice")).toBeInTheDocument();
  });

  it("removes an entry after confirmation", async () => {
    const user = userEvent.setup();
    const client = renderPage();

    await user.click(within(cardOf("alice")).getByLabelText("Remove user"));

    await waitFor(() =>
      expect(client.deleteSidEntry).toHaveBeenCalledWith(
        "globalRoles",
        "alice",
        "USER",
      ),
    );
    await waitFor(() =>
      expect(screen.queryByText("alice")).not.toBeInTheDocument(),
    );
  });

  it("names the entry by its display name when confirming removal", async () => {
    const user = userEvent.setup();
    const client = createClient();
    vi.mocked(client.getSidsInfo).mockResolvedValue([
      {
        sid: "alice",
        type: "USER",
        resolution: "found",
        foundAs: "USER",
        displayName: "Alice Smith",
      },
    ]);
    renderPage(bootstrap(), client);

    await screen.findByText("Alice Smith");
    await user.click(
      within(cardOf("Alice Smith")).getByLabelText("Remove user"),
    );

    expect(dialog.confirm).toHaveBeenCalledWith(
      'Remove "Alice Smith" and all its role assignments?',
      expect.anything(),
    );
  });

  it("keeps the entry when the removal is cancelled", async () => {
    vi.stubGlobal("dialog", {
      confirm: vi.fn().mockRejectedValue(new Error("cancelled")),
    });
    const user = userEvent.setup();
    const client = renderPage();

    await user.click(within(cardOf("alice")).getByLabelText("Remove user"));

    expect(client.deleteSidEntry).not.toHaveBeenCalled();
    expect(screen.getByText("alice")).toBeInTheDocument();
  });

  it("requires at least one role to add an entry", async () => {
    const user = userEvent.setup();
    renderPage();

    await user.click(addButton);
    await user.type(screen.getByLabelText("User ID"), "bob");

    expect(screen.getByText("Select at least one role.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add" })).toBeDisabled();

    await user.click(screen.getByRole("checkbox", { name: /reader/ }));
    expect(screen.getByRole("button", { name: "Add" })).toBeEnabled();
  });

  it("allows saving an empty role selection when editing a built-in entry", async () => {
    const user = userEvent.setup();
    const client = renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [{ name: "admin", permissionIds: [] }],
          entries: [{ name: "anonymous", type: "USER", roles: ["admin"] }],
        }),
      }),
    );

    await user.click(within(cardOf("anonymous")).getByLabelText("Edit roles"));
    expect(
      await screen.findByText("Edit roles: anonymous"),
    ).toBeInTheDocument();
    // No "select at least one role" hint for built-in entries, and Save
    // starts enabled since the built-in has an existing role.
    expect(
      screen.queryByText("Select at least one role."),
    ).not.toBeInTheDocument();

    await user.click(screen.getByRole("checkbox", { name: "admin" }));
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();

    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(client.unassignSidRole).toHaveBeenCalledWith(
        "globalRoles",
        "admin",
        "anonymous",
        "USER",
      ),
    );
    // The synthetic card is retained rather than disappearing.
    expect(screen.getByText("anonymous")).toBeInTheDocument();
  });

  it("shows the server-rendered name lookup snippet after leaving the field", async () => {
    const user = userEvent.setup();
    vi.mocked(checkSidName).mockResolvedValue(
      "<div class='rsp-table__cell'><span class='rsp-entry-not-found'>ghost</span></div>",
    );
    renderPage();

    await user.click(addButton);
    await user.type(screen.getByLabelText("User ID"), "ghost");
    await user.tab();

    await waitFor(() =>
      expect(checkSidName).toHaveBeenCalledWith(
        "/checkSidName",
        "ghost",
        "USER",
      ),
    );
    const struck = await screen.findByText("ghost", {
      selector: ".rsp-entry-not-found",
    });
    expect(struck).toBeInTheDocument();
  });

  it("re-runs the name lookup when the type changes", async () => {
    const user = userEvent.setup();
    renderPage();

    await user.click(addButton);
    await user.type(screen.getByLabelText("User ID"), "corp/sally");
    await user.click(screen.getByRole("radio", { name: "Group" }));

    await waitFor(() =>
      expect(checkSidName).toHaveBeenCalledWith(
        "/checkSidName",
        "corp/sally",
        "GROUP",
      ),
    );
  });

  it("adds a user with roles selected in the dialog", async () => {
    const user = userEvent.setup();
    const client = renderPage();

    await user.click(addButton);
    await user.type(screen.getByLabelText("User ID"), "bob");
    await user.click(screen.getByRole("checkbox", { name: /reader/ }));
    await user.click(screen.getByRole("button", { name: "Add" }));

    await waitFor(() =>
      expect(client.assignSidRole).toHaveBeenCalledWith(
        "globalRoles",
        "reader",
        "bob",
        "USER",
      ),
    );
    expect(
      within(cardOf("bob")).getByText("reader", {
        selector: ".rsp-card__summary",
      }),
    ).toBeInTheDocument();
    // The new card is collapsed like any other.
    expect(cardOf("bob").getAttribute("data-expanded")).toBe("false");
  });

  it("adds a group by switching the type in the dialog", async () => {
    const user = userEvent.setup();
    const client = renderPage();

    await user.click(addButton);
    await user.click(screen.getByRole("radio", { name: "Group" }));
    await user.type(screen.getByLabelText("Group name"), "ops");
    await user.click(screen.getByRole("checkbox", { name: /admin/ }));
    await user.click(screen.getByRole("button", { name: "Add" }));

    await waitFor(() =>
      expect(client.assignSidRole).toHaveBeenCalledWith(
        "globalRoles",
        "admin",
        "ops",
        "GROUP",
      ),
    );
    expect(
      screen.getByText("ops", { selector: "[data-sid]" }),
    ).toBeInTheDocument();
  });

  it("filters ambiguous entries from the filter dropdown", async () => {
    const user = userEvent.setup();
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          entries: [
            { name: "alice", type: "USER", roles: ["admin"] },
            { name: "old", type: "EITHER", roles: ["admin"] },
          ],
        }),
      }),
    );

    await user.click(screen.getByTitle("Filter by role"));
    expect(screen.getByPlaceholderText("Search roles")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Ambiguous" }));

    expect(screen.getByText("old")).toBeInTheDocument();
    expect(screen.queryByText("alice")).not.toBeInTheDocument();
    expect(screen.queryByText("anonymous")).not.toBeInTheDocument();
  });

  it("filters to entries the security realm does not know, across all pages", async () => {
    const user = userEvent.setup();
    const client = createClient();
    vi.mocked(client.getSidsInfo).mockImplementation(async (items) =>
      items.map((item) => ({
        sid: item.sid,
        type: item.type,
        resolution:
          item.sid === "zzz-ghost"
            ? ("not-found" as const)
            : ("found" as const),
      })),
    );
    renderPage(
      bootstrap({
        // Two built-in entries per page, so the ghost is never on the page
        // whose sids the initial lookup resolves.
        pageSize: 2,
        globalRoles: typeBootstrap({
          entries: [
            { name: "alice", type: "USER", roles: ["admin"] },
            { name: "bob", type: "USER", roles: ["admin"] },
            { name: "zzz-ghost", type: "USER", roles: ["admin"] },
          ],
        }),
      }),
      client,
    );

    await user.click(screen.getByTitle("Filter by role"));
    await user.click(
      screen.getByRole("button", { name: "Not found in security realm" }),
    );

    expect(
      await screen.findByText("zzz-ghost", { selector: "[data-sid]" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("alice", { selector: "[data-sid]" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("anonymous", { selector: "[data-sid]" }),
    ).not.toBeInTheDocument();
    // The filter resolves every assignment, not only the visible page.
    await waitFor(() =>
      expect(
        vi
          .mocked(client.getSidsInfo)
          .mock.calls.some(([items]) => items.length === 3),
      ).toBe(true),
    );
  }, 20000);

  describe("not found in security realm filter", () => {
    const resolveAs =
      (missing: string[]) =>
      async (items: { sid: string; type: "USER" | "GROUP" | "EITHER" }[]) =>
        items.map((item) => ({
          sid: item.sid,
          type: item.type,
          resolution: missing.includes(item.sid)
            ? ("not-found" as const)
            : ("found" as const),
        }));

    // Two built-in entries per page, so the page lookup never checks these
    // entries and the scan has to.
    const withEntries = (names: string[]) =>
      bootstrap({
        pageSize: 2,
        globalRoles: typeBootstrap({
          entries: names.map((name) => ({
            name,
            type: "USER" as const,
            roles: ["admin"],
          })),
        }),
      });

    const selectNotFound = async (user: ReturnType<typeof userEvent.setup>) => {
      await user.click(screen.getByTitle("Filter by role"));
      await user.click(
        screen.getByRole("button", { name: "Not found in security realm" }),
      );
    };

    it("is not offered when the realm cannot be checked", async () => {
      const user = userEvent.setup();
      renderPage(bootstrap({ canCheckRealm: false }));
      await user.click(screen.getByTitle("Filter by role"));
      expect(
        screen.queryByRole("button", { name: "Not found in security realm" }),
      ).not.toBeInTheDocument();
    });

    it("does not ask the realm again about entries it already checked when assignments change", async () => {
      const user = userEvent.setup();
      const client = createClient();
      vi.mocked(client.getSidsInfo).mockImplementation(
        resolveAs(["ghost-1", "ghost-2"]),
      );
      renderPage(withEntries(["alice", "ghost-1", "ghost-2"]), client);
      await selectNotFound(user);
      await screen.findByText("ghost-2", { selector: "[data-sid]" });
      await waitFor(() =>
        expect(screen.queryByText(/Checking the security realm/)).toBeNull(),
      );
      // One batch for the scan; showing its matches asks nothing more.
      const calls = vi.mocked(client.getSidsInfo).mock.calls.length;
      expect(calls).toBe(1);

      await user.click(within(cardOf("ghost-1")).getByLabelText("Remove user"));
      await waitFor(() =>
        expect(
          screen.queryByText("ghost-1", { selector: "[data-sid]" }),
        ).toBeNull(),
      );
      expect(
        screen.getByText("ghost-2", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(vi.mocked(client.getSidsInfo).mock.calls.length).toBe(calls);
    });

    it("keeps showing progress while later batches are still being checked", async () => {
      const user = userEvent.setup();
      const client = createClient();
      // 150 entries: the scan asks for 100, then 50. The second batch hangs.
      const names = Array.from(
        { length: 150 },
        (_, i) => `user-${String(i).padStart(3, "0")}`,
      );
      let release: () => void = () => {};
      const hanging = new Promise<void>((resolve) => {
        release = resolve;
      });
      vi.mocked(client.getSidsInfo).mockImplementation(async (items) => {
        if (items.length === 50) await hanging;
        return resolveAs(["user-000"])(items);
      });
      renderPage(withEntries(names), client);
      await selectNotFound(user);

      await screen.findByText("user-000", { selector: "[data-sid]" });
      expect(screen.getByRole("status")).toHaveTextContent(
        /Checking the security realm… \d+ of 150 entries checked/,
      );

      release();
      await waitFor(() =>
        expect(screen.queryByText(/Checking the security realm/)).toBeNull(),
      );
    }, 20000);

    it("counts entries the realm could not decide on as unchecked, and asks only about them again on retry", async () => {
      const user = userEvent.setup();
      const client = createClient();
      let realmUp = false;
      vi.mocked(client.getSidsInfo).mockImplementation(async (items) =>
        items.map((item) => ({
          sid: item.sid,
          type: item.type,
          // The realm throws for flaky until it recovers; the server answers
          // unknown rather than failing the request.
          resolution:
            item.sid === "flaky" && !realmUp
              ? ("unknown" as const)
              : item.sid === "alice"
                ? ("found" as const)
                : ("not-found" as const),
        })),
      );
      renderPage(withEntries(["alice", "flaky", "ghost"]), client);
      await selectNotFound(user);

      expect(
        await screen.findByText(
          /1 entry could not be checked against the security realm/,
        ),
      ).toBeInTheDocument();
      expect(
        screen.getByText("ghost", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByText("flaky", { selector: "[data-sid]" }),
      ).toBeNull();

      // Editing assignments does not ask about it again by itself.
      const calls = vi.mocked(client.getSidsInfo).mock.calls.length;
      await user.click(within(cardOf("ghost")).getByLabelText("Remove user"));
      await waitFor(() =>
        expect(
          screen.queryByText("ghost", { selector: "[data-sid]" }),
        ).toBeNull(),
      );
      expect(vi.mocked(client.getSidsInfo).mock.calls.length).toBe(calls);

      realmUp = true;
      await user.click(screen.getByRole("button", { name: "Retry" }));
      expect(
        await screen.findByText("flaky", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(/could not be checked/)).toBeNull();
      expect(vi.mocked(client.getSidsInfo).mock.lastCall?.[0]).toEqual([
        { sid: "flaky", type: "USER" },
      ]);
    });

    it("warns that results may be incomplete when a batch fails, and retries", async () => {
      const user = userEvent.setup();
      const client = createClient();
      vi.mocked(client.getSidsInfo)
        .mockRejectedValueOnce(new Error("realm down"))
        .mockImplementation(resolveAs(["ghost"]));
      vi.spyOn(console, "error").mockImplementation(() => {});
      renderPage(withEntries(["alice", "ghost"]), client);
      await selectNotFound(user);

      expect(
        await screen.findByText(/this list may be incomplete/),
      ).toBeInTheDocument();
      expect(
        screen.getByText("No matching users or groups"),
      ).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Retry" }));
      expect(
        await screen.findByText("ghost", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(/this list may be incomplete/)).toBeNull();
      expect(
        screen.queryByText("alice", { selector: "[data-sid]" }),
      ).toBeNull();
    });

    it("still retries unknown entries when an assignment is deleted during a delayed retry", async () => {
      const user = userEvent.setup();
      const client = createClient();
      let realmUp = false;
      let releaseRetry: () => void = () => {};
      const hanging = new Promise<void>((resolve) => {
        releaseRetry = resolve;
      });
      vi.mocked(client.getSidsInfo).mockImplementation(async (items) => {
        // The retry scan hangs until released, so the deletion lands while
        // that request is still in flight.
        if (items.some((item) => item.sid === "flaky") && realmUp) {
          await hanging;
        }
        return items.map((item) => ({
          sid: item.sid,
          type: item.type,
          resolution:
            item.sid === "flaky" && !realmUp
              ? ("unknown" as const)
              : item.sid === "alice"
                ? ("found" as const)
                : ("not-found" as const),
        }));
      });
      renderPage(withEntries(["alice", "flaky", "ghost"]), client);
      await selectNotFound(user);

      expect(
        await screen.findByText(
          /1 entry could not be checked against the security realm/,
        ),
      ).toBeInTheDocument();

      realmUp = true;
      await user.click(screen.getByRole("button", { name: "Retry" }));
      // Deleting an assignment restarts the scan effect and aborts the
      // in-flight retry; the unknown entry must still be asked about again.
      await user.click(within(cardOf("ghost")).getByLabelText("Remove user"));
      releaseRetry();

      expect(
        await screen.findByText("flaky", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(/could not be checked/)).toBeNull();
    });
  });

  it("does not confuse a role named like the ambiguous filter with the ambiguous filter itself", async () => {
    const user = userEvent.setup();
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [
            { name: "admin", permissionIds: [] },
            { name: "__rsp-ambiguous__", permissionIds: [] },
          ],
          entries: [
            { name: "alice", type: "USER", roles: ["admin"] },
            {
              name: "bob",
              type: "USER",
              roles: ["__rsp-ambiguous__"],
            },
            { name: "old", type: "EITHER", roles: ["admin"] },
          ],
        }),
      }),
    );

    await user.click(screen.getByTitle("Filter by role"));
    // Filtering by the role literally named "__rsp-ambiguous__" must only
    // match entries carrying that role, not entries of type EITHER.
    await user.click(screen.getByRole("button", { name: "__rsp-ambiguous__" }));

    expect(screen.getByText("bob")).toBeInTheDocument();
    expect(screen.queryByText("alice")).not.toBeInTheDocument();
    expect(screen.queryByText("old")).not.toBeInTheDocument();
  });

  it("rejects adding a duplicate user", async () => {
    const user = userEvent.setup();
    renderPage();

    await user.click(addButton);
    await user.type(screen.getByLabelText("User ID"), "alice");

    expect(
      screen.getByText("An entry for this user already exists."),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add" })).toBeDisabled();
  });

  it("marks ambiguous entries and migrates them to a user", async () => {
    const user = userEvent.setup();
    const client = createClient();
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [
            { name: "admin", permissionIds: [] },
            { name: "reader", permissionIds: [] },
          ],
          entries: [
            { name: "alice", type: "USER", roles: ["admin"] },
            { name: "old", type: "EITHER", roles: ["admin", "reader"] },
          ],
        }),
      }),
      client,
    );

    expect(screen.getByText("Ambiguous")).toBeInTheDocument();
    expect(screen.getByText(/Some entries are ambiguous/)).toBeInTheDocument();

    await user.click(within(cardOf("old")).getByLabelText("Migrate to user"));

    await waitFor(() =>
      expect(client.deleteSidEntry).toHaveBeenCalledWith(
        "globalRoles",
        "old",
        "EITHER",
      ),
    );
    expect(client.assignSidRole).toHaveBeenCalledWith(
      "globalRoles",
      "admin",
      "old",
      "USER",
    );
    expect(client.assignSidRole).toHaveBeenCalledWith(
      "globalRoles",
      "reader",
      "old",
      "USER",
    );
    await waitFor(() =>
      expect(screen.queryByText("Ambiguous")).not.toBeInTheDocument(),
    );
  });

  it("merges a migration into an existing entry of the target type", async () => {
    const user = userEvent.setup();
    const client = createClient();
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [
            { name: "admin", permissionIds: [] },
            { name: "reader", permissionIds: [] },
          ],
          entries: [
            { name: "alice", type: "USER", roles: ["admin"] },
            { name: "alice", type: "EITHER", roles: ["reader"] },
          ],
        }),
      }),
      client,
    );

    const ambiguousCard = screen
      .getAllByText("alice", { selector: "[data-sid]" })
      .map((n) => n.closest(".rsp-card"))
      .find((c) => c && within(c as HTMLElement).queryByText("Ambiguous"));
    await user.click(
      within(ambiguousCard as HTMLElement).getByLabelText("Migrate to user"),
    );

    await waitFor(() =>
      expect(client.deleteSidEntry).toHaveBeenCalledWith(
        "globalRoles",
        "alice",
        "EITHER",
      ),
    );
    // The two cards collapse into one carrying the union of the roles.
    await waitFor(() =>
      expect(
        screen.getAllByText("alice", { selector: "[data-sid]" }),
      ).toHaveLength(1),
    );
    expect(
      within(cardOf("alice")).getByText("admin, reader"),
    ).toBeInTheDocument();
  });

  it("renders read-only when the type is not editable", () => {
    renderPage(
      bootstrap({
        globalRoles: typeBootstrap({
          canEdit: false,
          entries: [{ name: "alice", type: "USER", roles: ["admin"] }],
        }),
      }),
    );

    expect(screen.queryByLabelText(/Remove/)).not.toBeInTheDocument();
    expect(addButton).not.toBeVisible();
  });

  it("shows resolved display names from the realm lookup", async () => {
    const client = createClient();
    vi.mocked(client.getSidsInfo).mockResolvedValue([
      {
        sid: "alice",
        type: "USER",
        resolution: "found",
        foundAs: "USER",
        displayName: "Alice Smith",
      },
    ]);
    renderPage(bootstrap(), client);

    expect(await screen.findByText("Alice Smith")).toHaveAttribute(
      "data-sid",
      "alice",
    );
    await waitFor(() =>
      expect(client.getSidsInfo).toHaveBeenCalledWith(
        [{ sid: "alice", type: "USER" }],
        expect.any(AbortSignal),
      ),
    );
  });

  it("shows local display names when the realm cannot resolve the user", async () => {
    const client = createClient();
    vi.mocked(client.getSidsInfo).mockResolvedValue([
      {
        sid: "alice",
        type: "USER",
        resolution: "unknown",
        displayName: "张三",
      },
    ]);
    renderPage(bootstrap(), client);

    expect(await screen.findByText("张三")).toHaveAttribute(
      "data-sid",
      "alice",
    );
    const user = userEvent.setup();
    await user.type(
      screen.getByPlaceholderText("Search users and groups"),
      "张三",
    );
    expect(screen.getByText("张三")).toHaveAttribute("data-sid", "alice");
    expect(screen.queryByText("anonymous")).not.toBeInTheDocument();
  });

  it("filters entries by search", async () => {
    const user = userEvent.setup();
    renderPage();

    await user.type(
      screen.getByPlaceholderText("Search users and groups"),
      "alice",
    );

    expect(screen.getByText("alice")).toBeInTheDocument();
    expect(screen.queryByText("anonymous")).not.toBeInTheDocument();
  });

  describe("pagination", () => {
    // 120 users plus the two built-in entries: three pages of 50.
    const manyUsersBootstrap = () =>
      bootstrap({
        globalRoles: typeBootstrap({
          roles: [{ name: "admin", permissionIds: [] }],
          entries: Array.from({ length: 120 }, (_, i) => ({
            name: `user${String(i).padStart(3, "0")}`,
            type: "USER" as const,
            roles: [],
          })),
        }),
      });

    const cardCount = () => document.querySelectorAll(".rsp-card").length;

    it("pages long lists and navigates between pages", async () => {
      const user = userEvent.setup();
      renderPage(manyUsersBootstrap());

      expect(cardCount()).toBe(50);
      expect(screen.getByText("Showing 1-50 of 122")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Previous" })).toBeDisabled();

      await user.click(screen.getByRole("button", { name: "Next" }));
      expect(screen.getByText("Showing 51-100 of 122")).toBeInTheDocument();
      expect(screen.getByText("user048")).toBeInTheDocument();
      expect(screen.queryByText("user000")).not.toBeInTheDocument();

      await user.selectOptions(screen.getByLabelText("Page"), "2");
      expect(screen.getByText("Showing 101-122 of 122")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();
    });

    it("resets to the first page when searching", async () => {
      const user = userEvent.setup();
      renderPage(manyUsersBootstrap());

      await user.click(screen.getByRole("button", { name: "Next" }));
      await user.type(
        screen.getByPlaceholderText("Search users and groups"),
        "user000",
      );

      expect(screen.getByText("user000")).toBeInTheDocument();
      // A single match fits on one page, so the pager disappears.
      expect(
        screen.queryByRole("button", { name: "Next" }),
      ).not.toBeInTheDocument();
    });

    it("does not widen sid resolution beyond the current page when searching", async () => {
      const user = userEvent.setup();
      const client = createClient();
      vi.mocked(client.getSidsInfo).mockImplementation(async (items) =>
        items
          .filter((i) => i.sid === "user119")
          .map((i) => ({
            sid: i.sid,
            type: i.type,
            resolution: "found" as const,
            foundAs: "USER" as const,
            displayName: "Zed Target",
          })),
      );
      renderPage(manyUsersBootstrap(), client);
      await waitFor(() => expect(client.getSidsInfo).toHaveBeenCalledTimes(1));

      // "user119" is on the third page. Searching must not trigger resolution
      // of entries outside the visible page(s) -- that would fan out into
      // thousands of realm lookups on a large instance from a single
      // keystroke. So a display-name search for an unresolved, off-page sid
      // finds nothing.
      await user.type(
        screen.getByPlaceholderText("Search users and groups"),
        "Zed Target",
      );

      expect(screen.queryByText(/user119/)).not.toBeInTheDocument();
      expect(client.getSidsInfo).toHaveBeenCalledTimes(1);
    });

    it("resolves sids one page at a time", async () => {
      const user = userEvent.setup();
      const client = renderPage(manyUsersBootstrap());

      // First page: 48 users (the two built-in entries are skipped).
      await waitFor(() => expect(client.getSidsInfo).toHaveBeenCalled());
      expect(vi.mocked(client.getSidsInfo).mock.calls[0][0]).toHaveLength(48);

      await user.click(screen.getByRole("button", { name: "Next" }));
      await waitFor(() => expect(client.getSidsInfo).toHaveBeenCalledTimes(2));
      expect(vi.mocked(client.getSidsInfo).mock.calls[1][0]).toHaveLength(50);
    });

    it("jumps to the page containing a newly added entry", async () => {
      const user = userEvent.setup();
      renderPage(manyUsersBootstrap());

      await user.click(addButton);
      await user.type(screen.getByLabelText("User ID"), "zzz");
      await user.click(screen.getByRole("checkbox", { name: "admin" }));
      await user.click(screen.getByRole("button", { name: "Add" }));

      // "zzz" sorts last, onto the third page.
      expect(
        screen.getByText("zzz", { selector: "[data-sid]" }),
      ).toBeInTheDocument();
      expect(screen.getByText("Showing 101-123 of 123")).toBeInTheDocument();
    });
  });
});
