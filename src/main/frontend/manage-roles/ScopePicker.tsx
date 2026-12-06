import { type KeyboardEvent, useEffect, useId, useRef, useState } from "react";

import { CloseIcon } from "../common/components/icons/CloseIcon.tsx";

const MAX_SUGGESTIONS = 20;
// Waits for a pause in typing before asking the backend for suggestions.
const SUGGEST_DELAY_MS = 200;

/** What a scoped role lists: folders for item roles, agents for agent roles. */
export type ScopeKind = "folder" | "agent";

interface ScopePickerProps {
  kind: ScopeKind;
  /** Id for the text input, so the dialog's form label can point at it. */
  inputId: string;
  names: string[];
  onChange: (names: string[]) => void;
  /**
   * Text typed but not added yet. The dialog owns it so that saving can
   * include a name the user typed without pressing Enter.
   */
  input: string;
  onInputChange: (input: string) => void;
  /** Names containing the query; empty query lists all. */
  loadNames: (query: string, max: number) => Promise<string[]>;
}

/**
 * Mirrors Java's String.trim, which strips only characters up to U+0020.
 * JavaScript's trim also strips Unicode spaces such as U+00A0, which can be
 * part of an item name.
 */
function javaTrim(value: string): string {
  let start = 0;
  let end = value.length;
  while (start < end && value.charCodeAt(start) <= 0x20) start++;
  while (end > start && value.charCodeAt(end - 1) <= 0x20) end--;
  return value.substring(start, end);
}

/**
 * Strips the slashes and whitespace the backend ignores (Role.normalizeFolders),
 * so duplicates are caught before saving and the saved name matches what REST
 * and CasC would store.
 */
export function normalizeFolder(value: string): string {
  return javaTrim(javaTrim(value).replace(/^\/+|\/+$/g, ""));
}

/** Strips the whitespace the backend ignores (Role.normalizeAgents). */
export function normalizeAgent(value: string): string {
  return javaTrim(value);
}

function normalize(kind: ScopeKind, value: string): string {
  return kind === "folder" ? normalizeFolder(value) : normalizeAgent(value);
}

/** Adds the typed name to the list unless it is blank or already listed. */
export function withPendingName(
  kind: ScopeKind,
  names: string[],
  input: string,
): string[] {
  const pending = normalize(kind, input);
  if (pending === "" || names.includes(pending)) return names;
  return [...names, pending].sort();
}

const TEXT = {
  folder: {
    list: "Selected folders",
    placeholder: "For example Team/Special",
    add: "Add folder",
  },
  agent: {
    list: "Selected agents",
    placeholder: "For example linux-1",
    add: "Add agent",
  },
} as const;

/**
 * Chooses the folders a folder-scoped item role, or the agents an
 * agent-scoped agent role, applies to. Suggestions come from existing folders
 * or agents, but any name can be typed, so roles can be set up before the
 * folder or agent exists.
 */
export function ScopePicker({
  kind,
  inputId,
  names,
  onChange,
  input,
  onInputChange,
  loadNames,
}: ScopePickerProps) {
  const id = useId();
  const listId = `${id}-suggestions`;
  const inputRef = useRef<HTMLInputElement>(null);
  const [suggestions, setSuggestions] = useState<string[]>([]);
  // Suggestions load once the field is used, not as soon as the dialog opens:
  // the unfiltered list is the most expensive query.
  const [active, setActive] = useState(false);
  const [announcement, setAnnouncement] = useState("");
  const text = TEXT[kind];

  useEffect(() => {
    if (!active) return;
    let cancelled = false;
    const timer = setTimeout(async () => {
      try {
        const result = await loadNames(input.trim(), MAX_SUGGESTIONS);
        if (!cancelled) setSuggestions(result);
      } catch (err) {
        // Suggestions are a convenience; typing a name still works.
        console.error(`Failed to load ${kind} suggestions`, err);
      }
    }, SUGGEST_DELAY_MS);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [active, input, kind, loadNames]);

  const pending = normalize(kind, input);
  const canAdd = pending !== "" && !names.includes(pending);

  const add = () => {
    if (pending === "") return;
    // A name that is already listed needs no change; just clear the field.
    if (canAdd) {
      onChange(withPendingName(kind, names, input));
      setAnnouncement(`Added ${pending}`);
    }
    onInputChange("");
  };

  const remove = (name: string) => {
    onChange(names.filter((n) => n !== name));
    setAnnouncement(`Removed ${name}`);
    // The clicked button is gone; keep focus inside the dialog.
    inputRef.current?.focus();
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    // Enter that confirms an IME composition must not add a half-typed name.
    if (e.key === "Enter" && !e.nativeEvent.isComposing) {
      // Enter adds the name rather than submitting the role dialog.
      e.preventDefault();
      add();
    }
  };

  return (
    <div className="rsp-scope-picker">
      {names.length > 0 && (
        <ul className="rsp-scope-picker__list" aria-label={text.list}>
          {names.map((name) => (
            <li key={name} className="rsp-scope-picker__chip">
              <span className="rsp-scope-picker__name">{name}</span>
              <button
                type="button"
                className="rsp-scope-picker__remove"
                aria-label={`Remove ${name}`}
                onClick={() => remove(name)}
              >
                <CloseIcon />
              </button>
            </li>
          ))}
        </ul>
      )}
      <div className="rsp-scope-picker__add">
        <input
          ref={inputRef}
          id={inputId}
          type="text"
          className="jenkins-input"
          list={listId}
          value={input}
          placeholder={text.placeholder}
          onFocus={() => setActive(true)}
          onChange={(e) => onInputChange(e.target.value)}
          onKeyDown={handleKeyDown}
        />
        <datalist id={listId}>
          {suggestions
            .filter((s) => !names.includes(s))
            .map((s) => (
              <option key={s} value={s} />
            ))}
        </datalist>
        <button
          type="button"
          className="jenkins-button"
          onClick={add}
          disabled={!canAdd}
        >
          {text.add}
        </button>
      </div>
      <div className="rsp-visually-hidden" role="status" aria-live="polite">
        {announcement}
      </div>
    </div>
  );
}
