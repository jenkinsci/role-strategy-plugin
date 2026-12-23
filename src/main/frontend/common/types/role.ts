/** Wire names of the three role types, as used by the REST endpoints. */
export type RoleTypeKey = "globalRoles" | "projectRoles" | "slaveRoles";

export interface Role {
  name: string;
  /**
   * Item/agent roles only. For a folder- or agent-scoped role this is the
   * equivalent regex the backend derives from {@link folders} or
   * {@link agents}.
   */
  pattern?: string;
  /**
   * Item roles only; set when the role is scoped to folders instead of a
   * pattern. It then applies to each folder and everything nested in it.
   */
  folders?: string[];
  /**
   * Agent roles only; set when the role is scoped to a list of agents instead
   * of a pattern. It then applies to exactly those agents.
   */
  agents?: string[];
  /** Item roles only; set when the role takes its permissions from a template. */
  templateName?: string;
  permissionIds: string[];
  /**
   * Set on the folder Manage Roles page only: false for a role in the folder
   * that the current user cannot change from there, because it grants
   * permissions they lack or takes its permissions from a template.
   */
  canEdit?: boolean;
}
