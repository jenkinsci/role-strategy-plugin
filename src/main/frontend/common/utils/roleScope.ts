import type { Role } from "../types/role.ts";

/** Whether the role is scoped to folders rather than a pattern. */
export function isFolderScoped(role: Role): boolean {
  return (role.folders?.length ?? 0) > 0;
}

/** Whether the role is scoped to a list of agents rather than a pattern. */
export function isAgentScoped(role: Role): boolean {
  return (role.agents?.length ?? 0) > 0;
}

/**
 * What a role applies to, as shown next to its name: the folders or agents of
 * a role scoped to them, otherwise its pattern. Global roles have neither.
 */
export function roleScope(role: Role): string | undefined {
  if (isFolderScoped(role)) {
    return (role.folders ?? []).join(", ");
  }
  if (isAgentScoped(role)) {
    return (role.agents ?? []).join(", ");
  }
  return role.pattern;
}

/** Mirrors java.util.regex.Pattern.quote. */
function quoteRegex(value: string): string {
  return `\\Q${value.split("\\E").join("\\E\\\\E\\Q")}\\E`;
}

/**
 * The regex the backend stores alongside a folder scope (Role.folderPattern),
 * so a role added in this session can show its matching items before reload.
 */
export function folderPattern(folders: string[]): string {
  return `^(?:${folders.map(quoteRegex).join("|")})(?s:/.*)?$`;
}

/** The regex the backend stores alongside an agent scope (Role.agentPattern). */
export function agentPattern(agents: string[]): string {
  return `^(?:${agents.map(quoteRegex).join("|")})$`;
}
