import "../common/styles/role-strategy.css";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import type { StrategyClient } from "../common/api/strategy.ts";
import { useAppBarButton } from "../common/components/AppBarButton.tsx";
import { CloseIcon } from "../common/components/icons/CloseIcon.tsx";
import { Pagination } from "../common/components/Pagination.tsx";
import { SearchWithFilter } from "../common/components/SearchWithFilter.tsx";
import { Tabs } from "../common/components/Tabs.tsx";
import type { SidEntry, SidInfo, SidType } from "../common/types/assignment.ts";
import type { AssignRolesBootstrap } from "../common/types/bootstrap.ts";
import type { RoleTypeKey } from "../common/types/role.ts";
import { indexPermissions } from "../common/utils/permissionSummary.ts";
import { roleScope } from "../common/utils/roleScope.ts";
import {
  AssignSidDialog,
  type AssignSidDialogResult,
} from "./AssignSidDialog.tsx";
import { resolvedDisplayName, SidCard } from "./SidCard.tsx";

interface AssignRolesPageProps {
  bootstrap: AssignRolesBootstrap;
  client: StrategyClient;
  checkSidNameUrl: string;
  /** Principal search endpoint; empty when the security realm cannot be searched. */
  searchPrincipalsUrl?: string;
}

interface TabConfig {
  key: RoleTypeKey;
  label: string;
  hash: string;
}

const TABS: TabConfig[] = [
  { key: "globalRoles", label: "Global roles", hash: "#global" },
  { key: "projectRoles", label: "Item roles", hash: "#item" },
  { key: "slaveRoles", label: "Agent roles", hash: "#agent" },
];

/** The reserved sids Jenkins always defines; they cannot be removed. */
const isInternal = (entry: SidEntry) =>
  (entry.name === "anonymous" && entry.type === "USER") ||
  (entry.name === "authenticated" && entry.type === "GROUP");

const entryRank = (entry: SidEntry) => {
  if (!isInternal(entry)) return 2;
  return entry.name === "anonymous" ? 0 : 1;
};

const byEntry = (a: SidEntry, b: SidEntry) =>
  entryRank(a) - entryRank(b) ||
  a.name.localeCompare(b.name) ||
  a.type.localeCompare(b.type);

/** Pin the reserved anonymous/authenticated entries even when the server has
    no assignments for them, so their roles can be toggled without an explicit
    add. The server only stores sids that are attached to at least one role. */
const withFixedEntries = (entries: SidEntry[]): SidEntry[] => {
  const result = [...entries];
  if (!result.some((e) => e.name === "anonymous" && e.type === "USER")) {
    result.push({ name: "anonymous", type: "USER", roles: [] });
  }
  if (!result.some((e) => e.name === "authenticated" && e.type === "GROUP")) {
    result.push({ name: "authenticated", type: "GROUP", roles: [] });
  }
  return result.sort(byEntry);
};

const sameSid = (a: SidEntry, name: string, type: SidType) =>
  a.name === name && a.type === type;

const infoKey = (type: SidType, sid: string) => `${type}:${sid}`;

/** Synthetic filter id for narrowing to ambiguous (EITHER) entries; it lives
    in the same dropdown as the role filters but matches on entry type. */
const AMBIGUOUS_FILTER_ID = "__rsp-ambiguous__";

/** Synthetic filter id for entries the security realm cannot resolve, e.g. a
    user who was removed from LDAP but still has role assignments. */
const NOT_FOUND_FILTER_ID = "__rsp-not-found__";

/** Realm lookups are batched; the server rejects batches above 150 sids. */
const SIDS_BATCH_SIZE = 100;

/** Role filter ids are namespaced so a role literally named like the
    ambiguous filter id (or any other reserved id) cannot collide with it. */
const ROLE_FILTER_PREFIX = "role:";
const roleFilterId = (roleName: string) => `${ROLE_FILTER_PREFIX}${roleName}`;
const roleNameFromFilterId = (id: string) =>
  id.slice(ROLE_FILTER_PREFIX.length);

export function AssignRolesPage({
  bootstrap,
  client,
  checkSidNameUrl,
  searchPrincipalsUrl = "",
}: AssignRolesPageProps) {
  const visibleTabs = useMemo(
    () => TABS.filter((t) => bootstrap[t.key].visible),
    [bootstrap],
  );

  const [activeKey, setActiveKey] = useState<RoleTypeKey>(() => {
    const fromHash = visibleTabs.find((t) => t.hash === window.location.hash);
    return (fromHash ?? visibleTabs[0])?.key ?? "globalRoles";
  });
  const [entriesByType, setEntriesByType] = useState<
    Record<RoleTypeKey, SidEntry[]>
  >(() => ({
    globalRoles: withFixedEntries(bootstrap.globalRoles.entries),
    projectRoles: withFixedEntries(bootstrap.projectRoles.entries),
    slaveRoles: withFixedEntries(bootstrap.slaveRoles.entries),
  }));
  const [sidInfo, setSidInfo] = useState<Record<string, SidInfo>>({});
  // Progress of checking every entry against the realm for the not-found
  // filter. Retry bumps scanAttempt, which also asks again about entries the
  // realm answered unknown for.
  // `items` is what the scan covered, so a status is never shown for the
  // entries of another tab or from before an edit.
  const [realmScan, setRealmScan] = useState<{
    status: "idle" | "checking" | "done";
    items: readonly unknown[] | null;
    checked: number;
    total: number;
  }>({ status: "idle", items: null, checked: 0, total: 0 });
  const [scanAttempt, setScanAttempt] = useState(0);
  const retriedAttempt = useRef(0);
  // Attempt whose scan actually ran to completion. An attempt aborted by an
  // entries change mid-flight never completes, so it must not consume the
  // retry: the restarted scan still owes the unknown entries a re-ask.
  const completedAttempt = useRef(0);
  const [search, setSearch] = useState("");
  const [roleFilter, setRoleFilter] = useState<ReadonlySet<string>>(new Set());
  const [mode, setMode] = useState<"closed" | "add" | { edit: string }>(
    "closed",
  );
  const [error, setError] = useState<string | null>(null);
  const [page, setPage] = useState(0);

  const active = bootstrap[activeKey];
  const entries = entriesByType[activeKey];
  const roles = active.roles;
  const permissionsById = useMemo(
    () => indexPermissions(active.permissionGroups),
    [active.permissionGroups],
  );

  const openAdd = useCallback(() => setMode("add"), []);
  useAppBarButton("rsp-add-sid-btn", openAdd, {
    visible: active.canEdit,
  });

  const mergeSidInfo = useCallback((infos: SidInfo[]) => {
    setSidInfo((prev) => {
      const next = { ...prev };
      for (const info of infos) {
        next[infoKey(info.type, info.sid)] = info;
      }
      return next;
    });
  }, []);

  const selectTab = (key: string) => {
    const tab = visibleTabs.find((t) => t.key === key);
    if (!tab || tab.key === activeKey) return;
    setActiveKey(tab.key);
    // Search and role filter are scoped to a role type; the role catalogue
    // differs between types, so carrying them over would be wrong.
    setSearch("");
    setRoleFilter(new Set());
    setPage(0);
    setMode("closed");
    setError(null);
    history.replaceState(null, "", tab.hash);
  };

  const hasAmbiguous = entries.some((e) => e.type === "EITHER");
  const notFoundFilterActive = roleFilter.has(NOT_FOUND_FILTER_ID);
  const realmLookupItems = useMemo(
    () =>
      entries
        .filter((e) => !isInternal(e))
        .map((e) => ({ sid: e.name, type: e.type })),
    [entries],
  );
  const hasRealmEntries = realmLookupItems.length > 0;

  const filterGroups = useMemo(() => {
    const groups = [];
    const entryFilters = [];
    if (hasAmbiguous) {
      entryFilters.push({
        id: AMBIGUOUS_FILTER_ID,
        name: "Ambiguous",
        description: "Entries that apply to both a user and a group",
        impliedByList: [],
      });
    }
    if (hasRealmEntries && bootstrap.canCheckRealm) {
      entryFilters.push({
        id: NOT_FOUND_FILTER_ID,
        name: "Not found in security realm",
        description:
          "Entries whose user or group no longer exists in the security realm",
        impliedByList: [],
      });
    }
    if (entryFilters.length > 0) {
      groups.push({
        title: "Entries",
        permissions: entryFilters,
      });
    }
    if (roles.length > 0) {
      groups.push({
        title: "Roles",
        permissions: roles.map((r) => ({
          id: roleFilterId(r.name),
          name: r.name,
          description: roleScope(r) ?? "",
          impliedByList: [],
        })),
      });
    }
    return groups;
  }, [roles, hasAmbiguous, hasRealmEntries, bootstrap.canCheckRealm]);

  const toggleRoleFilter = (filterId: string) => {
    setRoleFilter((prev) => {
      const next = new Set(prev);
      if (next.has(filterId)) next.delete(filterId);
      else next.add(filterId);
      return next;
    });
    setPage(0);
  };

  const changeSearch = (next: string) => {
    setSearch(next);
    setPage(0);
  };

  const clearFilters = () => {
    setSearch("");
    setRoleFilter(new Set());
    setPage(0);
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return entries.filter((entry) => {
      const displayName =
        sidInfo[infoKey(entry.type, entry.name)]?.displayName ?? "";
      const matchesSearch =
        !q ||
        entry.name.toLowerCase().includes(q) ||
        displayName.toLowerCase().includes(q);
      const matchesAmbiguous =
        !roleFilter.has(AMBIGUOUS_FILTER_ID) || entry.type === "EITHER";
      const matchesNotFound =
        !notFoundFilterActive ||
        sidInfo[infoKey(entry.type, entry.name)]?.resolution === "not-found";
      const matchesRoles = [...roleFilter]
        .filter(
          (id) => id !== AMBIGUOUS_FILTER_ID && id !== NOT_FOUND_FILTER_ID,
        )
        .map(roleNameFromFilterId)
        .every((roleName) => entry.roles.includes(roleName));
      return (
        matchesSearch && matchesAmbiguous && matchesNotFound && matchesRoles
      );
    });
  }, [entries, search, roleFilter, notFoundFilterActive, sidInfo]);

  // Rendering thousands of cards at once makes the page sluggish, so the list
  // is paged client-side (page size from the MAX_ROWS system property); search
  // and the role filter still cover all entries.
  const pageSize = bootstrap.pageSize;
  const pageCount = Math.max(1, Math.ceil(filtered.length / pageSize));
  const currentPage = Math.min(page, pageCount - 1);
  const pageEntries = useMemo(
    () => filtered.slice(currentPage * pageSize, (currentPage + 1) * pageSize),
    [filtered, currentPage, pageSize],
  );

  // Realm lookups are scoped to the visible page so a large instance does not
  // fire thousands of lookups up front; a search only matches sids already
  // resolved this way (current and previously-visited pages), not the full
  // list, so a single keystroke can never fan out into thousands of realm
  // lookups. The reserved entries are skipped: they always exist and never
  // carry a display name. A lookup whose page is left before it resolves is
  // aborted and its sids released synchronously in cleanup so they are
  // retried on their next appearance; a request that already resolved is left
  // marked (its keys are done, not pending), and `owned` scopes the abort
  // path's release to this invocation so a later request for the same sids
  // is never cleared by the older, aborted one.
  // Lookups read what is already known, including entries the not-found
  // filter's scan checked, without restarting whenever another batch lands.
  const sidInfoRef = useRef(sidInfo);
  useEffect(() => {
    sidInfoRef.current = sidInfo;
  }, [sidInfo]);
  const requestedInfo = useRef<Set<string>>(new Set());
  useEffect(() => {
    const items = pageEntries
      .filter((e) => {
        const key = infoKey(e.type, e.name);
        return (
          !isInternal(e) &&
          !requestedInfo.current.has(key) &&
          !sidInfoRef.current[key]
        );
      })
      .map((e) => ({ sid: e.name, type: e.type }));
    if (items.length === 0) return;
    let owned = true;
    let resolved = false;
    for (const item of items) {
      requestedInfo.current.add(infoKey(item.type, item.sid));
    }
    const controller = new AbortController();
    client
      .getSidsInfo(items, controller.signal)
      .then((infos) => {
        resolved = true;
        mergeSidInfo(infos);
      })
      .catch((err) => {
        if (!owned) return; // cleanup already released these keys for a newer request
        for (const item of items) {
          requestedInfo.current.delete(infoKey(item.type, item.sid));
        }
        if (!controller.signal.aborted) {
          // Enrichment is best-effort; the page stays usable with raw sids.
          console.error("Failed to resolve sids", err);
        }
      });
    return () => {
      owned = false;
      controller.abort();
      if (!resolved) {
        for (const item of items) {
          requestedInfo.current.delete(infoKey(item.type, item.sid));
        }
      }
    };
  }, [pageEntries, client, mergeSidInfo]);

  // The not-found filter can only select entries once the realm has been asked
  // about every assignment, not just the visible page. This lookup fans out on
  // demand (the user explicitly selected the filter) but still batches the
  // sids so a single request stays within the server's limit. Entries already
  // checked, by an earlier scan or by the page lookups, are not asked again,
  // so editing assignments while the filter is on only checks new entries.
  // An entry the realm answered unknown for (it could not decide, e.g. while
  // LDAP is unreachable) is only asked about again on Retry: some realms
  // always answer unknown, e.g. for groups, and asking again after every edit
  // would repeat those lookups for nothing.
  useEffect(() => {
    if (!notFoundFilterActive) {
      setRealmScan({ status: "idle", items: null, checked: 0, total: 0 });
      return;
    }
    const retry = completedAttempt.current !== scanAttempt;
    retriedAttempt.current = scanAttempt;
    const pending = realmLookupItems.filter((item) => {
      const info = sidInfoRef.current[infoKey(item.type, item.sid)];
      return !info || (retry && info.resolution === "unknown");
    });
    const total = realmLookupItems.length;
    if (pending.length === 0) {
      setRealmScan({
        status: "done",
        items: realmLookupItems,
        checked: total,
        total,
      });
      return;
    }
    let active = true;
    const controller = new AbortController();
    let checked = total - pending.length;
    setRealmScan({
      status: "checking",
      items: realmLookupItems,
      checked,
      total,
    });
    (async () => {
      try {
        for (let start = 0; start < pending.length; start += SIDS_BATCH_SIZE) {
          const batch = pending.slice(start, start + SIDS_BATCH_SIZE);
          const infos = await client.getSidsInfo(batch, controller.signal);
          if (!active) return;
          mergeSidInfo(infos);
          checked += batch.length;
          setRealmScan({
            status: "checking",
            items: realmLookupItems,
            checked,
            total,
          });
        }
        completedAttempt.current = scanAttempt;
        setRealmScan({
          status: "done",
          items: realmLookupItems,
          checked,
          total,
        });
      } catch (err) {
        if (!active || controller.signal.aborted) return;
        console.error("Failed to resolve sids", err);
        completedAttempt.current = scanAttempt;
        setRealmScan({
          status: "done",
          items: realmLookupItems,
          checked,
          total,
        });
      }
    })();
    return () => {
      active = false;
      controller.abort();
    };
  }, [
    notFoundFilterActive,
    realmLookupItems,
    client,
    mergeSidInfo,
    scanAttempt,
  ]);

  // Entries the realm has not answered found or not-found for: never checked
  // because a batch failed, or answered unknown. They cannot be listed as not
  // found, so the list may be incomplete while any remain.
  const uncheckedCount = useMemo(
    () =>
      realmLookupItems.filter((item) => {
        const resolution = sidInfo[infoKey(item.type, item.sid)]?.resolution;
        return resolution === undefined || resolution === "unknown";
      }).length,
    [realmLookupItems, sidInfo],
  );
  const currentScan =
    notFoundFilterActive && realmScan.items === realmLookupItems
      ? realmScan.status
      : "idle";
  const realmChecking = currentScan === "checking";

  const updateEntries = (
    key: RoleTypeKey,
    update: (prev: SidEntry[]) => SidEntry[],
  ) => {
    setEntriesByType((prev) => ({ ...prev, [key]: update(prev[key]) }));
  };

  const resync = async (key: RoleTypeKey) => {
    try {
      const fresh = await client.getRoleAssignments(key);
      updateEntries(key, () => withFixedEntries(fresh));
    } catch (err) {
      console.error("Failed to reload role assignments", err);
    }
  };

  const handleAddSubmit = async (input: AssignSidDialogResult) => {
    const key = activeKey;
    try {
      for (const sid of input.sids) {
        for (const roleName of input.roles) {
          await client.assignSidRole(key, roleName, sid.name, sid.type);
        }
      }
    } catch (err) {
      // Some grants may have been applied before the failure; realign with
      // the server before the dialog surfaces the error.
      await resync(key);
      throw err;
    }
    const nextEntries = [
      ...entriesByType[key],
      ...input.sids.map((sid) => ({ ...sid, roles: input.roles })),
    ].sort(byEntry);
    setEntriesByType((prev) => ({ ...prev, [key]: nextEntries }));
    // Drop any filtering and jump to the page the (first) new entry lands on
    // so it is visible immediately.
    setSearch("");
    setRoleFilter(new Set());
    const first = input.sids[0];
    setPage(
      Math.floor(
        nextEntries.findIndex((e) => sameSid(e, first.name, first.type)) /
          pageSize,
      ),
    );
    setMode("closed");
  };

  const handleEditSubmit = async (
    entry: SidEntry,
    input: AssignSidDialogResult,
  ) => {
    const key = activeKey;
    const before = new Set(entry.roles);
    const after = new Set(input.roles);
    const toAdd = input.roles.filter((r) => !before.has(r));
    const toRemove = entry.roles.filter((r) => !after.has(r));
    try {
      for (const roleName of toAdd) {
        await client.assignSidRole(key, roleName, entry.name, entry.type);
      }
      for (const roleName of toRemove) {
        await client.unassignSidRole(key, roleName, entry.name, entry.type);
      }
    } catch (err) {
      // Some changes may have been applied; realign with the server before
      // the dialog surfaces the error.
      await resync(key);
      throw err;
    }
    updateEntries(key, (prev) =>
      prev.map((e) =>
        sameSid(e, entry.name, entry.type) ? { ...e, roles: input.roles } : e,
      ),
    );
    setMode("closed");
  };

  // Display name for confirmations and messages; falls back to the sid.
  const labelOf = (entry: SidEntry) =>
    resolvedDisplayName(entry, sidInfo[infoKey(entry.type, entry.name)]) ??
    entry.name;

  const handleDelete = async (entry: SidEntry) => {
    // dialog.confirm rejects when the user cancels.
    const confirmed = await dialog
      .confirm(`Remove "${labelOf(entry)}" and all its role assignments?`, {
        type: "destructive",
        okText: "Remove",
      })
      .catch(() => false);
    if (!confirmed) return;
    setError(null);
    const key = activeKey;
    try {
      // An entry without roles only exists client-side; nothing to delete.
      if (entry.roles.length > 0) {
        await client.deleteSidEntry(key, entry.name, entry.type);
      }
      updateEntries(key, (prev) =>
        prev.filter((e) => !sameSid(e, entry.name, entry.type)),
      );
    } catch (err) {
      console.error("Failed to remove entry", entry.name, err);
      setError(`Failed to remove "${labelOf(entry)}".`);
      await resync(key);
    }
  };

  const handleMigrate = async (entry: SidEntry, to: "USER" | "GROUP") => {
    const kindWord = to === "USER" ? "user" : "group";
    const confirmed = await dialog
      .confirm(
        `Migrate the ambiguous entry "${labelOf(entry)}" to a ${kindWord}? Its role assignments are kept.`,
        { okText: "Migrate" },
      )
      .catch(() => false);
    if (!confirmed) return;
    setError(null);
    const key = activeKey;
    try {
      // Assign under the new type first, then drop the ambiguous entry, so a
      // mid-flow failure leaves extra grants rather than dropped ones.
      for (const roleName of entry.roles) {
        await client.assignSidRole(key, roleName, entry.name, to);
      }
      await client.deleteSidEntry(key, entry.name, "EITHER");
      updateEntries(key, (prev) => {
        const target = prev.find((e) => sameSid(e, entry.name, to));
        const withoutEither = prev.filter(
          (e) => !sameSid(e, entry.name, "EITHER"),
        );
        if (target) {
          // The server unions role assignments; mirror that in place.
          const merged = new Set([...target.roles, ...entry.roles]);
          return withoutEither.map((e) =>
            e === target ? { ...e, roles: [...merged] } : e,
          );
        }
        return [...withoutEither, { ...entry, type: to }].sort(byEntry);
      });
    } catch (err) {
      console.error("Failed to migrate entry", entry.name, err);
      setError(`Failed to migrate "${labelOf(entry)}".`);
      await resync(key);
    }
  };

  const editing =
    typeof mode === "object" && mode.edit
      ? (entries.find((e) => infoKey(e.type, e.name) === mode.edit) ?? null)
      : null;

  if (visibleTabs.length === 0) return null;

  return (
    <>
      {error && (
        <div
          role="alert"
          className="jenkins-alert jenkins-alert-danger rsp-alert jenkins-!-margin-bottom-3"
        >
          <span>{error}</span>
          <button
            type="button"
            className="jenkins-button jenkins-button--tertiary rsp-alert__dismiss"
            aria-label="Dismiss"
            onClick={() => setError(null)}
          >
            <CloseIcon />
          </button>
        </div>
      )}
      {visibleTabs.length > 1 && (
        <div className="jenkins-!-margin-bottom-3">
          <Tabs
            tabs={visibleTabs}
            activeKey={activeKey}
            onSelect={selectTab}
            panelId="rsp-assign-panel"
          />
        </div>
      )}
      <div
        id="rsp-assign-panel"
        role="tabpanel"
        aria-labelledby={
          visibleTabs.length > 1 ? `rsp-tab-${activeKey}` : undefined
        }
        aria-label={
          visibleTabs.length > 1
            ? undefined
            : (TABS.find((t) => t.key === activeKey)?.label ?? undefined)
        }
      >
        {hasAmbiguous && (
          <div className="jenkins-alert jenkins-alert-warning jenkins-!-margin-bottom-3">
            Some entries are ambiguous: they apply to both users and groups of
            the given name. If users can choose their own user name or create
            groups, they may be able to obtain greater permissions. Migrate each
            ambiguous entry to an explicit user or group entry.
          </div>
        )}
        <div className="jenkins-!-margin-bottom-3">
          <SearchWithFilter
            searchPlaceholder="Search users and groups"
            search={search}
            onSearchChange={changeSearch}
            filterGroups={filterGroups.length > 0 ? filterGroups : undefined}
            filterLabel="Filter by role"
            filterSearchPlaceholder="Search roles"
            selectedFilterIds={roleFilter}
            onFilterToggle={toggleRoleFilter}
            onFilterReset={clearFilters}
          />
        </div>
        {currentScan === "done" && uncheckedCount > 0 && (
          <div className="jenkins-alert jenkins-alert-warning rsp-alert jenkins-!-margin-bottom-3">
            <span>
              {uncheckedCount === 1 ? "1 entry" : `${uncheckedCount} entries`}{" "}
              could not be checked against the security realm, so this list may
              be incomplete.
            </span>
            <button
              type="button"
              className="jenkins-button"
              onClick={() => setScanAttempt((n) => n + 1)}
            >
              Retry
            </button>
          </div>
        )}
        {realmChecking && filtered.length > 0 && (
          <div
            className="jenkins-form-description jenkins-!-margin-bottom-2"
            role="status"
          >
            Checking the security realm… {realmScan.checked} of{" "}
            {realmScan.total} entries checked
          </div>
        )}
        {filtered.length === 0 ? (
          <div className="jenkins-notice">
            <div role="status">
              {realmChecking
                ? `Checking the security realm… ${realmScan.checked} of ${realmScan.total} entries checked`
                : "No matching users or groups"}
            </div>
            <div className="jenkins-notice__description">
              <button
                type="button"
                className="jenkins-button"
                onClick={clearFilters}
              >
                Clear filters
              </button>
            </div>
          </div>
        ) : (
          <div className="rsp-cards">
            {pageEntries.map((entry) => (
              <SidCard
                key={`${entry.type}:${entry.name}`}
                entry={entry}
                info={sidInfo[infoKey(entry.type, entry.name)]}
                roles={roles}
                permissionsById={permissionsById}
                canEdit={active.canEdit}
                internal={isInternal(entry)}
                onEdit={(e) => setMode({ edit: infoKey(e.type, e.name) })}
                onDelete={handleDelete}
                onMigrate={handleMigrate}
              />
            ))}
          </div>
        )}
        <Pagination
          page={currentPage}
          pageCount={pageCount}
          totalItems={filtered.length}
          pageSize={pageSize}
          onPageChange={setPage}
        />
      </div>
      {mode === "add" && (
        <AssignSidDialog
          title={
            searchPrincipalsUrl ? "Add users or groups" : "Add user or group"
          }
          kind="USER"
          allowNameEdit
          existingEntries={entries}
          roles={roles}
          permissionsById={permissionsById}
          checkSidNameUrl={checkSidNameUrl}
          searchPrincipalsUrl={searchPrincipalsUrl}
          initialName=""
          initialRoles={[]}
          submitLabel="Add"
          onCancel={() => setMode("closed")}
          onSubmit={handleAddSubmit}
        />
      )}
      {editing && (
        <AssignSidDialog
          title={`Edit roles: ${labelOf(editing)}`}
          kind={editing.type}
          allowNameEdit={false}
          existingEntries={entries}
          roles={roles}
          permissionsById={permissionsById}
          checkSidNameUrl={checkSidNameUrl}
          initialName={editing.name}
          initialRoles={editing.roles}
          submitLabel="Save"
          allowEmptyRoles={isInternal(editing)}
          onCancel={() => setMode("closed")}
          onSubmit={(input) => handleEditSubmit(editing, input)}
        />
      )}
    </>
  );
}
